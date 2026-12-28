package io.github.linkfgfgui.minimalbackup.mixin;

import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.dedicated.DedicatedServerSettings;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Exposes the active {@link DedicatedServerSettings} instance of a running dedicated server. */
@Mixin(DedicatedServer.class)
public interface DedicatedServerAccess {
    @Accessor("settings")
    DedicatedServerSettings minimalbackup$settings();
}
