package com.yolo.shotclip;

import android.view.KeyEvent;
import android.view.MotionEvent;

import org.junit.Before;
import org.junit.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for TypingLatencyProbe.
 */
public class TypingLatencyProbeTest {

    @Before
    public void setUp() {
        TypingLatencyProbe.resetForTest();
    }

    @Test
    public void testRecordSampleSplitsComposeAndRenderMs() {
        String line = TypingLatencyProbe.recordSample(1000L, 1028L, 1044L);
        assertEquals("PERF_TYPE compose_ms=28 render_ms=16 total_ms=44", line);
    }

    @Test
    public void testDecisionGateThreshold200Ms() {
        assertFalse(TypingLatencyProbe.shouldOptimize(199.9, 120.0));
        assertTrue(TypingLatencyProbe.shouldOptimize(200.0, 120.0));
        assertTrue(TypingLatencyProbe.shouldOptimize(85.0, 205.0));
    }

    @Test
    public void testOutOfOrderTimestampsIgnored() {
        assertNull(TypingLatencyProbe.recordSample(1000L, 999L, 1044L));
        assertNull(TypingLatencyProbe.recordSample(1000L, 1028L, 1020L));
        assertNull(TypingLatencyProbe.recordSample(0L, 100L, 200L));
    }

    @Test
    public void testSingleKeystrokeComposingOnActionDownProducesPerfType() {
        // Original timing-inversion scenario: setComposingText fires synchronously during
        // ACTION_DOWN (before ACTION_UP ever happens). Arming in beforeHookedMethod on
        // ACTION_DOWN must allow a single keystroke to emit PERF_TYPE.
        assertTrue(TypingLatencyProbe.armOnTouchAction(MotionEvent.ACTION_DOWN, 5000L));
        long keyMs = TypingLatencyProbe.consumeArmedKeyElapsedMs(5012L);
        assertEquals(5000L, keyMs);
        String line = TypingLatencyProbe.recordSample(keyMs, 5012L, 5028L);
        assertEquals("PERF_TYPE compose_ms=12 render_ms=16 total_ms=28", line);

        // Consumed once; a wrapped InputConnection delegation must not emit a duplicate sample.
        assertEquals(0L, TypingLatencyProbe.consumeArmedKeyElapsedMs(5013L));
    }

    @Test
    public void testSingleKeystrokeComposingOnActionUpRefreshesArmTimestamp() {
        // Standard soft-keyboard path: ACTION_DOWN arms, ACTION_MOVE is ignored,
        // ACTION_UP refreshes arm timestamp before keyboard processes release and calls
        // setComposingText/commitText synchronously.
        assertTrue(TypingLatencyProbe.armOnTouchAction(MotionEvent.ACTION_DOWN, 1000L));
        assertFalse(TypingLatencyProbe.armOnTouchAction(MotionEvent.ACTION_MOVE, 1040L));
        assertTrue(TypingLatencyProbe.armOnTouchAction(MotionEvent.ACTION_UP, 1060L));
        assertEquals(1060L, TypingLatencyProbe.getLastKeyUpElapsedMs());

        long keyMs = TypingLatencyProbe.consumeArmedKeyElapsedMs(1075L);
        assertEquals(1060L, keyMs);
        String line = TypingLatencyProbe.recordSample(keyMs, 1075L, 1091L);
        assertEquals("PERF_TYPE compose_ms=15 render_ms=16 total_ms=31", line);
    }

    @Test
    public void testActionCancelDisarmsProbe() {
        assertTrue(TypingLatencyProbe.armOnTouchAction(MotionEvent.ACTION_DOWN, 2000L));
        assertFalse(TypingLatencyProbe.armOnTouchAction(MotionEvent.ACTION_CANCEL, 2020L));
        assertEquals(0L, TypingLatencyProbe.getLastKeyUpElapsedMs());
        assertEquals(0L, TypingLatencyProbe.consumeArmedKeyElapsedMs(2030L));
    }

    @Test
    public void testKeyEventArmingSupportsInjectedAndHardwareKeys() {
        assertTrue(TypingLatencyProbe.armOnKeyAction(KeyEvent.ACTION_DOWN, 3000L));
        long keyMs = TypingLatencyProbe.consumeArmedKeyElapsedMs(3009L);
        assertEquals(3000L, keyMs);
        assertEquals(
                "PERF_TYPE compose_ms=9 render_ms=11 total_ms=20",
                TypingLatencyProbe.recordSample(keyMs, 3009L, 3020L));
    }

    @Test
    public void testStaleArmedTimestampBeyondWindowIsIgnored() {
        assertTrue(TypingLatencyProbe.armOnTouchAction(MotionEvent.ACTION_UP, 1000L));
        long staleComposeMs = 1000L + TypingLatencyProbe.MAX_ARM_WINDOW_MS + 1L;
        assertEquals(0L, TypingLatencyProbe.consumeArmedKeyElapsedMs(staleComposeMs));
    }

    @Test
    public void testDynamicClassRegistrationDeduplicates() {
        Set<Class<?>> registry = new HashSet<Class<?>>();
        assertTrue(TypingLatencyProbe.registerClassIfNew(registry, String.class));
        assertFalse(TypingLatencyProbe.registerClassIfNew(registry, String.class));
        assertFalse(TypingLatencyProbe.registerClassIfNew(registry, null));
    }
}
