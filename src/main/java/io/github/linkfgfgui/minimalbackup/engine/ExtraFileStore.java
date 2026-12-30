package io.github.linkfgfgui.minimalbackup.engine;

import com.github.luben.zstd.ZstdInputStream;
import com.github.luben.zstd.ZstdOutputStream;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Content-addressed snapshots for JSON, SNBT and other configured ordinary files. */
public final class ExtraFileStore {
    private static final byte[] MANIFEST_MAGIC = {'M', 'B', 'E', 'X'};
    private static final int MANIFEST_VERSION = 1;
    private static final int MAX_MANIFEST_BYTES = 128 * 1024 * 1024;
    private static final int MAX_ENTRIES = 2_000_000;
    private static final String EXTRA_DIR = "extra";

    public enum Coverage {
        FULL,
        OFF,
        LEGACY
    }

    public record Entry(String path, long length, String sha256, long compressedLength) {
    }

    public record Manifest(String slot, int generation, String parentSlot, Coverage coverage,
                           List<String> extensions, List<String> excludes,
                           Map<String, Entry> entries, String digest) {
    }

    public record RestoreReport(Coverage coverage, int restored, int deleted, int unchanged,
                                int skipped, List<String> samples, boolean partial) {
    }

    public record RestorePreview(Coverage coverage, int added, int replaced, int deleted,
                                 int unchanged, int skipped, List<String> samples,
                                 boolean partial, String fingerprint) {
        public boolean needsConfirmation() {
            return deleted > 0 || partial;
        }

        public String summary() {
            return "Extra files (" + coverage + "): add=" + added + ", replace=" + replaced
                    + ", delete=" + deleted
                    + ", unchanged=" + unchanged + ", skipped=" + skipped
                    + (partial ? ", partial/incomplete" : "");
        }
    }

    public interface RestoreOpHook {
        void beforeOp(int index, ExtraFileTransaction.Op op) throws IOException;
    }

    public static final class Plan implements AutoCloseable {
        private final Coverage coverage;
        private final ExtraFilePolicy policy;
        private final Map<String, Entry> entries;
        private final Map<String, Path> stagedObjects;
        private final Path staging;
        private final long logicalBytes;
        private final long physicalBytes;
        private final boolean changed;
        private final ExtraFileScanner.Report scan;
        private final ExtraFileTracker tracker;
        private final Set<String> publishedHashes;

        private Plan(Coverage coverage, ExtraFilePolicy policy, Map<String, Entry> entries,
                     Map<String, Path> stagedObjects, Path staging, long logicalBytes,
                     long physicalBytes, boolean changed, ExtraFileScanner.Report scan,
                     ExtraFileTracker tracker, Set<String> publishedHashes) {
            this.coverage = coverage;
            this.policy = policy;
            this.entries = Collections.unmodifiableMap(new LinkedHashMap<>(entries));
            this.stagedObjects = Collections.unmodifiableMap(new LinkedHashMap<>(stagedObjects));
            this.staging = staging;
            this.logicalBytes = logicalBytes;
            this.physicalBytes = physicalBytes;
            this.changed = changed;
            this.scan = scan;
            this.tracker = tracker;
            this.publishedHashes = publishedHashes == null
                    ? Set.of() : Collections.unmodifiableSet(new LinkedHashSet<>(publishedHashes));
        }

        public Coverage coverage() { return coverage; }
        public ExtraFilePolicy policy() { return policy; }
        public boolean changed() { return changed; }
        public long logicalBytes() { return logicalBytes; }
        public long physicalBytes() { return physicalBytes; }
        public ExtraFileScanner.Report scan() { return scan; }

        @Override
        public void close() throws IOException {
            if (staging != null && Files.exists(staging, LinkOption.NOFOLLOW_LINKS)) {
                deleteTree(staging);
            }
        }
    }

    private ExtraFileStore() {
    }

    /** Freeze a stable full inventory (or OFF state) and stage only new compressed objects. */
    public static Plan prepare(Path worldDir, Path snapshotRoot, String parentSlot,
                               int parentGeneration, boolean enabled, ExtraFilePolicy policy,
                               int level) throws IOException {
        return prepare(worldDir, snapshotRoot, parentSlot, parentGeneration, enabled, policy,
                level, null);
    }

    /**
     * Freeze a stable full inventory (or OFF state) using an optional incremental
     * {@link ExtraFileTracker} to avoid re-reading clean files on no-change checkpoints.
     */
    public static Plan prepare(Path worldDir, Path snapshotRoot, String parentSlot,
                               int parentGeneration, boolean enabled, ExtraFilePolicy policy,
                               int level, ExtraFileTracker tracker) throws IOException {
        if (worldDir == null || snapshotRoot == null || policy == null) {
            throw new IllegalArgumentException("null extra-file checkpoint input");
        }
        if (!enabled) {
            Manifest parent = parentSlot == null || parentSlot.isEmpty()
                    ? null : read(snapshotRoot, parentSlot, parentGeneration);
            return new Plan(Coverage.OFF, policy, Map.of(), Map.of(), null, 0L, 0L,
                    parent == null || parent.coverage() != Coverage.OFF, null, null, Set.of());
        }
        Manifest parent = null;
        if (parentSlot != null && !parentSlot.isEmpty()) {
            Path mp = manifestPath(snapshotRoot, parentSlot);
            if (tracker != null) {
                parent = tracker.cachedManifest(mp, parentSlot, parentGeneration);
            }
            if (parent == null) {
                parent = read(snapshotRoot, parentSlot, parentGeneration);
                if (tracker != null && parent.coverage() == Coverage.FULL) {
                    tracker.rememberManifest(mp, parent);
                }
            }
        }
        if (tracker != null && tracker.matches(worldDir, policy)) {
            return prepareIncremental(worldDir, snapshotRoot, parent, policy, level, tracker);
        }

        ExtraFileScanner.Report scan = ExtraFileScanner.scan(worldDir, policy);
        Path stagingParent = snapshotRoot.resolve(EXTRA_DIR).resolve("staging");
        Path staging = null;
        Map<String, Entry> entries = new LinkedHashMap<>();
        Map<String, Path> stagedObjects = new LinkedHashMap<>();
        long logical = 0L;
        long physical = 0L;
        int number = 0;
        try {
            for (ExtraFileScanner.Entry scanned : scan.entries()) {
                Capture capture = freezeAdaptive(scanned.source(), scanned.path(), stagingParent,
                        staging, number);
                if (capture.stagingCreated != null) {
                    staging = capture.stagingCreated;
                }
                String hash = capture.hash;
                Entry old = parent != null && parent.coverage() == Coverage.FULL
                        ? parent.entries().get(scanned.path()) : null;
                Path object = objectPath(snapshotRoot, hash);
                long compressedLength;
                if (old != null && old.length() == capture.length && old.sha256().equals(hash)
                        && Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) {
                    compressedLength = Files.size(object);
                    capture.cleanupRaw();
                } else if (Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) {
                    verifyObject(snapshotRoot, object, capture.length, hash);
                    compressedLength = Files.size(object);
                    capture.cleanupRaw();
                } else {
                    if (staging == null) {
                        ensureSafeDirectory(snapshotRoot, stagingParent);
                        staging = stagingParent.resolve(UUID.randomUUID().toString());
                        ensureSafeDirectory(snapshotRoot, staging);
                    }
                    Path compressed = staging.resolve("object-" + number + ".zst");
                    compressCapture(capture, compressed, level);
                    capture.cleanupRaw();
                    compressedLength = Files.size(compressed);
                    stagedObjects.put(hash, compressed);
                    physical += compressedLength;
                }
                entries.put(scanned.path(), new Entry(scanned.path(), capture.length, hash,
                        compressedLength));
                logical += capture.length;
                number++;
            }
            boolean same = parent != null && parent.coverage() == Coverage.FULL
                    && parent.extensions().equals(policy.extensions())
                    && parent.excludes().equals(policy.excludes())
                    && sameEntries(parent.entries(), entries);
            return new Plan(Coverage.FULL, policy, entries, stagedObjects, staging, logical,
                    physical, !same, scan, null, Set.of());
        } catch (IOException | RuntimeException e) {
            if (staging != null) {
                deleteTree(staging);
            }
            throw e;
        }
    }

