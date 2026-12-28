package io.github.linkfgfgui.minimalbackup.server;

import io.github.linkfgfgui.minimalbackup.MinimalBackup;
import io.github.linkfgfgui.minimalbackup.engine.Log;
import java.io.IOException;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.world.level.storage.LevelResource;

/**
 * Shared coordinator for dedicated server in-process restarts.
 *
 * <p>Validates {@link ServerRestartContext}, waits for the old thread and {@code session.lock},
 * manages {@link RestoreSwap} and replacement JVM shutdown hooks, and logs actual listening
 * endpoints. Loader-specific {@code *Restart} classes only implement {@link ServerLauncher}.
 */
public final class ServerRestartCoordinator {
    private static final long OLD_THREAD_TIMEOUT_MILLIS = 180_000L;
    private static final long WORLD_LOCK_TIMEOUT_MILLIS = 5_000L;

    private static final Object HOOK_LOCK = new Object();
    private static MinecraftServer activeHookServer;
    private static Thread activeShutdownHook;

    private static volatile ServerRestartContext pendingContext;
    private static volatile ServerLauncher pendingLauncher;
    private static volatile boolean supervising;

    @FunctionalInterface
    public interface ServerLauncher {
        MinecraftServer start(ServerRestartContext context) throws Exception;
    }

    private ServerRestartCoordinator() {
    }

    /** Pre-flight capture and validation safe to run before flushing or arming markers. */
    public static ServerRestartContext validateAndCapture(MinecraftServer server) throws IOException {
        if (!(server instanceof DedicatedServer dedicated)) {
            throw new IOException("in-process restart requires a dedicated server");
        }
        return ServerRestartContext.capture(dedicated, MinimalBackup.gameDir());
    }

    /** Supervisor-thread restart used by Fabric, 1.20.1 Forge, and 1.21.x NeoForge. */
    public static boolean scheduleSupervisor(MinecraftServer server,
            ServerRestartContext context, ServerLauncher launcher) {
        if (!(server instanceof DedicatedServer) || context == null || launcher == null
                || RestoreSwap.swapping) {
            return false;
        }
        Thread oldThread = server.getRunningThread();
        Thread supervisor = new Thread(() -> runSupervisor(context, oldThread, launcher),
                "minimalbackup restore supervisor");
        RestoreSwap.swapping = true;
        try {
            supervisor.start();
        } catch (RuntimeException | Error e) {
            RestoreSwap.swapping = false;
            throw e;
        }
        return true;
    }

    /**
     * Original-thread restart used by 26.3 NeoForge: FML joins the original server thread and
     * closes mod jars when it exits, so replacements run from {@link RestoreSwap#afterServerExit}.
     */
    public static boolean scheduleOriginalThread(MinecraftServer server,
            ServerRestartContext context, ServerLauncher launcher) {
        if (!(server instanceof DedicatedServer) || context == null || launcher == null
                || RestoreSwap.swapping) {
            return false;
        }
        pendingContext = context;
        pendingLauncher = launcher;
        RestoreSwap.swapping = true;
        RestoreSwap.afterServerExit = ServerRestartCoordinator::superviseOriginalThread;
        return true;
    }

    /** Called when any server reaches STARTED; clears swapping and logs actual bind info. */
    public static void onServerStarted(MinecraftServer server) {
        if (server instanceof DedicatedServer dedicated) {
            markStarted();
            ServerRestartContext.BoundEndpoint bound =
                    ServerRestartContext.inspectBoundEndpoint(dedicated);
            String host = bound.host().isEmpty() ? "*" : bound.host();
            Log.LOGGER.info("dedicated server ready: listening={}:{} world={} safeMode={} demo={} "
                            + "rconEnabled={} queryEnabled={}",
                    host, bound.port(), dedicated.getWorldPath(LevelResource.ROOT)
                            .toAbsolutePath().normalize(),
                    StartupFlags.dedicatedSafeMode(), dedicated.isDemo(),
                    dedicated.getProperties().enableRcon, dedicated.getProperties().enableQuery);
        }
    }

    /** Called when a server finishes stopping; detaches its replacement shutdown hook. */
    public static void onServerStopped(MinecraftServer server) {
        removeShutdownHookIfMatches(server);
    }

    private static void runSupervisor(ServerRestartContext context, Thread oldThread,
                                      ServerLauncher launcher) {
        try {
            oldThread.join(OLD_THREAD_TIMEOUT_MILLIS);
            if (oldThread.isAlive()) {
                RestoreSwap.logRestartFailure("wait-old-server-stop", context.levelId(),
                        "old server thread did not stop within timeout");
                RestoreSwap.swapping = false;
                RestoreHold.close();
                return;
            }
            context.validateBeforeStart();
            if (!RestoreSwap.waitForWorldLockRelease(context.actualWorldDir(),
                    WORLD_LOCK_TIMEOUT_MILLIS)) {
                RestoreSwap.logRestartFailure("wait-world-lock", context.levelId(),
                        "session.lock is still held");
                RestoreSwap.swapping = false;
                RestoreHold.close();
                return;
            }
            startAndWatch(context, launcher, false);
        } catch (Throwable t) {
            RestoreSwap.logRestartFailure("start-replacement-server", context.levelId(),
                    t.toString());
            RestoreSwap.swapping = false;
            RestoreHold.close();
        }
    }

