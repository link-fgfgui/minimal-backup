package io.github.linkfgfgui.minimalbackup.mixin;

import io.github.linkfgfgui.minimalbackup.server.StartupFlags;
import net.minecraft.server.Main;
import net.minecraft.server.WorldLoader;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Captures {@code --safeMode} once after vanilla parses dedicated server startup options. */
@Mixin(Main.class)
public abstract class ServerMainMixin {
    @Inject(method = "loadOrCreateConfig", at = @At("RETURN"))
    private static void minimalbackup$captureSafeMode(
            CallbackInfoReturnable<WorldLoader.InitConfig> cir) {
        WorldLoader.InitConfig config = cir.getReturnValue();
        if (config != null) {
            StartupFlags.recordDedicatedSafeMode(config.packConfig().safeMode());
        }
    }
}
