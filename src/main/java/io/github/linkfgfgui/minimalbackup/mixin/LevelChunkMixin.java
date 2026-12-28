//? if >=26.3 {
/*package io.github.linkfgfgui.minimalbackup.mixin;

import io.github.linkfgfgui.minimalbackup.server.BackupRuntime;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelChunk.class)
public abstract class LevelChunkMixin {
    @Inject(method = "setUnsavedListener", at = @At("RETURN"))
    private void minimalbackup$markRestored(CallbackInfo ci) {
        BackupRuntime runtime = BackupRuntime.get();
        if (runtime != null && runtime.armedSlot() != null) {
            ((LevelChunk) (Object) this).markUnsaved();
        }
    }
}
*///?}
