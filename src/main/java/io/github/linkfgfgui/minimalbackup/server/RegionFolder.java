package io.github.linkfgfgui.minimalbackup.server;

import java.nio.file.Path;

/** Shared by the live chunk hooks and the baseline scanner. */
public interface RegionFolder {
    Path minimalbackup$folder();
}
