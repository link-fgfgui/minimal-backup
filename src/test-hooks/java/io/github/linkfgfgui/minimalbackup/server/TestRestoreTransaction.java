package io.github.linkfgfgui.minimalbackup.server;

import io.github.linkfgfgui.minimalbackup.config.ConfigHolder;
import io.github.linkfgfgui.minimalbackup.engine.Snapshot;
import io.github.linkfgfgui.minimalbackup.engine.VaultPaths;
import io.github.linkfgfgui.minimalbackup.ui.BackupResponse;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;

/**
 * Fault-injection tests for the restore transaction: clean disconnect of all players on dedicated
 * server external restart, post-arm mandatory halt, pre-arm failure isolation, concurrency guard,
 * checkpoint retention, and partial marker rollback.
 */
public final class TestRestoreTransaction {
    private TestRestoreTransaction() {
    }

    public static void run(Path gameDir) throws Exception {
        testDedicatedDisconnectsAllPlayers();
        testDisconnectErrorDoesNotBlockOthersOrHalt();
        testEmptyDedicatedServerHaltsCleanly();
        testPreArmFailureAndConcurrency(gameDir);
        testCheckpointRetentionAndMarkerReload(gameDir);
        testArmPartialFailureRollback(gameDir);
    }

    private static void testDedicatedDisconnectsAllPlayers() {
        FakeGateway gw = new FakeGateway();
        FakePlayer p1 = new FakePlayer("p1");
        FakePlayer p2 = new FakePlayer("p2");
        FakePlayer p3 = new FakePlayer("p3");
        gw.online.addAll(List.of(p1, p2, p3));

        BackupResponse response = BackupService.restore(gw, "S1", true);
        HookTestSupport.check(response.ok(), "dedicated restore should succeed");
        HookTestSupport.eq("armed|EXTERNAL", response.code(), "dedicated mode is strictly EXTERNAL");
        HookTestSupport.eq(List.of("p1", "p2", "p3"), gw.disconnected,
                "all players disconnected cleanly");
        HookTestSupport.eq(RestoreHandoff.RECONNECT_KEY, p2.disconnectKey, "reconnect key set");
        HookTestSupport.contains(p2.disconnectFallback, "Minimal Backup:",
                "fallback text is readable for vanilla clients");
        HookTestSupport.eq(0, gw.localReloadCalls, "dedicated never triggers local reload");
        HookTestSupport.eq(1, gw.haltCalls, "halt called exactly once");
    }

    private static void testDisconnectErrorDoesNotBlockOthersOrHalt() {
        FakeGateway gw = new FakeGateway();
        FakePlayer p1 = new FakePlayer("p1");
        FakePlayer p2 = new FakePlayer("p2");
        p2.throwOnDisconnect = new IllegalStateException("disconnect boom");
        FakePlayer p3 = new FakePlayer("p3");
        gw.online.addAll(List.of(p1, p2, p3));

        BackupResponse response = BackupService.restore(gw, "S1", true);
        HookTestSupport.check(response.ok(), "disconnect exception must not abort halt");
        HookTestSupport.eq(List.of("p1", "p3"), gw.disconnected,
                "remaining players still disconnected");
        HookTestSupport.eq(1, gw.haltCalls, "halt called exactly once");
        HookTestSupport.check(BackupService.tryBeginRestoreForTest(), "restore tx lock released");
        BackupService.endRestoreForTest();
    }

    private static void testEmptyDedicatedServerHaltsCleanly() {
        FakeGateway empty = new FakeGateway();
        BackupResponse response = BackupService.restore(empty, "S1", true);
        HookTestSupport.check(response.ok(), "empty server ok");
        HookTestSupport.eq("armed|EXTERNAL", response.code(), "external armed code");
        HookTestSupport.eq(0, empty.disconnected.size(), "no players to disconnect");
        HookTestSupport.eq(1, empty.haltCalls, "halt called once");
    }

