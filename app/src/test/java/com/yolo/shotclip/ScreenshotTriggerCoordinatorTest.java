package com.yolo.shotclip;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for ScreenshotTriggerCoordinator (covers Review Focus #2).
 */
public class ScreenshotTriggerCoordinatorTest {

    @Test
    public void testDualSourceSameFileClaimsOnce() {
        ScreenshotTriggerCoordinator coord = new ScreenshotTriggerCoordinator();
        assertTrue(coord.tryClaim("Screenshot_1.jpg", 210195L, 1000L));
        assertFalse(coord.tryClaim("Screenshot_1.jpg", 210195L, 1050L));
    }

    @Test
    public void testBurstDistinctScreenshotsAllClaimed() {
        ScreenshotTriggerCoordinator coord = new ScreenshotTriggerCoordinator();
        assertTrue(coord.tryClaim("Screenshot_1.jpg", 200000L, 1000L));
        assertTrue(coord.tryClaim("Screenshot_2.jpg", 200000L, 1200L));
        assertTrue(coord.tryClaim("Screenshot_3.jpg", 210000L, 1500L));
    }

    @Test
    public void testReleaseClaimAllowsContentObserverFallback() {
        ScreenshotTriggerCoordinator coord = new ScreenshotTriggerCoordinator();
        assertTrue(coord.tryClaim("Screenshot_fallback.jpg", 123456L, 2000L));
        assertFalse(coord.tryClaim("Screenshot_fallback.jpg", 123456L, 2010L));
        coord.releaseClaim("Screenshot_fallback.jpg", 123456L);
        assertTrue(coord.tryClaim("Screenshot_fallback.jpg", 123456L, 2020L));
    }

    @Test
    public void testIgnoresPendingAndZeroSizeFiles() {
        assertFalse(ScreenshotTriggerCoordinator.shouldAcceptFile(".pending-123-Screenshot_1.jpg", 210195L));
        assertFalse(ScreenshotTriggerCoordinator.shouldAcceptFile(".trashed-123-Screenshot_1.jpg", 210195L));
        assertFalse(ScreenshotTriggerCoordinator.shouldAcceptFile("Screenshot_1.jpg", 0L));
        assertFalse(ScreenshotTriggerCoordinator.shouldAcceptFile("Screenshot_1.jpg", -1L));
        assertFalse(ScreenshotTriggerCoordinator.shouldAcceptFile("DCIM_photo.jpg", 210195L));
        assertTrue(ScreenshotTriggerCoordinator.shouldAcceptFile("Screenshot_2026-12-28.jpg", 210195L));
    }
}
