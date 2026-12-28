package io.github.linkfgfgui.minimalbackup.server;

import io.github.linkfgfgui.minimalbackup.engine.Log;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerGamePacketListener;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/**
 * Keeps the player connections alive while the server instance is replaced.
 *
 * <p>Before the old server stops, the players are taken off the player list (saved, not
 * disconnected), each connection's packet listener is replaced with a discard handler, and a
 * heartbeat is written to every connection so the client's read timeout never fires. On a
 * dedicated server {@link #ready()} sends the "come back" packet once the replacement instance
 * has loaded the snapshot. Single player uses the same hold across the integrated server stop;
 * the client then closes its end quietly and reopens the world, so {@link #release()} is used
 * instead of {@link #ready()}.
 *
 * <p>Each hold call creates a separate {@link HoldBatch} identified by a monotonic session id so
 * delayed closes from an earlier round can never tear down connections held by a newer round.
 * Failures on one connection are isolated to that connection.
 */
public final class RestoreHold {
    private static final Log.Logger LOG = Log.LOGGER;
    /** Keep-alive interval; the client's read timeout is 30 seconds. */
    private static final long HEARTBEAT_SECONDS = 8L;
    private static final long CLOSE_DELAY_MILLIS = 1500L;

    public static volatile Function<ServerPlayer, Connection> connectionGetter;
    public static volatile BiConsumer<Connection, PacketListener> listenerSetter;
    public static volatile Consumer<Connection> heartbeatSender;
    public static volatile Consumer<Connection> readySender;
    /** Loaders whose transport is player-based (Forge SimpleChannel) send the ready packet here. */
    public static volatile BiConsumer<ServerPlayer, String> readyPlayerSender;

    private static final AtomicLong NEXT_SESSION = new AtomicLong();
    private static final Object STATE_LOCK = new Object();
    private static volatile HoldBatch currentBatch;

    /** Abstraction over one held connection so fault-isolation tests can inject fakes. */
    interface HoldTarget {
        String label();

        boolean isConnected();

        void takeOver();

        void sendHeartbeat();

        void sendReady(String slot);

        void disconnect(Component reason);
    }

    private static final class HoldBatch {
        final long sessionId;
        final String slot;
        final CopyOnWriteArrayList<HoldTarget> targets;
        final long closeDelayMillis;
        volatile ScheduledExecutorService heartbeat;
        final AtomicBoolean readySent = new AtomicBoolean();
        final AtomicBoolean closed = new AtomicBoolean();

        HoldBatch(long sessionId, String slot, CopyOnWriteArrayList<HoldTarget> targets,
                  long closeDelayMillis) {
            this.sessionId = sessionId;
            this.slot = slot;
            this.targets = targets;
            this.closeDelayMillis = closeDelayMillis;
        }
    }

    private RestoreHold() {
    }

    public static boolean holding() {
        HoldBatch batch = currentBatch;
        return batch != null && !batch.closed.get() && !batch.readySent.get();
    }

    public static String slot() {
        HoldBatch batch = currentBatch;
        return batch == null ? "" : batch.slot;
    }

    /**
     * Server thread: takes the players off the world and keeps their connections open. Returns
     * false when the loader did not install the hooks or no connection could be kept.
     */
    public static boolean hold(MinecraftServer server, List<ServerPlayer> players, String target) {
        Function<ServerPlayer, Connection> getter = connectionGetter;
        BiConsumer<Connection, PacketListener> setter = listenerSetter;
        if (getter == null || setter == null || players == null || players.isEmpty()) {
            return false;
        }
        List<HoldTarget> targets = new ArrayList<>(players.size());
        for (ServerPlayer player : players) {
            if (player == null) {
                continue;
            }
            targets.add(playerTarget(server, player, getter, setter));
        }
        return holdTargets(targets, target, HEARTBEAT_SECONDS * 1000L, CLOSE_DELAY_MILLIS);
    }

