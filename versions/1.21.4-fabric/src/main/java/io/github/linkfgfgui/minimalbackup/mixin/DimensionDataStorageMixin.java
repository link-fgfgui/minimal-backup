package io.github.linkfgfgui.minimalbackup.mixin;

import io.github.linkfgfgui.minimalbackup.server.BackupHooks;
import io.github.linkfgfgui.minimalbackup.server.SavedDataFolder;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.util.Map;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.storage.DimensionDataStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 1.21.4 moved the data folder to {@link Path} and writes the collected tag map itself, so the
 * write capture lives here instead of on {@link SavedData}.
 */
@Mixin(DimensionDataStorage.class)
public abstract class DimensionDataStorageMixin implements SavedDataFolder {
    @Shadow
    @Final
    private Path dataFolder;

    @Override
    public Path minimalbackup$dataFolder() {
        return dataFolder;
    }

    @Redirect(method = "readSavedData", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/Files;exists(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z",
            remap = false))
    private boolean minimalbackup$exists(Path file, LinkOption[] options) {
        return BackupHooks.savedDataExists(file, options);
    }

    @Redirect(method = "readTagFromDisk", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/Files;newInputStream(Ljava/nio/file/Path;[Ljava/nio/file/OpenOption;)Ljava/io/InputStream;",
            remap = false))
    private InputStream minimalbackup$open(Path file, OpenOption[] options) throws IOException {
        return BackupHooks.openSavedData(file, options);
    }

    @Inject(method = "collectDirtyTagsToSave", at = @At("RETURN"))
    private void minimalbackup$captureDirty(CallbackInfoReturnable<Map<Path, CompoundTag>> cir) {
        Map<Path, CompoundTag> tags = cir.getReturnValue();
        if (tags == null) {
            return;
        }
        for (Map.Entry<Path, CompoundTag> entry : tags.entrySet()) {
            Path file = entry.getKey();
            BackupHooks.onFileWrite(file, entry.getValue(),
                    BackupHooks.compressedFileReader(file));
        }
    }

    @Inject(method = "tryWrite", at = @At("HEAD"), cancellable = true)
    private static void minimalbackup$discardWrite(Path file, CompoundTag tag, CallbackInfo ci) {
        if (BackupHooks.discardWrites()) {
            ci.cancel();
        }
    }
}
