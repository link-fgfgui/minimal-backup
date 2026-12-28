package io.github.linkfgfgui.minimalbackup.server;

import java.nio.file.Path;

/** Exposes the actual directory selected by each vanilla SavedData storage. */
public interface SavedDataFolder {
    Path minimalbackup$dataFolder();
}
