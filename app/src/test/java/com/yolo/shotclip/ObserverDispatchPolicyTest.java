package com.yolo.shotclip;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for ObserverDispatchPolicy.
 */
public class ObserverDispatchPolicyTest {

    @Test
    public void testDefaultRegistersOnlyInHld() {
        assertTrue(ObserverDispatchPolicy.shouldRegisterInProcess("com.tencent.wetype:hld", false));
        assertFalse(ObserverDispatchPolicy.shouldRegisterInProcess("com.tencent.wetype", false));
        assertFalse(ObserverDispatchPolicy.shouldRegisterInProcess(null, false));
    }

    @Test
    public void testMainProcessFallbackNeverDoubleRegisters() {
        assertTrue(ObserverDispatchPolicy.shouldRegisterInProcess("com.tencent.wetype", true));
        assertFalse(ObserverDispatchPolicy.shouldRegisterInProcess("com.tencent.wetype:hld", true));
    }

    @Test
    public void testBinderDispatchControlledByConfig() {
        assertFalse(ObserverDispatchPolicy.useDirectBinderDispatch(null));
        assertFalse(ObserverDispatchPolicy.useDirectBinderDispatch(PerfConfig.defaults()));
        assertTrue(ObserverDispatchPolicy.useDirectBinderDispatch(
                PerfConfig.parseText("opt_binder_observer=true\n")));
    }
}
