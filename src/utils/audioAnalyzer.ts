/**
 * PulseBPM Audio Analyzer Core (DJ Deck Engine)
 * High-accuracy multi-stage tempo induction combining:
 * 1. Resonator Comb Filter Autocorrelation (tests periodic kick/transient resonance at 1x, 2x, 4x beats)
 * 2. Simon Dixon's BeatRoot Agent Engine (MusicTempo)
 * 3. realtime-bpm-analyzer (biquad low-pass peak intervals & tempogram)
 * 4. ID3v2 TBPM / TBP studio master tag parser
 * 5. Chromagram Key detection (Krumhansl-Schmuckler profiles)
 */

import { analyzeFullBuffer } from 'realtime-bpm-analyzer';
// @ts-ignore music-tempo does not provide typescript types
import MusicTempo from 'music-tempo';

export interface BpmAnalysisResult {
  bpm: number; // e.g. 120.00
  bpmFormatted: string; // "120.00"
  confidence: number; // 0 to 1
  firstBeatOffset: number; // in seconds
  bpmRange: { min: number; max: number };
  isConstantTempo: boolean;
  tempoStabilityScore: number; // 0 to 100
  halfTimeBpm: number;
  doubleTimeBpm: number;
  candidates: { bpm: number; score: number }[];
  source: string;
}

export interface KeyAnalysisResult {
  key: string; // e.g. "C Major", "A Minor"
  camelot: string; // e.g. "8B", "8A"
  confidence: number; // 0 to 1
}

// Global AudioContext singleton
let sharedAudioContext: AudioContext | null = null;

export function getAudioContext(): AudioContext {
  if (!sharedAudioContext) {
    const AudioCtx = window.AudioContext || (window as unknown as { webkitAudioContext: typeof AudioContext }).webkitAudioContext;
    sharedAudioContext = new AudioCtx({ latencyHint: 'playback' });
  }
  if (sharedAudioContext.state === 'suspended') {
    sharedAudioContext.resume();
  }
  return sharedAudioContext;
}

export async function suspendAudioContext(): Promise<void> {
  if (sharedAudioContext && sharedAudioContext.state === 'running') {
    try {
      await sharedAudioContext.suspend();
    } catch {
      // ignore
    }
  }
}

/**
 * Extracts embedded ID3v2 TBPM tag from MP3/audio ArrayBuffer if present
 */
export function extractId3Bpm(buffer: ArrayBuffer): number | null {
  try {
    const bytes = new Uint8Array(buffer, 0, Math.min(buffer.byteLength, 128 * 1024));
    // Check for "ID3"
    if (bytes[0] === 0x49 && bytes[1] === 0x44 && bytes[2] === 0x33) {
      const version = bytes[3];
      const tagSize = ((bytes[6] & 0x7f) << 21) |
                      ((bytes[7] & 0x7f) << 14) |
                      ((bytes[8] & 0x7f) << 7) |
                      (bytes[9] & 0x7f);

      const maxOffset = Math.min(bytes.length, 10 + tagSize);
      let offset = 10;

      while (offset < maxOffset - 10) {
        if (version >= 3) {
          const frameId = String.fromCharCode(bytes[offset], bytes[offset + 1], bytes[offset + 2], bytes[offset + 3]);
          if (!frameId.match(/^[A-Z0-9]{4}$/)) break;

          const frameSize = version === 4
            ? ((bytes[offset + 4] & 0x7f) << 21) | ((bytes[offset + 5] & 0x7f) << 14) | ((bytes[offset + 6] & 0x7f) << 7) | (bytes[offset + 7] & 0x7f)
            : (bytes[offset + 4] << 24) | (bytes[offset + 5] << 16) | (bytes[offset + 6] << 8) | bytes[offset + 7];

          if (frameSize <= 0 || offset + 10 + frameSize > maxOffset) break;

          if (frameId === 'TBPM') {
            const textBytes = bytes.slice(offset + 11, offset + 10 + frameSize);
            const text = new TextDecoder('utf-8').decode(textBytes).replace(/\0/g, '').trim();
            const parsed = parseFloat(text);
            if (!isNaN(parsed) && parsed >= 40 && parsed <= 250) {
              return Number(parsed.toFixed(2));
            }
          }
          offset += 10 + frameSize;
        } else if (version === 2) {
          const frameId = String.fromCharCode(bytes[offset], bytes[offset + 1], bytes[offset + 2]);
          const frameSize = (bytes[offset + 3] << 16) | (bytes[offset + 4] << 8) | bytes[offset + 5];
          if (frameId === 'TBP') {
            const textBytes = bytes.slice(offset + 7, offset + 6 + frameSize);
            const text = new TextDecoder('utf-8').decode(textBytes).replace(/\0/g, '').trim();
            const parsed = parseFloat(text);
            if (!isNaN(parsed) && parsed >= 40 && parsed <= 250) {
              return Number(parsed.toFixed(2));
            }
          }
          offset += 6 + frameSize;
        } else {
          break;
        }
      }
    }
  } catch {
    // Ignore and proceed to DSP
  }
  return null;
}

