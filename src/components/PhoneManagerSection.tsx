import React, { useState, useEffect, useRef } from 'react';
import {
  HardDrive,
  FolderOpen,
  ShieldCheck,
  ArrowLeft,
  ChevronRight,
  Settings,
  Copy,
  ShieldAlert,
  X,
  Loader2,
  MessageCircle,
  Share2,
  ExternalLink,
} from 'lucide-react';
import {
  AudioLibrary,
  isNativeAndroid,
  resolvePlayableAudioUrl,
} from '../plugins/audioLibrary';
import {
  AllFilesAccessStatus,
  PhoneFileItem,
  PhoneManager,
  formatBytes,
  formatShortDate,
  formatShortDateTime,
} from '../plugins/phoneManager';
import {
  CachedPhoneIndexState,
  PhoneIndexSyncMode,
  clearCachedPhoneIndex,
  getCachedPhoneIndexState,
  subscribePhoneIndexCache,
  syncCachedPhoneIndex,
} from '../utils/fileIndexCache';
import { getWebStoredEntry, triggerWebBlobDownload } from '../utils/localStorageAnalyzer';
import {
  FileTypeThumbnail,
  MediaThumbnail,
  formatVideoDurationShort,
  isImageFileItem,
  isVideoFileItem,
} from './phone-manager/MediaThumbnail';
import { StorageManagerView, StorageSubTool } from './phone-manager/StorageManagerView';
import { FileManagerView } from './phone-manager/FileManagerView';
import { PrivacyToolsView } from './phone-manager/PrivacyToolsView';

type PhoneManagerScreen = 'home' | 'storage' | 'files' | 'privacy';

interface PhoneManagerSectionProps {
  isActiveTab: boolean;
}

