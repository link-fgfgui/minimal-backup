package io.github.linkfgfgui.minimalbackup;

import com.mojang.authlib.yggdrasil.YggdrasilAuthenticationService;
import com.mojang.datafixers.util.Pair;
import io.github.linkfgfgui.minimalbackup.engine.Log;
import io.github.linkfgfgui.minimalbackup.server.ServerRestartContext;
import io.github.linkfgfgui.minimalbackup.server.ServerRestartCoordinator;
import java.net.Proxy;
import net.minecraft.Util;
import net.minecraft.commands.Commands;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.Services;
import net.minecraft.server.WorldLoader;
import net.minecraft.server.WorldStem;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.dedicated.DedicatedServerSettings;
import net.minecraft.server.level.progress.LoggerChunkProgressListener;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.WorldDimensions;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.WorldData;

/** Thin 1.20.1 Fabric adapter for {@link ServerRestartCoordinator}. */
public final class FabricRestart {
    private FabricRestart() {
    }

    public static void started(MinecraftServer server) {
        ServerRestartCoordinator.onServerStarted(server);
    }

    public static boolean schedule(MinecraftServer server, ServerRestartContext context) {
        return ServerRestartCoordinator.scheduleSupervisor(server, context, FabricRestart::start);
    }

    private static MinecraftServer start(ServerRestartContext ctx) throws Exception {
        DedicatedServerSettings settings = new DedicatedServerSettings(ctx.propertiesPath());
        Services services = Services.create(new YggdrasilAuthenticationService(Proxy.NO_PROXY),
                ctx.servicesDir().toFile());
        LevelStorageSource storage = LevelStorageSource.createDefault(ctx.universeDir());
        LevelStorageSource.LevelStorageAccess access = storage.validateAndCreateAccess(ctx.levelId());
        try {
            WorldDataConfiguration dataConfig = access.getDataConfiguration();
            ctx.verifyOpenedAccess(access,
                    dataConfig != null && ServerRestartContext.hasWorldDataOnDisk(ctx.actualWorldDir()));
            PackRepository packs = ServerPacksSource.createPackRepository(access);
            WorldLoader.InitConfig config = new WorldLoader.InitConfig(
                    new WorldLoader.PackConfig(packs, dataConfig, ctx.safeMode(), false),
                    Commands.CommandSelection.DEDICATED,
                    settings.getProperties().functionPermissionLevel);
            WorldStem stem = Util.blockUntilDone(executor -> WorldLoader.load(config,
                    data -> {
                        Registry<LevelStem> dimensions =
                                data.datapackDimensions().registryOrThrow(Registries.LEVEL_STEM);
                        RegistryOps<Tag> ops = RegistryOps.create(NbtOps.INSTANCE,
                                data.datapackWorldgen());
                        Pair<WorldData, WorldDimensions.Complete> loaded = access.getDataTag(ops,
                                data.dataConfiguration(), dimensions,
                                data.datapackWorldgen().allRegistriesLifecycle());
                        return new WorldLoader.DataLoadOutput<>(loaded.getFirst(),
                                loaded.getSecond().dimensionsRegistryAccess());
                    },
                    WorldStem::new, Util.backgroundExecutor(), executor)).get();
            access.saveDataTag(stem.registries().compositeAccess(), stem.worldData());
            MinecraftServer server = MinecraftServer.spin(thread -> {
                DedicatedServer dedicated = new DedicatedServer(thread, access,
                        packs, stem, settings, DataFixers.getDataFixer(), services,
                        LoggerChunkProgressListener::new);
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
