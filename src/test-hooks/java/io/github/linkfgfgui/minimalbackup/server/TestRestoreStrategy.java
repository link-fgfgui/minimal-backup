package io.github.linkfgfgui.minimalbackup.server;

import io.github.linkfgfgui.minimalbackup.config.ConfigHolder;
import io.github.linkfgfgui.minimalbackup.config.RestartMode;
import io.github.linkfgfgui.minimalbackup.engine.Snapshot;
import io.github.linkfgfgui.minimalbackup.ui.BackupResponse;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;

/**
 * P2 tests: {@code restore.restartMode} ({@code AUTO}, {@code IN_PROCESS}, {@code EXTERNAL}),
 * preview/confirm re-check on strategy change, external-mode handoff semantics, and single-player
 * isolation from server restart policy.
 */
public final class TestRestoreStrategy {
    private TestRestoreStrategy() {
    }

    public static void run() {
        try {
            testAutoHealthy();
            testAutoDegradedFallback();
            testInProcessRefusedWhenUnsafe();
            testExternalMode();
            testMissingConfirmation();
            testStrategyChangeForcesReconfirm();
            testSingleplayerIgnoresRestartMode();
        } finally {
            ConfigHolder.values().set("restore.restartMode", RestartMode.AUTO);
            BackupService.clearPendingConfirmsForTest();
        }
    }

    private static void testAutoHealthy() {
        ConfigHolder.values().set("restore.restartMode", RestartMode.AUTO);
        BackupService.clearPendingConfirmsForTest();
        StrategyGateway gw = new StrategyGateway(false, null);
        gw.players.add(new TestPlayer("modded", true));
        gw.players.add(new TestPlayer("vanilla", false));

        BackupResponse preview = BackupService.restore(gw, "S1", false, "", "op-1");
        HookTestSupport.check(preview.ok(), "AUTO healthy preview ok");
        HookTestSupport.contains(preview.code(), "preview|IN_PROCESS|", "AUTO selects IN_PROCESS");
        HookTestSupport.eq(0, gw.haltCalls, "preview does not halt");

        BackupResponse exec = BackupService.restore(gw, "S1", true, "", "op-1");
        HookTestSupport.check(exec.ok(), "AUTO healthy confirm ok");
        HookTestSupport.eq(List.of("modded"), gw.signaled, "capable gets signal");
        HookTestSupport.eq(List.of("modded"), gw.held, "capable held");
        HookTestSupport.eq(List.of("vanilla"), gw.disconnected, "vanilla disconnected");
        HookTestSupport.eq(2, gw.preflightCalls, "preflight once each for preview and confirmation");
        HookTestSupport.eq(1, gw.scheduleCalls, "in-process restart scheduled");
        HookTestSupport.eq(1, gw.holdCalls, "hold called");
        HookTestSupport.eq(1, gw.haltCalls, "halt called once");
    }

    private static void testAutoDegradedFallback() {
        ConfigHolder.values().set("restore.restartMode", RestartMode.AUTO);
        BackupService.clearPendingConfirmsForTest();
        StrategyGateway gw = new StrategyGateway(false, "invalid effective server port: 0");
        gw.players.add(new TestPlayer("modded", true));
        gw.players.add(new TestPlayer("vanilla", false));

        // Skipping preview with confirm=true must warn and stop before flushing/arming.
        BackupResponse direct = BackupService.restore(gw, "S1", true, "", "op-2");
        HookTestSupport.check(!direct.ok(), "direct confirm requires acknowledgement on fallback");
        HookTestSupport.eq("confirm-required", direct.code(), "confirm-required code");
        HookTestSupport.eq(0, gw.saveCalls, "no flush before fallback confirm");
        HookTestSupport.eq(0, gw.haltCalls, "no halt before fallback confirm");

        // Explicit preview reports EXTERNAL + reason.
        BackupResponse preview = BackupService.restore(gw, "S1", false, "", "op-2");
        HookTestSupport.check(preview.ok(), "degraded preview ok");
        HookTestSupport.contains(preview.code(), "preview|EXTERNAL|", "AUTO degrades to EXTERNAL");
        HookTestSupport.contains(preview.message(), "invalid effective server port: 0",
                "fallback reason shown");

        // Confirming after preview runs EXTERNAL stop cleanly.
        BackupResponse exec = BackupService.restore(gw, "S1", true, "", "op-2");
        HookTestSupport.check(exec.ok(), "fallback confirm ok");
        HookTestSupport.eq(0, gw.scheduleCalls, "no in-process restart on fallback");
        HookTestSupport.eq(0, gw.holdCalls, "no cross-process hold on fallback");
        HookTestSupport.eq(List.of("modded"), gw.signaled, "capable gets signal before disconnect");
        HookTestSupport.eq(List.of("modded", "vanilla"), gw.disconnected,
                "all players disconnected on external stop");
        HookTestSupport.eq(1, gw.haltCalls, "halt called once");
    }

