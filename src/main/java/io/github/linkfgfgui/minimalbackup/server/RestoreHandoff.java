package io.github.linkfgfgui.minimalbackup.server;

import io.github.linkfgfgui.minimalbackup.engine.Log;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/**
 * Platform hook for the restore restart.
 *
 * <p>Loaders with networking install a handoff that checks channel negotiation
 * ({@link Handoff#supportsHold}) and sends {@code RestoreSignalPayload}
 * ({@link Handoff#sendSignal}). Loaders that can also replace the server instance install
 * {@link #restarter}; the others keep the old stop-and-reconnect behaviour.
 */
public final class RestoreHandoff {
    public static final String RECONNECT_KEY = "minimalbackup.restore.reconnect";
    public static final String RECONNECT_FALLBACK =
            "Minimal Backup: restoring a snapshot; please reconnect shortly.";

    /** Installed by a loader to inspect negotiated capability and send the hold signal. */
    public interface Handoff {
        /** Side-effect-free check that the connection can receive both Signal and Ready. */
        boolean supportsHold(MinecraftServer server, ServerPlayer player);

        /** Sends the hold signal; returns false if the client cannot receive it. */
        boolean sendSignal(MinecraftServer server, ServerPlayer player, String slot);
    }

    /** Installed by a loader that can start a new server instance in the same process. */
    public interface Restarter {
        boolean restart(MinecraftServer server, ServerRestartContext context);
    }

    public static volatile Handoff handoff;
    public static volatile Restarter restarter;

    private RestoreHandoff() {
    }

    public static Component reconnectMessage() {
        return Component.translatableWithFallback(RECONNECT_KEY, RECONNECT_FALLBACK);
    }

    public static boolean supportsHold(MinecraftServer server, ServerPlayer player) {
        Handoff current = handoff;
        if (current == null || player == null || player.connection == null) {
            return false;
        }
        try {
            return current.supportsHold(server, player);
        } catch (RuntimeException e) {
            Log.LOGGER.warn("restore handoff: capability check failed for {}: {}",
                    playerName(player), e.toString());
            return false;
        }
    }

    public static boolean sendSignal(MinecraftServer server, ServerPlayer player, String slot) {
        Handoff current = handoff;
        if (current == null || player == null || player.connection == null) {
            return false;
        }
        try {
            return current.sendSignal(server, player, slot);
        } catch (RuntimeException e) {
            Log.LOGGER.warn("restore handoff: cannot send signal to {}: {}",
                    playerName(player), e.toString());
            return false;
        }
    }

    public static boolean hasRestarter() {
        return restarter != null;
    }

    public static boolean restart(MinecraftServer server, ServerRestartContext context) {
        Restarter current = restarter;
        return current != null && context != null && current.restart(server, context);
    }

    private static String playerName(ServerPlayer player) {
        try {
            return player.getName().getString();
        } catch (RuntimeException e) {
            return "<unknown>";
        }
    }
}
