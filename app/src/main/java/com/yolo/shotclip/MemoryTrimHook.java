package com.yolo.shotclip;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.os.SystemClock;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Event-driven memory trim hook triggered strictly on WxHldService.onWindowHidden
 * and main-process Activity.onStop (when active activity count drops to 0).
 * Zero timers, zero polling, fail-safe try/catch isolation.
 */
final class MemoryTrimHook {

    private static volatile boolean sInstalled = false;
    private static final AtomicLong sLastTrimElapsedMs = new AtomicLong(0L);
    private static final AtomicInteger sActiveActivities = new AtomicInteger(0);

    private MemoryTrimHook() {
    }

    static void install(final XC_LoadPackage.LoadPackageParam lpparam, final PerfConfig cfg) {
        if (sInstalled || lpparam == null || cfg == null || !cfg.optTrimMemory()) {
            return;
        }
        sInstalled = true;

        try {
            Class<?> imeCls = XposedHelpers.findClass(
                    "com.tencent.wetype.plugin.hld.WxHldService", lpparam.classLoader);
            XposedHelpers.findAndHookMethod(imeCls, "onWindowHidden", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Context ctx = param.thisObject instanceof Context
                            ? ((Context) param.thisObject).getApplicationContext()
                            : null;
                    maybeTrim("window_hidden", ctx);
                }
            });
        } catch (Throwable ignored) {
        }

        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onStart", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    sActiveActivities.incrementAndGet();
                }
            });
            XposedHelpers.findAndHookMethod(Activity.class, "onStop", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    int remaining = sActiveActivities.decrementAndGet();
                    if (remaining < 0) {
                        sActiveActivities.set(0);
                        remaining = 0;
                    }
                    Context ctx = param.thisObject instanceof Context
                            ? ((Context) param.thisObject).getApplicationContext()
                            : null;
                    if (remaining == 0) {
                        maybeTrim("activity_stop", ctx);
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static void maybeTrim(String event, Context appCtx) {
        try {
            long now = SystemClock.elapsedRealtime();
            long last = sLastTrimElapsedMs.get();
            int level = MemoryTrimPolicy.decideTrimLevel(
                    event, now, last, sActiveActivities.get(), false);
            if (level == 0) {
                return;
            }
            if (!sLastTrimElapsedMs.compareAndSet(last, now)) {
                return;
            }
            if (appCtx instanceof Application) {
                ((Application) appCtx).onTrimMemory(level);
            }
            if (MemoryTrimPolicy.shouldReleaseSqlite(level)) {
                SQLiteDatabase.releaseMemory();
            }
            MainHook.log("PERF_MEM_TRIM event=" + event + " level=" + level);
        } catch (Throwable ignored) {
        }
    }
}
