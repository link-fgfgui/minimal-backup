package io.github.linkfgfgui.minimalbackup.server;

import io.github.linkfgfgui.minimalbackup.config.ConfigHolder;
import io.github.linkfgfgui.minimalbackup.engine.Snapshot;
import io.github.linkfgfgui.minimalbackup.engine.VaultPaths;
import io.github.linkfgfgui.minimalbackup.ui.BackupResponse;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;

/**
 * Fault-injection tests for the P0 restore transaction: mixed-client channel capability routing,
 * post-arm mandatory halt, partial marker rollback, {@link RestoreHold} isolation across failures
 * and overlapping rounds, and {@link RestoreSwap#waitForWorldLockRelease}.
 */
public final class TestRestoreTransaction {
    private TestRestoreTransaction() {
    }

    public static void run(Path gameDir) throws Exception {
        testMixedClientsNoChannel();
        testMixedClientsSendThrows();
        testNoEligiblePlayers();
        testPostArmFailuresStillHalt();
        testPreArmFailureAndConcurrency(gameDir);
        testArmPartialFailureRollback(gameDir);
        testCheckpointRetentionAndMarkerReload(gameDir);
        testRestoreHoldFaultIsolation();
        testRestoreHoldSessionDelayedClose();
        testWorldLockWait(gameDir);
    }

    private static void testMixedClientsNoChannel() {
        FakeGateway gw = new FakeGateway();
        FakePlayer p1 = new FakePlayer("p1", true, true);
        FakePlayer p2 = new FakePlayer("p2", true, false);
        FakePlayer p3 = new FakePlayer("p3", true, true);
        gw.online.addAll(List.of(p1, p2, p3));

        BackupResponse response = BackupService.restore(gw, "S1", true);
        HookTestSupport.check(response.ok(), "mixed restore should succeed");
        HookTestSupport.eq(List.of("p1", "p3"), gw.signaled, "only capable players get signal");
        HookTestSupport.eq(List.of("p1", "p3"), gw.held, "only capable players enter hold");
        HookTestSupport.eq(List.of("p2"), gw.disconnected, "unsupported player is disconnected");
        HookTestSupport.eq(RestoreHandoff.RECONNECT_KEY, p2.disconnectKey, "reconnect key set");
        HookTestSupport.contains(p2.disconnectFallback, "Minimal Backup:",
                "fallback text is readable");
        HookTestSupport.eq(1, gw.scheduleCalls, "restart scheduled once");
        HookTestSupport.eq(1, gw.holdCalls, "hold called once");
        HookTestSupport.eq(1, gw.haltCalls, "halt called exactly once");
    }

    private static void testMixedClientsSendThrows() {
        FakeGateway gw = new FakeGateway();
        FakePlayer p1 = new FakePlayer("p1", true, true);
        FakePlayer p2 = new FakePlayer("p2", true, true);
        p2.throwOnSignal = new UnsupportedOperationException("simulated unnegotiated channel");
        FakePlayer p3 = new FakePlayer("p3", true, true);
        gw.online.addAll(List.of(p1, p2, p3));

        BackupResponse response = BackupService.restore(gw, "S1", true);
        HookTestSupport.check(response.ok(), "send exception must not abort restore");
        HookTestSupport.eq(List.of("p1", "p3"), gw.signaled, "third player still gets signal");
        HookTestSupport.eq(List.of("p1", "p3"), gw.held, "throwing player excluded from hold");
        HookTestSupport.eq(List.of("p2"), gw.disconnected, "throwing player is disconnected");
        HookTestSupport.eq(1, gw.scheduleCalls, "restart scheduled once");
        HookTestSupport.eq(1, gw.haltCalls, "halt called exactly once");
    }

