package com.yolo.shotclip;

import android.app.Application;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.regex.Pattern;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * ShotClip — LSPatch/Xposed module for com.tencent.wetype (v4 speed optimization).
 *
 * One job only: when the user takes a system screenshot, copy that image
 * into the Android system clipboard automatically, so WeType's own
 * cross-device clipboard sync carries it to the Windows PC (Ctrl+V).
 * It does NOT touch typing, dictionary, or WeType's sync logic.
 *
 * Rule 0 (event-driven only, zero idle cost):
 * Strictly ContentObserver on MediaStore.Images.Media.EXTERNAL_CONTENT_URI.
 * No polling loop, no timer, no periodic scan, no JobScheduler, no wakelock.
 * Only one catch-up scan runs at process start. Non-screenshot notifications
 * are filtered early before any fingerprinting, disk I/O, or clipboard write.
 *
 * v4 hot-path optimizations:
 * 1. Per-stage SystemClock.elapsedRealtime() timing logs (tag ShotClip).
 * 2. Leading-edge 150ms coalescing (0ms first-fire delay; replaces 800ms trailing debounce).
 * 3. Fast zero-I/O metadata dedup (_ID + DATE_ADDED + SIZE); partial 64 KiB SHA-256
 *    fallback only on DATE_ADDED + SIZE collision. Never full-file SHA-256 on hot path.
 * 4. Single-row query (direct item URI PK lookup, or QUERY_ARG_LIMIT=1 on API 26+);
 *    no LIMIT in sort string, no slow SQL LIKE (regex checked in Java).
 * 5. Zero disk I/O on hot path: state loaded once at startup, persisted asynchronously
 *    via debounced background write after clipboard set.
 * 6. Single background worker executor (ShotClip-Worker), no new Thread per event.
 * 7. grantUriPermission runs best-effort asynchronously AFTER setPrimaryClip.
 */
