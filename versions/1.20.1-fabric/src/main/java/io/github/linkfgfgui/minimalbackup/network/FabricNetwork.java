package io.github.linkfgfgui.minimalbackup.network;

import io.github.linkfgfgui.minimalbackup.server.BackupService;
import io.github.linkfgfgui.minimalbackup.ui.BackupRequest;
import io.github.linkfgfgui.minimalbackup.ui.BackupResponse;
import io.netty.buffer.Unpooled;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;

/** Fabric 1.20.1 transport for the UI service protocol. */
public final class FabricNetwork {
    private FabricNetwork() {
    }

    public static void registerCommon() {
        ServerPlayNetworking.registerGlobalReceiver(BackupRequestMessage.ID,
                (server, player, handler, buf, responseSender) -> {
                    BackupRequestMessage message = BackupRequestMessage.decode(buf);
                    server.execute(() -> {
                        BackupRequest request = message.request();
                        if (!BackupService.isAllowed(player, request.action())) {
                            player.connection.disconnect(
                                    Component.literal(BackupService.PERMISSION_MESSAGE));
                            return;
                        }
                        BackupResponse response = request.action() == BackupRequest.Action.CREATE
                                ? BackupService.create(server, request.name(),
                                        BackupService.identity(player))
                                : BackupService.handle(server, request,
                                        player.getUUID().toString());
                        FriendlyByteBuf out = new FriendlyByteBuf(Unpooled.buffer());
                        new BackupResponseMessage(response).encode(out);
                        ServerPlayNetworking.send(player, BackupResponseMessage.ID, out);
                    });
                });
    }
}