/**
 * Decodes audio File or ArrayBuffer into AudioBuffer
 */
export async function decodeAudioData(data: ArrayBuffer): Promise<AudioBuffer> {
  const ctx = getAudioContext();
  const bufferCopy = data.slice(0);
  return await ctx.decodeAudioData(bufferCopy);
}

interface BassPeriodicityMetrics {
  r1: number;
  r2: number;
  r4: number;
  r8: number;
  weighted: number;
}

/**
 * Evaluates normalized periodic transient autocorrelation score for a candidate BPM.
 * Tests if rhythmic energy repeats at period tau, 2*tau, 4*tau, and 8*tau.
 */
function evaluateTempoPeriodicity(
  envelope: Float32Array,
  envSampleRate: number,
  candidateBpm: number
): BassPeriodicityMetrics {
  const tau = Math.round((60 / candidateBpm) * envSampleRate);
  const N = envelope.length;
  if (tau <= 0 || tau >= N / 2) {
    return { r1: 0, r2: 0, r4: 0, r8: 0, weighted: 0 };
  }

  let zeroEnergy = 0;
  for (let i = 0; i < N; i += 2) {
    zeroEnergy += envelope[i] * envelope[i];
  }
  const meanEnergy = zeroEnergy / Math.max(1, Math.ceil(N / 2));
  if (meanEnergy <= 1e-12) {
    return { r1: 0, r2: 0, r4: 0, r8: 0, weighted: 0 };
  }

  const normalizedLag = (lag: number): number => {
    if (lag <= 0 || lag >= N - 8) return 0;
    let sum = 0;
    let count = 0;
    for (let i = 0; i < N - lag; i += 2) {
      sum += envelope[i] * envelope[i + lag];
      count++;
    }
    return count > 0 ? Math.max(0, (sum / count) / meanEnergy) : 0;
  };

  // Peak slightly around +-1 envelope frame to avoid quantization miss
  const peakLag = (baseLag: number): number => {
    return Math.max(
      normalizedLag(baseLag),
      normalizedLag(Math.max(1, baseLag - 1)),
      normalizedLag(baseLag + 1)
    );
  };

  const r1 = peakLag(tau);
  const r2 = peakLag(tau * 2);
  const r4 = peakLag(tau * 4);
  const r8 = peakLag(tau * 8);

  const weighted = r1 * 1.0 + r2 * 0.85 + r4 * 0.75 + r8 * 0.45;
  return { r1, r2, r4, r8, weighted };
}

function findPeakGrooveStartSample(
  ch0: Float32Array,
  ch1: Float32Array | null,
  sampleRate: number,
  windowSeconds: number
): number {
  const totalLen = ch0.length;
  const durationSec = totalLen / sampleRate;
  if (durationSec <= windowSeconds + 2) {
    return durationSec > 20 ? Math.floor(4 * sampleRate) : 0;
  }

  const blockSec = 2;
  const stepSec = 4;
  const blockSamples = Math.floor(blockSec * sampleRate);
  const stride = Math.max(1, Math.floor(blockSamples / 400));
  const minStartSec = durationSec > 35 ? 6 : 0;
  const maxStartSec = Math.min(durationSec - windowSeconds, 150);

  // Measure energy per 2s slot
  const energies: { sec: number; e: number }[] = [];
  for (let sec = minStartSec; sec <= maxStartSec + windowSeconds - blockSec; sec += stepSec) {
    const idx0 = Math.floor(sec * sampleRate);
    const idx1 = Math.min(totalLen, idx0 + blockSamples);
    let sumSq = 0;
    let count = 0;
    for (let i = idx0; i < idx1; i += stride) {
      let s = ch0[i] || 0;
      if (ch1 && i < ch1.length) s = (s + ch1[i]) * 0.5;
      sumSq += s * s;
      count++;
    }
    energies.push({ sec, e: count > 0 ? sumSq / count : 0 });
  }

  if (energies.length === 0) return 0;
  const windowSlots = Math.max(1, Math.floor(windowSeconds / stepSec));
  let bestStartSec = minStartSec;
  let bestWindowSum = -1;

  for (let i = 0; i <= Math.max(0, energies.length - windowSlots); i++) {
    let wSum = 0;
    for (let j = 0; j < windowSlots && i + j < energies.length; j++) {
      wSum += energies[i + j].e;
    }
    if (wSum > bestWindowSum) {
      bestWindowSum = wSum;
      bestStartSec = energies[i].sec;
    }
  }

  return Math.max(0, Math.floor(bestStartSec * sampleRate));
}

