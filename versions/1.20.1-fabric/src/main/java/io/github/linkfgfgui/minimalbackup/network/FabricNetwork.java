package io.github.linkfgfgui.minimalbackup.network;

import io.github.linkfgfgui.minimalbackup.mixin.ServerGamePacketListenerAccess;
import io.github.linkfgfgui.minimalbackup.server.BackupService;
import io.github.linkfgfgui.minimalbackup.server.RestoreHandoff;
import io.github.linkfgfgui.minimalbackup.ui.BackupRequest;
import io.github.linkfgfgui.minimalbackup.ui.BackupResponse;
import io.netty.buffer.Unpooled;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/**
 * Fabric 1.20.1 transport for the restore signal. {@code ServerPlayNetworking.send} refuses
 * channels the client did not announce, so the handoff reports "not delivered" and the caller
 * falls back to the plain disconnect.
 */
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
        RestoreHandoff.handoff = new RestoreHandoff.Handoff() {
            @Override
            public boolean supportsHold(MinecraftServer server, ServerPlayer player) {
                if (player == null || player.connection == null) {
                    return false;
                }
                Connection conn = ((ServerGamePacketListenerAccess) player.connection)
                        .minimalbackup$connection();
                return conn != null && conn.isConnected()
                        && ServerPlayNetworking.canSend(player, RestoreSignalPayload.ID)
                        && ServerPlayNetworking.canSend(player, RestoreReadyPayload.ID);
            }

            @Override
            public boolean sendSignal(MinecraftServer server, ServerPlayer player, String slot) {
                if (!supportsHold(server, player)) {
                    return false;
                }
                FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
                new RestoreSignalPayload(slot).encode(buf);
                ServerPlayNetworking.send(player, RestoreSignalPayload.ID, buf);
                return true;
            }
        };
    }
}
