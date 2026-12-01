package com.movibe.myapp;

import android.Manifest;
import android.app.Activity;
import android.app.RecoverableSecurityException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentSender;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.os.StatFs;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.util.JsonReader;
import android.util.JsonToken;
import android.util.JsonWriter;
import android.webkit.MimeTypeMap;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.IntentSenderRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import com.getcapacitor.Bridge;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

@CapacitorPlugin(name = "PhoneManager")
public class PhoneManagerPlugin extends Plugin {

    private static final String PREFS_NAME = "movibe_phone_manager_prefs";
    private static final String KEY_SAF_TREES = "saf_tree_uris";
    private static final String KEY_SAF_FILES = "saf_file_uris";
    private static final String INDEX_CACHE_FILE = "movibe_file_index_v1.json";
    private static final int INDEX_CACHE_VERSION = 3;
    private static final long DUPLICATE_MIN_FILE_BYTES = 1024L;
    private static final long DUPLICATE_MAX_FILE_BYTES = 150L * 1024L * 1024L;
    private static final int MAX_DIRECT_SCAN_FILES = 15000;
    private static final int MAX_DIRECT_SCAN_DEPTH = 4;
    private static final long STAGE3_SCAN_BUDGET_MS = 12000L;

    private final ExecutorService scanExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService opExecutor = Executors.newFixedThreadPool(3);
    private final ExecutorService heavyExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService pdfThumbExecutor = Executors.newFixedThreadPool(2);
    private final Object indexBuildLock = new Object();
    private volatile FileIndexSnapshot cachedIndex = null;
    private ActivityResultLauncher<Intent> safTreeLauncher;
    private ActivityResultLauncher<Intent> safFilesLauncher;
    private ActivityResultLauncher<IntentSenderRequest> deleteConsentLauncher;
    private ActivityResultLauncher<Intent> allFilesAccessLauncher;
    private ActivityResultLauncher<String[]> legacyStoragePermLauncher;
    private String pendingSafCallId;
    private String pendingSafFilesCallId;
    private String pendingConsentCallId;
    private String pendingAllFilesCallId;
    private Runnable pendingConsentRetry;
    private Boolean lastKnownAllFilesGranted;