    private static void testInProcessRefusedWhenUnsafe() {
        ConfigHolder.values().set("restore.restartMode", RestartMode.IN_PROCESS);
        BackupService.clearPendingConfirmsForTest();
        StrategyGateway gw = new StrategyGateway(false, "world path mismatch");

        BackupResponse preview = BackupService.restore(gw, "S1", false, "", "op-3");
        HookTestSupport.check(!preview.ok(), "IN_PROCESS preview rejected when unsafe");
        HookTestSupport.eq("in-process-unavailable", preview.code(), "rejection code");

        BackupResponse confirm = BackupService.restore(gw, "S1", true, "", "op-3");
        HookTestSupport.check(!confirm.ok(), "IN_PROCESS confirm rejected when unsafe");
        HookTestSupport.eq("in-process-unavailable", confirm.code(), "rejection code");
        HookTestSupport.eq(0, gw.saveCalls, "no flush when refused");
        HookTestSupport.eq(0, gw.prepareCalls, "no arm when refused");
        HookTestSupport.eq(0, gw.haltCalls, "no halt when refused");
    }

    private static void testExternalMode() {
        ConfigHolder.values().set("restore.restartMode", RestartMode.EXTERNAL);
        BackupService.clearPendingConfirmsForTest();
        StrategyGateway gw = new StrategyGateway(false, "ignored in EXTERNAL");
        TestPlayer modded = new TestPlayer("modded", true);
        TestPlayer vanilla = new TestPlayer("vanilla", false);
        gw.players.add(modded);
        gw.players.add(vanilla);

        BackupResponse preview = BackupService.restore(gw, "S1", false, "", "op-4");
        HookTestSupport.check(preview.ok(), "EXTERNAL preview ok");
        HookTestSupport.contains(preview.code(), "preview|EXTERNAL|", "EXTERNAL code");
        HookTestSupport.contains(preview.message(), "supervisor", "mentions external supervisor");

        BackupResponse exec = BackupService.restore(gw, "S1", true, "", "op-4");
        HookTestSupport.check(exec.ok(), "EXTERNAL confirm ok");
        HookTestSupport.contains(exec.message(), "external restart",
                "armed message explains external restart");
        HookTestSupport.contains(exec.message(), "supervisor",
                "armed message notes external supervisor dependency");
        HookTestSupport.eq(0, gw.preflightCalls, "EXTERNAL skips restart capture");
        HookTestSupport.eq(0, gw.scheduleCalls, "no restarter scheduled");
        HookTestSupport.eq(0, gw.holdCalls, "no hold in EXTERNAL");
        HookTestSupport.eq(List.of("modded"), gw.signaled, "modded gets signal");
        HookTestSupport.eq(List.of("modded", "vanilla"), gw.disconnected,
                "everyone disconnected");
        HookTestSupport.eq(RestoreHandoff.RECONNECT_KEY, vanilla.disconnectKey,
                "fallback component key set");
        HookTestSupport.eq(1, gw.haltCalls, "halt called once");
    }

    private static void testMissingConfirmation() {
        StrategyGateway gw = new StrategyGateway(false, null);
        ConfigHolder.values().set("restore.restartMode", RestartMode.IN_PROCESS);
        BackupService.restore(gw, "S1", false, "", "operator");
        BackupService.clearPendingConfirmsForTest();
        ConfigHolder.values().set("restore.restartMode", RestartMode.EXTERNAL);
        BackupResponse missing = BackupService.restore(gw, "S1", true, "", "operator");
        HookTestSupport.eq("confirm-required", missing.code(), "missing preview after mode change");
        BackupService.restore(gw, "S2", false, "", "operator");
        BackupResponse wrongSlot = BackupService.restore(gw, "S1", true, "", "operator");
        HookTestSupport.eq("confirm-required", wrongSlot.code(), "another slot cannot authorize S1");
        HookTestSupport.eq(0, gw.saveCalls, "missing confirmation never flushes");
        HookTestSupport.eq(0, gw.haltCalls, "missing confirmation never halts");
        BackupResponse fresh = BackupService.restore(gw, "S1", true, "", "operator");
        HookTestSupport.eq("armed|EXTERNAL", fresh.code(), "fresh confirmation executes once");
        HookTestSupport.eq(1, gw.haltCalls, "only confirmed request halts");
    }

