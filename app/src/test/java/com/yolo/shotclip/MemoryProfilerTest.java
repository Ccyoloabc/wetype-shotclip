package com.yolo.shotclip;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/**
 * Unit tests for MemoryProfiler.
 */
public class MemoryProfilerTest {

    @Test
    public void testFormatSnapshotLogFields() {
        String line = MemoryProfiler.formatSnapshotLog(
                ":hld", "window_hidden", 24576L, 65536L, 98304L);
        assertEquals(
                "PERF_MEM_SNAP proc=:hld event=window_hidden java_kb=24576 native_kb=65536 pss_kb=98304",
                line);
    }

    @Test
    public void testNegativeMetricsClampedToZero() {
        String line = MemoryProfiler.formatSnapshotLog(
                "main", "activity_stop", -100L, -1L, -50L);
        assertEquals(
                "PERF_MEM_SNAP proc=main event=activity_stop java_kb=0 native_kb=0 pss_kb=0",
                line);
    }
}
