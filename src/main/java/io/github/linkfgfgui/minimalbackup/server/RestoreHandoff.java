package io.github.linkfgfgui.minimalbackup.server;

import net.minecraft.network.chat.Component;

/**
 * Shared disconnect messages for restore shutdowns. Both messages use
 * {@link Component#translatableWithFallback} so modded clients get localized text while vanilla
 * clients still see a clear English message instead of a raw translation key.
 */
public final class RestoreHandoff {
    public static final String RECONNECT_KEY = "minimalbackup.restore.reconnect";
    public static final String RECONNECT_FALLBACK =
            "Minimal Backup: restoring a snapshot; the server is stopping for restart. Please reconnect shortly.";
    public static final String LOCAL_RELOAD_KEY = "minimalbackup.restore.local_reload";
    public static final String LOCAL_RELOAD_FALLBACK =
            "Minimal Backup: restoring a snapshot; reloading the world.";

    private RestoreHandoff() {
    }

    public static Component reconnectMessage() {
        return Component.translatableWithFallback(RECONNECT_KEY, RECONNECT_FALLBACK);
    }

    public static Component localReloadMessage() {
        return Component.translatableWithFallback(LOCAL_RELOAD_KEY, LOCAL_RELOAD_FALLBACK);
    }
}
