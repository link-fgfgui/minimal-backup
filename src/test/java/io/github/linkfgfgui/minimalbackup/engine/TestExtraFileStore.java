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

        testTransactionalInterruptAndResume(temp);
        testIncrementalTrackerAndEdgeCases(temp);
    }

    private static void testTransactionalInterruptAndResume(Path temp) throws Exception {
        Path txRoot = temp.resolve("tx-test");
        Path world = txRoot.resolve("world");
        Path vault = txRoot.resolve("vault");
        Path root = vault.resolve("minimalbackup_snapshots");
        Files.createDirectories(world);
        Files.createDirectories(root);
        Files.writeString(root.resolve("vault.owner"), "worldDir=" + world.toAbsolutePath() + "\n",
                StandardCharsets.UTF_8);

        ExtraFilePolicy policy = ExtraFilePolicy.compile(List.of("json", "snbt"),
                ExtraFilePolicy.DEFAULT_EXCLUDES);
        byte[] s1a = TestSupport.text("{\"v\":\"s1-a\"}");
        byte[] s1b = TestSupport.text("{quest:\"s1-b\"}");
        TestSupport.write(world.resolve("stats/a.json"), s1a);
        TestSupport.write(world.resolve("ftbquests/b.snbt"), s1b);
        try (ExtraFileStore.Plan p1 = ExtraFileStore.prepare(world, root, "", 0, true, policy, 3)) {
            ExtraFileStore.publish(root, p1, "S1", 1, "");
        }
        Timeline timeline = Timeline.empty();
        timeline.add(TestSupport.snap("S1", 1, ""));
        timeline.setHead("S1");

        // Advance to S2: modify a, delete b, add c & d.
        byte[] s2a = TestSupport.text("{\"v\":\"s2-a\"}");
        byte[] s2c = TestSupport.text("{\"v\":\"s2-c\"}");
        byte[] s2d = TestSupport.text("{\"v\":\"s2-d\"}");
        TestSupport.write(world.resolve("stats/a.json"), s2a);
        Files.delete(world.resolve("ftbquests/b.snbt"));
        TestSupport.write(world.resolve("stats/c.json"), s2c);
        TestSupport.write(world.resolve("stats/d.json"), s2d);
        try (ExtraFileStore.Plan p2 = ExtraFileStore.prepare(world, root, "S1", 1, true, policy, 3)) {
            ExtraFileStore.publish(root, p2, "S2", 2, "S1");
        }
        timeline.add(TestSupport.snap("S2", 2, "S1"));
        timeline.setHead("S2");

        ExtraFileStore.Manifest m1 = ExtraFileStore.read(root, "S1", 1);
        ExtraFileStore.RestorePreview preview = ExtraFileStore.preview(world, root, m1, policy);

        // 1. Fingerprint mismatch at write boundary rejects cleanly without writing journal or files.
        try {
            ExtraFileStore.materialize(world, root, m1, policy, "deadbeef");
            throw new AssertionError("expected fingerprint mismatch rejection");
        } catch (java.io.IOException expected) {
            TestSupport.check(expected.getMessage().contains("impact changed"), "fingerprint rejection");
        }
        TestSupport.check(!ExtraFileStore.hasPendingTransaction(root), "no journal on rejected fingerprint");
        TestSupport.bytesEq(s2a, Files.readAllBytes(world.resolve("stats/a.json")), "world untouched");

        // 2. Interrupt mid-PUT (simulate disk full on op #1).
        try {
            ExtraFileStore.materializeTransactional(world, root, m1, policy, preview.fingerprint(),
                    (index, op) -> {
                        if (index == 1) {
                            throw new java.io.IOException("simulated disk full");
                        }
                    });
            throw new AssertionError("expected simulated mid-PUT failure");
        } catch (java.io.IOException expected) {
            TestSupport.check(expected.getMessage().contains("disk full"), "mid-PUT failure");
        }
        TestSupport.check(ExtraFileStore.hasPendingTransaction(root), "journal preserved on failure");

        // GC must preserve objects referenced by the unfinished transaction even if S1 is tombstoned!
        timeline.tombstone("S1");
        ExtraFileStore.collectGarbage(root, timeline);
        // Resume and interrupt again mid-DELETE to verify repeated idempotent retries!
        try {
            ExtraFileStore.resumePendingTransaction(world, root, (index, op) -> {
                if (op.kind() == ExtraFileTransaction.OpKind.DELETE && op.path().equals("stats/d.json")) {
                    throw new java.io.IOException("simulated mid-DELETE interruption");
                }
            });
            throw new AssertionError("expected simulated mid-DELETE failure");
        } catch (java.io.IOException expected) {
            TestSupport.check(expected.getMessage().contains("mid-DELETE"), "mid-DELETE failure");
        }
        TestSupport.check(ExtraFileStore.hasPendingTransaction(root), "journal preserved mid-DELETE");
        TestSupport.check(!Files.exists(world.resolve("stats/c.json")), "first DELETE already applied");
        TestSupport.check(Files.exists(world.resolve("stats/d.json")), "second DELETE still pending");

        // Final resume completes idempotently and removes the journal.
        ExtraFileStore.RestoreReport resumed = ExtraFileStore.resumePendingTransaction(world, root);
        TestSupport.check(resumed != null, "resumed report returned");
        TestSupport.check(!ExtraFileStore.hasPendingTransaction(root), "journal deleted on completion");
        TestSupport.bytesEq(s1a, Files.readAllBytes(world.resolve("stats/a.json")), "S1 a restored");
        TestSupport.bytesEq(s1b, Files.readAllBytes(world.resolve("ftbquests/b.snbt")), "S1 b restored");
        TestSupport.check(!Files.exists(world.resolve("stats/c.json")), "c deleted");
        TestSupport.check(!Files.exists(world.resolve("stats/d.json")), "d deleted");

        // 3. Wrong-world protection and corrupt journal rejection.
        Path otherWorld = txRoot.resolve("other-world");
        Files.createDirectories(otherWorld);
        ExtraFileTransaction.write(root, new ExtraFileTransaction.Journal(
                world.toRealPath().toString(), "S2", 2, m1.digest(), "",
                policy.extensions(), policy.excludes(), 0, 0, 0, List.of()));
        try {
            ExtraFileStore.resumePendingTransaction(otherWorld, root);
            throw new AssertionError("expected world identity mismatch rejection");
        } catch (java.io.IOException expected) {
            TestSupport.check(expected.getMessage().contains("belongs to"), "world mismatch rejected");
        }
        ExtraFileTransaction.delete(root);

        Files.write(ExtraFileTransaction.path(root), new byte[]{1, 2, 3});
        try {
            ExtraFileStore.resumePendingTransaction(world, root);
            throw new AssertionError("expected corrupt journal rejection");
        } catch (java.io.IOException expected) {
            TestSupport.check(expected.getMessage().contains("corrupt"), "corrupt journal rejected");
        }
        ExtraFileTransaction.delete(root);

        // 4. Online vs offline CLI consistency check (Rollback.run vs ExtraFileStore.materialize).
        Path cliDir = txRoot.resolve("cli-world");
        Files.createDirectories(cliDir);
        TestSupport.write(cliDir.resolve("stats/stale.json"), TestSupport.text("stale"));
        Rollback.Report cliReport = new Rollback(root, timeline, cliDir)
                .run(timeline.snapshot("S2"));
        TestSupport.check(cliReport.filesRestored() == 3 && cliReport.filesDeleted() == 1,
                "CLI rollback restores S2 extra files and deletes stale");
        TestSupport.bytesEq(s2a, Files.readAllBytes(cliDir.resolve("stats/a.json")), "CLI S2 a");
        TestSupport.bytesEq(s2c, Files.readAllBytes(cliDir.resolve("stats/c.json")), "CLI S2 c");
        TestSupport.bytesEq(s2d, Files.readAllBytes(cliDir.resolve("stats/d.json")), "CLI S2 d");
        TestSupport.check(!Files.exists(cliDir.resolve("stats/stale.json")), "CLI deleted stale");
    }

    private static void testIncrementalTrackerAndEdgeCases(Path temp) throws Exception {
        Path incRoot = temp.resolve("inc-test");
        Path world = incRoot.resolve("world");
        Path root = incRoot.resolve("vault/minimalbackup_snapshots");
        Files.createDirectories(world);
        Files.createDirectories(root);
        Files.writeString(root.resolve("vault.owner"), "worldDir=" + world.toAbsolutePath() + "\n",
                StandardCharsets.UTF_8);

        ExtraFilePolicy policy = ExtraFilePolicy.compile(List.of("json"),
                ExtraFilePolicy.DEFAULT_EXCLUDES);
        for (int i = 0; i < 40; i++) {
            TestSupport.write(world.resolve("stats/f" + i + ".json"),
                    TestSupport.text("{\"id\":" + i + ",\"pad\":\"0000\"}"));
        }

        try (ExtraFileTracker tracker = new ExtraFileTracker(world, policy)) {
            // Cold start
            try (ExtraFileStore.Plan p1 = ExtraFileStore.prepare(world, root, "", 0, true,
                    policy, 3, tracker)) {
                TestSupport.check(p1.changed(), "cold start changed");
                ExtraFileStore.publish(root, p1, "S1", 1, "");
            }
            // No-change incremental check -> changed=false, 0 physical bytes
            try (ExtraFileStore.Plan pNoop = ExtraFileStore.prepare(world, root, "S1", 1, true,
                    policy, 3, tracker)) {
                TestSupport.check(!pNoop.changed(), "no-change incremental detects unchanged");
                TestSupport.eq(0L, pNoop.physicalBytes(), "no-change stages 0 bytes");
            }
            // Same-timestamp, same-size in-place rewrite
            Path target = world.resolve("stats/f0.json");
            java.nio.file.attribute.FileTime origTime = Files.getLastModifiedTime(target);
            byte[] sameSize = TestSupport.text("{\"id\":0,\"pad\":\"9999\"}");
            TestSupport.eq(Files.size(target), (long) sameSize.length, "same size rewrite");
            Files.write(target, sameSize);
            Files.setLastModifiedTime(target, origTime);
            try (ExtraFileStore.Plan pSameTs = ExtraFileStore.prepare(world, root, "S1", 1, true,
                    policy, 3, tracker)) {
                TestSupport.check(pSameTs.changed(), "same-timestamp rewrite detected");
                ExtraFileStore.publish(root, pSameTs, "S2", 2, "S1");
            }
            // Simulated watcher miss / overflow + same-timestamp rewrite
            tracker.simulateWatcherMiss();
            byte[] sameSize2 = TestSupport.text("{\"id\":0,\"pad\":\"8888\"}");
            Files.write(target, sameSize2);
            Files.setLastModifiedTime(target, origTime);
            try (ExtraFileStore.Plan pMiss = ExtraFileStore.prepare(world, root, "S2", 2, true,
                    policy, 3, tracker)) {
                TestSupport.check(pMiss.changed(), "watcher-miss fallback detects rewrite");
                ExtraFileStore.publish(root, pMiss, "S3", 3, "S2");
            }
            // Bulk delete 20 files -> 0 new objects, manifest shrinks to 20 entries
            for (int i = 20; i < 40; i++) {
                Files.delete(world.resolve("stats/f" + i + ".json"));
            }
            try (ExtraFileStore.Plan pDel = ExtraFileStore.prepare(world, root, "S3", 3, true,
                    policy, 3, tracker)) {
                TestSupport.check(pDel.changed(), "bulk delete detected");
                TestSupport.eq(0L, pDel.physicalBytes(), "bulk delete creates 0 new objects");
                ExtraFileStore.publish(root, pDel, "S4", 4, "S3");
            }
            TestSupport.eq(20, ExtraFileStore.read(root, "S4", 4).entries().size(),
                    "bulk delete manifest has 20 entries");
        }
    }
}
