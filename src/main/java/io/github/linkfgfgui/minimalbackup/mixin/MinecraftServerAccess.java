package io.github.linkfgfgui.minimalbackup.mixin;

import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Exposes storage source and server id so restart contexts preserve actual runtime values. */
@Mixin(MinecraftServer.class)
public interface MinecraftServerAccess {
    @Accessor("storageSource")
    LevelStorageSource.LevelStorageAccess minimalbackup$storageSource();

    @Accessor("serverId")
    String minimalbackup$serverId();

    @Invoker("setId")
    void minimalbackup$setId(String id);
}
