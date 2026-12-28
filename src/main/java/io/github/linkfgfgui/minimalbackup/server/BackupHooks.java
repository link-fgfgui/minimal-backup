package io.github.linkfgfgui.minimalbackup.server;

import io.github.linkfgfgui.minimalbackup.engine.Resolver;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.util.function.Supplier;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.storage.LevelResource;

/** Thin, exception-safe entry points used by mixins. */
public final class BackupHooks {
    private BackupHooks() {
    }

    public static void onChunkRead(Path folder, int chunkX, int chunkZ, CompoundTag tag) {
        BackupRuntime runtime = BackupRuntime.get();
        if (runtime != null) {
            runtime.captureChunkReadAt(folder, chunkX, chunkZ, tag);
        }
    }

    public static void onChunkWrite(Path folder, int chunkX, int chunkZ, CompoundTag tag,
                                    Supplier<CompoundTag> oldReader) {
        BackupRuntime runtime = BackupRuntime.get();
        if (runtime != null) {
            runtime.captureChunkWrite(folder, chunkX, chunkZ, tag, oldReader);
        }
    }

    public static void onFileWrite(Path file, CompoundTag tag, Supplier<CompoundTag> oldReader) {
        BackupRuntime runtime = BackupRuntime.get();
        if (runtime != null) {
            runtime.captureFileWrite(file, tag, oldReader);
        }
    }

    /**
     * True while a restore is armed. The write hooks cancel their vanilla write in that window so
     * unloading or saving during the rollback cannot overwrite the disk state being restored from.
     */
    public static boolean discardWrites() {
        BackupRuntime runtime = BackupRuntime.get();
        return runtime != null && runtime.isRestoring();
    }

    /** True when a write would be captured; lets callers skip preparatory reads when disabled. */
    public static boolean captureEnabled() {
        BackupRuntime runtime = BackupRuntime.get();
        return runtime != null && runtime.captureEnabled();
    }

    public static Resolver.Result resolveChunk(Path folder, int chunkX, int chunkZ) {
        BackupRuntime runtime = BackupRuntime.get();
        return runtime == null ? Resolver.Result.passthrough()
                : runtime.resolveChunk(folder, chunkX, chunkZ);
    }

    public static Resolver.Result resolveFile(Path file) {
        BackupRuntime runtime = BackupRuntime.get();
        return runtime == null ? Resolver.Result.passthrough() : runtime.resolveFile(file);
    }

    public static String levelFileName() {
        //? if >=26.1 {
        /*return LevelResource.LEVEL_DATA_FILE.id();
        *///?} else {
        return LevelResource.LEVEL_DATA_FILE.getId();
        //?}
    }

    //? if <1.21.4 {
    /** File-based storage applies the vanilla legacy data version when the tag has none. */
    public static CompoundTag updateSavedData(CompoundTag tag, com.mojang.datafixers.DataFixer fixer,
            net.minecraft.util.datafix.DataFixTypes type) {
        if (type == null) {
            return tag;
        }
        int previous = net.minecraft.nbt.NbtUtils.getDataVersion(tag, 1343);
        int current = net.minecraft.SharedConstants.getCurrentVersion().getDataVersion().getVersion();
        return type.update(fixer, tag, previous, current);
    }
    //?}

    public static boolean savedDataExists(Path file, LinkOption[] options) {
        return switch (resolveFile(file).kind()) {
            case PRESENT -> true;
            case ABSENT -> false;
            case PASSTHROUGH -> Files.exists(file, options);
        };
    }

    /** Feed raw snapshot NBT through the vanilla decompression and datafix pipeline. */
    public static InputStream openSavedData(Path file, OpenOption[] options) throws IOException {
        Resolver.Result result = resolveFile(file);
        return switch (result.kind()) {
            case PRESENT -> new ByteArrayInputStream(result.data());
            case ABSENT -> throw new NoSuchFileException(file.toString());
            case PASSTHROUGH -> Files.newInputStream(file, options);
        };
    }

    public static CompoundTag tag(Resolver.Result result) throws IOException {
        return NbtCodec.fromBytes(result.data());
    }

    /** COW read wrapper: reads bypass the read-capture hook. */
    public static CompoundTag cowRead(Supplier<CompoundTag> reader) {
        return BackupRuntime.withCowRead(reader);
    }

    public static Supplier<CompoundTag> compressedFileReader(Path file) {
        return () -> {
            try {
                return NbtCodec.readPossiblyCompressed(file);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        };
    }
}
