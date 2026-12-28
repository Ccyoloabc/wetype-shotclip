package com.yolo.shotclip;

import android.app.Activity;
import android.os.Debug;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Direction B event-driven dual-process memory snapshot probe.
 * Records snapshots strictly on lifecycle events (onWindowShown, onWindowHidden, Activity.onStop);
 * zero timers, zero polling.
 */
final class MemoryProfiler {

    private static volatile boolean sInstalled = false;

    private MemoryProfiler() {
    }

    static String formatSnapshotLog(
            String proc, String event, long javaUsedKb, long nativeAllocKb, long pssKb) {
        return "PERF_MEM_SNAP"
                + " proc=" + safeToken(proc)
                + " event=" + safeToken(event)
                + " java_kb=" + Math.max(0L, javaUsedKb)
                + " native_kb=" + Math.max(0L, nativeAllocKb)
                + " pss_kb=" + Math.max(0L, pssKb);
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

    private static void emitSnapshot(String procTag, String event) {
        try {
            Runtime rt = Runtime.getRuntime();
            long javaUsedKb = (rt.totalMemory() - rt.freeMemory()) / 1024L;
            long nativeAllocKb = Debug.getNativeHeapAllocatedSize() / 1024L;
            Debug.MemoryInfo mi = new Debug.MemoryInfo();
            Debug.getMemoryInfo(mi);
            long pssKb = mi.getTotalPss();
            MainHook.log(formatSnapshotLog(procTag, event, javaUsedKb, nativeAllocKb, pssKb));
        } catch (Throwable ignored) {
        }
    }

    static void install(final XC_LoadPackage.LoadPackageParam lpparam) {
        if (sInstalled || lpparam == null) {
            return;
        }
        sInstalled = true;
        final String procTag = shortProc(lpparam.processName);

        try {
            Class<?> imeCls = XposedHelpers.findClass(
                    "com.tencent.wetype.plugin.hld.WxHldService", lpparam.classLoader);
            XposedHelpers.findAndHookMethod(imeCls, "onWindowShown", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    emitSnapshot(procTag, "window_shown");
                }
            });
            XposedHelpers.findAndHookMethod(imeCls, "onWindowHidden", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    emitSnapshot(procTag, "window_hidden");
                }
            });
        } catch (Throwable ignored) {
        }

        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onStop", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    emitSnapshot(procTag, "activity_stop");
                }
            });
        } catch (Throwable ignored) {
        }
    }
}
