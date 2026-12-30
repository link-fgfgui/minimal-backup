package io.github.linkfgfgui.minimalbackup.server;

import io.github.linkfgfgui.minimalbackup.MinimalBackup;
import io.github.linkfgfgui.minimalbackup.config.ConfigHolder;
import io.github.linkfgfgui.minimalbackup.config.ConfigMigration;
import io.github.linkfgfgui.minimalbackup.config.ConfigValues;
import io.github.linkfgfgui.minimalbackup.engine.Block;
import io.github.linkfgfgui.minimalbackup.engine.BlockFile;
import io.github.linkfgfgui.minimalbackup.engine.AtomicFiles;
import io.github.linkfgfgui.minimalbackup.engine.BlockTable;
import io.github.linkfgfgui.minimalbackup.engine.Checkpoint;
import io.github.linkfgfgui.minimalbackup.engine.Compactor;
import io.github.linkfgfgui.minimalbackup.engine.ExtraFilePolicy;
import io.github.linkfgfgui.minimalbackup.engine.ExtraFileStore;
import io.github.linkfgfgui.minimalbackup.engine.ExtraFileTracker;
import io.github.linkfgfgui.minimalbackup.engine.JsonStore;
import io.github.linkfgfgui.minimalbackup.engine.Log;
import io.github.linkfgfgui.minimalbackup.engine.Resolver;
import io.github.linkfgfgui.minimalbackup.engine.SelfHealing;
import io.github.linkfgfgui.minimalbackup.engine.Snapshot;
import io.github.linkfgfgui.minimalbackup.engine.Timeline;
import io.github.linkfgfgui.minimalbackup.engine.VaultPaths;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;

/**
 * Session-scoped backup runtime: change capture, checkpointing and the sparse read overlay.
 *
 * <p>All disk state lives in {@code <gameDir>/mbackups/<worldKey>}; the engine never touches the
 * world directory itself.
 */
public final class BackupRuntime {
    private static final Log.Logger LOG = Log.LOGGER;
    private static final ThreadLocal<Boolean> COW_READ = ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static volatile BackupRuntime instance;

    private final Path worldDir;
    private final String worldKey;
    private final String vaultKey;
    private final Path vaultRoot;
    private final Path snapshotRoot;
    private final Timeline timeline;
    private volatile Checkpoint checkpoint;
    private final Resolver resolver;
    private final ChangeSetBuffer buffer;
    private final Map<String, BlockTable> tables = new ConcurrentHashMap<>();
    private final Map<TargetKey, Boolean> hasBlock = new ConcurrentHashMap<>();
    private final Set<TargetKey> damaged = ConcurrentHashMap.newKeySet();
    private final Set<TargetKey> cowWarned = ConcurrentHashMap.newKeySet();
    private final AtomicLong coverHits = new AtomicLong();
    private final AtomicLong coverAbsent = new AtomicLong();
    private final AtomicLong passThrough = new AtomicLong();
    private final Object lock = new Object();

    private volatile String armedSlot;
    private volatile boolean restoring;
    /** Extra-file 物化只做一次：新实例读 level.dat 时触发。 */
    private volatile boolean jsonMaterialized;
    private volatile String armedExtraFingerprint = "";
    private volatile long lastSnapshotMillis = System.currentTimeMillis();
    private volatile String lastError = "";
    /** level.dat changed while the mod was not running (mod disabled, crash, external tool). */
    private volatile boolean worldChangedOutside;
    private ExtraFileTracker extraTracker;

    private BackupRuntime(Path worldDir, String worldKey, String vaultKey, Path vaultRoot,
                          Timeline timeline) {
        this.worldDir = worldDir;
        this.worldKey = worldKey;
        this.vaultKey = vaultKey;
        this.vaultRoot = vaultRoot;
        this.snapshotRoot = VaultPaths.snapshotRoot(vaultRoot);
        this.timeline = timeline;
        this.checkpoint = new Checkpoint(snapshotRoot, timeline,
                ConfigHolder.values().engineSettings());
        this.resolver = new Resolver(snapshotRoot, timeline);
        this.buffer = new ChangeSetBuffer(
                ConfigHolder.values().integer("backup.maxChangeSetKeys"),
                ConfigHolder.values().longValue("backup.maxChangeSetBytes"));
        this.buffer.setOverflowHandler(this::overflowCheckpoint);
    }

    private record VaultBinding(String worldKey, String vaultKey, Path vaultRoot,
                                Path snapshotRoot) {
    }

    /** Returns the runtime for this world, loading the timeline on first use. */
    public static BackupRuntime init(Path worldDir) throws IOException {
        Path canonicalWorld = VaultPaths.canonicalPath(worldDir);
        BackupRuntime current = instance;
        if (current != null && current.worldDir.equals(canonicalWorld)) {
            current.refreshConfig();
            return current;
        }
        synchronized (BackupRuntime.class) {
            current = instance;
            if (current != null && current.worldDir.equals(canonicalWorld)) {
                current.refreshConfig();
                return current;
            }
            // A failed bind must not leave the previous world's overlay or write gate active.
            if (current != null) {
                current.closeExtraTracker();
            }
            instance = null;
            Path gameDir = VaultPaths.canonicalPath(MinimalBackup.gameDir());
            VaultBinding binding = resolveAndVerifyVault(gameDir, canonicalWorld);
            Path index = VaultPaths.indexFile(binding.vaultRoot());
            Timeline timeline = Files.exists(index) ? Timeline.load(index) : Timeline.empty();
            BackupRuntime created = new BackupRuntime(canonicalWorld, binding.worldKey(),
                    binding.vaultKey(), binding.vaultRoot(), timeline);
            if (Files.isDirectory(created.snapshotRoot)) {
                SelfHealing.Report report = new SelfHealing().heal(created.snapshotRoot, timeline);
                if (report.tempFilesDeleted() > 0 || report.extraFilesCleaned() > 0
                        || report.filesTruncated() > 0
                        || report.orphanBlocks() > 0 || !report.damagedFiles().isEmpty()) {
                    LOG.warn("self-heal: temp={} extraCleaned={} truncated={} orphanBlocks={} damaged={}",
                            report.tempFilesDeleted(), report.extraFilesCleaned(),
                            report.filesTruncated(),
                            report.orphanBlocks(), report.damagedFiles());
                }
            }
            ConfigMigration.inspectWorldConfig(canonicalWorld, gameDir, ConfigHolder.values());
            created.refreshConfig();
            created.resumeMarker();
            if (ExtraFileStore.hasPendingTransaction(created.snapshotRoot)) {
                try {
                    ExtraFileStore.RestoreReport resumed = ExtraFileStore.resumePendingTransaction(
                            canonicalWorld, created.snapshotRoot);
                    if (resumed != null) {
                        created.jsonMaterialized = true;
                        LOG.warn("restore: resumed and finished pending extra-file transaction: "
                                + "restored={} deleted={} unchanged={} skipped={}",
                                resumed.restored(), resumed.deleted(), resumed.unchanged(),
                                resumed.skipped());
                    }
                } catch (IOException | RuntimeException e) {
                    LOG.error("restore: cannot resume unfinished extra-file transaction: {}",
                            e.toString());
                    throw new IllegalStateException(
                            "unfinished extra-file restore transaction failed; refusing to open "
                                    + "partially restored world", e);
                }
            }
            created.checkWorldState();
            instance = created;
            return created;
        }
    }

