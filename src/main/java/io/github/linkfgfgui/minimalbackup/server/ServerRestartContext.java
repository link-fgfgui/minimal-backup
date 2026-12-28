package io.github.linkfgfgui.minimalbackup.server;

import io.github.linkfgfgui.minimalbackup.engine.VaultPaths;
import io.github.linkfgfgui.minimalbackup.mixin.DedicatedServerAccess;
import io.github.linkfgfgui.minimalbackup.mixin.DedicatedServerSettingsAccess;
import io.github.linkfgfgui.minimalbackup.mixin.MinecraftServerAccess;
import io.github.linkfgfgui.minimalbackup.mixin.ServerConnectionListenerAccess;
import io.netty.channel.ChannelFuture;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.dedicated.DedicatedServerSettings;
import net.minecraft.server.network.ServerConnectionListener;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.LevelStorageSource;

/**
 * Immutable snapshot of the running dedicated server's effective directories, world identity,
 * network binding, and persistent startup flags captured before the old instance stops.
 *
 * <p>Avoids re-parsing the OS command line and never mutates {@code server.properties} or user
 * startup scripts. One-shot flags ({@code --initSettings}, {@code --forceUpgrade},
 * {@code --eraseCache}, {@code --recreateRegionFiles}, {@code --bonusChest}, {@code --jfrProfile},
 * {@code --pidFile}) are intentionally omitted.
 */
