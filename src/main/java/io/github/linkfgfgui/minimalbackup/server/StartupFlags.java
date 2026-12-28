package io.github.linkfgfgui.minimalbackup.server;

/**
 * Startup-only dedicated server flags that cannot be reconstructed from a running server instance
 * without re-parsing the OS command line.
 */
public final class StartupFlags {
    private static volatile boolean safeModeCaptured;
    private static volatile boolean dedicatedSafeMode;

    private StartupFlags() {
    }

    /** Records {@code --safeMode} from the initial dedicated server boot; ignores restarts. */
    public static void recordDedicatedSafeMode(boolean safeMode) {
        if (!safeModeCaptured && !RestoreSwap.swapping) {
            dedicatedSafeMode = safeMode;
            safeModeCaptured = true;
        }
    }

    public static boolean safeModeCaptured() {
        return safeModeCaptured;
    }

    public static boolean dedicatedSafeMode() {
        return dedicatedSafeMode;
    }

    static void resetForTest() {
        safeModeCaptured = false;
        dedicatedSafeMode = false;
    }
}