    private static VaultBinding resolveAndVerifyVault(Path gameDir, Path canonicalWorld)
            throws IOException {
        Path name = canonicalWorld.getFileName();
        if (name == null) {
            throw new IllegalArgumentException("world directory has no name: " + canonicalWorld);
        }
        String leaf = VaultPaths.requireWorldKey(name.toString());
        if (VaultPaths.isDefaultWorldLocation(gameDir, canonicalWorld)) {
            Path vaultRoot = VaultPaths.vaultRoot(gameDir, leaf);
            Path snapshotRoot = VaultPaths.snapshotRoot(vaultRoot);
            Path owner = readVaultOwner(snapshotRoot);
            if (owner != null) {
                if (!owner.equals(canonicalWorld)) {
                    throw new IOException("backup vault " + vaultRoot + " belongs to " + owner
                            + ", refusing to reuse it for " + canonicalWorld);
                }
            } else {
                if (hasVaultData(snapshotRoot)) {
                    verifyLegacyOwner(gameDir, canonicalWorld, leaf, snapshotRoot);
                }
                writeVaultOwner(snapshotRoot, canonicalWorld);
            }
            return new VaultBinding(leaf, leaf, vaultRoot, snapshotRoot);
        }

        // Non-default --universe location: isolate backups per canonical world path.
        String scopedKey = VaultPaths.scopedWorldKey(leaf, canonicalWorld);
        Path scopedRoot = VaultPaths.vaultRoot(gameDir, scopedKey);
        Path scopedSnap = VaultPaths.snapshotRoot(scopedRoot);
        if (Files.exists(scopedRoot)) {
            Path owner = readVaultOwner(scopedSnap);
            if (owner != null) {
                if (!owner.equals(canonicalWorld)) {
                    throw new IOException("backup vault " + scopedRoot + " belongs to " + owner
                            + ", refusing to reuse it for " + canonicalWorld);
                }
            } else if (hasVaultData(scopedSnap)) {
                throw new IOException("backup vault " + scopedRoot + " has unknown ownership "
                        + "(missing " + VaultPaths.VAULT_OWNER_NAME + "); refusing to reuse it "
                        + "for " + canonicalWorld);
            } else {
                writeVaultOwner(scopedSnap, canonicalWorld);
            }
            return new VaultBinding(leaf, scopedKey, scopedRoot, scopedSnap);
        }

        // Refuse to silently bypass or adopt an un-owned legacy vault with the same leaf name.
        Path legacyRoot = VaultPaths.vaultRoot(gameDir, leaf);
        Path legacySnap = VaultPaths.snapshotRoot(legacyRoot);
        if (hasVaultData(legacySnap) && readVaultOwner(legacySnap) == null) {
            throw new IOException("legacy backup vault " + legacyRoot + " has unknown ownership "
                    + "(missing " + VaultPaths.VAULT_OWNER_NAME + ") while opening non-default "
                    + "world " + canonicalWorld + "; refusing to migrate or overwrite");
        }
        writeVaultOwner(scopedSnap, canonicalWorld);
        return new VaultBinding(leaf, scopedKey, scopedRoot, scopedSnap);
    }

    private static void verifyLegacyOwner(Path gameDir, Path canonicalWorld, String leaf,
                                          Path snapshotRoot) throws IOException {
        Path vaultRoot = snapshotRoot.getParent();
        Path dedicatedCandidate = gameDir.resolve(leaf);
        Path savesCandidate = gameDir.resolve("saves").resolve(leaf);
        if (hasWorldMarker(dedicatedCandidate) && hasWorldMarker(savesCandidate)) {
            throw new IOException("ambiguous legacy backup vault " + vaultRoot
                    + " (missing " + VaultPaths.VAULT_OWNER_NAME + "): both "
                    + dedicatedCandidate + " and " + savesCandidate
                    + " exist; manual verification required");
        }
        // Old custom universes also used the bare leaf. Directory names alone prove
        // nothing, and an unowned pending transaction must never run automatically.
        Path state = snapshotRoot.resolve(VaultPaths.WORLD_STATE_NAME);
        String hash = levelDataHash(canonicalWorld.resolve(BackupHooks.levelFileName()));
        if (Files.exists(snapshotRoot.resolve(VaultPaths.RESTORE_MARKER_NAME))
                || Files.exists(snapshotRoot.resolve(VaultPaths.REJOIN_MARKER_NAME))
                || hash.isEmpty() || !Files.isRegularFile(state)
                || !Files.readAllLines(state, StandardCharsets.UTF_8).contains("levelData=" + hash)) {
            throw new IOException("legacy backup vault " + vaultRoot + " has unknown ownership; "
                    + "verify the world and pending restore before creating "
                    + snapshotRoot.resolve(VaultPaths.VAULT_OWNER_NAME));
        }
    }

    private static boolean hasVaultData(Path snapshotRoot) throws IOException {
        if (!Files.isDirectory(snapshotRoot)) {
            return false;
        }
        if (Files.exists(snapshotRoot.resolve(VaultPaths.INDEX_FILE_NAME))
                || Files.exists(snapshotRoot.resolve(VaultPaths.RESTORE_MARKER_NAME))
                || Files.exists(snapshotRoot.resolve(VaultPaths.REJOIN_MARKER_NAME))
                || Files.exists(snapshotRoot.resolve(VaultPaths.WORLD_STATE_NAME))) {
            return true;
        }
        return !VaultPaths.listZpacks(snapshotRoot).isEmpty();
    }

    private static boolean hasWorldMarker(Path worldDir) {
        String levelFile = BackupHooks.levelFileName();
        return Files.isRegularFile(worldDir.resolve(levelFile))
                || Files.isRegularFile(worldDir.resolve(levelFile + "_old"));
    }

    private static Path readVaultOwner(Path snapshotRoot) throws IOException {
        Path ownerFile = snapshotRoot.resolve(VaultPaths.VAULT_OWNER_NAME);
        if (!Files.isRegularFile(ownerFile)) {
            return null;
        }
        String raw = "";
        for (String line : Files.readAllLines(ownerFile, StandardCharsets.UTF_8)) {
            if (line.startsWith("worldDir=")) {
                raw = line.substring("worldDir=".length()).trim();
                break;
            }
        }
        if (raw.isEmpty()) {
            throw new IOException("invalid " + VaultPaths.VAULT_OWNER_NAME + " in " + snapshotRoot);
        }
        return VaultPaths.canonicalPath(Path.of(raw));
    }

