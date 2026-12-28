package com.yolo.shotclip;

import android.content.ComponentCallbacks2;

/**
 * Pure-Java event-driven memory trim decision policy with monotonic timestamp cooldown
 * (zero timers, zero wakeups).
 */
final class MemoryTrimPolicy {

    static final long TRIM_COOLDOWN_MS = 3000L;

    private MemoryTrimPolicy() {
    }

    static int decideTrimLevel(
            String event,
            long nowElapsedMs,
            long lastTrimElapsedMs,
            int activeActivities,
            boolean allowGraphicsTrim) {
        if (event == null || event.isEmpty()) {
            return 0;
        }
        if (lastTrimElapsedMs > 0L && (nowElapsedMs - lastTrimElapsedMs) < TRIM_COOLDOWN_MS) {
            return 0;
        }
        if ("window_hidden".equals(event)) {
            return ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN;
        }
        if ("activity_stop".equals(event)) {
            if (activeActivities > 0) {
                return 0;
            }
            return ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN;
        }
        return 0;
    }

    static boolean shouldReleaseSqlite(int trimLevel) {
        return trimLevel >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN;
    }
}
