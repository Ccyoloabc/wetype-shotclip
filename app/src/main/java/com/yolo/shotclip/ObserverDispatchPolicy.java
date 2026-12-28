package com.yolo.shotclip;

/**
 * Policy for ContentObserver thread dispatch and owning process selection.
 */
final class ObserverDispatchPolicy {

    private static final String TARGET_PKG = "com.tencent.wetype";
    private static final String HLD_PROC = "com.tencent.wetype:hld";

    private ObserverDispatchPolicy() {
    }

    static boolean useDirectBinderDispatch(PerfConfig cfg) {
        return cfg != null && cfg.optBinderObserver();
    }

    static boolean shouldRegisterInProcess(String processName, boolean mainProcessPreferred) {
        if (processName == null || processName.isEmpty()) {
            return false;
        }
        if (mainProcessPreferred) {
            return TARGET_PKG.equals(processName);
        }
        return HLD_PROC.equals(processName);
    }
}
