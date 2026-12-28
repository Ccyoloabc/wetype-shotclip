package com.yolo.shotclip;

import android.content.ContentProvider;
import android.os.Looper;
import android.os.MessageQueue;

import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Defers explicitly allowlisted, non-core cold-start work to a one-shot post-first-frame
 * IdleHandler (returns false so it never repeats). Fail-open on any reflection/hook error.
 */
final class StartupDeferHook {

    private static final StartupDeferPolicy.DeferredQueue sQueue =
            new StartupDeferPolicy.DeferredQueue();
    private static volatile boolean sInstalled = false;

    private StartupDeferHook() {
    }

    static void enqueueOnIdle(Runnable task) {
        sQueue.enqueue(task);
    }

    static void flushDeferredOnIdle() {
        sQueue.flushOnce();
    }

    static void scheduleFlushOnMainIdle() {
        try {
            Looper main = Looper.getMainLooper();
            if (main == null) {
                flushDeferredOnIdle();
                return;
            }
            main.getQueue().addIdleHandler(new MessageQueue.IdleHandler() {
                @Override
                public boolean queueIdle() {
                    flushDeferredOnIdle();
                    return false; // one-shot
                }
            });
        } catch (Throwable ignored) {
            flushDeferredOnIdle();
        }
    }

    static void install(final XC_LoadPackage.LoadPackageParam lpparam, final PerfConfig cfg) {
        if (sInstalled || lpparam == null || cfg == null || !cfg.optDeferStartup()) {
            return;
        }
        sInstalled = true;
        final String proc = lpparam.processName;
        final Set<String> deferProviders = cfg.deferProviders();
        final Set<String> deferLibs = cfg.deferLibs();

        if (!deferProviders.isEmpty()) {
            try {
                XposedHelpers.findAndHookMethod(ContentProvider.class, "onCreate", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(final MethodHookParam param) {
                        try {
                            final Object provider = param.thisObject;
                            if (provider == null) {
                                return;
                            }
                            final String clsName = provider.getClass().getName();
                            if (!StartupDeferPolicy.shouldDeferProvider(proc, clsName, deferProviders)) {
                                return;
                            }
                            param.setResult(Boolean.TRUE);
                            sQueue.enqueue(new Runnable() {
                                @Override
                                public void run() {
                                    try {
                                        XposedBridge.invokeOriginalMethod(param.method, provider, param.args);
                                        MainHook.log("PERF_DEFER flushed provider=" + clsName);
                                    } catch (Throwable t) {
                                        MainHook.log("PERF_DEFER provider err=" + t);
                                    }
                                }
                            });
                        } catch (Throwable ignored) {
                            // fail-open: let original onCreate run
                        }
                    }
                });
            } catch (Throwable ignored) {
            }
        }

        if (!deferLibs.isEmpty()) {
            try {
                XposedHelpers.findAndHookMethod(System.class, "loadLibrary", String.class, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(final MethodHookParam param) {
                        try {
                            if (param.args == null || param.args.length == 0) {
                                return;
                            }
                            final String libName = String.valueOf(param.args[0]);
                            if (!StartupDeferPolicy.shouldDeferLibrary(proc, libName, deferLibs)) {
                                return;
                            }
                            param.setResult(null);
                            sQueue.enqueue(new Runnable() {
                                @Override
                                public void run() {
                                    try {
                                        XposedBridge.invokeOriginalMethod(param.method, null, param.args);
                                        MainHook.log("PERF_DEFER flushed lib=" + libName);
                                    } catch (Throwable t) {
                                        MainHook.log("PERF_DEFER lib err=" + t);
                                    }
                                }
                            });
                        } catch (Throwable ignored) {
                            // fail-open: let original loadLibrary run
                        }
                    }
                });
            } catch (Throwable ignored) {
            }
        }
    }
}
