package com.yolo.shotclip;

import android.app.Dialog;
import android.inputmethodservice.InputMethodService;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Direction D keypress-to-candidate typing latency probe.
 * Active ONLY when PerfConfig.profileTyping() is true; zero hot-path overhead when disabled.
 *
 * Arming strategy (why it triggers reliably on WeType custom keyboard views):
 * 1. Touch arming hooks the IME window top-level dispatch (Dialog.dispatchTouchEvent +
 *    the runtime SoftInputWindow subclass from InputMethodService.getWindow()) in
 *    beforeHookedMethod on both ACTION_DOWN and ACTION_UP. Unlike View.dispatchTouchEvent
 *    (which custom ViewGroups / keyboard Views override without calling super) and unlike
 *    afterHookedMethod (which runs AFTER synchronous setComposingText, causing timing
 *    inversion on single keystrokes), window-level beforeHookedMethod is guaranteed to run
 *    before any custom keyboard view processes the touch.
 * 2. Key-event arming hooks Dialog.dispatchKeyEvent and InputMethodService.onKeyDown in
 *    beforeHookedMethod so injected or hardware keystrokes also arm the probe.
 * 3. Completion hooks the runtime concrete InputConnection class returned by
 *    InputMethodService.getCurrentInputConnection() (e.g. com.android.internal.view.InputConnectionWrapper
 *    on Android 10 or android.inputmethodservice.RemoteInputConnection on Android 12+) for
 *    both setComposingText and commitText, rather than host-side BaseInputConnection (which
 *    never runs inside the :hld IME process).
 * 4. Uses a one-shot Choreographer.FrameCallback after compose/commit; zero polling, zero timers.
 */
final class TypingLatencyProbe {

    private static final double OPTIMIZE_THRESHOLD_MS = 200.0;
    static final long MAX_ARM_WINDOW_MS = 2000L;

    private static volatile boolean sInstalled = false;
    private static final AtomicLong sLastKeyEventMs = new AtomicLong(0L);
    private static final Set<Class<?>> sHookedInputConnectionClasses =
            Collections.newSetFromMap(new ConcurrentHashMap<Class<?>, Boolean>());
    private static final Set<Class<?>> sHookedWindowClasses =
            Collections.newSetFromMap(new ConcurrentHashMap<Class<?>, Boolean>());

    private TypingLatencyProbe() {
    }

    static long getLastKeyUpElapsedMs() {
        return sLastKeyEventMs.get();
    }

    static void resetForTest() {
        sLastKeyEventMs.set(0L);
        sHookedInputConnectionClasses.clear();
        sHookedWindowClasses.clear();
    }

    /**
     * Arm the probe on touch ACTION_DOWN or ACTION_UP (before the keyboard view handles it).
     * ACTION_CANCEL disarms; ACTION_MOVE is ignored.
     *
     * @return true if armed by this event
     */
    static boolean armOnTouchAction(int actionMasked, long elapsedMs) {
        if (elapsedMs <= 0L) {
            return false;
        }
        if (actionMasked == MotionEvent.ACTION_DOWN || actionMasked == MotionEvent.ACTION_UP) {
            sLastKeyEventMs.set(elapsedMs);
            return true;
        }
        if (actionMasked == MotionEvent.ACTION_CANCEL) {
            sLastKeyEventMs.set(0L);
        }
        return false;
    }

    /**
     * Arm the probe on hardware/injected key ACTION_DOWN or ACTION_UP.
     *
     * @return true if armed by this event
     */
    static boolean armOnKeyAction(int keyAction, long elapsedMs) {
        if (elapsedMs <= 0L) {
            return false;
        }
        if (keyAction == KeyEvent.ACTION_DOWN || keyAction == KeyEvent.ACTION_UP) {
            sLastKeyEventMs.set(elapsedMs);
            return true;
        }
        return false;
    }

    /**
     * Atomically consume the armed key timestamp if it falls within MAX_ARM_WINDOW_MS.
     * Returns 0L when not armed, out of order, or stale.
     */
    static long consumeArmedKeyElapsedMs(long composeMs) {
        long keyMs = sLastKeyEventMs.getAndSet(0L);
        if (keyMs <= 0L || composeMs < keyMs) {
            return 0L;
        }
        if (composeMs - keyMs > MAX_ARM_WINDOW_MS) {
            return 0L;
        }
        return keyMs;
    }

