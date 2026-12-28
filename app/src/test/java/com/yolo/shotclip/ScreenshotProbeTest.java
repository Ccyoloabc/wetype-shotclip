package com.yolo.shotclip;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for ScreenshotProbe.
 */
public class ScreenshotProbeTest {

    @Test
    public void testFormatStageLogComputesExactAges() {
        String log = ScreenshotProbe.formatStageLog(
                "inotify",
                1234L,
                1700000010000L,
                "Screenshot_2026-12-28.jpg",
                1700000003500L,
                1700000000L,
                1700000003L,
                "FileObserver");
        assertTrue(log.contains("PERF_SHOT_STAGE "));
        assertTrue(log.contains("stage=inotify"));
        assertTrue(log.contains("elapsed_ms=1234"));
        assertTrue(log.contains("wall_ms=1700000010000"));
        assertTrue(log.contains("name=Screenshot_2026-12-28.jpg"));
        assertTrue(log.contains("file_mtime_age_ms=6500"));
        assertTrue(log.contains("date_added_age_ms=10000"));
        assertTrue(log.contains("date_mod_age_ms=7000"));
        assertTrue(log.contains("thread=FileObserver"));
    }

    @Test
    public void testFormatStageLogHandlesMissingTimestamps() {
        String log = ScreenshotProbe.formatStageLog(
                "pending",
                500L,
                1700000010000L,
                "Screenshot_1.png",
                0L,
                0L,
                -1L,
                "main");
        assertTrue(log.contains("file_mtime_age_ms=-1"));
        assertTrue(log.contains("date_added_age_ms=-1"));
        assertTrue(log.contains("date_mod_age_ms=-1"));
    }

    @Test
    public void testFilterIgnoresPendingTempFiles() {
        assertFalse(ScreenshotProbe.isFinalScreenshotFilename(".pending-17000-Screenshot_1.jpg"));
        assertFalse(ScreenshotProbe.isFinalScreenshotFilename(".trashed-17000-Screenshot_1.jpg"));
        assertFalse(ScreenshotProbe.isFinalScreenshotFilename("IMG_20261228.jpg"));
        assertTrue(ScreenshotProbe.isFinalScreenshotFilename("Screenshot_2026-12-28.jpg"));
        assertTrue(ScreenshotProbe.isFinalScreenshotFilename("Screenshot_2026-12-28.png"));
        assertTrue(ScreenshotProbe.isFinalScreenshotFilename("Screenshot_2026-12-28.webp"));
    }
}
