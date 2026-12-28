package com.yolo.shotclip;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for TypingLatencyProbe.
 */
public class TypingLatencyProbeTest {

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
}