public record ServerRestartContext(
        Path gameDir,
        Path propertiesPath,
        Path universeDir,
        Path servicesDir,
        String levelId,
        Path actualWorldDir,
        int effectivePort,
        int configuredPort,
        boolean dynamicPort,
        String localIp,
        boolean safeMode,
        boolean demo,
        String serverId) {

    /** Actual bound TCP endpoint inspected from Netty listener channels. */
    public record BoundEndpoint(String host, int port) {
    }

    public ServerRestartContext {
        gameDir = gameDir == null ? null : VaultPaths.canonicalPath(gameDir);
        propertiesPath = propertiesPath == null ? null : propertiesPath.toAbsolutePath().normalize();
        universeDir = universeDir == null ? null : VaultPaths.canonicalPath(universeDir);
        servicesDir = servicesDir == null ? null : VaultPaths.canonicalPath(servicesDir);
        actualWorldDir = actualWorldDir == null ? null : VaultPaths.canonicalPath(actualWorldDir);
        localIp = localIp == null ? "" : localIp;
    }

    /** Captures and validates restart context from a live {@link DedicatedServer}. */
    public static ServerRestartContext capture(DedicatedServer server, Path gameDir)
            throws IOException {
        if (server == null) {
            throw new IOException("dedicated server instance is null");
        }
        DedicatedServerSettings settings = ((DedicatedServerAccess) server).minimalbackup$settings();
        Path propertiesPath = ((DedicatedServerSettingsAccess) settings).minimalbackup$source();
        if (propertiesPath == null) {
            throw new IOException("dedicated server properties path is unknown");
        }
        MinecraftServerAccess serverAccess = (MinecraftServerAccess) server;
        LevelStorageSource.LevelStorageAccess storage = serverAccess.minimalbackup$storageSource();
        if (storage == null) {
            throw new IOException("dedicated server storage source is null");
        }
        String levelId = storage.getLevelId();
        Path actualWorldDir = VaultPaths.canonicalPath(server.getWorldPath(LevelResource.ROOT));
        Path universeDir = actualWorldDir.getParent();
        if (universeDir == null) {
            throw new IOException("world directory has no parent universe: " + actualWorldDir);
        }
        BackupRuntime runtime = BackupRuntime.get();
        if (runtime != null && !runtime.worldDir().equals(actualWorldDir)) {
            throw new IOException("backup runtime world " + runtime.worldDir()
                    + " does not match server world " + actualWorldDir);
        }
        BoundEndpoint bound = inspectBoundEndpoint(server);
        int configuredPort = server.getProperties().serverPort;
        int serverPort = server.getPort();
        boolean dynamicPort = serverPort == 0 || configuredPort == 0;
        int effectivePort = bound.port() > 0
                ? bound.port()
                : (serverPort > 0 ? serverPort : configuredPort);
        String localIp = server.getLocalIp() == null ? "" : server.getLocalIp();
        String serverId = serverAccess.minimalbackup$serverId();

        ServerRestartContext context = new ServerRestartContext(
                gameDir,
                propertiesPath,
                universeDir,
                universeDir,
                levelId,
                actualWorldDir,
                effectivePort,
                configuredPort,
                dynamicPort,
                localIp,
                StartupFlags.dedicatedSafeMode(),
                server.isDemo(),
                serverId);
        context.validateBeforeStart();
        return context;
    }

    /** Inspects the live Netty listener to discover the actual bound host and port. */
    public static BoundEndpoint inspectBoundEndpoint(MinecraftServer server) {
        if (server != null) {
            ServerConnectionListener listener = server.getConnection();
            if (listener != null) {
                List<ChannelFuture> channels =
                        ((ServerConnectionListenerAccess) listener).minimalbackup$channels();
                if (channels != null) {
                    synchronized (channels) {
                        for (ChannelFuture future : channels) {
                            if (future == null || future.channel() == null) {
                                continue;
                            }
                            SocketAddress address = future.channel().localAddress();
                            if (address instanceof InetSocketAddress inet && inet.getPort() > 0) {
                                String host = inet.getHostString();
                                return new BoundEndpoint(host == null ? "" : host, inet.getPort());
                            }
                        }
                    }
                }
            }
        }
        String host = server == null || server.getLocalIp() == null ? "" : server.getLocalIp();
        int port = server == null ? -1 : server.getPort();
        return new BoundEndpoint(host, port);
    }

    /** True when the world folder contains existing level data on disk. */
    public static boolean hasWorldDataOnDisk(Path worldDir) {
        if (worldDir == null || !Files.isDirectory(worldDir)) {
            return false;
        }
        String levelFile = BackupHooks.levelFileName();
        return Files.isRegularFile(worldDir.resolve(levelFile))
                || Files.isRegularFile(worldDir.resolve(levelFile + "_old"));
    }

    /** Validates paths, port, and existing world data before stopping or reopening. */
    public void validateBeforeStart() throws IOException {
        if (gameDir == null) {
            throw new IOException("game directory is null");
        }
        if (propertiesPath == null || !Files.isRegularFile(propertiesPath)) {
            throw new IOException("server.properties not found: " + propertiesPath);
        }
        if (universeDir == null || !Files.isDirectory(universeDir)) {
            throw new IOException("universe directory does not exist: " + universeDir);
        }
        if (levelId == null || levelId.isEmpty()) {
            throw new IOException("level id is empty");
        }
        if (actualWorldDir == null || !Files.isDirectory(actualWorldDir)) {
            throw new IOException("world directory does not exist: " + actualWorldDir);
        }
        Path expectedWorld = VaultPaths.canonicalPath(universeDir.resolve(levelId));
        if (!expectedWorld.equals(actualWorldDir)) {
            throw new IOException("world path mismatch: universe/levelId=" + expectedWorld
                    + " actual=" + actualWorldDir);
        }
        if (!hasWorldDataOnDisk(actualWorldDir)) {
            throw new IOException("refusing to create an empty world: no level data found in "
                    + actualWorldDir);
        }
        if (effectivePort <= 0 || effectivePort > 65535) {
            throw new IOException("invalid effective server port: " + effectivePort);
        }
    }

    /** Confirms an opened {@link LevelStorageSource.LevelStorageAccess} points at the original world. */
    public void verifyOpenedAccess(LevelStorageSource.LevelStorageAccess access, boolean hasWorldData)
            throws IOException {
        if (access == null) {
            throw new IOException("level storage access is null");
        }
        Path opened = VaultPaths.canonicalPath(access.getLevelPath(LevelResource.ROOT));
        if (!opened.equals(actualWorldDir)) {
            throw new IOException("opened world path " + opened
                    + " does not match expected " + actualWorldDir);
        }
        if (!hasWorldData) {
            throw new IOException("refusing to create an empty world: no world data in " + opened);
        }
    }

    /** Applies preserved runtime settings to the replacement server before its thread starts. */
    public void applyTo(DedicatedServer dedicated) {
        dedicated.setPort(effectivePort);
        dedicated.setDemo(demo);
        ((MinecraftServerAccess) dedicated).minimalbackup$setId(serverId);
        if (!localIp.isEmpty()) {
            dedicated.setLocalIp(localIp);
        }
    }
}