    private static Plan prepareIncremental(Path worldDir, Path snapshotRoot, Manifest parent,
                                           ExtraFilePolicy policy, int level,
                                           ExtraFileTracker tracker) throws IOException {
        ExtraFileTracker.ScanDelta delta = tracker.pollAndAnalyze(snapshotRoot);
        Map<String, ExtraFileTracker.CachedEntry> cached = tracker.snapshotCache();

        // Zero-I/O steady-state fast path when watcher saw no changes and parent matches cache.
        if (!delta.fullRescan() && delta.dirtyPaths().isEmpty() && delta.deletedPaths().isEmpty()
                && parent != null && parent.coverage() == Coverage.FULL
                && parent.extensions().equals(policy.extensions())
                && parent.excludes().equals(policy.excludes())
                && cached.size() == parent.entries().size()) {
            boolean allMatch = true;
            long logical = 0L;
            for (Map.Entry<String, Entry> pe : parent.entries().entrySet()) {
                ExtraFileTracker.CachedEntry ce = cached.get(pe.getKey());
                if (ce == null || ce.size() != pe.getValue().length()
                        || !ce.sha256().equals(pe.getValue().sha256())) {
                    allMatch = false;
                    break;
                }
                logical += ce.size();
            }
            if (allMatch) {
                return new Plan(Coverage.FULL, policy, parent.entries(), Map.of(), null,
                        logical, 0L, false, null, tracker, Set.of());
            }
        }

        Path root = tracker.worldRoot();
        Path stagingParent = snapshotRoot.resolve(EXTRA_DIR).resolve("staging");
        Path staging = null;
        Map<String, Entry> unsortedEntries = new LinkedHashMap<>();
        Map<String, ExtraFileTracker.CachedEntry> updatedCache = new LinkedHashMap<>();
        Set<String> removedPaths = new LinkedHashSet<>(delta.deletedPaths());
        Map<String, Path> stagedObjects = new LinkedHashMap<>();
        Set<String> newlyPublished = new LinkedHashSet<>();
        long logical = 0L;
        long physical = 0L;
        int number = 0;

        try {
            // Keep clean cached entries.
            for (Map.Entry<String, ExtraFileTracker.CachedEntry> ceEntry : cached.entrySet()) {
                String rel = ceEntry.getKey();
                if (removedPaths.contains(rel) || delta.dirtyPaths().contains(rel)) {
                    continue;
                }
                ExtraFileTracker.CachedEntry ce = ceEntry.getValue();
                Path object = objectPath(snapshotRoot, ce.sha256());
                if (!tracker.isKnownPublished(ce.sha256())
                        && !Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) {
                    // Object not yet in vault (e.g., previous prepare was not published): treat dirty.
                    delta.dirtyPaths().add(rel);
                    continue;
                }
                unsortedEntries.put(rel, new Entry(rel, ce.size(), ce.sha256(),
                        ce.compressedLength()));
                logical += ce.size();
            }

            // Re-read and hash only dirty/new paths.
            for (String rel : delta.dirtyPaths()) {
                Path file = safeTarget(root, rel);
                if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)
                        || Files.isSymbolicLink(file)
                        || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    removedPaths.add(rel);
                    continue;
                }
                Capture capture = freezeAdaptive(file, rel, stagingParent, staging, number);
                if (capture.stagingCreated != null) {
                    staging = capture.stagingCreated;
                }
                String hash = capture.hash;
                Entry old = parent != null && parent.coverage() == Coverage.FULL
                        ? parent.entries().get(rel) : null;
                Path object = objectPath(snapshotRoot, hash);
                long compressedLength;
                if (old != null && old.length() == capture.length && old.sha256().equals(hash)
                        && Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) {
                    compressedLength = Files.size(object);
                    newlyPublished.add(hash);
                    capture.cleanupRaw();
                } else if (Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) {
                    verifyObject(snapshotRoot, object, capture.length, hash);
                    compressedLength = Files.size(object);
                    newlyPublished.add(hash);
                    capture.cleanupRaw();
                } else {
                    if (staging == null) {
                        ensureSafeDirectory(snapshotRoot, stagingParent);
                        staging = stagingParent.resolve(UUID.randomUUID().toString());
                        ensureSafeDirectory(snapshotRoot, staging);
                    }
                    Path compressed = staging.resolve("object-" + number + ".zst");
                    compressCapture(capture, compressed, level);
                    capture.cleanupRaw();
                    compressedLength = Files.size(compressed);
                    stagedObjects.put(hash, compressed);
                    physical += compressedLength;
                }
                unsortedEntries.put(rel, new Entry(rel, capture.length, hash, compressedLength));
                updatedCache.put(rel, tracker.buildCachedEntry(rel, file, hash, compressedLength,
                        delta.observedMillis()));
                logical += capture.length;
                number++;
            }

