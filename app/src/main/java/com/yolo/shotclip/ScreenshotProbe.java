package com.yolo.shotclip;

import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.FileObserver;
import android.os.SystemClock;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Direction C read-only 5-point screenshot latency probe.
 * Active only when PerfConfig.profileScreenshot() is true; zero allocations when disabled.
 * Does NOT trigger any network push or clipboard write.
 */
final class ScreenshotProbe {

    private static final Pattern FINAL_SCREENSHOT_NAME_PATTERN =
            Pattern.compile("(?i)^Screenshot_.*\\.(jpe?g|png|webp)$");

    private static final List<FileObserver> sObservers = new ArrayList<FileObserver>();
    private static volatile boolean sEnabled = false;

    private ScreenshotProbe() {
    }

    static void setEnabled(boolean enabled) {
        sEnabled = enabled;
    }

    static boolean isEnabled() {
        return sEnabled;
    }

    static boolean isFinalScreenshotFilename(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        if (name.startsWith(".pending-") || name.startsWith(".trashed-")) {
            return false;
        }
        return FINAL_SCREENSHOT_NAME_PATTERN.matcher(name).matches();
    }

    static String formatStageLog(
            String stage,
            long elapsedMs,
            long wallMs,
            String name,
            long fileMtimeMs,
            long dateAddedSec,
            long dateModifiedSec,
            String threadName) {
        long mtimeAgeMs = fileMtimeMs > 0L ? Math.max(0L, wallMs - fileMtimeMs) : -1L;
        long dateAddedAgeMs = dateAddedSec > 0L ? Math.max(0L, wallMs - dateAddedSec * 1000L) : -1L;
        long dateModAgeMs = dateModifiedSec > 0L ? Math.max(0L, wallMs - dateModifiedSec * 1000L) : -1L;
        return "PERF_SHOT_STAGE"
                + " stage=" + safeToken(stage)
                + " elapsed_ms=" + elapsedMs
                + " wall_ms=" + wallMs
                + " name=" + safeToken(name)
                + " file_mtime_age_ms=" + mtimeAgeMs
                + " date_added_age_ms=" + dateAddedAgeMs
                + " date_mod_age_ms=" + dateModAgeMs
                + " thread=" + safeToken(threadName);
    }

    private static String safeToken(String s) {
        if (s == null || s.isEmpty()) {
            return "none";
        }
        return s.replace(' ', '_');
    }

    static void startInotifyProbe(Context ctx) {
        if (!sEnabled || ctx == null) {
            return;
        }
        synchronized (sObservers) {
            if (!sObservers.isEmpty()) {
                return;
            }
            File dcim = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DCIM), "Screenshots");
            File pics = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_PICTURES), "Screenshots");
            File[] dirs = new File[]{dcim, pics};
            final int mask = FileObserver.MOVED_TO | FileObserver.CLOSE_WRITE;
            for (final File dir : dirs) {
                if (dir == null || !dir.isDirectory()) {
                    continue;
                }
                try {
                    FileObserver obs = createObserver(dir, mask);
                    obs.startWatching();
                    sObservers.add(obs);
                } catch (Throwable t) {
                    MainHook.log("ScreenshotProbe start failed dir=" + dir + " err=" + t);
                }
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static FileObserver createObserver(final File dir, final int mask) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return new FileObserver(dir, mask) {
                @Override
                public void onEvent(int event, String path) {
                    handleProbeEvent(dir, path);
                }
            };
        }
        return new FileObserver(dir.getAbsolutePath(), mask) {
            @Override
            public void onEvent(int event, String path) {
                handleProbeEvent(dir, path);
            }
        };
    }

    private static void handleProbeEvent(File dir, String path) {
        if (!sEnabled || !isFinalScreenshotFilename(path)) {
            return;
        }
        try {
            File f = new File(dir, path);
            long mtime = f.exists() ? f.lastModified() : -1L;
            String line = formatStageLog(
                    "inotify",
                    SystemClock.elapsedRealtime(),
                    System.currentTimeMillis(),
                    path,
                    mtime,
                    -1L,
                    -1L,
                    Thread.currentThread().getName());
            MainHook.log(line);
        } catch (Throwable ignored) {
        }
    }

    static void recordPending(long id, String name, long elapsedMs) {
        if (!sEnabled) {
            return;
        }
        MainHook.log(formatStageLog(
                "pending_id_" + id,
                elapsedMs,
                System.currentTimeMillis(),
                name,
                -1L,
                -1L,
                -1L,
                Thread.currentThread().getName()));
    }

    static void recordOnChangeDispatch(long binderElapsedMs, long handlerElapsedMs, Uri uri) {
        if (!sEnabled) {
            return;
        }
        long diff = Math.max(0L, handlerElapsedMs - binderElapsedMs);
        String name = uri != null ? uri.getLastPathSegment() : "null";
        MainHook.log("PERF_SHOT_DISPATCH"
                + " binder_elapsed_ms=" + binderElapsedMs
                + " handler_elapsed_ms=" + handlerElapsedMs
                + " dispatch_diff_ms=" + diff
                + " uri_tail=" + safeToken(name)
                + " thread=" + safeToken(Thread.currentThread().getName()));
    }
}
