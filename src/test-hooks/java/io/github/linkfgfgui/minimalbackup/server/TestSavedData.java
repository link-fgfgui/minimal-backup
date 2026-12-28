package io.github.linkfgfgui.minimalbackup.server;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.util.List;

final class TestSavedData {
    private TestSavedData() {
    }

    static void run(Path gameDir) throws Exception {
        Path world = HookTestSupport.world(gameDir, "SavedDataWorld");
        BackupRuntime runtime = BackupRuntime.init(world);
        Path folder = world.resolve("dimensions/example/forest/data");
        List<Path> files = List.of(folder.resolve("minecraft/maps/id.dat"),
                folder.resolve("example/maps/id.dat"), folder.resolve("legacy.dat"));
        for (int i = 0; i < files.size(); i++) {
            Path path = files.get(i);
            Files.createDirectories(path.getParent());
            Files.write(path, NbtCodec.toBytes(HookTestSupport.tag("baseline" + i, i)));
        }
        Files.writeString(folder.resolve("ignored.dat_old"), "ignored");
        FullBaselineImporter.Report report = new FullBaselineImporter.Report();
        FullBaselineImporter.importFolder(runtime, folder, report);
        HookTestSupport.eq(3L, report.filesCaptured, "recursive baseline");
        HookTestSupport.eq(0L, report.failures, "non-data files ignored");
        runtime.createSnapshot("test", "baseline");
        Path later = folder.resolve("later.dat");
        runtime.captureFileWrite(later, HookTestSupport.tag("later", 1), () -> null);
        Files.write(later, NbtCodec.toBytes(HookTestSupport.tag("later", 1)));
        runtime.createSnapshot("test", "later");
        runtime.arm("S1");
        for (int i = 0; i < files.size(); i++) {
            Path path = files.get(i);
            Files.delete(path);
            HookTestSupport.check(BackupHooks.savedDataExists(path, new LinkOption[0]), "deleted file visible");
            try (InputStream in = BackupHooks.openSavedData(path, new OpenOption[0])) {
                HookTestSupport.eq("baseline" + i, HookTestSupport.text(in.readAllBytes()), "namespace isolation");
            }
        }
        HookTestSupport.check(!BackupHooks.savedDataExists(later, new LinkOption[0]), "later file hidden");
        runtime.disarm();
        HookTestSupport.check(BackupHooks.savedDataExists(later, new LinkOption[0]), "disk passthrough");
    }
}
