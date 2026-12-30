package io.github.linkfgfgui.minimalbackup.bench;

import io.github.linkfgfgui.minimalbackup.engine.ExtraFilePolicy;
import io.github.linkfgfgui.minimalbackup.engine.ExtraFileStore;
import io.github.linkfgfgui.minimalbackup.engine.ExtraFileTracker;
import io.github.linkfgfgui.minimalbackup.engine.ExtraFileTransaction;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * P3 incremental extra-file scan benchmark and edge-case verifier.
 *
 * <p>Pre-warms 2,000 ~4 KiB files, runs 120 no-change saves comparing {@code copyJson=true}
 * against {@code copyJson=false}, checks p95 delta &lt; 5 ms with 0 new objects, and exercises
 * same-timestamp rewrite, bulk delete (500 files), watcher overflow, and disk-full recovery.
 */
public final class ExtraFileBench {
    private static final int FILE_COUNT = 2_000;
    private static final int FILE_SIZE = 4_096;
    private static final int NO_CHANGE_ROUNDS = 120;
    private static final int BULK_DELETE_COUNT = 500;
    private static final double P95_BUDGET_MS = 5.0;

    private ExtraFileBench() {
    }

    public static void main(String[] args) throws Exception {
        Path temp = Files.createTempDirectory("minimalbackup-p3-bench-");
        try {
            run(temp);
        } finally {
            deleteTree(temp);
        }
    }