    @Override
    public void load() {
        lastKnownAllFilesGranted = hasAllFilesAccess();

        allFilesAccessLauncher = bridge.registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                PluginCall saved = pendingAllFilesCallId != null ? bridge.getSavedCall(pendingAllFilesCallId) : null;
                pendingAllFilesCallId = null;
                boolean granted = hasAllFilesAccess();
                emitAllFilesAccessChangeIfNeeded(granted);
                if (saved != null) {
                    JSObject res = buildAllFilesAccessPayload(granted, true, false);
                    saved.resolve(res);
                    bridge.releaseCall(saved);
                }
            }
        );

        legacyStoragePermLauncher = bridge.registerForActivityResult(
            new ActivityResultContracts.RequestMultiplePermissions(),
            permissions -> {
                PluginCall saved = pendingAllFilesCallId != null ? bridge.getSavedCall(pendingAllFilesCallId) : null;
                pendingAllFilesCallId = null;
                boolean granted = hasAllFilesAccess();
                emitAllFilesAccessChangeIfNeeded(granted);
                if (saved != null) {
                    JSObject res = buildAllFilesAccessPayload(granted, false, false);
                    saved.resolve(res);
                    bridge.releaseCall(saved);
                }
            }
        );

        safTreeLauncher = bridge.registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                PluginCall saved = pendingSafCallId != null ? bridge.getSavedCall(pendingSafCallId) : null;
                pendingSafCallId = null;
                if (saved == null) return;

                Intent data = result != null ? result.getData() : null;
                Uri treeUri = (result != null && result.getResultCode() == Activity.RESULT_OK && data != null)
                    ? data.getData()
                    : null;
                if (treeUri == null) {
                    JSObject res = new JSObject();
                    res.put("granted", false);
                    res.put("cancelled", true);
                    saved.resolve(res);
                    bridge.releaseCall(saved);
                    return;
                }

                try {
                    int flags = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                    if (flags != 0) {
                        getContext().getContentResolver().takePersistableUriPermission(treeUri, flags);
                    }
                } catch (Exception ignored) {}

                String label = treeUri.getLastPathSegment() != null ? treeUri.getLastPathSegment() : "Folder";
                saveSafTreeUri(treeUri.toString(), label);
                // Keep existing disk index; incremental sync picks up newly linked SAF folder immediately

                JSObject res = new JSObject();
                res.put("granted", true);
                res.put("treeUri", treeUri.toString());
                res.put("label", label);
                saved.resolve(res);
                bridge.releaseCall(saved);
            }
        );

        safFilesLauncher = bridge.registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                PluginCall saved = pendingSafFilesCallId != null ? bridge.getSavedCall(pendingSafFilesCallId) : null;
                pendingSafFilesCallId = null;
                if (saved == null) return;

                Intent data = result != null ? result.getData() : null;
                if (result == null || result.getResultCode() != Activity.RESULT_OK || data == null) {
                    JSObject res = new JSObject();
                    res.put("addedCount", 0);
                    res.put("cancelled", true);
                    saved.resolve(res);
                    bridge.releaseCall(saved);
                    return;
                }

                List<Uri> picked = new ArrayList<>();
                if (data.getClipData() != null) {
                    ClipData clip = data.getClipData();
                    for (int i = 0; i < clip.getItemCount(); i++) {
                        Uri u = clip.getItemAt(i).getUri();
                        if (u != null) picked.add(u);
                    }
                } else if (data.getData() != null) {
                    picked.add(data.getData());
                }

                int takeFlags = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                if (takeFlags == 0) takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION;
                for (Uri u : picked) {
                    try {
                        getContext().getContentResolver().takePersistableUriPermission(u, takeFlags);
                    } catch (Exception ignored) {}
                    saveSafFileUri(u.toString());
                }
                if (!picked.isEmpty()) {
                    // Keep existing disk index; incremental sync picks up newly picked SAF files
                }

                JSObject res = new JSObject();
                res.put("addedCount", picked.size());
                saved.resolve(res);
                bridge.releaseCall(saved);
            }
        );

        deleteConsentLauncher = bridge.registerForActivityResult(
            new ActivityResultContracts.StartIntentSenderForResult(),
            result -> {
                PluginCall saved = pendingConsentCallId != null ? bridge.getSavedCall(pendingConsentCallId) : null;
                Runnable retry = pendingConsentRetry;
                pendingConsentCallId = null;
                pendingConsentRetry = null;

                if (result != null && result.getResultCode() == Activity.RESULT_OK && retry != null) {
                    opExecutor.execute(retry);
                } else if (saved != null) {
                    JSObject res = new JSObject();
                    res.put("deletedCount", 0);
                    res.put("cancelled", true);
                    saved.resolve(res);
                    bridge.releaseCall(saved);
                }
            }
        );
    }

    private void saveSafTreeUri(String uriStr, String label) {
        try {
            SharedPreferences prefs = getContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            JSONArray arr = new JSONArray(prefs.getString(KEY_SAF_TREES, "[]"));
            JSONArray next = new JSONArray();
            JSONObject obj = new JSONObject();
            obj.put("uri", uriStr);
            obj.put("label", label);
            next.put(obj);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject existing = arr.optJSONObject(i);
                if (existing != null && !uriStr.equals(existing.optString("uri"))) {
                    next.put(existing);
                }
            }
            prefs.edit().putString(KEY_SAF_TREES, next.toString()).apply();
        } catch (Exception ignored) {}
    }

    private JSONArray getSavedSafTreeUris() {
        try {
            SharedPreferences prefs = getContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            return new JSONArray(prefs.getString(KEY_SAF_TREES, "[]"));
        } catch (Exception ignored) {
            return new JSONArray();
        }
    }

    private void saveSafFileUri(String uriStr) {
        try {
            SharedPreferences prefs = getContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            JSONArray arr = new JSONArray(prefs.getString(KEY_SAF_FILES, "[]"));
            JSONArray next = new JSONArray();
            next.put(uriStr);
            for (int i = 0; i < arr.length(); i++) {
                String existing = arr.optString(i, "");
                if (!existing.isEmpty() && !uriStr.equals(existing)) {
                    next.put(existing);
                }
            }
            prefs.edit().putString(KEY_SAF_FILES, next.toString()).apply();
        } catch (Exception ignored) {}
    }

    private JSONArray getSavedSafFileUris() {
        try {
            SharedPreferences prefs = getContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            return new JSONArray(prefs.getString(KEY_SAF_FILES, "[]"));
        } catch (Exception ignored) {
            return new JSONArray();
        }
    }

    @Override
    protected void handleOnResume() {
        super.handleOnResume();
        emitAllFilesAccessChangeIfNeeded(hasAllFilesAccess());
        JSObject resumed = new JSObject();
        resumed.put("granted", hasAllFilesAccess());
        resumed.put("hasMediaRead", hasStorageReadPermission());
        resumed.put("resumedAt", System.currentTimeMillis());
        notifyListeners("appResumed", resumed, true);
    }

    private void emitAllFilesAccessChangeIfNeeded(boolean nowGranted) {
        if (lastKnownAllFilesGranted == null || lastKnownAllFilesGranted != nowGranted) {
            lastKnownAllFilesGranted = nowGranted;
            invalidateFileIndex(true);
            JSObject ev = new JSObject();
            ev.put("granted", nowGranted);
            ev.put("hasMediaRead", hasStorageReadPermission());
            ev.put("sdkInt", Build.VERSION.SDK_INT);
            notifyListeners("allFilesAccessChanged", ev, true);
        }
    }

    private JSObject buildAllFilesAccessPayload(boolean granted, boolean openedSettings, boolean alreadyGranted) {
        JSObject res = new JSObject();
        res.put("granted", granted);
        res.put("supported", Build.VERSION.SDK_INT >= Build.VERSION_CODES.R);
        res.put("hasMediaRead", hasStorageReadPermission());
        res.put("sdkInt", Build.VERSION.SDK_INT);
        res.put("openedSettings", openedSettings);
        res.put("alreadyGranted", alreadyGranted);
        return res;
    }

    private boolean hasAllFilesAccess() {
        Context ctx = getContext();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        boolean readOk = ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            boolean writeOk = ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
            return readOk && writeOk;
        }
        return readOk;
    }

    private boolean hasStorageReadPermission() {
        if (hasAllFilesAccess()) {
            return true;
        }
        Context ctx = getContext();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            boolean imgs = ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED;
            boolean vids = ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED;
            boolean aud = ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_MEDIA_AUDIO) == PackageManager.PERMISSION_GRANTED;
            return imgs || vids || aud;
        }
        return ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    @PluginMethod
    public void getAllFilesAccessStatus(PluginCall call) {
        boolean granted = hasAllFilesAccess();
        lastKnownAllFilesGranted = granted;
        call.resolve(buildAllFilesAccessPayload(granted, false, false));
    }

    @PluginMethod
    public void requestAllFilesAccess(PluginCall call) {
        if (hasAllFilesAccess()) {
            call.resolve(buildAllFilesAccessPayload(true, false, true));
            return;
        }

        Activity activity = getActivity();
        Context ctx = getContext();
        if (activity == null) {
            call.resolve(buildAllFilesAccessPayload(false, false, false));
            return;
        }

        if (pendingAllFilesCallId != null) {
            PluginCall prev = bridge.getSavedCall(pendingAllFilesCallId);
            if (prev != null) {
                prev.resolve(buildAllFilesAccessPayload(hasAllFilesAccess(), false, false));
                bridge.releaseCall(prev);
            }
            pendingAllFilesCallId = null;
        }

        bridge.saveCall(call);
        pendingAllFilesCallId = call.getCallbackId();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.runOnUiThread(() -> {
                try {
                    Intent intent = new Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.fromParts("package", ctx.getPackageName(), null)
                    );
                    allFilesAccessLauncher.launch(intent);
                } catch (Exception firstErr) {
                    try {
                        Intent fallback = new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
                        allFilesAccessLauncher.launch(fallback);
                    } catch (Exception secondErr) {
                        try {
                            Intent appDetails = new Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", ctx.getPackageName(), null)
                            );
                            allFilesAccessLauncher.launch(appDetails);
                        } catch (Exception thirdErr) {
                            PluginCall saved = pendingAllFilesCallId != null ? bridge.getSavedCall(pendingAllFilesCallId) : null;
                            pendingAllFilesCallId = null;
                            if (saved != null) {
                                saved.resolve(buildAllFilesAccessPayload(false, false, false));
                                bridge.releaseCall(saved);
                            }
                        }
                    }
                }
            });
            return;
        }

        activity.runOnUiThread(() -> {
            try {
                if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                    legacyStoragePermLauncher.launch(new String[] {
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                    });
                } else {
                    legacyStoragePermLauncher.launch(new String[] {
                        Manifest.permission.READ_EXTERNAL_STORAGE
                    });
                }
            } catch (Exception e) {
                PluginCall saved = pendingAllFilesCallId != null ? bridge.getSavedCall(pendingAllFilesCallId) : null;
                pendingAllFilesCallId = null;
                if (saved != null) {
                    saved.resolve(buildAllFilesAccessPayload(hasAllFilesAccess(), false, false));
                    bridge.releaseCall(saved);
                }
            }
        });
    }

    private List<File> getAccessibleVolumeRoots(Context ctx) {
        List<File> roots = new ArrayList<>();
        Set<String> seenCanonical = new HashSet<>();

        File primary = Environment.getExternalStorageDirectory();
        if (primary != null && primary.exists() && primary.isDirectory() && primary.canRead()) {
            try {
                String canon = primary.getCanonicalPath();
                if (seenCanonical.add(canon)) {
                    roots.add(primary);
                }
            } catch (Exception ignored) {}
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                StorageManager sm = (StorageManager) ctx.getSystemService(Context.STORAGE_SERVICE);
                if (sm != null) {
                    for (StorageVolume vol : sm.getStorageVolumes()) {
                        File dir = vol.getDirectory();
                        if (dir != null && dir.exists() && dir.isDirectory() && dir.canRead()) {
                            String canon = dir.getCanonicalPath();
                            if (seenCanonical.add(canon)) {
                                roots.add(dir);
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}
        }

        try {
            File[] extAppDirs = ContextCompat.getExternalFilesDirs(ctx, null);
            if (extAppDirs != null) {
                for (File appDir : extAppDirs) {
                    if (appDir == null) continue;
                    String full = appDir.getAbsolutePath();
                    int androidIdx = full.indexOf("/Android/");
                    if (androidIdx <= 0) continue;
                    File volRoot = new File(full.substring(0, androidIdx));
                    if (volRoot.exists() && volRoot.isDirectory() && volRoot.canRead()) {
                        String canon = volRoot.getCanonicalPath();
                        if (seenCanonical.add(canon)) {
                            roots.add(volRoot);
                        }
                    }
                }
            }
        } catch (Exception ignored) {}

        return roots;
    }

    private boolean shouldSkipScanDirectory(File dir) {
        if (dir == null) return true;
        String name = dir.getName();
        if (name == null || name.isEmpty()) return true;
        // Skip hidden dot folders (.thumbnails, .trash, .shared, .links, .thumbs, .git, etc.)
        if (name.startsWith(".")) return true;
        String norm = dir.getAbsolutePath().replace('\\', '/').toLowerCase(Locale.US);
        // Never scan app-private data/obb, protected WhatsApp stores, caches, or stickers
        if (norm.endsWith("/android/data") || norm.contains("/android/data/")) return true;
        if (norm.endsWith("/android/obb") || norm.contains("/android/obb/")) return true;
        if (norm.endsWith("/whatsapp/databases") || norm.contains("/whatsapp/databases/")) return true;
        if (norm.endsWith("/whatsapp business/databases") || norm.contains("/whatsapp business/databases/")) return true;
        if (norm.endsWith("/whatsapp/backups") || norm.contains("/whatsapp/backups/")) return true;
        if (norm.endsWith("/whatsapp business/backups") || norm.contains("/whatsapp business/backups/")) return true;
        if (norm.contains("/whatsapp/cache") || norm.contains("/whatsapp business/cache")) return true;
        if (norm.contains("/whatsapp/temp") || norm.contains("/whatsapp business/temp")) return true;
        if (norm.contains("/whatsapp stickers") || norm.contains("/whatsapp business stickers")) return true;
        if (norm.contains("/stickerthumbs") || norm.contains("/stickers")) return true;
        if (norm.contains("/avatars") || norm.contains("/wallpaper")) return true;
        if (norm.endsWith("/node_modules") || norm.contains("/node_modules/")) return true;
        if (norm.endsWith("/lost.dir") || norm.contains("/lost.dir/")) return true;
        if (norm.endsWith("/cache") || norm.contains("/cache/")) return true;
        if (norm.endsWith("/logs") || norm.contains("/logs/") || norm.endsWith("/log") || norm.contains("/log/")) return true;
        if (norm.endsWith("/tmp") || norm.contains("/tmp/") || norm.endsWith("/temp") || norm.contains("/temp/")) return true;
        if (norm.contains("/miui/debug_log") || norm.contains("/miui/gallery/cloud")) return true;
        if (norm.contains("/tencent/") || norm.contains("/baidu/") || norm.contains("/__pycache__")) return true;
        return false;
    }

    private boolean isWhatsAppJunkFile(String name, String path, long size) {
        String lowerName = name != null ? name.toLowerCase(Locale.US) : "";
        String lowerPath = path != null ? path.replace('\\', '/').toLowerCase(Locale.US) : "";
        if (lowerName.isEmpty() || lowerName.startsWith(".") || ".nomedia".equals(lowerName)) return true;
        if (lowerName.startsWith("msgstore") || lowerName.contains(".crypt")) return true;
        if (lowerPath.contains("/.shared") || lowerPath.contains("/.links") || lowerPath.contains("/.thumbs")
            || lowerPath.contains("/sticker") || lowerPath.contains("/databases") || lowerPath.contains("/backups")
            || lowerPath.contains("/cache/")) {
            return true;
        }
        int dot = lowerName.lastIndexOf('.');
        if (dot < 0 || dot == lowerName.length() - 1) {
            // Extensionless hashed WhatsApp internal cache tokens (e.g., qonRooVuDPfRb...)
            return true;
        }
        if (size > 0L && size < 128L) {
            return true;
        }
        return false;
    }

    private boolean isGeneralJunkFile(String name, String path, long size) {
        if (isRestrictedScanPath(path)) return true;
        String lowerName = name != null ? name.toLowerCase(Locale.US) : "";
        if (lowerName.isEmpty() || ".nomedia".equals(lowerName) || lowerName.startsWith(".pending-")) return true;
        String lowerPath = path != null ? path.replace('\\', '/').toLowerCase(Locale.US) : "";
        if (lowerPath.contains("whatsapp")) {
            return isWhatsAppJunkFile(name, path, size);
        }
        return false;
    }

    private boolean isWithinSharedStorageRoots(File target) {
        if (target == null) return false;
        try {
            String targetCanon = target.getCanonicalPath();
            for (File root : getAccessibleVolumeRoots(getContext())) {
                String rootCanon = root.getCanonicalPath();
                if (targetCanon.equals(rootCanon) || targetCanon.startsWith(rootCanon + File.separator)) {
                    return true;
                }
            }
            File appExt = getContext().getExternalFilesDir(null);
            if (appExt != null) {
                String appCanon = appExt.getCanonicalPath();
                if (targetCanon.equals(appCanon) || targetCanon.startsWith(appCanon + File.separator)) {
                    return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private static class FileIndexSnapshot {
        long indexedAtMs;
        boolean allFilesGranted;
        boolean hasMediaRead;
        long totalBytes;
        long availableBytes;
        long usedBytes;
        long imgBytes;
        int imgCount;
        long vidBytes;
        int vidCount;
        long audBytes;
        int audCount;
        long docBytes;
        int docCount;
        long dlBytes;
        int dlCount;
        long otherBytes;
        int otherCount;
        final List<FileScanRecord> allRecords = new ArrayList<>();
        final List<FileScanRecord> imagesList = new ArrayList<>();
        final List<FileScanRecord> videosList = new ArrayList<>();
        final List<FileScanRecord> audioList = new ArrayList<>();
        final List<FileScanRecord> documentsList = new ArrayList<>();
        final List<FileScanRecord> downloadsList = new ArrayList<>();
        final List<FileScanRecord> otherList = new ArrayList<>();
        final List<FileScanRecord> whatsappList = new ArrayList<>();
        final List<FileScanRecord> largeFilesList = new ArrayList<>();
        final List<DuplicateGroupRecord> duplicateGroups = new ArrayList<>();
        long duplicateWastedBytes = 0L;
        boolean duplicatesComputed = false;
        boolean fromCache = false;
        long scanDurationMs = 0L;
    }

    private void invalidateFileIndex(boolean deleteDiskFile) {
        cachedIndex = null;
        if (deleteDiskFile) {
            try {
                File f = new File(getContext().getFilesDir(), INDEX_CACHE_FILE);
                if (f.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            } catch (Exception ignored) {}
        }
    }

    private long[] computeLiveStorageBytes(Context ctx) {
        StatFs primaryStat = new StatFs(Environment.getDataDirectory().getPath());
        long totalBytes = primaryStat.getTotalBytes();
        long availableBytes = primaryStat.getAvailableBytes();

        List<File> volumeRoots = getAccessibleVolumeRoots(ctx);
        File primaryRoot = Environment.getExternalStorageDirectory();
        String primaryCanon = "";
        try {
            primaryCanon = primaryRoot != null ? primaryRoot.getCanonicalPath() : "";
        } catch (Exception ignored) {}

        Set<String> countedStatSignatures = new HashSet<>();
        countedStatSignatures.add(totalBytes + ":" + availableBytes);
        for (File volRoot : volumeRoots) {
            try {
                String volCanon = volRoot.getCanonicalPath();
                if (volCanon.equals(primaryCanon)) continue;
                StatFs extraStat = new StatFs(volRoot.getAbsolutePath());
                long extraTotal = extraStat.getTotalBytes();
                long extraAvail = extraStat.getAvailableBytes();
                String sig = extraTotal + ":" + extraAvail;
                if (extraTotal > 0L && countedStatSignatures.add(sig)) {
                    totalBytes += extraTotal;
                    availableBytes += extraAvail;
                }
            } catch (Exception ignored) {}
        }
        long usedBytes = Math.max(0L, totalBytes - availableBytes);
        return new long[] { totalBytes, availableBytes, usedBytes };
    }

    private void pruneDeletedRecordsFromCache(Set<String> removedUris, Set<String> removedPaths) {
        if ((removedUris == null || removedUris.isEmpty()) && (removedPaths == null || removedPaths.isEmpty())) {
            return;
        }
        synchronized (indexBuildLock) {
            FileIndexSnapshot snap = cachedIndex;
            if (snap == null) {
                snap = loadIndexFromDisk(getContext(), hasAllFilesAccess(), hasStorageReadPermission());
            }
            if (snap == null || snap.allRecords.isEmpty()) return;

            List<String> dirPrefixes = new ArrayList<>();
            if (removedPaths != null) {
                for (String p : removedPaths) {
                    if (p != null && !p.isEmpty()) {
                        String norm = p.replace('\\', '/');
                        dirPrefixes.add(norm.endsWith("/") ? norm : norm + "/");
                    }
                }
            }

            List<FileScanRecord> kept = new ArrayList<>(snap.allRecords.size());
            boolean changed = false;
            for (FileScanRecord rec : snap.allRecords) {
                boolean remove = false;
                if (removedUris != null && rec.uri != null && removedUris.contains(rec.uri)) {
                    remove = true;
                }
                if (!remove && removedPaths != null && rec.path != null && !rec.path.isEmpty()) {
                    String recNorm = rec.path.replace('\\', '/');
                    if (removedPaths.contains(rec.path) || removedPaths.contains(recNorm)) {
                        remove = true;
                    } else {
                        for (String prefix : dirPrefixes) {
                            if (recNorm.startsWith(prefix)) {
                                remove = true;
                                break;
                            }
                        }
                    }
                }
                if (remove) {
                    changed = true;
                } else {
                    kept.add(rec);
                }
            }
            if (changed) {
                long[] liveStats = computeLiveStorageBytes(getContext());
                snap.totalBytes = liveStats[0];
                snap.availableBytes = liveStats[1];
                snap.usedBytes = liveStats[2];
                populateSnapshotBuckets(snap, kept);
                snap.indexedAtMs = System.currentTimeMillis();
                snap.duplicatesComputed = false;
                snap.duplicateGroups.clear();
                snap.duplicateWastedBytes = 0L;
                cachedIndex = snap;
                saveIndexToDisk(getContext(), snap);
            }
        }
    }

    private FileIndexSnapshot getOrBuildFileIndex(boolean forceRefresh) {
        return getOrBuildFileIndexMode(forceRefresh ? "full" : "cached");
    }

    private FileIndexSnapshot getOrBuildFileIndexMode(String mode) {
        boolean nowAllFiles = hasAllFilesAccess();
        boolean nowMediaRead = hasStorageReadPermission();
        Context ctx = getContext();
        String safeMode = mode != null ? mode.trim().toLowerCase(Locale.US) : "cached";
        if (!"full".equals(safeMode) && !"incremental".equals(safeMode)) {
            safeMode = "cached";
        }

        FileIndexSnapshot fast = cachedIndex;
        if ("cached".equals(safeMode) && fast != null && fast.allFilesGranted == nowAllFiles && fast.hasMediaRead == nowMediaRead) {
            long[] liveStats = computeLiveStorageBytes(ctx);
            fast.totalBytes = liveStats[0];
            fast.availableBytes = liveStats[1];
            fast.usedBytes = liveStats[2];
            fast.fromCache = true;
            return fast;
        }

        synchronized (indexBuildLock) {
            FileIndexSnapshot base = cachedIndex;
            if (base != null && (base.allFilesGranted != nowAllFiles || base.hasMediaRead != nowMediaRead)) {
                base = null;
            }
            if (!"full".equals(safeMode)) {
                if (base == null) {
                    base = loadIndexFromDisk(ctx, nowAllFiles, nowMediaRead);
                    if (base != null) {
                        cachedIndex = base;
                    }
                }
                if ("cached".equals(safeMode) && base != null) {
                    long[] liveStats = computeLiveStorageBytes(ctx);
                    base.totalBytes = liveStats[0];
                    base.availableBytes = liveStats[1];
                    base.usedBytes = liveStats[2];
                    base.fromCache = true;
                    return base;
                }
                if ("incremental".equals(safeMode) && base != null) {
                    return refreshIndexIncremental(ctx, base);
                }
            }

            long startMs = System.currentTimeMillis();
            FileIndexSnapshot built = buildFreshFileIndex(ctx, nowAllFiles, nowMediaRead);
            built.scanDurationMs = Math.max(1L, System.currentTimeMillis() - startMs);
            built.fromCache = false;
            cachedIndex = built;
            saveIndexToDisk(ctx, built);
            return built;
        }
    }

    private boolean isIndexCatalogChanged(List<FileScanRecord> oldList, List<FileScanRecord> newList) {
        if (oldList.size() != newList.size()) return true;
        long oldSizeSum = 0L;
        long oldHashSum = 0L;
        for (FileScanRecord r : oldList) {
            oldSizeSum += r.size;
            long h = (r.uri != null ? r.uri.hashCode() : 0) * 31L + r.dateModified;
            oldHashSum += h;
        }
        long newSizeSum = 0L;
        long newHashSum = 0L;
        for (FileScanRecord r : newList) {
            newSizeSum += r.size;
            long h = (r.uri != null ? r.uri.hashCode() : 0) * 31L + r.dateModified;
            newHashSum += h;
        }
        return oldSizeSum != newSizeSum || oldHashSum != newHashSum;
    }

    private boolean isShallowRefreshedFilePath(String rawPath, List<String> volumeRoots) {
        if (rawPath == null || rawPath.isEmpty()) return false;
        String norm = rawPath.replace('\\', '/').toLowerCase(Locale.US);
        if (norm.contains("/whatsapp/media/") || norm.contains("/whatsapp business/media/")) {
            return true;
        }
        for (String root : volumeRoots) {
            if (!norm.startsWith(root + "/")) continue;
            String rel = norm.substring(root.length() + 1);
            if (!rel.contains("/")) {
                // Direct top-level file on volume root
                return true;
            }
            if (rel.startsWith("download/") || rel.startsWith("documents/")) {
                int slashCount = 0;
                for (int i = 0; i < rel.length(); i++) {
                    if (rel.charAt(i) == '/') slashCount++;
                }
                if (slashCount <= 3) {
                    return true;
                }
            }
        }
        return false;
    }

    private FileIndexSnapshot refreshIndexIncremental(Context ctx, FileIndexSnapshot base) {
        long startMs = System.currentTimeMillis();
        ContentResolver resolver = ctx.getContentResolver();
        List<FileScanRecord> rawList = new ArrayList<>(Math.max(256, base.allRecords.size()));
        Set<String> seenUris = new HashSet<>();
        Set<String> seenPaths = new HashSet<>();

        // Stage 1 (~80-150ms): Fast MediaStore SQLite query picks up all newest/edited media & drops deleted items
        queryMediaStoreCollections(resolver, rawList, seenUris, seenPaths);

        // Stage 2 (~50-100ms): Fast WhatsApp & WhatsApp Business media check
        collectWhatsAppMediaExplicitly(ctx, rawList, seenPaths, seenUris);

        // Stage 3-light (~40ms): Top-level files, shallow Downloads/Documents, and SAF items
        List<File> roots = getAccessibleVolumeRoots(ctx);
        List<String> normRoots = new ArrayList<>(roots.size());
        for (File volRoot : roots) {
            normRoots.add(volRoot.getAbsolutePath().replace('\\', '/').toLowerCase(Locale.US));
            File[] topEntries = volRoot.listFiles();
            if (topEntries != null) {
                for (File entry : topEntries) {
                    if (entry.isFile()) {
                        String absPath = entry.getAbsolutePath();
                        if (seenPaths.contains(absPath)) continue;
                        long sz = entry.length();
                        String name = entry.getName();
                        if (sz > 0L && !isGeneralJunkFile(name, absPath, sz) && seenPaths.add(absPath)) {
                            FileScanRecord rec = new FileScanRecord();
                            rec.id = "fs-" + absPath.hashCode();
                            rec.name = name;
                            rec.uri = Uri.fromFile(entry).toString();
                            rec.path = absPath;
                            rec.size = sz;
                            rec.dateModified = entry.lastModified();
                            rec.mimeType = guessMimeFromName(name);
                            rec.category = classifyFileCategory(name, rec.mimeType, absPath.toLowerCase(Locale.US));
                            rawList.add(rec);
                            seenUris.add(rec.uri);
                        }
                    }
                }
            }
            File dlSub = new File(volRoot, Environment.DIRECTORY_DOWNLOADS);
            if (dlSub.exists() && dlSub.isDirectory() && dlSub.canRead()) {
                scanDirFilesRecursive(dlSub, 0, 2, rawList, seenPaths, false);
            }
            File docsSub = new File(volRoot, Environment.DIRECTORY_DOCUMENTS);
            if (docsSub.exists() && docsSub.isDirectory() && docsSub.canRead()) {
                scanDirFilesRecursive(docsSub, 0, 2, rawList, seenPaths, false);
            }
        }
        for (FileScanRecord r : rawList) {
            if (r.uri != null) seenUris.add(r.uri);
        }

        // Persisted SAF trees & picked SAF files
        JSONArray safArr = getSavedSafTreeUris();
        for (int i = 0; i < safArr.length(); i++) {
            JSONObject obj = safArr.optJSONObject(i);
            if (obj == null) continue;
            String treeStr = obj.optString("uri", "");
            if (!treeStr.isEmpty()) {
                scanSafTreeRecursive(Uri.parse(treeStr), null, 0, 4, rawList, seenUris, seenPaths, false);
            }
        }
        JSONArray safFiles = getSavedSafFileUris();
        for (int i = 0; i < safFiles.length(); i++) {
            String fileUriStr = safFiles.optString(i, "");
            if (fileUriStr.isEmpty() || seenUris.contains(fileUriStr)) continue;
            Uri fileUri = Uri.parse(fileUriStr);
            try (Cursor fc = resolver.query(
                fileUri,
                new String[] { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE },
                null, null, null
            )) {
                if (fc != null && fc.moveToFirst()) {
                    String name = fc.getString(0);
                    long sz = fc.isNull(1) ? 0L : fc.getLong(1);
                    if (name != null && !name.isEmpty()) {
                        seenUris.add(fileUriStr);
                        String mime = resolver.getType(fileUri);
                        if (mime == null || mime.isEmpty()) mime = guessMimeFromName(name);
                        FileScanRecord rec = new FileScanRecord();
                        rec.id = "saf-doc-" + fileUriStr.hashCode();
                        rec.name = name;
                        rec.uri = fileUriStr;
                        String decodedUriPath = Uri.decode(fileUriStr);
                        rec.path = decodedUriPath != null ? decodedUriPath : "Picked Document";
                        rec.size = Math.max(0L, sz);
                        rec.dateModified = getSafDocLastModified(resolver, fileUri);
                        rec.mimeType = mime;
                        rec.category = classifyFileCategory(name, mime, "documents");
                        rawList.add(rec);
                    }
                }
            } catch (Exception ignored) {}
        }

        // Preserve all older custom-subfolder files from the one-time full scan without re-walking deep FUSE trees
        for (FileScanRecord old : base.allRecords) {
            if (old.uri == null || old.uri.isEmpty() || seenUris.contains(old.uri)) continue;
            if (old.uri.startsWith("content://")) continue;
            if (old.path != null && seenPaths.contains(old.path)) continue;
            if (isShallowRefreshedFilePath(old.path, normRoots)) continue;
            seenUris.add(old.uri);
            if (old.path != null && !old.path.isEmpty()) seenPaths.add(old.path);
            rawList.add(old);
        }

        Collections.sort(rawList, (a, b) -> Long.compare(b.dateModified, a.dateModified));
        boolean catalogChanged = isIndexCatalogChanged(base.allRecords, rawList);

        long[] liveStats = computeLiveStorageBytes(ctx);
        if (!catalogChanged) {
            base.totalBytes = liveStats[0];
            base.availableBytes = liveStats[1];
            base.usedBytes = liveStats[2];
            base.indexedAtMs = System.currentTimeMillis();
            base.scanDurationMs = Math.max(1L, System.currentTimeMillis() - startMs);
            base.fromCache = true;
            cachedIndex = base;
            return base;
        }

        FileIndexSnapshot updated = new FileIndexSnapshot();
        updated.indexedAtMs = System.currentTimeMillis();
        updated.allFilesGranted = base.allFilesGranted;
        updated.hasMediaRead = base.hasMediaRead;
        updated.totalBytes = liveStats[0];
        updated.availableBytes = liveStats[1];
        updated.usedBytes = liveStats[2];
        populateSnapshotBuckets(updated, rawList);
        updated.duplicatesComputed = false;
        updated.scanDurationMs = Math.max(1L, System.currentTimeMillis() - startMs);
        updated.fromCache = false;
        cachedIndex = updated;
        saveIndexToDisk(ctx, updated);
        return updated;
    }

    private Map<String, Long> loadMediaDurationsByPath(ContentResolver resolver, Uri collectionUri) {
        Map<String, Long> map = new HashMap<>();
        try (Cursor c = resolver.query(
            collectionUri,
            new String[] { MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.DURATION },
            MediaStore.MediaColumns.DURATION + " > 0",
            null,
            null
        )) {
            if (c != null) {
                int dataIdx = c.getColumnIndex(MediaStore.MediaColumns.DATA);
                int durIdx = c.getColumnIndex(MediaStore.MediaColumns.DURATION);
                while (c.moveToNext()) {
                    String p = dataIdx >= 0 ? c.getString(dataIdx) : null;
                    long d = durIdx >= 0 ? c.getLong(durIdx) : 0L;
                    if (p != null && !p.isEmpty() && d > 0L) {
                        map.put(p, d);
                    }
                }
            }
        } catch (Exception ignored) {}
        return map;
    }

    private void queryMediaStoreCollections(
        ContentResolver resolver,
        List<FileScanRecord> rawList,
        Set<String> seenUris,
        Set<String> seenPaths
    ) {
        List<Uri> collectionList = new ArrayList<>(Arrays.asList(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Files.getContentUri("external")
        ));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            collectionList.add(MediaStore.Downloads.EXTERNAL_CONTENT_URI);
        }

        for (int cIdx = 0; cIdx < collectionList.size(); cIdx++) {
            Uri col = collectionList.get(cIdx);
            List<String> proj = new ArrayList<>(Arrays.asList(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.DATA
            ));
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                proj.add(MediaStore.MediaColumns.RELATIVE_PATH);
            }
            if (cIdx == 1 || cIdx == 2) {
                proj.add(MediaStore.MediaColumns.DURATION);
            }
            try (Cursor c = resolver.query(
                col,
                proj.toArray(new String[0]),
                MediaStore.MediaColumns.SIZE + " > 0",
                null,
                MediaStore.MediaColumns.DATE_MODIFIED + " DESC"
            )) {
                if (c == null) continue;
                int idCol = c.getColumnIndex(MediaStore.MediaColumns._ID);
                int nameCol = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME);
                int sizeCol = c.getColumnIndex(MediaStore.MediaColumns.SIZE);
                int dateCol = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED);
                int mimeCol = c.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE);
                int dataCol = c.getColumnIndex(MediaStore.MediaColumns.DATA);
                int relCol = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ? c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH) : -1;
                int durCol = (cIdx == 1 || cIdx == 2) ? c.getColumnIndex(MediaStore.MediaColumns.DURATION) : -1;

                while (c.moveToNext()) {
                    long id = idCol >= 0 ? c.getLong(idCol) : -1L;
                    long sz = sizeCol >= 0 ? c.getLong(sizeCol) : 0L;
                    if (id <= 0 || sz <= 0L) continue;
                    Uri itemUri = ContentUris.withAppendedId(col, id);
                    String uriStr = itemUri.toString();
                    String name = nameCol >= 0 ? c.getString(nameCol) : "";
                    if (name == null || name.isEmpty()) continue;

                    String dataPath = dataCol >= 0 ? c.getString(dataCol) : "";
                    String relPath = relCol >= 0 ? c.getString(relCol) : "";
                    String combinedPath = (dataPath != null && !dataPath.isEmpty()) ? dataPath : (relPath != null ? relPath : "");
                    if (isRestrictedScanPath(dataPath) || isRestrictedScanPath(relPath) || isGeneralJunkFile(name, combinedPath, sz)) {
                        continue;
                    }

                    if (seenUris.contains(uriStr)) continue;
                    if (dataPath != null && !dataPath.isEmpty() && seenPaths.contains(dataPath)) continue;
                    seenUris.add(uriStr);
                    if (dataPath != null && !dataPath.isEmpty()) seenPaths.add(dataPath);

                    String mime = mimeCol >= 0 ? c.getString(mimeCol) : "";
                    String folderLower = ((relPath != null ? relPath : "") + " " + (dataPath != null ? dataPath : "")).toLowerCase(Locale.US);
                    String cat = cIdx == 0 ? "images" : cIdx == 1 ? "videos" : cIdx == 2 ? "audio" : classifyFileCategory(name, mime, folderLower);

                    FileScanRecord rec = new FileScanRecord();
                    rec.id = cIdx + "-" + id;
                    rec.name = name;
                    rec.uri = uriStr;
                    rec.path = combinedPath;
                    rec.size = sz;
                    rec.dateModified = dateCol >= 0 ? c.getLong(dateCol) * 1000L : 0L;
                    rec.mimeType = (mime != null && !mime.isEmpty()) ? mime : guessMimeFromName(name);
                    rec.category = cat;
                    rec.durationMs = durCol >= 0 ? Math.max(0L, c.getLong(durCol)) : 0L;
                    rawList.add(rec);
                }
            } catch (Exception ignored) {}
        }
    }

    private void collectWhatsAppMediaExplicitly(
        Context ctx,
        List<FileScanRecord> out,
        Set<String> seenPaths,
        Set<String> seenUris
    ) {
        String[] baseMediaRelPaths = new String[] {
            "Android/media/com.whatsapp/WhatsApp/Media",
            "WhatsApp/Media",
            "Android/media/com.whatsapp.w4b/WhatsApp Business/Media",
            "WhatsApp Business/Media"
        };
        String[] mediaSubfolders = new String[] {
            "WhatsApp Images",
            "WhatsApp Video",
            "WhatsApp Video Notes",
            "WhatsApp Audio",
            "WhatsApp Voice Notes",
            "WhatsApp Documents",
            "WhatsApp Animated Gifs",
            "WhatsApp Business Images",
            "WhatsApp Business Video",
            "WhatsApp Business Video Notes",
            "WhatsApp Business Audio",
            "WhatsApp Business Voice Notes",
            "WhatsApp Business Documents",
            "WhatsApp Business Animated Gifs"
        };

        Set<String> visitedDirs = new HashSet<>();
        for (File volRoot : getAccessibleVolumeRoots(ctx)) {
            for (String relBase : baseMediaRelPaths) {
                File mediaBase = new File(volRoot, relBase);
                if (!mediaBase.exists() || !mediaBase.isDirectory() || !mediaBase.canRead()) continue;

                // Explicitly walk every known media directory regardless of .nomedia
                for (String subName : mediaSubfolders) {
                    File subDir = new File(mediaBase, subName);
                    if (subDir.exists() && subDir.isDirectory() && subDir.canRead()) {
                        scanSharedVolumeRecursive(subDir, 0, 3, out, seenPaths, visitedDirs, MAX_DIRECT_SCAN_FILES, false, 0L);
                    }
                }
            }
        }
        for (FileScanRecord rec : out) {
            if (rec.uri != null) seenUris.add(rec.uri);
        }
    }

    private FileIndexSnapshot buildFreshFileIndex(Context ctx, boolean allFilesGranted, boolean hasMediaRead) {
        FileIndexSnapshot snap = new FileIndexSnapshot();
        snap.indexedAtMs = System.currentTimeMillis();
        snap.allFilesGranted = allFilesGranted;
        snap.hasMediaRead = hasMediaRead;

        long[] stats = computeLiveStorageBytes(ctx);
        snap.totalBytes = stats[0];
        snap.availableBytes = stats[1];
        snap.usedBytes = stats[2];

        ContentResolver resolver = ctx.getContentResolver();
        List<FileScanRecord> rawList = new ArrayList<>();
        Set<String> seenUris = new HashSet<>();
        Set<String> seenPaths = new HashSet<>();

        // Stage 1 (~150ms): Fast MediaStore SQLite query provides instant catalog + media durations
        queryMediaStoreCollections(resolver, rawList, seenUris, seenPaths);

        // Stage 2 (~100ms): Explicit WhatsApp & WhatsApp Business Media discovery (handles .nomedia Voice Notes, Audio, Sent)
        collectWhatsAppMediaExplicitly(ctx, rawList, seenPaths, seenUris);

        if (allFilesGranted) {
            // Stage 3: Bounded shared storage walk (max 12s) to catch custom folders, docs, APKs & archives
            Set<String> visitedDirs = new HashSet<>();
            long stage3DeadlineMs = System.currentTimeMillis() + STAGE3_SCAN_BUDGET_MS;
            for (File volRoot : getAccessibleVolumeRoots(ctx)) {
                if (rawList.size() >= MAX_DIRECT_SCAN_FILES || System.currentTimeMillis() > stage3DeadlineMs) break;
                File[] topEntries = volRoot.listFiles();
                if (topEntries == null) continue;
                for (File entry : topEntries) {
                    if (rawList.size() >= MAX_DIRECT_SCAN_FILES || System.currentTimeMillis() > stage3DeadlineMs) break;
                    if (entry.isDirectory()) {
                        String dirName = entry.getName();
                        if ("Android".equalsIgnoreCase(dirName)) {
                            // Android/data and Android/obb are restricted; Android/media WhatsApp already scanned above
                            continue;
                        }
                        scanSharedVolumeRecursive(
                            entry,
                            0,
                            MAX_DIRECT_SCAN_DEPTH,
                            rawList,
                            seenPaths,
                            visitedDirs,
                            MAX_DIRECT_SCAN_FILES,
                            false,
                            stage3DeadlineMs
                        );
                    } else if (entry.isFile()) {
                        String absPath = entry.getAbsolutePath();
                        if (seenPaths.contains(absPath)) continue;
                        long sz = entry.length();
                        String name = entry.getName();
                        if (sz > 0L && !isGeneralJunkFile(name, absPath, sz) && seenPaths.add(absPath)) {
                            FileScanRecord rec = new FileScanRecord();
                            rec.id = "fs-" + absPath.hashCode();
                            rec.name = name;
                            rec.uri = Uri.fromFile(entry).toString();
                            rec.path = absPath;
                            rec.size = sz;
                            rec.dateModified = entry.lastModified();
                            rec.mimeType = guessMimeFromName(name);
                            rec.category = classifyFileCategory(name, rec.mimeType, absPath.toLowerCase(Locale.US));
                            rawList.add(rec);
                        }
                    }
                }
            }
        } else {
            // Scan readable public Documents & Downloads directories when All Files Access isn't granted
            File docsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS);
            if (docsDir != null && docsDir.exists() && docsDir.isDirectory() && docsDir.canRead()) {
                scanDirFilesRecursive(docsDir, 0, 3, rawList, seenPaths, false);
            }
            File dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (dlDir != null && dlDir.exists() && dlDir.isDirectory() && dlDir.canRead()) {
                scanDirFilesRecursive(dlDir, 0, 2, rawList, seenPaths, false);
            }
        }

        // Persisted SAF trees & picked SAF files (always honored as fallback for Android-restricted folders)
        JSONArray safArr = getSavedSafTreeUris();
        for (int i = 0; i < safArr.length(); i++) {
            JSONObject obj = safArr.optJSONObject(i);
            if (obj == null) continue;
            String treeStr = obj.optString("uri", "");
            if (!treeStr.isEmpty()) {
                scanSafTreeRecursive(Uri.parse(treeStr), null, 0, 4, rawList, seenUris, seenPaths, false);
            }
        }

        JSONArray safFiles = getSavedSafFileUris();
        for (int i = 0; i < safFiles.length(); i++) {
            String fileUriStr = safFiles.optString(i, "");
            if (fileUriStr.isEmpty() || seenUris.contains(fileUriStr)) continue;
            Uri fileUri = Uri.parse(fileUriStr);
            try (Cursor fc = resolver.query(
                fileUri,
                new String[] { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE },
                null, null, null
            )) {
                if (fc != null && fc.moveToFirst()) {
                    String name = fc.getString(0);
                    long sz = fc.isNull(1) ? 0L : fc.getLong(1);
                    if (name != null && !name.isEmpty()) {
                        seenUris.add(fileUriStr);
                        String mime = resolver.getType(fileUri);
                        if (mime == null || mime.isEmpty()) mime = guessMimeFromName(name);
                        FileScanRecord rec = new FileScanRecord();
                        rec.id = "saf-doc-" + fileUriStr.hashCode();
                        rec.name = name;
                        rec.uri = fileUriStr;
                        String decodedUriPath = Uri.decode(fileUriStr);
                        rec.path = decodedUriPath != null ? decodedUriPath : "Picked Document";
                        rec.size = Math.max(0L, sz);
                        rec.dateModified = getSafDocLastModified(resolver, fileUri);
                        rec.mimeType = mime;
                        rec.category = classifyFileCategory(name, mime, "documents");
                        rawList.add(rec);
                    }
                }
            } catch (Exception ignored) {}
        }

        Collections.sort(rawList, (a, b) -> Long.compare(b.dateModified, a.dateModified));
        populateSnapshotBuckets(snap, rawList);
        // Compute duplicate SHA-256 hashes lazily in findDuplicates() so initial file indexing finishes in ~1-2s
        snap.duplicatesComputed = false;
        return snap;
    }

    private void populateSnapshotBuckets(FileIndexSnapshot snap, List<FileScanRecord> records) {
        snap.allRecords.clear();
        snap.imagesList.clear();
        snap.videosList.clear();
        snap.audioList.clear();
        snap.documentsList.clear();
        snap.downloadsList.clear();
        snap.otherList.clear();
        snap.whatsappList.clear();
        snap.largeFilesList.clear();

        snap.imgBytes = 0L; snap.imgCount = 0;
        snap.vidBytes = 0L; snap.vidCount = 0;
        snap.audBytes = 0L; snap.audCount = 0;
        snap.docBytes = 0L; snap.docCount = 0;
        snap.dlBytes = 0L; snap.dlCount = 0;
        snap.otherBytes = 0L; snap.otherCount = 0;

        long minLargeBytes = 5L * 1024L * 1024L;
        for (FileScanRecord rec : records) {
            snap.allRecords.add(rec);
            if (rec.size >= minLargeBytes) {
                snap.largeFilesList.add(rec);
            }
            if ("images".equals(rec.category)) {
                snap.imgBytes += rec.size;
                snap.imgCount++;
                snap.imagesList.add(rec);
            } else if ("videos".equals(rec.category)) {
                snap.vidBytes += rec.size;
                snap.vidCount++;
                snap.videosList.add(rec);
            } else if ("audio".equals(rec.category)) {
                snap.audBytes += rec.size;
                snap.audCount++;
                snap.audioList.add(rec);
            } else if ("documents".equals(rec.category)) {
                snap.docBytes += rec.size;
                snap.docCount++;
                snap.documentsList.add(rec);
            } else if ("downloads".equals(rec.category)) {
                snap.dlBytes += rec.size;
                snap.dlCount++;
            } else {
                snap.otherBytes += rec.size;
                snap.otherCount++;
                snap.otherList.add(rec);
            }

            String pLower = rec.path != null ? rec.path.toLowerCase(Locale.US) : "";
            String uLower = rec.uri != null ? Uri.decode(rec.uri).toLowerCase(Locale.US) : "";
            if (pLower.contains("/download") || pLower.startsWith("download") || uLower.contains("download") || "downloads".equals(rec.category)) {
                FileScanRecord dlCopy = copyRecordWithCategory(rec, classifyDownloadKind(rec.name, rec.mimeType, rec.dateModified));
                snap.downloadsList.add(dlCopy);
            }

            String waCheck = (pLower + " " + (rec.name != null ? rec.name.toLowerCase(Locale.US) : ""));
            if (waCheck.contains("whatsapp") && !isRestrictedScanPath(rec.path) && !isWhatsAppJunkFile(rec.name, rec.path, rec.size)) {
                String waCat = classifyWhatsAppSubcategory(rec);
                if (waCat != null) {
                    FileScanRecord waCopy = copyRecordWithCategory(rec, waCat);
                    snap.whatsappList.add(waCopy);
                }
            }
        }
        if (snap.largeFilesList.size() > 1) {
            Collections.sort(snap.largeFilesList, (a, b) -> Long.compare(b.size, a.size));
        }
    }

    private FileScanRecord copyRecordWithCategory(FileScanRecord src, String catOverride) {
        FileScanRecord r = new FileScanRecord();
        r.id = src.id;
        r.name = src.name;
        r.uri = src.uri;
        r.path = src.path;
        r.size = src.size;
        r.dateModified = src.dateModified;
        r.mimeType = src.mimeType;
        r.category = catOverride;
        r.durationMs = src.durationMs;
        r.width = src.width;
        r.height = src.height;
        return r;
    }

    private void saveIndexToDisk(Context ctx, FileIndexSnapshot snap) {
        File target = new File(ctx.getFilesDir(), INDEX_CACHE_FILE);
        File tmp = new File(ctx.getFilesDir(), INDEX_CACHE_FILE + ".tmp");
        try (JsonWriter writer = new JsonWriter(new OutputStreamWriter(new BufferedOutputStream(new FileOutputStream(tmp)), StandardCharsets.UTF_8))) {
            writer.beginObject();
            writer.name("version").value(INDEX_CACHE_VERSION);
            writer.name("indexedAtMs").value(snap.indexedAtMs);
            writer.name("allFilesGranted").value(snap.allFilesGranted);
            writer.name("hasMediaRead").value(snap.hasMediaRead);
            writer.name("duplicatesComputed").value(snap.duplicatesComputed);
            writer.name("duplicateWastedBytes").value(snap.duplicateWastedBytes);
            writer.name("records").beginArray();
            for (FileScanRecord r : snap.allRecords) {
                writer.beginObject();
                writer.name("id").value(r.id != null ? r.id : "");
                writer.name("name").value(r.name != null ? r.name : "");
                writer.name("uri").value(r.uri != null ? r.uri : "");
                writer.name("path").value(r.path != null ? r.path : "");
                writer.name("size").value(r.size);
                writer.name("dateModified").value(r.dateModified);
                writer.name("mimeType").value(r.mimeType != null ? r.mimeType : "");
                writer.name("category").value(r.category != null ? r.category : "other");
                if (r.durationMs > 0L) writer.name("durationMs").value(r.durationMs);
                writer.endObject();
            }
            writer.endArray();
            writer.name("duplicateGroups").beginArray();
            for (DuplicateGroupRecord grp : snap.duplicateGroups) {
                writer.beginObject();
                writer.name("hash").value(grp.hash != null ? grp.hash : "");
                writer.name("size").value(grp.size);
                writer.name("category").value(grp.category != null ? grp.category : "other");
                writer.name("wastedBytes").value(grp.wastedBytes);
                writer.name("uris").beginArray();
                for (FileScanRecord f : grp.files) {
                    if (f.uri != null) writer.value(f.uri);
                }
                writer.endArray();
                writer.endObject();
            }
            writer.endArray();
            writer.endObject();
            writer.flush();
        } catch (Exception e) {
            if (tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            return;
        }
        if (tmp.exists()) {
            //noinspection ResultOfMethodCallIgnored
            if (!tmp.renameTo(target)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    private FileIndexSnapshot loadIndexFromDisk(Context ctx, boolean expectedAllFiles, boolean expectedMediaRead) {
        File cacheFile = new File(ctx.getFilesDir(), INDEX_CACHE_FILE);
        if (!cacheFile.exists() || cacheFile.length() == 0L) return null;

        FileIndexSnapshot snap = new FileIndexSnapshot();
        List<FileScanRecord> records = new ArrayList<>();
        List<String> rawDupHashes = new ArrayList<>();
        List<Long> rawDupSizes = new ArrayList<>();
        List<String> rawDupCats = new ArrayList<>();
        List<Long> rawDupWasted = new ArrayList<>();
        List<List<String>> rawDupUris = new ArrayList<>();
        int version = 0;

        try (JsonReader reader = new JsonReader(new InputStreamReader(new BufferedInputStream(new FileInputStream(cacheFile)), StandardCharsets.UTF_8))) {
            reader.beginObject();
            while (reader.hasNext()) {
                String key = reader.nextName();
                if ("version".equals(key)) {
                    version = reader.nextInt();
                } else if ("indexedAtMs".equals(key)) {
                    snap.indexedAtMs = reader.nextLong();
                } else if ("allFilesGranted".equals(key)) {
                    snap.allFilesGranted = reader.nextBoolean();
                } else if ("hasMediaRead".equals(key)) {
                    snap.hasMediaRead = reader.nextBoolean();
                } else if ("duplicatesComputed".equals(key)) {
                    snap.duplicatesComputed = reader.nextBoolean();
                } else if ("duplicateWastedBytes".equals(key)) {
                    snap.duplicateWastedBytes = reader.nextLong();
                } else if ("records".equals(key)) {
                    reader.beginArray();
                    while (reader.hasNext()) {
                        FileScanRecord r = new FileScanRecord();
                        reader.beginObject();
                        while (reader.hasNext()) {
                            String rk = reader.nextName();
                            if (reader.peek() == JsonToken.NULL) {
                                reader.nextNull();
                                continue;
                            }
                            if ("id".equals(rk)) r.id = reader.nextString();
                            else if ("name".equals(rk)) r.name = reader.nextString();
                            else if ("uri".equals(rk)) r.uri = reader.nextString();
                            else if ("path".equals(rk)) r.path = reader.nextString();
                            else if ("size".equals(rk)) r.size = reader.nextLong();
                            else if ("dateModified".equals(rk)) r.dateModified = reader.nextLong();
                            else if ("mimeType".equals(rk)) r.mimeType = reader.nextString();
                            else if ("category".equals(rk)) r.category = reader.nextString();
                            else if ("durationMs".equals(rk)) r.durationMs = reader.nextLong();
                            else reader.skipValue();
                        }
                        reader.endObject();
                        if (r.uri != null && !r.uri.isEmpty()) {
                            records.add(r);
                        }
                    }
                    reader.endArray();
                } else if ("duplicateGroups".equals(key)) {
                    reader.beginArray();
                    while (reader.hasNext()) {
                        String hash = "";
                        long sz = 0L;
                        String cat = "other";
                        long wasted = 0L;
                        List<String> uris = new ArrayList<>();
                        reader.beginObject();
                        while (reader.hasNext()) {
                            String gk = reader.nextName();
                            if (reader.peek() == JsonToken.NULL) {
                                reader.nextNull();
                                continue;
                            }
                            if ("hash".equals(gk)) hash = reader.nextString();
                            else if ("size".equals(gk)) sz = reader.nextLong();
                            else if ("category".equals(gk)) cat = reader.nextString();
                            else if ("wastedBytes".equals(gk)) wasted = reader.nextLong();
                            else if ("uris".equals(gk)) {
                                reader.beginArray();
                                while (reader.hasNext()) {
                                    uris.add(reader.nextString());
                                }
                                reader.endArray();
                            } else {
                                reader.skipValue();
                            }
                        }
                        reader.endObject();
                        rawDupHashes.add(hash);
                        rawDupSizes.add(sz);
                        rawDupCats.add(cat);
                        rawDupWasted.add(wasted);
                        rawDupUris.add(uris);
                    }
                    reader.endArray();
                } else {
                    reader.skipValue();
                }
            }
            reader.endObject();

            if (version != INDEX_CACHE_VERSION || snap.allFilesGranted != expectedAllFiles || snap.hasMediaRead != expectedMediaRead) {
                return null;
            }
            if (records.isEmpty() && expectedAllFiles) {
                return null;
            }
            populateSnapshotBuckets(snap, records);

            Map<String, FileScanRecord> byUri = new HashMap<>(records.size());
            for (FileScanRecord r : records) {
                if (r.uri != null) byUri.put(r.uri, r);
            }
            for (int i = 0; i < rawDupUris.size(); i++) {
                DuplicateGroupRecord grp = new DuplicateGroupRecord();
                grp.hash = rawDupHashes.get(i);
                grp.size = rawDupSizes.get(i);
                grp.category = rawDupCats.get(i);
                grp.wastedBytes = rawDupWasted.get(i);
                for (String u : rawDupUris.get(i)) {
                    FileScanRecord matched = byUri.get(u);
                    if (matched != null) grp.files.add(matched);
                }
                if (grp.files.size() >= 2) {
                    snap.duplicateGroups.add(grp);
                }
            }
            return snap;
        } catch (Exception e) {
            return null;
        }
    }

    private JSObject buildSummaryObjFromSnapshot(FileIndexSnapshot snap) {
        JSArray recentArr = new JSArray();
        for (int i = 0; i < Math.min(12, snap.allRecords.size()); i++) {
            recentArr.put(buildMediaItemObj(snap.allRecords.get(i)));
        }

        JSObject categories = new JSObject();
        categories.put("images", makeCategoryObj(snap.imgBytes, snap.imgCount));
        categories.put("videos", makeCategoryObj(snap.vidBytes, snap.vidCount));
        categories.put("audio", makeCategoryObj(snap.audBytes, snap.audCount));
        categories.put("documents", makeCategoryObj(snap.docBytes, snap.docCount));
        categories.put("downloads", makeCategoryObj(snap.dlBytes, snap.dlCount));
        categories.put("other", makeCategoryObj(snap.otherBytes, snap.otherCount));

        JSArray safArr = new JSArray();
        JSONArray savedSaf = getSavedSafTreeUris();
        for (int i = 0; i < savedSaf.length(); i++) {
            JSONObject o = savedSaf.optJSONObject(i);
            if (o != null) {
                JSObject entry = new JSObject();
                entry.put("uri", o.optString("uri"));
                entry.put("label", o.optString("label"));
                safArr.put(entry);
            }
        }

        JSObject res = new JSObject();
        res.put("totalBytes", snap.totalBytes);
        res.put("availableBytes", snap.availableBytes);
        res.put("usedBytes", snap.usedBytes);
        res.put("hasStoragePermission", snap.hasMediaRead);
        res.put("hasAllFilesAccess", snap.allFilesGranted);
        res.put("sdkInt", Build.VERSION.SDK_INT);
        res.put("indexedAt", snap.indexedAtMs);
        res.put("totalIndexedFiles", snap.allRecords.size());
        res.put("fromCache", snap.fromCache);
        res.put("categories", categories);
        res.put("recentFiles", recentArr);
        res.put("safTrees", safArr);
        return res;
    }

    private JSArray sliceRecordsToJsArray(List<FileScanRecord> list, int offset, int limit) {
        JSArray arr = new JSArray();
        if (list == null || list.isEmpty() || offset >= list.size()) return arr;
        int end = Math.min(list.size(), offset + Math.max(1, limit));
        for (int i = Math.max(0, offset); i < end; i++) {
            arr.put(buildMediaItemObj(list.get(i)));
        }
        return arr;
    }

    @PluginMethod
    public void syncAllFilesIndex(PluginCall call) {
        boolean forceRefresh = Boolean.TRUE.equals(call.getBoolean("forceRefresh", false));
        String mode = call.getString("mode", "");
        String resolvedMode = (mode != null && !mode.trim().isEmpty())
            ? mode.trim()
            : (forceRefresh ? "full" : "cached");
        int categoryLimit = Math.max(200, Math.min(4000, call.getInt("categoryLimit", 2000)));

        scanExecutor.execute(() -> {
            try {
                FileIndexSnapshot snap = getOrBuildFileIndexMode(resolvedMode);
                JSObject summaryObj = buildSummaryObjFromSnapshot(snap);

                JSObject categoriesFiles = new JSObject();
                categoriesFiles.put("images", sliceRecordsToJsArray(snap.imagesList, 0, categoryLimit));
                categoriesFiles.put("videos", sliceRecordsToJsArray(snap.videosList, 0, categoryLimit));
                categoriesFiles.put("audio", sliceRecordsToJsArray(snap.audioList, 0, categoryLimit));
                categoriesFiles.put("documents", sliceRecordsToJsArray(snap.documentsList, 0, categoryLimit));
                categoriesFiles.put("downloads", sliceRecordsToJsArray(snap.downloadsList, 0, categoryLimit));
                categoriesFiles.put("other", sliceRecordsToJsArray(snap.otherList, 0, categoryLimit));
                categoriesFiles.put("whatsapp", sliceRecordsToJsArray(snap.whatsappList, 0, categoryLimit));

                JSObject res = new JSObject();
                res.put("indexedAt", snap.indexedAtMs);
                res.put("fromCache", snap.fromCache);
                res.put("scanDurationMs", snap.scanDurationMs);
                res.put("totalIndexedFiles", snap.allRecords.size());
                res.put("hasAllFilesAccess", snap.allFilesGranted);
                res.put("hasStoragePermission", snap.hasMediaRead);
                res.put("summary", summaryObj);
                res.put("categoriesFiles", categoriesFiles);
                res.put("largeFiles", sliceRecordsToJsArray(snap.largeFilesList, 0, 500));
                res.put("duplicateGroups", duplicateGroupsToJsArray(snap.duplicateGroups));
                res.put("duplicateWastedBytes", snap.duplicateWastedBytes);
                res.put("duplicatesReady", snap.duplicatesComputed);
                call.resolve(res);

                if (!snap.fromCache) {
                    notifyListeners("fileIndexUpdated", summaryObj, true);
                }
            } catch (Exception e) {
                call.reject("Could not index device files: " + e.getMessage(), e);
            }
        });
    }

    @PluginMethod
    public void getCategoryFiles(PluginCall call) {
        String category = call.getString("category", "all");
        int limit = Math.max(50, Math.min(5000, call.getInt("limit", 2500)));
        int offset = Math.max(0, call.getInt("offset", 0));

        opExecutor.execute(() -> {
            try {
                FileIndexSnapshot snap = getOrBuildFileIndex(false);
                List<FileScanRecord> targetList;
                if ("images".equals(category)) targetList = snap.imagesList;
                else if ("videos".equals(category)) targetList = snap.videosList;
                else if ("audio".equals(category)) targetList = snap.audioList;
                else if ("documents".equals(category)) targetList = snap.documentsList;
                else if ("downloads".equals(category)) targetList = snap.downloadsList;
                else if ("whatsapp".equals(category)) targetList = snap.whatsappList;
                else if ("other".equals(category)) targetList = snap.otherList;
                else targetList = snap.allRecords;

                long totalBytes = 0L;
                for (FileScanRecord r : targetList) {
                    totalBytes += r.size;
                }

                JSObject res = new JSObject();
                res.put("files", sliceRecordsToJsArray(targetList, offset, limit));
                res.put("totalCount", targetList.size());
                res.put("totalBytes", totalBytes);
                res.put("indexedAt", snap.indexedAtMs);
                res.put("fromCache", snap.fromCache);
                call.resolve(res);
            } catch (Exception e) {
                call.reject("Could not load indexed category files: " + e.getMessage(), e);
            }
        });
    }

    @PluginMethod
    public void getStorageSummary(PluginCall call) {
        boolean forceRefresh = Boolean.TRUE.equals(call.getBoolean("forceRefresh", false));
        opExecutor.execute(() -> {
            try {
                FileIndexSnapshot snap = getOrBuildFileIndex(forceRefresh);
                call.resolve(buildSummaryObjFromSnapshot(snap));
            } catch (Exception e) {
                call.reject("Could not read storage summary: " + e.getMessage(), e);
            }
        });
    }

    private JSObject makeCategoryObj(long bytes, int count) {
        JSObject obj = new JSObject();
        obj.put("bytes", bytes);
        obj.put("count", count);
        return obj;
    }

    private JSObject buildMediaItemObj(FileScanRecord rec) {
        return buildMediaItemObj(
            rec.id, rec.name, rec.uri, rec.path, rec.size, rec.dateModified, rec.mimeType, rec.category, rec.durationMs
        );
    }

    private JSObject buildMediaItemObj(
        String id, String name, String uri, String path,
        long size, long dateModified, String mimeType, String category
    ) {
        return buildMediaItemObj(id, name, uri, path, size, dateModified, mimeType, category, 0L);
    }

    private JSObject buildMediaItemObj(
        String id, String name, String uri, String path,
        long size, long dateModified, String mimeType, String category, long durationMs
    ) {
        JSObject item = new JSObject();
        item.put("id", id);
        item.put("name", name != null ? name : "File");
        item.put("uri", uri);
        item.put("path", path != null ? path : "");
        item.put("size", size);
        item.put("dateModified", dateModified);
        item.put("mimeType", mimeType != null ? mimeType : "application/octet-stream");
        item.put("category", category);
        if (durationMs > 0L) {
            item.put("durationMs", durationMs);
        }
        return item;
    }

    private String classifyFileCategory(String name, String mime, String folderLower) {
        String lowerName = name != null ? name.toLowerCase(Locale.US) : "";
        String lowerMime = mime != null ? mime.toLowerCase(Locale.US) : "";
        if (lowerMime.startsWith("image/") || lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg") || lowerName.endsWith(".png") || lowerName.endsWith(".webp") || lowerName.endsWith(".heic") || lowerName.endsWith(".gif")) {
            return "images";
        }
        if (lowerMime.startsWith("video/") || lowerName.endsWith(".mp4") || lowerName.endsWith(".mkv") || lowerName.endsWith(".mov") || lowerName.endsWith(".webm") || lowerName.endsWith(".3gp") || lowerName.endsWith(".avi")) {
            return "videos";
        }
        if (lowerMime.startsWith("audio/") || lowerName.endsWith(".mp3") || lowerName.endsWith(".wav") || lowerName.endsWith(".m4a") || lowerName.endsWith(".flac") || lowerName.endsWith(".aac") || lowerName.endsWith(".ogg") || lowerName.endsWith(".opus")) {
            return "audio";
        }
        if (lowerMime.contains("pdf") || lowerMime.contains("word") || lowerMime.contains("text") || lowerMime.contains("spreadsheet") || lowerMime.contains("presentation") || lowerMime.contains("opendocument") || lowerMime.contains("ms-excel") || lowerMime.contains("ms-powerpoint") || lowerMime.contains("msword") || lowerMime.contains("epub")
            || lowerName.endsWith(".pdf") || lowerName.endsWith(".doc") || lowerName.endsWith(".docx") || lowerName.endsWith(".txt") || lowerName.endsWith(".csv") || lowerName.endsWith(".xls") || lowerName.endsWith(".xlsx") || lowerName.endsWith(".ppt") || lowerName.endsWith(".pptx") || lowerName.endsWith(".rtf") || lowerName.endsWith(".odt") || lowerName.endsWith(".ods") || lowerName.endsWith(".odp") || lowerName.endsWith(".epub") || lowerName.endsWith(".md") || lowerName.endsWith(".json") || lowerName.endsWith(".xml")) {
            return "documents";
        }
        if (folderLower.contains("/download") || folderLower.contains("download/")) {
            return "downloads";
        }
        return "other";
    }

    private static class FileScanRecord {
        String id;
        String name;
        String uri;
        String path;
        long size;
        long dateModified;
        String mimeType;
        String category;
        long durationMs;
        int width;
        int height;
    }

    private static class DuplicateGroupRecord {
        String hash;
        long size;
        String category;
        long wastedBytes;
        final List<FileScanRecord> files = new ArrayList<>();
    }

    private JSArray duplicateGroupsToJsArray(List<DuplicateGroupRecord> list) {
        JSArray groups = new JSArray();
        if (list == null) return groups;
        for (DuplicateGroupRecord grp : list) {
            JSArray filesArr = new JSArray();
            for (FileScanRecord d : grp.files) {
                filesArr.put(buildMediaItemObj(d));
            }
            JSObject obj = new JSObject();
            obj.put("hash", grp.hash != null ? grp.hash : "");
            obj.put("size", grp.size);
            obj.put("category", grp.category != null ? grp.category : "other");
            obj.put("wastedBytes", grp.wastedBytes);
            obj.put("files", filesArr);
            groups.put(obj);
        }
        return groups;
    }

    private List<FileScanRecord> collectAccessibleMediaRecords() {
        return getOrBuildFileIndex(false).allRecords;
    }

    private long getSafDocLastModified(ContentResolver resolver, Uri uri) {
        try (Cursor c = resolver.query(uri, new String[] { DocumentsContract.Document.COLUMN_LAST_MODIFIED }, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) {
                return c.getLong(0);
            }
        } catch (Exception ignored) {}
        return 0L;
    }

    private void computeDuplicatesSnapshot(Context ctx, FileIndexSnapshot snap) {
        snap.duplicateGroups.clear();
        snap.duplicateWastedBytes = 0L;

        Map<Long, List<FileScanRecord>> bySize = new HashMap<>();
        for (FileScanRecord rec : snap.allRecords) {
            if (rec.size < DUPLICATE_MIN_FILE_BYTES || rec.size > DUPLICATE_MAX_FILE_BYTES) continue;
            if (isGeneralJunkFile(rec.name, rec.path, rec.size)) continue;
            bySize.computeIfAbsent(rec.size, k -> new ArrayList<>()).add(rec);
        }

        ContentResolver resolver = ctx.getContentResolver();
        Map<String, List<FileScanRecord>> byHash = new LinkedHashMap<>();

        for (Map.Entry<Long, List<FileScanRecord>> entry : bySize.entrySet()) {
            List<FileScanRecord> sameSize = entry.getValue();
            if (sameSize.size() < 2) continue;

            List<FileScanRecord> candidatesToFullHash = new ArrayList<>();
            if (entry.getKey() > 16384L) {
                // Fast stage 1: compare first 8KB + last 8KB before reading full bytes
                Map<String, List<FileScanRecord>> byQuick = new HashMap<>();
                for (FileScanRecord rec : sameSize) {
                    String qf = computeQuickFingerprint(resolver, rec);
                    if (qf == null) continue;
                    byQuick.computeIfAbsent(qf, k -> new ArrayList<>()).add(rec);
                }
                for (List<FileScanRecord> qGroup : byQuick.values()) {
                    if (qGroup.size() >= 2) {
                        candidatesToFullHash.addAll(qGroup);
                    }
                }
            } else {
                candidatesToFullHash.addAll(sameSize);
            }

            for (FileScanRecord rec : candidatesToFullHash) {
                String hash = computeSha256(resolver, Uri.parse(rec.uri));
                if (hash == null) continue;
                String key = rec.size + ":" + hash;
                byHash.computeIfAbsent(key, k -> new ArrayList<>()).add(rec);
            }
        }

        long potentialSavings = 0L;
        for (Map.Entry<String, List<FileScanRecord>> entry : byHash.entrySet()) {
            List<FileScanRecord> dupes = entry.getValue();
            if (dupes.size() < 2) continue;
            // Sort oldest first so first copy is preserved by default
            Collections.sort(dupes, (a, b) -> Long.compare(a.dateModified, b.dateModified));

            String[] parts = entry.getKey().split(":", 2);
            String sha = parts.length > 1 ? parts[1] : "";
            long wasted = dupes.get(0).size * (dupes.size() - 1L);
            potentialSavings += wasted;

            DuplicateGroupRecord grp = new DuplicateGroupRecord();
            grp.hash = sha;
            grp.size = dupes.get(0).size;
            grp.category = dupes.get(0).category;
            grp.wastedBytes = wasted;
            grp.files.addAll(dupes);
            snap.duplicateGroups.add(grp);
        }

        Collections.sort(snap.duplicateGroups, (a, b) -> Long.compare(b.wastedBytes, a.wastedBytes));
        snap.duplicateWastedBytes = potentialSavings;
        snap.duplicatesComputed = true;
    }

    private String computeQuickFingerprint(ContentResolver resolver, FileScanRecord rec) {
        try {
            Uri uri = Uri.parse(rec.uri);
            if ("file".equals(uri.getScheme()) && uri.getPath() != null) {
                File f = new File(uri.getPath());
                long len = f.length();
                if (len <= 0L) return null;
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] head = new byte[8192];
                byte[] tail = new byte[8192];
                try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
                    int hRead = raf.read(head, 0, (int) Math.min(head.length, len));
                    if (hRead > 0) md.update(head, 0, hRead);
                    if (len > head.length) {
                        long tailPos = Math.max(head.length, len - tail.length);
                        raf.seek(tailPos);
                        int tRead = raf.read(tail, 0, (int) Math.min(tail.length, len - tailPos));
                        if (tRead > 0) md.update(tail, 0, tRead);
                    }
                }
                byte[] digest = md.digest();
                StringBuilder sb = new StringBuilder(digest.length * 2 + 24);
                sb.append(len).append(':');
                for (byte b : digest) sb.append(String.format(Locale.US, "%02x", b));
                return sb.toString();
            }

            try (ParcelFileDescriptor pfd = resolver.openFileDescriptor(uri, "r")) {
                if (pfd != null) {
                    long len = Math.max(rec.size, pfd.getStatSize());
                    try (FileInputStream fis = new FileInputStream(pfd.getFileDescriptor())) {
                        MessageDigest md = MessageDigest.getInstance("SHA-256");
                        byte[] head = new byte[8192];
                        int hRead = fis.read(head);
                        if (hRead > 0) md.update(head, 0, hRead);
                        if (len > 16384L) {
                            try {
                                fis.getChannel().position(len - 8192L);
                                byte[] tail = new byte[8192];
                                int tRead = fis.read(tail);
                                if (tRead > 0) md.update(tail, 0, tRead);
                            } catch (Exception ignored) {
                                // non-seekable fd falls back cleanly to head fingerprint
                            }
                        }
                        byte[] digest = md.digest();
                        StringBuilder sb = new StringBuilder(digest.length * 2 + 24);
                        sb.append(rec.size).append(':');
                        for (byte b : digest) sb.append(String.format(Locale.US, "%02x", b));
                        return sb.toString();
                    }
                }
            }
        } catch (Exception ignored) {
            return null;
        }
        return "sz:" + rec.size;
    }

    @PluginMethod
    public void findDuplicates(PluginCall call) {
        boolean forceRefresh = Boolean.TRUE.equals(call.getBoolean("forceRefresh", false));
        opExecutor.execute(() -> {
            try {
                boolean nowAllFiles = hasAllFilesAccess();
                boolean nowMediaRead = hasStorageReadPermission();
                FileIndexSnapshot fast = cachedIndex;
                if (!forceRefresh && fast != null && fast.duplicatesComputed
                    && fast.allFilesGranted == nowAllFiles && fast.hasMediaRead == nowMediaRead) {
                    JSObject res = new JSObject();
                    res.put("groups", duplicateGroupsToJsArray(fast.duplicateGroups));
                    res.put("totalWastedBytes", fast.duplicateWastedBytes);
                    call.resolve(res);
                    return;
                }

                FileIndexSnapshot snap = getOrBuildFileIndex(forceRefresh);
                if (!snap.duplicatesComputed) {
                    synchronized (indexBuildLock) {
                        computeDuplicatesSnapshot(getContext(), snap);
                        saveIndexToDisk(getContext(), snap);
                    }
                }

                JSObject res = new JSObject();
                res.put("groups", duplicateGroupsToJsArray(snap.duplicateGroups));
                res.put("totalWastedBytes", snap.duplicateWastedBytes);
                call.resolve(res);
            } catch (Exception e) {
                call.reject("Duplicate scan failed: " + e.getMessage(), e);
            }
        });
    }

    private String computeSha256(ContentResolver resolver, Uri uri) {
        try (InputStream in = openAnyUriStream(resolver, uri)) {
            if (in == null) return null;
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) {
                md.update(buf, 0, n);
            }
            byte[] digest = md.digest();
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format(Locale.US, "%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    @PluginMethod
    public void findLargeFiles(PluginCall call) {
        Double minMbObj = call.getDouble("minSizeBytes", 10.0 * 1024.0 * 1024.0);
        long minBytes = minMbObj != null ? Math.max(0L, Math.round(minMbObj)) : (10L * 1024L * 1024L);
        String filterCat = call.getString("category", "all");

        opExecutor.execute(() -> {
            try {
                FileIndexSnapshot snap = getOrBuildFileIndex(false);
                List<FileScanRecord> source;
                if ("images".equals(filterCat)) source = snap.imagesList;
                else if ("videos".equals(filterCat)) source = snap.videosList;
                else if ("audio".equals(filterCat)) source = snap.audioList;
                else if ("documents".equals(filterCat)) source = snap.documentsList;
                else if ("downloads".equals(filterCat)) source = snap.downloadsList;
                else source = snap.allRecords;

                List<FileScanRecord> matched = new ArrayList<>();
                for (FileScanRecord rec : source) {
                    if (rec.size >= minBytes) {
                        matched.add(rec);
                    }
                }
                if (minBytes <= 0L) {
                    Collections.sort(matched, (a, b) -> Long.compare(b.dateModified, a.dateModified));
                } else {
                    Collections.sort(matched, (a, b) -> Long.compare(b.size, a.size));
                }
                int maxItems = minBytes <= 0L ? 2000 : 300;
                JSArray arr = new JSArray();
                long totalBytes = 0L;
                for (int i = 0; i < Math.min(maxItems, matched.size()); i++) {
                    FileScanRecord r = matched.get(i);
                    totalBytes += r.size;
                    arr.put(buildMediaItemObj(r));
                }
                JSObject res = new JSObject();
                res.put("files", arr);
                res.put("totalBytes", totalBytes);
                call.resolve(res);
            } catch (Exception e) {
                call.reject("Large file scan failed: " + e.getMessage(), e);
            }
        });
    }

    @PluginMethod
    public void searchFiles(PluginCall call) {
        String rawQuery = call.getString("query", "");
        String queryLower = rawQuery != null ? rawQuery.trim().toLowerCase(Locale.US) : "";
        String category = call.getString("category", "all");
        int maxResults = Math.max(10, Math.min(500, call.getInt("maxResults", 250)));

        if (queryLower.isEmpty()) {
            JSObject empty = new JSObject();
            empty.put("files", new JSArray());
            empty.put("totalMatched", 0);
            call.resolve(empty);
            return;
        }

        opExecutor.execute(() -> {
            try {
                FileIndexSnapshot snap = getOrBuildFileIndex(false);
                List<FileScanRecord> source;
                if ("images".equals(category)) source = snap.imagesList;
                else if ("videos".equals(category)) source = snap.videosList;
                else if ("audio".equals(category)) source = snap.audioList;
                else if ("documents".equals(category)) source = snap.documentsList;
                else if ("downloads".equals(category)) source = snap.downloadsList;
                else source = snap.allRecords;

                List<FileScanRecord> matched = new ArrayList<>();
                for (FileScanRecord rec : source) {
                    String nameLower = rec.name != null ? rec.name.toLowerCase(Locale.US) : "";
                    String pathLower = rec.path != null ? rec.path.toLowerCase(Locale.US) : "";
                    if (nameLower.contains(queryLower) || pathLower.contains(queryLower)) {
                        matched.add(rec);
                    }
                }
                Collections.sort(matched, (a, b) -> {
                    String aName = a.name != null ? a.name.toLowerCase(Locale.US) : "";
                    String bName = b.name != null ? b.name.toLowerCase(Locale.US) : "";
                    boolean aStarts = aName.startsWith(queryLower);
                    boolean bStarts = bName.startsWith(queryLower);
                    if (aStarts != bStarts) return aStarts ? -1 : 1;
                    boolean aContains = aName.contains(queryLower);
                    boolean bContains = bName.contains(queryLower);
                    if (aContains != bContains) return aContains ? -1 : 1;
                    return Long.compare(b.dateModified, a.dateModified);
                });

                JSArray arr = new JSArray();
                for (int i = 0; i < Math.min(maxResults, matched.size()); i++) {
                    arr.put(buildMediaItemObj(matched.get(i)));
                }
                JSObject res = new JSObject();
                res.put("files", arr);
                res.put("totalMatched", matched.size());
                call.resolve(res);
            } catch (Exception e) {
                call.reject("File search failed: " + e.getMessage(), e);
            }
        });
    }

    @PluginMethod
    public void scanWhatsAppMedia(PluginCall call) {
        opExecutor.execute(() -> {
            try {
                FileIndexSnapshot snap = getOrBuildFileIndex(false);
                List<FileScanRecord> found = new ArrayList<>(snap.whatsappList);
                Set<String> seenUris = new HashSet<>();
                Set<String> seenPaths = new HashSet<>();
                for (FileScanRecord rec : found) {
                    if (rec.uri != null) seenUris.add(rec.uri);
                    if (rec.path != null && !rec.path.isEmpty()) seenPaths.add(rec.path);
                }

                // Always include explicitly scanned WhatsApp folders if any new SAF/direct items exist
                if (found.isEmpty()) {
                    collectWhatsAppMediaExplicitly(getContext(), found, seenPaths, seenUris);
                    List<FileScanRecord> waFiltered = new ArrayList<>();
                    for (FileScanRecord rec : found) {
                        if (!isWhatsAppJunkFile(rec.name, rec.path, rec.size)) {
                            String waCat = classifyWhatsAppSubcategory(rec);
                            if (waCat != null) {
                                waFiltered.add(copyRecordWithCategory(rec, waCat));
                            }
                        }
                    }
                    found = waFiltered;
                }

                // Include any additional WhatsApp SAF tree items not yet in snapshot
                JSONArray safArr = getSavedSafTreeUris();
                for (int i = 0; i < safArr.length(); i++) {
                    JSONObject obj = safArr.optJSONObject(i);
                    if (obj == null) continue;
                    String treeStr = obj.optString("uri", "");
                    String treeLower = treeStr.toLowerCase(Locale.US);
                    String labelLower = obj.optString("label", "").toLowerCase(Locale.US);
                    if (treeLower.contains("whatsapp") || labelLower.contains("whatsapp")
                        || treeLower.contains("android%2fmedia") || treeLower.contains("android/media") || labelLower.contains("media")) {
                        scanSafTreeRecursive(Uri.parse(treeStr), null, 0, 5, found, seenUris, seenPaths, true);
                    }
                }

                Collections.sort(found, (a, b) -> Long.compare(b.dateModified, a.dateModified));

                long totalBytes = 0L;
                JSArray arr = new JSArray();
                for (FileScanRecord rec : found) {
                    totalBytes += rec.size;
                    arr.put(buildMediaItemObj(rec));
                }

                JSObject res = new JSObject();
                res.put("files", arr);
                res.put("totalBytes", totalBytes);
                res.put("requiresSafHint", found.isEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R);
                call.resolve(res);
            } catch (Exception e) {
                call.reject("WhatsApp media scan failed: " + e.getMessage(), e);
            }
        });
    }

    private String classifyWhatsAppSubcategory(FileScanRecord rec) {
        if (isWhatsAppJunkFile(rec.name, rec.path, rec.size)) return null;
        String nameLower = rec.name != null ? rec.name.toLowerCase(Locale.US) : "";
        String mimeLower = rec.mimeType != null ? rec.mimeType.toLowerCase(Locale.US) : "";
        String p = ((rec.path != null ? rec.path.replace('\\', '/') : "") + "/" + nameLower).toLowerCase(Locale.US);
        if (p.contains("/sent/") || p.endsWith("/sent") || p.contains("forwarded")) return "forwarded";
        if (p.contains("voice note") || nameLower.endsWith(".opus") || p.contains("/ptt/") || p.contains("ptt-")) return "voice_notes";
        if (p.contains("whatsapp audio") || p.contains("whatsapp business audio") || mimeLower.startsWith("audio/")
            || nameLower.endsWith(".mp3") || nameLower.endsWith(".m4a") || nameLower.endsWith(".aac")
            || nameLower.endsWith(".wav") || nameLower.endsWith(".ogg") || nameLower.endsWith(".amr") || nameLower.endsWith(".flac")) {
            return "audio";
        }
        if (mimeLower.startsWith("image/") || nameLower.endsWith(".jpg") || nameLower.endsWith(".jpeg")
            || nameLower.endsWith(".png") || nameLower.endsWith(".webp") || nameLower.endsWith(".gif") || nameLower.endsWith(".heic")) {
            return "images";
        }
        if (mimeLower.startsWith("video/") || nameLower.endsWith(".mp4") || nameLower.endsWith(".3gp")
            || nameLower.endsWith(".mkv") || nameLower.endsWith(".mov") || nameLower.endsWith(".webm")) {
            return "videos";
        }
        return "documents";
    }

    @PluginMethod
    public void scanDownloads(PluginCall call) {
        opExecutor.execute(() -> {
            try {
                FileIndexSnapshot snap = getOrBuildFileIndex(false);
                long totalBytes = 0L;
                JSArray arr = new JSArray();
                for (FileScanRecord r : snap.downloadsList) {
                    totalBytes += r.size;
                    arr.put(buildMediaItemObj(r));
                }
                JSObject res = new JSObject();
                res.put("files", arr);
                res.put("totalBytes", totalBytes);
                call.resolve(res);
            } catch (Exception e) {
                call.reject("Downloads scan failed: " + e.getMessage(), e);
            }
        });
    }

    private String classifyDownloadKind(String name, String mime, long dateModifiedMs) {
        String lower = name != null ? name.toLowerCase(Locale.US) : "";
        if (lower.endsWith(".apk") || lower.endsWith(".apks") || lower.endsWith(".xapk")) return "apk";
        if (lower.endsWith(".zip") || lower.endsWith(".rar") || lower.endsWith(".7z") || lower.endsWith(".tar") || lower.endsWith(".gz")) return "archive";
        if (lower.endsWith(".pdf") || (mime != null && mime.toLowerCase(Locale.US).contains("pdf"))) return "pdf";
        long thirtyDaysAgo = System.currentTimeMillis() - (30L * 24L * 60L * 60L * 1000L);
        if (dateModifiedMs > 0 && dateModifiedMs < thirtyDaysAgo) return "old";
        return "other";
    }

    @PluginMethod
    public void compressImage(PluginCall call) {
        String uriStr = call.getString("uri", "");
        int quality = Math.max(10, Math.min(98, call.getInt("quality", 78)));
        int maxDimension = Math.max(0, call.getInt("maxDimension", 1920));
        boolean overwriteOriginal = Boolean.TRUE.equals(call.getBoolean("overwriteOriginal", false));

        if (uriStr == null || uriStr.isEmpty()) {
            call.reject("Missing image URI.");
            return;
        }

        heavyExecutor.execute(() -> {
            try {
                Context ctx = getContext();
                ContentResolver resolver = ctx.getContentResolver();
                Uri srcUri = Uri.parse(uriStr);

                long originalSize = getUriByteSize(resolver, srcUri);
                String srcName = getUriDisplayName(resolver, srcUri, "photo.jpg");
                String baseName = srcName.replaceAll("\\.[^/.]+$", "");
                String outFileName = baseName + "_compressed.jpg";

                BitmapFactory.Options boundsOpts = new BitmapFactory.Options();
                boundsOpts.inJustDecodeBounds = true;
                try (InputStream in1 = openAnyUriStream(resolver, srcUri)) {
                    if (in1 == null) throw new IllegalStateException("Cannot read image file.");
                    BitmapFactory.decodeStream(in1, null, boundsOpts);
                }

                int srcW = Math.max(1, boundsOpts.outWidth);
                int srcH = Math.max(1, boundsOpts.outHeight);
                int sampleSize = 1;
                if (maxDimension > 0) {
                    int maxSide = Math.max(srcW, srcH);
                    while ((maxSide / sampleSize) > maxDimension * 2) {
                        sampleSize *= 2;
                    }
                }

                BitmapFactory.Options decOpts = new BitmapFactory.Options();
                decOpts.inSampleSize = sampleSize;
                Bitmap bitmap;
                try (InputStream in2 = openAnyUriStream(resolver, srcUri)) {
                    if (in2 == null) throw new IllegalStateException("Cannot decode image stream.");
                    bitmap = BitmapFactory.decodeStream(in2, null, decOpts);
                }
                if (bitmap == null) {
                    throw new IllegalStateException("Unsupported or corrupted image file.");
                }

                Bitmap scaled = bitmap;
                int bw = bitmap.getWidth();
                int bh = bitmap.getHeight();
                if (maxDimension > 0 && Math.max(bw, bh) > maxDimension) {
                    double ratio = (double) maxDimension / (double) Math.max(bw, bh);
                    int nw = Math.max(1, (int) Math.round(bw * ratio));
                    int nh = Math.max(1, (int) Math.round(bh * ratio));
                    scaled = Bitmap.createScaledBitmap(bitmap, nw, nh, true);
                    if (scaled != bitmap) {
                        bitmap.recycle();
                    }
                }

                File tempOut = File.createTempFile("movibe_img_", ".jpg", ctx.getCacheDir());
                try {
                    try (FileOutputStream fos = new FileOutputStream(tempOut)) {
                        scaled.compress(Bitmap.CompressFormat.JPEG, quality, fos);
                        fos.flush();
                    }
                    int outW = scaled.getWidth();
                    int outH = scaled.getHeight();
                    scaled.recycle();

                    Uri savedUri;
                    String displayPath;
                    if (overwriteOriginal && "content".equals(srcUri.getScheme())) {
                        try (InputStream inCopy = new FileInputStream(tempOut);
                             OutputStream outOrig = resolver.openOutputStream(srcUri, "wt")) {
                            if (outOrig == null) throw new IllegalStateException("Original file is not writable.");
                            copyStream(inCopy, outOrig);
                            savedUri = srcUri;
                            displayPath = srcName;
                        }
                    } else {
                        savedUri = saveFileToMediaStoreImages(ctx, tempOut, outFileName);
                        displayPath = "Pictures/Mo Vibe Compressed/" + outFileName;
                    }

                    JSObject res = new JSObject();
                    res.put("saved", true);
                    res.put("uri", savedUri.toString());
                    res.put("displayPath", displayPath);
                    res.put("originalSize", originalSize);
                    res.put("compressedSize", tempOut.length());
                    res.put("width", outW);
                    res.put("height", outH);
                    call.resolve(res);
                } finally {
                    if (tempOut.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        tempOut.delete();
                    }
                }
            } catch (Exception e) {
                call.reject("Image compression failed: " + e.getMessage(), e);
            }
        });
    }

    @PluginMethod
    public void compressVideo(PluginCall call) {
        String uriStr = call.getString("uri", "");
        int maxDimension = Math.max(240, call.getInt("maxDimension", 1280));
        int bitrateKbps = Math.max(350, call.getInt("bitrateKbps", 2000));

        if (uriStr == null || uriStr.isEmpty()) {
            call.reject("Missing video URI.");
            return;
        }

        heavyExecutor.execute(() -> {
            File tempOut = null;
            try {
                Context ctx = getContext();
                ContentResolver resolver = ctx.getContentResolver();
                Uri srcUri = Uri.parse(uriStr);
                long originalSize = getUriByteSize(resolver, srcUri);
                String srcName = getUriDisplayName(resolver, srcUri, "video.mp4");
                String baseName = srcName.replaceAll("\\.[^/.]+$", "");
                String outName = baseName + "_" + maxDimension + "p_compressed.mp4";

                tempOut = File.createTempFile("movibe_vid_comp_", ".mp4", ctx.getCacheDir());
                VideoCompressorHelper.compressVideo(
                    ctx,
                    srcUri,
                    tempOut,
                    maxDimension,
                    bitrateKbps * 1000,
                    pct -> {
                        JSObject prog = new JSObject();
                        prog.put("percent", pct);
                        notifyListeners("videoCompressProgress", prog);
                    }
                );

                Uri savedUri = saveFileToMediaStoreVideos(ctx, tempOut, outName);
                JSObject res = new JSObject();
                res.put("saved", true);
                res.put("uri", savedUri.toString());
                res.put("displayPath", "Movies/Mo Vibe Compressed/" + outName);
                res.put("originalSize", originalSize);
                res.put("compressedSize", tempOut.length());
                call.resolve(res);
            } catch (Exception e) {
                call.reject("Video compression failed: " + e.getMessage(), e);
            } finally {
                if (tempOut != null && tempOut.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    tempOut.delete();
                }
            }
        });
    }

    @PluginMethod
    public void getStorageRoots(PluginCall call) {
        try {
            Context ctx = getContext();
            JSArray roots = new JSArray();
            Set<String> addedCanon = new HashSet<>();

            File primary = Environment.getExternalStorageDirectory();
            if (primary != null) {
                try {
                    addedCanon.add(primary.getCanonicalPath());
                } catch (Exception e) {
                    addedCanon.add(primary.getAbsolutePath());
                }
                JSObject internal = new JSObject();
                internal.put("id", "internal");
                internal.put("label", "Internal Storage");
                internal.put("type", "file");
                internal.put("path", primary.getAbsolutePath());
                internal.put("writable", primary.canWrite());
                roots.put(internal);
            }

            // Detect removable SD Card / additional shared volumes via StorageManager & external dirs
            int sdCounter = 1;
            for (File volRoot : getAccessibleVolumeRoots(ctx)) {
                String canon;
                try {
                    canon = volRoot.getCanonicalPath();
                } catch (Exception e) {
                    canon = volRoot.getAbsolutePath();
                }
                if (addedCanon.contains(canon)) continue;
                addedCanon.add(canon);

                JSObject sd = new JSObject();
                sd.put("id", "sdcard-" + sdCounter++);
                sd.put("label", "SD Card (" + volRoot.getName() + ")");
                sd.put("type", "file");
                sd.put("path", volRoot.getAbsolutePath());
                sd.put("writable", volRoot.canWrite());
                roots.put(sd);
            }

            // Fallback app-scoped external storage entry if removable volume root isn't directly readable yet
            File[] extAppDirs = ContextCompat.getExternalFilesDirs(ctx, null);
            if (extAppDirs != null) {
                for (int i = 1; i < extAppDirs.length; i++) {
                    File appDir = extAppDirs[i];
                    if (appDir == null) continue;
                    String full = appDir.getAbsolutePath();
                    int androidIdx = full.indexOf("/Android/");
                    String rootPath = androidIdx > 0 ? full.substring(0, androidIdx) : full;
                    File rootDir = new File(rootPath);
                    String canon;
                    try {
                        canon = rootDir.getCanonicalPath();
                    } catch (Exception e) {
                        canon = rootDir.getAbsolutePath();
                    }
                    if (addedCanon.contains(canon)) continue;
                    addedCanon.add(canon);
                    JSObject sd = new JSObject();
                    sd.put("id", "sdcard-" + sdCounter++);
                    sd.put("label", "SD Card (" + rootDir.getName() + ")");
                    sd.put("type", "file");
                    sd.put("path", rootDir.canRead() ? rootDir.getAbsolutePath() : appDir.getAbsolutePath());
                    sd.put("writable", rootDir.canWrite());
                    roots.put(sd);
                }
            }

            // Persisted SAF document tree roots (fallback for Android-restricted folders)
            JSONArray safArr = getSavedSafTreeUris();
            for (int i = 0; i < safArr.length(); i++) {
                JSONObject o = safArr.optJSONObject(i);
                if (o == null) continue;
                JSObject saf = new JSObject();
                saf.put("id", "saf-" + i);
                saf.put("label", "SAF: " + o.optString("label", "Folder"));
                saf.put("type", "saf");
                saf.put("treeUri", o.optString("uri"));
                saf.put("writable", true);
                roots.put(saf);
            }

            JSObject res = new JSObject();
            res.put("roots", roots);
            res.put("hasAllFilesAccess", hasAllFilesAccess());
            call.resolve(res);
        } catch (Exception e) {
            call.reject("Could not read storage roots: " + e.getMessage(), e);
        }
    }

    @PluginMethod
    public void listDirectory(PluginCall call) {
        String path = call.getString("path", "");
        String treeUriStr = call.getString("treeUri", "");
        String docUriStr = call.getString("documentUri", "");

        opExecutor.execute(() -> {
            try {
                JSArray items = new JSArray();
                String currentLabel = "";
                String parentPath = "";

                if (treeUriStr != null && !treeUriStr.isEmpty()) {
                    Uri treeUri = Uri.parse(treeUriStr);
                    Uri targetDocUri = (docUriStr != null && !docUriStr.isEmpty())
                        ? Uri.parse(docUriStr)
                        : DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri));
                    currentLabel = treeUri.getLastPathSegment() != null ? treeUri.getLastPathSegment() : "SAF Folder";
                    Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                        treeUri,
                        DocumentsContract.getDocumentId(targetDocUri)
                    );
                    try (Cursor c = getContext().getContentResolver().query(
                        childrenUri,
                        new String[] {
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                            DocumentsContract.Document.COLUMN_MIME_TYPE,
                            DocumentsContract.Document.COLUMN_SIZE,
                            DocumentsContract.Document.COLUMN_LAST_MODIFIED
                        },
                        null, null, null
                    )) {
                        if (c != null) {
                            while (c.moveToNext()) {
                                String docId = c.getString(0);
                                if (isRestrictedScanPath(docId)) continue;
                                String name = c.getString(1);
                                String mime = c.getString(2);
                                long sz = c.getLong(3);
                                long mod = c.getLong(4);
                                boolean isDir = DocumentsContract.Document.MIME_TYPE_DIR.equals(mime);
                                Uri childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
                                JSObject obj = new JSObject();
                                obj.put("id", docId);
                                obj.put("name", name != null ? name : "Item");
                                obj.put("uri", childUri.toString());
                                obj.put("path", childUri.toString());
                                obj.put("isDirectory", isDir);
                                obj.put("size", isDir ? 0L : sz);
                                obj.put("dateModified", mod);
                                obj.put("mimeType", mime != null ? mime : "application/octet-stream");
                                obj.put("category", isDir ? "folder" : classifyFileCategory(name, mime, ""));
                                items.put(obj);
                            }
                        }
                    }
                } else {
                    File targetDir = (path != null && !path.isEmpty())
                        ? new File(path)
                        : Environment.getExternalStorageDirectory();
                    if (!isWithinSharedStorageRoots(targetDir)) {
                        call.reject("Directory is outside accessible shared storage.");
                        return;
                    }
                    currentLabel = targetDir.getAbsolutePath();
                    File parentFile = targetDir.getParentFile();
                    if (parentFile != null && isWithinSharedStorageRoots(parentFile)) {
                        parentPath = parentFile.getAbsolutePath();
                    }
                    if (!shouldSkipScanDirectory(targetDir)) {
                        File[] files = targetDir.listFiles();
                        if (files != null) {
                            for (File f : files) {
                                if (f.isDirectory() && shouldSkipScanDirectory(f)) continue;
                                boolean isDir = f.isDirectory();
                                String mime = isDir ? "inode/directory" : guessMimeFromName(f.getName());
                                JSObject obj = new JSObject();
                                obj.put("id", String.valueOf(f.getAbsolutePath().hashCode()));
                                obj.put("name", f.getName());
                                obj.put("uri", Uri.fromFile(f).toString());
                                obj.put("path", f.getAbsolutePath());
                                obj.put("isDirectory", isDir);
                                obj.put("size", isDir ? 0L : f.length());
                                obj.put("dateModified", f.lastModified());
                                obj.put("mimeType", mime);
                                obj.put("category", isDir ? "folder" : classifyFileCategory(f.getName(), mime, f.getAbsolutePath().toLowerCase(Locale.US)));
                                items.put(obj);
                            }
                        }
                    }
                }

                JSObject res = new JSObject();
                res.put("items", items);
                res.put("currentPath", currentLabel);
                res.put("parentPath", parentPath);
                res.put("emptyNote", items.length() == 0 && !hasAllFilesAccess() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && (treeUriStr == null || treeUriStr.isEmpty()));
                call.resolve(res);
            } catch (Exception e) {
                call.reject("Could not list folder: " + e.getMessage(), e);
            }
        });
    }

    @PluginMethod
    public void requestSafFolderAccess(PluginCall call) {
        if (getActivity() == null) {
            call.reject("Activity unavailable.");
            return;
        }
        String preset = call.getString("preset", "default");
        String initialPath = call.getString("initialPath", "");

        bridge.saveCall(call);
        pendingSafCallId = call.getCallbackId();
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
        );

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            String targetRel = resolveInitialSafRelativePath(preset, initialPath);
            if (targetRel != null && !targetRel.isEmpty()) {
                try {
                    Uri initialUri = DocumentsContract.buildDocumentUri(
                        "com.android.externalstorage.documents",
                        "primary:" + targetRel
                    );
                    intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialUri);
                } catch (Exception ignored) {}
            }
        }

        getActivity().runOnUiThread(() -> safTreeLauncher.launch(intent));
    }

    @PluginMethod
    public void requestSafDocumentFiles(PluginCall call) {
        if (getActivity() == null) {
            call.reject("Activity unavailable.");
            return;
        }
        String preset = call.getString("preset", "documents");
        bridge.saveCall(call);
        pendingSafFilesCallId = call.getCallbackId();

        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        if (!"downloads".equals(preset)) {
            intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[] {
                "application/pdf",
                "text/*",
                "text/csv",
                "application/msword",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "application/vnd.ms-excel",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                "application/vnd.ms-powerpoint",
                "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                "application/vnd.oasis.opendocument.text",
                "application/vnd.oasis.opendocument.spreadsheet",
                "application/vnd.oasis.opendocument.presentation",
                "application/rtf",
                "application/epub+zip",
                "application/json",
                "application/xml",
                "application/zip"
            });
        }
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                String startDir = "downloads".equals(preset)
                    ? Environment.DIRECTORY_DOWNLOADS
                    : Environment.DIRECTORY_DOCUMENTS;
                Uri initialUri = DocumentsContract.buildDocumentUri(
                    "com.android.externalstorage.documents",
                    "primary:" + startDir
                );
                intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialUri);
            } catch (Exception ignored) {}
        }

        getActivity().runOnUiThread(() -> safFilesLauncher.launch(intent));
    }

    @PluginMethod
    public void getPdfThumbnail(PluginCall call) {
        String id = call.getString("id", "");
        String uriStr = call.getString("uri", "");
        if (uriStr == null || uriStr.isEmpty()) {
            JSObject empty = new JSObject();
            empty.put("localUrl", "");
            call.resolve(empty);
            return;
        }

        String safeId = (id != null && !id.isEmpty() ? id : String.valueOf(uriStr.hashCode()))
            .replaceAll("[^a-zA-Z0-9_-]", "_");

        pdfThumbExecutor.execute(() -> {
            ParcelFileDescriptor pfd = null;
            PdfRenderer renderer = null;
            PdfRenderer.Page page = null;
            Bitmap bitmap = null;
            try {
                File thumbDir = new File(getContext().getCacheDir(), "pdf_thumbs");
                if (!thumbDir.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    thumbDir.mkdirs();
                }
                File thumbFile = new File(thumbDir, "pdf_" + safeId + ".jpg");
                if (thumbFile.exists() && thumbFile.length() > 0) {
                    String path = thumbFile.getAbsolutePath();
                    JSObject cached = new JSObject();
                    cached.put("filePath", path);
                    cached.put("localUrl", bridge.getLocalUrl() + Bridge.CAPACITOR_FILE_START + path);
                    call.resolve(cached);
                    return;
                }

                Uri uri = Uri.parse(uriStr);
                if ("file".equals(uri.getScheme()) && uri.getPath() != null) {
                    File f = new File(uri.getPath());
                    if (f.exists() && f.canRead()) {
                        pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
                    }
                } else {
                    pfd = getContext().getContentResolver().openFileDescriptor(uri, "r");
                }

                if (pfd == null) {
                    JSObject empty = new JSObject();
                    empty.put("localUrl", "");
                    call.resolve(empty);
                    return;
                }

                renderer = new PdfRenderer(pfd);
                if (renderer.getPageCount() <= 0) {
                    JSObject empty = new JSObject();
                    empty.put("localUrl", "");
                    call.resolve(empty);
                    return;
                }

                page = renderer.openPage(0);
                int pw = Math.max(1, page.getWidth());
                int ph = Math.max(1, page.getHeight());
                int targetW = 240;
                int targetH = Math.max(160, Math.min(360, Math.round((float) ph * targetW / (float) pw)));

                bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(bitmap);
                canvas.drawColor(Color.WHITE);
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);

                File tmpFile = new File(thumbDir, "pdf_" + safeId + "_" + System.nanoTime() + ".tmp");
                try (FileOutputStream out = new FileOutputStream(tmpFile)) {
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out);
                    out.flush();
                }
                if (!tmpFile.renameTo(thumbFile)) {
                    //noinspection ResultOfMethodCallIgnored
                    tmpFile.delete();
                }

                String filePath = thumbFile.getAbsolutePath();
                JSObject res = new JSObject();
                res.put("filePath", filePath);
                res.put("localUrl", bridge.getLocalUrl() + Bridge.CAPACITOR_FILE_START + filePath);
                call.resolve(res);
            } catch (Exception e) {
                JSObject empty = new JSObject();
                empty.put("localUrl", "");
                call.resolve(empty);
            } finally {
                try {
                    if (page != null) page.close();
                } catch (Exception ignored) {}
                try {
                    if (renderer != null) renderer.close();
                } catch (Exception ignored) {}
                try {
                    if (pfd != null) pfd.close();
                } catch (Exception ignored) {}
                if (bitmap != null && !bitmap.isRecycled()) {
                    bitmap.recycle();
                }
            }
        });
    }

    private String resolveInitialSafRelativePath(String preset, String explicitRelPath) {
        if (explicitRelPath != null && !explicitRelPath.trim().isEmpty()) {
            return explicitRelPath.trim().replaceAll("^/+", "");
        }
        File extRoot = Environment.getExternalStorageDirectory();
        if ("whatsapp".equals(preset)) {
            String[] candidates = new String[] {
                "Android/media/com.whatsapp/WhatsApp/Media",
                "WhatsApp/Media",
                "Android/media/com.whatsapp.w4b/WhatsApp Business/Media",
                "WhatsApp Business/Media",
                "Android/media/com.whatsapp/WhatsApp",
                "Android/media/com.whatsapp",
                "Android/media/com.whatsapp.w4b",
                "Android/media"
            };
            for (String rel : candidates) {
                File dir = new File(extRoot, rel);
                if (dir.exists() && dir.isDirectory()) {
                    return rel;
                }
            }
            PackageManager pm = getContext().getPackageManager();
            if (isPackageInstalled(pm, "com.whatsapp")) {
                return "Android/media/com.whatsapp/WhatsApp/Media";
            }
            if (isPackageInstalled(pm, "com.whatsapp.w4b")) {
                return "Android/media/com.whatsapp.w4b/WhatsApp Business/Media";
            }
            File mediaDir = new File(extRoot, "Android/media");
            if (mediaDir.exists()) {
                return "Android/media";
            }
        }
        return Environment.DIRECTORY_DOCUMENTS;
    }

    private boolean isPackageInstalled(PackageManager pm, String packageName) {
        try {
            pm.getPackageInfo(packageName, 0);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    @PluginMethod
    public void createFolder(PluginCall call) {
        String parentPath = call.getString("parentPath", "");
        String treeUriStr = call.getString("treeUri", "");
        String parentDocUriStr = call.getString("documentUri", "");
        String name = call.getString("name", "").trim();

        if (name.isEmpty() || name.contains("/") || name.contains("\\") || "..".equals(name)) {
            call.reject("Invalid folder name.");
            return;
        }

        opExecutor.execute(() -> {
            try {
                if (treeUriStr != null && !treeUriStr.isEmpty()) {
                    Uri treeUri = Uri.parse(treeUriStr);
                    Uri parentUri = (parentDocUriStr != null && !parentDocUriStr.isEmpty())
                        ? Uri.parse(parentDocUriStr)
                        : DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri));
                    Uri created = DocumentsContract.createDocument(
                        getContext().getContentResolver(),
                        parentUri,
                        DocumentsContract.Document.MIME_TYPE_DIR,
                        name
                    );
                    if (created == null) throw new IllegalStateException("Could not create folder via SAF.");
                    JSObject res = new JSObject();
                    res.put("created", true);
                    res.put("path", created.toString());
                    call.resolve(res);
                } else {
                    File base = (parentPath != null && !parentPath.isEmpty())
                        ? new File(parentPath)
                        : Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS);
                    if (!isWithinSharedStorageRoots(base) || shouldSkipScanDirectory(base)) {
                        call.reject("Cannot create folder in this protected directory.");
                        return;
                    }
                    File newDir = new File(base, name);
                    if (newDir.exists()) {
                        call.reject("A folder or file with that name already exists.");
                        return;
                    }
                    if (!newDir.mkdirs()) {
                        throw new IllegalStateException("Directory creation denied here. Allow All Files Access or open the folder via SAF.");
                    }
                    MediaScannerConnection.scanFile(getContext(), new String[] { newDir.getAbsolutePath() }, null, null);
                    JSObject res = new JSObject();
                    res.put("created", true);
                    res.put("path", newDir.getAbsolutePath());
                    call.resolve(res);
                }
            } catch (Exception e) {
                call.reject("Create folder failed: " + e.getMessage(), e);
            }
        });
    }

    @PluginMethod
    public void renameFileItem(PluginCall call) {
        String uriStr = call.getString("uri", "");
        String pathStr = call.getString("path", "");
        String newName = call.getString("newName", "").trim();

        if (newName.isEmpty() || newName.contains("/") || newName.contains("\\") || ".".equals(newName) || "..".equals(newName)) {
            call.reject("Invalid file name.");
            return;
        }

        opExecutor.execute(() -> {
            try {
                ContentResolver resolver = getContext().getContentResolver();
                File directSrc = resolveDirectFileFromParams(uriStr, pathStr);
                if (directSrc != null && directSrc.exists()) {
                    if (!isWithinSharedStorageRoots(directSrc) || shouldSkipScanDirectory(directSrc)) {
                        call.reject("Cannot rename protected or out-of-scope item.");
                        return;
                    }
                    File parentDir = directSrc.getParentFile();
                    if (parentDir == null) {
                        call.reject("Invalid source parent folder.");
                        return;
                    }
                    File dst = new File(parentDir, newName);
                    if (dst.exists()) {
                        call.reject("An item named \"" + newName + "\" already exists.");
                        return;
                    }
                    String oldAbs = directSrc.getAbsolutePath();
                    if (directSrc.renameTo(dst)) {
                        MediaScannerConnection.scanFile(getContext(), new String[] { oldAbs, dst.getAbsolutePath() }, null, null);
                        pruneDeletedRecordsFromCache(
                            Collections.singleton(Uri.fromFile(directSrc).toString()),
                            Collections.singleton(oldAbs)
                        );
                        JSObject res = new JSObject();
                        res.put("renamed", true);
                        res.put("newPath", dst.getAbsolutePath());
                        res.put("newUri", Uri.fromFile(dst).toString());
                        call.resolve(res);
                        return;
                    }
                }
                if (uriStr != null && uriStr.startsWith("content://")) {
                    Uri u = Uri.parse(uriStr);
                    if (DocumentsContract.isDocumentUri(getContext(), u)) {
                        Uri renamed = DocumentsContract.renameDocument(resolver, u, newName);
                        if (renamed != null) {
                            pruneDeletedRecordsFromCache(Collections.singleton(uriStr), null);
                            JSObject res = new JSObject();
                            res.put("renamed", true);
                            res.put("newUri", renamed.toString());
                            res.put("newPath", renamed.toString());
                            call.resolve(res);
                            return;
                        }
                    }
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.MediaColumns.DISPLAY_NAME, newName);
                    int updated = resolver.update(u, cv, null, null);
                    if (updated > 0) {
                        JSObject res = new JSObject();
                        res.put("renamed", true);
                        res.put("newUri", uriStr);
                        res.put("newPath", uriStr);
                        call.resolve(res);
                        return;
                    }
                }
                call.reject("Could not rename this item. Allow All Files Access or grant SAF folder access.");
            } catch (Exception e) {
                call.reject("Rename failed: " + e.getMessage(), e);
            }
        });
    }

    @PluginMethod
    public void copyOrMoveFileItems(PluginCall call) {
        JSArray items = call.getArray("items");
        String targetPath = call.getString("targetPath", "");
        String targetTreeUriStr = call.getString("targetTreeUri", "");
        String targetDocUriStr = call.getString("targetDocumentUri", "");
        String mode = call.getString("mode", "copy");

        if (items == null || items.length() == 0) {
            call.reject("No items selected.");
            return;
        }

        opExecutor.execute(() -> {
            try {
                Context ctx = getContext();
                ContentResolver resolver = ctx.getContentResolver();
                int count = 0;

                File destDir = null;
                if (targetTreeUriStr == null || targetTreeUriStr.isEmpty()) {
                    destDir = (targetPath != null && !targetPath.isEmpty())
                        ? new File(targetPath)
                        : Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    if (!isWithinSharedStorageRoots(destDir) || shouldSkipScanDirectory(destDir)) {
                        call.reject("Destination folder is outside accessible shared storage.");
                        return;
                    }
                    if (!destDir.exists() && !destDir.mkdirs()) {
                        call.reject("Could not create destination folder.");
                        return;
                    }
                }

                for (int i = 0; i < items.length(); i++) {
                    JSONObject obj = items.optJSONObject(i);
                    if (obj == null) continue;
                    String uriStr = obj.optString("uri", "");
                    String pathStr = obj.optString("path", "");
                    String name = obj.optString("name", "file_" + i);
                    String mime = obj.optString("mimeType", guessMimeFromName(name));
                    Uri srcUri = Uri.parse(uriStr);
                    File directSrc = resolveDirectFileFromParams(uriStr, pathStr);

                    if (targetTreeUriStr != null && !targetTreeUriStr.isEmpty()) {
                        Uri treeUri = Uri.parse(targetTreeUriStr);
                        Uri parentUri = (targetDocUriStr != null && !targetDocUriStr.isEmpty())
                            ? Uri.parse(targetDocUriStr)
                            : DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri));
                        if (directSrc != null && directSrc.isDirectory()) {
                            if (shouldSkipScanDirectory(directSrc)) continue;
                            int copiedSub = copyDirectoryToSafRecursive(resolver, directSrc, parentUri);
                            if (copiedSub > 0) {
                                count++;
                                if ("move".equals(mode)) {
                                    deleteRecursively(directSrc);
                                    MediaScannerConnection.scanFile(ctx, new String[] { directSrc.getAbsolutePath() }, null, null);
                                }
                            }
                        } else {
                            Uri created = DocumentsContract.createDocument(resolver, parentUri, mime, name);
                            if (created != null) {
                                boolean copied = false;
                                try (InputStream in = openAnyUriStream(resolver, srcUri);
                                     OutputStream out = resolver.openOutputStream(created)) {
                                    if (in != null && out != null) {
                                        copyStream(in, out);
                                        copied = true;
                                        count++;
                                    }
                                }
                                if (copied && "move".equals(mode)) {
                                    tryDeleteSingleUriOrFile(resolver, uriStr, pathStr);
                                }
                            }
                        }
                    } else if (destDir != null) {
                        if (directSrc != null && directSrc.exists()) {
                            if (!isWithinSharedStorageRoots(directSrc) || shouldSkipScanDirectory(directSrc)) {
                                continue;
                            }
                            String srcCanon = directSrc.getCanonicalPath();
                            String destDirCanon = destDir.getCanonicalPath();
                            if (directSrc.isDirectory() && (destDirCanon.equals(srcCanon) || destDirCanon.startsWith(srcCanon + File.separator))) {
                                throw new IllegalStateException("Cannot " + mode + " a folder into itself.");
                            }

                            File destTarget = new File(destDir, name);
                            String destCanon = destTarget.getCanonicalPath();
                            if (srcCanon.equals(destCanon)) {
                                if ("move".equals(mode)) {
                                    count++;
                                    continue;
                                }
                                destTarget = resolveNonCollidingFile(destDir, name);
                            } else if (destTarget.exists()) {
                                destTarget = resolveNonCollidingFile(destDir, name);
                            }

                            if ("move".equals(mode) && directSrc.renameTo(destTarget)) {
                                MediaScannerConnection.scanFile(ctx, new String[] { srcCanon, destTarget.getAbsolutePath() }, null, null);
                                count++;
                                continue;
                            }

                            if (directSrc.isDirectory()) {
                                copyDirectoryRecursive(directSrc, destTarget);
                                MediaScannerConnection.scanFile(ctx, new String[] { destTarget.getAbsolutePath() }, null, null);
                                if ("move".equals(mode)) {
                                    deleteRecursively(directSrc);
                                    MediaScannerConnection.scanFile(ctx, new String[] { srcCanon }, null, null);
                                }
                                count++;
                            } else {
                                try (InputStream in = new FileInputStream(directSrc);
                                     OutputStream out = new FileOutputStream(destTarget)) {
                                    copyStream(in, out);
                                    MediaScannerConnection.scanFile(ctx, new String[] { destTarget.getAbsolutePath() }, null, null);
                                    count++;
                                }
                                if ("move".equals(mode)) {
                                    if (deleteRecursively(directSrc)) {
                                        MediaScannerConnection.scanFile(ctx, new String[] { srcCanon }, null, null);
                                    }
                                }
                            }
                        } else {
                            File destFile = resolveNonCollidingFile(destDir, name);
                            boolean copied = false;
                            try (InputStream in = openAnyUriStream(resolver, srcUri);
                                 OutputStream out = new FileOutputStream(destFile)) {
                                if (in != null) {
                                    copyStream(in, out);
                                    copied = true;
                                    count++;
                                    MediaScannerConnection.scanFile(ctx, new String[] { destFile.getAbsolutePath() }, null, null);
                                }
                            }
                            if (copied && "move".equals(mode)) {
                                tryDeleteSingleUriOrFile(resolver, uriStr, pathStr);
                            }
                        }
                    }
                }
                if (count > 0 && "move".equals(mode)) {
                    Set<String> movedUris = new HashSet<>();
                    Set<String> movedPaths = new HashSet<>();
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject obj = items.optJSONObject(i);
                        if (obj == null) continue;
                        String u = obj.optString("uri", "");
                        String p = obj.optString("path", "");
                        if (!u.isEmpty()) movedUris.add(u);
                        if (!p.isEmpty()) movedPaths.add(p);
                    }
                    pruneDeletedRecordsFromCache(movedUris, movedPaths);
                }
                JSObject res = new JSObject();
                res.put("processedCount", count);
                call.resolve(res);
            } catch (Exception e) {
                call.reject("Operation failed: " + e.getMessage(), e);
            }
        });
    }

    @PluginMethod
    public void deleteFileItems(PluginCall call) {
        JSArray items = call.getArray("items");
        if (items == null || items.length() == 0) {
            call.reject("No items selected for deletion.");
            return;
        }
        opExecutor.execute(() -> executeDeleteItems(call, items));
    }

    private void executeDeleteItems(PluginCall call, JSArray items) {
        ContentResolver resolver = getContext().getContentResolver();
        List<Uri> consentUris = new ArrayList<>();
        Set<String> removedUris = new HashSet<>();
        Set<String> removedPaths = new HashSet<>();
        int deleted = 0;

        for (int i = 0; i < items.length(); i++) {
            JSONObject obj = items.optJSONObject(i);
            if (obj == null) continue;
            String uriStr = obj.optString("uri", "");
            String pathStr = obj.optString("path", "");
            try {
                if (tryDeleteSingleUriOrFile(resolver, uriStr, pathStr)) {
                    deleted++;
                    if (!uriStr.isEmpty()) removedUris.add(uriStr);
                    if (!pathStr.isEmpty()) removedPaths.add(pathStr);
                }
            } catch (SecurityException sec) {
                if (uriStr.startsWith("content://")) {
                    consentUris.add(Uri.parse(uriStr));
                }
            }
        }

        if (deleted > 0) {
            pruneDeletedRecordsFromCache(removedUris, removedPaths);
        }

        if (!consentUris.isEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && getActivity() != null) {
            bridge.saveCall(call);
            pendingConsentCallId = call.getCallbackId();
            int finalDeletedSoFar = deleted;
            Set<String> consentUriStrings = new HashSet<>();
            for (Uri cu : consentUris) consentUriStrings.add(cu.toString());
            pendingConsentRetry = () -> {
                pruneDeletedRecordsFromCache(consentUriStrings, null);
                JSObject done = new JSObject();
                done.put("deletedCount", finalDeletedSoFar + consentUris.size());
                call.resolve(done);
                bridge.releaseCall(call);
            };
            IntentSender sender = MediaStore.createDeleteRequest(resolver, consentUris).getIntentSender();
            getActivity().runOnUiThread(() ->
                deleteConsentLauncher.launch(new IntentSenderRequest.Builder(sender).build())
            );
            return;
        }

        JSObject res = new JSObject();
        res.put("deletedCount", deleted);
        call.resolve(res);
    }

    private boolean tryDeleteSingleUriOrFile(ContentResolver resolver, String uriStr, String pathStr) {
        File directFile = resolveDirectFileFromParams(uriStr, pathStr);
        if (directFile != null && directFile.exists()) {
            if (!isWithinSharedStorageRoots(directFile) || shouldSkipScanDirectory(directFile)) {
                return false;
            }
            String abs = directFile.getAbsolutePath();
            if (deleteRecursively(directFile)) {
                MediaScannerConnection.scanFile(getContext(), new String[] { abs }, null, null);
                return true;
            }
        }
        if (uriStr != null && uriStr.startsWith("content://")) {
            Uri u = Uri.parse(uriStr);
            if (DocumentsContract.isDocumentUri(getContext(), u)) {
                try {
                    return DocumentsContract.deleteDocument(resolver, u);
                } catch (Exception e) {
                    return resolver.delete(u, null, null) > 0;
                }
            }
            return resolver.delete(u, null, null) > 0;
        }
        return false;
    }

    private boolean deleteRecursively(File f) {
        if (f == null || !f.exists()) return true;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        return f.delete();
    }

    @PluginMethod
    public void shareFileItem(PluginCall call) {
        String uriStr = call.getString("uri", "");
        String mimeType = call.getString("mimeType", "*/*");
        String title = call.getString("title", "Share File");
        if (uriStr == null || uriStr.isEmpty()) {
            call.reject("Missing file URI.");
            return;
        }
        try {
            Context ctx = getContext();
            Uri targetUri = resolveShareableUri(ctx, uriStr);
            Intent sendIntent = new Intent(Intent.ACTION_SEND);
            sendIntent.setType(mimeType);
            sendIntent.putExtra(Intent.EXTRA_STREAM, targetUri);
            sendIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Intent chooser = Intent.createChooser(sendIntent, title);
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(chooser);
            JSObject res = new JSObject();
            res.put("shared", true);
            call.resolve(res);
        } catch (Exception e) {
            call.reject("Share failed: " + e.getMessage(), e);
        }
    }

    @PluginMethod
    public void openFileItem(PluginCall call) {
        String uriStr = call.getString("uri", "");
        String mimeType = call.getString("mimeType", "*/*");
        if (uriStr == null || uriStr.isEmpty()) {
            call.reject("Missing file URI.");
            return;
        }
        try {
            Context ctx = getContext();
            Uri targetUri = resolveShareableUri(ctx, uriStr);
            Intent viewIntent = new Intent(Intent.ACTION_VIEW);
            viewIntent.setDataAndType(targetUri, mimeType);
            viewIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(viewIntent);
            JSObject res = new JSObject();
            res.put("opened", true);
            call.resolve(res);
        } catch (Exception e) {
            call.reject("No app found to open this file type: " + e.getMessage(), e);
        }
    }

    private Uri resolveShareableUri(Context ctx, String uriStr) {
        Uri parsed = Uri.parse(uriStr);
        if ("file".equals(parsed.getScheme()) && parsed.getPath() != null) {
            File f = new File(parsed.getPath());
            return FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".fileprovider", f);
        }
        return parsed;
    }

    @PluginMethod
    public void compressToZip(PluginCall call) {
        JSArray items = call.getArray("items");
        String archiveName = call.getString("archiveName", "MoVibe_Archive.zip").trim();
        if (items == null || items.length() == 0) {
            call.reject("Select at least one file to compress.");
            return;
        }
        if (!archiveName.toLowerCase(Locale.US).endsWith(".zip")) {
            archiveName += ".zip";
        }
        final String finalZipName = archiveName.replaceAll("[\\\\/:*?\"<>|]", "_");

        heavyExecutor.execute(() -> {
            File tempZip = null;
            try {
                Context ctx = getContext();
                ContentResolver resolver = ctx.getContentResolver();
                tempZip = File.createTempFile("movibe_zip_", ".zip", ctx.getCacheDir());
                try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(tempZip)))) {
                    Set<String> usedNames = new HashSet<>();
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject obj = items.optJSONObject(i);
                        if (obj == null) continue;
                        String uriStr = obj.optString("uri", "");
                        String name = obj.optString("name", "file_" + i);
                        String entryName = ensureUniqueZipEntryName(name, usedNames);
                        try (InputStream in = openAnyUriStream(resolver, Uri.parse(uriStr))) {
                            if (in == null) continue;
                            zos.putNextEntry(new ZipEntry(entryName));
                            copyStream(in, zos);
                            zos.closeEntry();
                        }
                    }
                }

                Uri savedUri = saveFileToMediaStoreDownloads(ctx, tempZip, finalZipName, "application/zip", "Mo Vibe Archives");
                JSObject res = new JSObject();
                res.put("saved", true);
                res.put("uri", savedUri.toString());
                res.put("displayPath", "Download/Mo Vibe Archives/" + finalZipName);
                res.put("size", tempZip.length());
                call.resolve(res);
            } catch (Exception e) {
                call.reject("ZIP compression failed: " + e.getMessage(), e);
            } finally {
                if (tempZip != null && tempZip.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    tempZip.delete();
                }
            }
        });
    }

    private String ensureUniqueZipEntryName(String name, Set<String> usedNames) {
        String safe = name.replaceAll("^[\\\\/]+", "");
        if (!usedNames.contains(safe)) {
            usedNames.add(safe);
            return safe;
        }
        int dot = safe.lastIndexOf('.');
        String base = dot > 0 ? safe.substring(0, dot) : safe;
        String ext = dot > 0 ? safe.substring(dot) : "";
        int idx = 2;
        while (usedNames.contains(base + "_" + idx + ext)) idx++;
        String out = base + "_" + idx + ext;
        usedNames.add(out);
        return out;
    }

    @PluginMethod
    public void extractZipArchive(PluginCall call) {
        String uriStr = call.getString("uri", "");
        String folderName = call.getString("folderName", "Extracted_Archive").trim().replaceAll("[\\\\/:*?\"<>|]", "_");
        if (uriStr == null || uriStr.isEmpty()) {
            call.reject("Missing ZIP file URI.");
            return;
        }

        heavyExecutor.execute(() -> {
            try {
                Context ctx = getContext();
                ContentResolver resolver = ctx.getContentResolver();
                File dlRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                File extractBase = new File(new File(dlRoot, "Mo Vibe Extracted"), folderName);
                if (!extractBase.exists() && !extractBase.mkdirs()) {
                    extractBase = new File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), folderName);
                    //noinspection ResultOfMethodCallIgnored
                    extractBase.mkdirs();
                }
                String canonicalBase = extractBase.getCanonicalPath();
                int extractedCount = 0;

                try (InputStream rawIn = openAnyUriStream(resolver, Uri.parse(uriStr));
                     ZipInputStream zis = new ZipInputStream(new BufferedInputStream(rawIn))) {
                    ZipEntry entry;
                    while ((entry = zis.getNextEntry()) != null) {
                        File outFile = new File(extractBase, entry.getName());
                        String canonicalOut = outFile.getCanonicalPath();
                        // Strict Zip-Slip traversal guard
                        if (!canonicalOut.startsWith(canonicalBase + File.separator)) {
                            throw new SecurityException("Blocked unsafe ZIP entry path: " + entry.getName());
                        }
                        if (entry.isDirectory()) {
                            //noinspection ResultOfMethodCallIgnored
                            outFile.mkdirs();
                        } else {
                            File parent = outFile.getParentFile();
                            if (parent != null && !parent.exists()) {
                                //noinspection ResultOfMethodCallIgnored
                                parent.mkdirs();
                            }
                            try (OutputStream fos = new FileOutputStream(outFile)) {
                                copyStream(zis, fos);
                            }
                            extractedCount++;
                        }
                        zis.closeEntry();
                    }
                }

                MediaScannerConnection.scanFile(ctx, new String[] { extractBase.getAbsolutePath() }, null, null);
                JSObject res = new JSObject();
                res.put("extracted", true);
                res.put("extractedCount", extractedCount);
                res.put("outputPath", extractBase.getAbsolutePath());
                call.resolve(res);
            } catch (Exception e) {
                call.reject("ZIP extraction failed: " + e.getMessage(), e);
            }
        });
    }

    @PluginMethod
    public void getPrivacyOverview(PluginCall call) {
        try {
            Context ctx = getContext();
            JSObject perms = new JSObject();
            perms.put("microphone", ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED);
            perms.put("phoneState", ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED);
            perms.put("camera", ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED);
            perms.put("location", ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms.put("notifications", ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED);
            } else {
                perms.put("notifications", true);
            }
            perms.put("mediaStorage", hasStorageReadPermission());
            perms.put("allFilesAccess", hasAllFilesAccess());

            PackageInfo pInfo = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            StatFs statFs = new StatFs(Environment.getDataDirectory().getPath());

            boolean hasClipboardItem = false;
            String clipboardMime = "";
            try {
                ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null && cm.hasPrimaryClip()) {
                    hasClipboardItem = true;
                    if (cm.getPrimaryClipDescription() != null && cm.getPrimaryClipDescription().getMimeTypeCount() > 0) {
                        clipboardMime = cm.getPrimaryClipDescription().getMimeType(0);
                    }
                }
            } catch (Exception ignored) {}

            JSObject res = new JSObject();
            res.put("permissions", perms);
            res.put("packageName", ctx.getPackageName());
            res.put("versionName", pInfo.versionName != null ? pInfo.versionName : "1.0");
            res.put("androidVersion", Build.VERSION.RELEASE);
            res.put("sdkInt", Build.VERSION.SDK_INT);
            res.put("totalStorageBytes", statFs.getTotalBytes());
            res.put("availableStorageBytes", statFs.getAvailableBytes());
            res.put("hasClipboardItem", hasClipboardItem);
            res.put("clipboardMime", clipboardMime);
            call.resolve(res);
        } catch (Exception e) {
            call.reject("Could not read privacy status: " + e.getMessage(), e);
        }
    }

    @PluginMethod
    public void clearClipboard(PluginCall call) {
        try {
            ClipboardManager cm = (ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    cm.clearPrimaryClip();
                } else {
                    cm.setPrimaryClip(ClipData.newPlainText("", ""));
                }
            }
            JSObject res = new JSObject();
            res.put("cleared", true);
            call.resolve(res);
        } catch (Exception e) {
            call.reject("Could not clear clipboard: " + e.getMessage(), e);
        }
    }

    @PluginMethod
    public void openPrivacySetting(PluginCall call) {
        String target = call.getString("target", "app_details");
        Context ctx = getContext();
        Intent intent;
        try {
            if ("all_files_access".equals(target) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                intent = new Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.fromParts("package", ctx.getPackageName(), null)
                );
            } else if ("privacy_dashboard".equals(target) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                intent = new Intent("android.settings.PRIVACY_SETTINGS");
            } else if ("notifications".equals(target) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                intent = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.getPackageName());
            } else if ("all_apps".equals(target)) {
                intent = new Intent(Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS);
            } else {
                intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.getPackageName(), null));
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
            JSObject res = new JSObject();
            res.put("opened", true);
            call.resolve(res);
        } catch (Exception e) {
            try {
                Intent fallback = ("all_files_access".equals(target) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                    ? new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                    : new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.getPackageName(), null));
                fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(fallback);
                JSObject res = new JSObject();
                res.put("opened", true);
                call.resolve(res);
            } catch (Exception ex) {
                call.reject("Could not open Android settings: " + ex.getMessage(), ex);
            }
        }
    }

    // --- Internal Helper Utilities ---

    private boolean isRestrictedScanPath(String path) {
        if (path == null || path.isEmpty()) return false;
        String norm = path.replace('\\', '/').toLowerCase(Locale.US);
        return norm.contains("/android/data/")
            || norm.endsWith("/android/data")
            || norm.contains("android/data/")
            || norm.contains("/android/obb/")
            || norm.endsWith("/android/obb")
            || norm.contains("android/obb/")
            || norm.contains("/.thumbnails")
            || norm.contains("/.trash")
            || norm.contains("/whatsapp/databases")
            || norm.contains("/whatsapp business/databases")
            || norm.contains("/whatsapp/backups")
            || norm.contains("/whatsapp business/backups")
            || norm.contains("/whatsapp/media/.shared")
            || norm.contains("/whatsapp/media/.links")
            || norm.contains("/whatsapp/media/.thumbs")
            || norm.contains("/whatsapp/media/whatsapp stickers")
            || norm.contains("/whatsapp business/media/.shared")
            || norm.contains("/whatsapp business/media/.links")
            || norm.contains("/whatsapp business/media/.thumbs")
            || norm.contains("/whatsapp business/media/whatsapp stickers");
    }

    private String toCanonicalKey(String path) {
        if (path == null || path.isEmpty() || path.startsWith("content://")) return null;
        try {
            return new File(path).getCanonicalPath();
        } catch (Exception e) {
            return path;
        }
    }

    private File resolveDirectFileFromParams(String uriStr, String pathStr) {
        if (pathStr != null && !pathStr.isEmpty() && !pathStr.startsWith("content://") && !pathStr.startsWith("file://")) {
            return new File(pathStr);
        }
        if (uriStr != null && uriStr.startsWith("file://")) {
            String p = Uri.parse(uriStr).getPath();
            if (p != null && !p.isEmpty()) {
                return new File(p);
            }
        }
        return null;
    }

    private File resolveNonCollidingFile(File dir, String originalName) {
        File candidate = new File(dir, originalName);
        if (!candidate.exists()) return candidate;
        int dot = originalName.lastIndexOf('.');
        String base = dot > 0 ? originalName.substring(0, dot) : originalName;
        String ext = dot > 0 ? originalName.substring(dot) : "";
        int counter = 2;
        while (candidate.exists() && counter < 1000) {
            candidate = new File(dir, base + " (" + counter + ")" + ext);
            counter++;
        }
        return candidate;
    }

    private void copyDirectoryRecursive(File srcDir, File destDir) throws Exception {
        if (srcDir == null || !srcDir.isDirectory() || shouldSkipScanDirectory(srcDir)) return;
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw new IllegalStateException("Cannot create destination folder: " + destDir.getName());
        }
        File[] children = srcDir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) {
                if (!shouldSkipScanDirectory(child)) {
                    copyDirectoryRecursive(child, new File(destDir, child.getName()));
                }
            } else if (child.isFile()) {
                File outFile = new File(destDir, child.getName());
                try (InputStream in = new FileInputStream(child);
                     OutputStream out = new FileOutputStream(outFile)) {
                    copyStream(in, out);
                }
            }
        }
    }

    private int copyDirectoryToSafRecursive(ContentResolver resolver, File srcDir, Uri parentDocUri) throws Exception {
        if (srcDir == null || !srcDir.isDirectory() || shouldSkipScanDirectory(srcDir)) return 0;
        Uri createdDir = DocumentsContract.createDocument(
            resolver,
            parentDocUri,
            DocumentsContract.Document.MIME_TYPE_DIR,
            srcDir.getName()
        );
        if (createdDir == null) return 0;
        int copiedCount = 1;
        File[] children = srcDir.listFiles();
        if (children == null) return copiedCount;
        for (File child : children) {
            if (child.isDirectory()) {
                copiedCount += copyDirectoryToSafRecursive(resolver, child, createdDir);
            } else if (child.isFile()) {
                String mime = guessMimeFromName(child.getName());
                Uri createdFile = DocumentsContract.createDocument(resolver, createdDir, mime, child.getName());
                if (createdFile != null) {
                    try (InputStream in = new FileInputStream(child);
                         OutputStream out = resolver.openOutputStream(createdFile)) {
                        if (in != null && out != null) {
                            copyStream(in, out);
                            copiedCount++;
                        }
                    }
                }
            }
        }
        return copiedCount;
    }

    private void scanSharedVolumeRecursive(
        File dir,
        int depth,
        int maxDepth,
        List<FileScanRecord> out,
        Set<String> seenPaths,
        Set<String> visitedDirs,
        int maxFiles,
        boolean whatsappClassify,
        long deadlineMs
    ) {
        if (depth > maxDepth || dir == null || !dir.isDirectory() || out.size() >= maxFiles) return;
        if (deadlineMs > 0L && System.currentTimeMillis() > deadlineMs) return;
        if (shouldSkipScanDirectory(dir)) return;

        // Avoid slow FUSE getCanonicalPath() syscalls inside nested directories
        String dirKey = depth == 0 ? toCanonicalKey(dir.getAbsolutePath()) : dir.getAbsolutePath();
        if (dirKey != null && !visitedDirs.add(dirKey)) return;

        File[] children = dir.listFiles();
        if (children == null) return;
        for (File f : children) {
            if (out.size() >= maxFiles) return;
            if (deadlineMs > 0L && System.currentTimeMillis() > deadlineMs) return;
            if (f.isDirectory()) {
                scanSharedVolumeRecursive(f, depth + 1, maxDepth, out, seenPaths, visitedDirs, maxFiles, whatsappClassify, deadlineMs);
            } else if (f.isFile()) {
                String absPath = f.getAbsolutePath();
                if (seenPaths.contains(absPath)) continue;
                long sz = f.length();
                if (sz <= 0L) continue;
                String name = f.getName();
                if (isGeneralJunkFile(name, absPath, sz)) continue;
                if (!seenPaths.add(absPath)) continue;
                FileScanRecord rec = new FileScanRecord();
                rec.id = "fs-" + absPath.hashCode();
                rec.name = name;
                rec.uri = Uri.fromFile(f).toString();
                rec.path = absPath;
                rec.size = sz;
                rec.dateModified = f.lastModified();
                rec.mimeType = guessMimeFromName(name);
                if (whatsappClassify) {
                    String waCat = classifyWhatsAppSubcategory(rec);
                    if (waCat == null) continue;
                    rec.category = waCat;
                } else {
                    rec.category = classifyFileCategory(name, rec.mimeType, absPath.toLowerCase(Locale.US));
                }
                out.add(rec);
            }
        }
    }

    private void scanDirFilesRecursive(File dir, int depth, int maxDepth, List<FileScanRecord> out, Set<String> seen, boolean whatsappClassify) {
        if (depth > maxDepth || dir == null || !dir.isDirectory() || shouldSkipScanDirectory(dir)) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File f : children) {
            if (f.isDirectory()) {
                scanDirFilesRecursive(f, depth + 1, maxDepth, out, seen, whatsappClassify);
            } else if (f.isFile()) {
                long sz = f.length();
                if (sz <= 0L) continue;
                String path = f.getAbsolutePath();
                String name = f.getName();
                if (isGeneralJunkFile(name, path, sz)) continue;
                if (!seen.add(path)) continue;
                FileScanRecord rec = new FileScanRecord();
                rec.id = "fs-" + path.hashCode();
                rec.name = name;
                rec.uri = Uri.fromFile(f).toString();
                rec.path = path;
                rec.size = sz;
                rec.dateModified = f.lastModified();
                rec.mimeType = guessMimeFromName(name);
                if (whatsappClassify) {
                    String waCat = classifyWhatsAppSubcategory(rec);
                    if (waCat == null) continue;
                    rec.category = waCat;
                } else {
                    rec.category = classifyFileCategory(name, rec.mimeType, path.toLowerCase(Locale.US));
                }
                out.add(rec);
            }
        }
    }

    private void scanSafTreeRecursive(Uri treeUri, String parentDocId, int depth, int maxDepth, List<FileScanRecord> out, Set<String> seenUris, Set<String> seenCanonicalPaths, boolean whatsappClassify) {
        if (depth > maxDepth) return;
        String docId = parentDocId != null ? parentDocId : DocumentsContract.getTreeDocumentId(treeUri);
        if (isRestrictedScanPath(docId)) return;
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId);
        try (Cursor c = getContext().getContentResolver().query(
            childrenUri,
            new String[] {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            },
            null, null, null
        )) {
            if (c == null) return;
            while (c.moveToNext()) {
                String childDocId = c.getString(0);
                if (isRestrictedScanPath(childDocId)) continue;
                String name = c.getString(1);
                String mime = c.getString(2);
                long sz = c.getLong(3);
                long mod = c.getLong(4);
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    if (name != null && (name.startsWith(".") || name.toLowerCase(Locale.US).contains("sticker") || name.equalsIgnoreCase("databases") || name.equalsIgnoreCase("backups"))) {
                        continue;
                    }
                    scanSafTreeRecursive(treeUri, childDocId, depth + 1, maxDepth, out, seenUris, seenCanonicalPaths, whatsappClassify);
                } else if (sz > 0L) {
                    if (isGeneralJunkFile(name, childDocId, sz)) continue;
                    Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childDocId);
                    String uriStr = docUri.toString();
                    String primaryAbs = null;
                    if (childDocId != null && childDocId.startsWith("primary:")) {
                        primaryAbs = Environment.getExternalStorageDirectory().getAbsolutePath() + "/" + childDocId.substring(8);
                    }
                    if (seenUris.contains(uriStr) || (primaryAbs != null && seenCanonicalPaths.contains(primaryAbs))) continue;
                    seenUris.add(uriStr);
                    if (primaryAbs != null) seenCanonicalPaths.add(primaryAbs);
                    FileScanRecord rec = new FileScanRecord();
                    rec.id = childDocId;
                    rec.name = name != null ? name : "Media";
                    rec.uri = uriStr;
                    rec.path = primaryAbs != null ? primaryAbs : childDocId;
                    rec.size = sz;
                    rec.dateModified = mod;
                    rec.mimeType = mime != null ? mime : "application/octet-stream";
                    if (whatsappClassify) {
                        String waCat = classifyWhatsAppSubcategory(rec);
                        if (waCat == null) continue;
                        rec.category = waCat;
                    } else {
                        rec.category = classifyFileCategory(rec.name, rec.mimeType, childDocId.toLowerCase(Locale.US));
                    }
                    out.add(rec);
                }
            }
        } catch (Exception ignored) {}
    }

    private InputStream openAnyUriStream(ContentResolver resolver, Uri uri) throws Exception {
        if ("file".equals(uri.getScheme()) && uri.getPath() != null) {
            return new FileInputStream(new File(uri.getPath()));
        }
        return resolver.openInputStream(uri);
    }

    private long getUriByteSize(ContentResolver resolver, Uri uri) {
        if ("file".equals(uri.getScheme()) && uri.getPath() != null) {
            return new File(uri.getPath()).length();
        }
        try (Cursor c = resolver.query(uri, new String[] { OpenableColumns.SIZE }, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                return Math.max(0L, c.getLong(0));
            }
        } catch (Exception ignored) {}
        return 0L;
    }

    private String getUriDisplayName(ContentResolver resolver, Uri uri, String fallback) {
        if ("file".equals(uri.getScheme()) && uri.getPath() != null) {
            return new File(uri.getPath()).getName();
        }
        try (Cursor c = resolver.query(uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.isEmpty()) return n;
            }
        } catch (Exception ignored) {}
        return fallback;
    }

    private void copyStream(InputStream in, OutputStream out) throws Exception {
        byte[] buf = new byte[65536];
        int len;
        while ((len = in.read(buf)) != -1) {
            out.write(buf, 0, len);
        }
        out.flush();
    }

    private String guessMimeFromName(String name) {
        if (name == null) return "application/octet-stream";
        int dot = name.lastIndexOf('.');
        if (dot >= 0 && dot < name.length() - 1) {
            String ext = name.substring(dot + 1).toLowerCase(Locale.US);
            String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if (m != null) return m;
        }
        return "application/octet-stream";
    }

    private Uri saveFileToMediaStoreImages(Context ctx, File srcFile, String fileName) throws Exception {
        ContentResolver resolver = ctx.getContentResolver();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Images.Media.DISPLAY_NAME, fileName);
            cv.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            cv.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Mo Vibe Compressed");
            cv.put(MediaStore.Images.Media.IS_PENDING, 1);
            Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) throw new IllegalStateException("Could not create MediaStore image entry.");
            try (InputStream in = new FileInputStream(srcFile); OutputStream out = resolver.openOutputStream(uri)) {
                if (out == null) throw new IllegalStateException("Cannot write compressed image.");
                copyStream(in, out);
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Images.Media.IS_PENDING, 0);
            resolver.update(uri, done, null, null);
            return uri;
        }
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Mo Vibe Compressed");
        if (!dir.exists()) //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        File dest = new File(dir, fileName);
        try (InputStream in = new FileInputStream(srcFile); OutputStream out = new FileOutputStream(dest)) {
            copyStream(in, out);
        }
        MediaScannerConnection.scanFile(ctx, new String[] { dest.getAbsolutePath() }, new String[] { "image/jpeg" }, null);
        return Uri.fromFile(dest);
    }

    private Uri saveFileToMediaStoreVideos(Context ctx, File srcFile, String fileName) throws Exception {
        ContentResolver resolver = ctx.getContentResolver();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Video.Media.DISPLAY_NAME, fileName);
            cv.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            cv.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Mo Vibe Compressed");
            cv.put(MediaStore.Video.Media.IS_PENDING, 1);
            Uri uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) throw new IllegalStateException("Could not create MediaStore video entry.");
            try (InputStream in = new FileInputStream(srcFile); OutputStream out = resolver.openOutputStream(uri)) {
                if (out == null) throw new IllegalStateException("Cannot write compressed video.");
                copyStream(in, out);
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Video.Media.IS_PENDING, 0);
            resolver.update(uri, done, null, null);
            return uri;
        }
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "Mo Vibe Compressed");
        if (!dir.exists()) //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        File dest = new File(dir, fileName);
        try (InputStream in = new FileInputStream(srcFile); OutputStream out = new FileOutputStream(dest)) {
            copyStream(in, out);
        }
        MediaScannerConnection.scanFile(ctx, new String[] { dest.getAbsolutePath() }, new String[] { "video/mp4" }, null);
        return Uri.fromFile(dest);
    }

    private Uri saveFileToMediaStoreDownloads(Context ctx, File srcFile, String fileName, String mimeType, String subFolder) throws Exception {
        ContentResolver resolver = ctx.getContentResolver();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
            cv.put(MediaStore.Downloads.MIME_TYPE, mimeType);
            cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + subFolder);
            cv.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) throw new IllegalStateException("Could not create archive in Downloads.");
            try (InputStream in = new FileInputStream(srcFile); OutputStream out = resolver.openOutputStream(uri)) {
                if (out == null) throw new IllegalStateException("Cannot write archive file.");
                copyStream(in, out);
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Downloads.IS_PENDING, 0);
            resolver.update(uri, done, null, null);
            return uri;
        }
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), subFolder);
        if (!dir.exists()) //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        File dest = new File(dir, fileName);
        try (InputStream in = new FileInputStream(srcFile); OutputStream out = new FileOutputStream(dest)) {
            copyStream(in, out);
        }
        MediaScannerConnection.scanFile(ctx, new String[] { dest.getAbsolutePath() }, new String[] { mimeType }, null);
        return Uri.fromFile(dest);
    }

    @Override
    protected void handleOnDestroy() {
        super.handleOnDestroy();
        scanExecutor.shutdownNow();
        opExecutor.shutdownNow();
        heavyExecutor.shutdownNow();
        pdfThumbExecutor.shutdownNow();
    }
}
