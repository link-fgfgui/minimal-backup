//? if >=26.3 {
/*package io.github.linkfgfgui.minimalbackup.mixin;

import io.github.linkfgfgui.minimalbackup.server.BackupHooks;
import io.github.linkfgfgui.minimalbackup.server.RestoreSwap;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(MinecraftServer.class)
public abstract class ServerRestoreMixin {
    // DedicatedServer.initServer saves before ServerStarted. During restore the disk
    // writes are blocked, but vanilla would still clear dirty flags before our flush.
    @Inject(method = "saveEverything", at = @At("HEAD"), cancellable = true)
    private void minimalbackup$deferSave(CallbackInfoReturnable<Boolean> cir) {
        if (BackupHooks.discardWrites()) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "runServer", at = @At("RETURN"))
    private void minimalbackup$afterRunServer(CallbackInfo ci) {
        Runnable action = RestoreSwap.afterServerExit;
        if (action != null) {
            action.run();
        }
    }
}
*///?}
