package com.yolo.shotclip;

import android.app.Application;
import android.content.ContentProvider;
import android.content.Context;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewTreeObserver;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Direction A phased cold-start profiler.
 * Hooks strictly public Android framework lifecycle points plus WxHldService,
 * never guessing obfuscated internal class names. Automatically disarms on first pre-draw.
 */
final class StartupProfiler {

    private static volatile boolean sArmed = true;
    private static volatile long sBaseElapsedMs = 0L;
    private static volatile boolean sInstalled = false;

    private StartupProfiler() {
    }

    static boolean isArmed() {
        return sArmed;
    }

    static void disarmAfterFirstDraw() {
        sArmed = false;
    }

    static void resetForTest() {
        sArmed = true;
        sBaseElapsedMs = 0L;
    }

    static boolean shouldRecordThread(long currentThreadId, long mainThreadId) {
        return currentThreadId == mainThreadId;
    }

    static String formatPhaseLog(
            String proc, String phase, String target, long startOffsetMs, long durMs) {
        return "PERF_START"
                + " proc=" + safeToken(proc)
                + " phase=" + safeToken(phase)
                + " target=" + safeToken(target)
                + " offset_ms=" + Math.max(0L, startOffsetMs)
                + " dur_ms=" + Math.max(0L, durMs);
    }

    private static String safeToken(String s) {
        if (s == null || s.isEmpty()) {
            return "none";
        }
        return s.replace(' ', '_');
    }

    private static String shortProc(String procName) {
        if (procName == null || procName.isEmpty()) {
            return "unknown";
        }
        int colon = procName.indexOf(':');
        return colon >= 0 ? procName.substring(colon) : "main";
    }

    static void install(final XC_LoadPackage.LoadPackageParam lpparam) {
        if (sInstalled || lpparam == null) {
            return;
        }
        sInstalled = true;
        sArmed = true;
        sBaseElapsedMs = SystemClock.elapsedRealtime();
        final String procTag = shortProc(lpparam.processName);
        MainHook.log(formatPhaseLog(procTag, "loadPkg", lpparam.packageName, 0L, 0L));

        hookTimed(procTag, "attachBaseContext", Application.class, "attachBaseContext", Context.class);
        hookTimed(procTag, "provider", ContentProvider.class, "onCreate");
        hookTimed(procTag, "appOnCreate", Application.class, "onCreate");
        hookLibraryLoad(procTag);
        hookServicePhases(procTag, lpparam.classLoader);
    }

    private static void hookTimed(
            final String procTag,
            final String phase,
            Class<?> cls,
            String method,
            Object... paramTypes) {
        try {
            Object[] args = new Object[paramTypes.length + 1];
            System.arraycopy(paramTypes, 0, args, 0, paramTypes.length);
            args[paramTypes.length] = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!sArmed) {
                        return;
                    }
                    param.setObjectExtra("sc_t0", SystemClock.elapsedRealtime());
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!sArmed) {
                        return;
                    }
                    Object t0Obj = param.getObjectExtra("sc_t0");
                    if (!(t0Obj instanceof Long)) {
                        return;
                    }
                    long t0 = (Long) t0Obj;
                    long now = SystemClock.elapsedRealtime();
                    String target = param.thisObject != null
                            ? param.thisObject.getClass().getName()
                            : "static";
                    MainHook.log(formatPhaseLog(procTag, phase, target, t0 - sBaseElapsedMs, now - t0));
                }
            };
            XposedHelpers.findAndHookMethod(cls, method, args);
        } catch (Throwable ignored) {
        }
    }

    private static void hookLibraryLoad(final String procTag) {
        try {
            XposedHelpers.findAndHookMethod(System.class, "loadLibrary", String.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!sArmed || !isMainThread()) {
                        return;
                    }
                    param.setObjectExtra("sc_t0", SystemClock.elapsedRealtime());
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!sArmed || !isMainThread()) {
                        return;
                    }
                    Object t0Obj = param.getObjectExtra("sc_t0");
                    if (!(t0Obj instanceof Long)) {
                        return;
                    }
                    long t0 = (Long) t0Obj;
                    long now = SystemClock.elapsedRealtime();
                    String lib = param.args != null && param.args.length > 0
                            ? String.valueOf(param.args[0])
                            : "unknown";
                    MainHook.log(formatPhaseLog(procTag, "loadLib", lib, t0 - sBaseElapsedMs, now - t0));
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static void hookServicePhases(final String procTag, ClassLoader cl) {
        final String imeClass = "com.tencent.wetype.plugin.hld.WxHldService";
        try {
            Class<?> cls = XposedHelpers.findClass(imeClass, cl);
            hookTimed(procTag, "serviceOnCreate", cls, "onCreate");
            hookTimed(procTag, "createInputView", cls, "onCreateInputView");
            XposedHelpers.findAndHookMethod(cls, "onCreateInputView", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!sArmed || !(param.getResult() instanceof View)) {
                        return;
                    }
                    final View v = (View) param.getResult();
                    final ViewTreeObserver vto = v.getViewTreeObserver();
                    if (vto == null || !vto.isAlive()) {
                        return;
                    }
                    vto.addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
                        @Override
                        public boolean onPreDraw() {
                            try {
                                ViewTreeObserver cur = v.getViewTreeObserver();
                                if (cur != null && cur.isAlive()) {
                                    cur.removeOnPreDrawListener(this);
                                }
                            } catch (Throwable ignored) {
                            }
                            if (sArmed) {
                                long now = SystemClock.elapsedRealtime();
                                MainHook.log(formatPhaseLog(
                                        procTag, "firstPreDraw", imeClass, now - sBaseElapsedMs, 0L));
                                disarmAfterFirstDraw();
                            }
                            return true;
                        }
                    });
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static boolean isMainThread() {
        try {
            Looper main = Looper.getMainLooper();
            return main != null && shouldRecordThread(
                    Thread.currentThread().getId(), main.getThread().getId());
        } catch (Throwable ignored) {
            return false;
        }
    }
}
