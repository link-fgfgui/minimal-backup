package io.github.linkfgfgui.minimalbackup.mixin;

import com.mojang.datafixers.DataFixer;
import io.github.linkfgfgui.minimalbackup.engine.Log;
import io.github.linkfgfgui.minimalbackup.engine.Resolver;
import io.github.linkfgfgui.minimalbackup.server.BackupHooks;
import io.github.linkfgfgui.minimalbackup.server.SavedDataFolder;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.function.BiFunction;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.storage.DimensionDataStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(DimensionDataStorage.class)
public abstract class DimensionDataStorageMixin implements SavedDataFolder {
    @Shadow
    @Final
    private File dataFolder;

    @Override
    public Path minimalbackup$dataFolder() {
        return dataFolder.toPath();
    }

    @Shadow
    protected abstract File getDataFile(String name);

    @Shadow
    @Final
    private DataFixer fixerUpper;

    @Shadow
    @Final
    private HolderLookup.Provider registries;

    @Inject(method = "readSavedData", at = @At("HEAD"), cancellable = true)
    private void minimalbackup$readSavedData(
            BiFunction<CompoundTag, HolderLookup.Provider, ?> deserializer, DataFixTypes type,
            String name, CallbackInfoReturnable<Object> cir) {
        Resolver.Result result = BackupHooks.resolveFile(getDataFile(name).toPath());
        switch (result.kind()) {
            case PRESENT -> {
                try {
                    CompoundTag tag = BackupHooks.tag(result);
                    tag = BackupHooks.updateSavedData(tag, fixerUpper, type);
                    cir.setReturnValue(deserializer.apply(tag.getCompound("data"), registries));
                } catch (IOException e) {
                    Log.LOGGER.error("cannot decode snapshot data {}: {}", name, e.toString());
                }
            }
            case ABSENT -> cir.setReturnValue(null);
            case PASSTHROUGH -> {
            }
        }
    }
}
