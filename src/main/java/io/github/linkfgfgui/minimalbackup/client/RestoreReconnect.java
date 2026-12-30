package io.github.linkfgfgui.minimalbackup.client;

import io.github.linkfgfgui.minimalbackup.engine.Log;
import io.github.linkfgfgui.minimalbackup.engine.VaultPaths;
import io.github.linkfgfgui.minimalbackup.server.BackupRuntime;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;

/**
 * Singleplayer / LAN-host local world reload after a restore.
 *
 * <p>Dedicated servers rely strictly on external restart via {@code restore.marker} and never use
 * client auto-reconnect. In singleplayer (and for a LAN host), the integrated server stops cleanly
 * after arming {@code restore.marker}, and once the old integrated server and connection have
 * finished shutting down, this class reopens the same local world via {@link #worldOpener}.
 */
public final class RestoreReconnect {
    /** Installed by the loader client: reopen a world id (singleplayer). */
    public static volatile Consumer<String> worldOpener;

    /** Short delay (in client ticks) after shutdown before reopening the local world. */
    private static final int RELOAD_DELAY = 10;

    private static volatile boolean armed;
    private static volatile String worldId = "";
    private static volatile int countdown = -1;
    private static String lastWorld;

    private RestoreReconnect() {
    }

    /** Called in-JVM by the integrated server right before halting for a local restore. */
    public static void arm(String slot) {
        BackupRuntime runtime = BackupRuntime.get();
        String id = runtime == null ? "" : runtime.worldKey();
        if (!isValidWorldId(id)) {
            Log.LOGGER.warn("local restore reload: no world id, cannot reopen world automatically");
            return;
        }
        worldId = id;
        countdown = RELOAD_DELAY;
        armed = true;
        Log.LOGGER.info("local restore reload armed for {}: will reopen world {}", slot, id);
    }

    public static boolean isArmed() {
        return armed;
    }

    public static void cancel() {
        disarm();
    }

    /** Called every client tick. */
    public static void tick() {
        Minecraft client = Minecraft.getInstance();
        IntegratedServer integrated = client.getSingleplayerServer();
        if (integrated != null) {
            BackupRuntime runtime = BackupRuntime.get();
            if (runtime != null && isValidWorldId(runtime.worldKey())) {
                lastWorld = runtime.worldKey();
            }
            if (!integrated.isShutdown()) {
                return;
            }
        }
        if (!armed && !armFromMarker()) {
            return;
        }
        if (client.getConnection() != null) {
            return;
        }
        if (countdown < 0) {
            countdown = RELOAD_DELAY;
        }
        if (countdown-- > 0) {
            return;
        }
        Consumer<String> opener = worldOpener;
        if (opener == null) {
            return;
        }
        String id = worldId;
        clearRejoinMarker();
        disarm();
        opener.accept(id);
    }

    /** Fallback trigger when restore.rejoin is present after an integrated server stop. */
    private static boolean armFromMarker() {
        BackupRuntime runtime = BackupRuntime.get();
        if (lastWorld == null || runtime == null || worldOpener == null) {
            return false;
        }
        Path marker = runtime.snapshotRoot().resolve(VaultPaths.REJOIN_MARKER_NAME);
        if (!Files.isRegularFile(marker)) {
            return false;
        }
        worldId = lastWorld;
        countdown = RELOAD_DELAY;
        armed = true;
        return true;
    }

    private static void clearRejoinMarker() {
        BackupRuntime runtime = BackupRuntime.get();
        if (runtime == null) {
            return;
        }
        try {
            Files.deleteIfExists(runtime.snapshotRoot().resolve(VaultPaths.REJOIN_MARKER_NAME));
        } catch (IOException e) {
            Log.LOGGER.warn("local restore reload: cannot delete rejoin marker: {}", e.toString());
        }
    }

    private static void disarm() {
        armed = false;
        worldId = "";
        countdown = -1;
    }

    private static boolean isValidWorldId(String id) {
        try {
            VaultPaths.requireWorldKey(id);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
