package io.github.linkfgfgui.minimalbackup.config;

/**
 * Dedicated server restart strategy for restores. Single-player and LAN worlds always reload
 * through the client and ignore this option.
 */
public enum RestartMode {
    /** Use in-process replacement when preflight passes; otherwise fall back to external stop. */
    AUTO,
    /** Require in-process replacement; refuse before writing markers if preflight fails. */
    IN_PROCESS,
    /** Write restore.marker and stop normally for an external supervisor or manual start. */
    EXTERNAL
}