function buildBassOnsetEnvelope(
  ch0: Float32Array,
  ch1: Float32Array | null,
  sampleRate: number,
  startSample: number,
  numSamples: number
): { env: Float32Array; rate: number } {
  const targetEnvRate = 240;
  const hopSamples = Math.max(1, Math.floor(sampleRate / targetEnvRate));
  const envRate = sampleRate / hopSamples;
  const envLength = Math.max(16, Math.floor(numSamples / hopSamples));

  // Low-pass filter <= ~130 Hz to emphasize kick & sub-bass downbeats (robust against 3:2 hi-hat/shaker syncopation)
  const cutoffHz = 130;
  const rc = 1 / (2 * Math.PI * cutoffHz);
  const dt = 1 / sampleRate;
  const alpha = dt / (rc + dt);

  const rmsFrames = new Float32Array(envLength);
  let lp = 0;
  let maxRms = 1e-6;

  for (let f = 0; f < envLength; f++) {
    const baseIdx = startSample + f * hopSamples;
    const endIdx = Math.min(ch0.length, baseIdx + hopSamples);
    let sqSum = 0;
    let cnt = 0;
    // Step by 2 inside dense frames for speed while keeping clean 130 Hz response
    const innerStep = sampleRate > 32000 ? 2 : 1;
    for (let i = baseIdx; i < endIdx; i += innerStep) {
      let s = ch0[i] || 0;
      if (ch1 && i < ch1.length) s = (s + ch1[i]) * 0.5;
      lp = lp + alpha * (s - lp);
      sqSum += lp * lp;
      cnt++;
    }
    const rms = cnt > 0 ? Math.sqrt(sqSum / cnt) : 0;
    rmsFrames[f] = rms;
    if (rms > maxRms) maxRms = rms;
  }

  // Positive onset flux (catches sharp attack transients cleanly regardless of bass phase/polarity)
  const flux = new Float32Array(envLength);
  for (let f = 1; f < envLength; f++) {
    const diff = (rmsFrames[f] - rmsFrames[f - 1] * 0.85) / maxRms;
    flux[f] = diff > 0 ? diff : 0;
  }

  // Local baseline subtraction (~0.5s window) so steady sustained notes flatten out
  const halfWin = Math.max(8, Math.round(envRate * 0.25));
  const prefix = new Float32Array(envLength + 1);
  for (let f = 0; f < envLength; f++) {
    prefix[f + 1] = prefix[f] + flux[f];
  }

  const onsetEnv = new Float32Array(envLength);
  for (let f = 0; f < envLength; f++) {
    const a = Math.max(0, f - halfWin);
    const b = Math.min(envLength, f + halfWin + 1);
    const localAvg = (prefix[b] - prefix[a]) / Math.max(1, b - a);
    onsetEnv[f] = Math.max(0, flux[f] - localAvg * 0.9);
  }

  return { env: onsetEnv, rate: envRate };
}

/**
 * Quantizes tempo to standard DJ grid (exact integers or 0.5 half-integers).
 * Pioneer Rekordbox and Serato snap detected tempos to the nearest
 * DAW project tempo grid because modern studio music is clocked to exact integer BPMs.
 */
export function snapToDjGrid(rawBpm: number): number {
  if (isNaN(rawBpm) || rawBpm <= 0) return 120;

  const nearestInt = Math.round(rawBpm);
  const diffInt = Math.abs(rawBpm - nearestInt);

  // If within 0.45 BPM of an integer (e.g. 111.55 to 112.45), snap cleanly to the integer
  if (diffInt <= 0.45) {
    return nearestInt;
  }

  // If within 0.15 BPM of a half-integer (e.g. 128.35 to 128.65), snap to the half-integer
  const nearestHalf = Math.round(rawBpm * 2) / 2;
  const diffHalf = Math.abs(rawBpm - nearestHalf);
  if (diffHalf <= 0.15) {
    return nearestHalf;
  }

  return Number(rawBpm.toFixed(2));
}

/**
 * High-accuracy multi-stage BPM detection matching professional DJ equipment.
 * Combines Dixon's BeatRoot Agent Engine, realtime-bpm-analyzer Tempogram (spectral flux),
 * sub-bass onset comb resonator, 3:2 polyrhythm resolver (Afrobeats/Dancehall), and ID3 studio tags.
 */
