package io.github.linkfgfgui.minimalbackup.mixin;

import io.github.linkfgfgui.minimalbackup.engine.Resolver;
import io.github.linkfgfgui.minimalbackup.server.BackupHooks;
import io.github.linkfgfgui.minimalbackup.server.BackupRuntime;
import io.github.linkfgfgui.minimalbackup.server.SavedDataFolder;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.util.Map;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import net.minecraft.world.level.storage.SavedDataStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 26.3 replaced {@code DimensionDataStorage}/{@code SavedData.save} with the codec-based
 * {@link SavedDataStorage}. Reads are intercepted before the datafixer sees the tag; dirty tags
 * are captured on the server thread when the save set is collected, so the IO worker never calls
 * into the backup runtime.
 */
@Mixin(SavedDataStorage.class)
public abstract class SavedDataStorageMixin implements SavedDataFolder {
    @Shadow
    @Final
    private Path dataFolder;

    @Override
    public Path minimalbackup$dataFolder() {
        return dataFolder;
    }

    @Shadow
    protected abstract Path getDataFile(Identifier id);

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

    @Inject(method = "readSavedData", at = @At("RETURN"))
    private void minimalbackup$markRestored(SavedDataType<?> type, CallbackInfoReturnable<SavedData> cir) {
        BackupRuntime runtime = BackupRuntime.get();
        if (runtime != null && cir.getReturnValue() != null
                && runtime.resolveFile(getDataFile(type.id())).kind() == Resolver.Kind.PRESENT) {
            cir.getReturnValue().setDirty();
        }
    }

    @Inject(method = "collectDirtyTagsToSave", at = @At("RETURN"))
    private void minimalbackup$captureDirty(CallbackInfoReturnable<Map<SavedDataType<?>, CompoundTag>> cir) {
        Map<SavedDataType<?>, CompoundTag> tags = cir.getReturnValue();
        if (tags == null) {
            return;
        }
        for (Map.Entry<SavedDataType<?>, CompoundTag> entry : tags.entrySet()) {
            SavedDataType<?> type = entry.getKey();
            Path file = getDataFile(type.id());
            BackupHooks.onFileWrite(file, entry.getValue(),
                    BackupHooks.compressedFileReader(file));
        }
    }

    @Inject(method = "tryWrite", at = @At("HEAD"), cancellable = true)
    private void minimalbackup$discardWrite(SavedDataType<?> type, CompoundTag tag,
            CallbackInfo ci) {
        if (BackupHooks.discardWrites()) {
            ci.cancel();
        }
    }
}
