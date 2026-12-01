import React, { useState, useEffect, useRef } from 'react';
import {
  HardDrive,
  Copy,
  FileWarning,
  MessageCircle,
  Download,
  Image as ImageIcon,
  Film,
  Music,
  FileText,
  FolderArchive,
  Trash2,
  FolderOpen,
  RefreshCw,
  CheckSquare,
  Square,
  ShieldAlert,
  ArrowLeft,
  ChevronLeft,
  ChevronRight,
  Search,
  LayoutGrid,
  List as ListIcon,
  Share2,
  ExternalLink,
  AlertCircle,
  CheckCircle2,
  Loader2,
  Play,
  Check,
  X,
} from 'lucide-react';
import {
  AudioLibrary,
  isNativeAndroid,
  resolvePlayableAudioUrl,
} from '../../plugins/audioLibrary';
import {
  AudioCoverThumbnail,
  DocumentBadgeTile,
  FileTypeThumbnail,
  MediaThumbnail,
  PdfThumbnail,
  formatVideoDurationShort,
  isAudioFileItem,
  isImageFileItem,
  isPdfFileItem,
  isVideoFileItem,
} from './MediaThumbnail';
import {
  DuplicateGroup,
  PhoneFileItem,
  PhoneManager,
  StorageCategoryKey,
  StorageSummaryResult,
  formatBytes,
  formatShortDate,
  formatShortDateTime,
} from '../../plugins/phoneManager';
import {
  CachedPhoneIndexState,
  getCachedCategoryItems,
  getCachedDuplicates,
  getCachedLargeFiles,
  getCachedPhoneIndexState,
  hasCachedPhoneIndex,
  subscribePhoneIndexCache,
  syncCachedPhoneIndex,
  updateCachedDuplicates,
} from '../../utils/fileIndexCache';
import {
  classifyWhatsAppWebCategory,
  deleteWebItems,
  findWebDuplicates,
  getAllWebFileItems,
  getWebStoredEntry,
  ingestWebFileList,
  pickWebFolderForWorkspace,
  triggerWebBlobDownload,
} from '../../utils/localStorageAnalyzer';

export type StorageSubTool =
  | 'analyzer'
  | 'duplicates'
  | 'large'
  | 'whatsapp'
  | 'downloads';

interface StorageManagerViewProps {
  initialTool?: StorageSubTool;
  summary: StorageSummaryResult | null;
  onRefreshSummary: (forceFull?: boolean) => Promise<void>;
  allFilesGranted?: boolean;
  onRequestAllFilesAccess?: () => Promise<void>;
  refreshKey?: number;
}

const CATEGORY_META: Array<{
  key: StorageCategoryKey;
  label: string;
  barColor: string;
  badgeColor: string;
  iconBg: string;
  icon: React.ComponentType<{ className?: string }>;
}> = [
  {
    key: 'images',
    label: 'Images',
    barColor: 'bg-emerald-500',
    badgeColor: 'text-emerald-600 dark:text-emerald-400',
    iconBg: 'bg-emerald-500/12 text-emerald-600 dark:text-emerald-400',
    icon: ImageIcon,
  },
  {
    key: 'videos',
    label: 'Videos',
    barColor: 'bg-cyan-500',
    badgeColor: 'text-cyan-600 dark:text-cyan-400',
    iconBg: 'bg-cyan-500/12 text-cyan-600 dark:text-cyan-400',
    icon: Film,
  },
  {
    key: 'audio',
    label: 'Audio',
    barColor: 'bg-violet-500',
    badgeColor: 'text-violet-600 dark:text-violet-400',
    iconBg: 'bg-violet-500/12 text-violet-600 dark:text-violet-400',
    icon: Music,
  },
  {
    key: 'documents',
    label: 'Documents',
    barColor: 'bg-amber-500',
    badgeColor: 'text-amber-600 dark:text-amber-400',
    iconBg: 'bg-amber-500/12 text-amber-600 dark:text-amber-400',
    icon: FileText,
  },
  {
    key: 'downloads',
    label: 'Downloads',
    barColor: 'bg-blue-500',
    badgeColor: 'text-blue-600 dark:text-blue-400',
    iconBg: 'bg-blue-500/12 text-blue-600 dark:text-blue-400',
    icon: Download,
  },
  {
    key: 'other',
    label: 'Other Files',
    barColor: 'bg-slate-400',
    badgeColor: 'text-slate-600 dark:text-slate-400',
    iconBg: 'bg-slate-500/12 text-slate-600 dark:text-slate-400',
    icon: FolderArchive,
  },
];

