package io.github.linkfgfgui.minimalbackup.server;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.world.entity.player.Player;

/** OP-level-2 check for the command tree and the optional client UI. */
public final class PermissionsCompat {
    /** The vanilla permission level required for every mutating backup action. */
    public static final int REQUIRED_LEVEL = 2;

    private PermissionsCompat() {
    }

    public static boolean canManage(Player player) {
        //? if >=26.1 {
        /*return player.permissions().hasPermission(
                net.minecraft.server.permissions.Permissions.COMMANDS_GAMEMASTER);
        *///?} else {
        return player.hasPermissions(REQUIRED_LEVEL);
        //?}
    }

    public static boolean canManage(CommandSourceStack source) {
        //? if >=26.1 {
        /*return source.permissions().hasPermission(
                net.minecraft.server.permissions.Permissions.COMMANDS_GAMEMASTER);
        *///?} else {
        return source.hasPermission(REQUIRED_LEVEL);
        //?}
    }
}