    private static void testNoEligiblePlayers() {
        // Zero players online.
        FakeGateway empty = new FakeGateway();
        HookTestSupport.check(BackupService.restore(empty, "S1", true).ok(), "empty server ok");
        HookTestSupport.eq(0, empty.holdCalls, "no hold when empty");
        HookTestSupport.eq(1, empty.scheduleCalls, "restart scheduled when empty");
        HookTestSupport.eq(1, empty.haltCalls, "halt called when empty");

        // All unsupported.
        FakeGateway unsupported = new FakeGateway();
        unsupported.online.add(new FakePlayer("v1", true, false));
        unsupported.online.add(new FakePlayer("v2", true, false));
        HookTestSupport.check(BackupService.restore(unsupported, "S1", true).ok(),
                "all-unsupported server ok");
        HookTestSupport.eq(0, unsupported.holdCalls, "no hold when none supported");
        HookTestSupport.eq(List.of("v1", "v2"), unsupported.disconnected,
                "unsupported players disconnected");
        HookTestSupport.eq(1, unsupported.scheduleCalls, "restart scheduled");
        HookTestSupport.eq(1, unsupported.haltCalls, "halt called");

        // All already disconnected before signal.
        FakeGateway offline = new FakeGateway();
        offline.online.add(new FakePlayer("d1", false, true));
        HookTestSupport.check(BackupService.restore(offline, "S1", true).ok(),
                "disconnected players ok");
        HookTestSupport.eq(0, offline.holdCalls, "no hold when disconnected");
        HookTestSupport.eq(0, offline.signaled.size(), "no signal to disconnected");
        HookTestSupport.eq(1, offline.scheduleCalls, "restart scheduled");
        HookTestSupport.eq(1, offline.haltCalls, "halt called");
    }

    private static void testPostArmFailuresStillHalt() {
        // scheduleRestart() throws after arming.
        FakeGateway badRestart = new FakeGateway();
        badRestart.online.add(new FakePlayer("p1", true, true));
        badRestart.throwOnSchedule = new IllegalStateException("restart boom");
        BackupResponse restartResp = BackupService.restore(badRestart, "S1", true);
        HookTestSupport.check(restartResp.ok(), "post-arm restart error still completes halt");
        HookTestSupport.eq("armed|EXTERNAL", restartResp.code(), "report actual restart outcome");
        HookTestSupport.contains(restartResp.message(), "manually", "operator recovery guidance");
        HookTestSupport.eq(1, badRestart.haltCalls, "halt called despite restart error");
        HookTestSupport.eq(List.of("p1"), badRestart.disconnected,
                "held player disconnected when restart fails");
        HookTestSupport.check(RestoreSwap.tryBeginRestore(), "restore tx lock released");
        RestoreSwap.endRestore();

        // hold() throws after scheduling restart.
        FakeGateway badHold = new FakeGateway();
        badHold.online.add(new FakePlayer("p1", true, true));
        badHold.throwOnHold = new IllegalStateException("hold boom");
        BackupResponse holdResp = BackupService.restore(badHold, "S1", true);
        HookTestSupport.check(holdResp.ok(), "post-arm hold error still completes halt");
        HookTestSupport.eq(1, badHold.closeHoldCalls, "closeHold called after hold failure");
        HookTestSupport.eq(List.of("p1"), badHold.disconnected,
                "players disconnected after hold failure");
        HookTestSupport.eq(1, badHold.haltCalls, "halt called despite hold error");
        HookTestSupport.check(RestoreSwap.tryBeginRestore(), "restore tx lock released");
        RestoreSwap.endRestore();
    }

