package io.github.linkfgfgui.minimalbackup.mixin;

import io.netty.channel.ChannelFuture;
import java.util.List;
import net.minecraft.server.network.ServerConnectionListener;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Exposes bound listener channels so restart contexts read the real bound host and port. */
@Mixin(ServerConnectionListener.class)
public interface ServerConnectionListenerAccess {
    @Accessor("channels")
    List<ChannelFuture> minimalbackup$channels();
}