    private static void writeVaultOwner(Path snapshotRoot, Path canonicalWorld) throws IOException {
        Files.createDirectories(snapshotRoot);
        byte[] content = ("worldDir=" + canonicalWorld + "\n").getBytes(StandardCharsets.UTF_8);
        AtomicFiles.write(snapshotRoot.resolve(VaultPaths.VAULT_OWNER_NAME), content);
    }

    /**
     * Re-reads the platform config into {@link ConfigHolder} and applies runtime-side values.
     *
     * <p>Safe to call before the loader has loaded the config file: the platform reloader keeps
     * the previous value for any key it cannot read yet, so this never throws.
     */
    public void refreshConfig() {
        ConfigHolder.refresh();
        LOG.info("config{}: enabled={} captureOnRead={} extraFiles={} extensions={} excludes={} maxKeys={} maxBytes={}",
                ConfigHolder.loaded() ? "" : " (defaults; loader has not loaded the file yet)",
                ConfigHolder.values().bool("backup.enabled"),
                ConfigHolder.values().bool("backup.captureOnRead"),
                ConfigHolder.values().bool("backup.copyJson"),
                ConfigHolder.values().extraFilePolicy().extensions(),
                ConfigHolder.values().extraFilePolicy().excludes(),
                ConfigHolder.values().integer("backup.maxChangeSetKeys"),
                ConfigHolder.values().longValue("backup.maxChangeSetBytes"));
        buffer.configure(ConfigHolder.values().integer("backup.maxChangeSetKeys"),
                ConfigHolder.values().longValue("backup.maxChangeSetBytes"));
        this.checkpoint = new Checkpoint(snapshotRoot, timeline,
                ConfigHolder.values().engineSettings());
    }

    private void resumeMarker() {
        Path marker = snapshotRoot.resolve(VaultPaths.RESTORE_MARKER_NAME);
        if (!Files.isRegularFile(marker)) {
            return;
        }
        try {
            String slot = "";
            String extraFingerprint = "";
            for (String line : Files.readAllLines(marker, StandardCharsets.UTF_8)) {
                if (line.startsWith("slot=")) {
                    slot = line.substring("slot=".length()).trim();
                } else if (line.startsWith("extraFingerprint=")) {
                    extraFingerprint = line.substring("extraFingerprint=".length()).trim();
                }
            }
            if (!slot.isEmpty() && timeline.snapshot(slot) != null) {
                armedSlot = slot;
                restoring = true;
                jsonMaterialized = false;
                armedExtraFingerprint = extraFingerprint;
                LOG.warn("restore marker found; re-armed {} before world load", slot);
            } else {
                LOG.error("restore marker has unknown slot '{}'; manual intervention required", slot);
            }
        } catch (IOException e) {
            LOG.error("cannot read restore marker: {}", e.toString());
        }
    }

    public static BackupRuntime get() {
        return instance;
    }

    public Path worldDir() {
        return worldDir;
    }

    public String worldKey() {
        return worldKey;
    }

    public String vaultKey() {
        return vaultKey;
    }

    public Path snapshotRoot() {
        return snapshotRoot;
    }

    public Timeline timeline() {
        return timeline;
    }

    public ChangeSetBuffer buffer() {
        return buffer;
    }

    public String armedSlot() {
        return armedSlot;
    }

    public boolean isRestoring() {
        return restoring;
    }

    /** True when a write would actually be captured (backup enabled and no restore armed). */
    public boolean captureEnabled() {
        return !restoring && ConfigHolder.values().bool("backup.enabled");
    }

    public long coverHits() {
        return coverHits.get();
    }

    public long coverAbsent() {
        return coverAbsent.get();
    }

    public String lastError() {
        return lastError;
    }

    public static boolean isCowRead() {
        return COW_READ.get();
    }

    public static <T> T withCowRead(Supplier<T> supplier) {
        boolean previous = COW_READ.get();
        COW_READ.set(Boolean.TRUE);
        try {
            return supplier.get();
        } finally {
            COW_READ.set(previous);
        }
    }

    // ---------------------------------------------------------------- capture

    public void captureChunkReadAt(Path folder, int chunkX, int chunkZ, CompoundTag tag) {
        if (tag == null || restoring || armedSlot != null || isCowRead()
                || !ConfigHolder.values().bool("backup.enabled")
                || !ConfigHolder.values().bool("backup.captureOnRead")) {
            return;
        }
        String key = SnapshotKeys.chunkKey(worldDir, folder, chunkX >> 5, chunkZ >> 5);
        if (key == null) {
            return;
        }
        if (ConfigHolder.values().bool("debug.verboseLogging")) {
            LOG.info("capture read {}#{} ch={},{}", key, SnapshotKeys.chunkSubTarget(chunkX, chunkZ),
                    chunkX, chunkZ);
        }
        captureBaseline(new TargetKey(key, SnapshotKeys.chunkSubTarget(chunkX, chunkZ)),
                Block.TYPE_CHUNK, NbtCodec.toBytes(tag));
    }

    public void captureChunkWrite(Path folder, int chunkX, int chunkZ, CompoundTag tag,
                                  Supplier<CompoundTag> oldReader) {
        if (restoring || !ConfigHolder.values().bool("backup.enabled")) {
            return;
        }
        String key = SnapshotKeys.chunkKey(worldDir, folder, chunkX >> 5, chunkZ >> 5);
        if (key == null) {
            return;
        }
        TargetKey target = new TargetKey(key, SnapshotKeys.chunkSubTarget(chunkX, chunkZ));
        if (ConfigHolder.values().bool("debug.verboseLogging")) {
            LOG.info("capture write {}#{}", key, target.subTarget());
        }
        captureWrite(target, Block.TYPE_CHUNK, tag, oldReader);
    }

    public void captureFileWrite(Path file, CompoundTag tag, Supplier<CompoundTag> oldReader) {
        if (restoring || !ConfigHolder.values().bool("backup.enabled")) {
            return;
        }
        String key = SnapshotKeys.fileKey(worldDir, file);
        if (key == null || VaultPaths.isExcluded(key)) {
            return;
        }
        if (ConfigHolder.values().bool("debug.verboseLogging")) {
            LOG.info("capture write {}", key);
        }
        captureWrite(new TargetKey(key, 0L), Block.TYPE_FILE, tag, oldReader);
    }

    /**
     * Baseline-only capture for the optional full importer: never COW, never overwrite an
     * existing chain. Returns true when this file produced a new baseline entry.
     */
    public boolean captureFullBaselineFile(Path file, CompoundTag tag) {
        if (restoring || armedSlot != null) {
            return false;
        }
        String key = SnapshotKeys.fileKey(worldDir, file);
        if (key == null || VaultPaths.isExcluded(key)) {
            return false;
        }
        TargetKey target = new TargetKey(key, 0L);
        synchronized (lock) {
            if (hasAnyBlock(target) || buffer.hasBaseline(target)) {
                return false;
            }
            buffer.setBaseline(target, Block.TYPE_FILE, NbtCodec.toBytes(tag));
            return true;
        }
    }

