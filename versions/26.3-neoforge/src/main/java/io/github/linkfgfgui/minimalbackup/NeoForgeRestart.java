package io.github.linkfgfgui.minimalbackup;

import com.mojang.authlib.services.MinecraftServicesDiscoveryService;
import com.mojang.serialization.Dynamic;
import io.github.linkfgfgui.minimalbackup.engine.Log;
import io.github.linkfgfgui.minimalbackup.server.ServerRestartContext;
import io.github.linkfgfgui.minimalbackup.server.ServerRestartCoordinator;
import java.net.Proxy;
import java.util.Optional;
import net.minecraft.commands.Commands;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.Services;
import net.minecraft.server.WorldLoader;
import net.minecraft.server.WorldStem;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.dedicated.DedicatedServerSettings;
import net.minecraft.server.jsonrpc.JsonRpc;
import net.minecraft.server.jsonrpc.ManagementServer;
import net.minecraft.server.notifications.NotificationManager;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.util.Util;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.storage.LevelDataAndDimensions;
import net.minecraft.world.level.storage.LevelStorageSource;

/**
 * Thin 26.3 NeoForge adapter for {@link ServerRestartCoordinator}, preserving FML's original-thread
 * lifecycle through {@link ServerRestartCoordinator#scheduleOriginalThread}.
 */
public final class NeoForgeRestart {
    private NeoForgeRestart() {
    }

    public static void started(MinecraftServer server) {
        ServerRestartCoordinator.onServerStarted(server);
    }

    public static boolean schedule(MinecraftServer server, ServerRestartContext context) {
        return ServerRestartCoordinator.scheduleOriginalThread(server, context, NeoForgeRestart::start);
    }

    private static MinecraftServer start(ServerRestartContext ctx) throws Exception {
        DedicatedServerSettings settings = new DedicatedServerSettings(ctx.propertiesPath());
        RegionFileVersion.configure(settings.getProperties().regionFileComression);
        Services services = Services.create(
                MinecraftServicesDiscoveryService.create(Proxy.NO_PROXY), ctx.servicesDir().toFile());
        NotificationManager notifications = new NotificationManager();
        ManagementServer jsonRpc = JsonRpc.create(settings, notifications);
        LevelStorageSource storage = LevelStorageSource.createDefault(ctx.universeDir());
        LevelStorageSource.LevelStorageAccess access = storage.validateAndCreateAccess(ctx.levelId());
        try {
            ctx.verifyOpenedAccess(access, access.hasWorldData());
            Dynamic<?> levelData = access.getUnfixedDataTagWithFallback();
            PackRepository packs = ServerPacksSource.createPackRepository(access);
            WorldLoader.InitConfig config = new WorldLoader.InitConfig(
                    new WorldLoader.PackConfig(packs, LevelStorageSource.readDataConfig(levelData),
                            ctx.safeMode(), false),
                    Commands.CommandSelection.DEDICATED,
                    settings.getProperties().functionPermissions);
            WorldStem stem = Util.blockUntilDone(executor -> WorldLoader.load(config,
                    data -> {
                        Registry<LevelStem> dimensions =
                                data.datapackDimensions().lookupOrThrow(Registries.LEVEL_STEM);
                        LevelDataAndDimensions loaded = LevelStorageSource.getLevelDataAndDimensions(
                                access, levelData, data.dataConfiguration(), dimensions,
                                data.datapackWorldRegistries());
                        return new WorldLoader.DataLoadOutput<>(loaded.worldDataAndGenSettings(),
                                loaded.dimensions().dimensionsRegistryAccess());
                    },
                    WorldStem::new, Util.backgroundExecutor(), executor)).get();
            access.saveDataTag(stem.worldDataAndGenSettings().data());
            MinecraftServer server = MinecraftServer.spin(thread -> {
                DedicatedServer dedicated = new DedicatedServer(thread, access, packs, stem,
                        Optional.empty(), settings, DataFixers.getDataFixer(), services,
                        jsonRpc, notifications);
                notifications.setServer(dedicated);
                ctx.applyTo(dedicated);
                return dedicated;
            });
            Log.LOGGER.info("restore restart: starting world={} on {}:{} (safeMode={} demo={})",
                    ctx.actualWorldDir(), ctx.localIp().isEmpty() ? "*" : ctx.localIp(),
                    ctx.effectivePort(), ctx.safeMode(), ctx.demo());
            return server;
        } catch (Throwable t) {
            closeQuietly(access);
            throw t;
        }
    }

    private static void closeQuietly(LevelStorageSource.LevelStorageAccess access) {
        try {
            access.close();
        } catch (Exception e) {
            Log.LOGGER.warn("restore restart: cannot close level access: {}", e.toString());
        }
    }
}
