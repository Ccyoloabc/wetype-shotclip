package com.yolo.shotclip;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Coordinates dual-source screenshot triggers (FileObserver + ContentObserver)
 * using an O(1) bounded LRU keyed by (fileName, fileSize).
 * Pure Java so it can be unit-tested on the JVM without Android dependencies.
 */
final class ScreenshotTriggerCoordinator {

    private static final int MAX_CLAIMED_ENTRIES = 128;

    private final Object mLock = new Object();
    private final LinkedHashMap<String, Long> mClaimed =
            new LinkedHashMap<String, Long>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                    return size() > MAX_CLAIMED_ENTRIES;
                }
            };

    static boolean shouldAcceptFile(String fileName, long fileSize) {
        return fileSize > 0L && ScreenshotProbe.isFinalScreenshotFilename(fileName);
    }

    boolean tryClaim(String fileName, long fileSize, long nowElapsedMs) {
        if (!shouldAcceptFile(fileName, fileSize)) {
            return false;
        }
        String key = buildKey(fileName, fileSize);
        synchronized (mLock) {
            if (mClaimed.containsKey(key)) {
                return false;
            }
            mClaimed.put(key, nowElapsedMs);
            return true;
        }
    }

    void releaseClaim(String fileName, long fileSize) {
        if (fileName == null) {
            return;
        }
        String key = buildKey(fileName, fileSize);
        synchronized (mLock) {
            mClaimed.remove(key);
        }
    }

    private static String buildKey(String fileName, long fileSize) {
        return fileName + ":" + fileSize;
    }
}
