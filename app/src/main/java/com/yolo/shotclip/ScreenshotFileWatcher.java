package com.yolo.shotclip;

import android.os.Build;
import android.os.FileObserver;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Event-driven FileObserver watcher for screenshot directories.
 * Listens strictly to MOVED_TO | CLOSE_WRITE — zero polling, zero timers, zero new permissions.
 */
final class ScreenshotFileWatcher {

    interface Callback {
        void onScreenshotFileReady(File file);
    }

    private final List<FileObserver> mObservers = new ArrayList<FileObserver>();

    synchronized void start(File[] dirs, final Callback cb) {
        stop();
        if (dirs == null || cb == null) {
            return;
        }
        final int mask = FileObserver.MOVED_TO | FileObserver.CLOSE_WRITE;
        for (final File dir : dirs) {
            if (dir == null || !dir.isDirectory()) {
                continue;
            }
            try {
                FileObserver obs = createObserver(dir, mask, cb);
                obs.startWatching();
                mObservers.add(obs);
            } catch (Throwable t) {
                MainHook.log("ScreenshotFileWatcher failed dir=" + dir + " err=" + t);
            }
        }
    }

    synchronized void stop() {
        for (FileObserver obs : mObservers) {
            try {
                obs.stopWatching();
            } catch (Throwable ignored) {
            }
        }
        mObservers.clear();
    }

    @SuppressWarnings("deprecation")
    private static FileObserver createObserver(final File dir, final int mask, final Callback cb) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return new FileObserver(dir, mask) {
                @Override
                public void onEvent(int event, String path) {
                    dispatchEvent(dir, path, cb);
                }
            };
        }
        return new FileObserver(dir.getAbsolutePath(), mask) {
            @Override
            public void onEvent(int event, String path) {
                dispatchEvent(dir, path, cb);
            }
        };
    }

    private static void dispatchEvent(File dir, String path, Callback cb) {
        if (!ScreenshotProbe.isFinalScreenshotFilename(path)) {
            return;
        }
        try {
            File f = new File(dir, path);
            if (!f.isFile() || f.length() <= 0L || !f.canRead()) {
                return;
            }
            cb.onScreenshotFileReady(f);
        } catch (Throwable ignored) {
        }
    }
}
