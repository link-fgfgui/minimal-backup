package io.github.linkfgfgui.minimalbackup.engine;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** P1 content addressing, full manifests, OFF state, branches, materialization and GC. */
final class TestExtraFileStore {
    private TestExtraFileStore() {
    }

    static void run() throws Exception {
        Path temp = TestSupport.tempDir("extra-store");
        try {
            store(temp);
        } finally {
            TestSupport.deleteTree(temp);
        }
    }

    private static void store(Path temp) throws Exception {
        Path world = temp.resolve("world");
        Path vault = temp.resolve("vault");
        Path root = vault.resolve("minimalbackup_snapshots");
        Files.createDirectories(world);
        Files.createDirectories(root);
        Files.writeString(root.resolve("vault.owner"), "worldDir=" + world.toAbsolutePath() + "\n",
                StandardCharsets.UTF_8);
        ExtraFilePolicy policy = ExtraFilePolicy.compile(List.of("json", "snbt"),
                ExtraFilePolicy.DEFAULT_EXCLUDES);
        byte[] a1 = TestSupport.text("{\"a\":1}");
        byte[] quest1 = TestSupport.text("{progress:1}");
        TestSupport.write(world.resolve("stats/a.json"), a1);
        TestSupport.write(world.resolve("ftbquests/team.snbt"), quest1);
        TestSupport.write(world.resolve("serverconfig/mod.json"), TestSupport.text("keep"));
        TestSupport.write(world.resolve("datapacks/test.json"), TestSupport.text("keep"));

        try (ExtraFileStore.Plan first = ExtraFileStore.prepare(world, root, "", 0, true,
                policy, 3)) {
            TestSupport.eq(2, first.scan().entries().size(), "S1 recursive scope");
            TestSupport.check(first.changed(), "first full capture establishes coverage");
            ExtraFileStore.publish(root, first, "S1", 1, "");
        }
        Timeline timeline = Timeline.empty();
        timeline.add(TestSupport.snap("S1", 1, ""));
        timeline.setHead("S1");

        byte[] a2 = TestSupport.text("{\"a\":2}");
        byte[] b2 = TestSupport.text("{\"b\":2}");
        TestSupport.write(world.resolve("stats/a.json"), a2);
        TestSupport.write(world.resolve("stats/b.json"), b2);
        Files.delete(world.resolve("ftbquests/team.snbt"));
        try (ExtraFileStore.Plan second = ExtraFileStore.prepare(world, root, "S1", 1, true,
                policy, 3)) {
            TestSupport.eq(2, second.scan().entries().size(), "S2 full inventory");
            TestSupport.check(second.changed(), "S2 file change detected");
            ExtraFileStore.publish(root, second, "S2", 2, "S1");
        }
        timeline.add(TestSupport.snap("S2", 2, "S1"));
        timeline.setHead("S2");

        ExtraFileStore.Manifest firstManifest = ExtraFileStore.read(root, "S1", 1);
        TestSupport.eq(ExtraFileStore.Coverage.FULL, firstManifest.coverage(), "S1 FULL");
        ExtraFileStore.RestorePreview preview = ExtraFileStore.preview(world, root, firstManifest,
                policy);
        TestSupport.eq(1, preview.added(), "preview counts target files absent on disk");
        TestSupport.eq(1, preview.replaced(), "preview counts changed target files");
        TestSupport.eq(1, preview.deleted(), "preview counts later files in FULL scope");
        TestSupport.check(preview.needsConfirmation(), "deletion requires confirmation");
        TestSupport.write(world.resolve("stats/new.json"), TestSupport.text("new"));
        ExtraFileStore.RestorePreview expanded = ExtraFileStore.preview(world, root, firstManifest,
                policy);
        TestSupport.eq(2, expanded.deleted(), "preview sees newly added deletion candidate");
        TestSupport.check(!preview.fingerprint().equals(expanded.fingerprint()),
                "deletion-set changes alter confirmation fingerprint");
        Files.delete(world.resolve("stats/new.json"));
        ExtraFileStore.RestoreReport restoreFirst = ExtraFileStore.materialize(world, root,
                firstManifest, policy);
        TestSupport.eq(2, restoreFirst.restored(), "S1 restores JSON and SNBT");
        TestSupport.eq(1, restoreFirst.deleted(), "S1 removes later JSON file");
        TestSupport.bytesEq(a1, Files.readAllBytes(world.resolve("stats/a.json")), "S1 JSON bytes");
        TestSupport.bytesEq(quest1, Files.readAllBytes(world.resolve("ftbquests/team.snbt")),
                "S1 SNBT bytes");
        TestSupport.check(!Files.exists(world.resolve("stats/b.json")), "later file deleted");
        TestSupport.check(Files.exists(world.resolve("serverconfig/mod.json")),
                "protected serverconfig preserved");
        TestSupport.check(Files.exists(world.resolve("datapacks/test.json")),
                "protected datapack preserved");

        ExtraFileStore.Manifest secondManifest = ExtraFileStore.read(root, "S2", 2);
        ExtraFileStore.materialize(world, root, secondManifest, policy);
        TestSupport.bytesEq(a2, Files.readAllBytes(world.resolve("stats/a.json")), "S2 JSON bytes");
        TestSupport.bytesEq(b2, Files.readAllBytes(world.resolve("stats/b.json")), "S2 new file bytes");
        TestSupport.check(!Files.exists(world.resolve("ftbquests/team.snbt")), "S2 deleted SNBT");

        ExtraFilePolicy protectedStats = ExtraFilePolicy.compile(List.of("json", "snbt"),
                List.of("datapacks/**", "serverconfig/**", "generated/**", "stats/**"));
        ExtraFileStore.RestoreReport partial = ExtraFileStore.materialize(world, root,
                firstManifest, protectedStats);
        TestSupport.check(partial.partial(), "current exclusions produce partial restore");
        TestSupport.check(partial.skipped() > 0, "current exclusions skip target files");
        TestSupport.bytesEq(a2, Files.readAllBytes(world.resolve("stats/a.json")),
                "new current exclusion preserves newer bytes");

        ExtraFileStore.RestoreReport offNoop = ExtraFileStore.materialize(world, root,
                new ExtraFileStore.Manifest("S3", 3, "S2", ExtraFileStore.Coverage.OFF,
                        policy.extensions(), policy.excludes(), java.util.Map.of(), ""), policy);
        TestSupport.eq(0, offNoop.restored(), "OFF does not inherit older file contents");

        try (ExtraFileStore.Plan off = ExtraFileStore.prepare(world, root, "S2", 2, false,
                policy, 3)) {
            ExtraFileStore.publish(root, off, "S3", 3, "S2");
        }
        timeline.add(TestSupport.snap("S3", 3, "S2"));
        timeline.setHead("S3");
        TestSupport.eq(ExtraFileStore.Coverage.OFF,
                ExtraFileStore.read(root, "S3", 3).coverage(), "disabled snapshot is OFF");

        byte[] branch = TestSupport.text("branch");
        TestSupport.write(world.resolve("stats/branch.json"), branch);
        try (ExtraFileStore.Plan side = ExtraFileStore.prepare(world, root, "S1", 1, true,
                policy, 3)) {
            ExtraFileStore.publish(root, side, "S4", 4, "S1");
        }
        timeline.add(TestSupport.snap("S4", 4, "S1"));
        timeline.setHead("S4");
        TestSupport.eq(ExtraFileStore.Coverage.FULL,
                ExtraFileStore.read(root, "S4", 4).coverage(), "side branch FULL");
        TestSupport.check(ExtraFileStore.collectGarbage(root, timeline) >= 0,
                "GC validates all live branch manifests");
        TestSupport.write(root.resolve("extra/manifests/S99.manifest"), TestSupport.text("orphan"));
        TestSupport.write(root.resolve("extra/staging/interrupted/object.zst"),
                TestSupport.text("partial"));
        SelfHealing.Report healed = new SelfHealing().heal(root, timeline);
        TestSupport.check(healed.extraFilesCleaned() >= 2,
                "self-heal removes orphan manifest and interrupted staging");
        TestSupport.check(!Files.exists(root.resolve("extra/manifests/S99.manifest")),
                "orphan manifest removed");
        ExtraFileStore.verify(root, "S1", 1);
        ExtraFileStore.verify(root, "S2", 2);
        ExtraFileStore.verify(root, "S4", 4);

        Path missing = root.resolve("extra/manifests/S2.manifest");
        byte[] original = Files.readAllBytes(missing);
        Files.write(missing, new byte[]{0, 1, 2});
        try {
            ExtraFileStore.read(root, "S2", 2);
            throw new AssertionError("corrupt manifest accepted");
        } catch (java.io.IOException expected) {
            TestSupport.check(expected.getMessage().contains("length"), "corruption reported");
        }
        Files.write(missing, original);
    }
}
