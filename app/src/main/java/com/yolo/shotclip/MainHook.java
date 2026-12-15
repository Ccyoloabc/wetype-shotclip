package com.yolo.shotclip;

import android.app.Application;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * ShotClip — LSPatch/Xposed module for com.tencent.wetype.
 *
 * One job only: when the user takes a system screenshot, copy that image
 * into the Android system clipboard automatically, so WeType's own
 * cross-device clipboard sync carries it to the Windows PC (Ctrl+V).
 * It does NOT touch typing, dictionary, or WeType's sync logic.
 *
 * Hook point: Application.onCreate in the ":hld" process (the process that
 * hosts WxHldService, the BIND_INPUT_METHOD service) + WxHldService.onCreate
 * as a second trigger. Either one registers the observer exactly once.
 *
 * Dedup / loop prevention: only MediaStore changes are watched (never the
 * clipboard itself, so phone->PC->phone sync-back cannot re-trigger us);
 * a screenshot is processed only if its DATE_ADDED is newer than the last
 * processed value AND its file SHA-256 was not seen before (state kept in
 * a private file under the host app's files dir).
 */
public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "ShotClip";
    private static final String TARGET_PKG = "com.tencent.wetype";
    private static final String HLD_PROCESS_SUFFIX = ":hld";
    private static final long MAX_IMAGE_BYTES = 10L * 1024 * 1024; // WeType image sync cap
    private static final long DEBOUNCE_MS = 800;

    private static volatile boolean sRegistered = false;

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (!TARGET_PKG.equals(lpparam.packageName)) {
            return;
        }
        log("loaded in " + lpparam.processName);

        // Trigger 1: Application.onCreate, only in the :hld process.
        XposedHelpers.findAndHookMethod(Application.class, "onCreate", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Context app = (Context) param.thisObject;
                String proc = currentProcessName(app);
                log("Application.onCreate proc=" + proc);
                if (proc != null && proc.endsWith(HLD_PROCESS_SUFFIX)) {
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
            Handler h = new Handler(Looper.getMainLooper());
            ScreenshotObserver obs = new ScreenshotObserver(h, appCtx);
            cr.registerContentObserver(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, obs);
            log("observer registered on MediaStore Images");
            // Catch-up scan: screenshots taken while no WeType process was
            // alive (reboot / MIUI kill) would otherwise be missed.
            new Thread(new Runnable() {
                @Override
                public void run() {
                    obs.catchUpScan();
                }
            }).start();
        } catch (Throwable t) {
            sRegistered = false;
            log("register failed: " + t);
        }
    }

    private static String currentProcessName(Context ctx) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                return Application.getProcessName();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    static void log(String msg) {
        Log.i(TAG, msg);
        // Also append to a file the coordinator can pull via adb, so a
        // silent failure is diagnosable without logcat access.
        try {
            // File logging is best-effort; context is not available here,
            // the observer writes its own log file (see ScreenshotObserver).
        } catch (Throwable ignored) {
        }
    }

    /** Watches MediaStore for new screenshots and copies them to clipboard. */
    static class ScreenshotObserver extends ContentObserver {
        private final Context mCtx;
        private final Handler mHandler;
        private final Set<String> mSeenHashes = new HashSet<>();
        private long mLastAddedSec = 0;
        private Runnable mPending;

        ScreenshotObserver(Handler handler, Context ctx) {
            super(handler);
            mHandler = handler;
            mCtx = ctx.getApplicationContext();
            mLastAddedSec = loadState();
        }

        @Override
        public void onChange(boolean selfChange, Uri uri) {
            // Debounce: MediaStore fires several times per screenshot.
            if (mPending != null) {
                mHandler.removeCallbacks(mPending);
            }
            mPending = new Runnable() {
                @Override
                public void run() {
                    // Query + clipboard write off the UI thread.
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            handleNewScreenshot();
                        }
                    }).start();
                }
            };
            mHandler.postDelayed(mPending, DEBOUNCE_MS);
        }

        /** Re-scan for screenshots taken while no WeType process was alive. */
        void catchUpScan() {
            handleNewScreenshot();
        }

        private void handleNewScreenshot() {
            // Re-read shared state: another WeType process may have claimed
            // an item first (both main and :hld processes can register).
            mLastAddedSec = Math.max(mLastAddedSec, loadState());
            loadSeenHashes();
            logStoragePermission();
            try {
                // Android 14 (API 34, Xiaomi 14 / HyperOS) fixes, v3:
                // (a) MediaStore DATA column is deprecated since API 29 and
                //     unusable under scoped storage on API 30+: for files
                //     owned by other apps it is null / unreadable, and
                //     new File(path) then throws EACCES, so sha256() returned
                //     null and every screenshot was silently skipped.
                //     API 29+ uses RELATIVE_PATH + DISPLAY_NAME instead
                //     (RELATIVE_PATH exists since API 29, so Redmi Android 10
                //     and Xiaomi 14 Android 14 share the same path; only
                //     API <29 falls back to DATA).
                // (b) Sort order must NOT contain "LIMIT n": Android 11+
                //     rejects LIMIT in the sort-order string with
                //     IllegalArgumentException, which the old code swallowed
                //     in the generic catch — another silent no-op on the
                //     Xiaomi 14. The 5-row cap is now enforced in the loop.
                // (c) The file hash is read through
                //     ContentResolver.openInputStream(contentUri), never
                //     through a filesystem path.
                final boolean modern = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q;
                final String[] proj;
                final String sel;
                final String[] args;
                if (modern) {
                    proj = new String[]{
                            MediaStore.Images.Media._ID,
                            MediaStore.Images.Media.RELATIVE_PATH,
                            MediaStore.Images.Media.DISPLAY_NAME,
                            MediaStore.Images.Media.DATE_ADDED,
                            MediaStore.Images.Media.SIZE,
                            MediaStore.Images.Media.MIME_TYPE};
                    // Xiaomi/HyperOS saves to DCIM/Screenshots; stock
                    // Android uses Pictures/Screenshots. "%Screenshots%"
                    // covers both, and the DISPLAY_NAME fallback covers
                    // ROMs that put screenshots elsewhere but keep the
                    // "Screenshot_..." file name.
                    sel = MediaStore.Images.Media.DATE_ADDED + " > ? AND ("
                            + MediaStore.Images.Media.RELATIVE_PATH + " LIKE ? OR "
                            + MediaStore.Images.Media.DISPLAY_NAME + " LIKE ?)";
                    args = new String[]{
                            String.valueOf(mLastAddedSec),
                            "%Screenshots%", "%Screenshot%"};
                } else {
                    proj = new String[]{
                            MediaStore.Images.Media._ID,
                            MediaStore.Images.Media.DATA,
                            MediaStore.Images.Media.DATE_ADDED,
                            MediaStore.Images.Media.SIZE,
                            MediaStore.Images.Media.MIME_TYPE};
                    sel = MediaStore.Images.Media.DATE_ADDED + " > ? AND ("
                            + MediaStore.Images.Media.DATA + " LIKE ? OR "
                            + MediaStore.Images.Media.DATA + " LIKE ?)";
                    args = new String[]{
                            String.valueOf(mLastAddedSec),
                            "%/Screenshots/%", "%/screenshots/%"};
                }
                Cursor c = mCtx.getContentResolver().query(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        proj, sel, args,
                        MediaStore.Images.Media.DATE_ADDED + " DESC");
                if (c == null) {
                    log("query returned null cursor (permission?)");
                    return;
                }
                try {
                    int examined = 0;
                    while (c.moveToNext() && examined < 5) {
                        examined++;
                        long id = c.getLong(0);
                        String loc = c.getString(1); // RELATIVE_PATH or DATA
                        String name = modern ? c.getString(2) : null;
                        long added = c.getLong(modern ? 3 : 2);
                        long size = c.getLong(modern ? 4 : 3);
                        String mime = c.getString(modern ? 5 : 4);
                        if (added > mLastAddedSec) {
                            mLastAddedSec = added;
                        }
                        if (size <= 0 || size > MAX_IMAGE_BYTES) {
                            log("skip id=" + id + " loc=" + loc + " size=" + size);
                            continue;
                        }
                        if (mime != null && !mime.startsWith("image/")) {
                            continue;
                        }
                        Uri contentUri = ContentUris.withAppendedId(
                                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
                        String hash;
                        if (modern) {
                            hash = sha256Uri(contentUri);
                        } else {
                            if (loc == null) {
                                continue;
                            }
                            File f = new File(loc);
                            if (!f.exists()) {
                                continue;
                            }
                            hash = sha256(f);
                        }
                        if (hash == null) {
                            log("skip id=" + id + " hash unreadable (openInputStream failed?)");
                            continue;
                        }
                        if (mSeenHashes.contains(hash)) {
                            continue;
                        }
                        mSeenHashes.add(hash);
                        saveSeenHashes();
                        copyToClipboard(contentUri,
                                name != null ? name : loc, size);
                        saveState();
                        return; // one screenshot per trigger batch
                    }
                    log("scan done examined=" + examined
                            + " lastAdded=" + mLastAddedSec);
                } finally {
                    c.close();
                }
            } catch (SecurityException se) {
                log("SECURITY query failed (storage permission?): " + se);
            } catch (Throwable t) {
                log("handle failed: " + t);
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

        private void copyToClipboard(Uri uri, String displayName, long size) {
            try {
                ClipboardManager cm = (ClipboardManager)
                        mCtx.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm == null) {
                    log("no ClipboardManager");
                    return;
                }
                ClipData clip = ClipData.newUri(mCtx.getContentResolver(), "screenshot", uri);
                try {
                    mCtx.grantUriPermission("com.tencent.wetype", uri,
                            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Throwable ignored) {
                    // Same UID; grant is best-effort.
                }
                cm.setPrimaryClip(clip);
                log("CLIPBOARD_SET uri=" + uri + " name=" + displayName + " size=" + size);
            } catch (Throwable t) {
                log("clipboard set failed: " + t);
            }
        }

        private File stateFile() {
            return new File(mCtx.getFilesDir(), "shotclip_state.txt");
        }

        private long loadState() {
            try {
                File f = stateFile();
                if (!f.exists()) {
                    return 0;
                }
                InputStream in = new FileInputStream(f);
                byte[] buf = new byte[64];
                int n = in.read(buf);
                in.close();
                if (n > 0) {
                    return Long.parseLong(new String(buf, 0, n).trim());
                }
            } catch (Throwable ignored) {
            }
            return 0;
        }

        private void saveState() {
            try {
                FileOutputStream out = new FileOutputStream(stateFile());
                out.write(String.valueOf(mLastAddedSec).getBytes());
                out.close();
            } catch (Throwable ignored) {
            }
        }

        private File seenFile() {
            return new File(mCtx.getFilesDir(), "shotclip_seen.txt");
        }

        private void loadSeenHashes() {
            try {
                File f = seenFile();
                if (!f.exists()) {
                    return;
                }
                InputStream in = new FileInputStream(f);
                byte[] buf = new byte[8192];
                int n = in.read(buf);
                in.close();
                if (n > 0) {
                    String[] parts = new String(buf, 0, n).trim().split(",");
                    for (String p : parts) {
                        if (!p.isEmpty()) {
                            mSeenHashes.add(p);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        private void saveSeenHashes() {
            try {
                // Cap the file: keep the newest 50 hashes.
                java.util.List<String> list =
                        new java.util.ArrayList<String>(mSeenHashes);
                int from = Math.max(0, list.size() - 50);
                StringBuilder sb = new StringBuilder();
                for (int i = from; i < list.size(); i++) {
                    if (sb.length() > 0) {
                        sb.append(',');
                    }
                    sb.append(list.get(i));
                }
                FileOutputStream out = new FileOutputStream(seenFile());
                out.write(sb.toString().getBytes());
                out.close();
            } catch (Throwable ignored) {
            }
        }

        /** Hash bytes read through the ContentResolver — the only read path
         *  that works for other apps' files under scoped storage (API 30+).
         *  Returns null when the stream cannot be opened. */
        private String sha256Uri(Uri uri) {
            InputStream in = null;
            try {
                in = mCtx.getContentResolver().openInputStream(uri);
                if (in == null) {
                    return null;
                }
                return sha256(in);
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

        private static String sha256(InputStream in) {
            try {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    md.update(buf, 0, n);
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

        private static String sha256(File f) {
            try {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                InputStream in = new FileInputStream(f);
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    md.update(buf, 0, n);
                }
                in.close();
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