    static boolean holdTargets(List<HoldTarget> candidates, String target,
                               long heartbeatIntervalMillis, long closeDelayMillis) {
        synchronized (STATE_LOCK) {
            HoldBatch existing = currentBatch;
            if (existing != null) {
                if (!existing.readySent.get() && !existing.closed.get()) {
                    return false;
                }
                closeBatch(existing);
            }
            if (candidates == null || candidates.isEmpty()) {
                return false;
            }
            CopyOnWriteArrayList<HoldTarget> active = new CopyOnWriteArrayList<>();
            for (HoldTarget candidate : candidates) {
                try {
                    if (candidate == null || !candidate.isConnected()) {
                        continue;
                    }
                    candidate.takeOver();
                    if (candidate.isConnected()) {
                        active.add(candidate);
                    } else {
                        safeDisconnect(candidate);
                    }
                } catch (RuntimeException e) {
                    LOG.warn("restore hold: cannot hold {}: {}",
                            safeLabel(candidate), e.toString());
                    safeDisconnect(candidate);
                }
            }
            if (active.isEmpty()) {
                return false;
            }
            long sessionId = NEXT_SESSION.incrementAndGet();
            HoldBatch batch = new HoldBatch(sessionId, target == null ? "" : target,
                    active, Math.max(0L, closeDelayMillis));
            ScheduledExecutorService beats = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "minimalbackup restore heartbeat-" + sessionId);
                thread.setDaemon(true);
                return thread;
            });
            batch.heartbeat = beats;
            currentBatch = batch;
            beats.scheduleAtFixedRate(() -> beat(batch), 0L,
                    Math.max(1L, heartbeatIntervalMillis), TimeUnit.MILLISECONDS);
            LOG.info("restore hold: session={} keeping {} connection(s) alive for {}",
                    sessionId, active.size(), batch.slot);
            return true;
        }
    }

    /** New server thread: the snapshot is loaded, tell the held clients to reconnect. */
    public static void ready() {
        HoldBatch batch = currentBatch;
        if (batch == null || batch.closed.get() || !batch.readySent.compareAndSet(false, true)) {
            return;
        }
        int sent = 0;
        for (HoldTarget target : batch.targets) {
            try {
                if (!target.isConnected()) {
                    batch.targets.remove(target);
                    continue;
                }
                target.sendReady(batch.slot);
                sent++;
            } catch (RuntimeException e) {
                LOG.warn("restore hold: session={} ready failed for {}: {}",
                        batch.sessionId, safeLabel(target), e.toString());
                batch.targets.remove(target);
                safeDisconnect(target);
            }
        }
        LOG.info("restore hold: session={} sent the reconnect signal to {} connection(s)",
                batch.sessionId, sent);
        long delay = batch.closeDelayMillis;
        Thread closer = new Thread(() -> {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            closeBatch(batch);
        }, "minimalbackup restore close-" + batch.sessionId);
        closer.setDaemon(true);
        closer.start();
    }

    /** Drops the currently held connections without telling the clients (failure path). */
    public static void close() {
        closeBatch(currentBatch);
    }

    /**
     * Stops the heartbeat and forgets the held connections without touching them.
     *
     * <p>Single player uses this once the client has closed its own end for the world reload:
     * sending a disconnect there would race the new login and could surface the vanilla
     * "connection lost" screen.
     */
    public static void release() {
        HoldBatch batch;
        synchronized (STATE_LOCK) {
            batch = currentBatch;
            currentBatch = null;
        }
        if (batch != null && batch.closed.compareAndSet(false, true)) {
            ScheduledExecutorService beats = batch.heartbeat;
            batch.heartbeat = null;
            if (beats != null) {
                beats.shutdownNow();
            }
            batch.targets.clear();
        }
    }

    private static void closeBatch(HoldBatch batch) {
        if (batch == null || !batch.closed.compareAndSet(false, true)) {
            return;
        }
        ScheduledExecutorService beats = batch.heartbeat;
        batch.heartbeat = null;
        if (beats != null) {
            beats.shutdownNow();
        }
        List<HoldTarget> remaining = List.copyOf(batch.targets);
        batch.targets.clear();
        synchronized (STATE_LOCK) {
            if (currentBatch == batch) {
                currentBatch = null;
            }
        }
        for (HoldTarget target : remaining) {
            safeDisconnect(target);
        }
    }

    private static void beat(HoldBatch batch) {
        try {
            if (batch.closed.get()) {
                return;
            }
            for (HoldTarget target : batch.targets) {
                try {
                    if (!target.isConnected()) {
                        batch.targets.remove(target);
                        continue;
                    }
                    target.sendHeartbeat();
                } catch (RuntimeException e) {
                    LOG.warn("restore hold: session={} heartbeat failed for {}: {}",
                            batch.sessionId, safeLabel(target), e.toString());
                    batch.targets.remove(target);
                    safeDisconnect(target);
                }
            }
        } catch (Throwable t) {
            // Never let an uncaught error cancel ScheduledExecutorService.scheduleAtFixedRate.
            LOG.warn("restore hold: session={} heartbeat cycle error: {}",
                    batch.sessionId, t.toString());
        }
    }

    private static HoldTarget playerTarget(MinecraftServer server, ServerPlayer player,
                                           Function<ServerPlayer, Connection> getter,
                                           BiConsumer<Connection, PacketListener> setter) {
        Connection initial = getter.apply(player);
        return new HoldTarget() {
            private final Connection connection = initial;

            @Override
            public String label() {
                try {
                    return player.getName().getString();
                } catch (RuntimeException e) {
                    return "<unknown>";
                }
            }

            @Override
            public boolean isConnected() {
                return connection != null && connection.isConnected();
            }

            @Override
            public void takeOver() {
                setter.accept(connection, drain());
                server.getPlayerList().remove(player);
            }

            @Override
            public void sendHeartbeat() {
                Consumer<Connection> sender = heartbeatSender;
                if (sender != null) {
                    sender.accept(connection);
                }
            }

            @Override
            public void sendReady(String readySlot) {
                BiConsumer<ServerPlayer, String> playerSender = readyPlayerSender;
                Consumer<Connection> sender = readySender;
                if (playerSender != null) {
                    playerSender.accept(player, readySlot);
                } else if (sender != null) {
                    sender.accept(connection);
                } else {
                    throw new IllegalStateException("no ready sender installed");
                }
            }

            @Override
            public void disconnect(Component reason) {
                if (connection != null) {
                    connection.disconnect(reason);
                }
            }
        };
    }

    private static void safeDisconnect(HoldTarget target) {
        if (target == null) {
            return;
        }
        try {
            target.disconnect(RestoreHandoff.reconnectMessage());
        } catch (RuntimeException e) {
            LOG.warn("restore hold: cannot close {}: {}", safeLabel(target), e.toString());
        }
    }

    private static String safeLabel(HoldTarget target) {
        if (target == null) {
            return "<null>";
        }
        try {
            return target.label();
        } catch (RuntimeException e) {
            return "<unknown>";
        }
    }

    /**
     * A no-op listener for the held connections: packets the client keeps sending must not reach a
     * server that is already shutting down. A proxy is used because the play-state listener
     * interface has dozens of methods.
     */
    private static PacketListener drain() {
        return (PacketListener) Proxy.newProxyInstance(RestoreHold.class.getClassLoader(),
                new Class<?>[]{ServerGamePacketListener.class}, (proxy, method, args) -> {
                    Class<?> type = method.getReturnType();
                    if (type == boolean.class) {
                        return false;
                    }
                    if (type == int.class) {
                        return 0;
                    }
                    if (type == long.class) {
                        return 0L;
                    }
                    if (method.getName().equals("toString")) {
                        return "minimalbackup drain";
                    }
                    if (method.getName().equals("hashCode")) {
                        return System.identityHashCode(proxy);
                    }
                    if (method.getName().equals("equals")) {
                        return proxy == args[0];
                    }
                    return null;
                });
    }
}