export const StorageManagerView: React.FC<StorageManagerViewProps> = ({
  initialTool = 'analyzer',
  summary,
  onRefreshSummary,
  allFilesGranted = false,
  onRequestAllFilesAccess,
  refreshKey = 0,
}) => {
  const [activeTool, setActiveTool] = useState<StorageSubTool>(initialTool);
  const [browsingCategory, setBrowsingCategory] = useState<StorageCategoryKey | null>(null);
  const [categoryItems, setCategoryItems] = useState<PhoneFileItem[]>([]);
  const [categorySearch, setCategorySearch] = useState('');
  const [categorySort, setCategorySort] = useState<'date' | 'name' | 'size' | 'type'>('date');
  const [categoryLayout, setCategoryLayout] = useState<'auto' | 'grid' | 'list'>('auto');

  const [isLoading, setIsLoading] = useState(false);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);
  const [statusMsg, setStatusMsg] = useState<string | null>(null);

  // Tool states
  const [dupGroups, setDupGroups] = useState<DuplicateGroup[]>([]);
  const [dupWastedBytes, setDupWastedBytes] = useState(0);
  const [largeFiles, setLargeFiles] = useState<PhoneFileItem[]>([]);
  const [largeMinMb, setLargeMinMb] = useState<number>(10);
  const [largeCategory, setLargeCategory] = useState<string>('all');
  const [whatsappFiles, setWhatsappFiles] = useState<PhoneFileItem[]>([]);
  const [waFilter, setWaFilter] = useState<string>('all');
  const [waRequiresSafHint, setWaRequiresSafHint] = useState(false);
  const [downloadsFiles, setDownloadsFiles] = useState<PhoneFileItem[]>([]);
  const [dlSortBy, setDlSortBy] = useState<'size_desc' | 'date_desc' | 'date_asc'>('size_desc');
  const [dlFilter, setDlFilter] = useState<string>('all');

  // Multi-select & Confirmation dialog
  const [selectedUris, setSelectedUris] = useState<Set<string>>(new Set());
  const [confirmDeleteItems, setConfirmDeleteItems] = useState<{
    items: PhoneFileItem[];
    warningText: string;
  } | null>(null);

  // Lightbox Preview
  const [previewItem, setPreviewItem] = useState<PhoneFileItem | null>(null);
  const [previewPool, setPreviewPool] = useState<PhoneFileItem[]>([]);
  const [previewSrcUrl, setPreviewSrcUrl] = useState<string>('');
  const [previewLoading, setPreviewLoading] = useState(false);

  const webFolderInputRef = useRef<HTMLInputElement | null>(null);
  const [indexState, setIndexState] = useState<CachedPhoneIndexState>(() =>
    getCachedPhoneIndexState()
  );

  useEffect(() => {
    return subscribePhoneIndexCache((next) => {
      setIndexState(next);
    });
  }, []);

  useEffect(() => {
    setActiveTool(initialTool);
    if (initialTool !== 'analyzer') {
      setBrowsingCategory(null);
    }
  }, [initialTool]);

  useEffect(() => {
    setSelectedUris(new Set());
    setErrorMsg(null);
    setStatusMsg(null);
    if (activeTool === 'analyzer' && browsingCategory) {
      void loadCategoryBrowser(browsingCategory);
    }
    if (activeTool === 'duplicates') void runDuplicateScan(false);
    if (activeTool === 'large') void runLargeScan(largeMinMb, largeCategory);
    if (activeTool === 'whatsapp') void runWhatsAppScan();
    if (activeTool === 'downloads') void runDownloadsScan();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [activeTool, browsingCategory, indexState.ready, indexState.indexedAt, indexState.duplicatesReady]);

  useEffect(() => {
    if (!refreshKey || refreshKey <= 0) return;
    if (activeTool === 'analyzer') {
      void onRefreshSummary();
      if (browsingCategory) void loadCategoryBrowser(browsingCategory);
    }
    if (activeTool === 'duplicates') void runDuplicateScan(true);
    if (activeTool === 'large') void runLargeScan(largeMinMb, largeCategory);
    if (activeTool === 'whatsapp') void runWhatsAppScan();
    if (activeTool === 'downloads') void runDownloadsScan();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [refreshKey]);

  useEffect(() => {
    const onAutoRefresh = () => {
      if (activeTool === 'analyzer' && browsingCategory) {
        void loadCategoryBrowser(browsingCategory);
      } else if (activeTool === 'large') {
        void runLargeScan(largeMinMb, largeCategory);
      } else if (activeTool === 'whatsapp') {
        void runWhatsAppScan();
      } else if (activeTool === 'downloads') {
        void runDownloadsScan();
      }
    };
    window.addEventListener('movibe:media-refresh', onAutoRefresh);
    return () => {
      window.removeEventListener('movibe:media-refresh', onAutoRefresh);
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [activeTool, browsingCategory, largeMinMb, largeCategory]);

  useEffect(() => {
    if (!previewItem) {
      setPreviewSrcUrl('');
      setPreviewLoading(false);
      return;
    }

    let cancelled = false;
    let createdBlobUrl = '';
    const mediaKind = isVideoFileItem(previewItem) ? 'video' : 'image';
    setPreviewLoading(true);
    setPreviewSrcUrl('');

    const resolveFullMedia = async () => {
      try {
        if (!isNativeAndroid()) {
          const entry = getWebStoredEntry(previewItem.id);
          if (entry && !cancelled) {
            createdBlobUrl = URL.createObjectURL(entry.file);
            setPreviewSrcUrl(createdBlobUrl);
          }
          return;
        }
        const prepared = await AudioLibrary.prepareMediaFile({
          uri: previewItem.uri,
          displayName: previewItem.name,
          mediaKind,
          keepAlive: true,
        });
        if (!cancelled) {
          setPreviewSrcUrl(resolvePlayableAudioUrl(prepared));
        }
      } catch {
        if (!cancelled) setPreviewSrcUrl('');
      } finally {
        if (!cancelled) setPreviewLoading(false);
      }
    };

    void resolveFullMedia();
    return () => {
      cancelled = true;
      if (createdBlobUrl) URL.revokeObjectURL(createdBlobUrl);
    };
  }, [previewItem]);

  const openCategoryBrowser = (cat: StorageCategoryKey) => {
    setCategorySearch('');
    setCategoryLayout('auto');
    setSelectedUris(new Set());
    setBrowsingCategory(cat);
  };

  const loadCategoryBrowser = async (cat: StorageCategoryKey) => {
    setErrorMsg(null);
    if (!isNativeAndroid()) {
      const items = getAllWebFileItems().filter((f) =>
        cat === 'downloads'
          ? f.category === 'downloads' || f.path.toLowerCase().includes('download')
          : f.category === cat
      );
      setCategoryItems(items);
      setIsLoading(false);
      return;
    }

    if (hasCachedPhoneIndex()) {
      setCategoryItems(getCachedCategoryItems(cat));
      setIsLoading(false);
      return;
    }

    setCategoryItems([]);
    setIsLoading(true);
    try {
      const next = await syncCachedPhoneIndex(false);
      if (next.ready) {
        setCategoryItems(next.categoriesFiles[cat] || []);
      } else {
        const res = await PhoneManager.getCategoryFiles({
          category: cat,
          limit: 2500,
        });
        setCategoryItems(res.files || []);
      }
    } catch (err) {
      setErrorMsg((err as Error)?.message || 'Could not load files in this category.');
    } finally {
      setIsLoading(false);
    }
  };

  const handleWebFolderPick = async () => {
    setErrorMsg(null);
    setIsLoading(true);
    try {
      const items = await pickWebFolderForWorkspace();
      await onRefreshSummary();
      setStatusMsg(`Scanned ${items.length} local files from your selected folder.`);
    } catch (err) {
      const msg = (err as Error)?.message || '';
      if (msg.includes('not supported') && webFolderInputRef.current) {
        webFolderInputRef.current.click();
      } else if (!msg.toLowerCase().includes('abort')) {
        setErrorMsg(msg || 'Could not scan folder.');
      }
    } finally {
      setIsLoading(false);
    }
  };

  const handleWebFilesSelected = async (files: FileList | null) => {
    if (!files || files.length === 0) return;
    const items = ingestWebFileList(files);
    await onRefreshSummary();
    setStatusMsg(`Loaded ${items.length} local files for storage inspection.`);
  };

  const runDuplicateScan = async (forceRefresh = false) => {
    setErrorMsg(null);
    const cachedDup = getCachedDuplicates();
    if (!forceRefresh && cachedDup.ready) {
      setDupGroups(cachedDup.groups);
      setDupWastedBytes(cachedDup.totalWastedBytes);
      setIsLoading(false);
      return;
    }

    setIsLoading(true);
    try {
      if (!isNativeAndroid()) {
        if (!hasCachedPhoneIndex() || forceRefresh) {
          const next = await syncCachedPhoneIndex(forceRefresh);
          setDupGroups(next.duplicateGroups);
          setDupWastedBytes(next.duplicateWastedBytes);
        } else {
          const res = await findWebDuplicates();
          setDupGroups(res.groups);
          setDupWastedBytes(res.totalWastedBytes);
          updateCachedDuplicates(res.groups, res.totalWastedBytes);
        }
        return;
      }

      if (forceRefresh || !hasCachedPhoneIndex()) {
        const next = await syncCachedPhoneIndex(forceRefresh);
        if (next.duplicatesReady) {
          setDupGroups(next.duplicateGroups);
          setDupWastedBytes(next.duplicateWastedBytes);
          return;
        }
      }

      const res = await PhoneManager.findDuplicates({ forceRefresh });
      const groups = res.groups || [];
      const wasted = res.totalWastedBytes || 0;
      setDupGroups(groups);
      setDupWastedBytes(wasted);
      updateCachedDuplicates(groups, wasted);
    } catch (err) {
      setErrorMsg((err as Error)?.message || 'Duplicate scan failed.');
    } finally {
      setIsLoading(false);
    }
  };

  const runLargeScan = async (minMb: number, cat: string) => {
    setErrorMsg(null);
    const minBytes = minMb * 1024 * 1024;

    if (!isNativeAndroid()) {
      const source = hasCachedPhoneIndex()
        ? getCachedLargeFiles()
        : getAllWebFileItems();
      const filtered = source
        .filter((f) => f.size >= minBytes && (cat === 'all' || f.category === cat))
        .sort((a, b) => b.size - a.size);
      setLargeFiles(filtered);
      setIsLoading(false);
      return;
    }

    if (hasCachedPhoneIndex()) {
      const cached = getCachedLargeFiles()
        .filter((f) => f.size >= minBytes && (cat === 'all' || f.category === cat))
        .sort((a, b) => b.size - a.size);
      setLargeFiles(cached);
      setIsLoading(false);
      return;
    }

    setIsLoading(true);
    try {
      const next = await syncCachedPhoneIndex(false);
      if (next.ready) {
        const cached = (next.largeFiles || [])
          .filter((f) => f.size >= minBytes && (cat === 'all' || f.category === cat))
          .sort((a, b) => b.size - a.size);
        setLargeFiles(cached);
      } else {
        const res = await PhoneManager.findLargeFiles({
          minSizeBytes: minBytes,
          category: cat,
        });
        setLargeFiles(res.files || []);
      }
    } catch (err) {
      setErrorMsg((err as Error)?.message || 'Large file scan failed.');
    } finally {
      setIsLoading(false);
    }
  };

  const runWhatsAppScan = async () => {
    setErrorMsg(null);
    if (!isNativeAndroid()) {
      const all = hasCachedPhoneIndex()
        ? getCachedCategoryItems('whatsapp')
        : getAllWebFileItems()
            .filter((f) => `${f.path}/${f.name}`.toLowerCase().includes('whatsapp'))
            .map((f) => ({ ...f, category: classifyWhatsAppWebCategory(f) }));
      setWhatsappFiles(all);
      setWaRequiresSafHint(false);
      setIsLoading(false);
      return;
    }

    if (hasCachedPhoneIndex()) {
      const cached = getCachedCategoryItems('whatsapp');
      if (cached.length > 0) {
        setWhatsappFiles(cached);
        setWaRequiresSafHint(false);
        setIsLoading(false);
        return;
      }
    }

    setIsLoading(true);
    try {
      const res = await PhoneManager.scanWhatsAppMedia();
      setWhatsappFiles(res.files || []);
      setWaRequiresSafHint(Boolean(res.requiresSafHint));
    } catch (err) {
      setErrorMsg((err as Error)?.message || 'WhatsApp media scan failed.');
    } finally {
      setIsLoading(false);
    }
  };

  const handleGrantWhatsAppSaf = async () => {
    if (!isNativeAndroid()) {
      await handleWebFolderPick();
      return;
    }
    try {
      const res = await PhoneManager.requestSafFolderAccess({ preset: 'whatsapp' });
      if (res.granted) {
        setStatusMsg(`Granted access to ${res.label || 'WhatsApp Media'}. Updating index...`);
        await onRefreshSummary();
        await runWhatsAppScan();
      }
    } catch (err) {
      setErrorMsg((err as Error)?.message || 'Could not open Android folder picker.');
    }
  };

  const runDownloadsScan = async () => {
    setErrorMsg(null);
    if (!isNativeAndroid()) {
      if (hasCachedPhoneIndex()) {
        setDownloadsFiles(getCachedCategoryItems('downloads'));
        setIsLoading(false);
        return;
      }
      const thirtyDaysAgo = Date.now() - 30 * 86400_000;
      const all = getAllWebFileItems()
        .filter((f) => f.path.toLowerCase().includes('download') || f.category === 'downloads')
        .map((f) => {
          const lower = f.name.toLowerCase();
          let cat = 'other';
          if (/\.(apk|apks|xapk)$/.test(lower)) cat = 'apk';
          else if (/\.(zip|rar|7z|tar|gz)$/.test(lower)) cat = 'archive';
          else if (lower.endsWith('.pdf')) cat = 'pdf';
          else if (f.dateModified > 0 && f.dateModified < thirtyDaysAgo) cat = 'old';
          return { ...f, category: cat };
        });
      setDownloadsFiles(all);
      setIsLoading(false);
      return;
    }

    if (hasCachedPhoneIndex()) {
      setDownloadsFiles(getCachedCategoryItems('downloads'));
      setIsLoading(false);
      return;
    }

    setIsLoading(true);
    try {
      const next = await syncCachedPhoneIndex(false);
      if (next.ready) {
        setDownloadsFiles(next.categoriesFiles.downloads || []);
      } else {
        const res = await PhoneManager.scanDownloads();
        setDownloadsFiles(res.files || []);
      }
    } catch (err) {
      setErrorMsg((err as Error)?.message || 'Downloads scan failed.');
    } finally {
      setIsLoading(false);
    }
  };

  const openExternally = async (item: PhoneFileItem) => {
    try {
      if (isNativeAndroid()) {
        await PhoneManager.openFileItem({ uri: item.uri, mimeType: item.mimeType });
      } else {
        const entry = getWebStoredEntry(item.id);
        if (entry) {
          triggerWebBlobDownload(entry.file, item.name);
          setStatusMsg(`Opened local file download for ${item.name}.`);
        }
      }
    } catch (err) {
      setErrorMsg((err as Error)?.message || 'No application available to open this file.');
    }
  };

  const handleShareSingle = async (item: PhoneFileItem) => {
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
    } catch (err) {
      setErrorMsg((err as Error)?.message || 'Share cancelled or unsupported.');
    }
  };

  const handleOpenOrPreview = async (item: PhoneFileItem, pool: PhoneFileItem[]) => {
    if (isImageFileItem(item) || isVideoFileItem(item)) {
      setPreviewPool(pool.filter((p) => isImageFileItem(p) || isVideoFileItem(p)));
      setPreviewItem(item);
      return;
    }
    await openExternally(item);
  };

  const toggleUriSelection = (uri: string) => {
    setSelectedUris((prev) => {
      const next = new Set(prev);
      if (next.has(uri)) next.delete(uri);
      else next.add(uri);
      return next;
    });
  };

  const selectAllDuplicateExtras = () => {
    const next = new Set<string>();
    for (const grp of dupGroups) {
      for (let i = 1; i < grp.files.length; i++) {
        next.add(grp.files[i].uri);
      }
    }
    setSelectedUris(next);
  };

  const requestDeleteWithSafetyCheck = (itemsToDelete: PhoneFileItem[], isDuplicates = false) => {
    if (itemsToDelete.length === 0) return;

    let warningText = `Permanently delete ${itemsToDelete.length} selected file(s) from your device? This action cannot be undone.`;
    if (isDuplicates) {
      const delSet = new Set(itemsToDelete.map((i) => i.uri));
      const allCopiesRemovedGroups = dupGroups.filter((g) =>
        g.files.every((f) => delSet.has(f.uri))
      );
      if (allCopiesRemovedGroups.length > 0) {
        warningText = `Warning: Your selection deletes ALL copies in ${allCopiesRemovedGroups.length} duplicate group(s), leaving zero copies on disk. Confirm only if you want to erase every copy.`;
      }
    }

    setConfirmDeleteItems({ items: itemsToDelete, warningText });
  };

  const executeConfirmedDelete = async () => {
    if (!confirmDeleteItems) return;
    const itemsToDelete = confirmDeleteItems.items;
    setConfirmDeleteItems(null);
    setIsLoading(true);
    setErrorMsg(null);
    try {
      if (isNativeAndroid()) {
        const res = await PhoneManager.deleteFileItems({
          items: itemsToDelete.map((i) => ({ uri: i.uri, path: i.path })),
        });
        if (res.cancelled) {
          setStatusMsg('Deletion cancelled by system confirmation dialog.');
        } else {
          setStatusMsg(`Deleted ${res.deletedCount} file(s) from device storage.`);
        }
      } else {
        const removed = deleteWebItems(itemsToDelete.map((i) => i.id));
        setStatusMsg(`Removed ${removed} file(s) from your active browser workspace.`);
      }
      setSelectedUris(new Set());
      await onRefreshSummary();
      if (activeTool === 'analyzer' && browsingCategory) await loadCategoryBrowser(browsingCategory);
      if (activeTool === 'duplicates') await runDuplicateScan(true);
      if (activeTool === 'large') await runLargeScan(largeMinMb, largeCategory);
      if (activeTool === 'whatsapp') await runWhatsAppScan();
      if (activeTool === 'downloads') await runDownloadsScan();
    } catch (err) {
      setErrorMsg((err as Error)?.message || 'Failed to delete selected files.');
    } finally {
      setIsLoading(false);
    }
  };

  const usedPercent =
    summary && summary.totalBytes > 0
      ? Math.min(100, Math.round((summary.usedBytes / summary.totalBytes) * 100))
      : 0;

  const visibleCategoryItems = categoryItems
    .filter((i) => i.name.toLowerCase().includes(categorySearch.trim().toLowerCase()))
    .sort((a, b) => {
      if (categorySort === 'size') return b.size - a.size;
      if (categorySort === 'date') return b.dateModified - a.dateModified;
      if (categorySort === 'type') return a.category.localeCompare(b.category);
      return a.name.localeCompare(b.name);
    });

  const useCategoryGrid =
    categoryLayout === 'grid' ||
    (categoryLayout === 'auto' && (browsingCategory === 'images' || browsingCategory === 'videos'));

  const filteredWhatsapp = whatsappFiles.filter(
    (f) => waFilter === 'all' || f.category === waFilter
  );

  const sortedDownloads = [...downloadsFiles]
    .filter((f) => dlFilter === 'all' || f.category === dlFilter)
    .sort((a, b) => {
      if (dlSortBy === 'size_desc') return b.size - a.size;
      if (dlSortBy === 'date_asc') return a.dateModified - b.dateModified;
      return b.dateModified - a.dateModified;
    });

  const previewIndex = previewItem
    ? previewPool.findIndex((i) => i.uri === previewItem.uri)
    : -1;

  const navTools: Array<{ id: StorageSubTool; label: string; icon: React.ReactNode }> = [
    { id: 'analyzer', label: 'Analyzer', icon: <HardDrive className="w-3.5 h-3.5" /> },
    { id: 'duplicates', label: 'Duplicates', icon: <Copy className="w-3.5 h-3.5" /> },
    { id: 'large', label: 'Large Files', icon: <FileWarning className="w-3.5 h-3.5" /> },
    { id: 'whatsapp', label: 'WhatsApp', icon: <MessageCircle className="w-3.5 h-3.5" /> },
    { id: 'downloads', label: 'Downloads', icon: <Download className="w-3.5 h-3.5" /> },
  ];

  const activeCategoryMeta = browsingCategory
    ? CATEGORY_META.find((c) => c.key === browsingCategory)
    : null;

  return (
    <div className="space-y-4">
      <input
        ref={webFolderInputRef}
        type="file"
        multiple
        className="hidden"
        onChange={(e) => void handleWebFilesSelected(e.target.files)}
      />

      {/* Horizontal Sub-Tool Navigation */}
      <div className="flex items-center gap-1.5 overflow-x-auto pb-1">
        {navTools.map((t) => (
          <button
            key={t.id}
            type="button"
            onClick={() => {
              setActiveTool(t.id);
              if (t.id === 'analyzer') setBrowsingCategory(null);
            }}
            className={`px-3 py-2 rounded-xl text-xs font-semibold flex items-center gap-1.5 whitespace-nowrap transition-colors cursor-pointer border ${
              activeTool === t.id
                ? 'bg-emerald-600 text-white border-emerald-600 shadow-sm'
                : 'bg-white dark:bg-slate-900 text-slate-700 dark:text-slate-300 border-slate-200 dark:border-slate-800 hover:border-emerald-500/40'
            }`}
          >
            {t.icon}
            <span>{t.label}</span>
          </button>
        ))}
      </div>

      {/* Status & Error Banners */}
      {errorMsg && (
        <div className="p-3.5 rounded-2xl bg-rose-500/10 border border-rose-500/30 text-rose-700 dark:text-rose-300 text-xs flex items-start gap-2.5">
          <AlertCircle className="w-4 h-4 shrink-0 mt-0.5" />
          <span className="flex-1">{errorMsg}</span>
        </div>
      )}
      {statusMsg && (
        <div className="p-3.5 rounded-2xl bg-emerald-500/10 border border-emerald-500/30 text-emerald-700 dark:text-emerald-300 text-xs flex items-start gap-2.5">
          <CheckCircle2 className="w-4 h-4 shrink-0 mt-0.5" />
          <span className="flex-1">{statusMsg}</span>
        </div>
      )}

      {/* A. STORAGE ANALYZER + FILE-MANAGER-STYLE CATEGORY BROWSER */}
      {activeTool === 'analyzer' && !browsingCategory && (
        <div className="space-y-4">
          <div className="bg-white dark:bg-slate-900 border border-slate-200 dark:border-slate-800 rounded-2xl p-4 sm:p-5 space-y-4">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div>
                <h3 className="text-base font-bold text-slate-900 dark:text-white">
                  Device Storage Overview
                </h3>
                <p className="text-xs text-slate-500 dark:text-slate-400">
                  {isNativeAndroid()
                    ? allFilesGranted
                      ? 'Tap any category below to browse Photos, Videos, Audio, Documents & Downloads'
                      : 'Tap any category below to view indexed files'
                    : 'Real browser storage estimate + local folder workspace'}
                </p>
              </div>
              <div className="flex items-center gap-2">
                {!isNativeAndroid() && (
                  <button
                    type="button"
                    onClick={() => void handleWebFolderPick()}
                    className="px-3 py-1.5 rounded-xl bg-emerald-600 hover:bg-emerald-500 text-white text-xs font-semibold flex items-center gap-1.5 cursor-pointer"
                  >
                    <FolderOpen className="w-3.5 h-3.5" />
                    <span>Scan Local Folder</span>
                  </button>
                )}
                <button
                  type="button"
                  disabled={indexState.isIndexing}
                  onClick={() => void onRefreshSummary(true)}
                  className="px-3 py-1.5 rounded-xl bg-slate-100 dark:bg-slate-800 hover:bg-slate-200 dark:hover:bg-slate-700 text-slate-700 dark:text-slate-200 text-xs font-semibold flex items-center gap-1.5 cursor-pointer disabled:opacity-60"
                >
                  <RefreshCw className={`w-3.5 h-3.5 ${indexState.isIndexing ? 'animate-spin text-emerald-500' : ''}`} />
                  <span>{indexState.isIndexing ? 'Indexing...' : 'Refresh'}</span>
                </button>
              </div>
            </div>

            {isNativeAndroid() && !allFilesGranted && onRequestAllFilesAccess && (
              <div className="p-3 rounded-xl bg-amber-500/10 border border-amber-500/30 text-amber-800 dark:text-amber-300 text-xs flex flex-wrap items-center justify-between gap-2.5">
                <span className="flex-1 min-w-[200px]">
                  {summary && !summary.hasStoragePermission
                    ? 'Grant All Files Access or Media Storage permission to calculate all categories across internal & SD storage.'
                    : 'Allow All Files Access to scan shared internal folders, SD card files, documents, and Downloads in full.'}
                </span>
                <div className="flex items-center gap-2 shrink-0">
                  {summary && !summary.hasStoragePermission && (
                    <button
                      type="button"
                      onClick={() => void AudioLibrary.getAllAudioFiles().then(() => onRefreshSummary())}
                      className="px-3 py-1.5 rounded-lg bg-slate-800 text-white font-semibold cursor-pointer"
                    >
                      Media Permission
                    </button>
                  )}
                  <button
                    type="button"
                    onClick={() => void onRequestAllFilesAccess()}
                    className="px-3 py-1.5 rounded-lg bg-amber-600 hover:bg-amber-500 text-white font-semibold cursor-pointer"
                  >
                    Allow All Files Access
                  </button>
                </div>
              </div>
            )}

            {/* Total / Used / Available Bar */}
            <div className="space-y-2">
              <div className="flex items-end justify-between text-xs">
                <span className="font-semibold text-slate-700 dark:text-slate-200">
                  Used: {summary ? formatBytes(summary.usedBytes) : '—'} ({usedPercent}%)
                </span>
                <span className="text-slate-500 dark:text-slate-400">
                  Available: {summary ? formatBytes(summary.availableBytes) : '—'} of{' '}
                  {summary ? formatBytes(summary.totalBytes) : '—'}
                </span>
              </div>
              <div className="h-3 rounded-full bg-slate-100 dark:bg-slate-800 overflow-hidden">
                <div
                  className="h-full bg-emerald-500 rounded-full transition-all duration-500"
                  style={{ width: `${usedPercent}%` }}
                />
              </div>
            </div>

            {/* Interactive Category Cards (open File-Manager-style browser) */}
            <div className="grid grid-cols-2 sm:grid-cols-3 gap-3 pt-1">
              {CATEGORY_META.map((cat) => {
                const stat = summary?.categories[cat.key] || { bytes: 0, count: 0 };
                const Icon = cat.icon;
                return (
                  <button
                    key={cat.key}
                    type="button"
                    onClick={() => openCategoryBrowser(cat.key)}
                    className="p-3 rounded-xl bg-slate-50 dark:bg-slate-950/60 border border-slate-200/80 dark:border-slate-800 hover:border-emerald-500/50 hover:bg-white dark:hover:bg-slate-900 space-y-2 text-left transition-all cursor-pointer group"
                  >
                    <div className="flex items-center justify-between gap-2">
                      <div className="flex items-center gap-2 min-w-0">
                        <span className={`w-7 h-7 rounded-lg flex items-center justify-center shrink-0 ${cat.iconBg}`}>
                          <Icon className="w-3.5 h-3.5" />
                        </span>
                        <span className="text-xs font-bold text-slate-800 dark:text-slate-100 truncate">
                          {cat.label}
                        </span>
                      </div>
                      <ChevronRight className="w-3.5 h-3.5 text-slate-400 group-hover:text-emerald-600 shrink-0" />
                    </div>
                    <div className="flex items-center justify-between gap-2 text-[11px]">
                      <span className="text-slate-500 dark:text-slate-400">
                        {stat.count.toLocaleString()} file{stat.count === 1 ? '' : 's'}
                      </span>
                      <span className={`font-mono font-bold ${cat.badgeColor}`}>
                        {formatBytes(stat.bytes)}
                      </span>
                    </div>
                    <div className="h-1.5 rounded-full bg-slate-200 dark:bg-slate-800 overflow-hidden">
                      <div
                        className={`h-full ${cat.barColor}`}
                        style={{
                          width:
                            summary && summary.usedBytes > 0
                              ? `${Math.min(100, Math.max(stat.bytes > 0 ? 4 : 0, Math.round((stat.bytes / Math.max(1, summary.usedBytes)) * 100)))}%`
                              : '0%',
                        }}
                      />
                    </div>
                  </button>
                );
              })}
            </div>
          </div>
        </div>
      )}

      {/* A2. STORAGE CATEGORY BROWSER (WORKS LIKE FILE MANAGER) */}
      {activeTool === 'analyzer' && browsingCategory && (
        <div className="bg-white dark:bg-slate-900 border border-slate-200 dark:border-slate-800 rounded-2xl p-4 space-y-3">
          {/* Header + Category Quick Pills */}
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="flex items-center gap-2.5 min-w-0">
              <button
                type="button"
                onClick={() => {
                  setBrowsingCategory(null);
                  setSelectedUris(new Set());
                }}
                className="p-2 rounded-xl bg-slate-100 dark:bg-slate-800 hover:bg-slate-200 dark:hover:bg-slate-700 text-slate-700 dark:text-slate-200 cursor-pointer shrink-0"
                aria-label="Back to Storage Overview"
              >
                <ArrowLeft className="w-4 h-4" />
              </button>
              <div className="min-w-0">
                <h3 className="text-sm sm:text-base font-bold text-slate-900 dark:text-white truncate">
                  {activeCategoryMeta?.label || 'Files'}
                </h3>
                <p className="text-[11px] text-slate-500 dark:text-slate-400 tabular-nums">
                  {isLoading
                    ? 'Loading...'
                    : `${visibleCategoryItems.length.toLocaleString()} item${visibleCategoryItems.length === 1 ? '' : 's'} · ${formatBytes(
                        visibleCategoryItems.reduce((s, f) => s + (f.size || 0), 0)
                      )}`}
                </p>
              </div>
            </div>

            <button
              type="button"
              disabled={indexState.isIndexing}
              onClick={() => void onRefreshSummary(true)}
              className="px-3 py-1.5 rounded-xl bg-slate-100 dark:bg-slate-800 text-xs font-semibold flex items-center gap-1.5 cursor-pointer"
            >
              <RefreshCw className={`w-3.5 h-3.5 ${indexState.isIndexing ? 'animate-spin text-emerald-500' : ''}`} />
              <span>Rescan</span>
            </button>
          </div>

          <div className="flex items-center gap-1.5 overflow-x-auto pb-1">
            {CATEGORY_META.map((c) => (
              <button
                key={c.key}
                type="button"
                onClick={() => openCategoryBrowser(c.key)}
                className={`px-2.5 py-1.5 rounded-xl text-xs font-semibold whitespace-nowrap cursor-pointer border ${
                  browsingCategory === c.key
                    ? 'bg-emerald-600 text-white border-emerald-600'
                    : 'bg-slate-50 dark:bg-slate-950 text-slate-600 dark:text-slate-300 border-slate-200 dark:border-slate-800'
                }`}
              >
                {c.label}
              </button>
            ))}
          </div>

          {/* Search, Sort & Grid/List Toggle */}
          <div className="flex flex-wrap items-center gap-2">
            <div className="relative flex-1 min-w-[180px]">
              <Search className="w-3.5 h-3.5 text-slate-400 absolute left-3 top-1/2 -translate-y-1/2" />
              <input
                type="text"
                value={categorySearch}
                onChange={(e) => setCategorySearch(e.target.value)}
                placeholder={`Search ${activeCategoryMeta?.label.toLowerCase() || 'files'}...`}
                className="w-full pl-8 pr-3 py-2 rounded-xl bg-slate-50 dark:bg-slate-950 border border-slate-200 dark:border-slate-800 text-xs"
              />
            </div>
            <select
              value={categorySort}
              onChange={(e) => setCategorySort(e.target.value as 'date' | 'name' | 'size' | 'type')}
              className="px-2.5 py-2 rounded-xl bg-slate-50 dark:bg-slate-950 border border-slate-200 dark:border-slate-800 text-xs font-semibold"
            >
              <option value="date">Sort: Date</option>
              <option value="name">Sort: Name</option>
              <option value="size">Sort: Size</option>
              <option value="type">Sort: Type</option>
            </select>
            <div className="flex items-center p-0.5 rounded-xl bg-slate-100 dark:bg-slate-950 border border-slate-200 dark:border-slate-800">
              <button
                type="button"
                onClick={() => setCategoryLayout('grid')}
                className={`p-1.5 rounded-lg cursor-pointer ${
                  useCategoryGrid
                    ? 'bg-white dark:bg-slate-800 text-emerald-600 dark:text-emerald-400 shadow-xs'
                    : 'text-slate-500'
                }`}
                aria-label="Gallery Grid View"
              >
                <LayoutGrid className="w-3.5 h-3.5" />
              </button>
              <button
                type="button"
                onClick={() => setCategoryLayout('list')}
                className={`p-1.5 rounded-lg cursor-pointer ${
                  !useCategoryGrid
                    ? 'bg-white dark:bg-slate-800 text-emerald-600 dark:text-emerald-400 shadow-xs'
                    : 'text-slate-500'
                }`}
                aria-label="Detailed List View"
              >
                <ListIcon className="w-3.5 h-3.5" />
              </button>
            </div>
          </div>

          {/* Selection Action Bar */}
          {selectedUris.size > 0 && (
            <div className="bg-slate-50 dark:bg-slate-950 border border-emerald-500/40 rounded-xl p-2.5 flex flex-wrap items-center justify-between gap-2">
              <span className="text-xs font-bold text-slate-900 dark:text-white">
                {selectedUris.size} item(s) selected
              </span>
              <div className="flex items-center gap-1.5">
                {selectedUris.size === 1 && (() => {
                  const single = visibleCategoryItems.find((i) => selectedUris.has(i.uri));
                  return single ? (
                    <button
                      type="button"
                      onClick={() => void handleShareSingle(single)}
                      className="px-2.5 py-1.5 rounded-lg bg-white dark:bg-slate-800 border border-slate-200 dark:border-slate-700 text-[11px] font-semibold flex items-center gap-1 cursor-pointer"
                    >
                      <Share2 className="w-3 h-3" />
                      <span>Share</span>
                    </button>
                  ) : null;
                })()}
                <button
                  type="button"
                  onClick={() =>
                    requestDeleteWithSafetyCheck(
                      visibleCategoryItems.filter((f) => selectedUris.has(f.uri))
                    )
                  }
                  className="px-3 py-1.5 rounded-lg bg-rose-600 hover:bg-rose-500 text-white text-[11px] font-semibold flex items-center gap-1 cursor-pointer"
                >
                  <Trash2 className="w-3 h-3" />
                  <span>Delete</span>
                </button>
              </div>
            </div>
          )}

          {/* Items Grid or List */}
          {visibleCategoryItems.length === 0 && (isLoading || (indexState.isIndexing && !indexState.ready)) ? (
            <div className="p-8 text-center rounded-xl bg-slate-50 dark:bg-slate-950/50 text-xs text-slate-500 dark:text-slate-400 flex items-center justify-center gap-2">
              <Loader2 className="w-4 h-4 text-emerald-500 animate-spin" />
              <span>Loading indexed files...</span>
            </div>
          ) : visibleCategoryItems.length === 0 ? (
            <div className="p-8 text-center rounded-xl bg-slate-50 dark:bg-slate-950/50 text-xs text-slate-500 dark:text-slate-400">
              No accessible files found in this category.
            </div>
          ) : useCategoryGrid ? (
            <div className="grid grid-cols-4 sm:grid-cols-5 md:grid-cols-6 gap-1.5 max-h-[34rem] overflow-y-auto pr-0.5">
              {visibleCategoryItems.map((item) => {
                const checked = selectedUris.has(item.uri);
                const isImg = isImageFileItem(item);
                const isVid = isVideoFileItem(item);
                const durLabel = isVid ? formatVideoDurationShort(item.durationMs) : '';

                return (
                  <div
                    key={item.uri}
                    className={`group relative aspect-square rounded-lg overflow-hidden bg-slate-100 dark:bg-slate-800 border transition-all ${
                      checked
                        ? 'border-emerald-500 ring-2 ring-emerald-500/70'
                        : 'border-slate-200/70 dark:border-slate-800'
                    }`}
                  >
                    <button
                      type="button"
                      onClick={() => {
                        if (selectedUris.size > 0) {
                          toggleUriSelection(item.uri);
                        } else {
                          void handleOpenOrPreview(item, visibleCategoryItems);
                        }
                      }}
                      className="w-full h-full block cursor-pointer text-left"
                      aria-label={item.name}
                    >
                      {isImg || isVid ? (
                        <MediaThumbnail item={item} iconSizeClass="w-6 h-6" />
                      ) : (
                        <div className="w-full h-full flex items-center justify-center p-2 bg-slate-50 dark:bg-slate-900">
                          {isAudioFileItem(item) ? (
                            <AudioCoverThumbnail item={item} className="w-11 h-11 rounded-lg" />
                          ) : isPdfFileItem(item) ? (
                            <PdfThumbnail item={item} className="w-11 h-11 rounded-lg" />
                          ) : (
                            <DocumentBadgeTile item={item} className="w-11 h-11 rounded-lg" />
                          )}
                        </div>
                      )}
                    </button>

                    <div className="absolute inset-x-0 bottom-0 pt-5 pb-1 px-1.5 bg-gradient-to-t from-black/80 via-black/45 to-transparent pointer-events-none">
                      {isVid && (
                        <div className="flex items-center justify-between mb-0.5">
                          <span className="inline-flex items-center justify-center w-4 h-4 rounded-full bg-white/25">
                            <Play className="w-2.5 h-2.5 text-white fill-white ml-0.5" />
                          </span>
                          {durLabel && (
                            <span className="text-[9px] font-mono font-semibold tabular-nums text-white/95">
                              {durLabel}
                            </span>
                          )}
                        </div>
                      )}
                      <p className="text-[10px] font-medium text-white truncate leading-tight">
                        {item.name}
                      </p>
                    </div>

                    <button
                      type="button"
                      onClick={(e) => {
                        e.stopPropagation();
                        toggleUriSelection(item.uri);
                      }}
                      className="absolute top-0 right-0 w-8 h-8 flex items-start justify-end p-1 cursor-pointer"
                      aria-label={checked ? `Deselect ${item.name}` : `Select ${item.name}`}
                    >
                      <span
                        className={`w-4 h-4 rounded-full flex items-center justify-center border ${
                          checked
                            ? 'bg-emerald-600 border-emerald-500 text-white'
                            : 'bg-black/35 border-white/75 text-transparent'
                        }`}
                      >
                        <Check className="w-2.5 h-2.5" />
                      </span>
                    </button>
                  </div>
                );
              })}
            </div>
          ) : (
            <div className="divide-y divide-slate-100 dark:divide-slate-800 max-h-[34rem] overflow-y-auto">
              {visibleCategoryItems.map((item) => {
                const checked = selectedUris.has(item.uri);
                const durLabel = isVideoFileItem(item)
                  ? formatVideoDurationShort(item.durationMs)
                  : '';
                const leftMeta = [
                  item.dateModified > 0 ? formatShortDateTime(item.dateModified) : 'Unknown date',
                  ...(durLabel ? [durLabel] : []),
                ].join(' · ');

                return (
                  <div
                    key={item.uri}
                    className="py-2.5 flex items-center gap-2.5 hover:bg-slate-50 dark:hover:bg-slate-950/40 px-1 rounded-xl"
                  >
                    <button
                      type="button"
                      onClick={() => toggleUriSelection(item.uri)}
                      className="cursor-pointer shrink-0 p-1"
                      aria-label="Select file"
                    >
                      {checked ? (
                        <CheckSquare className="w-4 h-4 text-emerald-600" />
                      ) : (
                        <Square className="w-4 h-4 text-slate-400" />
                      )}
                    </button>

                    <button
                      type="button"
                      onClick={() => void handleOpenOrPreview(item, visibleCategoryItems)}
                      className="flex-1 min-w-0 flex items-center gap-3 text-left cursor-pointer"
                    >
                      <FileTypeThumbnail item={item} className="w-11 h-11 rounded-xl" />
                      <div className="min-w-0 flex-1 space-y-0.5">
                        <p className="text-[13px] font-medium text-slate-900 dark:text-slate-100 truncate">
                          {item.name}
                        </p>
                        <div className="flex items-center justify-between gap-2 text-[11px] tabular-nums text-slate-500 dark:text-slate-400">
                          <span className="truncate">{leftMeta}</span>
                          <span className="shrink-0 font-medium">{formatBytes(item.size)}</span>
                        </div>
                      </div>
                    </button>

                    <button
                      type="button"
                      onClick={() => void openExternally(item)}
                      className="p-2 rounded-lg text-slate-400 hover:text-emerald-600 cursor-pointer shrink-0"
                      title="Open in external app"
                    >
                      <ExternalLink className="w-3.5 h-3.5" />
                    </button>
                  </div>
                );
              })}
            </div>
          )}
        </div>
      )}

      {/* B. DUPLICATE FILE FINDER */}
      {activeTool === 'duplicates' && (
        <div className="bg-white dark:bg-slate-900 border border-slate-200 dark:border-slate-800 rounded-2xl p-4 sm:p-5 space-y-4">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div>
              <h3 className="text-base font-bold text-slate-900 dark:text-white">
                SHA-256 Duplicate File Finder
              </h3>
              <p className="text-xs text-slate-500 dark:text-slate-400">
                Exact byte-level hash matching across images, videos, audio, and documents. Reclaimable:{' '}
                <strong className="text-emerald-600 dark:text-emerald-400">
                  {formatBytes(dupWastedBytes)}
                </strong>
              </p>
            </div>
            <div className="flex items-center gap-2">
              {dupGroups.length > 0 && (
                <button
                  type="button"
                  onClick={selectAllDuplicateExtras}
                  className="px-3 py-1.5 rounded-xl bg-slate-100 dark:bg-slate-800 text-xs font-semibold text-slate-700 dark:text-slate-200 cursor-pointer"
                >
                  Select Extra Copies Only
                </button>
              )}
              <button
                type="button"
                onClick={() => void runDuplicateScan(true)}
                disabled={isLoading || indexState.isIndexing}
                className="px-3 py-1.5 rounded-xl bg-emerald-600 hover:bg-emerald-500 text-white text-xs font-semibold flex items-center gap-1.5 cursor-pointer disabled:opacity-60"
              >
                {isLoading || indexState.isIndexing ? (
                  <Loader2 className="w-3.5 h-3.5 animate-spin" />
                ) : (
                  <RefreshCw className="w-3.5 h-3.5" />
                )}
                <span>{isLoading || indexState.isIndexing ? 'Scanning...' : 'Rescan'}</span>
              </button>
            </div>
          </div>

          {dupGroups.length === 0 && (isLoading || (indexState.isIndexing && !indexState.duplicatesReady)) ? (
            <div className="p-6 text-center rounded-xl bg-slate-50 dark:bg-slate-950/50 border border-dashed border-slate-200 dark:border-slate-800 space-y-2">
              <Loader2 className="w-7 h-7 mx-auto text-emerald-500 animate-spin" />
              <p className="text-sm font-semibold text-slate-700 dark:text-slate-200">
                Checking duplicate copies...
              </p>
              <p className="text-xs text-slate-500 dark:text-slate-400">
                Matching file sizes and fast header/footer fingerprints before SHA-256 verification.
              </p>
            </div>
          ) : dupGroups.length === 0 ? (
            <div className="p-6 text-center rounded-xl bg-slate-50 dark:bg-slate-950/50 border border-dashed border-slate-200 dark:border-slate-800 space-y-2">
              <Copy className="w-7 h-7 mx-auto text-slate-400" />
              <p className="text-sm font-semibold text-slate-700 dark:text-slate-200">
                No exact duplicate files found
              </p>
              <p className="text-xs text-slate-500 dark:text-slate-400">
                {isNativeAndroid()
                  ? 'All accessible media files have unique SHA-256 hashes.'
                  : 'Scan a local folder from Analyzer if you want to inspect additional desktop directories.'}
              </p>
            </div>
          ) : (
            <div className="space-y-3">
              {dupGroups.map((grp) => (
                <div
                  key={grp.hash}
                  className="p-3.5 rounded-xl bg-slate-50 dark:bg-slate-950/50 border border-slate-200 dark:border-slate-800 space-y-2"
                >
                  <div className="flex items-center justify-between text-xs">
                    <span className="font-mono font-bold text-slate-700 dark:text-slate-200">
                      {grp.files.length} identical copies · {formatBytes(grp.size)} each
                    </span>
                    <span className="text-emerald-600 dark:text-emerald-400 font-semibold">
                      Save {formatBytes(grp.wastedBytes)}
                    </span>
                  </div>
                  <div className="divide-y divide-slate-200/70 dark:divide-slate-800">
                    {grp.files.map((file, idx) => {
                      const checked = selectedUris.has(file.uri);
                      return (
                        <div key={file.uri} className="py-2 flex items-center gap-2.5">
                          <button
                            type="button"
                            onClick={() => toggleUriSelection(file.uri)}
                            className="p-1 cursor-pointer shrink-0"
                            aria-label="Select duplicate"
                          >
                            {checked ? (
                              <CheckSquare className="w-4 h-4 text-emerald-600" />
                            ) : (
                              <Square className="w-4 h-4 text-slate-400" />
                            )}
                          </button>
                          <button
                            type="button"
                            onClick={() => void handleOpenOrPreview(file, grp.files)}
                            className="flex-1 min-w-0 flex items-center gap-3 text-left cursor-pointer"
                          >
                            <FileTypeThumbnail item={file} className="w-10 h-10 rounded-lg" />
                            <div className="min-w-0 flex-1">
                              <p className="text-xs font-semibold text-slate-900 dark:text-slate-100 truncate">
                                {file.name}
                              </p>
                              <p className="text-[11px] text-slate-500 dark:text-slate-400 truncate">
                                {file.path || 'MediaStore'} · {formatShortDate(file.dateModified)}
                              </p>
                            </div>
                          </button>
                          {idx === 0 && (
                            <span className="px-2 py-0.5 rounded-md bg-emerald-500/15 text-emerald-700 dark:text-emerald-300 text-[10px] font-bold shrink-0">
                              Keep 1st Copy
                            </span>
                          )}
                        </div>
                      );
                    })}
                  </div>
                </div>
              ))}
            </div>
          )}

          {selectedUris.size > 0 && (
            <div className="flex items-center justify-between gap-3 pt-2 border-t border-slate-200 dark:border-slate-800">
              <span className="text-xs font-semibold text-slate-700 dark:text-slate-200">
                {selectedUris.size} duplicate file(s) selected
              </span>
              <button
                type="button"
                onClick={() => {
                  const list = dupGroups
                    .flatMap((g) => g.files)
                    .filter((f) => selectedUris.has(f.uri));
                  requestDeleteWithSafetyCheck(list, true);
                }}
                className="px-4 py-2 rounded-xl bg-rose-600 hover:bg-rose-500 text-white text-xs font-semibold flex items-center gap-1.5 cursor-pointer"
              >
                <Trash2 className="w-3.5 h-3.5" />
                <span>Delete Selected</span>
              </button>
            </div>
          )}
        </div>
      )}

      {/* C. LARGE FILE FINDER */}
      {activeTool === 'large' && (
        <div className="bg-white dark:bg-slate-900 border border-slate-200 dark:border-slate-800 rounded-2xl p-4 sm:p-5 space-y-4">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div>
              <h3 className="text-base font-bold text-slate-900 dark:text-white">
                Large File Finder
              </h3>
              <p className="text-xs text-slate-500 dark:text-slate-400">
                Sorted largest first across accessible files
              </p>
            </div>
            <div className="flex flex-wrap items-center gap-2">
              <select
                value={largeCategory}
                onChange={(e) => {
                  setLargeCategory(e.target.value);
                  void runLargeScan(largeMinMb, e.target.value);
                }}
                className="px-2.5 py-1.5 rounded-xl bg-slate-100 dark:bg-slate-800 text-xs font-semibold text-slate-800 dark:text-slate-100 border border-slate-200 dark:border-slate-700"
              >
                <option value="all">All Categories</option>
                <option value="videos">Videos</option>
                <option value="images">Images</option>
                <option value="audio">Audio</option>
                <option value="documents">Documents</option>
                <option value="downloads">Downloads</option>
              </select>
              <select
                value={largeMinMb}
                onChange={(e) => {
                  const val = Number(e.target.value);
                  setLargeMinMb(val);
                  void runLargeScan(val, largeCategory);
                }}
                className="px-2.5 py-1.5 rounded-xl bg-slate-100 dark:bg-slate-800 text-xs font-semibold text-slate-800 dark:text-slate-100 border border-slate-200 dark:border-slate-700"
              >
                <option value={5}>&ge; 5 MB</option>
                <option value={10}>&ge; 10 MB</option>
                <option value={50}>&ge; 50 MB</option>
                <option value={100}>&ge; 100 MB</option>
              </select>
            </div>
          </div>

          {largeFiles.length === 0 && (isLoading || (indexState.isIndexing && !indexState.ready)) ? (
            <div className="p-6 text-center rounded-xl bg-slate-50 dark:bg-slate-950/50 text-xs text-slate-500 dark:text-slate-400 flex items-center justify-center gap-2">
              <Loader2 className="w-4 h-4 text-emerald-500 animate-spin" />
              <span>Loading indexed large files...</span>
            </div>
          ) : largeFiles.length === 0 ? (
            <div className="p-6 text-center rounded-xl bg-slate-50 dark:bg-slate-950/50 text-xs text-slate-500 dark:text-slate-400">
              No accessible files larger than {largeMinMb} MB matched this filter.
            </div>
          ) : (
            <div className="divide-y divide-slate-200 dark:divide-slate-800 max-h-96 overflow-y-auto">
              {largeFiles.map((file) => {
                const checked = selectedUris.has(file.uri);
                const durLabel = isVideoFileItem(file) ? formatVideoDurationShort(file.durationMs) : '';
                return (
                  <div key={file.uri} className="py-2.5 flex items-center gap-2.5">
                    <button
                      type="button"
                      onClick={() => toggleUriSelection(file.uri)}
                      className="p-1 cursor-pointer shrink-0"
                      aria-label="Select large file"
                    >
                      {checked ? (
                        <CheckSquare className="w-4 h-4 text-emerald-600" />
                      ) : (
                        <Square className="w-4 h-4 text-slate-400" />
                      )}
                    </button>
                    <button
                      type="button"
                      onClick={() => void handleOpenOrPreview(file, largeFiles)}
                      className="flex-1 min-w-0 flex items-center gap-3 text-left cursor-pointer"
                    >
                      <FileTypeThumbnail item={file} className="w-11 h-11 rounded-xl" />
                      <div className="min-w-0 flex-1">
                        <p className="text-xs font-semibold text-slate-900 dark:text-slate-100 truncate">
                          {file.name}
                        </p>
                        <p className="text-[11px] text-slate-500 dark:text-slate-400 truncate">
                          {file.category} · {formatShortDate(file.dateModified)}
                          {durLabel ? ` · ${durLabel}` : ''}
                        </p>
                      </div>
                    </button>
                    <span className="text-xs font-mono font-bold text-slate-800 dark:text-slate-200 shrink-0">
                      {formatBytes(file.size)}
                    </span>
                  </div>
                );
              })}
            </div>
          )}

          {selectedUris.size > 0 && (
            <div className="flex items-center justify-between pt-2 border-t border-slate-200 dark:border-slate-800">
              <span className="text-xs font-semibold text-slate-700 dark:text-slate-200">
                {selectedUris.size} selected
              </span>
              <button
                type="button"
                onClick={() =>
                  requestDeleteWithSafetyCheck(
                    largeFiles.filter((f) => selectedUris.has(f.uri))
                  )
                }
                className="px-4 py-2 rounded-xl bg-rose-600 hover:bg-rose-500 text-white text-xs font-semibold flex items-center gap-1.5 cursor-pointer"
              >
                <Trash2 className="w-3.5 h-3.5" />
                <span>Delete Selected</span>
              </button>
            </div>
          )}
        </div>
      )}

      {/* D. WHATSAPP MEDIA CLEANER */}
      {activeTool === 'whatsapp' && (
        <div className="bg-white dark:bg-slate-900 border border-slate-200 dark:border-slate-800 rounded-2xl p-4 sm:p-5 space-y-4">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div>
              <h3 className="text-base font-bold text-slate-900 dark:text-white">
                WhatsApp & WhatsApp Business Media
              </h3>
              <p className="text-xs text-slate-500 dark:text-slate-400">
                Images, Videos, Audio, Voice Notes, Documents & Sent items ({filteredWhatsapp.length})
              </p>
            </div>
            <button
              type="button"
              onClick={() => void handleGrantWhatsAppSaf()}
              className="px-3 py-1.5 rounded-xl bg-emerald-600 hover:bg-emerald-500 text-white text-xs font-semibold flex items-center gap-1.5 cursor-pointer"
            >
              <FolderOpen className="w-3.5 h-3.5" />
              <span>{isNativeAndroid() ? 'Select WhatsApp Media Folder (SAF)' : 'Pick WhatsApp Media Folder'}</span>
            </button>
          </div>

          {waRequiresSafHint && (
            <div className="p-3 rounded-xl bg-blue-500/10 border border-blue-500/30 text-blue-700 dark:text-blue-300 text-xs flex flex-wrap items-center justify-between gap-2.5">
              <span className="flex-1 min-w-[200px]">
                {!allFilesGranted
                  ? 'Allow All Files Access to scan shared WhatsApp Media folders (WhatsApp databases remain protected), or select the WhatsApp Media folder via SAF.'
                  : 'Use Select WhatsApp Media Folder (SAF) if your Android OS keeps Android/media restricted on this device.'}
              </span>
              {!allFilesGranted && onRequestAllFilesAccess && (
                <button
                  type="button"
                  onClick={() => void onRequestAllFilesAccess()}
                  className="px-3 py-1.5 rounded-lg bg-amber-600 hover:bg-amber-500 text-white font-semibold cursor-pointer shrink-0"
                >
                  Allow All Files Access
                </button>
              )}
            </div>
          )}

          <div className="flex items-center gap-1.5 overflow-x-auto pb-1">
            {[
              { id: 'all', label: 'All' },
              { id: 'images', label: 'Images' },
              { id: 'videos', label: 'Videos' },
              { id: 'audio', label: 'Audio' },
              { id: 'voice_notes', label: 'Voice Notes' },
              { id: 'documents', label: 'Documents' },
              { id: 'forwarded', label: 'Sent / Forwarded' },
            ].map((tab) => (
              <button
                key={tab.id}
                type="button"
                onClick={() => setWaFilter(tab.id)}
                className={`px-2.5 py-1.5 rounded-lg text-xs font-semibold whitespace-nowrap cursor-pointer ${
                  waFilter === tab.id
                    ? 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300 border border-emerald-500/40'
                    : 'bg-slate-100 dark:bg-slate-800 text-slate-600 dark:text-slate-300'
                }`}
              >
                {tab.label}
              </button>
            ))}
          </div>

          {filteredWhatsapp.length === 0 && (isLoading || (indexState.isIndexing && !indexState.ready)) ? (
            <div className="p-6 text-center rounded-xl bg-slate-50 dark:bg-slate-950/50 text-xs text-slate-500 dark:text-slate-400 flex items-center justify-center gap-2">
              <Loader2 className="w-4 h-4 text-emerald-500 animate-spin" />
              <span>Loading indexed WhatsApp media...</span>
            </div>
          ) : filteredWhatsapp.length === 0 ? (
            <div className="p-6 text-center rounded-xl bg-slate-50 dark:bg-slate-950/50 text-xs text-slate-500 dark:text-slate-400">
              No WhatsApp media found in this category yet.
            </div>
          ) : (
            <div className="divide-y divide-slate-200 dark:divide-slate-800 max-h-96 overflow-y-auto">
              {filteredWhatsapp.map((file) => {
                const checked = selectedUris.has(file.uri);
                return (
                  <div key={file.uri} className="py-2.5 flex items-center gap-2.5">
                    <button
                      type="button"
                      onClick={() => toggleUriSelection(file.uri)}
                      className="p-1 cursor-pointer shrink-0"
                      aria-label="Select WhatsApp item"
                    >
                      {checked ? (
                        <CheckSquare className="w-4 h-4 text-emerald-600" />
                      ) : (
                        <Square className="w-4 h-4 text-slate-400" />
                      )}
                    </button>
                    <button
                      type="button"
                      onClick={() => void handleOpenOrPreview(file, filteredWhatsapp)}
                      className="flex-1 min-w-0 flex items-center gap-3 text-left cursor-pointer"
                    >
                      <FileTypeThumbnail item={file} className="w-11 h-11 rounded-xl" />
                      <div className="min-w-0 flex-1">
                        <p className="text-xs font-semibold text-slate-900 dark:text-slate-100 truncate">
                          {file.name}
                        </p>
                        <p className="text-[11px] text-slate-500 dark:text-slate-400 truncate">
                          {file.category.replace('_', ' ')} · {formatShortDate(file.dateModified)}
                        </p>
                      </div>
                    </button>
                    <span className="text-xs font-mono font-bold tabular-nums text-slate-700 dark:text-slate-200 shrink-0">
                      {formatBytes(file.size)}
                    </span>
                  </div>
                );
              })}
            </div>
          )}

          {selectedUris.size > 0 && (
            <div className="flex items-center justify-between pt-2 border-t border-slate-200 dark:border-slate-800">
              <span className="text-xs font-semibold text-slate-700 dark:text-slate-200">
                {selectedUris.size} selected
              </span>
              <button
                type="button"
                onClick={() =>
                  requestDeleteWithSafetyCheck(
                    filteredWhatsapp.filter((f) => selectedUris.has(f.uri))
                  )
                }
                className="px-4 py-2 rounded-xl bg-rose-600 hover:bg-rose-500 text-white text-xs font-semibold flex items-center gap-1.5 cursor-pointer"
              >
                <Trash2 className="w-3.5 h-3.5" />
                <span>Delete Selected</span>
              </button>
            </div>
          )}
        </div>
      )}

      {/* E. DOWNLOADS CLEANER */}
      {activeTool === 'downloads' && (
        <div className="bg-white dark:bg-slate-900 border border-slate-200 dark:border-slate-800 rounded-2xl p-4 sm:p-5 space-y-4">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div>
              <h3 className="text-base font-bold text-slate-900 dark:text-white">
                Downloads Cleaner
              </h3>
              <p className="text-xs text-slate-500 dark:text-slate-400">
                APKs, ZIP archives, PDFs & downloads older than 30 days
              </p>
            </div>
            <div className="flex items-center gap-2">
              <select
                value={dlFilter}
                onChange={(e) => setDlFilter(e.target.value)}
                className="px-2.5 py-1.5 rounded-xl bg-slate-100 dark:bg-slate-800 text-xs font-semibold text-slate-800 dark:text-slate-100 border border-slate-200 dark:border-slate-700"
              >
                <option value="all">All Downloads</option>
                <option value="apk">APKs</option>
                <option value="archive">ZIP / Archives</option>
                <option value="pdf">PDFs</option>
                <option value="old">Older than 30d</option>
              </select>
              <select
                value={dlSortBy}
                onChange={(e) => setDlSortBy(e.target.value as 'size_desc' | 'date_desc' | 'date_asc')}
                className="px-2.5 py-1.5 rounded-xl bg-slate-100 dark:bg-slate-800 text-xs font-semibold text-slate-800 dark:text-slate-100 border border-slate-200 dark:border-slate-700"
              >
                <option value="size_desc">Largest First</option>
                <option value="date_desc">Newest First</option>
                <option value="date_asc">Oldest First</option>
              </select>
            </div>
          </div>

          {sortedDownloads.length === 0 && (isLoading || (indexState.isIndexing && !indexState.ready)) ? (
            <div className="p-6 text-center rounded-xl bg-slate-50 dark:bg-slate-950/50 text-xs text-slate-500 dark:text-slate-400 flex items-center justify-center gap-2">
              <Loader2 className="w-4 h-4 text-emerald-500 animate-spin" />
              <span>Loading indexed downloads...</span>
            </div>
          ) : sortedDownloads.length === 0 ? (
            <div className="p-6 text-center rounded-xl bg-slate-50 dark:bg-slate-950/50 text-xs text-slate-500 dark:text-slate-400 space-y-2.5">
              <p>No downloaded files found for this filter.</p>
              {isNativeAndroid() && !allFilesGranted && onRequestAllFilesAccess && (
                <button
                  type="button"
                  onClick={() => void onRequestAllFilesAccess()}
                  className="px-3.5 py-2 rounded-xl bg-amber-600 hover:bg-amber-500 text-white text-xs font-semibold cursor-pointer"
                >
                  Allow All Files Access to Scan Downloads
                </button>
              )}
            </div>
          ) : (
            <div className="divide-y divide-slate-200 dark:divide-slate-800 max-h-96 overflow-y-auto">
              {sortedDownloads.map((file) => {
                const checked = selectedUris.has(file.uri);
                return (
                  <div key={file.uri} className="py-2.5 flex items-center gap-2.5">
                    <button
                      type="button"
                      onClick={() => toggleUriSelection(file.uri)}
                      className="p-1 cursor-pointer shrink-0"
                      aria-label="Select download"
                    >
                      {checked ? (
                        <CheckSquare className="w-4 h-4 text-emerald-600" />
                      ) : (
                        <Square className="w-4 h-4 text-slate-400" />
                      )}
                    </button>
                    <button
                      type="button"
                      onClick={() => void handleOpenOrPreview(file, sortedDownloads)}
                      className="flex-1 min-w-0 flex items-center gap-3 text-left cursor-pointer"
                    >
                      <FileTypeThumbnail item={file} className="w-11 h-11 rounded-xl" />
                      <div className="min-w-0 flex-1">
                        <p className="text-xs font-semibold text-slate-900 dark:text-slate-100 truncate">
                          {file.name}
                        </p>
                        <p className="text-[11px] text-slate-500 dark:text-slate-400 truncate">
                          {file.dateModified > 0 ? formatShortDateTime(file.dateModified) : 'Unknown date'}
                        </p>
                      </div>
                    </button>
                    <span className="text-xs font-mono font-bold text-slate-700 dark:text-slate-200 shrink-0">
                      {formatBytes(file.size)}
                    </span>
                  </div>
                );
              })}
            </div>
          )}

          {selectedUris.size > 0 && (
            <div className="flex items-center justify-between pt-2 border-t border-slate-200 dark:border-slate-800">
              <span className="text-xs font-semibold text-slate-700 dark:text-slate-200">
                {selectedUris.size} selected
              </span>
              <button
                type="button"
                onClick={() =>
                  requestDeleteWithSafetyCheck(
                    sortedDownloads.filter((f) => selectedUris.has(f.uri))
                  )
                }
                className="px-4 py-2 rounded-xl bg-rose-600 hover:bg-rose-500 text-white text-xs font-semibold flex items-center gap-1.5 cursor-pointer"
              >
                <Trash2 className="w-3.5 h-3.5" />
                <span>Delete Selected</span>
              </button>
            </div>
          )}
        </div>
      )}

      {/* Full-Screen Photo & Video Preview Lightbox */}
      {previewItem && (
        <div className="fixed inset-0 z-50 bg-black/95 text-white flex flex-col">
          <div className="flex items-center justify-between gap-3 px-4 py-3 border-b border-white/10">
            <button
              type="button"
              onClick={() => setPreviewItem(null)}
              className="w-10 h-10 rounded-full bg-white/10 hover:bg-white/20 flex items-center justify-center cursor-pointer shrink-0"
              aria-label="Close preview"
            >
              <X className="w-5 h-5" />
            </button>
            <div className="min-w-0 flex-1 text-center">
              <p className="text-xs sm:text-sm font-semibold truncate">{previewItem.name}</p>
              <p className="text-[11px] text-white/65 tabular-nums truncate">
                {formatBytes(previewItem.size)}
                {previewItem.dateModified > 0 ? ` · ${formatShortDate(previewItem.dateModified)}` : ''}
                {previewIndex >= 0 ? ` · ${previewIndex + 1} / ${previewPool.length}` : ''}
              </p>
            </div>
            <div className="flex items-center gap-1.5 shrink-0">
              <button
                type="button"
                onClick={() => void handleShareSingle(previewItem)}
                className="w-9 h-9 rounded-full bg-white/10 hover:bg-white/20 flex items-center justify-center cursor-pointer"
                title="Share"
                aria-label="Share"
              >
                <Share2 className="w-4 h-4" />
              </button>
              <button
                type="button"
                onClick={() => void openExternally(previewItem)}
                className="w-9 h-9 rounded-full bg-white/10 hover:bg-white/20 flex items-center justify-center cursor-pointer"
                title="Open with external app"
                aria-label="Open with external app"
              >
                <ExternalLink className="w-4 h-4" />
              </button>
              <button
                type="button"
                onClick={() => {
                  const toDel = previewItem;
                  setPreviewItem(null);
                  requestDeleteWithSafetyCheck([toDel]);
                }}
                className="w-9 h-9 rounded-full bg-rose-500/20 hover:bg-rose-500/40 text-rose-300 flex items-center justify-center cursor-pointer"
                title="Delete"
                aria-label="Delete"
              >
                <Trash2 className="w-4 h-4" />
              </button>
            </div>
          </div>

          <div className="relative flex-1 min-h-0 flex items-center justify-center p-2 sm:p-6">
            {previewIndex > 0 && (
              <button
                type="button"
                onClick={() => setPreviewItem(previewPool[previewIndex - 1])}
                className="absolute left-2 sm:left-4 z-10 w-10 h-10 rounded-full bg-black/60 hover:bg-black/80 border border-white/15 flex items-center justify-center cursor-pointer"
                aria-label="Previous item"
              >
                <ChevronLeft className="w-5 h-5" />
              </button>
            )}

            {previewLoading ? (
              <div className="flex flex-col items-center gap-2 text-xs text-white/75">
                <Loader2 className="w-7 h-7 animate-spin text-emerald-400" />
                <span>Loading preview...</span>
              </div>
            ) : previewSrcUrl ? (
              isVideoFileItem(previewItem) ? (
                <video
                  key={previewSrcUrl}
                  src={previewSrcUrl}
                  controls
                  autoPlay
                  playsInline
                  className="max-w-full max-h-full rounded-xl bg-black"
                />
              ) : (
                <img
                  key={previewSrcUrl}
                  src={previewSrcUrl}
                  alt={previewItem.name}
                  referrerPolicy="no-referrer"
                  className="max-w-full max-h-full object-contain rounded-lg"
                />
              )
            ) : (
              <div className="flex flex-col items-center gap-3 text-center max-w-xs">
                <div className="w-48 h-48 rounded-2xl overflow-hidden border border-white/15">
                  <MediaThumbnail item={previewItem} iconSizeClass="w-12 h-12" />
                </div>
                <button
                  type="button"
                  onClick={() => void openExternally(previewItem)}
                  className="px-4 py-2 rounded-xl bg-emerald-600 text-white text-xs font-semibold cursor-pointer"
                >
                  Open in Default App
                </button>
              </div>
            )}

            {previewIndex >= 0 && previewIndex < previewPool.length - 1 && (
              <button
                type="button"
                onClick={() => setPreviewItem(previewPool[previewIndex + 1])}
                className="absolute right-2 sm:right-4 z-10 w-10 h-10 rounded-full bg-black/60 hover:bg-black/80 border border-white/15 flex items-center justify-center cursor-pointer"
                aria-label="Next item"
              >
                <ChevronRight className="w-5 h-5" />
              </button>
            )}
          </div>
        </div>
      )}

      {/* Explicit Confirmation Modal for Permanent Deletion */}
      {confirmDeleteItems && (
        <div className="fixed inset-0 z-50 bg-slate-950/70 backdrop-blur-sm flex items-center justify-center p-4">
          <div className="w-full max-w-md bg-white dark:bg-slate-900 border border-slate-200 dark:border-slate-800 rounded-2xl p-5 space-y-4 shadow-2xl">
            <div className="flex items-start gap-3">
              <div className="p-2.5 rounded-xl bg-rose-500/15 text-rose-600 dark:text-rose-400 shrink-0">
                <ShieldAlert className="w-5 h-5" />
              </div>
              <div className="space-y-1">
                <h4 className="text-sm font-bold text-slate-900 dark:text-white">
                  Confirm File Deletion
                </h4>
                <p className="text-xs text-slate-600 dark:text-slate-300 leading-relaxed">
                  {confirmDeleteItems.warningText}
                </p>
              </div>
            </div>
            <div className="flex items-center justify-end gap-2 pt-2">
              <button
                type="button"
                onClick={() => setConfirmDeleteItems(null)}
                className="px-4 py-2 rounded-xl bg-slate-100 dark:bg-slate-800 text-xs font-semibold text-slate-700 dark:text-slate-200 cursor-pointer"
              >
                Cancel
              </button>
              <button
                type="button"
                onClick={() => void executeConfirmedDelete()}
                className="px-4 py-2 rounded-xl bg-rose-600 hover:bg-rose-500 text-white text-xs font-semibold cursor-pointer"
              >
                Delete Permanently
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
};
