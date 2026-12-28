package com.yolo.shotclip;

import android.os.SystemClock;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;

import java.util.concurrent.atomic.AtomicLong;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Direction D keypress-to-candidate typing latency probe.
 * Active ONLY when PerfConfig.profileTyping() is true; zero hot-path overhead when disabled.
 * Uses a one-shot Choreographer.FrameCallback after setComposingText.
 */
final class TypingLatencyProbe {

    private static final double OPTIMIZE_THRESHOLD_MS = 200.0;
    private static volatile boolean sInstalled = false;
    private static final AtomicLong sLastKeyUpMs = new AtomicLong(0L);

    private TypingLatencyProbe() {
    }

    static long getLastKeyUpElapsedMs() {
        return sLastKeyUpMs.get();
    }

    static String recordSample(long keyUpMs, long composeMs, long frameDoneMs) {
        if (keyUpMs <= 0L || composeMs < keyUpMs || frameDoneMs < composeMs) {
            return null;
        }
        long composeDur = composeMs - keyUpMs;
        long renderDur = frameDoneMs - composeMs;
        long totalDur = frameDoneMs - keyUpMs;
        return "PERF_TYPE compose_ms=" + composeDur
                + " render_ms=" + renderDur
                + " total_ms=" + totalDur;
    }

    static boolean shouldOptimize(double redmiMedianMs, double mi14MedianMs) {
        return redmiMedianMs >= OPTIMIZE_THRESHOLD_MS || mi14MedianMs >= OPTIMIZE_THRESHOLD_MS;
    }

    static void install(final XC_LoadPackage.LoadPackageParam lpparam) {
        if (sInstalled || lpparam == null) {
            return;
        }
        sInstalled = true;

        try {
            XposedHelpers.findAndHookMethod(
                    View.class, "dispatchTouchEvent", MotionEvent.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (param.args == null || param.args.length == 0) {
                                return;
                            }
                            Object evObj = param.args[0];
                            if (evObj instanceof MotionEvent
                                    && ((MotionEvent) evObj).getActionMasked() == MotionEvent.ACTION_UP) {
                                sLastKeyUpMs.set(SystemClock.elapsedRealtime());
                            }
                        }
                    });
        } catch (Throwable ignored) {
        }

        try {
            XposedHelpers.findAndHookMethod(
                    BaseInputConnection.class,
                    "setComposingText",
                    CharSequence.class,
                    int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            final long keyUp = sLastKeyUpMs.getAndSet(0L);
                            if (keyUp <= 0L) {
                                return;
                            }
                            final long composeMs = SystemClock.elapsedRealtime();
                            try {
                                Choreographer.getInstance().postFrameCallback(new Choreographer.FrameCallback() {
                                    @Override
                                    public void doFrame(long frameTimeNanos) {
                                        long frameDone = SystemClock.elapsedRealtime();
                                        String line = recordSample(keyUp, composeMs, frameDone);
                                        if (line != null) {
                                            MainHook.log(line);
                                        }
                                    }
                                });
                            } catch (Throwable ignored) {
                            }
                        }
                    });
        } catch (Throwable ignored) {
        }
    }
}
