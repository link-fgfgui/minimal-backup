package io.github.linkfgfgui.minimalbackup.network;

import io.github.linkfgfgui.minimalbackup.MinimalBackup;
import io.github.linkfgfgui.minimalbackup.server.BackupService;
import io.github.linkfgfgui.minimalbackup.server.UiBridge;
import io.github.linkfgfgui.minimalbackup.ui.BackupRequest;
import io.github.linkfgfgui.minimalbackup.ui.BackupResponse;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;

/**
 * Forge 1.20.1 transport for the UI service protocol. The channel accepts clients that do not
 * have it, so vanilla clients can still join freely.
 */
public final class ForgeNetwork {
    private static final String PROTOCOL = "1";

    private static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            new ResourceLocation(MinimalBackup.MOD_ID, "main"),
            () -> PROTOCOL,
            NetworkRegistry.acceptMissingOr(PROTOCOL),
            NetworkRegistry.acceptMissingOr(PROTOCOL));

    private ForgeNetwork() {
    }

    public static void register() {
        CHANNEL.messageBuilder(BackupRequestMessage.class, 1, NetworkDirection.PLAY_TO_SERVER)
                .encoder(BackupRequestMessage::encode)
                .decoder(BackupRequestMessage::decode)
                .consumerMainThread((message, context) -> {
                    ServerPlayer player = context.get().getSender();
                    if (player == null) {
                        return;
                    }
                    BackupRequest request = message.request();
                    if (!BackupService.isAllowed(player, request.action())) {
                        player.connection.disconnect(
                                Component.literal(BackupService.PERMISSION_MESSAGE));
                        return;
                    }
                    BackupResponse response = request.action() == BackupRequest.Action.CREATE
                            ? BackupService.create(player.server, request.name(),
                                    BackupService.identity(player))
                            : BackupService.handle(player.server, request,
                                    player.getUUID().toString());
                    CHANNEL.send(PacketDistributor.PLAYER.with(() -> player),
                            new BackupResponseMessage(response));
                })
                .add();
        CHANNEL.messageBuilder(BackupResponseMessage.class, 2, NetworkDirection.PLAY_TO_CLIENT)
                .encoder(BackupResponseMessage::encode)
                .decoder(BackupResponseMessage::decode)
                .consumerMainThread((message, context) ->
                        UiBridge.acceptResponse(message.response()))
                .add();
    }

    /** Client entry: send one service request to the server. */
    public static void sendRequest(BackupRequest request) {
        CHANNEL.sendToServer(new BackupRequestMessage(request));
    }
}
