package com.yolo.shotclip;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for StartupProfiler.
 */
public class StartupProfilerTest {

    @Test
    public void testFormatPhaseLogFormat() {
        String line = StartupProfiler.formatPhaseLog(
                ":hld", "provider", "com.example.InitProvider", 120L, 450L);
        assertEquals(
                "PERF_START proc=:hld phase=provider target=com.example.InitProvider offset_ms=120 dur_ms=450",
                line);
    }

    @Test
    public void testDisarmStopsSubsequentRecording() {
        StartupProfiler.resetForTest();
        assertTrue(StartupProfiler.isArmed());
        StartupProfiler.disarmAfterFirstDraw();
        assertFalse(StartupProfiler.isArmed());
        StartupProfiler.resetForTest();
    }

    @Test
    public void testMainThreadFilterSkipsBackgroundLoads() {
        assertTrue(StartupProfiler.shouldRecordThread(1L, 1L));
        assertFalse(StartupProfiler.shouldRecordThread(2L, 1L));
    }
}