    static boolean registerClassIfNew(Set<Class<?>> registry, Class<?> cls) {
        if (registry == null || cls == null) {
            return false;
        }
        return registry.add(cls);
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

        // 1. Top-level IME window touch/key dispatch (runs BEFORE custom keyboard Views).
        hookWindowClass(Dialog.class);

        // 2. Discover runtime SoftInputWindow subclass and InputConnection proxy class via
        //    public InputMethodService entry points (works across Android 10-17 without
        //    hardcoding hidden or obfuscated class names).
        try {
            XposedHelpers.findAndHookMethod(
                    InputMethodService.class,
                    "getCurrentInputConnection",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Object ic = param.getResult();
                            if (ic instanceof InputConnection) {
                                ensureInputConnectionHooked(ic.getClass());
                            }
                        }
                    });
        } catch (Throwable ignored) {
        }

        try {
            XposedHelpers.findAndHookMethod(
                    InputMethodService.class,
                    "onStartInput",
                    EditorInfo.class,
                    boolean.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            inspectImeService(param.thisObject);
                        }
                    });
        } catch (Throwable ignored) {
        }

        try {
            XposedHelpers.findAndHookMethod(
                    InputMethodService.class,
                    "onStartInputView",
                    EditorInfo.class,
                    boolean.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            inspectImeService(param.thisObject);
                        }
                    });
        } catch (Throwable ignored) {
        }

        try {
            XposedHelpers.findAndHookMethod(
                    InputMethodService.class,
                    "onKeyDown",
                    int.class,
                    KeyEvent.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (param.args != null && param.args.length >= 2
                                    && param.args[1] instanceof KeyEvent) {
                                armOnKeyAction(
                                        ((KeyEvent) param.args[1]).getAction(),
                                        SystemClock.elapsedRealtime());
                            }
                        }
                    });
        } catch (Throwable ignored) {
        }
    }

    private static void inspectImeService(Object svcObj) {
        if (!(svcObj instanceof InputMethodService)) {
            return;
        }
        InputMethodService svc = (InputMethodService) svcObj;
        try {
            Dialog win = svc.getWindow();
            if (win != null) {
                hookWindowClass(win.getClass());
            }
        } catch (Throwable ignored) {
        }
        try {
            InputConnection ic = svc.getCurrentInputConnection();
            if (ic != null) {
                ensureInputConnectionHooked(ic.getClass());
            }
        } catch (Throwable ignored) {
        }
    }

    private static void hookWindowClass(final Class<?> winClass) {
        if (!registerClassIfNew(sHookedWindowClasses, winClass)) {
            return;
        }
        boolean hookedTouch = false;
        try {
            XposedHelpers.findAndHookMethod(
                    winClass, "dispatchTouchEvent", MotionEvent.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (param.args == null || param.args.length == 0) {
                                return;
                            }
                            Object evObj = param.args[0];
                            if (evObj instanceof MotionEvent) {
                                armOnTouchAction(
                                        ((MotionEvent) evObj).getActionMasked(),
                                        SystemClock.elapsedRealtime());
                            }
                        }
                    });
            hookedTouch = true;
        } catch (Throwable ignored) {
        }

        try {
            XposedHelpers.findAndHookMethod(
                    winClass, "dispatchKeyEvent", KeyEvent.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (param.args == null || param.args.length == 0) {
                                return;
                            }
                            Object evObj = param.args[0];
                            if (evObj instanceof KeyEvent) {
                                armOnKeyAction(
                                        ((KeyEvent) evObj).getAction(),
                                        SystemClock.elapsedRealtime());
                            }
                        }
                    });
        } catch (Throwable ignored) {
        }

        if (hookedTouch) {
            MainHook.log("PERF_TYPE_HOOK window=" + winClass.getName());
        }
    }

    private static void ensureInputConnectionHooked(final Class<?> icClass) {
        if (!registerClassIfNew(sHookedInputConnectionClasses, icClass)) {
            return;
        }
        final XC_MethodHook textHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                onInputTextCommittedOrComposed();
            }
        };
        int hooked = 0;
        try {
            hooked += XposedBridge.hookAllMethods(icClass, "setComposingText", textHook).size();
        } catch (Throwable ignored) {
        }
        try {
            hooked += XposedBridge.hookAllMethods(icClass, "commitText", textHook).size();
        } catch (Throwable ignored) {
        }
        if (hooked > 0) {
            MainHook.log("PERF_TYPE_HOOK ic=" + icClass.getName() + " methods=" + hooked);
        }
    }

    private static void onInputTextCommittedOrComposed() {
        final long composeMs = SystemClock.elapsedRealtime();
        final long keyMs = consumeArmedKeyElapsedMs(composeMs);
        if (keyMs <= 0L) {
            return;
        }
        try {
            Choreographer.getInstance().postFrameCallback(new Choreographer.FrameCallback() {
                @Override
                public void doFrame(long frameTimeNanos) {
                    long frameDone = SystemClock.elapsedRealtime();
                    String line = recordSample(keyMs, composeMs, frameDone);
                    if (line != null) {
                        MainHook.log(line);
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }
}
