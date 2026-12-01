package com.movibe.myapp;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.util.Base64;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Lossless binary audio metadata & cover artwork embedder for MP3 (ID3v2.3),
 * M4A/MP4 (iTunes moov/udta/meta/ilst), and FLAC (Vorbis Comment + Picture).
 * Writes standard tags directly inside audio files so WhatsApp, Android MediaStore,
 * and external players display locked song info and album artwork automatically.
 */
public final class AudioTagWriter {

    public static class TagMetadata {
        public String title = "";
        public String artist = "";
        public String albumArtist = "";
        public String album = "";
        public String grouping = "";
        public String composer = "";
        public String comments = "";
        public String genre = "";
        public String year = "";
        public String trackNumber = "";
        public String trackTotal = "";
        public String discNumber = "";
        public String discTotal = "";
        public String bpm = "";
        public boolean partOfCompilation = false;
    }

    public static class WriteOutcome {
        public boolean embeddedTagsWritten;
        public byte[] effectiveJpegArtwork;
    }

    private AudioTagWriter() {}

    public static byte[] decodeDataUrlToJpegBytes(String dataUrl) {
        if (dataUrl == null || dataUrl.trim().isEmpty()) return null;
        try {
            String raw = dataUrl.trim();
            int comma = raw.indexOf(',');
            String base64Part = (raw.startsWith("data:") && comma >= 0)
                ? raw.substring(comma + 1)
                : raw;
            byte[] rawBytes = Base64.decode(base64Part, Base64.DEFAULT);
            if (rawBytes == null || rawBytes.length == 0) return null;

            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.length, bounds);
            int maxDim = Math.max(bounds.outWidth, bounds.outHeight);

            BitmapFactory.Options decodeOpts = new BitmapFactory.Options();
            decodeOpts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            if (maxDim > 1024) {
                int sample = 1;
                while ((maxDim / sample) > 1024) sample *= 2;
                decodeOpts.inSampleSize = sample;
            }
            Bitmap bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.length, decodeOpts);
            if (bmp == null) return null;

