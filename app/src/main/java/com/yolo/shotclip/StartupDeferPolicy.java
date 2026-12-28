package com.yolo.shotclip;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pure-Java cold-start deferral policy with hard-coded protection for core IME,
 * typing, dictionary, voice/ASR, and clipboard sync components.
 */
final class StartupDeferPolicy {

    private static final String HLD_PROC = "com.tencent.wetype:hld";
    private static final String[] PROTECTED_KEYWORDS = new String[]{
            "hld", "ime", "input", "voice", "asr", "audio",
            "speech", "clip", "sync", "dict", "pinyin"
    };

    private StartupDeferPolicy() {
    }

    static boolean isProtectedCoreTarget(String name) {
        if (name == null || name.isEmpty()) {
            return true;
        }
        String lower = name.toLowerCase(Locale.US);
        for (String kw : PROTECTED_KEYWORDS) {
            if (lower.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    static boolean shouldDeferProvider(
            String processName, String providerClassName, Set<String> allowlist) {
        return shouldDefer(processName, providerClassName, allowlist);
    }

    static boolean shouldDeferLibrary(
            String processName, String libName, Set<String> allowlist) {
        return shouldDefer(processName, libName, allowlist);
    }

    private static boolean shouldDefer(
            String processName, String targetName, Set<String> allowlist) {
        if (!HLD_PROC.equals(processName) || targetName == null || targetName.isEmpty()) {
            return false;
        }
        if (allowlist == null || allowlist.isEmpty()) {
            return false;
        }
        if (isProtectedCoreTarget(targetName)) {
            return false;
        }
        return allowlist.contains(targetName);
    }

    /** Thread-safe one-shot queue flushed by post-first-frame IdleHandler. */
    static final class DeferredQueue {
        private final Object mLock = new Object();
        private final List<Runnable> mTasks = new ArrayList<Runnable>();

        void enqueue(Runnable r) {
            if (r == null) {
                return;
            }
            synchronized (mLock) {
                mTasks.add(r);
            }
        }

        void flushOnce() {
            List<Runnable> snapshot;
            synchronized (mLock) {
                if (mTasks.isEmpty()) {
                    return;
                }
                snapshot = new ArrayList<Runnable>(mTasks);
                mTasks.clear();
            }
            for (Runnable r : snapshot) {
                try {
                    r.run();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