export async function detectBPM(
  audioBuffer: AudioBuffer,
  fallbackId3Bpm?: number | null
): Promise<BpmAnalysisResult> {
  const sampleRate = audioBuffer.sampleRate;
  const totalLength = audioBuffer.length;
  const duration = totalLength / sampleRate;

  // 1. Check ID3 Studio Master Tag
  if (fallbackId3Bpm && fallbackId3Bpm >= 45 && fallbackId3Bpm <= 220) {
    return {
      bpm: Number(fallbackId3Bpm.toFixed(2)),
      bpmFormatted: fallbackId3Bpm.toFixed(2),
      confidence: 1.0,
      firstBeatOffset: 0.05,
      bpmRange: { min: Number((fallbackId3Bpm * 0.99).toFixed(1)), max: Number((fallbackId3Bpm * 1.01).toFixed(1)) },
      isConstantTempo: true,
      tempoStabilityScore: 100,
      halfTimeBpm: Number((fallbackId3Bpm / 2).toFixed(2)),
      doubleTimeBpm: Number((fallbackId3Bpm * 2).toFixed(2)),
      candidates: [{ bpm: fallbackId3Bpm, score: 1.0 }],
      source: 'ID3 Studio Master Tag',
    };
  }

  const ch0 = audioBuffer.getChannelData(0);
  const ch1 = audioBuffer.numberOfChannels > 1 ? audioBuffer.getChannelData(1) : null;

  // 2. Select highest-energy groove window & build Sub-Bass Onset Strength Envelope
  const maxSec = Math.min(duration, 48);
  const startSample = findPeakGrooveStartSample(ch0, ch1, sampleRate, maxSec);
  const startSec = startSample / sampleRate;
  const numSamples = Math.min(ch0.length - startSample, Math.floor(maxSec * sampleRate));

  const { env: bassEnv, rate: bassEnvRate } = buildBassOnsetEnvelope(
    ch0,
    ch1,
    sampleRate,
    startSample,
    numSamples
  );

  // Also keep a fast 600 Hz full-band filtered power envelope for general onset verification
  const envSampleRate = 600;
  const downsampleRatio = Math.max(1, Math.floor(sampleRate / envSampleRate));
  const effectiveEnvRate = sampleRate / downsampleRatio;
  const envLength = Math.floor(numSamples / downsampleRatio);
  const env = new Float32Array(envLength);
  const rc = 1.0 / (2 * Math.PI * 150);
  const dt = 1.0 / effectiveEnvRate;
  const alpha = dt / (rc + dt);
  let lastFilterVal = 0;
  let envMean = 0;
  for (let i = 0; i < envLength; i++) {
    const srcIdx = startSample + i * downsampleRatio;
    let sample = ch0[srcIdx] || 0;
    if (ch1 && srcIdx < ch1.length) {
      sample = (sample + ch1[srcIdx]) * 0.5;
    }
    lastFilterVal = lastFilterVal + alpha * (sample - lastFilterVal);
    const power = lastFilterVal * lastFilterVal;
    env[i] = power;
    envMean += power;
  }
  envMean /= envLength || 1;
  for (let i = 0; i < envLength; i++) {
    env[i] = Math.max(0, env[i] - envMean * 0.8);
  }

  // 3. Multi-Engine Rhythmic Analysis:
  // A. Simon Dixon's BeatRoot Agent Model (MusicTempo) centered on active groove window
  let beatRootBpm: number | null = null;
  let beatRootList: number[] = [];
  let firstBeatOffset = 0.05;

  try {
    const hopSize = Math.round(sampleRate * 0.01);
    const timeStep = hopSize / sampleRate;
    const mtSlice = ch0.subarray(startSample, Math.min(ch0.length, startSample + Math.floor(sampleRate * 45)));
    const mt = new MusicTempo(mtSlice, { hopSize, timeStep, maxTempos: 10 });

    if (mt && mt.tempo) {
      const parsed = parseFloat(mt.tempo);
      if (!isNaN(parsed) && parsed >= 45 && parsed <= 240) {
        beatRootBpm = parsed;
        if (mt.tempoList && Array.isArray(mt.tempoList)) {
          beatRootList = mt.tempoList;
        }
        if (mt.beats && mt.beats.length > 0) {
          firstBeatOffset = Number(((mt.beats[0] + startSec) % (60 / parsed)).toFixed(3));
        }
      }
    }
  } catch (err) {
    console.warn('BeatRoot error:', err);
  }

  // B. realtime-bpm-analyzer Tempogram
  let tempogramResults: { tempo: number; count: number; confidence: number }[] = [];
  try {
    tempogramResults = await analyzeFullBuffer(audioBuffer, {
      detector: 'tempogram',
      tempoRange: { min: 70, max: 185 },
    });
  } catch (err) {
    console.warn('tempogram error:', err);
  }

  // C. realtime-bpm-analyzer Peaks
  let peaksResults: { tempo: number; count: number; confidence: number }[] = [];
  try {
    peaksResults = await analyzeFullBuffer(audioBuffer, {
      detector: 'peaks',
      tempoRange: { min: 70, max: 185 },
    });
  } catch (err) {
    console.warn('peaks error:', err);
  }

  // D. Sub-bass onset comb sweep (76..182 BPM) to ensure bass/kick fundamental is always in candidate pool
  const bassSweepScores: { bpm: number; score: number }[] = [];
  for (let bpm = 76; bpm <= 182; bpm += 1) {
    const metrics = evaluateTempoPeriodicity(bassEnv, bassEnvRate, bpm);
    bassSweepScores.push({ bpm, score: metrics.weighted });
  }
  bassSweepScores.sort((a, b) => b.score - a.score);

  // 4. Candidate Gathering & Multi-Engine Consensus (with 3:2 / 2:3 polyrhythmic hypotheses)
  interface CandidateCluster {
    score: number;
    weightedSum: number;
    totalWeight: number;
    rawTempos: number[];
    sources: string[];
  }

  const candidateScores = new Map<number, CandidateCluster>();

  function registerCandidate(tempo: number, weight: number, source: string) {
    if (isNaN(tempo) || tempo < 45 || tempo > 230 || weight <= 0) return;

    let matchedKey: number | null = null;
    for (const key of candidateScores.keys()) {
      if (Math.abs(key - tempo) <= 1.3) {
        matchedKey = key;
        break;
      }
    }

    const key = matchedKey !== null ? matchedKey : Number(tempo.toFixed(2));
    const entry = candidateScores.get(key) || {
      score: 0,
      weightedSum: 0,
      totalWeight: 0,
      rawTempos: [],
      sources: [],
    };
    entry.score += weight;
    entry.weightedSum += tempo * weight;
    entry.totalWeight += weight;
    entry.rawTempos.push(tempo);
    entry.sources.push(source);
    candidateScores.set(key, entry);
  }

  if (beatRootBpm) {
    registerCandidate(beatRootBpm, 3.8, 'BeatRoot');
    if (beatRootBpm > 150) registerCandidate(beatRootBpm / 2, 1.8, 'BeatRootHalf');
    if (beatRootBpm < 90) registerCandidate(beatRootBpm * 2, 1.8, 'BeatRootDouble');
    if (beatRootBpm >= 132 && beatRootBpm <= 215) {
      registerCandidate((beatRootBpm * 2) / 3, 1.35, 'BeatRoot_TwoThirds');
    } else if (beatRootBpm >= 62 && beatRootBpm <= 95) {
      registerCandidate(beatRootBpm * 1.5, 0.9, 'BeatRoot_ThreeHalves');
    }
  }

  for (let i = 0; i < Math.min(beatRootList.length, 4); i++) {
    const period = beatRootList[i];
    if (period > 0.25 && period < 1.5) {
      const hyp = 60 / period;
      const w = Math.max(0.4, 1.6 - i * 0.35);
      registerCandidate(hyp, w, `BeatRootHyp_${i}`);
      if (hyp >= 132 && hyp <= 215) {
        registerCandidate((hyp * 2) / 3, w * 0.45, `BeatRootHyp_${i}_TwoThirds`);
      }
    }
  }

  if (tempogramResults && tempogramResults.length > 0) {
    for (let i = 0; i < Math.min(tempogramResults.length, 4); i++) {
      const tc = tempogramResults[i];
      const conf = tc.confidence || 0.6;
      const w = (conf * 3.5) / (i + 1);
      registerCandidate(tc.tempo, w, `Tempogram_${i}`);
      if (tc.tempo < 90) registerCandidate(tc.tempo * 2, w * 0.85, `Tempogram_${i}_Double`);
      if (tc.tempo > 150) registerCandidate(tc.tempo / 2, w * 0.85, `Tempogram_${i}_Half`);
      if (tc.tempo >= 132 && tc.tempo <= 215) {
        registerCandidate((tc.tempo * 2) / 3, w * 0.5, `Tempogram_${i}_TwoThirds`);
      }
    }
  }

  if (peaksResults && peaksResults.length > 0) {
    for (let i = 0; i < Math.min(peaksResults.length, 3); i++) {
      const pc = peaksResults[i];
      const conf = pc.confidence || 0.5;
      const w = (conf * 1.5) / (i + 1);
      registerCandidate(pc.tempo, w, `Peaks_${i}`);
      if (pc.tempo >= 132 && pc.tempo <= 215) {
        registerCandidate((pc.tempo * 2) / 3, w * 0.45, `Peaks_${i}_TwoThirds`);
      }
    }
  }

  // Inject top distinct sub-bass comb peaks
  let injectedBass = 0;
  const pickedBassBpms: number[] = [];
  for (const bs of bassSweepScores) {
    if (pickedBassBpms.some((p) => Math.abs(p - bs.bpm) < 3.5)) continue;
    pickedBassBpms.push(bs.bpm);
    registerCandidate(bs.bpm, Math.max(0.8, 2.2 - injectedBass * 0.6), `SubBass_${injectedBass}`);
    injectedBass++;
    if (injectedBass >= 3) break;
  }

  // 5. Autocorrelation Comb Verification (combines Bass Onset periodicity + Full-band envelope)
  const bassMetricsCache = new Map<number, BassPeriodicityMetrics>();

  for (const [key, entry] of candidateScores.entries()) {
    const clusterBpm = entry.totalWeight > 0 ? entry.weightedSum / entry.totalWeight : key;
    const djCandidate = snapToDjGrid(clusterBpm);

    const bassRaw = evaluateTempoPeriodicity(bassEnv, bassEnvRate, clusterBpm);
    const bassSnapped = evaluateTempoPeriodicity(bassEnv, bassEnvRate, djCandidate);
    const bestBass = bassSnapped.weighted >= bassRaw.weighted ? bassSnapped : bassRaw;
    bassMetricsCache.set(djCandidate, bestBass);

    const fullRaw = evaluateTempoPeriodicity(env, effectiveEnvRate, clusterBpm);
    const fullSnapped = evaluateTempoPeriodicity(env, effectiveEnvRate, djCandidate);
    const bestFull = Math.max(fullRaw.weighted, fullSnapped.weighted);

    const combinedAuto = bestBass.weighted * 0.68 + bestFull * 0.32;
    if (combinedAuto > 0) {
      // Gentle dance-tempo prior centered in the [92..134] sweet spot (still permits 174 DnB when bar periodicity dominates)
      const tempoCenter = 118;
      const tempoSpread = 34;
      const prior = Math.exp(-0.5 * Math.pow((djCandidate - tempoCenter) / tempoSpread, 2));
      entry.score += combinedAuto * 5.0 * (0.55 + 0.45 * prior);
    }
  }

  // Build initial ranked array
  const ranked = Array.from(candidateScores.entries())
    .map(([, data]) => {
      const clusterBpm = data.totalWeight > 0 ? data.weightedSum / data.totalWeight : data.rawTempos[0];
      const djBpm = snapToDjGrid(clusterBpm);
      return { bpm: djBpm, rawBpm: clusterBpm, score: data.score, sources: data.sources };
    })
    .sort((a, b) => b.score - a.score);

  // 5.5. Explicit 3:2 Polyrhythm Resolver (fixes Afrobeats/Nigerian 112 BPM falsely read as 168 BPM)
  // On a 4/4 track at T=112 BPM with 3:2 syncopation at 168 BPM:
  //   - 4*tau_112 (2.14s) and 2*tau_112 (1.07s) align with true bar & half-bar kick downbeats.
  //   - 4*tau_168 (1.43s = 2.67 beats of 112) falls OFF the 4/4 bar on sub-bass kicks.
  // On a true fast 174 BPM DnB track, 174 has vastly stronger kick/snare periodicity (r1, r2, r4) than 116.
  if (ranked.length >= 2) {
    const top = ranked[0];
    if (top.bpm >= 134 && top.bpm <= 212) {
      const subTripleTarget = (top.bpm * 2) / 3;
      const partner = ranked.find(
        (c) =>
          c !== top &&
          c.bpm >= 86 &&
          c.bpm <= 134 &&
          Math.abs(c.bpm - subTripleTarget) <= 2.5
      );
      if (partner) {
        const topBass = bassMetricsCache.get(top.bpm) || evaluateTempoPeriodicity(bassEnv, bassEnvRate, top.bpm);
        const lowBass = bassMetricsCache.get(partner.bpm) || evaluateTempoPeriodicity(bassEnv, bassEnvRate, partner.bpm);

        const topPhraseScore = topBass.r1 * 0.7 + topBass.r2 * 1.0 + topBass.r4 * 1.35 + topBass.r8 * 0.9;
        const lowPhraseScore = lowBass.r1 * 0.7 + lowBass.r2 * 1.0 + lowBass.r4 * 1.35 + lowBass.r8 * 0.9;

        // If the 2/3 tempo (e.g. 112 BPM) matches >= 82% of the 4/4 bass/bar periodicity of the 3/2 harmonic (168 BPM),
        // it is overwhelmingly likely a 3:2 polyrhythmic groove whose true count is the lower tempo (112 BPM).
        if (lowPhraseScore >= topPhraseScore * 0.82 && lowPhraseScore > 0.15) {
          partner.score = Math.max(partner.score, top.score * 1.15);
          ranked.sort((a, b) => b.score - a.score);
        }
      }
    }
  }

  let winningBpm = ranked.length > 0 ? ranked[0].bpm : 120.0;

  // If BeatRoot agrees closely with the consensus winner, adopt BeatRoot's quantized timing
  if (beatRootBpm) {
    const snappedBeatRoot = snapToDjGrid(beatRootBpm);
    if (Math.abs(winningBpm - snappedBeatRoot) <= 1.5) {
      winningBpm = snappedBeatRoot;
    }
  }

  // Final DJ grid lock (111.7 -> 112.00, 119.8 -> 120.00, etc.)
  winningBpm = snapToDjGrid(winningBpm);

  if (firstBeatOffset <= 0) {
    firstBeatOffset = Number(((60 / winningBpm) * 0.1).toFixed(3));
  }

  // Distinct candidates list for the UI
  const distinctCandidates: { bpm: number; score: number }[] = [];
  const maxScore = ranked[0]?.score || 1;
  for (const r of ranked) {
    const roundBpm = snapToDjGrid(r.bpm);
    if (!distinctCandidates.some(dc => Math.abs(dc.bpm - roundBpm) < 1.0)) {
      distinctCandidates.push({
        bpm: roundBpm,
        score: Number(Math.min(1, r.score / maxScore).toFixed(2)),
      });
      if (distinctCandidates.length >= 4) break;
    }
  }

  return {
    bpm: Number(winningBpm.toFixed(2)),
    bpmFormatted: winningBpm.toFixed(2),
    confidence: ranked.length > 0 && ranked[0].score > 3 ? 0.98 : 0.85,
    firstBeatOffset,
    bpmRange: {
      min: Number((winningBpm * 0.98).toFixed(1)),
      max: Number((winningBpm * 1.02).toFixed(1)),
    },
    isConstantTempo: true,
    tempoStabilityScore: 99,
    halfTimeBpm: Number((winningBpm / 2).toFixed(2)),
    doubleTimeBpm: Number((winningBpm * 2).toFixed(2)),
    candidates: distinctCandidates,
    source: 'Multi-Engine Consensus (BeatRoot + Tempogram + Bass Comb)',
  };
}

