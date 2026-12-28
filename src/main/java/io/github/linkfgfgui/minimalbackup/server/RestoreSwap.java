package io.github.linkfgfgui.minimalbackup.server;

import io.github.linkfgfgui.minimalbackup.engine.Log;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Shared restore-swap coordination state. {@link #swapping} keeps {@code Util.shutdownExecutors()}
 * alive while a replacement instance is booting, {@link #tryBeginRestore()} guards against
 * concurrent restore transactions, and {@link #waitForWorldLockRelease(Path, long)} ensures the
 * old server has released {@code session.lock} before a replacement opens the world.
 */
public final class RestoreSwap {
    private static final AtomicBoolean RESTORE_TX = new AtomicBoolean();
    private static final long LOCK_POLL_MILLIS = 50L;

    public static volatile boolean swapping;

    public static volatile Runnable afterServerExit;

    private RestoreSwap() {
    }

    public static boolean tryBeginRestore() {
        return RESTORE_TX.compareAndSet(false, true);
    }

    public static void endRestore() {
        RESTORE_TX.set(false);
    }

    /**
     * Waits until {@code <worldDir>/session.lock} can be locked exclusively (or does not exist).
     * Returns {@code false} if the lock is still held past {@code timeoutMillis} or interrupted.
     */
    public static boolean waitForWorldLockRelease(Path worldDir, long timeoutMillis) {
        if (worldDir == null) {
            return true;
        }
        Path lockFile = worldDir.resolve("session.lock");
        long deadline = System.nanoTime() + Math.max(0L, timeoutMillis) * 1_000_000L;
        while (true) {
            if (!Files.exists(lockFile)) {
                return true;
            }
            try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.WRITE);
                 FileLock lock = channel.tryLock()) {
                if (lock != null) {
                    return true;
                }
            } catch (OverlappingFileLockException | IOException ignored) {
                // Old instance still owns the lock (or is closing it).
            }
            if (System.nanoTime() >= deadline) {
                return false;
            }
            try {
                Thread.sleep(LOCK_POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    /** Logs a structured restart failure while keeping {@code restore.marker} intact on disk. */
    public static void logRestartFailure(String stage, String worldKey, String detail) {
        Log.LOGGER.error("restore restart failed at stage={} world={}: {}. "
                + "restore.marker is preserved on disk; restart the server process manually to "
                + "finish loading the armed snapshot, or delete restore.marker to cancel.",
                stage, worldKey, detail);
    }
}
