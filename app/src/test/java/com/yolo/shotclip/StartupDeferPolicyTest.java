package com.yolo.shotclip;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for StartupDeferPolicy (covers Review Focus #3).
 */
public class StartupDeferPolicyTest {

    @Test
    public void testProtectedCoreTargetsNeverDeferred() {
        Set<String> allowlist = new HashSet<String>(Arrays.asList(
                "com.tencent.wetype.plugin.hld.WxHldService",
                "com.example.VoiceInitProvider",
                "com.example.AsrProvider",
                "com.example.ClipboardSyncProvider",
                "libdict_engine.so",
                "libpinyin.so",
                "libaudio_core.so"
        ));
        assertFalse(StartupDeferPolicy.shouldDeferProvider(
                "com.tencent.wetype:hld", "com.tencent.wetype.plugin.hld.WxHldService", allowlist));
        assertFalse(StartupDeferPolicy.shouldDeferProvider(
                "com.tencent.wetype:hld", "com.example.VoiceInitProvider", allowlist));
        assertFalse(StartupDeferPolicy.shouldDeferProvider(
                "com.tencent.wetype:hld", "com.example.AsrProvider", allowlist));
        assertFalse(StartupDeferPolicy.shouldDeferProvider(
                "com.tencent.wetype:hld", "com.example.ClipboardSyncProvider", allowlist));
        assertFalse(StartupDeferPolicy.shouldDeferLibrary(
                "com.tencent.wetype:hld", "libdict_engine.so", allowlist));
        assertFalse(StartupDeferPolicy.shouldDeferLibrary(
                "com.tencent.wetype:hld", "libpinyin.so", allowlist));
        assertFalse(StartupDeferPolicy.shouldDeferLibrary(
                "com.tencent.wetype:hld", "libaudio_core.so", allowlist));
    }

    @Test
    public void testOnlyExplicitAllowlistInHldIsDeferred() {
        Set<String> allowlist = Collections.singleton("com.example.AnalyticsInitProvider");
        assertTrue(StartupDeferPolicy.shouldDeferProvider(
                "com.tencent.wetype:hld", "com.example.AnalyticsInitProvider", allowlist));
        assertFalse(StartupDeferPolicy.shouldDeferProvider(
                "com.tencent.wetype", "com.example.AnalyticsInitProvider", allowlist));
        assertFalse(StartupDeferPolicy.shouldDeferProvider(
                "com.tencent.wetype:hld", "com.example.OtherProvider", allowlist));
        assertFalse(StartupDeferPolicy.shouldDeferProvider(
                "com.tencent.wetype:hld", null, allowlist));
        assertFalse(StartupDeferPolicy.shouldDeferProvider(
                "com.tencent.wetype:hld", "com.example.AnalyticsInitProvider", Collections.<String>emptySet()));
    }

    @Test
    public void testFlushDeferredRunsExactlyOnce() {
        final AtomicInteger runs = new AtomicInteger(0);
        StartupDeferPolicy.DeferredQueue queue = new StartupDeferPolicy.DeferredQueue();
        queue.enqueue(new Runnable() {
            @Override
            public void run() {
                runs.incrementAndGet();
            }
        });
        queue.enqueue(new Runnable() {
            @Override
            public void run() {
                runs.incrementAndGet();
            }
        });
        queue.flushOnce();
        assertEquals(2, runs.get());
        queue.flushOnce();
        assertEquals(2, runs.get());
    }
}