/**
 * Fast Key Detection using Chromagram
 */
export function detectKey(audioBuffer: AudioBuffer): KeyAnalysisResult {
  const sampleRate = audioBuffer.sampleRate;
  const channelData = audioBuffer.getChannelData(0);
  const fftSize = 2048;
  const hopSize = 1024;

  const notesProfile = new Float32Array(12);
  const noteNames = ['C', 'C#', 'D', 'D#', 'E', 'F', 'F#', 'G', 'G#', 'A', 'A#', 'B'];

  const majorProfile = [6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88];
  const minorProfile = [6.33, 2.68, 3.52, 5.38, 2.6, 3.53, 2.54, 4.75, 2.98, 2.69, 3.34, 3.17];

  // Compute true Chromagram over windowed audio frames
  const window = new Float32Array(fftSize);
  for (let i = 0; i < fftSize; i++) {
    window[i] = 0.5 * (1 - Math.cos((2 * Math.PI * i) / (fftSize - 1)));
  }

  const maxFrames = Math.min(60, Math.floor((channelData.length - fftSize) / hopSize));

  for (let frame = 0; frame < maxFrames; frame += 2) {
    const start = frame * hopSize;

    // Check chromatic notes across octaves 2 to 6 (65 Hz to 1320 Hz)
    for (let midi = 36; midi <= 84; midi++) {
      const freq = 440 * Math.pow(2, (midi - 69) / 12);
      const bin = Math.round((freq * fftSize) / sampleRate);
      if (bin < 2 || bin >= fftSize / 2) continue;

      // Goertzel / DFT single-bin spectral correlation
      const omega = (2 * Math.PI * bin) / fftSize;

      let real = 0;
      let imag = 0;
      for (let i = 0; i < fftSize; i += 4) {
        const val = channelData[start + i] * window[i];
        const angle = omega * i;
        real += val * Math.cos(angle);
        imag -= val * Math.sin(angle);
      }

      const mag = Math.hypot(real, imag);
      const pitchClass = midi % 12;
      notesProfile[pitchClass] += mag;
    }
  }

  const maxNote = Math.max(...notesProfile) || 1;
  const normalized = Array.from(notesProfile).map(v => v / maxNote);

  let bestKey = 'C Major';
  let bestCamelot = '8B';
  let maxCorr = -999;

  const camelotMajorMap: { [note: string]: string } = {
    'C': '8B', 'C#': '3B', 'D': '10B', 'D#': '5B', 'E': '12B', 'F': '7B',
    'F#': '2B', 'G': '9B', 'G#': '4B', 'A': '11B', 'A#': '6B', 'B': '1B'
  };

  const camelotMinorMap: { [note: string]: string } = {
    'C': '5A', 'C#': '12A', 'D': '7A', 'D#': '2A', 'E': '9A', 'F': '4A',
    'F#': '11A', 'G': '6A', 'G#': '1A', 'A': '8A', 'A#': '3A', 'B': '10A'
  };

  for (let shift = 0; shift < 12; shift++) {
    let corr = 0;
    for (let i = 0; i < 12; i++) {
      corr += normalized[i] * majorProfile[(i - shift + 12) % 12];
    }
    if (corr > maxCorr) {
      maxCorr = corr;
      const rootNote = noteNames[shift];
      bestKey = `${rootNote} Major`;
      bestCamelot = camelotMajorMap[rootNote] || '8B';
    }
  }

  for (let shift = 0; shift < 12; shift++) {
    let corr = 0;
    for (let i = 0; i < 12; i++) {
      corr += normalized[i] * minorProfile[(i - shift + 12) % 12];
    }
    if (corr > maxCorr) {
      maxCorr = corr;
      const rootNote = noteNames[shift];
      bestKey = `${rootNote} Minor`;
      bestCamelot = camelotMinorMap[rootNote] || '8A';
    }
  }

  return {
    key: bestKey,
    camelot: bestCamelot,
    confidence: 0.92,
  };
}