            Bitmap scaled = null;
            try {
                Bitmap target = bmp;
                int w = bmp.getWidth();
                int h = bmp.getHeight();
                if (w > 1000 || h > 1000) {
                    float scale = Math.min(1000f / Math.max(1, w), 1000f / Math.max(1, h));
                    scaled = Bitmap.createScaledBitmap(
                        bmp,
                        Math.max(1, Math.round(w * scale)),
                        Math.max(1, Math.round(h * scale)),
                        true
                    );
                    target = scaled;
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                target.compress(Bitmap.CompressFormat.JPEG, 90, out);
                byte[] jpeg = out.toByteArray();
                return jpeg.length > 0 ? jpeg : null;
            } finally {
                if (scaled != null && scaled != bmp && !scaled.isRecycled()) {
                    scaled.recycle();
                }
                if (!bmp.isRecycled()) {
                    bmp.recycle();
                }
            }
        } catch (Exception ignored) {
            return null;
        }
    }

    public static byte[] extractExistingArtworkJpeg(File srcFile) {
        if (srcFile == null || !srcFile.exists() || srcFile.length() == 0L) return null;
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(srcFile.getAbsolutePath());
            byte[] pic = mmr.getEmbeddedPicture();
            if (pic != null && pic.length > 0) {
                return pic;
            }
        } catch (Exception ignored) {
        } finally {
            try {
                mmr.release();
            } catch (Exception ignored) {}
        }
        return null;
    }

    public static WriteOutcome writeTags(
        File srcFile,
        File dstFile,
        String fileNameHint,
        TagMetadata meta,
        byte[] newJpegArtwork,
        boolean removeArtwork
    ) {
        WriteOutcome outcome = new WriteOutcome();
        if (srcFile == null || !srcFile.exists() || srcFile.length() == 0L || dstFile == null) {
            return outcome;
        }

        byte[] effectiveArt = newJpegArtwork;
        if (effectiveArt == null && !removeArtwork) {
            effectiveArt = extractExistingArtworkJpeg(srcFile);
        }
        outcome.effectiveJpegArtwork = removeArtwork ? null : effectiveArt;

        String kind = detectContainerKind(srcFile, fileNameHint);
        try {
            boolean ok = false;
            if ("mp3".equals(kind)) {
                ok = writeMp3Tags(srcFile, dstFile, meta, outcome.effectiveJpegArtwork);
            } else if ("mp4".equals(kind)) {
                ok = writeMp4Tags(srcFile, dstFile, meta, outcome.effectiveJpegArtwork);
            } else if ("flac".equals(kind)) {
                ok = writeFlacTags(srcFile, dstFile, meta, outcome.effectiveJpegArtwork);
            }
            outcome.embeddedTagsWritten = ok && dstFile.exists() && dstFile.length() > 0L;
        } catch (Exception ignored) {
            outcome.embeddedTagsWritten = false;
        }
        return outcome;
    }

    private static String detectContainerKind(File file, String nameHint) {
        byte[] hdr = new byte[16];
        int read = 0;
        try (FileInputStream in = new FileInputStream(file)) {
            read = in.read(hdr);
        } catch (Exception ignored) {}

        if (read >= 4) {
            if (hdr[0] == 'f' && hdr[1] == 'L' && hdr[2] == 'a' && hdr[3] == 'C') {
                return "flac";
            }
            if (hdr[0] == 'I' && hdr[1] == 'D' && hdr[2] == '3') {
                return "mp3";
            }
            if (read >= 8 && hdr[4] == 'f' && hdr[5] == 't' && hdr[6] == 'y' && hdr[7] == 'p') {
                return "mp4";
            }
            if ((hdr[0] & 0xFF) == 0xFF && (hdr[1] & 0xE0) == 0xE0) {
                return "mp3";
            }
        }

        String lower = nameHint != null ? nameHint.toLowerCase(Locale.US) : file.getName().toLowerCase(Locale.US);
        if (lower.endsWith(".mp3")) return "mp3";
        if (lower.endsWith(".m4a") || lower.endsWith(".mp4") || lower.endsWith(".m4b") || lower.endsWith(".3gp")) return "mp4";
        if (lower.endsWith(".flac")) return "flac";
        return "unknown";
    }

    // =========================================================================
    // 1. MP3 ID3v2.3 Writer
    // =========================================================================

    private static boolean writeMp3Tags(
        File srcFile,
        File dstFile,
        TagMetadata meta,
        byte[] jpegArtwork
    ) throws Exception {
        long fileLen = srcFile.length();
        long audioStart = 0L;
        long audioEnd = fileLen;

        try (RandomAccessFile raf = new RandomAccessFile(srcFile, "r")) {
            if (fileLen >= 10L) {
                byte[] hdr = new byte[10];
                raf.readFully(hdr);
                if (hdr[0] == 'I' && hdr[1] == 'D' && hdr[2] == '3') {
                    int flags = hdr[5] & 0xFF;
                    int tagSize = ((hdr[6] & 0x7F) << 21)
                        | ((hdr[7] & 0x7F) << 14)
                        | ((hdr[8] & 0x7F) << 7)
                        | (hdr[9] & 0x7F);
                    long end = 10L + tagSize + ((flags & 0x10) != 0 ? 10L : 0L);
                    if (end <= fileLen) {
                        audioStart = end;
                    }
                }
            }
            if (audioEnd - audioStart >= 128L) {
                raf.seek(fileLen - 128L);
                byte[] tail = new byte[3];
                raf.readFully(tail);
                if (tail[0] == 'T' && tail[1] == 'A' && tail[2] == 'G') {
                    audioEnd = fileLen - 128L;
                }
            }
        }

        ByteArrayOutputStream frames = new ByteArrayOutputStream();
        writeId3TextFrame(frames, "TIT2", meta.title);
        writeId3TextFrame(frames, "TPE1", meta.artist);
        writeId3TextFrame(frames, "TALB", meta.album);
        writeId3TextFrame(frames, "TPE2", meta.albumArtist);
        writeId3TextFrame(frames, "TIT1", meta.grouping);
        writeId3TextFrame(frames, "TCOM", meta.composer);
        writeId3TextFrame(frames, "TCON", meta.genre);

        String yr = cleanYear(meta.year);
        if (!yr.isEmpty()) {
            writeId3TextFrame(frames, "TYER", yr);
        }
        String trck = formatSlashPair(meta.trackNumber, meta.trackTotal);
        if (!trck.isEmpty()) {
            writeId3TextFrame(frames, "TRCK", trck);
        }
        String tpos = formatSlashPair(meta.discNumber, meta.discTotal);
        if (!tpos.isEmpty()) {
            writeId3TextFrame(frames, "TPOS", tpos);
        }
        String bpmDigits = cleanIntString(meta.bpm);
        if (!bpmDigits.isEmpty()) {
            writeId3TextFrame(frames, "TBPM", bpmDigits);
        }
        if (meta.partOfCompilation) {
            writeId3TextFrame(frames, "TCMP", "1");
        }
        if (meta.comments != null && !meta.comments.trim().isEmpty()) {
            writeId3CommFrame(frames, meta.comments.trim());
        }
        if (jpegArtwork != null && jpegArtwork.length > 0) {
            writeId3ApicFrame(frames, jpegArtwork);
        }

        // Small padding block so future metadata edits are cleanly buffered
        byte[] padding = new byte[128];
        byte[] frameBytes = frames.toByteArray();
        int totalTagPayload = frameBytes.length + padding.length;

        try (BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(dstFile));
             BufferedInputStream in = new BufferedInputStream(new FileInputStream(srcFile))) {
            // ID3v2.3.0 header
            out.write('I');
            out.write('D');
            out.write('3');
            out.write(0x03);
            out.write(0x00);
            out.write(0x00);
            out.write((totalTagPayload >> 21) & 0x7F);
            out.write((totalTagPayload >> 14) & 0x7F);
            out.write((totalTagPayload >> 7) & 0x7F);
            out.write(totalTagPayload & 0x7F);
            out.write(frameBytes);
            out.write(padding);

            skipExact(in, audioStart);
            long remaining = Math.max(0L, audioEnd - audioStart);
            copyBounded(in, out, remaining);
            out.flush();
        }
        return true;
    }

    private static void writeId3TextFrame(ByteArrayOutputStream out, String frameId, String rawVal) throws Exception {
        if (rawVal == null) return;
        String val = rawVal.trim();
        if (val.isEmpty()) return;
        byte[] textBytes = val.getBytes(StandardCharsets.UTF_16LE);
        int payloadLen = 1 + 2 + textBytes.length; // encoding(0x01) + BOM(FF FE) + UTF-16LE
        out.write(frameId.getBytes(StandardCharsets.US_ASCII), 0, 4);
        writeU32BE(out, payloadLen);
        out.write(0x00);
        out.write(0x00);
        out.write(0x01);
        out.write(0xFF);
        out.write(0xFE);
        out.write(textBytes);
    }

    private static void writeId3CommFrame(ByteArrayOutputStream out, String comment) throws Exception {
        byte[] textBytes = comment.getBytes(StandardCharsets.UTF_16LE);
        // encoding(1) + "eng"(3) + empty short desc UTF16(4: FF FE 00 00) + BOM(2) + textBytes
        int payloadLen = 1 + 3 + 4 + 2 + textBytes.length;
        out.write("COMM".getBytes(StandardCharsets.US_ASCII), 0, 4);
        writeU32BE(out, payloadLen);
        out.write(0x00);
        out.write(0x00);
        out.write(0x01);
        out.write('e');
        out.write('n');
        out.write('g');
        out.write(0xFF);
        out.write(0xFE);
        out.write(0x00);
        out.write(0x00);
        out.write(0xFF);
        out.write(0xFE);
        out.write(textBytes);
    }

    private static void writeId3ApicFrame(ByteArrayOutputStream out, byte[] jpegBytes) throws Exception {
        byte[] mimeBytes = "image/jpeg".getBytes(StandardCharsets.ISO_8859_1);
        // encoding(1) + mime + 0x00 + picType(0x03 Front Cover) + descTerm(0x00) + jpeg
        int payloadLen = 1 + mimeBytes.length + 1 + 1 + 1 + jpegBytes.length;
        out.write("APIC".getBytes(StandardCharsets.US_ASCII), 0, 4);
        writeU32BE(out, payloadLen);
        out.write(0x00);
        out.write(0x00);
        out.write(0x00);
        out.write(mimeBytes);
        out.write(0x00);
        out.write(0x03);
        out.write(0x00);
        out.write(jpegBytes);
    }

    // =========================================================================
    // 2. M4A / MP4 (iTunes moov/udta/meta/ilst) Atom Writer
    // =========================================================================

    private static class Mp4TopBox {
        String type;
        long offset;
        long size;
    }

    private static boolean writeMp4Tags(
        File srcFile,
        File dstFile,
        TagMetadata meta,
        byte[] jpegArtwork
    ) throws Exception {
        long fileLen = srcFile.length();
        List<Mp4TopBox> topBoxes = new ArrayList<>();
        Mp4TopBox moovBox = null;

        try (RandomAccessFile raf = new RandomAccessFile(srcFile, "r")) {
            long pos = 0L;
            byte[] hdr = new byte[8];
            byte[] ext = new byte[8];
            while (pos + 8L <= fileLen) {
                raf.seek(pos);
                raf.readFully(hdr);
                long sz = readU32BE(hdr, 0);
                String type = new String(hdr, 4, 4, StandardCharsets.ISO_8859_1);
                if (sz == 1L) {
                    if (pos + 16L > fileLen) return false;
                    raf.readFully(ext);
                    sz = readU64BE(ext, 0);
                    if (sz < 16L) return false;
                } else if (sz == 0L) {
                    sz = fileLen - pos;
                } else if (sz < 8L) {
                    return false;
                }
                if (pos + sz > fileLen) return false;

                Mp4TopBox b = new Mp4TopBox();
                b.type = type;
                b.offset = pos;
                b.size = sz;
                topBoxes.add(b);

                if ("moof".equals(type)) {
                    // Fragmented MP4 requires segment-level sidx/moof offsets; avoid breaking
                    return false;
                }
                if ("moov".equals(type)) {
                    moovBox = b;
                }
                pos += sz;
            }
        }

        if (moovBox == null || moovBox.size > 32L * 1024L * 1024L) {
            return false;
        }

        byte[] oldMoovBytes = new byte[(int) moovBox.size];
        try (RandomAccessFile raf = new RandomAccessFile(srcFile, "r")) {
            raf.seek(moovBox.offset);
            raf.readFully(oldMoovBytes);
        }

        int oldHeaderLen = (readU32BE(oldMoovBytes, 0) == 1L) ? 16 : 8;
        byte[] newUdtaBox = buildItunesUdtaBox(oldMoovBytes, oldHeaderLen, meta, jpegArtwork);

        ByteArrayOutputStream moovBody = new ByteArrayOutputStream();
        int cursor = oldHeaderLen;
        while (cursor + 8 <= oldMoovBytes.length) {
            long cSize = readU32BE(oldMoovBytes, cursor);
            int cHdr = 8;
            if (cSize == 1L && cursor + 16 <= oldMoovBytes.length) {
                cSize = readU64BE(oldMoovBytes, cursor + 8);
                cHdr = 16;
            } else if (cSize == 0L) {
                cSize = oldMoovBytes.length - cursor;
            }
            if (cSize < cHdr || cursor + cSize > oldMoovBytes.length) break;
            String cType = new String(oldMoovBytes, cursor + 4, 4, StandardCharsets.ISO_8859_1);
            if (!"udta".equals(cType)) {
                moovBody.write(oldMoovBytes, cursor, (int) cSize);
            }
            cursor += (int) cSize;
        }
        moovBody.write(newUdtaBox);

        byte[] moovBodyBytes = moovBody.toByteArray();
        byte[] newMoovBytes = new byte[8 + moovBodyBytes.length];
        writeU32BE(newMoovBytes, 0, newMoovBytes.length);
        newMoovBytes[4] = 'm';
        newMoovBytes[5] = 'o';
        newMoovBytes[6] = 'o';
        newMoovBytes[7] = 'v';
        System.arraycopy(moovBodyBytes, 0, newMoovBytes, 8, moovBodyBytes.length);

        long oldMoovEnd = moovBox.offset + moovBox.size;
        long delta = (long) newMoovBytes.length - moovBox.size;
        if (delta != 0L) {
            shiftChunkOffsetsInContainer(newMoovBytes, 8, newMoovBytes.length, oldMoovEnd, delta);
        }

        try (BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(dstFile));
             BufferedInputStream in = new BufferedInputStream(new FileInputStream(srcFile))) {
            // Stream bytes before old moov
            copyBounded(in, out, moovBox.offset);
            // Skip old moov
            skipExact(in, moovBox.size);
            // Write updated moov
            out.write(newMoovBytes);
            // Stream remaining boxes after old moov
            copyBounded(in, out, Math.max(0L, fileLen - oldMoovEnd));
            out.flush();
        }
        return true;
    }

    private static byte[] buildItunesUdtaBox(
        byte[] oldMoovBytes,
        int oldMoovHeaderLen,
        TagMetadata meta,
        byte[] jpegArtwork
    ) throws Exception {
        ByteArrayOutputStream ilstChildren = new ByteArrayOutputStream();
        writeItunesTextAtom(ilstChildren, new byte[] { (byte) 0xA9, 'n', 'a', 'm' }, meta.title);
        writeItunesTextAtom(ilstChildren, new byte[] { (byte) 0xA9, 'A', 'R', 'T' }, meta.artist);
        writeItunesTextAtom(ilstChildren, new byte[] { (byte) 0xA9, 'a', 'l', 'b' }, meta.album);
        writeItunesTextAtom(ilstChildren, "aART".getBytes(StandardCharsets.ISO_8859_1), meta.albumArtist);
        writeItunesTextAtom(ilstChildren, new byte[] { (byte) 0xA9, 'g', 'r', 'p' }, meta.grouping);
        writeItunesTextAtom(ilstChildren, new byte[] { (byte) 0xA9, 'w', 'r', 't' }, meta.composer);
        writeItunesTextAtom(ilstChildren, new byte[] { (byte) 0xA9, 'c', 'm', 't' }, meta.comments);
        writeItunesTextAtom(ilstChildren, new byte[] { (byte) 0xA9, 'g', 'e', 'n' }, meta.genre);
        writeItunesTextAtom(ilstChildren, new byte[] { (byte) 0xA9, 'd', 'a', 'y' }, meta.year);

        int trkNum = parsePositiveInt(meta.trackNumber, 0);
        int trkTot = parsePositiveInt(meta.trackTotal, 0);
        if (trkNum > 0 || trkTot > 0) {
            byte[] trknData = new byte[] {
                0, 0,
                (byte) ((trkNum >> 8) & 0xFF), (byte) (trkNum & 0xFF),
                (byte) ((trkTot >> 8) & 0xFF), (byte) (trkTot & 0xFF),
                0, 0
            };
            writeItunesRawDataAtom(ilstChildren, "trkn".getBytes(StandardCharsets.ISO_8859_1), 0, trknData);
        }

        int dskNum = parsePositiveInt(meta.discNumber, 0);
        int dskTot = parsePositiveInt(meta.discTotal, 0);
        if (dskNum > 0 || dskTot > 0) {
            byte[] diskData = new byte[] {
                0, 0,
                (byte) ((dskNum >> 8) & 0xFF), (byte) (dskNum & 0xFF),
                (byte) ((dskTot >> 8) & 0xFF), (byte) (dskTot & 0xFF)
            };
            writeItunesRawDataAtom(ilstChildren, "disk".getBytes(StandardCharsets.ISO_8859_1), 0, diskData);
        }

        int bpmVal = parsePositiveInt(meta.bpm, 0);
        if (bpmVal > 0) {
            byte[] tmpoData = new byte[] {
                (byte) ((bpmVal >> 8) & 0xFF), (byte) (bpmVal & 0xFF)
            };
            writeItunesRawDataAtom(ilstChildren, "tmpo".getBytes(StandardCharsets.ISO_8859_1), 21, tmpoData);
        }

        if (meta.partOfCompilation) {
            writeItunesRawDataAtom(ilstChildren, "cpil".getBytes(StandardCharsets.ISO_8859_1), 21, new byte[] { 1 });
        }

        if (jpegArtwork != null && jpegArtwork.length > 0) {
            // 13 = JPEG data type per iTunes MP4 specification
            writeItunesRawDataAtom(ilstChildren, "covr".getBytes(StandardCharsets.ISO_8859_1), 13, jpegArtwork);
        }

        byte[] ilstBox = wrapAtom("ilst".getBytes(StandardCharsets.ISO_8859_1), ilstChildren.toByteArray());

        // Standard Apple iTunes metadata hdlr atom
        byte[] hdlrPayload = new byte[] {
            0, 0, 0, 0, // version + flags
            0, 0, 0, 0, // pre_defined
            'm', 'd', 'i', 'r', // handler_type
            'a', 'p', 'p', 'l', // manufacturer
            0, 0, 0, 0, // flags
            0, 0, 0, 0, // mask
            0 // empty null-terminated name
        };
        byte[] hdlrBox = wrapAtom("hdlr".getBytes(StandardCharsets.ISO_8859_1), hdlrPayload);

        ByteArrayOutputStream metaPayload = new ByteArrayOutputStream();
        metaPayload.write(new byte[] { 0, 0, 0, 0 }); // meta FullBox version/flags
        metaPayload.write(hdlrBox);
        metaPayload.write(ilstBox);
        byte[] metaBox = wrapAtom("meta".getBytes(StandardCharsets.ISO_8859_1), metaPayload.toByteArray());

        // Preserve any non-meta sibling atoms that existed in old udta
        ByteArrayOutputStream udtaPayload = new ByteArrayOutputStream();
        int cursor = oldMoovHeaderLen;
        while (cursor + 8 <= oldMoovBytes.length) {
            long cSize = readU32BE(oldMoovBytes, cursor);
            int cHdr = 8;
            if (cSize == 1L && cursor + 16 <= oldMoovBytes.length) {
                cSize = readU64BE(oldMoovBytes, cursor + 8);
                cHdr = 16;
            } else if (cSize == 0L) {
                cSize = oldMoovBytes.length - cursor;
            }
            if (cSize < cHdr || cursor + cSize > oldMoovBytes.length) break;
            String cType = new String(oldMoovBytes, cursor + 4, 4, StandardCharsets.ISO_8859_1);
            if ("udta".equals(cType)) {
                int inner = cursor + cHdr;
                int uEnd = cursor + (int) cSize;
                while (inner + 8 <= uEnd) {
                    long iSize = readU32BE(oldMoovBytes, inner);
                    int iHdr = 8;
                    if (iSize == 1L && inner + 16 <= uEnd) {
                        iSize = readU64BE(oldMoovBytes, inner + 8);
                        iHdr = 16;
                    } else if (iSize == 0L) {
                        iSize = uEnd - inner;
                    }
                    if (iSize < iHdr || inner + iSize > uEnd) break;
                    String iType = new String(oldMoovBytes, inner + 4, 4, StandardCharsets.ISO_8859_1);
                    if (!"meta".equals(iType)) {
                        udtaPayload.write(oldMoovBytes, inner, (int) iSize);
                    }
                    inner += (int) iSize;
                }
            }
            cursor += (int) cSize;
        }
        udtaPayload.write(metaBox);
        return wrapAtom("udta".getBytes(StandardCharsets.ISO_8859_1), udtaPayload.toByteArray());
    }

    private static void writeItunesTextAtom(ByteArrayOutputStream out, byte[] type4, String rawVal) throws Exception {
        if (rawVal == null) return;
        String val = rawVal.trim();
        if (val.isEmpty()) return;
        byte[] utf8 = val.getBytes(StandardCharsets.UTF_8);
        writeItunesRawDataAtom(out, type4, 1, utf8);
    }

    private static void writeItunesRawDataAtom(ByteArrayOutputStream out, byte[] type4, int dataTypeFlag, byte[] valueBytes) throws Exception {
        byte[] dataPayload = new byte[8 + valueBytes.length];
        writeU32BE(dataPayload, 0, dataTypeFlag);
        writeU32BE(dataPayload, 4, 0); // locale
        System.arraycopy(valueBytes, 0, dataPayload, 8, valueBytes.length);
        byte[] dataBox = wrapAtom("data".getBytes(StandardCharsets.ISO_8859_1), dataPayload);
        byte[] itemBox = wrapAtom(type4, dataBox);
        out.write(itemBox);
    }

    private static byte[] wrapAtom(byte[] type4, byte[] payload) {
        byte[] box = new byte[8 + payload.length];
        writeU32BE(box, 0, box.length);
        System.arraycopy(type4, 0, box, 4, 4);
        System.arraycopy(payload, 0, box, 8, payload.length);
        return box;
    }

    private static void shiftChunkOffsetsInContainer(
        byte[] buf,
        int start,
        int end,
        long thresholdOffset,
        long delta
    ) {
        int pos = start;
        while (pos + 8 <= end) {
            long sz = readU32BE(buf, pos);
            int hdr = 8;
            if (sz == 1L && pos + 16 <= end) {
                sz = readU64BE(buf, pos + 8);
                hdr = 16;
            } else if (sz == 0L) {
                sz = end - pos;
            }
            if (sz < hdr || pos + sz > end) break;
            String type = new String(buf, pos + 4, 4, StandardCharsets.ISO_8859_1);
            int boxEnd = pos + (int) sz;

            if ("stco".equals(type)) {
                if (pos + hdr + 8 <= boxEnd) {
                    int count = (int) readU32BE(buf, pos + hdr + 4);
                    int arrStart = pos + hdr + 8;
                    for (int i = 0; i < count && arrStart + (i * 4) + 4 <= boxEnd; i++) {
                        int offIdx = arrStart + (i * 4);
                        long val = readU32BE(buf, offIdx);
                        if (val >= thresholdOffset) {
                            writeU32BE(buf, offIdx, val + delta);
                        }
                    }
                }
            } else if ("co64".equals(type)) {
                if (pos + hdr + 8 <= boxEnd) {
                    int count = (int) readU32BE(buf, pos + hdr + 4);
                    int arrStart = pos + hdr + 8;
                    for (int i = 0; i < count && arrStart + (i * 8) + 8 <= boxEnd; i++) {
                        int offIdx = arrStart + (i * 8);
                        long val = readU64BE(buf, offIdx);
                        if (val >= thresholdOffset) {
                            writeU64BE(buf, offIdx, val + delta);
                        }
                    }
                }
            } else if ("trak".equals(type) || "mdia".equals(type) || "minf".equals(type) || "stbl".equals(type)) {
                shiftChunkOffsetsInContainer(buf, pos + hdr, boxEnd, thresholdOffset, delta);
            }
            pos = boxEnd;
        }
    }

    // =========================================================================
    // 3. FLAC Vorbis Comment + Picture Writer
    // =========================================================================

    private static boolean writeFlacTags(
        File srcFile,
        File dstFile,
        TagMetadata meta,
        byte[] jpegArtwork
    ) throws Exception {
        long fileLen = srcFile.length();
        if (fileLen < 8L) return false;

        List<byte[]> keptBlocks = new ArrayList<>();
        List<Integer> keptTypes = new ArrayList<>();
        long audioStart = 4L;

        try (RandomAccessFile raf = new RandomAccessFile(srcFile, "r")) {
            byte[] magic = new byte[4];
            raf.readFully(magic);
            if (magic[0] != 'f' || magic[1] != 'L' || magic[2] != 'a' || magic[3] != 'C') {
                return false;
            }
            boolean last = false;
            byte[] blkHdr = new byte[4];
            while (!last && raf.getFilePointer() + 4L <= fileLen) {
                raf.readFully(blkHdr);
                last = (blkHdr[0] & 0x80) != 0;
                int bType = blkHdr[0] & 0x7F;
                int bLen = ((blkHdr[1] & 0xFF) << 16) | ((blkHdr[2] & 0xFF) << 8) | (blkHdr[3] & 0xFF);
                if (raf.getFilePointer() + bLen > fileLen) return false;
                if (bType == 4 || bType == 6) {
                    raf.seek(raf.getFilePointer() + bLen);
                } else {
                    byte[] body = new byte[bLen];
                    raf.readFully(body);
                    keptTypes.add(bType);
                    keptBlocks.add(body);
                }
                audioStart = raf.getFilePointer();
            }
        }

        // Build Vorbis Comment block (type 4)
        List<String> comments = new ArrayList<>();
        addVorbisTag(comments, "TITLE", meta.title);
        addVorbisTag(comments, "ARTIST", meta.artist);
        addVorbisTag(comments, "ALBUM", meta.album);
        addVorbisTag(comments, "ALBUMARTIST", meta.albumArtist);
        addVorbisTag(comments, "GROUPING", meta.grouping);
        addVorbisTag(comments, "COMPOSER", meta.composer);
        addVorbisTag(comments, "COMMENT", meta.comments);
        addVorbisTag(comments, "GENRE", meta.genre);
        addVorbisTag(comments, "DATE", meta.year);
        addVorbisTag(comments, "TRACKNUMBER", cleanIntString(meta.trackNumber));
        addVorbisTag(comments, "TRACKTOTAL", cleanIntString(meta.trackTotal));
        addVorbisTag(comments, "DISCNUMBER", cleanIntString(meta.discNumber));
        addVorbisTag(comments, "DISCTOTAL", cleanIntString(meta.discTotal));
        addVorbisTag(comments, "BPM", cleanIntString(meta.bpm));
        if (meta.partOfCompilation) addVorbisTag(comments, "COMPILATION", "1");

        ByteArrayOutputStream vc = new ByteArrayOutputStream();
        byte[] vendor = "Mo Vibe".getBytes(StandardCharsets.UTF_8);
        writeU32LE(vc, vendor.length);
        vc.write(vendor);
        writeU32LE(vc, comments.size());
        for (String tag : comments) {
            byte[] tb = tag.getBytes(StandardCharsets.UTF_8);
            writeU32LE(vc, tb.length);
            vc.write(tb);
        }
        keptTypes.add(4);
        keptBlocks.add(vc.toByteArray());

        if (jpegArtwork != null && jpegArtwork.length > 0) {
            ByteArrayOutputStream pic = new ByteArrayOutputStream();
            writeU32BE(pic, 3); // Cover Front
            byte[] mime = "image/jpeg".getBytes(StandardCharsets.US_ASCII);
            writeU32BE(pic, mime.length);
            pic.write(mime);
            writeU32BE(pic, 0); // description length
            writeU32BE(pic, 0); // width (optional)
            writeU32BE(pic, 0); // height
            writeU32BE(pic, 0); // color depth
            writeU32BE(pic, 0); // indexed colors
            writeU32BE(pic, jpegArtwork.length);
            pic.write(jpegArtwork);
            keptTypes.add(6);
            keptBlocks.add(pic.toByteArray());
        }

        try (BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(dstFile));
             BufferedInputStream in = new BufferedInputStream(new FileInputStream(srcFile))) {
            out.write(new byte[] { 'f', 'L', 'a', 'C' });
            for (int i = 0; i < keptBlocks.size(); i++) {
                boolean isLast = (i == keptBlocks.size() - 1);
                int bType = keptTypes.get(i) & 0x7F;
                byte[] body = keptBlocks.get(i);
                out.write((isLast ? 0x80 : 0x00) | bType);
                out.write((body.length >> 16) & 0xFF);
                out.write((body.length >> 8) & 0xFF);
                out.write(body.length & 0xFF);
                out.write(body);
            }
            skipExact(in, audioStart);
            copyBounded(in, out, Math.max(0L, fileLen - audioStart));
            out.flush();
        }
        return true;
    }

    private static void addVorbisTag(List<String> list, String key, String val) {
        if (val != null && !val.trim().isEmpty()) {
            list.add(key + "=" + val.trim());
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private static String cleanYear(String raw) {
        if (raw == null) return "";
        String digits = raw.replaceAll("[^0-9]", "");
        return digits.length() >= 4 ? digits.substring(0, 4) : digits;
    }

    private static String cleanIntString(String raw) {
        if (raw == null) return "";
        return raw.replaceAll("[^0-9]", "");
    }

    private static String formatSlashPair(String primary, String total) {
        String p = cleanIntString(primary);
        String t = cleanIntString(total);
        if (p.isEmpty()) return "";
        return t.isEmpty() ? p : (p + "/" + t);
    }

    private static int parsePositiveInt(String raw, int fallback) {
        String d = cleanIntString(raw);
        if (d.isEmpty()) return fallback;
        try {
            int v = Integer.parseInt(d);
            return Math.max(0, v);
        } catch (Exception e) {
            return fallback;
        }
    }

    private static long readU32BE(byte[] b, int off) {
        return ((long) (b[off] & 0xFF) << 24)
            | ((long) (b[off + 1] & 0xFF) << 16)
            | ((long) (b[off + 2] & 0xFF) << 8)
            | ((long) (b[off + 3] & 0xFF));
    }

    private static long readU64BE(byte[] b, int off) {
        long hi = readU32BE(b, off);
        long lo = readU32BE(b, off + 4);
        return (hi << 32) | lo;
    }

    private static void writeU32BE(OutputStream out, int val) throws Exception {
        out.write((val >> 24) & 0xFF);
        out.write((val >> 16) & 0xFF);
        out.write((val >> 8) & 0xFF);
        out.write(val & 0xFF);
    }

    private static void writeU32LE(OutputStream out, int val) throws Exception {
        out.write(val & 0xFF);
        out.write((val >> 8) & 0xFF);
        out.write((val >> 16) & 0xFF);
        out.write((val >> 24) & 0xFF);
    }

    private static void writeU32BE(byte[] buf, int off, long val) {
        buf[off] = (byte) ((val >> 24) & 0xFF);
        buf[off + 1] = (byte) ((val >> 16) & 0xFF);
        buf[off + 2] = (byte) ((val >> 8) & 0xFF);
        buf[off + 3] = (byte) (val & 0xFF);
    }

    private static void writeU64BE(byte[] buf, int off, long val) {
        writeU32BE(buf, off, val >>> 32);
        writeU32BE(buf, off + 4, val & 0xFFFFFFFFL);
    }

    private static void skipExact(InputStream in, long bytes) throws Exception {
        long left = bytes;
        while (left > 0L) {
            long skipped = in.skip(left);
            if (skipped <= 0L) {
                if (in.read() == -1) break;
                left--;
            } else {
                left -= skipped;
            }
        }
    }

    private static void copyBounded(InputStream in, OutputStream out, long maxBytes) throws Exception {
        byte[] buf = new byte[65536];
        long left = maxBytes;
        while (left > 0L) {
            int want = (int) Math.min(buf.length, left);
            int n = in.read(buf, 0, want);
            if (n == -1) break;
            out.write(buf, 0, n);
            left -= n;
        }
    }
}
