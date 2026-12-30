package io.github.linkfgfgui.minimalbackup.server;

import io.github.linkfgfgui.minimalbackup.config.ConfigHolder;
import io.github.linkfgfgui.minimalbackup.engine.Snapshot;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** H8: JSON 建点接入、仅 JSON 变化也能建点、首槽 icon、回滚物化。 */
public final class TestJsonWiring {
    private TestJsonWiring() {
    }

    public static void run(Path gameDir) throws Exception {
        Path world = HookTestSupport.world(gameDir, "JsonWorld");
        Files.createDirectories(world.resolve("advancements"));
        Files.createDirectories(world.resolve("stats"));
        Files.createDirectories(world.resolve("ftbquests/nested"));
        byte[] a1 = bytes("{\"a\":1}");
        byte[] b1 = bytes("{\"b\":1}");
        byte[] a2 = bytes("{\"a\":2}");
        byte[] quest1 = bytes("{progress:1}");
        byte[] icon = new byte[]{1, 2, 3, 4};
        Files.write(world.resolve("advancements/p.json"), a1);
        Files.write(world.resolve("stats/p.json"), b1);
        Files.write(world.resolve("ftbquests/nested/team.snbt"), quest1);
        Files.write(world.resolve("icon.png"), icon);

        Object previous = ConfigHolder.values().bool("backup.copyJson");
        Object oldExtensions = ConfigHolder.values().strings("backup.extraFileExtensions");
        ConfigHolder.values().set("backup.copyJson", true);
        ConfigHolder.values().set("backup.extraFileExtensions", java.util.List.of("json", "snbt"));
        try {
            BackupRuntime runtime = BackupRuntime.init(world);
            Path root = runtime.snapshotRoot();

            // 只有 JSON 变化、NBT 缓冲区为空，仍然建点。
            Snapshot s1 = runtime.createSnapshot("test", "json only");
            HookTestSupport.eq("S1", s1.slot(), "json-only snapshot");
            HookTestSupport.eq(3, io.github.linkfgfgui.minimalbackup.engine.ExtraFileStore
                    .read(root, "S1", 1).entries().size(), "recursive JSON and SNBT manifest");
            HookTestSupport.check(Files.isRegularFile(root.resolve("icon.png")),
                    "icon copied at first snapshot");
            HookTestSupport.eq(icon.length,
                    (int) Files.size(root.resolve("icon.png")), "icon is verbatim");

            // 内容未变：不应产生空快照。
            HookTestSupport.expectIOException(() -> runtime.createSnapshot("test", "nothing"),
                    "no changes captured", "unchanged json does not checkpoint");

            Files.write(world.resolve("advancements/p.json"), a2);
            Snapshot s2 = runtime.createSnapshot("test", "json changed");
            HookTestSupport.eq("S2", s2.slot(), "second snapshot");
            HookTestSupport.check(io.github.linkfgfgui.minimalbackup.engine.ExtraFileStore
                    .read(root, "S2", 2).entries().containsKey("advancements/p.json"),
                    "changed recursive entry at S2");

            // 回滚到 S1：level.dat 的读取触发 JSON 物化。
            runtime.arm("S1");
            runtime.resolveFile(world.resolve("level.dat"));
            HookTestSupport.check(java.util.Arrays.equals(a1,
                    Files.readAllBytes(world.resolve("advancements/p.json"))),
                    "S1 json restored");
            HookTestSupport.check(java.util.Arrays.equals(quest1,
                    Files.readAllBytes(world.resolve("ftbquests/nested/team.snbt"))),
                    "nested SNBT restored");
            runtime.disarm();

            runtime.arm("S2");
            runtime.resolveFile(world.resolve("level.dat"));
            HookTestSupport.check(java.util.Arrays.equals(a2,
                    Files.readAllBytes(world.resolve("advancements/p.json"))),
                    "S2 json restored");
            runtime.disarm();

            // 校验把 JSON 副本算入目标数，且不报错。
            BackupRuntime.VerifyReport report = runtime.verify("S2");
            HookTestSupport.check(report.targets >= 2, "verify counts json targets");
            HookTestSupport.eq(0L, report.failures, "verify has no failures");

            // P2: unfinished persistent extra-file restore transaction resumes automatically on
            // BackupRuntime.init() before world load, and corrupt journal refuses world open!
            io.github.linkfgfgui.minimalbackup.engine.ExtraFileStore.Manifest m1 =
                    io.github.linkfgfgui.minimalbackup.engine.ExtraFileStore.read(root, "S1", 1);
            io.github.linkfgfgui.minimalbackup.engine.ExtraFileStore.Entry e1 =
                    m1.entries().get("advancements/p.json");
            io.github.linkfgfgui.minimalbackup.engine.ExtraFileTransaction.write(root,
                    new io.github.linkfgfgui.minimalbackup.engine.ExtraFileTransaction.Journal(
                            world.toRealPath().toString(), "S1", 1, m1.digest(), "",
                            java.util.List.of("json", "snbt"),
                            io.github.linkfgfgui.minimalbackup.engine.ExtraFilePolicy.DEFAULT_EXCLUDES,
                            0, 0, 0,
                            java.util.List.of(io.github.linkfgfgui.minimalbackup.engine.ExtraFileTransaction.Op.put(e1))));
            HookTestSupport.expectIOException(runtime::collectGarbage, "transaction is pending",
                    "GC refuses while restore transaction is pending");

            // Force re-init via an intervening world so BackupRuntime.init() runs fresh for JsonWorld.
            BackupRuntime.init(HookTestSupport.world(gameDir, "JsonOtherWorld"));
            BackupRuntime resumed = BackupRuntime.init(world);
            HookTestSupport.check(!io.github.linkfgfgui.minimalbackup.engine.ExtraFileStore
                    .hasPendingTransaction(resumed.snapshotRoot()),
                    "init() resumed and cleared pending extra-file transaction");
            HookTestSupport.check(java.util.Arrays.equals(a1,
                    Files.readAllBytes(world.resolve("advancements/p.json"))),
                    "init() restored file from pending transaction before world load");

            // Corrupt journal must abort init() with IllegalStateException (refusing partial world open).
            Files.write(io.github.linkfgfgui.minimalbackup.engine.ExtraFileTransaction.path(root),
                    new byte[]{9, 8, 7});
            BackupRuntime.init(HookTestSupport.world(gameDir, "JsonOtherWorld2"));
            boolean refused = false;
            try {
                BackupRuntime.init(world);
            } catch (IllegalStateException expected) {
                refused = true;
            }
            HookTestSupport.check(refused, "corrupt pending transaction refuses to open world");
            io.github.linkfgfgui.minimalbackup.engine.ExtraFileTransaction.delete(root);
        } finally {
            ConfigHolder.values().set("backup.copyJson", previous);
            ConfigHolder.values().set("backup.extraFileExtensions", oldExtensions);
        }
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