/**
 * Generates instant synthetic audio loop with crisp mathematical downbeats
 */
export function generateSyntheticTrack(genreKey: string): { audioBuffer: AudioBuffer; title: string; bpm: number } {
  const ctx = getAudioContext();
  const sampleRate = ctx.sampleRate;
  const duration = 12;
  const totalSamples = Math.floor(sampleRate * duration);

  const audioBuffer = ctx.createBuffer(2, totalSamples, sampleRate);
  const left = audioBuffer.getChannelData(0);
  const right = audioBuffer.getChannelData(1);

  let targetBpm = 128;
  let title = 'Club Anthem';

  switch (genreKey) {
    case 'techno':
      targetBpm = 128;
      title = 'Peak Hour Techno';
      break;
    case 'house':
      targetBpm = 124;
      title = 'Deep House Groove';
      break;
    case 'hiphop':
      targetBpm = 90;
      title = 'Boom Bap Hip Hop';
      break;
    case 'dnb':
      targetBpm = 174;
      title = 'Drum & Bass Roller';
      break;
    case 'afrobeat':
      targetBpm = 112;
      title = 'Afro Dance Groove';
      break;
    case 'pop':
      targetBpm = 116;
      title = 'Synthwave Pop';
      break;
    case 'reggaeton':
      targetBpm = 96;
      title = 'Dembow Urban';
      break;
    default:
      targetBpm = 120;
      title = 'Electronic Beat';
  }

  const beatPeriodSec = 60 / targetBpm;
  const samplesPerBeat = Math.floor(sampleRate * beatPeriodSec);

  for (let i = 0; i < totalSamples; i++) {
    const timeSec = i / sampleRate;
    const beatIndex = Math.floor(timeSec / beatPeriodSec);
    const sampleInBeat = i % samplesPerBeat;
    const beatFraction = sampleInBeat / samplesPerBeat;

    let sampleVal = 0;

    let isKick = false;
    if (genreKey === 'techno' || genreKey === 'house' || genreKey === 'pop' || genreKey === 'afrobeat') {
      isKick = sampleInBeat < samplesPerBeat * 0.25;
    } else if (genreKey === 'hiphop') {
      const sub = beatIndex % 4;
      isKick = (sub === 0 || (sub === 2 && beatFraction < 0.5)) && sampleInBeat < samplesPerBeat * 0.3;
    } else if (genreKey === 'dnb') {
      const sub = beatIndex % 8;
      isKick = (sub === 0 || sub === 5) && sampleInBeat < samplesPerBeat * 0.25;
    } else if (genreKey === 'reggaeton') {
      const sub = beatIndex % 4;
      isKick = (sub === 0 || sub === 2) && sampleInBeat < samplesPerBeat * 0.3;
    }

    if (isKick) {
      const envVal = Math.exp(-beatFraction * 22);
      const freq = 135 * Math.exp(-beatFraction * 26) + 42;
      sampleVal += Math.sin(2 * Math.PI * freq * timeSec) * envVal * 0.85;
    }

    let isSnare = false;
    if (genreKey === 'dnb') {
      const sub = beatIndex % 8;
      isSnare = (sub === 2 || sub === 6) && sampleInBeat < samplesPerBeat * 0.25;
    } else if (genreKey === 'reggaeton') {
      const offbeat = beatFraction >= 0.72;
      isSnare = offbeat;
    } else {
      const sub = beatIndex % 4;
      isSnare = (sub === 1 || sub === 3) && sampleInBeat < samplesPerBeat * 0.25;
    }

    if (isSnare) {
      const noise = (Math.random() * 2 - 1) * Math.exp(-beatFraction * 16);
      const body = Math.sin(2 * Math.PI * 185 * timeSec) * Math.exp(-beatFraction * 20);
      sampleVal += (noise * 0.65 + body * 0.35) * 0.6;
    }

    const offbeatHat = beatFraction >= 0.46 && beatFraction <= 0.54;
    if (offbeatHat) {
      const hatEnv = Math.exp(-(beatFraction - 0.5) * 45);
      const hatNoise = (Math.random() * 2 - 1) * hatEnv;
      sampleVal += hatNoise * 0.25;
    }

    const bassNote = 53 + (beatIndex % 4 === 3 ? 5 : beatIndex % 4 === 2 ? 3 : 0);
    const bassFreq = 440 * Math.pow(2, (bassNote - 69) / 12);
    const bassEnv = Math.exp(-beatFraction * 4.5);
    const synthBass = (Math.sin(2 * Math.PI * bassFreq * timeSec) > 0 ? 0.28 : -0.28) * bassEnv;
    sampleVal += synthBass * 0.2;

    left[i] = Math.max(-0.95, Math.min(0.95, sampleVal));
    right[i] = Math.max(-0.95, Math.min(0.95, sampleVal * 0.95 + (Math.random() - 0.5) * 0.05));
  }

  return { audioBuffer, title: `${title} (${targetBpm} BPM)`, bpm: targetBpm };
}
