package com.yolo.shotclip;

/**
 * Conditional guard (Task 11) to isolate non-critical main-thread work from the
 * typing hot path during a short post-key quiet window. Never modifies typing,
 * dictionary, or sync semantics.
 */
final class TypingHotPathGuard {

    static final long DEFAULT_QUIET_WINDOW_MS = 250L;

    private TypingHotPathGuard() {
    }

    static boolean shouldDeferNonCriticalMainWork(
            long nowElapsedMs, long lastKeyEventElapsedMs, long quietWindowMs) {
        if (lastKeyEventElapsedMs <= 0L || quietWindowMs <= 0L) {
            return false;
        }
        long elapsed = nowElapsedMs - lastKeyEventElapsedMs;
        return elapsed >= 0L && elapsed < quietWindowMs;
    }
}
