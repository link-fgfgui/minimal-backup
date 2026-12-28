package io.github.linkfgfgui.minimalbackup.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

/** 26.3 moved the open screen from {@code Minecraft} to {@code Gui}. */
public final class ClientScreens {
    private ClientScreens() {
    }

    public static Screen current() {
        //? if >=26.1 {
        /*return Minecraft.getInstance().gui.screen();
        *///?} else {
        return Minecraft.getInstance().screen;
        //?}
    }

    public static void open(Screen screen) {
        //? if >=26.1 {
        /*Minecraft.getInstance().gui.setScreen(screen);
        *///?} else {
        Minecraft.getInstance().setScreen(screen);
        //?}
    }
}