export const PhoneManagerSection: React.FC<PhoneManagerSectionProps> = ({
  isActiveTab,
}) => {
  const [screen, setScreen] = useState<PhoneManagerScreen>('home');
  const [storageInitialTool, setStorageInitialTool] = useState<StorageSubTool>('analyzer');
  const [indexState, setIndexState] = useState<CachedPhoneIndexState>(() =>
    getCachedPhoneIndexState()
  );
  const [allFilesStatus, setAllFilesStatus] = useState<AllFilesAccessStatus | null>(null);
  const [allFilesDismissed, setAllFilesDismissed] = useState(false);
  const [permissionRefreshKey, setPermissionRefreshKey] = useState(0);
  const lastAllFilesGrantedRef = useRef<boolean | null>(null);
  const [recentPreviewItem, setRecentPreviewItem] = useState<PhoneFileItem | null>(null);
  const [recentPreviewUrl, setRecentPreviewUrl] = useState<string>('');
  const [recentPreviewLoading, setRecentPreviewLoading] = useState(false);

  const summary = indexState.summary;

  useEffect(() => {
    const unsubIndex = subscribePhoneIndexCache((next) => {
      setIndexState(next);
    });
    return () => {
      unsubIndex();
    };
  }, []);

  useEffect(() => {
    if (!recentPreviewItem) {
      setRecentPreviewUrl('');
      setRecentPreviewLoading(false);
      return;
    }
    let cancelled = false;
    let createdBlobUrl = '';
    const mediaKind = isVideoFileItem(recentPreviewItem) ? 'video' : 'image';
    setRecentPreviewLoading(true);
    setRecentPreviewUrl('');

    const resolvePreview = async () => {
      try {
        if (!isNativeAndroid()) {
          const entry = getWebStoredEntry(recentPreviewItem.id);
          if (entry && !cancelled) {
            createdBlobUrl = URL.createObjectURL(entry.file);
            setRecentPreviewUrl(createdBlobUrl);
          }
          return;
        }
        const prepared = await AudioLibrary.prepareMediaFile({
          uri: recentPreviewItem.uri,
          displayName: recentPreviewItem.name,
          mediaKind,
          keepAlive: true,
        });
        if (!cancelled) {
          setRecentPreviewUrl(resolvePlayableAudioUrl(prepared));
        }
      } catch {
        if (!cancelled) setRecentPreviewUrl('');
      } finally {
        if (!cancelled) setRecentPreviewLoading(false);
      }
    };

    void resolvePreview();
    return () => {
      cancelled = true;
      if (createdBlobUrl) URL.revokeObjectURL(createdBlobUrl);
    };
  }, [recentPreviewItem]);

  const handleOpenRecentItem = async (item: PhoneFileItem) => {
    if (isImageFileItem(item) || isVideoFileItem(item)) {
      setRecentPreviewItem(item);
      return;
    }
    try {
      if (isNativeAndroid()) {
        await PhoneManager.openFileItem({ uri: item.uri, mimeType: item.mimeType });
      } else {
        const entry = getWebStoredEntry(item.id);
        if (entry) triggerWebBlobDownload(entry.file, item.name);
      }
    } catch {
      // ignore unavailable viewer error
    }
  };

  const handleShareRecentItem = async (item: PhoneFileItem) => {
    try {
      if (isNativeAndroid()) {
        await PhoneManager.shareFileItem({
          uri: item.uri,
          mimeType: item.mimeType,
          title: `Share ${item.name}`,
        });
      } else {
        const entry = getWebStoredEntry(item.id);
        if (entry && navigator.share) {
          await navigator.share({ title: item.name, files: [entry.file] });
        } else if (entry) {
          triggerWebBlobDownload(entry.file, item.name);
        }
      }
    } catch {
      // ignore cancelled share
    }
  };

  const refreshSummary = async (modeOrForce: PhoneIndexSyncMode | boolean = 'cached') => {
    try {
      await syncCachedPhoneIndex(modeOrForce);
    } catch {
      // ignore initial read error until permission granted
    }
  };

  const syncAllFilesStatus = async () => {
    if (!isNativeAndroid()) return;
    try {
      const status = await PhoneManager.getAllFilesAccessStatus();
      setAllFilesStatus(status);
      const prev = lastAllFilesGrantedRef.current;
      lastAllFilesGrantedRef.current = status.granted;
      if (status.granted && prev === false) {
        clearCachedPhoneIndex();
        setPermissionRefreshKey((k) => k + 1);
        await refreshSummary('full');
      }
    } catch {
      // keep UI responsive even if check fails
    }
  };

  const handleRequestAllFilesAccess = async () => {
    if (!isNativeAndroid()) return;
    try {
      const res = await PhoneManager.requestAllFilesAccess();
      setAllFilesStatus(res);
      const prev = lastAllFilesGrantedRef.current;
      lastAllFilesGrantedRef.current = res.granted;
      if (res.granted && prev !== true) {
        clearCachedPhoneIndex();
        setPermissionRefreshKey((k) => k + 1);
        await refreshSummary('full');
      }
    } catch {
      // Permission denial or canceled settings flow should never crash
    }
  };

  useEffect(() => {
    if (!isNativeAndroid()) return;
    let allFilesHandle: { remove: () => Promise<void> } | null = null;

    void PhoneManager.addListener('allFilesAccessChanged', (ev) => {
      setAllFilesStatus((prev) => ({
        granted: ev.granted,
        supported: prev?.supported ?? ev.sdkInt >= 30,
        hasMediaRead: ev.hasMediaRead,
        sdkInt: ev.sdkInt,
      }));
      const prev = lastAllFilesGrantedRef.current;
      lastAllFilesGrantedRef.current = ev.granted;
      if (ev.granted && prev !== true) {
        clearCachedPhoneIndex();
        setPermissionRefreshKey((k) => k + 1);
        void refreshSummary('full');
      }
    }).then((h) => {
      allFilesHandle = h;
    });

    const handleResumeCheck = () => {
      if (typeof document !== 'undefined' && document.hidden) return;
      void syncAllFilesStatus();
    };
    document.addEventListener('visibilitychange', handleResumeCheck);
    window.addEventListener('focus', handleResumeCheck);

    return () => {
      if (allFilesHandle) void allFilesHandle.remove();
      document.removeEventListener('visibilitychange', handleResumeCheck);
      window.removeEventListener('focus', handleResumeCheck);
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  useEffect(() => {
    const handleMediaRefresh = () => {
      if (isActiveTab) {
        void syncAllFilesStatus();
        const idx = getCachedPhoneIndexState();
        if (!idx.ready || Date.now() - idx.indexedAt > 4000) {
          void refreshSummary(idx.ready ? 'incremental' : 'cached');
        }
      }
    };
    window.addEventListener('movibe:media-refresh', handleMediaRefresh);
    return () => {
      window.removeEventListener('movibe:media-refresh', handleMediaRefresh);
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [isActiveTab]);

  useEffect(() => {
    if (isActiveTab) {
      void syncAllFilesStatus();
      const idx = getCachedPhoneIndexState();
      if (!idx.ready) {
        void refreshSummary('cached');
      } else if (Date.now() - idx.indexedAt > 15000) {
        void refreshSummary('incremental');
      }
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [isActiveTab]);

  const allFilesGranted = Boolean(allFilesStatus?.granted ?? summary?.hasAllFilesAccess);

  const openStorageTool = (tool: StorageSubTool) => {
    setStorageInitialTool(tool);
    setScreen('storage');
  };

  const usedPercent =
    summary && summary.totalBytes > 0
      ? Math.min(100, Math.round((summary.usedBytes / summary.totalBytes) * 100))
      : 0;

  const toolCards: Array<{
    id: Exclude<PhoneManagerScreen, 'home'>;
    title: string;
    description: string;
    metric: string;
    icon: React.ReactNode;
    accentBg: string;
  }> = [
    {
      id: 'storage',
      title: 'Storage Manager',
      description: 'Browse Photos, Videos, Audio, Documents & Downloads, find duplicates & clean WhatsApp',
      metric: summary && summary.totalBytes > 0 ? `${usedPercent}% used` : 'Local Storage',
      icon: <HardDrive className="w-5 h-5 text-emerald-600 dark:text-emerald-400" />,
      accentBg: 'bg-emerald-500/10 border-emerald-500/20',
    },
    {
      id: 'files',
      title: 'File Manager',
      description: 'Browse Internal, SD Card & SAF folders, search, move/copy, ZIP compress & extract',
      metric: summary
        ? `${Object.values(summary.categories).reduce((s, c) => s + c.count, 0).toLocaleString()} indexed`
        : 'Folders & Files',
      icon: <FolderOpen className="w-5 h-5 text-amber-600 dark:text-amber-400" />,
      accentBg: 'bg-amber-500/10 border-amber-500/20',
    },
    {
      id: 'privacy',
      title: 'Privacy Tools',
      description: 'Mic, Camera, Location & Notification permission shortcuts, clipboard clear & safe guidance',
      metric: 'Controls & Info',
      icon: <ShieldCheck className="w-5 h-5 text-violet-600 dark:text-violet-400" />,
      accentBg: 'bg-violet-500/10 border-violet-500/20',
    },
  ];

  const screenTitle =
    screen === 'storage'
      ? 'Storage Manager'
      : screen === 'files'
        ? 'File Manager'
        : screen === 'privacy'
          ? 'Privacy Tools'
          : 'Phone Manager';

  return (
    <div className="space-y-5">
      {/* Header Bar */}
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex items-center gap-3">
          {screen !== 'home' && (
            <button
              type="button"
              onClick={() => setScreen('home')}
              className="p-2 rounded-xl bg-white dark:bg-slate-900 border border-slate-200 dark:border-slate-800 text-slate-700 dark:text-slate-200 hover:border-emerald-500/40 cursor-pointer"
              aria-label="Back to Phone Manager Dashboard"
            >
              <ArrowLeft className="w-4 h-4" />
            </button>
          )}
          <div>
            <h2 className="text-xl sm:text-2xl font-extrabold tracking-tight text-slate-900 dark:text-white">
              {screenTitle}
            </h2>
            <p className="text-xs text-slate-500 dark:text-slate-400">
              Manage device storage, local files, and privacy shortcuts in one workspace
            </p>
          </div>
        </div>
      </div>

      {/* PHONE MANAGER HOME DASHBOARD */}
      {screen === 'home' && (
        <div className="space-y-5">
          {isNativeAndroid() && indexState.isIndexing && (
            <div className="bg-emerald-500/10 border border-emerald-500/25 rounded-2xl px-4 py-3 flex items-center gap-3">
              <Loader2 className="w-4 h-4 text-emerald-600 dark:text-emerald-400 animate-spin shrink-0" />
              <p className="text-xs text-slate-700 dark:text-slate-200 font-medium">
                Indexing accessible device files once so Folders, Images, Videos, Audio, Documents & Downloads open instantly...
              </p>
            </div>
          )}

          {isNativeAndroid() && allFilesStatus && !allFilesStatus.granted && !allFilesDismissed && (
            <div className="bg-amber-500/10 border border-amber-500/30 rounded-2xl p-4 flex flex-wrap items-start justify-between gap-3">
              <div className="flex items-start gap-3 min-w-0 flex-1">
                <div className="p-2 rounded-xl bg-amber-500/15 text-amber-600 dark:text-amber-400 shrink-0">
                  <ShieldAlert className="w-4 h-4" />
                </div>
                <div className="space-y-1 min-w-0">
                  <p className="text-xs sm:text-sm font-bold text-slate-900 dark:text-white">
                    Allow All Files Access for full Storage & File Manager scans
                  </p>
                  <p className="text-[11px] text-slate-600 dark:text-slate-300 leading-relaxed">
                    Enables scanning shared internal storage & SD card folders, Downloads, WhatsApp media cleanup, duplicate hashing, and rename/move/delete actions. Private app directories (/Android/data, /Android/obb) and protected WhatsApp databases remain restricted by Android, and you can still use SAF folder access if you decline.
                  </p>
                </div>
              </div>
              <div className="flex items-center gap-2 shrink-0">
                <button
                  type="button"
                  onClick={() => void handleRequestAllFilesAccess()}
                  className="px-3.5 py-2 rounded-xl bg-amber-600 hover:bg-amber-500 text-white text-xs font-semibold cursor-pointer"
                >
                  Allow All Files Access
                </button>
                <button
                  type="button"
                  onClick={() => setAllFilesDismissed(true)}
                  className="p-2 rounded-xl bg-white/70 dark:bg-slate-900/70 border border-slate-200 dark:border-slate-800 text-slate-500 hover:text-slate-800 dark:hover:text-slate-200 cursor-pointer"
                  aria-label="Dismiss All Files Access notice"
                >
                  <X className="w-3.5 h-3.5" />
                </button>
              </div>
            </div>
          )}

          {/* Quick Status Summary Row */}
          <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
            <div className="bg-white dark:bg-slate-900 border border-slate-200 dark:border-slate-800 rounded-2xl p-4 space-y-2">
              <div className="flex items-center justify-between text-xs">
                <span className="font-semibold text-slate-500 dark:text-slate-400">
                  Storage Used
                </span>
                <span className="font-mono font-bold text-emerald-600 dark:text-emerald-400">
                  {summary && summary.totalBytes > 0 ? `${usedPercent}%` : '—'}
                </span>
              </div>
              <p className="text-sm font-bold text-slate-900 dark:text-white">
                {summary ? `${formatBytes(summary.availableBytes)} free` : 'Tap Storage Manager'}
              </p>
              <div className="h-2 rounded-full bg-slate-100 dark:bg-slate-800 overflow-hidden">
                <div
                  className="h-full bg-emerald-500 rounded-full"
                  style={{ width: `${usedPercent}%` }}
                />
              </div>
            </div>

            <div className="bg-white dark:bg-slate-900 border border-slate-200 dark:border-slate-800 rounded-2xl p-4 space-y-2">
              <span className="text-xs font-semibold text-slate-500 dark:text-slate-400 block">
                Quick Privacy & Cleanup Shortcuts
              </span>
              <div className="flex flex-wrap gap-1.5">
                <button
                  type="button"
                  onClick={() => openStorageTool('duplicates')}
                  className="px-2.5 py-1 rounded-lg bg-slate-100 dark:bg-slate-800 text-[11px] font-semibold flex items-center gap-1 cursor-pointer"
                >
                  <Copy className="w-3 h-3 text-emerald-600" />
                  <span>Duplicates</span>
                </button>
                <button
                  type="button"
                  onClick={() => openStorageTool('whatsapp')}
                  className="px-2.5 py-1 rounded-lg bg-slate-100 dark:bg-slate-800 text-[11px] font-semibold flex items-center gap-1 cursor-pointer"
                >
                  <MessageCircle className="w-3 h-3 text-emerald-500" />
                  <span>WhatsApp</span>
                </button>
                <button
                  type="button"
                  onClick={() => setScreen('privacy')}
                  className="px-2.5 py-1 rounded-lg bg-slate-100 dark:bg-slate-800 text-[11px] font-semibold flex items-center gap-1 cursor-pointer"
                >
                  <Settings className="w-3 h-3 text-violet-500" />
                  <span>Permissions</span>
                </button>
              </div>
            </div>
          </div>

          {/* Main Tool Cards */}
          <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 gap-3.5">
            {toolCards.map((card) => (
              <button
                key={card.id}
                type="button"
                onClick={() => {
                  if (card.id === 'storage') setStorageInitialTool('analyzer');
                  setScreen(card.id);
                }}
                className="bg-white dark:bg-slate-900 border border-slate-200 dark:border-slate-800 hover:border-emerald-500/50 rounded-2xl p-4 sm:p-5 text-left transition-all shadow-sm hover:shadow-md flex items-start justify-between gap-3 cursor-pointer"
              >
                <div className="flex items-start gap-3.5 min-w-0">
                  <div className={`p-3 rounded-2xl border shrink-0 ${card.accentBg}`}>
                    {card.icon}
                  </div>
                  <div className="space-y-1 min-w-0">
                    <div className="flex items-center gap-2 flex-wrap">
                      <h3 className="text-sm sm:text-base font-bold text-slate-900 dark:text-white">
                        {card.title}
                      </h3>
                      <span className="px-2 py-0.5 rounded-md bg-slate-100 dark:bg-slate-800 text-[10px] font-mono font-semibold text-slate-600 dark:text-slate-300">
                        {card.metric}
                      </span>
                    </div>
                    <p className="text-xs text-slate-500 dark:text-slate-400 leading-relaxed">
                      {card.description}
                    </p>
                  </div>
                </div>
                <ChevronRight className="w-4 h-4 text-slate-400 shrink-0 mt-1" />
              </button>
            ))}
          </div>

          {/* Recent Accessible Files */}
          <div className="bg-white dark:bg-slate-900 border border-slate-200 dark:border-slate-800 rounded-2xl p-4 sm:p-5 space-y-3">
            <div className="flex items-center justify-between">
              <h3 className="text-sm font-bold text-slate-900 dark:text-white">
                Recent Files
              </h3>
              <button
                type="button"
                onClick={() => setScreen('files')}
                className="text-xs font-semibold text-emerald-600 dark:text-emerald-400 cursor-pointer hover:underline"
              >
                Browse All &rarr;
              </button>
            </div>
            {!summary || summary.recentFiles.length === 0 ? (
              <p className="text-xs text-slate-500 dark:text-slate-400 py-2">
                {isNativeAndroid()
                  ? 'Grant media storage access inside Storage Manager or File Manager to display recent device files.'
                  : 'Select a local folder or files inside Storage Manager or File Manager to view recent local files.'}
              </p>
            ) : (
              <div className="divide-y divide-slate-100 dark:divide-slate-800">
                {summary.recentFiles.slice(0, 8).map((f) => {
                  const durLabel = isVideoFileItem(f) ? formatVideoDurationShort(f.durationMs) : '';
                  const metaLine = [
                    f.category,
                    f.dateModified > 0 ? formatShortDateTime(f.dateModified) : formatShortDate(f.dateModified),
                    ...(durLabel ? [durLabel] : []),
                  ].join(' · ');
                  return (
                    <button
                      key={f.uri}
                      type="button"
                      onClick={() => void handleOpenRecentItem(f)}
                      className="w-full py-2.5 flex items-center justify-between gap-3 text-left hover:bg-slate-50 dark:hover:bg-slate-950/40 px-1 rounded-xl cursor-pointer transition-colors"
                    >
                      <div className="flex items-center gap-3 min-w-0">
                        <FileTypeThumbnail item={f} className="w-11 h-11 rounded-xl" />
                        <div className="min-w-0">
                          <p className="text-xs font-semibold text-slate-900 dark:text-slate-100 truncate">
                            {f.name}
                          </p>
                          <p className="text-[11px] text-slate-500 dark:text-slate-400 truncate">
                            {metaLine}
                          </p>
                        </div>
                      </div>
                      <span className="text-xs font-mono font-semibold text-slate-700 dark:text-slate-300 shrink-0">
                        {formatBytes(f.size)}
                      </span>
                    </button>
                  );
                })}
              </div>
            )}
          </div>
        </div>
      )}

      {screen === 'storage' && (
        <StorageManagerView
          initialTool={storageInitialTool}
          summary={summary}
          onRefreshSummary={(forceFull) => refreshSummary(forceFull ? 'full' : 'incremental')}
          allFilesGranted={allFilesGranted}
          onRequestAllFilesAccess={handleRequestAllFilesAccess}
          refreshKey={permissionRefreshKey}
        />
      )}

      {screen === 'files' && (
        <FileManagerView
          onStorageMutated={() => refreshSummary('incremental')}
          allFilesGranted={allFilesGranted}
          onRequestAllFilesAccess={handleRequestAllFilesAccess}
          refreshKey={permissionRefreshKey}
        />
      )}

      {screen === 'privacy' && <PrivacyToolsView />}

      {/* Recent Files Photo / Video Preview Lightbox */}
      {recentPreviewItem && (
        <div className="fixed inset-0 z-50 bg-black/95 text-white flex flex-col">
          <div className="flex items-center justify-between gap-3 px-4 py-3 border-b border-white/10">
            <button
              type="button"
              onClick={() => setRecentPreviewItem(null)}
              className="w-10 h-10 rounded-full bg-white/10 hover:bg-white/20 flex items-center justify-center cursor-pointer shrink-0"
              aria-label="Close preview"
            >
              <X className="w-5 h-5" />
            </button>
            <div className="min-w-0 flex-1 text-center">
              <p className="text-xs sm:text-sm font-semibold truncate">{recentPreviewItem.name}</p>
              <p className="text-[11px] text-white/65 tabular-nums truncate">
                {formatBytes(recentPreviewItem.size)}
                {recentPreviewItem.dateModified > 0 ? ` · ${formatShortDate(recentPreviewItem.dateModified)}` : ''}
              </p>
            </div>
            <div className="flex items-center gap-1.5 shrink-0">
              <button
                type="button"
                onClick={() => void handleShareRecentItem(recentPreviewItem)}
                className="w-9 h-9 rounded-full bg-white/10 hover:bg-white/20 flex items-center justify-center cursor-pointer"
                title="Share"
                aria-label="Share"
              >
                <Share2 className="w-4 h-4" />
              </button>
              <button
                type="button"
                onClick={() =>
                  isNativeAndroid() &&
                  void PhoneManager.openFileItem({
                    uri: recentPreviewItem.uri,
                    mimeType: recentPreviewItem.mimeType,
                  })
                }
                className="w-9 h-9 rounded-full bg-white/10 hover:bg-white/20 flex items-center justify-center cursor-pointer"
                title="Open with external app"
                aria-label="Open with external app"
              >
                <ExternalLink className="w-4 h-4" />
              </button>
            </div>
          </div>

          <div className="relative flex-1 min-h-0 flex items-center justify-center p-2 sm:p-6">
            {recentPreviewLoading ? (
              <div className="flex flex-col items-center gap-2 text-xs text-white/75">
                <Loader2 className="w-7 h-7 animate-spin text-emerald-400" />
                <span>Loading preview...</span>
              </div>
            ) : recentPreviewUrl ? (
              isVideoFileItem(recentPreviewItem) ? (
                <video
                  key={recentPreviewUrl}
                  src={recentPreviewUrl}
                  controls
                  autoPlay
                  playsInline
                  className="max-w-full max-h-full rounded-xl bg-black"
                />
              ) : (
                <img
                  key={recentPreviewUrl}
                  src={recentPreviewUrl}
                  alt={recentPreviewItem.name}
                  referrerPolicy="no-referrer"
                  className="max-w-full max-h-full object-contain rounded-lg"
                />
              )
            ) : (
              <div className="w-48 h-48 rounded-2xl overflow-hidden border border-white/15">
                <MediaThumbnail item={recentPreviewItem} iconSizeClass="w-12 h-12" />
              </div>
            )}
          </div>
        </div>
      )}
    </div>
  );
};
