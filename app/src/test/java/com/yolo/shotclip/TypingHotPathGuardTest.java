package com.yolo.shotclip;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for TypingHotPathGuard.
 */
public class TypingHotPathGuardTest {

    @Test
    public void testDefersInsideQuietWindowAndResumesAfter() {
        assertTrue(TypingHotPathGuard.shouldDeferNonCriticalMainWork(1200L, 1000L, 250L));
        assertTrue(TypingHotPathGuard.shouldDeferNonCriticalMainWork(1249L, 1000L, 250L));
        assertFalse(TypingHotPathGuard.shouldDeferNonCriticalMainWork(1250L, 1000L, 250L));
        assertFalse(TypingHotPathGuard.shouldDeferNonCriticalMainWork(2000L, 1000L, 250L));
    }

    @Test
    public void testZeroLastKeyNeverDefers() {
        assertFalse(TypingHotPathGuard.shouldDeferNonCriticalMainWork(1200L, 0L, 250L));
        assertFalse(TypingHotPathGuard.shouldDeferNonCriticalMainWork(1200L, -10L, 250L));
        assertFalse(TypingHotPathGuard.shouldDeferNonCriticalMainWork(1200L, 1000L, 0L));
    }
}
