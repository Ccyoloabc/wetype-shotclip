package com.yolo.shotclip;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for PerfConfig (covers Review Focus #1).
 */
public class PerfConfigTest {

    @Test
    public void testDefaultsAllDisabled() {
        PerfConfig cfg = PerfConfig.defaults();
        assertNotNull(cfg);
        assertFalse(cfg.profileStartup());
        assertFalse(cfg.profileMemory());
        assertFalse(cfg.profileScreenshot());
        assertFalse(cfg.profileTyping());
        assertFalse(cfg.optFileObserver());
        assertFalse(cfg.optBinderObserver());
        assertFalse(cfg.optDeferStartup());
        assertFalse(cfg.optTrimMemory());
        assertTrue(cfg.deferProviders().isEmpty());
        assertTrue(cfg.deferLibs().isEmpty());
    }

    @Test
    public void testParseValidConfig() {
        String text = "\uFEFF# ShotClip perf config\n"
                + "profile_startup=true\n"
                + "profile_memory=1\n"
                + "profile_screenshot=true\n"
                + "profile_typing=false\n"
                + "opt_file_observer=true\n"
                + "opt_binder_observer=1\n"
                + "opt_defer_startup=true\n"
                + "opt_trim_memory=true\n"
                + "defer_providers=com.example.InitA, com.example.InitB , \n"
                + "defer_libs=libfoo.so, libbar\n";
        PerfConfig cfg = PerfConfig.parseText(text);
        assertTrue(cfg.profileStartup());
        assertTrue(cfg.profileMemory());
        assertTrue(cfg.profileScreenshot());
        assertFalse(cfg.profileTyping());
        assertTrue(cfg.optFileObserver());
        assertTrue(cfg.optBinderObserver());
        assertTrue(cfg.optDeferStartup());
        assertTrue(cfg.optTrimMemory());
        assertEquals(2, cfg.deferProviders().size());
        assertTrue(cfg.deferProviders().contains("com.example.InitA"));
        assertTrue(cfg.deferProviders().contains("com.example.InitB"));
        assertEquals(2, cfg.deferLibs().size());
        assertTrue(cfg.deferLibs().contains("libfoo.so"));
        assertTrue(cfg.deferLibs().contains("libbar"));
    }

    @Test
    public void testParseMalformedOrOversizedFallsBackSafely() {
        PerfConfig nullCfg = PerfConfig.parseText(null);
        assertFalse(nullCfg.profileStartup());
        assertTrue(nullCfg.deferProviders().isEmpty());

        PerfConfig emptyCfg = PerfConfig.parseText("   \n# only comment\n");
        assertFalse(emptyCfg.profileMemory());
        assertFalse(emptyCfg.optTrimMemory());

        PerfConfig badBoolCfg = PerfConfig.parseText(
                "profile_startup=maybe\nopt_file_observer=yes\nprofile_screenshot=true\n");
        assertFalse(badBoolCfg.profileStartup());
        assertFalse(badBoolCfg.optFileObserver());
        assertTrue(badBoolCfg.profileScreenshot());

        StringBuilder huge = new StringBuilder(PerfConfig.MAX_CONFIG_BYTES + 128);
        huge.append("profile_startup=true\n");
        while (huge.length() <= PerfConfig.MAX_CONFIG_BYTES + 16) {
            huge.append("# padding line for oversized test\n");
        }
        PerfConfig hugeCfg = PerfConfig.parseText(huge.toString());
        assertFalse(hugeCfg.profileStartup());
        assertTrue(hugeCfg.deferProviders().isEmpty());
    }

    @Test
    public void testLoadOnceWithNullOrUnreadableContextReturnsDefaults() {
        PerfConfig cfg = PerfConfig.loadOnce(null);
        assertNotNull(cfg);
        assertFalse(cfg.profileStartup());
        assertFalse(cfg.profileMemory());
        assertFalse(cfg.profileScreenshot());
        assertFalse(cfg.profileTyping());
        assertFalse(cfg.optFileObserver());
        assertFalse(cfg.optBinderObserver());
        assertFalse(cfg.optDeferStartup());
        assertFalse(cfg.optTrimMemory());
        assertTrue(cfg.deferProviders().isEmpty());
        assertTrue(cfg.deferLibs().isEmpty());
    }
}
