package io.github.linkfgfgui.minimalbackup.mixin;

import net.minecraft.world.level.saveddata.SavedData;
import org.spongepowered.asm.mixin.Mixin;

/** 1.21.4 no longer serialises SavedData itself; the hook lives on DimensionDataStorage. */
@Mixin(SavedData.class)
public abstract class SavedDataMixin {
}
