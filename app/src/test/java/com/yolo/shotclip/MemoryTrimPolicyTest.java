package com.yolo.shotclip;

import android.content.ComponentCallbacks2;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for MemoryTrimPolicy (covers Review Focus #4).
 */
public class MemoryTrimPolicyTest {

    @Test
    public void testRapidWindowHideRespectsCooldownWithoutTimers() {
        long first = 10_000L;
        assertEquals(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN,
                MemoryTrimPolicy.decideTrimLevel("window_hidden", first, 0L, 0, false));
        // 500ms intervals inside 3000ms cooldown
        assertEquals(0, MemoryTrimPolicy.decideTrimLevel("window_hidden", first + 500L, first, 0, false));
        assertEquals(0, MemoryTrimPolicy.decideTrimLevel("window_hidden", first + 1000L, first, 0, false));
        assertEquals(0, MemoryTrimPolicy.decideTrimLevel("window_hidden", first + 1500L, first, 0, false));
        assertEquals(0, MemoryTrimPolicy.decideTrimLevel("window_hidden", first + 2500L, first, 0, false));
        // After 3000ms cooldown expires
        assertEquals(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN,
                MemoryTrimPolicy.decideTrimLevel("window_hidden", first + 3000L, first, 0, false));
    }

    @Test
    public void testMainProcessTrimsOnlyWhenZeroActiveActivities() {
        assertEquals(0, MemoryTrimPolicy.decideTrimLevel("activity_stop", 10_000L, 0L, 1, false));
        assertEquals(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN,
                MemoryTrimPolicy.decideTrimLevel("activity_stop", 10_000L, 0L, 0, false));
    }

    @Test
    public void testUnknownEventReturnsZero() {
        assertEquals(0, MemoryTrimPolicy.decideTrimLevel("unknown_event", 10_000L, 0L, 0, false));
        assertEquals(0, MemoryTrimPolicy.decideTrimLevel(null, 10_000L, 0L, 0, false));
        assertFalse(MemoryTrimPolicy.shouldReleaseSqlite(0));
        assertTrue(MemoryTrimPolicy.shouldReleaseSqlite(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN));
    }
}
