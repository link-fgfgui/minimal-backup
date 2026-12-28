package io.github.linkfgfgui.minimalbackup.server;

import io.github.linkfgfgui.minimalbackup.engine.Snapshot;
import io.github.linkfgfgui.minimalbackup.engine.VaultPaths;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * P1 tests: cross-{@code --universe} vault ownership isolation, refusal of ambiguous or
 * conflicting vaults, spaces in paths, {@link ServerRestartContext} guards against empty worlds
 * and path mismatches, and {@link StartupFlags} capture semantics.
 */
public final class TestRestartContextAndVault {
    private TestRestartContextAndVault() {
    }

    public static void run(Path gameDir) throws Exception {
        testCrossUniverseIsolation(gameDir);
        testAmbiguousAndConflictingVaults(gameDir);
        testDefaultLegacyOwnership(gameDir);
        testSpacesInPaths(gameDir);
        testRestartContextValidation(gameDir);
        testStartupFlags();
    }

    private static void testCrossUniverseIsolation(Path gameDir) throws Exception {
        Path defaultWorld = createWorld(gameDir.resolve("SameWorld"));
        Path uniAWorld = createWorld(gameDir.resolve("uni-a").resolve("SameWorld"));
        Path uniBWorld = createWorld(gameDir.resolve("uni-b").resolve("SameWorld"));

        BackupRuntime rtDefault = BackupRuntime.init(defaultWorld);
        BackupRuntime rtA = BackupRuntime.init(uniAWorld);
        BackupRuntime rtB = BackupRuntime.init(uniBWorld);

        HookTestSupport.eq("SameWorld", rtDefault.vaultKey(), "default world uses leaf key");
        HookTestSupport.check(!rtA.vaultKey().equals(rtDefault.vaultKey()),
                "uni-a gets scoped vault key");
        HookTestSupport.check(!rtB.vaultKey().equals(rtDefault.vaultKey()),
                "uni-b gets scoped vault key");
        HookTestSupport.check(!rtA.vaultKey().equals(rtB.vaultKey()),
                "uni-a and uni-b get distinct vaults");
        HookTestSupport.eq("SameWorld", rtA.worldKey(), "worldKey stays leaf name");
        HookTestSupport.eq("SameWorld", rtB.worldKey(), "worldKey stays leaf name");

        // Each vault records its own canonical owner path.
        HookTestSupport.contains(readOwner(rtDefault), defaultWorld.toRealPath().toString(),
                "default owner recorded");
        HookTestSupport.contains(readOwner(rtA), uniAWorld.toRealPath().toString(),
                "uni-a owner recorded");
        HookTestSupport.contains(readOwner(rtB), uniBWorld.toRealPath().toString(),
                "uni-b owner recorded");

        // Arming restore in uni-a must not place restore.marker into uni-b or default.
        rtA.captureChunkWrite(uniAWorld.resolve("region"), 0, 0,
                HookTestSupport.tag("a1", 1), () -> null);
        Snapshot sA = rtA.createSnapshot("test", "a1");
        rtA.arm(sA.slot());
        HookTestSupport.check(
                Files.exists(rtA.snapshotRoot().resolve(VaultPaths.RESTORE_MARKER_NAME)),
                "uni-a has restore marker");
        HookTestSupport.check(
                !Files.exists(rtB.snapshotRoot().resolve(VaultPaths.RESTORE_MARKER_NAME)),
                "uni-b untouched");
        HookTestSupport.check(
                !Files.exists(rtDefault.snapshotRoot().resolve(VaultPaths.RESTORE_MARKER_NAME)),
                "default untouched");
        rtA.disarm();
    }

