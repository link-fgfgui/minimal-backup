package io.github.linkfgfgui.minimalbackup.mixin;

import net.minecraft.world.level.chunk.storage.IOWorker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

//? if >=26.1 {
/*@Mixin(net.minecraft.world.level.chunk.storage.SimpleRegionStorage.class)
*///?} else {
@Mixin(net.minecraft.world.level.chunk.storage.ChunkStorage.class)
//?}
public interface ChunkStorageAccess {
    @Accessor("worker")
    IOWorker minimalbackup$worker();
}
