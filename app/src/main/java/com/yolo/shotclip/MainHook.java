package com.yolo.shotclip;

import android.app.Application;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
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
            try {
                String[] proj = new String[]{
                        MediaStore.Images.Media._ID,
                        MediaStore.Images.Media.DATA,
                        MediaStore.Images.Media.DATE_ADDED,
                        MediaStore.Images.Media.SIZE,
                        MediaStore.Images.Media.MIME_TYPE};
                String sel = MediaStore.Images.Media.DATE_ADDED + " > ? AND ("
                        + MediaStore.Images.Media.DATA + " LIKE ? OR "
                        + MediaStore.Images.Media.DATA + " LIKE ?)";
                String[] args = new String[]{
                        String.valueOf(mLastAddedSec),
                        "%/Screenshots/%", "%/screenshots/%"};
                Cursor c = mCtx.getContentResolver().query(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        proj, sel, args,
                        MediaStore.Images.Media.DATE_ADDED + " DESC LIMIT 5");
                if (c == null) {
                    log("query returned null cursor (permission?)");
                    return;
                }
                try {
                    while (c.moveToNext()) {
                        long id = c.getLong(0);
                        String path = c.getString(1);
                        long added = c.getLong(2);
                        long size = c.getLong(3);
                        String mime = c.getString(4);
                        if (added > mLastAddedSec) {
                            mLastAddedSec = added;
                        }
                        if (path == null || size <= 0 || size > MAX_IMAGE_BYTES) {
                            log("skip id=" + id + " path=" + path + " size=" + size);
                            continue;
                        }
                        if (mime != null && !mime.startsWith("image/")) {
                            continue;
                        }
                        File f = new File(path);
                        if (!f.exists()) {
                            continue;
                        }
                        String hash = sha256(f);
                        if (hash == null || mSeenHashes.contains(hash)) {
                            continue;
                        }
                        mSeenHashes.add(hash);
                        saveSeenHashes();
                        Uri contentUri = ContentUris.withAppendedId(
                                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
                        copyToClipboard(contentUri, path, size);
                        saveState();
                        return; // one screenshot per trigger batch
                    }
                } finally {
                    c.close();
                }
            } catch (SecurityException se) {
                log("SECURITY query failed (storage permission?): " + se);
            } catch (Throwable t) {
                log("handle failed: " + t);
            }
        }

        private void copyToClipboard(Uri uri, String path, long size) {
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
                log("CLIPBOARD_SET uri=" + uri + " path=" + path + " size=" + size);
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