            ExtraFileTracker.checkCaseCollision(unsortedEntries);
            List<String> sortedKeys = new ArrayList<>(unsortedEntries.keySet());
            Collections.sort(sortedKeys);
            Map<String, Entry> entries = new LinkedHashMap<>(sortedKeys.size());
            for (String key : sortedKeys) {
                entries.put(key, unsortedEntries.get(key));
            }
            tracker.applyUpdates(updatedCache, removedPaths);
            if (!newlyPublished.isEmpty()) {
                tracker.markPublished(newlyPublished);
            }
            boolean same = parent != null && parent.coverage() == Coverage.FULL
                    && parent.extensions().equals(policy.extensions())
                    && parent.excludes().equals(policy.excludes())
                    && sameEntries(parent.entries(), entries);
            return new Plan(Coverage.FULL, policy, entries, stagedObjects, staging, logical,
                    physical, !same, delta.fullReport(), tracker, stagedObjects.keySet());
        } catch (IOException | RuntimeException e) {
            if (staging != null) {
                deleteTree(staging);
            }
            throw e;
        }
    }

    /** Publish immutable objects and the slot manifest before index.properties is replaced. */
    public static void publish(Path snapshotRoot, Plan plan, String slot, int generation,
                               String parentSlot) throws IOException {
        if (plan == null || !VaultPaths.isValidSnapshotName(slot) || generation < 1) {
            throw new IllegalArgumentException("invalid extra-file publication");
        }
        Path extra = snapshotRoot.resolve(EXTRA_DIR);
        Path objects = extra.resolve("objects");
        ensureSafeDirectory(snapshotRoot, objects);
        Witness existingWitness = readWitness(snapshotRoot);
        int firstGeneration = existingWitness == null ? generation : existingWitness.firstGeneration;
        for (Map.Entry<String, Path> staged : plan.stagedObjects.entrySet()) {
            Path target = objectPath(snapshotRoot, staged.getKey());
            ensureSafeDirectory(snapshotRoot, target.getParent());
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                copyAtomic(target, staged.getValue());
            }
            Entry entry = findHash(plan.entries, staged.getKey());
            verifyObject(snapshotRoot, target, entry.length(), staged.getKey());
            verifyCompressedLength(target, entry);
        }
        for (Entry entry : plan.entries.values()) {
            Path object = objectPath(snapshotRoot, entry.sha256());
            if (!Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("missing staged extra-file object " + entry.sha256());
            }
            checkSafeDirectory(snapshotRoot, object.getParent());
            verifyCompressedLength(object, entry);
        }
        Manifest manifest = new Manifest(slot, generation, parentSlot == null ? "" : parentSlot,
                plan.coverage, plan.policy.extensions(), plan.policy.excludes(), plan.entries, "");
        byte[] bytes = encode(manifest);
        Path manifestPath = manifestPath(snapshotRoot, slot);
        ensureSafeDirectory(snapshotRoot, manifestPath.getParent());
        writeAtomic(manifestPath, bytes);
        writeFormat(snapshotRoot, firstGeneration);
        ensureWitness(snapshotRoot, firstGeneration);
        if (plan.tracker != null) {
            if (!plan.publishedHashes.isEmpty()) {
                plan.tracker.markPublished(plan.publishedHashes);
            }
            if (plan.coverage == Coverage.FULL) {
                plan.tracker.rememberManifest(manifestPath, manifest);
            }
        }
    }

    /** Read a slot manifest; slots predating the format witness are LEGACY. */
    public static Manifest read(Path snapshotRoot, String slot, int generation) throws IOException {
        if (!VaultPaths.isValidSnapshotName(slot) || generation < 1) {
            throw new IOException("invalid extra-file snapshot identity");
        }
        Witness witness = readWitness(snapshotRoot);
        Path extra = snapshotRoot.resolve(EXTRA_DIR);
        Path format = extra.resolve("format");
        if (witness == null) {
            if (Files.exists(extra, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("extra-file directory exists without a vault format witness");
            }
            return legacy(slot, generation);
        }
        if (!Files.isDirectory(extra, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(format, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("extra-file store is missing its format marker");
        }
        Format saved = readFormat(format);
        if (saved.version != witness.version || saved.firstGeneration != witness.firstGeneration) {
            throw new IOException("extra-file format marker does not match vault witness");
        }
        if (generation < saved.firstGeneration) {
            return legacy(slot, generation);
        }
        Path path = manifestPath(snapshotRoot, slot);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("missing extra-file manifest for " + slot);
        }
        checkSafeDirectory(snapshotRoot, path.getParent());
        long manifestLength = Files.size(path);
        if (manifestLength > MAX_MANIFEST_BYTES) {
            throw new IOException("extra-file manifest is too large for " + slot);
        }
        Manifest manifest;
        try (InputStream in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            manifest = decode(in.readNBytes(MAX_MANIFEST_BYTES + 1));
        }
        if (!slot.equals(manifest.slot()) || generation != manifest.generation()) {
            throw new IOException("extra-file manifest identity mismatch for " + slot);
        }
        return manifest;
    }

    /** Verify a new-format manifest and every referenced compressed object. */
    public static void verify(Path snapshotRoot, String slot, int generation) throws IOException {
        Manifest manifest = read(snapshotRoot, slot, generation);
        if (manifest.coverage() != Coverage.FULL) {
            return;
        }
        for (Entry entry : manifest.entries().values()) {
            Path object = objectPath(snapshotRoot, entry.sha256());
            verifyObject(snapshotRoot, object, entry.length(), entry.sha256());
            verifyCompressedLength(object, entry);
        }
    }

    /** Read-only impact preview used to bind restore confirmation to scope and deletions. */
    public static RestorePreview preview(Path worldDir, Path snapshotRoot, Manifest manifest,
                                         ExtraFilePolicy currentPolicy) throws IOException {
        if (manifest.coverage() == Coverage.OFF) {
            return new RestorePreview(Coverage.OFF, 0, 0, 0, 0, 0, List.of(), false,
                    fingerprint("OFF", currentPolicy, List.of()));
        }
        if (manifest.coverage() == Coverage.LEGACY) {
            return new RestorePreview(Coverage.LEGACY, 0, 0, 0, 0, 0, List.of(), true,
                    fingerprint("LEGACY", currentPolicy, List.of()));
        }
        ExtraFilePolicy targetPolicy = ExtraFilePolicy.compile(manifest.extensions(),
                manifest.excludes());
        Path root = worldDir.toRealPath();
        ExtraFileScanner.Report current = ExtraFileScanner.scan(root, currentPolicy);
        int added = 0;
        int replaced = 0;
        int unchanged = 0;
        int skipped = 0;
        List<String> samples = new ArrayList<>();
        for (Entry entry : manifest.entries().values()) {
            if (!targetPolicy.includes(entry.path()) || !currentPolicy.includes(entry.path())) {
                skipped++;
                continue;
            }
            Path target = safeTarget(root, entry.path());
            validateTargetType(target);
            Path object = objectPath(snapshotRoot, entry.sha256());
            verifyObject(snapshotRoot, object, entry.length(), entry.sha256());
            verifyCompressedLength(object, entry);
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                added++;
                addSample(samples, entry.path());
            } else if (Files.size(target) == entry.length() && hashFile(target).equals(entry.sha256())) {
                unchanged++;
            } else {
                replaced++;
                addSample(samples, entry.path());
            }
        }
        List<String> delete = new ArrayList<>();
        for (ExtraFileScanner.Entry entry : current.entries()) {
            if (targetPolicy.includes(entry.path()) && !manifest.entries().containsKey(entry.path())) {
                Path target = safeTarget(root, entry.path());
                validateTargetType(target);
                delete.add(entry.path());
                addSample(samples, entry.path());
            }
        }
        Collections.sort(delete);
        String digest = fingerprint(manifest.digest(), currentPolicy, delete);
        return new RestorePreview(Coverage.FULL, added, replaced, delete.size(), unchanged,
                skipped, Collections.unmodifiableList(samples), skipped > 0, digest);
    }

    /** True when an unfinished persistent multi-file restore transaction exists in the vault. */
    public static boolean hasPendingTransaction(Path snapshotRoot) {
        return ExtraFileTransaction.exists(snapshotRoot);
    }

    /**
     * Resumes and idempotently finishes an interrupted multi-file restore transaction before the
     * world is allowed to open. Returns {@code null} if no transaction is pending.
     */
    public static RestoreReport resumePendingTransaction(Path worldDir, Path snapshotRoot)
            throws IOException {
        return resumePendingTransaction(worldDir, snapshotRoot, null);
    }

    static RestoreReport resumePendingTransaction(Path worldDir, Path snapshotRoot,
                                                  RestoreOpHook hook) throws IOException {
        if (!ExtraFileTransaction.exists(snapshotRoot)) {
            return null;
        }
        ExtraFileTransaction.Journal journal = ExtraFileTransaction.read(snapshotRoot);
        if (journal == null) {
            return null;
        }
        Path root = worldDir.toRealPath();
        if (!journal.worldDir().equals(root.toString())) {
            throw new IOException("pending extra-file restore transaction belongs to "
                    + journal.worldDir() + ", refusing to apply to " + root);
        }
        return executeJournal(root, snapshotRoot, journal, hook);
    }

    /** Apply one exact target manifest under both its frozen and current path policy. */
    public static RestoreReport materialize(Path worldDir, Path snapshotRoot, Manifest manifest,
                                            ExtraFilePolicy currentPolicy) throws IOException {
        return materialize(worldDir, snapshotRoot, manifest, currentPolicy, "");
    }

    /** Apply after recomputing the confirmed impact fingerprint at the write boundary. */
    public static RestoreReport materialize(Path worldDir, Path snapshotRoot, Manifest manifest,
                                            ExtraFilePolicy currentPolicy,
                                            String expectedFingerprint) throws IOException {
        return materializeTransactional(worldDir, snapshotRoot, manifest, currentPolicy,
                expectedFingerprint, null);
    }

    static RestoreReport materializeTransactional(Path worldDir, Path snapshotRoot,
                                                  Manifest manifest, ExtraFilePolicy currentPolicy,
                                                  String expectedFingerprint,
                                                  RestoreOpHook hook) throws IOException {
        if (manifest.coverage() != Coverage.FULL) {
            return new RestoreReport(manifest.coverage(), 0, 0, 0, 0, List.of(), false);
        }
        Path root = worldDir.toRealPath();
        if (ExtraFileTransaction.exists(snapshotRoot)) {
            ExtraFileTransaction.Journal existing = ExtraFileTransaction.read(snapshotRoot);
            if (!existing.worldDir().equals(root.toString())) {
                throw new IOException("pending extra-file restore transaction belongs to "
                        + existing.worldDir() + ", refusing to apply to " + root);
            }
            if (!existing.slot().equals(manifest.slot())
                    || existing.generation() != manifest.generation()) {
                throw new IOException("another unfinished extra-file restore transaction is "
                        + "pending for " + existing.slot() + "; finish or recover it before "
                        + "restoring " + manifest.slot());
            }
            return executeJournal(root, snapshotRoot, existing, hook);
        }

        if (expectedFingerprint != null && !expectedFingerprint.isEmpty()) {
            RestorePreview preview = preview(root, snapshotRoot, manifest, currentPolicy);
            if (!expectedFingerprint.equals(preview.fingerprint())) {
                throw new IOException("extra-file restore impact changed at the write boundary");
            }
        }
        ExtraFilePolicy targetPolicy = ExtraFilePolicy.compile(manifest.extensions(),
                manifest.excludes());
        ExtraFileScanner.Report current = ExtraFileScanner.scan(root, currentPolicy);
        List<ExtraFileTransaction.Op> ops = new ArrayList<>();
        int skipped = 0;
        int unchanged = 0;
        for (Entry entry : manifest.entries().values()) {
            if (!targetPolicy.includes(entry.path()) || !currentPolicy.includes(entry.path())) {
                skipped++;
                continue;
            }
            Path target = safeTarget(root, entry.path());
            validateTargetType(target);
            Path object = objectPath(snapshotRoot, entry.sha256());
            verifyObject(snapshotRoot, object, entry.length(), entry.sha256());
            verifyCompressedLength(object, entry);
            if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                    && Files.size(target) == entry.length()
                    && hashFile(target).equals(entry.sha256())) {
                unchanged++;
                continue;
            }
            ops.add(ExtraFileTransaction.Op.put(entry));
        }
        List<String> deletePaths = new ArrayList<>();
        for (ExtraFileScanner.Entry currentEntry : current.entries()) {
            String path = currentEntry.path();
            if (targetPolicy.includes(path) && !manifest.entries().containsKey(path)) {
                Path target = safeTarget(root, path);
                validateTargetType(target);
                deletePaths.add(path);
            }
        }
        Collections.sort(deletePaths);
        for (String rel : deletePaths) {
            ops.add(ExtraFileTransaction.Op.delete(rel));
        }
        if (ops.isEmpty()) {
            return new RestoreReport(Coverage.FULL, 0, 0, unchanged, skipped, List.of(),
                    skipped > 0);
        }
        ExtraFileTransaction.Journal journal = new ExtraFileTransaction.Journal(
                root.toString(),
                manifest.slot(),
                manifest.generation(),
                manifest.digest(),
                expectedFingerprint == null ? "" : expectedFingerprint,
                currentPolicy.extensions(),
                currentPolicy.excludes(),
                skipped,
                unchanged,
                0,
                ops);
        ExtraFileTransaction.write(snapshotRoot, journal);
        return executeJournal(root, snapshotRoot, journal, hook);
    }

    private static RestoreReport executeJournal(Path root, Path snapshotRoot,
                                                ExtraFileTransaction.Journal journal,
                                                RestoreOpHook hook) throws IOException {
        // Pre-verify every PUT object and every target path before mutating the world.
        for (ExtraFileTransaction.Op op : journal.ops()) {
            Path target = safeTarget(root, op.path());
            validateTargetType(target);
            if (op.kind() == ExtraFileTransaction.OpKind.PUT) {
                Path object = objectPath(snapshotRoot, op.sha256());
                verifyObject(snapshotRoot, object, op.length(), op.sha256());
                Entry entry = new Entry(op.path(), op.length(), op.sha256(), op.compressedLength());
                verifyCompressedLength(object, entry);
            }
        }

        int restored = 0;
        int deleted = 0;
        int unchanged = journal.unchanged();
        List<String> samples = new ArrayList<>();
        int completed = 0;
        try {
            for (int i = 0; i < journal.ops().size(); i++) {
                ExtraFileTransaction.Op op = journal.ops().get(i);
                if (hook != null) {
                    hook.beforeOp(i, op);
                }
                Path target = safeTarget(root, op.path());
                validateTargetType(target);
                if (op.kind() == ExtraFileTransaction.OpKind.PUT) {
                    if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                            && Files.size(target) == op.length()
                            && hashFile(target).equals(op.sha256())) {
                        // Already materialized by an earlier interrupted attempt (idempotent).
                        restored++;
                    } else {
                        createParentsSafely(root, target.getParent());
                        Entry entry = new Entry(op.path(), op.length(), op.sha256(),
                                op.compressedLength());
                        restoreObject(snapshotRoot, entry, target);
                        restored++;
                        addSample(samples, op.path());
                    }
                } else {
                    if (Files.deleteIfExists(target)) {
                        deleted++;
                        addSample(samples, op.path());
                    } else {
                        // Already deleted by an earlier interrupted attempt (idempotent).
                        deleted++;
                    }
                }
                completed = i + 1;
                if (completed % 32 == 0) {
                    ExtraFileTransaction.write(snapshotRoot, journal.withCompletedOps(completed));
                }
            }
        } catch (IOException | RuntimeException e) {
            try {
                ExtraFileTransaction.write(snapshotRoot, journal.withCompletedOps(completed));
            } catch (IOException | RuntimeException persistErr) {
                e.addSuppressed(persistErr);
            }
            throw e;
        }
        ExtraFileTransaction.delete(snapshotRoot);
        return new RestoreReport(Coverage.FULL, restored, deleted, unchanged, journal.skipped(),
                Collections.unmodifiableList(samples), journal.skipped() > 0);
    }

    /** Remove only unreferenced content-addressed objects after validating every live manifest. */
    public static int collectGarbage(Path snapshotRoot, Timeline timeline) throws IOException {
        if (timeline == null) {
            throw new IllegalArgumentException("null timeline");
        }
        Witness witness = readWitness(snapshotRoot);
        if (witness == null) {
            return 0;
        }
        Set<String> live = new LinkedHashSet<>();
        for (Snapshot snapshot : timeline.snapshots()) {
            if (snapshot.tombstone() && !snapshot.slot().equals(timeline.head())) {
                continue;
            }
            if (snapshot.generation() < witness.firstGeneration) {
                continue;
            }
            Manifest manifest = read(snapshotRoot, snapshot.slot(), snapshot.generation());
            if (manifest.coverage() == Coverage.FULL) {
                for (Entry entry : manifest.entries().values()) {
                    live.add(entry.sha256());
                }
            }
        }
        // Preserve every object referenced by an unfinished restore transaction.
        live.addAll(ExtraFileTransaction.referencedHashes(snapshotRoot));
        Path objects = snapshotRoot.resolve(EXTRA_DIR).resolve("objects");
        checkSafeDirectory(snapshotRoot, objects);
        if (!Files.isDirectory(objects, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("extra-file object directory is missing");
        }
        int removed = 0;
        try (var walk = Files.walk(objects)) {
            for (Path path : walk.filter(Files::isRegularFile).toList()) {
                String filename = path.getFileName().toString();
                if (!filename.endsWith(".zst")) {
                    continue;
                }
                String hash = filename.substring(0, filename.length() - 4);
                if (!live.contains(hash)) {
                    Files.delete(path);
                    removed++;
                }
            }
        }
        return removed;
    }

    /** Validate committed manifests and discard uncommitted manifest/staging remnants. */
    static int heal(Path snapshotRoot, Timeline timeline) throws IOException {
        Witness witness = readWitness(snapshotRoot);
        if (witness == null) {
            Path orphan = snapshotRoot.resolve(EXTRA_DIR);
            if (!Files.exists(orphan, LinkOption.NOFOLLOW_LINKS)) {
                return 0;
            }
            if (ExtraFileTransaction.exists(snapshotRoot)) {
                throw new IOException("extra-file restore transaction exists without a vault format witness");
            }
            Path formatPath = orphan.resolve("format");
            if (Files.isRegularFile(formatPath, LinkOption.NOFOLLOW_LINKS)) {
                Format format = readFormat(formatPath);
                for (Snapshot snapshot : timeline.snapshots()) {
                    if (snapshot.generation() >= format.firstGeneration
                            && Files.exists(manifestPath(snapshotRoot, snapshot.slot()),
                                    LinkOption.NOFOLLOW_LINKS)) {
                        throw new IOException("extra-file vault witness is missing for committed slot "
                                + snapshot.slot());
                    }
                }
            } else {
                for (Snapshot snapshot : timeline.snapshots()) {
                    if (Files.exists(manifestPath(snapshotRoot, snapshot.slot()),
                            LinkOption.NOFOLLOW_LINKS)) {
                        throw new IOException("extra-file format witness is missing for committed slot "
                                + snapshot.slot());
                    }
                }
            }
            deleteTree(orphan);
            return 1;
        }
        Path extra = snapshotRoot.resolve(EXTRA_DIR);
        if (!Files.isDirectory(extra, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("extra-file store is missing; vault witness still declares it");
        }
        Format format = readFormat(extra.resolve("format"));
        if (format.version != witness.version || format.firstGeneration != witness.firstGeneration) {
            throw new IOException("extra-file format marker does not match vault witness");
        }
        Set<String> committed = new LinkedHashSet<>();
        for (Snapshot snapshot : timeline.snapshots()) {
            if (snapshot.generation() >= witness.firstGeneration) {
                read(snapshotRoot, snapshot.slot(), snapshot.generation());
                committed.add(snapshot.slot() + ".manifest");
            }
        }
        int removed = 0;
        Path manifests = extra.resolve("manifests");
        if (Files.isDirectory(manifests, LinkOption.NOFOLLOW_LINKS)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(manifests, "*.manifest")) {
                for (Path path : stream) {
                    if (!committed.contains(path.getFileName().toString())) {
                        Files.delete(path);
                        removed++;
                    }
                }
            }
        }
        Path staging = extra.resolve("staging");
        if (Files.isDirectory(staging, LinkOption.NOFOLLOW_LINKS)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(staging)) {
                for (Path path : stream) {
                    deleteTree(path);
                    removed++;
                }
            }
        }
        return removed;
    }

    private static Manifest legacy(String slot, int generation) {
        return new Manifest(slot, generation, "", Coverage.LEGACY, List.of(), List.of(), Map.of(), "");
    }

    private static final long IN_MEMORY_FREEZE_LIMIT = 1024L * 1024L;

    private static final class Capture {
        private final long length;
        private final String hash;
        private final byte[] inlineBytes;
        private final Path rawFile;
        private final Path stagingCreated;

        private Capture(long length, String hash, byte[] inlineBytes, Path rawFile,
                        Path stagingCreated) {
            this.length = length;
            this.hash = hash;
            this.inlineBytes = inlineBytes;
            this.rawFile = rawFile;
            this.stagingCreated = stagingCreated;
        }

        private void cleanupRaw() throws IOException {
            if (rawFile != null) {
                Files.deleteIfExists(rawFile);
            }
        }
    }

    private static Capture freezeAdaptive(Path source, String relPath, Path stagingParent,
                                          Path currentStaging, int number) throws IOException {
        BasicFileAttributes before = Files.readAttributes(source, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        if (!before.isRegularFile() || before.isSymbolicLink()) {
            throw new IOException("extra file changed type during capture: " + relPath);
        }
        if (before.size() <= IN_MEMORY_FREEZE_LIMIT) {
            byte[] bytes = Files.readAllBytes(source);
            BasicFileAttributes after = Files.readAttributes(source, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (!after.isRegularFile() || after.isSymbolicLink()
                    || before.size() != bytes.length || after.size() != bytes.length
                    || !before.lastModifiedTime().equals(after.lastModifiedTime())
                    || (before.fileKey() != null && !before.fileKey().equals(after.fileKey()))) {
                throw new IOException("extra file changed while it was being captured: " + relPath);
            }
            return new Capture(bytes.length, hex(sha256().digest(bytes)), bytes, null, null);
        }
        Path staging = currentStaging;
        Path created = null;
        if (staging == null) {
            ensureSafeDirectory(stagingParent.getParent().getParent(), stagingParent);
            staging = stagingParent.resolve(UUID.randomUUID().toString());
            ensureSafeDirectory(stagingParent.getParent().getParent(), staging);
            created = staging;
        }
        Path raw = staging.resolve("raw-" + number);
        MessageDigest digest = sha256();
        long length = 0L;
        try (InputStream in = new BufferedInputStream(Files.newInputStream(source,
                     LinkOption.NOFOLLOW_LINKS));
             OutputStream out = new BufferedOutputStream(Files.newOutputStream(raw,
                     StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                if (read == 0) {
                    continue;
                }
                out.write(buffer, 0, read);
                digest.update(buffer, 0, read);
                length += read;
            }
        }
        BasicFileAttributes after = Files.readAttributes(source, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        if (!after.isRegularFile() || after.isSymbolicLink() || before.size() != length
                || after.size() != length
                || !before.lastModifiedTime().equals(after.lastModifiedTime())
                || (before.fileKey() != null && !before.fileKey().equals(after.fileKey()))) {
            Files.deleteIfExists(raw);
            throw new IOException("extra file changed while it was being captured: " + relPath);
        }
        return new Capture(length, hex(digest.digest()), null, raw, created);
    }

    private static void compressCapture(Capture capture, Path compressed, int level)
            throws IOException {
        try (InputStream in = capture.inlineBytes != null
                     ? new ByteArrayInputStream(capture.inlineBytes)
                     : new BufferedInputStream(Files.newInputStream(capture.rawFile));
             ZstdOutputStream out = new ZstdOutputStream(new BufferedOutputStream(
                     Files.newOutputStream(compressed, StandardOpenOption.CREATE_NEW,
                             StandardOpenOption.WRITE)), level)) {
            in.transferTo(out);
        }
    }

    private static void restoreObject(Path snapshotRoot, Entry entry, Path target) throws IOException {
        checkSafeDirectory(snapshotRoot, objectPath(snapshotRoot, entry.sha256()).getParent());
        Path parent = target.getParent();
        if (parent != null) {
            Path root = target.getRoot();
            if (root == null) {
                throw new IOException("target path is not absolute: " + target);
            }
            if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(parent)) {
                throw new IOException("unsafe extra-file target parent: " + parent);
            }
        }
        MessageDigest digest = sha256();
        long length = 0L;
        Path temp = uniqueTempFor(target);
        try (InputStream in = new ZstdInputStream(new BufferedInputStream(Files.newInputStream(
                     objectPath(snapshotRoot, entry.sha256()), LinkOption.NOFOLLOW_LINKS)));
             OutputStream out = new BufferedOutputStream(Files.newOutputStream(temp,
                     StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                if (read == 0) {
                    continue;
                }
                length += read;
                if (length > entry.length()) {
                    throw new IOException("extra-file object exceeds manifest length: " + entry.path());
                }
                digest.update(buffer, 0, read);
                out.write(buffer, 0, read);
            }
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(temp);
            throw e;
        }
        if (length != entry.length() || !hex(digest.digest()).equals(entry.sha256())) {
            Files.deleteIfExists(temp);
            throw new IOException("extra-file object hash mismatch: " + entry.path());
        }
        AtomicFiles.commit(temp, target);
    }

    private static void verifyObject(Path snapshotRoot, Path object, long expectedLength,
                                     String expectedHash)
            throws IOException {
        checkSafeDirectory(snapshotRoot, object.getParent());
        if (!Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("missing extra-file object " + expectedHash);
        }
        MessageDigest digest = sha256();
        long length = 0L;
        try (InputStream in = new ZstdInputStream(new BufferedInputStream(Files.newInputStream(object,
                LinkOption.NOFOLLOW_LINKS)))) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                if (read == 0) {
                    continue;
                }
                length += read;
                if (length > expectedLength) {
                    throw new IOException("extra-file object exceeds expected length: " + expectedHash);
                }
                digest.update(buffer, 0, read);
            }
        } catch (RuntimeException e) {
            throw new IOException("cannot decompress extra-file object " + expectedHash, e);
        }
        if (length != expectedLength || !hex(digest.digest()).equals(expectedHash)) {
            throw new IOException("extra-file object hash mismatch: " + expectedHash);
        }
    }

    private static void verifyCompressedLength(Path object, Entry entry) throws IOException {
        if (Files.size(object) != entry.compressedLength()) {
            throw new IOException("extra-file compressed length mismatch: " + entry.path());
        }
    }

    private static String hashFile(Path file) throws IOException {
        MessageDigest digest = sha256();
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file,
                LinkOption.NOFOLLOW_LINKS))) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                if (read > 0) {
                    digest.update(buffer, 0, read);
                }
            }
        }
        return hex(digest.digest());
    }

    private static byte[] encode(Manifest manifest) throws IOException {
        ByteArrayOutputStream bodyBytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bodyBytes)) {
            out.write(MANIFEST_MAGIC);
            out.writeInt(MANIFEST_VERSION);
            out.writeUTF(manifest.slot());
            out.writeInt(manifest.generation());
            out.writeUTF(manifest.parentSlot());
            out.writeByte(manifest.coverage().ordinal());
            writeStrings(out, manifest.extensions());
            writeStrings(out, manifest.excludes());
            out.writeInt(manifest.entries().size());
            List<Entry> entries = new ArrayList<>(manifest.entries().values());
            entries.sort(Comparator.comparing(Entry::path));
            for (Entry entry : entries) {
                out.writeUTF(entry.path());
                out.writeLong(entry.length());
                out.writeUTF(entry.sha256());
                out.writeLong(entry.compressedLength());
            }
        }
        byte[] body = bodyBytes.toByteArray();
        byte[] hash = sha256().digest(body);
        ByteArrayOutputStream result = new ByteArrayOutputStream(body.length + hash.length);
        result.write(body);
        result.write(hash);
        return result.toByteArray();
    }

    private static Manifest decode(byte[] bytes) throws IOException {
        if (bytes.length < MANIFEST_MAGIC.length + Integer.BYTES + 32
                || bytes.length > MAX_MANIFEST_BYTES) {
            throw new IOException("invalid extra-file manifest length");
        }
        int bodyLength = bytes.length - 32;
        byte[] body = java.util.Arrays.copyOf(bytes, bodyLength);
        byte[] savedHash = java.util.Arrays.copyOfRange(bytes, bodyLength, bytes.length);
        if (!MessageDigest.isEqual(sha256().digest(body), savedHash)) {
            throw new IOException("extra-file manifest checksum mismatch");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(body))) {
            byte[] magic = in.readNBytes(MANIFEST_MAGIC.length);
            if (!java.util.Arrays.equals(magic, MANIFEST_MAGIC)
                    || in.readInt() != MANIFEST_VERSION) {
                throw new IOException("unsupported extra-file manifest version");
            }
            String slot = in.readUTF();
            int generation = in.readInt();
            String parent = in.readUTF();
            int coverageValue = in.readUnsignedByte();
            if (coverageValue >= Coverage.values().length) {
                throw new IOException("invalid extra-file coverage state");
            }
            Coverage coverage = Coverage.values()[coverageValue];
            List<String> extensions = readStrings(in);
            List<String> excludes = readStrings(in);
            ExtraFilePolicy frozen = null;
            try {
                if (coverage == Coverage.FULL) {
                    frozen = ExtraFilePolicy.compile(extensions, excludes);
                }
            } catch (IllegalArgumentException e) {
                throw new IOException("invalid frozen extra-file policy", e);
            }
            int count = in.readInt();
            if (count < 0 || count > MAX_ENTRIES) {
                throw new IOException("invalid extra-file manifest entry count");
            }
            Map<String, Entry> entries = new LinkedHashMap<>();
            String previous = null;
            for (int i = 0; i < count; i++) {
                String path = in.readUTF();
                strictKey(path);
                long length = in.readLong();
                String hash = in.readUTF();
                long compressedLength = in.readLong();
                if (length < 0 || compressedLength < 0 || !hash.matches("[0-9a-f]{64}")
                        || previous != null && previous.compareTo(path) >= 0) {
                    throw new IOException("invalid or unsorted extra-file manifest entry: " + path);
                }
                if (frozen != null && !frozen.includes(path)) {
                    throw new IOException("manifest path is outside its frozen policy: " + path);
                }
                previous = path;
                entries.put(path, new Entry(path, length, hash, compressedLength));
            }
            if (in.available() != 0) {
                throw new IOException("trailing bytes in extra-file manifest");
            }
            if (coverage == Coverage.OFF && !entries.isEmpty()) {
                throw new IOException("OFF extra-file manifest contains entries");
            }
            return new Manifest(slot, generation, parent, coverage, extensions, excludes,
                    Collections.unmodifiableMap(entries), hex(savedHash));
        } catch (RuntimeException e) {
            throw new IOException("corrupt extra-file manifest", e);
        }
    }

    private static void writeStrings(DataOutputStream out, List<String> values) throws IOException {
        out.writeInt(values.size());
        for (String value : values) {
            out.writeUTF(value);
        }
    }

    private static List<String> readStrings(DataInputStream in) throws IOException {
        int size = in.readInt();
        if (size < 0 || size > 10_000) {
            throw new IOException("invalid extra-file rule count");
        }
        List<String> values = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            values.add(in.readUTF());
        }
        return Collections.unmodifiableList(values);
    }

    private record Witness(int version, int firstGeneration) { }
    private record Format(int version, int firstGeneration) { }

    private static void ensureWitness(Path snapshotRoot, int generation) throws IOException {
        Path owner = snapshotRoot.resolve(VaultPaths.VAULT_OWNER_NAME);
        if (!Files.isRegularFile(owner, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("cannot add extra-file format witness without vault.owner");
        }
        List<String> lines = Files.readAllLines(owner, StandardCharsets.UTF_8);
        Witness existing = parseWitness(lines);
        if (existing != null) {
            return;
        }
        List<String> updated = new ArrayList<>(lines);
        updated.add("extraFormat=" + MANIFEST_VERSION);
        updated.add("extraFirstGeneration=" + generation);
        writeAtomic(owner, (String.join("\n", updated) + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private static Witness readWitness(Path snapshotRoot) throws IOException {
        Path owner = snapshotRoot.resolve(VaultPaths.VAULT_OWNER_NAME);
        if (!Files.isRegularFile(owner, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        return parseWitness(Files.readAllLines(owner, StandardCharsets.UTF_8));
    }

    private static Witness parseWitness(List<String> lines) throws IOException {
        String version = null;
        String first = null;
        for (String line : lines) {
            if (line.startsWith("extraFormat=")) {
                version = line.substring("extraFormat=".length());
            } else if (line.startsWith("extraFirstGeneration=")) {
                first = line.substring("extraFirstGeneration=".length());
            }
        }
        if (version == null && first == null) {
            return null;
        }
        try {
            int parsedVersion = Integer.parseInt(version);
            int parsedFirst = Integer.parseInt(first);
            if (parsedVersion != MANIFEST_VERSION || parsedFirst < 1) {
                throw new IOException("unsupported extra-file vault witness");
            }
            return new Witness(parsedVersion, parsedFirst);
        } catch (NumberFormatException | NullPointerException e) {
            throw new IOException("corrupt extra-file vault witness", e);
        }
    }

    private static void writeFormat(Path snapshotRoot, int firstGeneration) throws IOException {
        Path format = snapshotRoot.resolve(EXTRA_DIR).resolve("format");
        String content = "version=" + MANIFEST_VERSION + "\nfirstGeneration="
                + firstGeneration + "\n";
        writeAtomic(format, content.getBytes(StandardCharsets.UTF_8));
    }

    private static Format readFormat(Path format) throws IOException {
        Map<String, String> values = new LinkedHashMap<>();
        for (String line : Files.readAllLines(format, StandardCharsets.UTF_8)) {
            int equals = line.indexOf('=');
            if (equals > 0) {
                values.put(line.substring(0, equals), line.substring(equals + 1));
            }
        }
        try {
            int version = Integer.parseInt(values.get("version"));
            int first = Integer.parseInt(values.get("firstGeneration"));
            if (version != MANIFEST_VERSION || first < 1) {
                throw new IOException("unsupported extra-file format marker");
            }
            return new Format(version, first);
        } catch (NumberFormatException | NullPointerException e) {
            throw new IOException("corrupt extra-file format marker", e);
        }
    }

    private static Path manifestPath(Path snapshotRoot, String slot) {
        return snapshotRoot.resolve(EXTRA_DIR).resolve("manifests").resolve(slot + ".manifest");
    }

    private static Path objectPath(Path snapshotRoot, String hash) {
        return snapshotRoot.resolve(EXTRA_DIR).resolve("objects").resolve(hash.substring(0, 2))
                .resolve(hash + ".zst");
    }

    private static Entry findHash(Map<String, Entry> entries, String hash) throws IOException {
        for (Entry entry : entries.values()) {
            if (entry.sha256().equals(hash)) {
                return entry;
            }
        }
        throw new IOException("staged extra-file object is unreferenced: " + hash);
    }

    private static boolean sameEntries(Map<String, Entry> left, Map<String, Entry> right) {
        if (left.size() != right.size()) {
            return false;
        }
        for (Map.Entry<String, Entry> entry : left.entrySet()) {
            Entry other = right.get(entry.getKey());
            if (other == null || other.length() != entry.getValue().length()
                    || !other.sha256().equals(entry.getValue().sha256())) {
                return false;
            }
        }
        return true;
    }

    private static Path safeTarget(Path root, String key) throws IOException {
        strictKey(key);
        Path target = root.resolve(key.replace('/', root.getFileSystem().getSeparator().charAt(0)))
                .normalize();
        if (!target.startsWith(root) || target.equals(root)) {
            throw new IOException("extra-file path escapes world root: " + key);
        }
        Path parent = target.getParent();
        Path current = root;
        for (Path segment : root.relativize(parent)) {
            current = current.resolve(segment);
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)
                    && (Files.isSymbolicLink(current)
                    || !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS))) {
                throw new IOException("unsafe extra-file parent path: " + key);
            }
        }
        return target;
    }

    private static void validateTargetType(Path target) throws IOException {
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                && (Files.isSymbolicLink(target)
                || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS))) {
            throw new IOException("extra-file target is not a regular file: " + target);
        }
    }

    private static void createParentsSafely(Path root, Path parent) throws IOException {
        Path current = root;
        for (Path segment : root.relativize(parent)) {
            current = current.resolve(segment);
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(current);
            } else if (Files.isSymbolicLink(current)
                    || !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("unsafe extra-file parent path: " + current);
            }
        }
    }

    private static void strictKey(String key) throws IOException {
        if (key == null || key.isEmpty() || key.startsWith("/") || key.indexOf('\\') >= 0
                || key.indexOf(':') >= 0) {
            throw new IOException("invalid extra-file path: " + key);
        }
        for (String part : key.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) {
                throw new IOException("invalid extra-file path: " + key);
            }
        }
        try {
            if (!VaultPaths.normalizeKey(key).equals(key) || VaultPaths.isExcluded(key)) {
                throw new IOException("protected extra-file path in manifest: " + key);
            }
        } catch (IllegalArgumentException e) {
            throw new IOException("invalid extra-file path: " + key, e);
        }
    }

    private static void addSample(List<String> samples, String path) {
        if (samples.size() < 10) {
            samples.add(path);
        }
    }

    private static String fingerprint(String targetDigest, ExtraFilePolicy policy,
                                      List<String> deletes) {
        MessageDigest digest = sha256();
        digest.update(targetDigest.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
        for (String extension : policy.extensions()) {
            digest.update(extension.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
        }
        digest.update((byte) 1);
        for (String exclude : policy.excludes()) {
            digest.update(exclude.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
        }
        digest.update((byte) 2);
        for (String path : deletes) {
            digest.update(path.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
        }
        return hex(digest.digest());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            result.append(Character.forDigit((value >>> 4) & 0xF, 16));
            result.append(Character.forDigit(value & 0xF, 16));
        }
        return result.toString();
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static void ensureSafeDirectory(Path root, Path directory) throws IOException {
        Path base = root.toAbsolutePath().normalize();
        Path target = directory.toAbsolutePath().normalize();
        if (!target.startsWith(base)) {
            throw new IOException("extra-file store path escapes snapshot root: " + directory);
        }
        Path current = base;
        if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(current);
        }
        if (Files.isSymbolicLink(current) || !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("unsafe snapshot root: " + current);
        }
        for (Path segment : base.relativize(target)) {
            current = current.resolve(segment);
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(current);
            } else if (Files.isSymbolicLink(current)
                    || !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("unsafe extra-file store directory: " + current);
            }
        }
    }

    private static void checkSafeDirectory(Path root, Path directory) throws IOException {
        Path base = root.toAbsolutePath().normalize();
        Path target = directory.toAbsolutePath().normalize();
        if (!target.startsWith(base)) {
            throw new IOException("extra-file store path escapes snapshot root: " + directory);
        }
        Path current = base;
        if (Files.isSymbolicLink(current) || !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("unsafe snapshot root: " + current);
        }
        for (Path segment : base.relativize(target)) {
            current = current.resolve(segment);
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("missing extra-file store directory: " + current);
            }
            if (Files.isSymbolicLink(current)
                    || !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("unsafe extra-file store directory: " + current);
            }
        }
    }

    private static Path uniqueTempFor(Path target) {
        return target.resolveSibling(target.getFileName() + "." + UUID.randomUUID()
                + AtomicFiles.TEMP_SUFFIX);
    }

    private static void writeAtomic(Path target, byte[] bytes) throws IOException {
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path temp = uniqueTempFor(target);
        try (OutputStream out = Files.newOutputStream(temp, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE)) {
            out.write(bytes);
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(temp);
            throw e;
        }
        AtomicFiles.commit(temp, target);
    }

    private static void copyAtomic(Path target, Path source) throws IOException {
        Path temp = uniqueTempFor(target);
        try {
            Files.copy(source, temp, StandardCopyOption.COPY_ATTRIBUTES);
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(temp);
            throw e;
        }
        AtomicFiles.commit(temp, target);
    }
}