    private static void testPreArmFailureAndConcurrency(Path gameDir) throws Exception {
        // Pre-arm failure never arms or halts.
        FakeGateway preFail = new FakeGateway();
        preFail.failValidate = new IOException("broken target");
        BackupResponse failResp = BackupService.restore(preFail, "S1", true);
        HookTestSupport.check(!failResp.ok(), "pre-arm failure returns fail");
        HookTestSupport.eq(0, preFail.saveCalls, "no flush on validate failure");
        HookTestSupport.eq(0, preFail.prepareCalls, "no arm on validate failure");
        HookTestSupport.eq(0, preFail.haltCalls, "no halt on validate failure");

        // Duplicate request rejected while another restore transaction is running.
        HookTestSupport.check(BackupService.tryBeginRestoreForTest(), "acquire tx lock");
        try {
            FakeGateway dup = new FakeGateway();
            BackupResponse dupResp = BackupService.restore(dup, "S1", true);
            HookTestSupport.check(!dupResp.ok(), "rejected while tx active");
            HookTestSupport.eq("restore-in-progress", dupResp.code(), "duplicate code");
            HookTestSupport.eq(0, dup.haltCalls, "no halt for duplicate");
        } finally {
            BackupService.endRestoreForTest();
        }

        // Duplicate request rejected while runtime is already restoring.
        FakeGateway alreadyArmed = new FakeGateway();
        alreadyArmed.restoreActive = true;
        BackupResponse activeResp = BackupService.restore(alreadyArmed, "S1", true);
        HookTestSupport.check(!activeResp.ok(), "rejected while active");
        HookTestSupport.eq("restore-in-progress", activeResp.code(), "active code");
        HookTestSupport.eq(0, alreadyArmed.haltCalls, "no halt when already armed");

        // Real runtime stays writable when validateRestoreTarget fails.
        Path world = HookTestSupport.world(gameDir, "PreArmWorld");
        BackupRuntime runtime = BackupRuntime.init(world);
        HookTestSupport.expectIOException(() -> runtime.prepareRestore("MISSING"), "unknown",
                "unknown snapshot rejected");
        HookTestSupport.check(!runtime.isRestoring(), "runtime remains writable");
        HookTestSupport.check(
                !Files.exists(runtime.snapshotRoot().resolve(VaultPaths.RESTORE_MARKER_NAME)),
                "no restore marker written");
    }

    private static void testCheckpointRetentionAndMarkerReload(Path gameDir) throws Exception {
        Path world = HookTestSupport.world(gameDir, "RestoreRetention");
        BackupRuntime runtime = BackupRuntime.init(world);
        Path region = world.resolve("region");
        runtime.captureChunkWrite(region, 0, 0, HookTestSupport.tag("original", 1), () -> null);
        String slot = runtime.createSnapshot("test", "original").slot();
        runtime.captureChunkWrite(region, 1, 1, HookTestSupport.tag("changed", 2), () -> null);
        int previousKeep = ConfigHolder.values().integer("backup.retentionKeep");
        boolean previousMarker = ConfigHolder.values().bool("restore.restoreMarker");
        try {
            runtime.validateRestoreTarget(slot);
            ConfigHolder.values().set("restore.restoreMarker", false);
            HookTestSupport.expectIOException(() -> runtime.prepareRestore(slot),
                    "restoreMarker", "disabled after preflight");
            HookTestSupport.expectIOException(() -> runtime.arm(slot),
                    "restoreMarker", "disabled at commit");
            HookTestSupport.check(!runtime.isRestoring() && runtime.armedSlot() == null,
                    "marker refusal leaves writes enabled");
            HookTestSupport.eq(1, runtime.timeline().size(), "no unnecessary checkpoint");
            HookTestSupport.check(!Files.exists(runtime.snapshotRoot().resolve(
                    VaultPaths.RESTORE_MARKER_NAME)), "no marker on refusal");

            ConfigHolder.values().set("restore.restoreMarker", true);
            ConfigHolder.values().set("backup.retentionKeep", 1);
            runtime.prepareRestore(slot);
            HookTestSupport.eq(2, runtime.timeline().size(), "checkpoint created");
            HookTestSupport.eq(slot, runtime.armedSlot(), "original armed");
            HookTestSupport.check(!runtime.timeline().snapshot(slot).tombstone(),
                    "checkpoint retention preserves restore target");
            runtime.disarm();
        } finally {
            ConfigHolder.values().set("backup.retentionKeep", previousKeep);
            ConfigHolder.values().set("restore.restoreMarker", previousMarker);
        }
    }