    private static void testAmbiguousAndConflictingVaults(Path gameDir) throws Exception {
        // Legacy vault with index.properties and NO vault.owner.
        Path legacyWorld = createWorld(gameDir.resolve("custom-u").resolve("LegacyWorld"));
        Path legacySnap = VaultPaths.snapshotRoot(VaultPaths.vaultRoot(gameDir, "LegacyWorld"));
        Files.createDirectories(legacySnap);
        Path legacyIndex = legacySnap.resolve(VaultPaths.INDEX_FILE_NAME);
        Files.writeString(legacyIndex, "gen=1\nhead=\n", StandardCharsets.UTF_8);

        HookTestSupport.expectIOException(() -> BackupRuntime.init(legacyWorld),
                "unknown ownership", "refuse un-owned legacy vault for custom universe");
        HookTestSupport.check(Files.exists(legacyIndex), "legacy index untouched");
        HookTestSupport.check(!Files.exists(legacySnap.resolve(VaultPaths.VAULT_OWNER_NAME)),
                "legacy vault not silently claimed");

        // Conflicting vault.owner on a default path.
        Path conflictWorld = createWorld(gameDir.resolve("OwnedConflict"));
        Path otherWorld = createWorld(gameDir.resolve("other-u").resolve("OwnedConflict"));
        Path conflictSnap = VaultPaths.snapshotRoot(VaultPaths.vaultRoot(gameDir, "OwnedConflict"));
        Files.createDirectories(conflictSnap);
        Path ownerFile = conflictSnap.resolve(VaultPaths.VAULT_OWNER_NAME);
        String originalOwner = "worldDir=" + otherWorld.toRealPath() + "\n";
        Files.writeString(ownerFile, originalOwner, StandardCharsets.UTF_8);

        HookTestSupport.expectIOException(() -> BackupRuntime.init(conflictWorld),
                "belongs to", "refuse vault owned by another world");
        HookTestSupport.eq(originalOwner, Files.readString(ownerFile, StandardCharsets.UTF_8),
                "existing vault.owner preserved");
    }

    private static void testDefaultLegacyOwnership(Path gameDir) throws Exception {
        Path world = createWorld(gameDir.resolve("LegacyDefault"));
        BackupRuntime original = BackupRuntime.init(world);
        original.onServerStopped();
        Path root = original.snapshotRoot();
        Path owner = root.resolve(VaultPaths.VAULT_OWNER_NAME);
        Path marker = root.resolve(VaultPaths.RESTORE_MARKER_NAME);
        Files.delete(owner);
        BackupRuntime.init(createWorld(gameDir.resolve("InterveningWorld")));

        // Even a matching level.dat cannot authorize an unowned pending restore.
        Files.writeString(marker, "slot=S1\n");
        HookTestSupport.expectIOException(() -> BackupRuntime.init(world),
                "unknown ownership", "unowned pending transaction rejected");
        HookTestSupport.eq("slot=S1\n", Files.readString(marker), "marker stays untouched");
        HookTestSupport.check(!Files.exists(owner), "pending vault not claimed");
        HookTestSupport.check(BackupRuntime.get() == null, "no stale runtime after refusal");

        Files.delete(marker);
        Path level = world.resolve(BackupHooks.levelFileName());
        byte[] contents = Files.readAllBytes(level);
        Files.writeString(level, "different world");
        HookTestSupport.expectIOException(() -> BackupRuntime.init(world),
                "unknown ownership", "mismatched fingerprint rejected");
        HookTestSupport.check(!Files.exists(owner), "mismatched vault not claimed");

        Files.write(level, contents);
        BackupRuntime verified = BackupRuntime.init(world);
        HookTestSupport.contains(readOwner(verified), world.toRealPath().toString(),
                "matching clean legacy vault remains usable");
    }

    private static void testSpacesInPaths(Path gameDir) throws Exception {
        Path universe = gameDir.resolve("my universe");
        Path world = createWorld(universe.resolve("my world"));
        Path props = universe.resolve("custom server.properties");
        Files.writeString(props, "server-port=25565\n", StandardCharsets.UTF_8);

        BackupRuntime runtime = BackupRuntime.init(world);
        HookTestSupport.check(runtime.vaultKey().startsWith("my world__"),
                "scoped key handles spaces");
        runtime.captureChunkWrite(world.resolve("region"), 0, 0,
                HookTestSupport.tag("sp", 1), () -> null);
        Snapshot snap = runtime.createSnapshot("test", "with spaces");
        runtime.arm(snap.slot());
        runtime.disarm();

        ServerRestartContext ctx = new ServerRestartContext(gameDir, props, universe, universe,
                "my world", world, 25570, 25565, false, "127.0.0.1", true, true, "srv-space");
        ctx.validateBeforeStart();
    }

