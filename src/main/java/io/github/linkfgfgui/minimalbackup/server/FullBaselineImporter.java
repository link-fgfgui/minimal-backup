package io.github.linkfgfgui.minimalbackup.server;

import io.github.linkfgfgui.minimalbackup.engine.Log;
import io.github.linkfgfgui.minimalbackup.mixin.ChunkStorageAccess;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.storage.LevelResource;

/**
 * Optional full baseline: reads every region chunk through the live {@link ChunkMap}, which makes
 * the existing read-capture hook write block 1 for targets that do not have a block yet. No new
 * storage path and no Anvil parsing: the importer only forces reads.
 *
 * <p>Entity and POI region files are not imported here (their storages are not reachable from a
 * {@code ChunkMap}); those targets are still captured on their normal read/write hooks. The
 * command is meant for an initial, quiesced import, not for a running busy server.
 */
public final class FullBaselineImporter {
    private static final Log.Logger LOG = Log.LOGGER;

    /** Result counters. */
    public static final class Report {
        public long regions;
        public long chunksRead;
        public long chunksPresent;
        public long filesRead;
        public long filesCaptured;
        public long failures;
        public final List<String> errors = new ArrayList<>();
    }

    private FullBaselineImporter() {
    }

    public static Report run(BackupRuntime runtime, MinecraftServer server) {
        Report report = new Report();
        Set<Path> folders = new LinkedHashSet<>();
        folders.add(server.getWorldPath(LevelResource.PLAYER_DATA_DIR));
        //? if >=26.1 {
        /*folders.add(((SavedDataFolder) server.getDataStorage()).minimalbackup$dataFolder());
        *///?}
        for (ServerLevel level : server.getAllLevels()) {
            folders.add(((SavedDataFolder) level.getDataStorage()).minimalbackup$dataFolder());
            ChunkMap map = level.getChunkSource().chunkMap;
            // Use the same worker as map.read(), including for custom dimension layouts.
            RegionFolder worker = (RegionFolder) ((ChunkStorageAccess) map).minimalbackup$worker();
            Path regionDir = worker.minimalbackup$folder();
            if (Files.notExists(regionDir)) {
                continue;
            }
            List<Path> files;
            try (Stream<Path> stream = Files.list(regionDir)) {
                files = stream.filter(path -> path.getFileName().toString().endsWith(".mca"))
                        .toList();
            } catch (IOException | UncheckedIOException e) {
                report.failures++;
                report.errors.add(regionDir + ": " + e.getMessage());
                continue;
            }
            for (Path file : files) {
                int[] region = parseRegion(file.getFileName().toString());
                if (region == null) {
                    continue;
                }
                report.regions++;
                List<CompletableFuture<Optional<CompoundTag>>> futures = new ArrayList<>(1024);
                for (int dx = 0; dx < 32; dx++) {
                    for (int dz = 0; dz < 32; dz++) {
                        futures.add(map.read(new ChunkPos(region[0] * 32 + dx,
                                region[1] * 32 + dz)));
                    }
                }
                for (CompletableFuture<Optional<CompoundTag>> future : futures) {
                    report.chunksRead++;
                    try {
                        if (future.join().isPresent()) {
                            report.chunksPresent++;
                        }
                    } catch (RuntimeException e) {
                        report.failures++;
                        if (report.errors.size() < 20) {
                            report.errors.add(file.getFileName() + ": " + e.getMessage());
                        }
                    }
                }
            }
        }

        readFile(runtime, server.getWorldPath(LevelResource.LEVEL_DATA_FILE), report);
        for (Path folder : folders) {
            importFolder(runtime, folder, report);
        }
        LOG.info("full baseline: regions={} chunksRead={} chunksPresent={} filesRead={} "
                        + "filesCaptured={} failures={}", report.regions, report.chunksRead,
                report.chunksPresent, report.filesRead, report.filesCaptured, report.failures);
        return report;
    }

    private static void readFile(BackupRuntime runtime, Path file, Report report) {
        if (!Files.isRegularFile(file)) {
            return;
        }
        report.filesRead++;
        try {
            CompoundTag tag = NbtCodec.readPossiblyCompressed(file);
            if (runtime.captureFullBaselineFile(file, tag)) {
                report.filesCaptured++;
            }
        } catch (IOException | RuntimeException e) {
            report.failures++;
            if (report.errors.size() < 20) {
                report.errors.add(file.getFileName() + ": " + e.getMessage());
            }
        }
    }

    static void importFolder(BackupRuntime runtime, Path folder, Report report) {
        if (Files.notExists(folder)) {
            return;
        }
        try (Stream<Path> files = Files.find(folder, Integer.MAX_VALUE,
                (path, attrs) -> attrs.isRegularFile() && path.getFileName().toString().endsWith(".dat"))) {
            files.forEach(file -> readFile(runtime, file, report));
        } catch (IOException | UncheckedIOException e) {
            report.failures++;
            report.errors.add(folder + ": " + e.getMessage());
        }
    }

    /** Parses {@code r.X.Z.mca}; returns null for anything else. */
    static int[] parseRegion(String name) {
        if (!name.startsWith("r.") || !name.endsWith(".mca")) {
            return null;
        }
        String[] parts = name.substring(2, name.length() - 4).split("\\.");
        if (parts.length != 2) {
            return null;
        }
        try {
            return new int[]{Integer.parseInt(parts[0]), Integer.parseInt(parts[1])};
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
