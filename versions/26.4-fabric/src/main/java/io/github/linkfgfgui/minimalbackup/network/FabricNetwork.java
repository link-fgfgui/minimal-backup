package io.github.linkfgfgui.minimalbackup.network;

import io.github.linkfgfgui.minimalbackup.server.BackupService;
import io.github.linkfgfgui.minimalbackup.server.UiBridge;
import io.github.linkfgfgui.minimalbackup.ui.BackupRequest;
import io.github.linkfgfgui.minimalbackup.ui.BackupResponse;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

/**
 * Fabric registration of the service protocol; commands and packets share
 * {@link BackupService}, exactly like the NeoForge node.
 */
public final class FabricNetwork {
    private FabricNetwork() {
    }

    /** Common side: payload types and the server receiver. */
    public static void registerCommon() {
        PayloadTypeRegistry.serverboundPlay().register(BackupRequestPayload.TYPE,
                BackupRequestPayload.STREAM_CODEC);
        PayloadTypeRegistry.clientboundPlay().register(BackupResponsePayload.TYPE,
                BackupResponsePayload.STREAM_CODEC);
        ServerPlayNetworking.registerGlobalReceiver(BackupRequestPayload.TYPE,
                (payload, context) -> context.server().execute(() -> {
                    ServerPlayer player = context.player();
                    BackupRequest request = payload.request();
                    if (!BackupService.isAllowed(player, request.action())) {
                        player.connection.disconnect(
                                Component.literal(BackupService.PERMISSION_MESSAGE));
                        return;
                    }
                    BackupResponse response = request.action() == BackupRequest.Action.CREATE
                            ? BackupService.create(context.server(), request.name(),
                                    BackupService.identity(player))
                            : BackupService.handle(context.server(), request,
                                    player.getUUID().toString());
                    ServerPlayNetworking.send(player, new BackupResponsePayload(response));
                }));
    }

    /** Client side: S2C receivers. */
    public static void registerClient() {
        ClientPlayNetworking.registerGlobalReceiver(BackupResponsePayload.TYPE,
                (payload, context) -> context.client().execute(
                        () -> UiBridge.acceptResponse(payload.response())));
    }

    /** Send one service request to the server. */
    public static void sendRequest(BackupRequest request) {
        ClientPlayNetworking.send(new BackupRequestPayload(request));
    }
}