    private static void testRestartContextValidation(Path gameDir) throws Exception {
        Path universe = gameDir.resolve("uni-ctx");
        Path world = createWorld(universe.resolve("ctx-world"));
        Path otherWorld = createWorld(universe.resolve("other-world"));
        Path props = universe.resolve("server.properties");
        Files.writeString(props, "server-port=25565\n", StandardCharsets.UTF_8);

        // Valid context with --port override, dynamicPort, safeMode, demo, serverId.
        ServerRestartContext valid = new ServerRestartContext(gameDir, props, universe, universe,
                "ctx-world", world, 25570, 25565, true, "0.0.0.0", true, true, "srv-1");
        valid.validateBeforeStart();

        // Missing server.properties rejected.
        ServerRestartContext missingProps = new ServerRestartContext(gameDir,
                universe.resolve("missing.properties"), universe, universe,
                "ctx-world", world, 25570, 25565, false, "", false, false, "srv-1");
        HookTestSupport.expectIOException(missingProps::validateBeforeStart,
                "server.properties not found", "missing properties rejected");

        // Path mismatch (universe/levelId != actualWorldDir) rejected.
        ServerRestartContext mismatch = new ServerRestartContext(gameDir, props, universe, universe,
                "ctx-world", otherWorld, 25570, 25565, false, "", false, false, "srv-1");
        HookTestSupport.expectIOException(mismatch::validateBeforeStart,
                "path mismatch", "mismatched world path rejected");

        // Empty world directory without level.dat rejected (forbids creating an empty world).
        Path emptyWorld = universe.resolve("empty-world");
        Files.createDirectories(emptyWorld);
        ServerRestartContext empty = new ServerRestartContext(gameDir, props, universe, universe,
                "empty-world", emptyWorld, 25570, 25565, false, "", false, false, "srv-1");
        HookTestSupport.expectIOException(empty::validateBeforeStart,
                "empty world", "missing level data rejected");

        // Invalid port rejected.
        ServerRestartContext badPort = new ServerRestartContext(gameDir, props, universe, universe,
                "ctx-world", world, 0, 0, true, "", false, false, "srv-1");
        HookTestSupport.expectIOException(badPort::validateBeforeStart,
                "invalid effective server port", "zero port rejected");
    }

    private static void testStartupFlags() {
        StartupFlags.resetForTest();
        try {
            RestoreSwap.swapping = true;
            StartupFlags.recordDedicatedSafeMode(true);
            HookTestSupport.check(!StartupFlags.safeModeCaptured(),
                    "restart ignored before initial capture");

            RestoreSwap.swapping = false;
            StartupFlags.recordDedicatedSafeMode(true);
            HookTestSupport.check(StartupFlags.safeModeCaptured(), "captured once");
            HookTestSupport.check(StartupFlags.dedicatedSafeMode(), "safeMode=true recorded");

            StartupFlags.recordDedicatedSafeMode(false);
            HookTestSupport.check(StartupFlags.dedicatedSafeMode(),
                    "subsequent calls do not overwrite captured flag");
        } finally {
            RestoreSwap.swapping = false;
            StartupFlags.resetForTest();
        }
    }

    private static Path createWorld(Path worldDir) throws Exception {
        Files.createDirectories(worldDir.resolve("region"));
        Files.createDirectories(worldDir.resolve("data"));
        Files.createDirectories(worldDir.resolve("playerdata"));
        Files.write(worldDir.resolve(BackupHooks.levelFileName()), new byte[]{1, 2, 3});
        return worldDir;
    }

    private static String readOwner(BackupRuntime runtime) throws Exception {
        return Files.readString(runtime.snapshotRoot().resolve(VaultPaths.VAULT_OWNER_NAME),
                StandardCharsets.UTF_8);
    }
}
