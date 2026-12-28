package io.github.linkfgfgui.minimalbackup.client;

import com.mojang.blaze3d.platform.InputConstants;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import net.minecraft.client.KeyMapping;

/**
 * Client-side key mapping defaults.
 *
 * <p>The time-tree key is a normal Minecraft key binding: players rebind it in
 * {@code Options -> Controls}. The mod does not keep a second copy in its own config.
 */
public final class ClientOptions {
    //? if >=26.1 {
    /*private static final KeyMapping.Category CATEGORY = KeyMapping.Category.register(
            net.minecraft.resources.Identifier.fromNamespaceAndPath("minimalbackup", "main"));
    *///?}

    private ClientOptions() {
    }

    //? if >=26.1 {
    /*public static KeyMapping.Category category() {
        return CATEGORY;
    }
    *///?}

    /** Default key for the time tree; the player can rebind it in the vanilla controls screen. */
    public static InputConstants.Key defaultTimeTreeKey() {
        //? if >=26.1 {
        /*return InputConstants.Type.KEYBOARD.getOrCreate(InputConstants.KEY_F9);
        *///?} else {
        return InputConstants.Type.KEYSYM.getOrCreate(InputConstants.KEY_F9);
        //?}
    }

    /** The quick-create binding starts unbound. */
    public static KeyMapping createBackupMapping() {
        InputConstants.Key key = InputConstants.UNKNOWN;
        //? if >=26.1 {
        /*return new KeyMapping("key.minimalbackup.create_backup",
                key.getType(), key.getValue(), CATEGORY);
        *///?} else {
        return new KeyMapping("key.minimalbackup.create_backup",
                key.getType(), key.getValue(), "key.categories.minimalbackup");
        //?}
    }

    /** Snapshot name used by the create dialog and the quick-create binding. */
    public static String defaultBackupName() {
        return LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
    }
}