    private static void testPreArmFailureAndConcurrency(Path gameDir) throws Exception {
        // Pre-arm failure never arms or halts.
        FakeGateway preFail = new FakeGateway();
        preFail.failValidate = new IOException("broken target");
        BackupResponse failResp = BackupService.restore(preFail, "S1", true);
        HookTestSupport.check(!failResp.ok(), "pre-arm failure returns fail");
        HookTestSupport.eq(0, preFail.saveCalls, "no flush on validate failure");
        HookTestSupport.eq(0, preFail.prepareCalls, "no arm on validate failure");
        HookTestSupport.eq(0, preFail.scheduleCalls, "no restart on validate failure");
        HookTestSupport.eq(0, preFail.haltCalls, "no halt on validate failure");

        // Duplicate request rejected while swapping.
        RestoreSwap.swapping = true;
        try {
            FakeGateway dup = new FakeGateway();
            BackupResponse dupResp = BackupService.restore(dup, "S1", true);
            HookTestSupport.check(!dupResp.ok(), "rejected while swapping");
            HookTestSupport.eq("restore-in-progress", dupResp.code(), "duplicate code");
            HookTestSupport.eq(0, dup.haltCalls, "no halt for duplicate");
        } finally {
            RestoreSwap.swapping = false;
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

    private static void testRestoreHoldFaultIsolation() throws Exception {
        RestoreHold.close();
        try {
            FakeHoldTarget badBeat = new FakeHoldTarget("bad-beat");
            badBeat.throwOnBeat = true;
            FakeHoldTarget goodBeat = new FakeHoldTarget("good-beat");
            HookTestSupport.check(
                    RestoreHold.holdTargets(List.of(badBeat, goodBeat), "S1", 25L, 200L),
                    "holdTargets started");
            long deadline = System.currentTimeMillis() + 1_000L;
            while (goodBeat.beats.get() < 3 && System.currentTimeMillis() < deadline) {
                Thread.sleep(15L);
            }
            HookTestSupport.check(goodBeat.beats.get() >= 3,
                    "scheduler kept beating good target after bad target threw");
            HookTestSupport.eq(1, badBeat.disconnects.get(), "bad beat target disconnected");
            HookTestSupport.eq(0, goodBeat.disconnects.get(), "good beat target still held");
            RestoreHold.close();

            // Ready fault isolation.
            FakeHoldTarget badReady = new FakeHoldTarget("bad-ready");
            badReady.throwOnReady = true;
            FakeHoldTarget goodReady = new FakeHoldTarget("good-ready");
            HookTestSupport.check(
                    RestoreHold.holdTargets(List.of(badReady, goodReady), "S2", 200L, 120L),
                    "holdTargets for ready started");
            RestoreHold.ready();
            HookTestSupport.eq(1, badReady.disconnects.get(), "bad ready target disconnected");
            HookTestSupport.eq(1, goodReady.readies.get(), "good ready target notified");
            RestoreHold.close();
        } finally {
            RestoreHold.close();
        }
    }

    private static void testRestoreHoldSessionDelayedClose() throws Exception {
        RestoreHold.close();
        try {
            FakeHoldTarget round1 = new FakeHoldTarget("r1");
            HookTestSupport.check(
                    RestoreHold.holdTargets(List.of(round1), "S1", 200L, 120L),
                    "round 1 hold started");
            RestoreHold.ready();

            // Start round 2 immediately while round 1's delayed close thread is sleeping.
            FakeHoldTarget round2 = new FakeHoldTarget("r2");
            HookTestSupport.check(
                    RestoreHold.holdTargets(List.of(round2), "S2", 200L, 500L),
                    "round 2 hold started");
            Thread.sleep(260L);
            HookTestSupport.eq(1, round1.disconnects.get(), "round 1 target closed");
            HookTestSupport.eq(0, round2.disconnects.get(),
                    "round 1 delayed close must not close round 2 target");
            HookTestSupport.check(RestoreHold.holding(), "round 2 remains active");
        } finally {
            RestoreHold.close();
        }
    }

    private static void testWorldLockWait(Path gameDir) throws Exception {
        Path world = HookTestSupport.world(gameDir, "LockWaitWorld");
        Path lockFile = world.resolve("session.lock");
        try (FileChannel ch = FileChannel.open(lockFile,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock lock = ch.tryLock()) {
            HookTestSupport.check(lock != null, "acquired test session lock");
            HookTestSupport.check(!RestoreSwap.waitForWorldLockRelease(world, 120L),
                    "wait must report busy while lock is held");
        }
        HookTestSupport.check(RestoreSwap.waitForWorldLockRelease(world, 500L),
                "wait must succeed once lock is released");
    }

    private static final class FakePlayer {
        final String name;
        final boolean connected;
        final boolean supported;
        RuntimeException throwOnSignal;
        String disconnectKey = "";
        String disconnectFallback = "";

        FakePlayer(String name, boolean connected, boolean supported) {
            this.name = name;
            this.connected = connected;
            this.supported = supported;
        }
    }

    private static final class FakeGateway implements BackupService.RestoreGateway<FakePlayer> {
        final List<FakePlayer> online = new ArrayList<>();
        final List<String> signaled = new ArrayList<>();
        final List<String> held = new ArrayList<>();
        final List<String> disconnected = new ArrayList<>();
        boolean restoreActive;
        IOException failValidate;
        RuntimeException throwOnSchedule;
        RuntimeException throwOnHold;
        int saveCalls;
        int prepareCalls;
        int scheduleCalls;
        int holdCalls;
        int closeHoldCalls;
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
        public boolean hasRestarter() {
            return true;
        }

        @Override
        public String preflightInProcessReason() {
            return null;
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
        public boolean isConnected(FakePlayer player) {
            return player.connected;
        }

        @Override
        public boolean supportsHold(FakePlayer player) {
            return player.supported;
        }

        @Override
        public boolean sendSignal(FakePlayer player, String slot) {
            if (player.throwOnSignal != null) {
                throw player.throwOnSignal;
            }
            signaled.add(player.name);
            return true;
        }

        @Override
        public void disconnect(FakePlayer player, Component reason) {
            if (reason.getContents() instanceof TranslatableContents tc) {
                player.disconnectKey = tc.getKey();
                player.disconnectFallback = tc.getFallback() == null ? "" : tc.getFallback();
            }
            disconnected.add(player.name);
        }

        @Override
        public boolean scheduleRestart() {
            scheduleCalls++;
            if (throwOnSchedule != null) {
                throw throwOnSchedule;
            }
            return true;
        }

        @Override
        public boolean hold(List<FakePlayer> players, String slot) {
            holdCalls++;
            if (throwOnHold != null) {
                throw throwOnHold;
            }
            for (FakePlayer player : players) {
                held.add(player.name);
            }
            return true;
        }

        @Override
        public void closeHold() {
            closeHoldCalls++;
        }

        @Override
        public void haltServer() {
            haltCalls++;
        }
    }

    static final class FakeHoldTarget implements RestoreHold.HoldTarget {
        final String name;
        final AtomicBoolean connected = new AtomicBoolean(true);
        final AtomicInteger beats = new AtomicInteger();
        final AtomicInteger readies = new AtomicInteger();
        final AtomicInteger disconnects = new AtomicInteger();
        final CopyOnWriteArrayList<String> events = new CopyOnWriteArrayList<>();
        boolean throwOnBeat;
        boolean throwOnReady;

        FakeHoldTarget(String name) {
            this.name = name;
        }

        @Override
        public String label() {
            return name;
        }

        @Override
        public boolean isConnected() {
            return connected.get();
        }

        @Override
        public void takeOver() {
            events.add("takeOver");
        }

        @Override
        public void sendHeartbeat() {
            if (throwOnBeat) {
                throw new RuntimeException("heartbeat boom");
            }
            beats.incrementAndGet();
        }

        @Override
        public void sendReady(String slot) {
            if (throwOnReady) {
                throw new RuntimeException("ready boom");
            }
            readies.incrementAndGet();
        }

        @Override
        public void disconnect(Component reason) {
            connected.set(false);
            disconnects.incrementAndGet();
        }
    }
}