    /**
     * Runs the optional full baseline once per vault when {@code backup.fullBaseline} is on and
     * there is no snapshot yet. A marker prevents a second scan after the first one succeeds.
     */
    public void maybeFullBaseline(MinecraftServer server) {
        if (!ConfigHolder.values().bool("backup.fullBaseline") || timeline.size() != 0) {
            return;
        }
        Path marker = snapshotRoot.resolve("full-baseline.done");
        if (Files.exists(marker)) {
            return;
        }
        LOG.warn("starting optional full baseline; the server may stall while region reads run");
        FullBaselineImporter.Report report = FullBaselineImporter.run(this, server);
        if (report.failures > 0) {
            LOG.warn("full baseline incomplete, skipping completion marker: {}", report.errors);
            return;
        }
        if (report.chunksPresent == 0 && report.filesCaptured == 0) {
            LOG.warn("full baseline captured nothing (region files may not be flushed yet); "
                    + "it will run again on the next start or via /backup baseline confirm");
            return;
        }
        try {
            Files.writeString(marker, "chunks=" + report.chunksPresent + " files="
                    + report.filesCaptured + " failures=" + report.failures + "\n",
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOG.warn("cannot write full baseline marker: {}", e.toString());
        }
    }

    private void captureWrite(TargetKey target, int type, CompoundTag tag,
                              Supplier<CompoundTag> oldReader) {
        synchronized (lock) {
            if (!hasAnyBlock(target) && !buffer.hasBaseline(target)) {
                if (oldReader == null) {
                    buffer.setBaselineAbsent(target, type);
                } else {
                    try {
                        CompoundTag old = oldReader.get();
                        if (old == null) {
                            buffer.setBaselineAbsent(target, type);
                        } else {
                            buffer.setBaseline(target, type, NbtCodec.toBytes(old));
                            if (ConfigHolder.values().bool("debug.logEveryCow")
                                    || cowWarned.add(target)) {
                                LOG.warn("copy-on-write captured the old value of {}#{}",
                                        target.relPath(), target.subTarget());
                            }
                        }
                    } catch (RuntimeException e) {
                        damaged.add(target);
                        LOG.warn("COW failed for {}#{}: {}", target.relPath(), target.subTarget(),
                                e.toString());
                    }
                }
            }
            if (tag == null) {
                buffer.setLatestAbsent(target, type);
            } else {
                buffer.setLatest(target, type, NbtCodec.toBytes(tag));
            }
        }
    }

    private void captureBaseline(TargetKey target, int type, byte[] data) {
        synchronized (lock) {
            if (hasAnyBlock(target) || buffer.hasBaseline(target)) {
                return;
            }
            buffer.setBaseline(target, type, data);
        }
    }

    // ------------------------------------------------------------------ reads

    public Resolver.Result resolveChunk(Path folder, int chunkX, int chunkZ) {
        String slot = armedSlot;
        if (slot == null) {
            return Resolver.Result.passthrough();
        }
        String key = SnapshotKeys.chunkKey(worldDir, folder, chunkX >> 5, chunkZ >> 5);
        if (key == null) {
            return Resolver.Result.passthrough();
        }
        return resolve(new TargetKey(key, SnapshotKeys.chunkSubTarget(chunkX, chunkZ)),
                Block.TYPE_CHUNK);
    }

    public Resolver.Result resolveFile(Path file) {
        String slot = armedSlot;
        if (slot == null) {
            return Resolver.Result.passthrough();
        }
        String key = SnapshotKeys.fileKey(worldDir, file);
        if (key == null) {
            return Resolver.Result.passthrough();
        }
        // 新实例读 level.dat 时，旧实例的停服保存已经结束；此时把 JSON 写回磁盘，
        // 早于玩家数据/进度被读取。只做一次。
        if (restoring && !jsonMaterialized && BackupHooks.levelFileName().equals(key)) {
            materializeExtraFiles();
        }
        return resolve(new TargetKey(key, 0L), Block.TYPE_FILE);
    }

    private void materializeExtraFiles() {
        Snapshot target = timeline.snapshot(armedSlot);
        if (target == null) {
            throw new IllegalStateException("restore target disappeared: " + armedSlot);
        }
        try {
            ExtraFilePolicy currentPolicy = resolvePolicyForRestore();
            ExtraFileStore.Manifest manifest = ExtraFileStore.read(snapshotRoot, target.slot(),
                    target.generation());
            if (!ExtraFileStore.hasPendingTransaction(snapshotRoot)) {
                ExtraFileStore.RestorePreview preview = ExtraFileStore.preview(worldDir,
                        snapshotRoot, manifest, currentPolicy);
                if (!armedExtraFingerprint.isEmpty()
                        && !armedExtraFingerprint.equals(preview.fingerprint())) {
                    throw new IOException("extra-file restore impact changed after confirmation; "
                            + "review the new file preview before continuing");
                }
                if (armedExtraFingerprint.isEmpty() && preview.needsConfirmation()) {
                    throw new IOException("restore marker has no confirmed extra-file impact; "
                            + "manual preview and confirmation required");
                }
            }
            if (manifest.coverage() == ExtraFileStore.Coverage.LEGACY) {
                int count = JsonStore.materialize(worldDir, snapshotRoot, target.generation(),
                        timeline.visibleGenerations(target.slot()), currentPolicy);
                LOG.info("restore: materialized {} legacy JSON file(s) for {}", count,
                        target.slot());
            } else if (manifest.coverage() == ExtraFileStore.Coverage.FULL) {
                ExtraFileStore.RestoreReport report = ExtraFileStore.materialize(worldDir,
                        snapshotRoot, manifest, currentPolicy, armedExtraFingerprint);
                LOG.info("restore: files for {} restored={} deleted={} unchanged={} skipped={}",
                        target.slot(), report.restored(), report.deleted(), report.unchanged(),
                        report.skipped());
            } else {
                LOG.info("restore: extra-file coverage is OFF for {}", target.slot());
            }
            jsonMaterialized = true;
        } catch (IOException | RuntimeException e) {
            LOG.error("restore: cannot materialize extra files: {}", e.toString());
            throw new IllegalStateException("extra-file restore failed for " + target.slot(), e);
        }
    }

    private ExtraFilePolicy resolvePolicyForRestore() {
        if (ConfigHolder.loaded()) {
            ConfigValues.ExtraFileConfig cfg = ConfigHolder.values().extraFileConfig();
            if (!cfg.rulesValid()) {
                throw new IllegalStateException("invalid extra-file rules: " + cfg.error());
            }
            return cfg.policy();
        }
        // Early world load (level.dat read) may run before Forge/NeoForge loads SERVER config.
        ExtraFilePolicy disk = ConfigMigration.readDiskPolicyIfPresent(worldDir,
                MinimalBackup.gameDir());
        return disk != null ? disk : ConfigHolder.values().extraFilePolicy();
    }

    private Resolver.Result resolve(TargetKey target, int subTargetType) {
        String slot = armedSlot;
        if (slot == null) {
            return Resolver.Result.passthrough();
        }
        try {
            Resolver.Result result = resolver.resolve(target.relPath(), target.subTarget(),
                    subTargetType, slot);
            switch (result.kind()) {
                case PRESENT -> coverHits.incrementAndGet();
                case ABSENT -> coverAbsent.incrementAndGet();
                case PASSTHROUGH -> passThrough.incrementAndGet();
            }
            return result;
        } catch (IOException | RuntimeException e) {
            lastError = e.toString();
            LOG.error("resolve failed for {}#{}: {}", target.relPath(), target.subTarget(), e.toString());
            return Resolver.Result.passthrough();
        }
    }

    // -------------------------------------------------------------- snapshots

    public Snapshot createSnapshot(String source, String displayName) throws IOException {
        return createSnapshot(source, displayName, "");
    }

    public Snapshot createSnapshot(String source, String displayName, String createdBy)
            throws IOException {
        return createSnapshot(source, displayName, createdBy, null);
    }

    private Snapshot createSnapshot(String source, String displayName, String createdBy,
                                    String restoreTarget) throws IOException {
        synchronized (lock) {
            Checkpoint current = checkpoint;
            String parentSlot = timeline.head();
            Snapshot parent = timeline.snapshot(parentSlot);
            // Freeze one immutable extra-file config snapshot for this entire checkpoint.
            ConfigValues.ExtraFileConfig extraCfg = ConfigHolder.values().extraFileConfig();
            ExtraFilePolicy policy = extraCfg.policy();
            boolean extraEnabled = extraCfg.captureActive();
            if (extraCfg.enabled() && !extraCfg.rulesValid()) {
                LOG.error("extra-file capture skipped due to invalid rules: {}", extraCfg.error());
            }
            ExtraFileTracker tracker = extraEnabled ? trackerFor(policy) : null;
            try (ExtraFileStore.Plan extra = ExtraFileStore.prepare(worldDir, snapshotRoot,
                    parentSlot, parent == null ? 0 : parent.generation(), extraEnabled, policy,
                    current.settings().zstdLevel(), tracker)) {
                if (buffer.isEmpty() && (!extraEnabled || !extra.changed())) {
                    throw new IOException("no changes captured since the last snapshot");
                }
                boolean firstSnapshot = timeline.size() == 0;
                Checkpoint.ChangeSet changes = buffer.toChangeSet();
                boolean isDamaged = !damaged.isEmpty();
                Snapshot snapshot = current.create(changes, new Checkpoint.SnapshotInfo()
                        .source(source)
                        .createdBy(createdBy == null ? "" : createdBy)
                        .displayName(displayName == null ? "" : displayName)
                        .worldName(worldKey)
                        .minecraftVersion(MinimalBackup.MINECRAFT)
                        .engineVersion(MinimalBackup.VERSION)
                        .extraBytes(extra.logicalBytes(), extra.physicalBytes())
                        .damaged(isDamaged),
                        (slot, generation, actualParent) -> ExtraFileStore.publish(snapshotRoot,
                                extra, slot, generation, actualParent));
                if (extra.scan() != null) {
                    LOG.info("extra files: {} captured, {} excluded, {} bytes, {} new compressed bytes",
                            extra.scan().entries().size(), extra.scan().excludedFiles()
                                    + extra.scan().excludedDirectories(), extra.logicalBytes(),
                            extra.physicalBytes());
                }
                if (firstSnapshot) {
                    copyWorldIcon();
                }
                buffer.clear();
                damaged.clear();
                cowWarned.clear();
                tables.clear();
                hasBlock.clear();
                lastSnapshotMillis = System.currentTimeMillis();
                // Optional cover: only an integrated/host client installs this hook; a dedicated
                // server leaves it null and never takes a screenshot.
                ThumbnailBridge.capture(snapshot.slot(), snapshotRoot);
                LOG.info("created {} gen={} entries={} logical={} physical={}", snapshot.slot(),
                        snapshot.generation(), snapshot.entryCount(), snapshot.logicalBytes(),
                        snapshot.physicalBytes());
                enforceRetention(restoreTarget);
                return snapshot;
            }
        }
    }

    /** 首个快照时把 icon.png 原样复制到库根；不压缩、不参与回滚。 */
    private void copyWorldIcon() {
        Path source = worldDir.resolve(JsonStore.ICON_NAME);
        Path target = snapshotRoot.resolve(JsonStore.ICON_NAME);
        if (!Files.isRegularFile(source) || Files.exists(target)) {
            return;
        }
        try {
            Files.createDirectories(snapshotRoot);
            AtomicFiles.copy(source, target);
            LOG.info("copied {} to the vault root", JsonStore.ICON_NAME);
        } catch (IOException | RuntimeException e) {
            LOG.warn("cannot copy {}: {}", JsonStore.ICON_NAME, e.toString());
        }
    }

    /**
     * Tombstones the oldest snapshots above the retention limits. Keep the head, active overlay and
     * target of an in-flight restore, even if the checkpoint temporarily exceeds the limit.
     */
    private void enforceRetention(String restoreTarget) throws IOException {
        int keep = ConfigHolder.values().integer("backup.retentionKeep");
        long maxBytes = ConfigHolder.values().longValue("backup.retentionMaxBytes");
        List<Snapshot> live = new ArrayList<>();
        for (Snapshot snapshot : timeline.snapshots()) {
            if (!snapshot.tombstone()) {
                live.add(snapshot);
            }
        }
        live.sort(Comparator.comparingInt(Snapshot::generation));
        long total = 0;
        for (Snapshot snapshot : live) {
            total += snapshot.physicalBytes();
        }
        boolean changed = false;
        int index = 0;
        while (index < live.size() - 1
                && (live.size() - index > keep || (maxBytes > 0 && total > maxBytes))) {
            Snapshot oldest = live.get(index);
            if (!oldest.slot().equals(timeline.head()) && !oldest.slot().equals(armedSlot)
                    && !oldest.slot().equals(restoreTarget)) {
                timeline.tombstone(oldest.slot());
                total -= oldest.physicalBytes();
                changed = true;
            }
            index++;
        }
        if (changed) {
            timeline.save(VaultPaths.indexFile(vaultRoot));
        }
    }

    private void overflowCheckpoint() {
        try {
            createSnapshot("auto", "change-set limit");
        } catch (IOException e) {
            LOG.error("automatic checkpoint failed: {}", e.toString());
        }
    }

    public List<Snapshot> snapshots() {
        List<Snapshot> list = new ArrayList<>(timeline.snapshots());
        list.sort(Comparator.comparingInt(Snapshot::generation));
        return list;
    }

    /**
     * Called once per server tick; creates the interval snapshot when it is due.
     *
     * <p>The interval is measured from the last snapshot of any kind, so a manual checkpoint
     * postpones the next automatic one instead of firing twice in a row.
     */
    public void tick() {
        if (!ConfigHolder.values().bool("backup.enabled")
                || !ConfigHolder.values().bool("backup.triggerOnInterval")) {
            return;
        }
        long interval = ConfigHolder.values().integer("backup.intervalMinutes") * 60_000L;
        if (System.currentTimeMillis() - lastSnapshotMillis < interval) {
            return;
        }
        synchronized (lock) {
            if (buffer.isEmpty()) {
                return;
            }
        }
        try {
            createSnapshot("interval", "");
        } catch (IOException | RuntimeException e) {
            LOG.warn("interval snapshot failed: {}", e.toString());
            lastSnapshotMillis = System.currentTimeMillis();
        }
    }

    /**
     * Finishes a restore that was armed before the world loaded: opens the write path again and
     * checks the integrity gate. Returns {@code false} when no snapshot read was served, in which
     * case the caller must stop the server so the untouched disk state remains authoritative.
     */
    public boolean completeRestore(MinecraftServer server) {
        String slot;
        synchronized (lock) {
            if (!restoring || armedSlot == null) {
                return true;
            }
            if (ExtraFileStore.hasPendingTransaction(snapshotRoot)) {
                LOG.error("restore gate failed: unfinished extra-file restore transaction for {}",
                        armedSlot);
                return false;
            }
            if (coverHits.get() == 0) {
                LOG.error("restore gate failed: {} served no reads; keeping the old world", armedSlot);
                clearRestoreFiles();
                return false;
            }
            restoring = false;
            buffer.clear();
            slot = armedSlot;
            // The gate passed, so the restored snapshot becomes the new head. The next checkpoint
            // must branch off it instead of continuing the abandoned chain.
            timeline.setHead(slot);
            try {
                timeline.save(VaultPaths.indexFile(vaultRoot));
            } catch (IOException e) {
                LOG.error("restored head {} not persisted: {}", slot, e.toString());
            }
        }
        // Never hold the capture lock across a world save: the IOWorker flush calls back into
        // captureWrite and would deadlock with this thread.
        boolean clear = true;
        if (ConfigHolder.values().bool("restore.forceDirty")) {
            try {
                // Materialise the served view before dropping the transaction marker, so a crash
                // in this window resumes the restore instead of leaving a half-written world.
                server.saveEverything(true, true, true);
            } catch (RuntimeException e) {
                clear = false;
                LOG.error("restore force-save failed; keeping restore.marker for the next start: {}",
                        e.toString());
            }
        } else {
            LOG.warn("restore.forceDirty=false: skipped the immediate save; the restored view "
                    + "persists only if the world is saved normally before shutdown");
        }
        synchronized (lock) {
            if (clear) {
                clearRestoreFiles();
            }
            LOG.info("restore materialised: serving {} for this session; coverHits={}", slot,
                    coverHits.get());
        }
        return true;
    }

    /**
     * Server-stopping hook: logs the restore session and, when configured, takes the unload
     * snapshot. Vanilla has already saved the world at this point, so the captured buffer holds
     * the current state.
     */
    public void onServerStopping() {
        synchronized (lock) {
            if (armedSlot != null) {
                LOG.info("restore session ends: slot={} coverHits={} coverAbsent={} pass={}",
                        armedSlot, coverHits.get(), coverAbsent.get(), passThrough.get());
            }
            if (ConfigHolder.values().bool("debug.dumpKeyCoverage")) {
                LOG.info("resolver keys: {}", tables.keySet());
            }
            if (ConfigHolder.values().bool("backup.enabled")
                    && ConfigHolder.values().bool("backup.triggerOnUnload")
                    && !buffer.isEmpty()) {
                try {
                    createSnapshot("unload", "");
                } catch (IOException | RuntimeException e) {
                    LOG.warn("unload snapshot failed: {}", e.toString());
                }
            }
        }
    }

    /**
     * Records the level.dat fingerprint after the final save. The next start compares against it:
     * a different hash means somebody saved the world while the mod was not capturing.
     */
    public void onServerStopped() {
        closeExtraTracker();
        if (armedSlot != null) {
            // The disk state belongs to the world the restore is replacing; it is not a witness
            // of a save made outside the mod.
            return;
        }
        String hash = levelDataHash(worldDir.resolve(BackupHooks.levelFileName()));
        if (hash.isEmpty()) {
            return;
        }
        try {
            Files.writeString(snapshotRoot.resolve(VaultPaths.WORLD_STATE_NAME),
                    "levelData=" + hash + "\nsavedAt=" + System.currentTimeMillis() + "\n",
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException e) {
            LOG.warn("cannot write world.state: {}", e.toString());
        }
    }

    private void checkWorldState() {
        Path levelData = worldDir.resolve(BackupHooks.levelFileName());
        Path state = snapshotRoot.resolve(VaultPaths.WORLD_STATE_NAME);
        if (!Files.isRegularFile(levelData) || !Files.isRegularFile(state)) {
            return;
        }
        String expected = "";
        try {
            for (String line : Files.readAllLines(state, StandardCharsets.UTF_8)) {
                if (line.startsWith("levelData=")) {
                    expected = line.substring("levelData=".length()).trim();
                }
            }
        } catch (IOException e) {
            LOG.warn("cannot read world.state: {}", e.toString());
            return;
        }
        String actual = levelDataHash(levelData);
        if (expected.isEmpty() || actual.isEmpty() || expected.equals(actual)) {
            return;
        }
        worldChangedOutside = true;
        if (timeline.size() > 0) {
            LOG.warn("level.dat changed since the last clean shutdown: the world was saved while "
                    + "minimal-backup was not running. Targets edited in that window keep their "
                    + "last captured version, so a restore may not cover them.");
        }
    }

    private static String levelDataHash(Path file) {
        if (!Files.isRegularFile(file)) {
            return "";
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(Files.readAllBytes(file));
            StringBuilder text = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                text.append(Character.forDigit((b >> 4) & 0xF, 16));
                text.append(Character.forDigit(b & 0xF, 16));
            }
            return text.toString();
        } catch (IOException | NoSuchAlgorithmException e) {
            LOG.warn("cannot hash level.dat: {}", e.toString());
            return "";
        }
    }

    private void clearRestoreFiles() {
        try {
            Files.deleteIfExists(snapshotRoot.resolve(VaultPaths.RESTORE_MARKER_NAME));
            Files.deleteIfExists(snapshotRoot.resolve(VaultPaths.REJOIN_MARKER_NAME));
            armedExtraFingerprint = "";
        } catch (IOException e) {
            LOG.error("cannot clear restore marker: {}", e.toString());
        }
    }

    /**
     * Pre-flight validation before flushing or writing restore markers. Safe to call while the
     * server is live: never mutates runtime state or disk markers.
     */
    public Snapshot validateRestoreTarget(String slot) throws IOException {
        synchronized (lock) {
            if (!Files.isDirectory(worldDir)) {
                throw new IOException("world directory does not exist: " + worldDir);
            }
            Snapshot target = timeline.snapshot(slot);
            if (target == null) {
                throw new IOException("unknown snapshot: " + slot);
            }
            if (target.tombstone()) {
                throw new IOException("snapshot is deleted: " + slot);
            }
            if (target.damaged()) {
                throw new IOException("snapshot is damaged: " + slot);
            }
            // After a completed restore the session keeps serving that snapshot and stops
            // capturing, so a second restore is allowed and simply replaces the overlay. Only a
            // restore that was armed but never completed blocks another one.
            if (restoring && armedSlot != null) {
                throw new IOException("a restore is already in progress: " + armedSlot);
            }
            VerifyReport report = verify(slot);
            if (report.failures > 0) {
                throw new IOException("snapshot failed verification: " + report.failures
                        + " broken target(s); first: " + report.errors.get(0));
            }
            return target;
        }
    }

    public Snapshot prepareRestore(String slot) throws IOException {
        return prepareRestore(slot, previewExtraFiles(slot).fingerprint());
    }

    public Snapshot prepareRestore(String slot, String extraFingerprint) throws IOException {
        synchronized (lock) {
            requireRestoreMarker();
            Snapshot target = validateRestoreTarget(slot);
            if (!buffer.isEmpty()
                    && ConfigHolder.values().bool("restore.autoCheckpointBeforeRestore")) {
                createSnapshot("pre-restore", "before restore " + slot, "", slot);
            }
            arm(slot, extraFingerprint);
            return target;
        }
    }

    private static void requireRestoreMarker() throws IOException {
        if (!ConfigHolder.values().bool("restore.restoreMarker")) {
            throw new IOException("restore.restoreMarker must be enabled to arm a restore");
        }
    }

    public void arm(String slot) throws IOException {
        arm(slot, previewExtraFiles(slot).fingerprint());
    }

    public void arm(String slot, String extraFingerprint) throws IOException {
        synchronized (lock) {
            Snapshot target = timeline.snapshot(slot);
            if (target == null) {
                throw new IOException("unknown snapshot: " + slot);
            }
            if (target.tombstone() || target.damaged()) {
                throw new IOException("cannot arm a deleted or damaged snapshot: " + slot);
            }
            requireRestoreMarker();
            ExtraFileStore.RestorePreview currentImpact = previewExtraFiles(slot);
            if (extraFingerprint == null || !extraFingerprint.equals(currentImpact.fingerprint())) {
                throw new IOException("extra-file restore impact changed; preview and confirm again");
            }
            Path marker = snapshotRoot.resolve(VaultPaths.RESTORE_MARKER_NAME);
            Path rejoin = snapshotRoot.resolve(VaultPaths.REJOIN_MARKER_NAME);
            byte[] content = ("slot=" + slot + "\nphase=armed\nextraFingerprint="
                    + extraFingerprint + "\nat="
                    + System.currentTimeMillis() + "\n").getBytes(StandardCharsets.UTF_8);
            writeMarkersAtomically(marker, rejoin, content);
            armedSlot = slot;
            restoring = true;
            jsonMaterialized = false;
            armedExtraFingerprint = extraFingerprint;
            coverHits.set(0);
            coverAbsent.set(0);
            passThrough.set(0);
            lastError = "";
            LOG.warn("restore armed for {}; writes are not captured until disarm", slot);
        }
    }

    private static void writeMarkersAtomically(Path marker, Path rejoin, byte[] content)
            throws IOException {
        boolean markerExisted = Files.exists(marker);
        byte[] prevMarker = Files.isRegularFile(marker) ? Files.readAllBytes(marker) : null;
        boolean rejoinExisted = Files.exists(rejoin);
        byte[] prevRejoin = Files.isRegularFile(rejoin) ? Files.readAllBytes(rejoin) : null;
        boolean markerAttempted = false;
        boolean rejoinAttempted = false;
        try {
            markerAttempted = true;
            AtomicFiles.write(marker, content);
            rejoinAttempted = true;
            AtomicFiles.write(rejoin, content);
        } catch (IOException | RuntimeException e) {
            if (rejoinAttempted) {
                rollbackMarker(rejoin, rejoinExisted, prevRejoin, e);
            }
            if (markerAttempted) {
                rollbackMarker(marker, markerExisted, prevMarker, e);
            }
            throw e;
        }
    }

    private static void rollbackMarker(Path path, boolean existed, byte[] previous,
                                       Throwable failure) {
        try {
            if (previous != null) {
                AtomicFiles.write(path, previous);
            } else if (!existed) {
                Files.deleteIfExists(path);
            }
        } catch (IOException | RuntimeException rollbackError) {
            failure.addSuppressed(rollbackError);
        }
    }

    public void renameSnapshot(String slot, String displayName) throws IOException {
        synchronized (lock) {
            if (timeline.snapshot(slot) == null) {
                throw new IOException("unknown snapshot: " + slot);
            }
            timeline.rename(slot, displayName);
            timeline.save(VaultPaths.indexFile(vaultRoot));
        }
    }

    public void deleteSnapshot(String slot) throws IOException {
        synchronized (lock) {
            if (timeline.snapshot(slot) == null) {
                throw new IOException("unknown snapshot: " + slot);
            }
            if (slot.equals(armedSlot)) {
                throw new IOException("cannot delete the armed snapshot: " + slot);
            }
            timeline.tombstone(slot);
            timeline.save(VaultPaths.indexFile(vaultRoot));
        }
    }

    /** Result of a chain/block verification pass. */
    public static final class VerifyReport {
        public long targets;
        public long present;
        public long absent;
        public long passThrough;
        public long failures;
        public final List<String> errors = new ArrayList<>();
    }

    /**
     * Reconstructs every block visible to {@code slot} and reports unreadable chains. Targets with
     * no block for this snapshot are counted as pass-through, which is not a failure.
     */
    public VerifyReport verify(String slot) throws IOException {
        Snapshot target = timeline.snapshot(slot);
        if (target == null) {
            throw new IOException("unknown snapshot: " + slot);
        }
        if (target.tombstone()) {
            throw new IOException("snapshot is deleted: " + slot);
        }
        VerifyReport report = new VerifyReport();
        for (Path file : VaultPaths.listZpacks(snapshotRoot)) {
            String rel = VaultPaths.keyForZpack(snapshotRoot, file);
            BlockTable table;
            try {
                table = BlockFile.loadTable(file, -1L);
            } catch (IOException | RuntimeException e) {
                report.failures++;
                report.errors.add(rel + ": " + e.getMessage());
                continue;
            }
            for (long subTarget : table.subTargets(Block.TYPE_FILE)) {
                verifyTarget(rel, table, subTarget, Block.TYPE_FILE, slot, report);
            }
            for (long subTarget : table.subTargets(Block.TYPE_CHUNK)) {
                verifyTarget(rel, table, subTarget, Block.TYPE_CHUNK, slot, report);
            }
        }
        try {
            ExtraFileStore.Manifest manifest = ExtraFileStore.read(snapshotRoot, target.slot(),
                    target.generation());
            if (manifest.coverage() == ExtraFileStore.Coverage.LEGACY) {
                long[] jsonCounters = new long[4];
                List<String> jsonErrors = new ArrayList<>();
                JsonStore.verify(snapshotRoot, target.generation(), timeline.visibleGenerations(slot),
                        jsonCounters, jsonErrors, Math.max(0, 20 - report.errors.size()));
                report.targets += jsonCounters[0];
                report.absent += jsonCounters[1];
                report.present += jsonCounters[2];
                report.failures += jsonCounters[3];
                report.errors.addAll(jsonErrors);
            } else {
                ExtraFileStore.verify(snapshotRoot, target.slot(), target.generation());
                report.targets += manifest.entries().size();
                report.present += manifest.entries().size();
            }
        } catch (IOException e) {
            report.failures++;
            if (report.errors.size() < 20) {
                report.errors.add("extra files: " + e.getMessage());
            }
        }
        return report;
    }

    /** Read-only extra-file impact preview for restore confirmation. */
    public ExtraFileStore.RestorePreview previewExtraFiles(String slot) throws IOException {
        Snapshot target = timeline.snapshot(slot);
        if (target == null || target.tombstone()) {
            throw new IOException("unknown or deleted snapshot: " + slot);
        }
        ExtraFileStore.Manifest manifest = ExtraFileStore.read(snapshotRoot, target.slot(),
                target.generation());
        return ExtraFileStore.preview(worldDir, snapshotRoot, manifest,
                ConfigHolder.values().extraFilePolicy());
    }

    public String restoreWorldIdentity() {
        return worldDir.toString();
    }

    private void verifyTarget(String rel, BlockTable table, long subTarget, int subTargetType,
                              String slot, VerifyReport report) {
        report.targets++;
        try {
            Resolver.Result result = resolver.resolve(rel, table, subTarget, subTargetType, slot);
            switch (result.kind()) {
                case PRESENT -> report.present++;
                case ABSENT -> report.absent++;
                case PASSTHROUGH -> report.passThrough++;
            }
        } catch (IOException | RuntimeException e) {
            report.failures++;
            if (report.errors.size() < 20) {
                report.errors.add(rel + "#" + subTarget + "[" + subTargetType + "]: "
                        + e.getMessage());
            }
        }
    }

    /** Drops blocks that no live generation can reach. */
    public Compactor.Report collectGarbage() throws IOException {
        synchronized (lock) {
            if (armedSlot != null) {
                throw new IOException("cannot compact while a restore is armed: " + armedSlot);
            }
            if (ExtraFileStore.hasPendingTransaction(snapshotRoot)) {
                throw new IOException("cannot compact while an extra-file restore transaction is pending");
            }
            int removed = ExtraFileStore.collectGarbage(snapshotRoot, timeline);
            Compactor.Report report = new Compactor(snapshotRoot, timeline).compact();
            if (removed > 0) {
                LOG.info("extra-file gc: removed {} unreferenced object(s)", removed);
            }
            return report;
        }
    }

    public void disarm() throws IOException {
        armedSlot = null;
        restoring = false;
        jsonMaterialized = false;
        armedExtraFingerprint = "";
        Files.deleteIfExists(snapshotRoot.resolve(VaultPaths.RESTORE_MARKER_NAME));
        Files.deleteIfExists(snapshotRoot.resolve(VaultPaths.REJOIN_MARKER_NAME));
        LOG.info("restore disarmed; coverHits={} coverAbsent={} pass={}", coverHits.get(),
                coverAbsent.get(), passThrough.get());
    }

    public boolean hasAnyBlock(TargetKey target) {
        return hasBlock.computeIfAbsent(target, key -> {
            Path file = VaultPaths.zpackFor(snapshotRoot, key.relPath());
            if (!Files.exists(file)) {
                return Boolean.FALSE;
            }
            try {
                BlockTable table = tables.computeIfAbsent(key.relPath(), rel -> {
                    try {
                        Long cache = timeline.cacheOffset(rel);
                        return BlockFile.loadTable(VaultPaths.zpackFor(snapshotRoot, rel),
                                cache == null ? -1L : cache);
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                });
                return !table.blocksFor(key.subTarget()).isEmpty();
            } catch (RuntimeException e) {
                LOG.warn("block table load failed for {}: {}", key.relPath(), e.toString());
                return Boolean.FALSE;
            }
        });
    }

    /** True when the armed restore served at least one block from the snapshot. */
    public boolean restoreServedSnapshot() {
        return coverHits.get() > 0;
    }

    /**
     * A restore that never served a snapshot block looks successful on the client but changed
     * nothing. Callers must surface this instead of reporting a completed rollback.
     */
    public String restoreVerdict() {
        if (armedSlot == null) {
            return "no restore armed";
        }
        if (coverHits.get() == 0) {
            return "restore served no snapshot blocks (coverHits=0)";
        }
        return "restore served " + coverHits.get() + " blocks";
    }

    public String statusText() {
        Snapshot head = timeline.head().isEmpty() ? null : timeline.snapshot(timeline.head());
        long vaultBytes = 0;
        if (Files.isDirectory(snapshotRoot)) {
            try (var stream = Files.walk(snapshotRoot)) {
                vaultBytes = stream.filter(Files::isRegularFile).mapToLong(path -> {
                    try {
                        return Files.size(path);
                    } catch (IOException ignored) {
                        return 0L;
                    }
                }).sum();
            } catch (IOException ignored) {
                // A status call must never fail because a file vanished during the walk.
            }
        }
        ConfigValues.ExtraFileConfig extraCfg = ConfigHolder.values().extraFileConfig();
        return "world=" + worldKey
                + (vaultKey.equals(worldKey) ? "" : " vault=" + vaultKey)
                + " snapshots=" + timeline.size() + " head=" + timeline.head()
                + " buffered=" + buffer.size() + " bufferedBytes=" + buffer.bytes()
                + " vaultBytes=" + vaultBytes
                + (head == null ? "" : " last=" + head.slot() + "/" + head.source()
                        + "@" + head.savedAt())
                + " armed=" + (armedSlot == null ? "no" : armedSlot)
                + " coverHits=" + coverHits.get() + " coverAbsent=" + coverAbsent.get()
                + " pass=" + passThrough.get()
                + (worldChangedOutside ? " externalSave=yes" : "")
                + (!extraCfg.rulesValid() ? " extraRulesError=" + extraCfg.error() : "")
                + (lastError.isEmpty() ? "" : " lastError=" + lastError);
    }

    private ExtraFileTracker trackerFor(ExtraFilePolicy policy) throws IOException {
        if (extraTracker != null && extraTracker.matches(worldDir, policy)) {
            return extraTracker;
        }
        closeExtraTracker();
        extraTracker = new ExtraFileTracker(worldDir, policy);
        return extraTracker;
    }

    private void closeExtraTracker() {
        ExtraFileTracker current = extraTracker;
        extraTracker = null;
        if (current != null) {
            try {
                current.close();
            } catch (IOException e) {
                LOG.warn("cannot close extra-file tracker: {}", e.toString());
            }
        }
    }

}