    private static void testStrategyChangeForcesReconfirm() {
        // Command path (actor-tracked pending confirmation).
        ConfigHolder.values().set("restore.restartMode", RestartMode.AUTO);
        BackupService.clearPendingConfirmsForTest();
        StrategyGateway gw = new StrategyGateway(false, null);

        BackupResponse preview = BackupService.restore(gw, "S1", false, "", "op-5");
        HookTestSupport.contains(preview.code(), "preview|IN_PROCESS|", "initial preview IN_PROCESS");
        String guiToken = preview.code().split("\\|", 4)[2];

        // Change policy between preview and confirm.
        ConfigHolder.values().set("restore.restartMode", RestartMode.EXTERNAL);
        BackupResponse cmdStale = BackupService.restore(gw, "S1", true, "", "op-5");
        HookTestSupport.check(!cmdStale.ok(), "command confirm rejected after mode change");
        HookTestSupport.contains(cmdStale.code(), "plan-changed|EXTERNAL|", "changed code");
        HookTestSupport.eq(0, gw.haltCalls, "no halt on strategy change");

        // GUI path (explicit expectedPlanToken).
        BackupResponse guiStale = BackupService.restore(gw, "S1", true, guiToken, "gui-5");
        HookTestSupport.check(!guiStale.ok(), "GUI confirm rejected on stale token");
        HookTestSupport.contains(guiStale.code(), "plan-changed|EXTERNAL|", "changed code for GUI");
        String freshToken = guiStale.code().split("\\|", 4)[2];
        HookTestSupport.eq(0, gw.haltCalls, "no halt on stale GUI token");

        // Re-confirming with the updated token succeeds.
        BackupResponse guiFresh = BackupService.restore(gw, "S1", true, freshToken, "gui-5");
        HookTestSupport.check(guiFresh.ok(), "re-confirm with fresh token succeeds");
        HookTestSupport.eq(1, gw.haltCalls, "halted once after re-confirm");
    }

    private static void testSingleplayerIgnoresRestartMode() {
        for (RestartMode mode : RestartMode.values()) {
            ConfigHolder.values().set("restore.restartMode", mode);
            BackupService.clearPendingConfirmsForTest();
            StrategyGateway gw = new StrategyGateway(true, "unused on singleplayer");
            gw.players.add(new TestPlayer("host", true));
            gw.players.add(new TestPlayer("guest", false));

            BackupResponse preview = BackupService.restore(gw, "S1", false, "", "sp");
            HookTestSupport.contains(preview.code(), "preview|LOCAL_RELOAD|",
                    "singleplayer ignores " + mode);
            BackupResponse exec = BackupService.restore(gw, "S1", true, "", "sp");
            HookTestSupport.check(exec.ok(), "singleplayer executes under " + mode);
            HookTestSupport.eq(List.of("host"), gw.held, "only host held");
            HookTestSupport.eq(List.of("guest"), gw.disconnected, "guest disconnected");
            HookTestSupport.eq(0, gw.scheduleCalls, "no dedicated restarter on singleplayer");
            HookTestSupport.eq(1, gw.haltCalls, "halt called once");
        }
    }

    private static final class TestPlayer {
        final String name;
        final boolean supported;
        String disconnectKey = "";

        TestPlayer(String name, boolean supported) {
            this.name = name;
            this.supported = supported;
        }
    }

    private static final class StrategyGateway implements BackupService.RestoreGateway<TestPlayer> {
        final boolean singleplayer;
        final String preflightReason;
        final List<TestPlayer> players = new ArrayList<>();
        final List<String> signaled = new ArrayList<>();
        final List<String> held = new ArrayList<>();
        final List<String> disconnected = new ArrayList<>();
        int preflightCalls;
        int saveCalls;
        int prepareCalls;
        int scheduleCalls;
        int holdCalls;
        int haltCalls;

        StrategyGateway(boolean singleplayer, String preflightReason) {
            this.singleplayer = singleplayer;
            this.preflightReason = preflightReason;
        }

        @Override
        public boolean isSingleplayer() {
            return singleplayer;
        }

        @Override
        public boolean isSingleplayerOwner(TestPlayer player) {
            return singleplayer && "host".equals(player.name);
        }

        @Override
        public boolean hasRestarter() {
            return true;
        }

        @Override
        public String preflightInProcessReason() {
            preflightCalls++;
            return preflightReason;
        }

        @Override
        public boolean isRestoreActive() {
            return false;
        }

        @Override
        public void validateBeforeFlush(String slot) {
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
        public List<TestPlayer> players() {
            return players;
        }

        @Override
        public boolean isConnected(TestPlayer player) {
            return true;
        }

        @Override
        public boolean supportsHold(TestPlayer player) {
            return player.supported;
        }

        @Override
        public boolean sendSignal(TestPlayer player, String slot) {
            signaled.add(player.name);
            return true;
        }

        @Override
        public void disconnect(TestPlayer player, Component reason) {
            if (reason.getContents() instanceof TranslatableContents tc) {
                player.disconnectKey = tc.getKey();
            }
            disconnected.add(player.name);
        }

        @Override
        public boolean scheduleRestart() {
            scheduleCalls++;
            return true;
        }

        @Override
        public boolean hold(List<TestPlayer> targets, String slot) {
            holdCalls++;
            for (TestPlayer p : targets) {
                held.add(p.name);
            }
            return true;
        }

        @Override
        public void closeHold() {
        }

        @Override
        public void haltServer() {
            haltCalls++;
        }
    }
}
