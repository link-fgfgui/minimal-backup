package io.github.linkfgfgui.minimalbackup.mixin;

import java.nio.file.Path;
import net.minecraft.server.dedicated.DedicatedServerSettings;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Exposes the actual {@code server.properties} path backing {@link DedicatedServerSettings}. */
@Mixin(DedicatedServerSettings.class)
public interface DedicatedServerSettingsAccess {
    @Accessor("source")
    Path minimalbackup$source();
}
