package io.github.linkfgfgui.minimalbackup.client;

import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;

/** Chat/system message entry point; 26.3 removed {@code displayClientMessage}. */
public final class ChatCompat {
    private ChatCompat() {
    }

    public static void send(Player player, Component message) {
        //? if >=26.1 {
        /*player.sendSystemMessage(message);
        *///?} else {
        player.displayClientMessage(message, false);
        //?}
    }
}