    private static void testArmPartialFailureRollback(Path gameDir) throws Exception {
        Path world = HookTestSupport.world(gameDir, "ArmRollbackWorld");
        BackupRuntime runtime = BackupRuntime.init(world);
        Path region = world.resolve("region");

        runtime.captureChunkWrite(region, 0, 0, HookTestSupport.tag("s1", 1), () -> null);
        Snapshot s1 = runtime.createSnapshot("test", "s1");
        runtime.captureChunkWrite(region, 0, 0, HookTestSupport.tag("s2", 2), () -> null);
        Snapshot s2 = runtime.createSnapshot("test", "s2");

        // Complete a restore to S1 so armedSlot="S1" and restoring=false (overlay active).
        ConfigHolder.values().set("restore.forceDirty", false);
        try {
            runtime.prepareRestore(s1.slot());
            HookTestSupport.check(runtime.resolveChunk(region, 0, 0).kind()
                    != io.github.linkfgfgui.minimalbackup.engine.Resolver.Kind.PASSTHROUGH,
                    "s1 chunk served");
            HookTestSupport.check(runtime.completeRestore(null), "completeRestore s1");
        } finally {
            ConfigHolder.values().set("restore.forceDirty", true);
        }
        HookTestSupport.eq(s1.slot(), runtime.armedSlot(), "s1 overlay active");
        HookTestSupport.check(!runtime.isRestoring(), "s1 no longer restoring");

        // Block writing restore.rejoin with a non-empty directory to force a partial failure in
        // arm() (JDK's non-atomic REPLACE_EXISTING move can delete an empty directory).
        Path marker = runtime.snapshotRoot().resolve(VaultPaths.RESTORE_MARKER_NAME);
        Path rejoin = runtime.snapshotRoot().resolve(VaultPaths.REJOIN_MARKER_NAME);
        Files.createDirectories(rejoin);
        Path blocker = rejoin.resolve("keep");
        Files.writeString(blocker, "blocker");
        boolean threw = false;
        try {
            runtime.arm(s2.slot());
        } catch (IOException expected) {
            threw = true;
        }
        HookTestSupport.check(threw, "arm must fail when restore.rejoin cannot be written");
        HookTestSupport.check(!Files.exists(marker), "restore.marker rolled back after failure");
        HookTestSupport.check(Files.isDirectory(rejoin), "pre-existing blocker untouched");
        HookTestSupport.eq(s1.slot(), runtime.armedSlot(), "previous overlay preserved");
        HookTestSupport.check(!runtime.isRestoring(), "restoring flag unchanged");

        // Once unblocked, arm(s2) succeeds cleanly.
        Files.delete(blocker);
        Files.delete(rejoin);
        runtime.arm(s2.slot());
        HookTestSupport.eq(s2.slot(), runtime.armedSlot(), "s2 armed after unblock");
        HookTestSupport.check(runtime.isRestoring(), "restoring flag set on success");
        HookTestSupport.check(Files.isRegularFile(marker), "marker written on success");
        HookTestSupport.check(Files.isRegularFile(rejoin), "rejoin written on success");
        runtime.disarm();
    }

    private static final class FakePlayer {
        final String name;
        RuntimeException throwOnDisconnect;
        String disconnectKey = "";
        String disconnectFallback = "";

        FakePlayer(String name) {
            this.name = name;
        }
    }

    private static final class FakeGateway implements BackupService.RestoreGateway<FakePlayer> {
        final List<FakePlayer> online = new ArrayList<>();
        final List<String> disconnected = new ArrayList<>();
        boolean restoreActive;
        IOException failValidate;
        int saveCalls;
        int prepareCalls;
        int localReloadCalls;
        int haltCalls;

        @Override
        public boolean isSingleplayer() {
            return false;
        }

        @Override
        public boolean isSingleplayerOwner(FakePlayer player) {
            return false;
        }

        @Override
        public boolean isRestoreActive() {
            return restoreActive;
        }

        @Override
        public void validateBeforeFlush(String slot) throws IOException {
            if (failValidate != null) {
                throw failValidate;
            }
        }

        @Override
        public void saveEverything() {
            saveCalls++;
        }

        @Override
        public Snapshot prepareRestore(String slot) {
            prepareCalls++;
            return new Snapshot.Builder(slot)
                    .generation(1)
                    .source("test")
                    .minecraftVersion("1.21.1")
                    .engineVersion("0.1.0")
                    .build();
        }

        @Override
        public List<FakePlayer> players() {
            return online;
        }

        @Override
        public void notifyLocalReload(String slot) {
            localReloadCalls++;
        }

        @Override
        public void disconnect(FakePlayer player, Component reason) {
            if (player.throwOnDisconnect != null) {
                throw player.throwOnDisconnect;
            }
            if (reason.getContents() instanceof TranslatableContents tc) {
                player.disconnectKey = tc.getKey();
                player.disconnectFallback = tc.getFallback() == null ? "" : tc.getFallback();
            }
            disconnected.add(player.name);
        }

        @Override
        public void haltServer() {
            haltCalls++;
        }
    }
}