public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "ShotClip";
    private static final String TARGET_PKG = "com.tencent.wetype";
    private static final String HLD_PROCESS_SUFFIX = ":hld";
    private static final long MAX_IMAGE_BYTES = 10L * 1024 * 1024; // WeType image sync cap
    private static final long DEBOUNCE_MS = 150L; // Leading-edge coalescing window
    private static final long PERSIST_DEBOUNCE_MS = 2000L; // Async state write debounce
    private static final int PARTIAL_HASH_BYTES = 64 * 1024; // 64 KiB collision fallback
    private static final int MAX_SEEN_ENTRIES = 200;
    private static final int MAX_IGNORED_IDS = 256;

    // Compiled once: matches Xiaomi HyperOS/MIUI (DCIM/Screenshots/Screenshot_*.jpg|png)
    // and stock Android (Pictures/Screenshots/Screenshot_*.png|jpg|jpeg|webp).
    private static final Pattern SCREENSHOT_NAME_PATTERN =
            Pattern.compile("(?i)^Screenshot_.*\\.(jpe?g|png|webp)$");
    private static final Pattern SCREENSHOT_PATH_PATTERN =
            Pattern.compile("(?i)(^|/)Screenshots(/|$)");
    private static final Pattern SCREENSHOT_URI_PATTERN =
            Pattern.compile("(?i)(^|/)Screenshots/.*Screenshot_.*\\.(jpe?g|png|webp)$");

    private static volatile boolean sRegistered = false;
    private static volatile PerfConfig sPerfConfig = PerfConfig.defaults();
    private static volatile XC_LoadPackage.LoadPackageParam sLoadPackageParam;

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (!TARGET_PKG.equals(lpparam.packageName)) {
            return;
        }
        sLoadPackageParam = lpparam;
        log("loaded in " + lpparam.processName);

        // Trigger 1: Application.onCreate, only in the :hld process.
        XposedHelpers.findAndHookMethod(Application.class, "onCreate", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Context app = (Context) param.thisObject;
                String proc = currentProcessName(app);
                log("Application.onCreate proc=" + proc);
                sPerfConfig = PerfConfig.loadOnce(app.getApplicationContext());
                installPerfModulesIfEnabled(sLoadPackageParam, sPerfConfig);
                if (ObserverDispatchPolicy.shouldRegisterInProcess(proc, false)) {
                    ensureRegistered(app.getApplicationContext());
                }
            }
        });

        // Trigger 2: the IME service itself. Same guard, idempotent.
        try {
            XposedHelpers.findAndHookMethod(
                    "com.tencent.wetype.plugin.hld.WxHldService",
                    lpparam.classLoader, "onCreate", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Context svc = (Context) param.thisObject;
                            log("WxHldService.onCreate");
                            ensureRegistered(svc.getApplicationContext());
                        }
                    });
        } catch (Throwable t) {
            log("WxHldService hook failed (will rely on Application hook): " + t);
        }
    }

    private static synchronized void ensureRegistered(Context appCtx) {
        if (sRegistered) {
            return;
        }
        sRegistered = true;
        try {
            ContentResolver cr = appCtx.getContentResolver();
            Handler h = ObserverDispatchPolicy.useDirectBinderDispatch(sPerfConfig)
                    ? null
                    : new Handler(Looper.getMainLooper());
            ScreenshotObserver obs = new ScreenshotObserver(h, appCtx);
            cr.registerContentObserver(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, obs);
            log("observer registered on MediaStore Images");
            // One-time startup catch-up scan on the single background executor:
            // screenshots taken while no WeType process was alive (reboot / kill)
            // would otherwise be missed. Zero periodic scans or timers after this.
            if (sPerfConfig.profileScreenshot()) {
                ScreenshotProbe.setEnabled(true);
                ScreenshotProbe.startInotifyProbe(appCtx);
            }
            if (sPerfConfig.optDeferStartup()) {
                final ScreenshotObserver finalObs = obs;
                StartupDeferHook.enqueueOnIdle(new Runnable() {
                    @Override
                    public void run() {
                        finalObs.scheduleStartupCatchUp();
                    }
                });
                StartupDeferHook.scheduleFlushOnMainIdle();
            } else {
                obs.scheduleStartupCatchUp();
            }
        } catch (Throwable t) {
            sRegistered = false;
            log("register failed: " + t);
        }
    }

    private static String currentProcessName(Context ctx) {
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                return Application.getProcessName();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void installPerfModulesIfEnabled(
            XC_LoadPackage.LoadPackageParam lpparam, PerfConfig cfg) {
        if (lpparam == null || cfg == null) {
            return;
        }
        try {
            if (cfg.profileScreenshot()) {
                ScreenshotProbe.setEnabled(true);
            }
            if (cfg.profileStartup()) {
                StartupProfiler.install(lpparam);
            }
            if (cfg.optDeferStartup()) {
                StartupDeferHook.install(lpparam, cfg);
            }
            if (cfg.profileMemory()) {
                MemoryProfiler.install(lpparam);
            }
            if (cfg.optTrimMemory()) {
                MemoryTrimHook.install(lpparam, cfg);
            }
            if (cfg.profileTyping()) {
                TypingLatencyProbe.install(lpparam);
            }
        } catch (Throwable t) {
            log("perf module install failed: " + t);
        }
    }

    static void log(String msg) {
        Log.i(TAG, msg);
    }

    /** Watches MediaStore for new screenshots and copies them to clipboard. */
    static class ScreenshotObserver extends ContentObserver {
        private final Context mCtx;
        private final Handler mHandler;
        private final ExecutorService mExecutor;
        private final LanPusher mLanPusher = new LanPusher();

        // Thread-safe in-memory caches for O(1) rejection in onChange (main thread)
        // and dedup on mExecutor (single worker thread).
        private final Object mCacheLock = new Object();
        private final Set<Long> mSeenIds = new LinkedHashSet<Long>();
        private final Set<Long> mIgnoredIds = new LinkedHashSet<Long>();
        private final Set<String> mSeenKeys = new LinkedHashSet<String>();
        private final Set<String> mSeenDateSizes = new LinkedHashSet<String>();

        // State owned by mExecutor (single thread) after startup load.
        private boolean mStateLoaded = false;
        private long mLastAddedSec = 0L;

        // Leading-edge 150ms coalescing state (guarded by mDebounceLock).
        private final Object mDebounceLock = new Object();
        private long mLastDispatchElapsedMs = 0L;
        private Runnable mTrailingRunnable = null;
        private Uri mCoalescedUri = null;
        private long mCoalescedOnChangeMs = 0L;

        // Async debounced persistence (scheduled ONLY after a screenshot is copied).
        private final Runnable mPersistTrigger = new Runnable() {
            @Override
            public void run() {
                mExecutor.execute(new Runnable() {
                    @Override
                    public void run() {
                        persistStateToDisk();
                    }
                });
            }
        };

        ScreenshotObserver(Handler handler, Context ctx) {
            super(handler);
            mHandler = handler != null ? handler : new Handler(Looper.getMainLooper());
            mCtx = ctx.getApplicationContext();
            mExecutor = Executors.newSingleThreadExecutor(new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "ShotClip-Worker");
                    t.setDaemon(true);
                    return t;
                }
            });
        }

        /** One-time startup load + catch-up scan on the single background executor. */
        void scheduleStartupCatchUp() {
            final long tStart = SystemClock.elapsedRealtime();
            mExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    ensureStateLoaded();
                    logStoragePermission();
                    handleNewScreenshot(null, tStart, SystemClock.elapsedRealtime(), true);
                }
            });
        }

        @Override
        public void onChange(boolean selfChange, Uri uri) {
            if (selfChange || uri == null) {
                return;
            }
            // Rule 0: Early Uri / regex filter BEFORE any query, hash, disk I/O,
            // or executor task. Non-screenshot notifications must cost ~zero.
            final String uriStr = uri.toString();
            if (uriStr == null || uriStr.isEmpty()) {
                return;
            }
            final long uriId;
            if (uriStr.startsWith("content://media/")) {
                // Reject thumbnails, video, audio, downloads, internal, file tables.
                if (!uriStr.contains("/images/media")) {
                    return;
                }
                final String lastSeg = uri.getLastPathSegment();
                if (lastSeg != null && isNumericId(lastSeg)) {
                    uriId = parsePositiveLong(lastSeg);
                    if (uriId <= 0L) {
                        return;
                    }
                    // O(1) in-memory reject for already-copied or known non-screenshot IDs.
                    if (isKnownSeenOrIgnored(uriId)) {
                        return;
                    }
                } else if ("media".equals(lastSeg)) {
                    // Bare collection URI (content://media/external[_primary]/images/media).
                    uriId = -1L;
                } else {
                    // Non-numeric path/filename segment: apply screenshot regex immediately.
                    if (!isScreenshotUriString(uriStr)) {
                        return;
                    }
                    uriId = -1L;
                }
            } else {
                // Non-MediaStore URI (e.g. file://): must match screenshot path + name regex.
                if (!isScreenshotUriString(uriStr)) {
                    return;
                }
                uriId = -1L;
            }

            final long tOnChange = SystemClock.elapsedRealtime();
            dispatchLeadingEdge(uri, uriId, tOnChange);
        }

        /**
         * Step 2: Leading-edge 150ms coalescing.
         * Fires immediately (0ms delay) on the first onChange; coalesces duplicate
         * bursts within 150ms into at most one trailing check without resetting
         * the window past 150ms.
         */
        private void dispatchLeadingEdge(final Uri uri, final long uriId, final long tOnChange) {
            synchronized (mDebounceLock) {
                final long elapsed = tOnChange - mLastDispatchElapsedMs;
                if (elapsed >= DEBOUNCE_MS) {
                    mLastDispatchElapsedMs = tOnChange;
                    if (mTrailingRunnable != null) {
                        mHandler.removeCallbacks(mTrailingRunnable);
                        mTrailingRunnable = null;
                        mCoalescedUri = null;
                    }
                    submitToExecutor(uri, tOnChange, tOnChange);
                    return;
                }
                // Within 150ms coalescing window: prefer a specific numeric item URI.
                if (mCoalescedUri == null || uriId > 0L) {
                    mCoalescedUri = uri;
                    mCoalescedOnChangeMs = tOnChange;
                }
                if (mTrailingRunnable == null) {
                    final long delay = Math.max(1L, DEBOUNCE_MS - elapsed);
                    mTrailingRunnable = new Runnable() {
                        @Override
                        public void run() {
                            final Uri runUri;
                            final long runOnChange;
                            final long tDebounce = SystemClock.elapsedRealtime();
                            synchronized (mDebounceLock) {
                                runUri = mCoalescedUri;
                                runOnChange = mCoalescedOnChangeMs;
                                mTrailingRunnable = null;
                                mCoalescedUri = null;
                                mLastDispatchElapsedMs = tDebounce;
                            }
                            if (runUri != null) {
                                submitToExecutor(runUri, runOnChange, tDebounce);
                            }
                        }
                    };
                    mHandler.postDelayed(mTrailingRunnable, delay);
                }
            }
        }

        private void submitToExecutor(final Uri uri, final long tOnChange, final long tDebounce) {
            mExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    handleNewScreenshot(uri, tOnChange, tDebounce, false);
                }
            });
        }

        /** Reset leading-edge cooldown when MediaStore notified IS_PENDING=1 so the
         *  immediately following IS_PENDING=0 finalize event fires at 0ms. */
        private void clearDebounceCooldown() {
            synchronized (mDebounceLock) {
                mLastDispatchElapsedMs = 0L;
            }
        }

        private void handleNewScreenshot(
                Uri triggerUri, long tOnChange, long tDebounce, boolean isCatchUp) {
            ensureStateLoaded();
            try {
                final long triggerId = extractMediaItemId(triggerUri);
                if (triggerId > 0L && isKnownSeenOrIgnored(triggerId)) {
                    return;
                }

                final boolean modern = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q;
                final String[] proj;
                if (modern) {
                    proj = new String[]{
                            MediaStore.Images.Media._ID,
                            MediaStore.Images.Media.RELATIVE_PATH,
                            MediaStore.Images.Media.DISPLAY_NAME,
                            MediaStore.Images.Media.DATE_ADDED,
                            MediaStore.Images.Media.SIZE,
                            MediaStore.Images.Media.MIME_TYPE,
                            MediaStore.MediaColumns.IS_PENDING};
                } else {
                    proj = new String[]{
                            MediaStore.Images.Media._ID,
                            MediaStore.Images.Media.DATA,
                            MediaStore.Images.Media.DATE_ADDED,
                            MediaStore.Images.Media.SIZE,
                            MediaStore.Images.Media.MIME_TYPE};
                }

                final long tQueryStart = SystemClock.elapsedRealtime();
                final Cursor c = querySingleLatestRow(triggerUri, triggerId, proj);
                final long tQueryEnd = SystemClock.elapsedRealtime();

                if (c == null) {
                    logStoragePermission();
                    log("query returned null cursor (permission?)");
                    return;
                }
                try {
                    if (!c.moveToFirst()) {
                        if (isCatchUp) {
                            log("catchUpScan empty lastAdded=" + mLastAddedSec
                                    + " query_ms=" + (tQueryEnd - tQueryStart));
                        }
                        return;
                    }

                    final long id = c.getLong(0);
                    final String loc = c.getString(1); // RELATIVE_PATH (API 29+) or DATA (<29)
                    final String name = modern ? c.getString(2) : basenameOf(loc);
                    final long added = c.getLong(modern ? 3 : 2);
                    final long size = c.getLong(modern ? 4 : 3);
                    final String mime = c.getString(modern ? 5 : 4);
                    final int isPending = modern ? c.getInt(6) : 0;

                    // Java regex filter (replaces slow SQL LIKE): reject non-screenshots
                    // immediately with zero fingerprint, zero clipboard, zero disk I/O.
                    if (!isScreenshot(loc, name)) {
                        if (id > 0L) {
                            rememberIgnoredId(id);
                        }
                        if (isCatchUp) {
                            log("catchUpScan latest row not screenshot id=" + id
                                    + " query_ms=" + (tQueryEnd - tQueryStart));
                        }
                        return;
                    }

                    // On Android 10-14, SystemUI inserts IS_PENDING=1 / size=0 before
                    // flushing bytes. Wait for the finalize onChange (do not mark seen).
                    if (isPending != 0 || size <= 0L) {
                        clearDebounceCooldown();
                        log("PENDING id=" + id + " name=" + name
                                + " isPending=" + isPending + " size=" + size
                                + " t_onChange=" + tOnChange
                                + " query_ms=" + (tQueryEnd - tQueryStart));
                        return;
                    }

                    if (size > MAX_IMAGE_BYTES) {
                        rememberIgnoredId(id);
                        log("skip id=" + id + " name=" + name
                                + " size=" + size + " (exceeds 10 MiB cap)");
                        return;
                    }
                    if (mime != null && !mime.startsWith("image/")) {
                        rememberIgnoredId(id);
                        return;
                    }

                    // Step 3: Fast zero-I/O metadata dedup (_ID + DATE_ADDED + SIZE).
                    final long tHashStart = SystemClock.elapsedRealtime();
                    final String metaKey = id + ":" + added + ":" + size;
                    final String dateSizeKey = added + ":" + size;
                    if (isAlreadySeen(id, metaKey)) {
                        return;
                    }

                    String hashMode = "meta_key";
                    String dedupKey = metaKey;
                    if (hasDateSizeCollision(dateSizeKey)) {
                        // Only read file bytes on DATE_ADDED + SIZE collision, and only
                        // first 64 KiB + size — never full-file SHA-256 on hot path.
                        final Uri contentUriForHash = ContentUris.withAppendedId(
                                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
                        final String fp = modern
                                ? partialSha256Uri(contentUriForHash)
                                : partialSha256File(loc);
                        hashMode = "partial_64k";
                        if (fp == null) {
                            log("skip id=" + id + " partial fingerprint unreadable");
                            return;
                        }
                        dedupKey = "fp:" + fp + ":" + size;
                        if (isKeySeen(dedupKey)) {
                            rememberSeenId(id);
                            return;
                        }
                    }
                    final long tHashEnd = SystemClock.elapsedRealtime();

                    // Update in-memory state immediately (zero disk I/O on hot path).
                    if (added > mLastAddedSec) {
                        mLastAddedSec = added;
                    }
                    recordSeenInMemory(id, metaKey, dedupKey, dateSizeKey);

                    // v5 dual-mode routing: LAN/Tailscale direct push first;
                    // silent fallback to WeType clipboard bridge on failure/off-LAN.
                    // Default always_set_phone_clipboard=false prevents 5s WeType cloud ghost-overwrite.
                    final Uri contentUri = ContentUris.withAppendedId(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
                    final String safeName = name != null ? name : basenameOf(loc);
                    final long fileAgeMs = added > 0L
                            ? Math.max(0L, System.currentTimeMillis() - added * 1000L)
                            : -1L;

                    boolean deliveredByLan = false;
                    long lanMs = 0L;
                    String lanReason = "disabled";
                    if (mLanPusher != null) {
                        mLanPusher.tryReloadIfMissing(mCtx);
                    }
                    if (mLanPusher != null && mLanPusher.isEnabled()) {
                        final LanPusher.PushResult res = mLanPusher.tryPush(
                                mCtx, contentUri, metaKey, safeName, size, mime, isCatchUp);
                        deliveredByLan = res.ok;
                        lanMs = res.elapsedMs;
                        lanReason = res.reason;
                    }

                    final String route = deliveredByLan ? "lan" : "fallback_wechat";
                    boolean clipOk = false;
                    long clipMs = 0L;
                    final long tClipStart = SystemClock.elapsedRealtime();
                    if (!deliveredByLan
                            || (mLanPusher != null && mLanPusher.alwaysSetPhoneClipboard())) {
                        clipOk = copyToClipboard(
                                contentUri, safeName != null ? safeName : loc, size);
                        clipMs = SystemClock.elapsedRealtime() - tClipStart;
                        if (clipOk) {
                            scheduleGrantUriPermissionAsync(contentUri);
                        }
                    }
                    final long tClipDone = SystemClock.elapsedRealtime();
                    final boolean ok = deliveredByLan || clipOk;

                    // Per-stage timing log (SystemClock.elapsedRealtime(), zero token/image content).
                    log("TIMING id=" + id
                            + " name=" + (safeName != null ? safeName : loc)
                            + " size=" + size
                            + " catchUp=" + isCatchUp
                            + " route=" + route
                            + " lan_ms=" + lanMs
                            + " lan_reason=" + lanReason
                            + " file_age_ms=" + fileAgeMs
                            + " t_onChange=" + tOnChange
                            + " t_debounce=" + tDebounce
                            + " t_qStart=" + tQueryStart
                            + " t_qEnd=" + tQueryEnd
                            + " t_hStart=" + tHashStart
                            + " t_hEnd=" + tHashEnd
                            + " t_clipDone=" + tClipDone
                            + " debounce_ms=" + (tDebounce - tOnChange)
                            + " query_ms=" + (tQueryEnd - tQueryStart)
                            + " hash_ms=" + (tHashEnd - tHashStart)
                            + " hash_mode=" + hashMode
                            + " clip_ms=" + clipMs
                            + " total_ms=" + (tClipDone - tOnChange)
                            + " ok=" + ok);

                    if (ok) {
                        schedulePersistStateAsync();
                    }
                } finally {
                    c.close();
                }
            } catch (SecurityException se) {
                logStoragePermission();
                log("SECURITY query failed (storage permission?): " + se);
            } catch (Throwable t) {
                log("handle failed: " + t);
            }
        }

        /**
         * Step 4: Query only 1 row.
         * - When triggerUri is a specific MediaStore item URI, query it directly
         *   (O(1) primary-key lookup, no SORT, no LIKE).
         * - Otherwise (startup catch-up or bare collection URI), query the latest
         *   1 row using Bundle QUERY_ARG_LIMIT=1 on API 26+ (never LIMIT in sort
         *   string, which Android 11+ rejects with IllegalArgumentException).
         */
        private Cursor querySingleLatestRow(Uri triggerUri, long triggerId, String[] proj) {
            final ContentResolver cr = mCtx.getContentResolver();
            if (triggerId > 0L && triggerUri != null) {
                return cr.query(triggerUri, proj, null, null, null);
            }
            final String sel = mLastAddedSec > 0L
                    ? MediaStore.Images.Media.DATE_ADDED + " >= ?"
                    : null;
            final String[] args = mLastAddedSec > 0L
                    ? new String[]{String.valueOf(mLastAddedSec)}
                    : null;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Bundle queryArgs = new Bundle();
                queryArgs.putInt(ContentResolver.QUERY_ARG_LIMIT, 1);
                queryArgs.putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS,
                        new String[]{
                                MediaStore.Images.Media.DATE_ADDED,
                                MediaStore.Images.Media._ID});
                queryArgs.putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION,
                        ContentResolver.QUERY_SORT_DIRECTION_DESCENDING);
                if (sel != null) {
                    queryArgs.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, sel);
                    queryArgs.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args);
                }
                return cr.query(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        proj, queryArgs, null);
            }
            // API 24-25 fallback: no LIMIT in sort string; caller reads moveToFirst() only.
            return cr.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    proj, sel, args,
                    MediaStore.Images.Media.DATE_ADDED + " DESC");
        }

        private static boolean isScreenshot(String pathOrRelative, String displayName) {
            if (displayName == null || pathOrRelative == null) {
                return false;
            }
            return SCREENSHOT_NAME_PATTERN.matcher(displayName).matches()
                    && SCREENSHOT_PATH_PATTERN.matcher(pathOrRelative).find();
        }

        private static boolean isScreenshotUriString(String uriStr) {
            return uriStr != null && SCREENSHOT_URI_PATTERN.matcher(uriStr).find();
        }

        private static long extractMediaItemId(Uri uri) {
            if (uri == null) {
                return -1L;
            }
            String lastSeg = uri.getLastPathSegment();
            if (lastSeg != null && isNumericId(lastSeg)) {
                return parsePositiveLong(lastSeg);
            }
            return -1L;
        }

        private static boolean isNumericId(String s) {
            int len = s.length();
            if (len == 0 || len > 19) {
                return false;
            }
            for (int i = 0; i < len; i++) {
                char ch = s.charAt(i);
                if (ch < '0' || ch > '9') {
                    return false;
                }
            }
            return true;
        }

        private static long parsePositiveLong(String s) {
            try {
                long v = Long.parseLong(s);
                return v > 0L ? v : -1L;
            } catch (Throwable ignored) {
                return -1L;
            }
        }

        private static String basenameOf(String path) {
            if (path == null) {
                return null;
            }
            int idx = path.lastIndexOf('/');
            return idx >= 0 && idx + 1 < path.length() ? path.substring(idx + 1) : path;
        }

        private boolean isKnownSeenOrIgnored(long id) {
            synchronized (mCacheLock) {
                return mSeenIds.contains(id) || mIgnoredIds.contains(id);
            }
        }

        private boolean isAlreadySeen(long id, String metaKey) {
            synchronized (mCacheLock) {
                return mSeenIds.contains(id) || mSeenKeys.contains(metaKey);
            }
        }

        private boolean hasDateSizeCollision(String dateSizeKey) {
            synchronized (mCacheLock) {
                return mSeenDateSizes.contains(dateSizeKey);
            }
        }

        private boolean isKeySeen(String key) {
            synchronized (mCacheLock) {
                return mSeenKeys.contains(key);
            }
        }

        private void rememberSeenId(long id) {
            synchronized (mCacheLock) {
                mSeenIds.add(id);
                trimSet(mSeenIds, MAX_SEEN_ENTRIES);
            }
        }

        private void rememberIgnoredId(long id) {
            synchronized (mCacheLock) {
                mIgnoredIds.add(id);
                trimSet(mIgnoredIds, MAX_IGNORED_IDS);
            }
        }

        private void recordSeenInMemory(
                long id, String metaKey, String dedupKey, String dateSizeKey) {
            synchronized (mCacheLock) {
                mSeenIds.add(id);
                trimSet(mSeenIds, MAX_SEEN_ENTRIES);
                mSeenKeys.add(metaKey);
                if (!dedupKey.equals(metaKey)) {
                    mSeenKeys.add(dedupKey);
                }
                trimSet(mSeenKeys, MAX_SEEN_ENTRIES);
                mSeenDateSizes.add(dateSizeKey);
                trimSet(mSeenDateSizes, MAX_SEEN_ENTRIES);
            }
        }

        private static <T> void trimSet(Set<T> set, int max) {
            while (set.size() > max) {
                java.util.Iterator<T> it = set.iterator();
                if (!it.hasNext()) {
                    break;
                }
                it.next();
                it.remove();
            }
        }

        /** Log the storage-permission state so a silent empty cursor is diagnosable. */
        private void logStoragePermission() {
            try {
                String perm;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    perm = android.Manifest.permission.READ_MEDIA_IMAGES;
                } else {
                    perm = android.Manifest.permission.READ_EXTERNAL_STORAGE;
                }
                int st = mCtx.checkSelfPermission(perm);
                log("storage perm " + perm + "="
                        + (st == PackageManager.PERMISSION_GRANTED ? "granted" : "DENIED")
                        + " sdk=" + Build.VERSION.SDK_INT);
            } catch (Throwable ignored) {
            }
        }

        private boolean copyToClipboard(Uri uri, String displayName, long size) {
            try {
                ClipboardManager cm = (ClipboardManager)
                        mCtx.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm == null) {
                    log("no ClipboardManager");
                    return false;
                }
                ClipData clip = ClipData.newUri(mCtx.getContentResolver(), "screenshot", uri);
                cm.setPrimaryClip(clip);
                log("CLIPBOARD_SET uri=" + uri + " name=" + displayName + " size=" + size);
                return true;
            } catch (Throwable t) {
                log("clipboard set failed: " + t);
                return false;
            }
        }

        /** Step 7: Best-effort grantUriPermission AFTER setPrimaryClip, off the critical path. */
        private void scheduleGrantUriPermissionAsync(final Uri uri) {
            mExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        mCtx.grantUriPermission(TARGET_PKG, uri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    } catch (Throwable ignored) {
                        // Same UID; grant is best-effort.
                    }
                }
            });
        }

        /** Step 5: Debounced async persistence — never called on hot path or at idle. */
        private void schedulePersistStateAsync() {
            mHandler.removeCallbacks(mPersistTrigger);
            mHandler.postDelayed(mPersistTrigger, PERSIST_DEBOUNCE_MS);
        }

        private void ensureStateLoaded() {
            if (mStateLoaded) {
                return;
            }
            mStateLoaded = true;
            mLastAddedSec = loadStateOnce();
            loadSeenKeysOnce();
            mLanPusher.loadConfigOnce(mCtx);
        }

        private File stateFile() {
            return new File(mCtx.getFilesDir(), "shotclip_state.txt");
        }

        private long loadStateOnce() {
            InputStream in = null;
            try {
                File f = stateFile();
                if (!f.exists()) {
                    return 0L;
                }
                in = new FileInputStream(f);
                byte[] buf = new byte[64];
                int n = in.read(buf);
                if (n > 0) {
                    return Long.parseLong(new String(buf, 0, n).trim());
                }
            } catch (Throwable ignored) {
            } finally {
                if (in != null) {
                    try {
                        in.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
            return 0L;
        }

        private File seenFile() {
            return new File(mCtx.getFilesDir(), "shotclip_seen.txt");
        }

        private void loadSeenKeysOnce() {
            InputStream in = null;
            try {
                File f = seenFile();
                if (!f.exists()) {
                    return;
                }
                in = new FileInputStream(f);
                byte[] buf = new byte[16384];
                int n = in.read(buf);
                if (n > 0) {
                    String[] parts = new String(buf, 0, n).trim().split(",");
                    synchronized (mCacheLock) {
                        for (String p : parts) {
                            if (p.isEmpty()) {
                                continue;
                            }
                            mSeenKeys.add(p);
                            // Recover numeric ID and date:size from "id:added:size" entries.
                            if (!p.startsWith("fp:")) {
                                String[] cols = p.split(":");
                                if (cols.length == 3) {
                                    long parsedId = parsePositiveLong(cols[0]);
                                    if (parsedId > 0L) {
                                        mSeenIds.add(parsedId);
                                    }
                                    mSeenDateSizes.add(cols[1] + ":" + cols[2]);
                                }
                            }
                        }
                        trimSet(mSeenIds, MAX_SEEN_ENTRIES);
                        trimSet(mSeenKeys, MAX_SEEN_ENTRIES);
                        trimSet(mSeenDateSizes, MAX_SEEN_ENTRIES);
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (in != null) {
                    try {
                        in.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        private void persistStateToDisk() {
            FileOutputStream stateOut = null;
            try {
                stateOut = new FileOutputStream(stateFile());
                stateOut.write(String.valueOf(mLastAddedSec).getBytes());
            } catch (Throwable ignored) {
            } finally {
                if (stateOut != null) {
                    try {
                        stateOut.close();
                    } catch (Throwable ignored) {
                    }
                }
            }

            FileOutputStream seenOut = null;
            try {
                List<String> snapshot;
                synchronized (mCacheLock) {
                    snapshot = new ArrayList<String>(mSeenKeys);
                }
                int from = Math.max(0, snapshot.size() - 50);
                StringBuilder sb = new StringBuilder();
                for (int i = from; i < snapshot.size(); i++) {
                    if (sb.length() > 0) {
                        sb.append(',');
                    }
                    sb.append(snapshot.get(i));
                }
                seenOut = new FileOutputStream(seenFile());
                seenOut.write(sb.toString().getBytes());
            } catch (Throwable ignored) {
            } finally {
                if (seenOut != null) {
                    try {
                        seenOut.close();
                    } catch (Throwable ignored) {
                    }
                }
            }

            mLanPusher.persistConfigIfDirty(mCtx);
        }

        /** Partial SHA-256 of the first 64 KiB via ContentResolver (API 29+ collision fallback). */
        private String partialSha256Uri(Uri uri) {
            InputStream in = null;
            try {
                in = mCtx.getContentResolver().openInputStream(uri);
                if (in == null) {
                    return null;
                }
                return partialSha256(in);
            } catch (Throwable t) {
                return null;
            } finally {
                if (in != null) {
                    try {
                        in.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        /** Partial SHA-256 of the first 64 KiB via FileInputStream (API <29 collision fallback). */
        private static String partialSha256File(String path) {
            if (path == null) {
                return null;
            }
            InputStream in = null;
            try {
                File f = new File(path);
                if (!f.exists()) {
                    return null;
                }
                in = new FileInputStream(f);
                return partialSha256(in);
            } catch (Throwable t) {
                return null;
            } finally {
                if (in != null) {
                    try {
                        in.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        private static String partialSha256(InputStream in) {
            try {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] buf = new byte[8192];
                int remaining = PARTIAL_HASH_BYTES;
                while (remaining > 0) {
                    int n = in.read(buf, 0, Math.min(buf.length, remaining));
                    if (n <= 0) {
                        break;
                    }
                    md.update(buf, 0, n);
                    remaining -= n;
                }
                StringBuilder sb = new StringBuilder();
                for (byte b : md.digest()) {
                    sb.append(String.format("%02x", b));
                }
                return sb.toString();
            } catch (Throwable t) {
                return null;
            }
        }
    }
}