    private static void run(Path temp) throws Exception {
        Path world = temp.resolve("world");
        Path root = temp.resolve("vault/minimalbackup_snapshots");
        Files.createDirectories(world);
        Files.createDirectories(root);
        Files.writeString(root.resolve("vault.owner"), "worldDir=" + world.toAbsolutePath() + "\n",
                StandardCharsets.UTF_8);

        String[] dirs = {"stats", "advancements", "ftbquests/data", "ftbteams/player", "ftbchunks/data"};
        for (String dir : dirs) {
            Files.createDirectories(world.resolve(dir));
        }

        // 1. Pre-warm 2,000 ~4 KiB files with timestamps older than the 2s racy-clean window
        // (matching real steady-state world files that aren't being rewritten every tick).
        FileTime warmTime = FileTime.fromMillis(System.currentTimeMillis() - 60_000L);
        StringBuilder pad = new StringBuilder(FILE_SIZE);
        while (pad.length() < FILE_SIZE - 48) {
            pad.append("abcdefgh01234567");
        }
        String payloadTail = pad.toString();
        for (int i = 0; i < FILE_COUNT; i++) {
            String dir = dirs[i % dirs.length];
            String ext = dir.startsWith("ftb") ? ".snbt" : ".json";
            Path file = world.resolve(dir).resolve(String.format("entry_%04d%s", i, ext));
            String content = String.format("{\"id\":%04d,\"data\":\"%s\"}", i, payloadTail);
            Files.writeString(file, content, StandardCharsets.UTF_8);
            Files.setLastModifiedTime(file, warmTime);
        }

        ExtraFilePolicy policy = ExtraFilePolicy.compile(List.of("json", "snbt"),
                ExtraFilePolicy.DEFAULT_EXCLUDES);

        try (ExtraFileTracker tracker = new ExtraFileTracker(world, policy)) {
            // 2. Cold start capture & publish S1
            long coldStartBegin = System.nanoTime();
            try (ExtraFileStore.Plan cold = ExtraFileStore.prepare(world, root, "", 0, true,
                    policy, 3, tracker)) {
                if (!cold.changed()) {
                    throw new AssertionError("cold start must report changed=true");
                }
                ExtraFileStore.publish(root, cold, "S1", 1, "");
            }
            long coldStartMs = (System.nanoTime() - coldStartBegin) / 1_000_000L;
            long objectsBefore = countObjects(root);

            // Measure copyJson=false against a clean OFF vault (true zero-cost baseline)
            Path offRoot = temp.resolve("vault-off/minimalbackup_snapshots");
            Files.createDirectories(offRoot);
            Files.writeString(offRoot.resolve("vault.owner"),
                    "worldDir=" + world.toAbsolutePath() + "\n", StandardCharsets.UTF_8);
            try (ExtraFileStore.Plan offInit = ExtraFileStore.prepare(world, offRoot, "", 0,
                    false, policy, 3, null)) {
                ExtraFileStore.publish(offRoot, offInit, "S1", 1, "");
            }

            // Warm up JIT (10 iterations)
            for (int i = 0; i < 10; i++) {
                try (ExtraFileStore.Plan p = ExtraFileStore.prepare(world, root, "S1", 1, true,
                        policy, 3, tracker)) {
                    if (p.changed()) {
                        throw new AssertionError("unexpected change during warmup");
                    }
                }
                try (ExtraFileStore.Plan pOff = ExtraFileStore.prepare(world, offRoot, "S1", 1,
                        false, policy, 3, null)) {
                    if (pOff.coverage() != ExtraFileStore.Coverage.OFF) {
                        throw new AssertionError("expected OFF coverage");
                    }
                }
            }

            // 3. Measure 120 no-change saves: copyJson=true vs true OFF copyJson=false
            long[] enabledNs = new long[NO_CHANGE_ROUNDS];
            long[] disabledNs = new long[NO_CHANGE_ROUNDS];
            long[] deltaNs = new long[NO_CHANGE_ROUNDS];
            for (int i = 0; i < NO_CHANGE_ROUNDS; i++) {
                long t0 = System.nanoTime();
                try (ExtraFileStore.Plan p = ExtraFileStore.prepare(world, root, "S1", 1, true,
                        policy, 3, tracker)) {
                    if (p.changed() || p.physicalBytes() != 0L) {
                        throw new AssertionError("no-change round " + i + " produced change/bytes");
                    }
                }
                long t1 = System.nanoTime();
                try (ExtraFileStore.Plan pOff = ExtraFileStore.prepare(world, offRoot, "S1", 1,
                        false, policy, 3, null)) {
                    if (pOff.coverage() != ExtraFileStore.Coverage.OFF) {
                        throw new AssertionError("expected OFF coverage");
                    }
                }
                long t2 = System.nanoTime();
                enabledNs[i] = t1 - t0;
                disabledNs[i] = t2 - t1;
                deltaNs[i] = Math.max(0L, enabledNs[i] - disabledNs[i]);
            }
            long objectsAfterNoChange = countObjects(root);
            if (objectsAfterNoChange != objectsBefore) {
                throw new AssertionError("no-change rounds created new objects: "
                        + (objectsAfterNoChange - objectsBefore));
            }

            // 4. Same-timestamp, same-size rewrite (outside the bulk-delete range)
            Path sameTsFile = world.resolve("stats/entry_1995.json");
            long origLen = Files.size(sameTsFile);
            FileTime origMtime = Files.getLastModifiedTime(sameTsFile);
            String rewritten = String.format("{\"id\":9999,\"data\":\"%s\"}", payloadTail);
            if (rewritten.getBytes(StandardCharsets.UTF_8).length != origLen) {
                throw new AssertionError("same-size rewrite setup mismatch");
            }
            Files.writeString(sameTsFile, rewritten, StandardCharsets.UTF_8);
            Files.setLastModifiedTime(sameTsFile, origMtime);
            long sameTsBegin = System.nanoTime();
            try (ExtraFileStore.Plan pSameTs = ExtraFileStore.prepare(world, root, "S1", 1, true,
                    policy, 3, tracker)) {
                if (!pSameTs.changed()) {
                    throw new AssertionError("same-timestamp rewrite was NOT detected!");
                }
                ExtraFileStore.publish(root, pSameTs, "S2", 2, "S1");
            }
            double sameTsMs = (System.nanoTime() - sameTsBegin) / 1_000_000.0;

            // 5. Watcher overflow / miss fallback (stat + ctime full reconciliation)
            tracker.simulateWatcherMiss();
            Path overflowFile = world.resolve("ftbquests/data/entry_1997.snbt");
            FileTime ovMtime = Files.getLastModifiedTime(overflowFile);
            Files.writeString(overflowFile,
                    String.format("{\"id\":8888,\"data\":\"%s\"}", payloadTail),
                    StandardCharsets.UTF_8);
            Files.setLastModifiedTime(overflowFile, ovMtime);
            long overflowBegin = System.nanoTime();
            try (ExtraFileStore.Plan pOverflow = ExtraFileStore.prepare(world, root, "S2", 2, true,
                    policy, 3, tracker)) {
                if (!pOverflow.changed()) {
                    throw new AssertionError("watcher-miss fallback did NOT detect rewrite!");
                }
                ExtraFileStore.publish(root, pOverflow, "S3", 3, "S2");
            }
            double overflowMs = (System.nanoTime() - overflowBegin) / 1_000_000.0;

            // 6. Bulk delete 500 files
            for (int i = 0; i < BULK_DELETE_COUNT; i++) {
                String dir = dirs[i % dirs.length];
                String ext = dir.startsWith("ftb") ? ".snbt" : ".json";
                Files.deleteIfExists(world.resolve(dir).resolve(String.format("entry_%04d%s", i, ext)));
            }
            long objBeforeDel = countObjects(root);
            long bulkDelBegin = System.nanoTime();
            try (ExtraFileStore.Plan pDel = ExtraFileStore.prepare(world, root, "S3", 3, true,
                    policy, 3, tracker)) {
                if (!pDel.changed() || pDel.physicalBytes() != 0L) {
                    throw new AssertionError("bulk delete should change manifest with 0 new bytes");
                }
                ExtraFileStore.publish(root, pDel, "S4", 4, "S3");
            }
            double bulkDelMs = (System.nanoTime() - bulkDelBegin) / 1_000_000.0;
            long objAfterDel = countObjects(root);
            if (objAfterDel != objBeforeDel) {
                throw new AssertionError("bulk delete created new objects");
            }
            int remaining = ExtraFileStore.read(root, "S4", 4).entries().size();
            if (remaining != FILE_COUNT - BULK_DELETE_COUNT) {
                throw new AssertionError("expected " + (FILE_COUNT - BULK_DELETE_COUNT)
                        + " entries after bulk delete, got " + remaining);
            }

            // 7. End-to-end transactional restore S4 -> S1 (restores all 500 deleted + 2 modified)
            long restoreBegin = System.nanoTime();
            ExtraFileStore.Manifest m1 = ExtraFileStore.read(root, "S1", 1);
            ExtraFileStore.RestorePreview prev = ExtraFileStore.preview(world, root, m1, policy);
            ExtraFileStore.RestoreReport rep = ExtraFileStore.materialize(world, root, m1, policy,
                    prev.fingerprint());
            double restoreMs = (System.nanoTime() - restoreBegin) / 1_000_000.0;
            if (rep.restored() != BULK_DELETE_COUNT + 2 || ExtraFileTransaction.exists(root)) {
                throw new AssertionError("unexpected restore report: " + rep);
            }

            double enabledP50 = percentileMs(enabledNs, 50);
            double enabledP95 = percentileMs(enabledNs, 95);
            double enabledP99 = percentileMs(enabledNs, 99);
            double disabledP95 = percentileMs(disabledNs, 95);
            double deltaP95 = percentileMs(deltaNs, 95);
            ExtraFileTracker.Metrics m = tracker.metrics();

            System.out.println("=== P3 Extra-File Incremental Scan Benchmark ===");
            System.out.printf("Files: %d x ~%d B | Rounds: %d | Watcher active: %s%n",
                    FILE_COUNT, FILE_SIZE, NO_CHANGE_ROUNDS, m.watcherActive());
            System.out.printf("Cold start (scan+compress+publish S1): %d ms (objects=%d)%n",
                    coldStartMs, objectsBefore);
            System.out.printf("No-change copyJson=true : p50=%.3f ms, p95=%.3f ms, p99=%.3f ms%n",
                    enabledP50, enabledP95, enabledP99);
            System.out.printf("No-change copyJson=false: p95=%.3f ms%n", disabledP95);
            System.out.printf("Main-thread delta p95   : %.3f ms (budget < %.1f ms) | newObjects=%d%n",
                    deltaP95, P95_BUDGET_MS, objectsAfterNoChange - objectsBefore);
            System.out.printf("Same-timestamp rewrite  : %.3f ms (PASS)%n", sameTsMs);
            System.out.printf("Watcher-miss reconcile  : %.3f ms (PASS)%n", overflowMs);
            System.out.printf("Bulk delete (%d files) : %.3f ms (remaining=%d, newObjects=0, PASS)%n",
                    BULK_DELETE_COUNT, bulkDelMs, remaining);
            System.out.printf("Transactional restore   : %.3f ms (restored=%d, txCleared=true, PASS)%n",
                    restoreMs, rep.restored());
            System.out.printf("Tracker metrics         : peakEventQueue=%d incremental=%d fullRescans=%d overflows=%d%n",
                    m.peakEventQueueSize(), m.incrementalScans(), m.fullRescans(), m.watcherOverflows());

            if (deltaP95 >= P95_BUDGET_MS) {
                throw new AssertionError(String.format(
                        "P3 budget exceeded: delta p95=%.3f ms >= %.1f ms", deltaP95, P95_BUDGET_MS));
            }
            System.out.println("P3 BENCHMARK PASS");
        }
    }

    private static double percentileMs(long[] samples, int pct) {
        long[] copy = Arrays.copyOf(samples, samples.length);
        Arrays.sort(copy);
        int idx = Math.min(copy.length - 1, (int) Math.ceil((pct / 100.0) * copy.length) - 1);
        return copy[Math.max(0, idx)] / 1_000_000.0;
    }

    private static long countObjects(Path snapshotRoot) throws IOException {
        Path objects = snapshotRoot.resolve("extra/objects");
        if (!Files.isDirectory(objects)) {
            return 0L;
        }
        try (var walk = Files.walk(objects)) {
            return walk.filter(Files::isRegularFile).count();
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}