    private static void superviseOriginalThread() {
        if (supervising) {
            return;
        }
        supervising = true;
        String activeWorld = "";
        try {
            while (pendingContext != null) {
                ServerRestartContext context = pendingContext;
                ServerLauncher launcher = pendingLauncher;
                activeWorld = context.levelId();
                pendingContext = null;
                pendingLauncher = null;
                context.validateBeforeStart();
                if (!RestoreSwap.waitForWorldLockRelease(context.actualWorldDir(),
                        WORLD_LOCK_TIMEOUT_MILLIS)) {
                    RestoreSwap.logRestartFailure("wait-world-lock", activeWorld,
                            "session.lock is still held");
                    RestoreHold.close();
                    break;
                }
                startAndWatch(context, launcher, true);
            }
        } catch (Throwable t) {
            RestoreSwap.logRestartFailure("start-replacement-server", activeWorld, t.toString());
            RestoreHold.close();
        } finally {
            RestoreSwap.swapping = false;
            RestoreSwap.afterServerExit = null;
            supervising = false;
        }
    }

    // Publish the attempt before spin(): STARTED may arrive before the launcher returns.
    static final class Startup {
    }

    private static volatile Startup starting;

    static synchronized Startup beginStartup() {
        starting = new Startup();
        return starting;
    }

    static synchronized void markStarted() {
        if (starting != null) {
            starting = null;
            RestoreSwap.swapping = false;
        }
    }

    static synchronized void finishStartup(Startup attempt, String levelId) {
        if (starting != attempt) {
            return;
        }
        starting = null;
        RestoreSwap.logRestartFailure("start-replacement-server", levelId,
                "replacement exited before SERVER_STARTED");
        RestoreHold.close();
        RestoreSwap.swapping = false;
    }

    private static void startAndWatch(ServerRestartContext context, ServerLauncher launcher,
                                      boolean joinUntilExit) {
        Startup attempt = beginStartup();
        MinecraftServer replacement = null;
        boolean interrupted = false;
        try {
            replacement = launcher.start(context);
            Thread thread = replacement.getRunningThread();
            if (!installShutdownHook(replacement)) {
                replacement.halt(true);
                return;
            }
            // Only FML needs the original thread to stay alive beyond STARTED. Other
            // supervisors stop watching once startup completes, without a client timeout.
            while (thread.isAlive() && (joinUntilExit || starting == attempt)) {
                try {
                    thread.join(joinUntilExit ? 0L : 250L);
                } catch (InterruptedException e) {
                    interrupted = true;
                    replacement.halt(false);
                }
            }
        } catch (Throwable t) {
            Log.LOGGER.error("restore launcher failed for {}: {}", context.levelId(), t.toString());
            if (replacement != null) {
                replacement.halt(true);
            }
        } finally {
            if (replacement != null && !replacement.getRunningThread().isAlive()) {
                removeShutdownHookIfMatches(replacement);
            }
            finishStartup(attempt, context.levelId());
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static boolean installShutdownHook(MinecraftServer replacement) {
        synchronized (HOOK_LOCK) {
            if (!replacement.getRunningThread().isAlive()) {
                // A fast failure may already have delivered STOPPED.
                return true;
            }
            if (activeShutdownHook != null) {
                try {
                    Runtime.getRuntime().removeShutdownHook(activeShutdownHook);
                } catch (IllegalStateException shuttingDown) {
                    return false;
                } catch (RuntimeException ignored) {
                    // Best effort cleanup of stale hook.
                }
                activeShutdownHook = null;
                activeHookServer = null;
            }
            Thread hook = new Thread(() -> replacement.halt(true), "minimalbackup restore shutdown");
            try {
                Runtime.getRuntime().addShutdownHook(hook);
            } catch (IllegalStateException shuttingDown) {
                return false;
            }
            activeHookServer = replacement;
            activeShutdownHook = hook;
            return true;
        }
    }

    private static void removeShutdownHookIfMatches(MinecraftServer server) {
        if (server == null) {
            return;
        }
        synchronized (HOOK_LOCK) {
            if (activeHookServer != server || activeShutdownHook == null) {
                return;
            }
            Thread hook = activeShutdownHook;
            activeShutdownHook = null;
            activeHookServer = null;
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException | IllegalArgumentException ignored) {
                // JVM is already shutting down or hook was already removed.
            }
        }
    }
}
