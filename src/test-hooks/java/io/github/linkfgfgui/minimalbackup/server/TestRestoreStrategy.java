package io.github.linkfgfgui.minimalbackup.server;

import io.github.linkfgfgui.minimalbackup.engine.ExtraFileStore;
import io.github.linkfgfgui.minimalbackup.engine.Snapshot;
import io.github.linkfgfgui.minimalbackup.ui.BackupResponse;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;

/**
 * Restore flow tests: dedicated servers strictly use external restart (clean shutdown +
 * {@code restore.marker}), singleplayer/LAN uses local reload (host reloads locally while LAN
 * guests disconnect cleanly), and extra-file impact previews enforce fingerprint confirmation.
 */
public final class TestRestoreStrategy {
    private TestRestoreStrategy() {
    }

    public static void run() {
        try {
            testDedicatedExternalRestart();
            testSingleplayerAndLanLocalReload();
            testExtraFileImpactRequiresPreview();
            testGuiStaleTokenRejected();
        } finally {
            BackupService.clearPendingConfirmsForTest();
        }
    }

    private static void testDedicatedExternalRestart() {
        BackupService.clearPendingConfirmsForTest();
        StrategyGateway gw = new StrategyGateway(false);
        TestPlayer modded = new TestPlayer("modded");
        TestPlayer vanilla = new TestPlayer("vanilla");
        gw.players.add(modded);
        gw.players.add(vanilla);

        BackupResponse preview = BackupService.restore(gw, "S1", false, "", "op-1");
        HookTestSupport.check(preview.ok(), "dedicated preview ok");
        HookTestSupport.contains(preview.code(), "preview|EXTERNAL|", "dedicated selects EXTERNAL");
        HookTestSupport.contains(preview.message(), "external restart",
                "preview explains external restart");
        HookTestSupport.eq(0, gw.haltCalls, "preview does not halt");

        BackupResponse exec = BackupService.restore(gw, "S1", true, "", "op-1");
        HookTestSupport.check(exec.ok(), "dedicated confirm ok");
        HookTestSupport.eq("armed|EXTERNAL", exec.code(), "armed EXTERNAL code");
        HookTestSupport.contains(exec.message(), "stopping cleanly",
                "armed message explains clean shutdown");
        HookTestSupport.eq(List.of("modded", "vanilla"), gw.disconnected,
                "all players disconnected");
        HookTestSupport.eq(RestoreHandoff.RECONNECT_KEY, vanilla.disconnectKey,
                "fallback component key set for vanilla clients");
        HookTestSupport.contains(vanilla.disconnectFallback, "Minimal Backup:",
                "readable English fallback set");
        HookTestSupport.eq(0, gw.localReloadCalls, "no local reload on dedicated");
        HookTestSupport.eq(1, gw.haltCalls, "halt called once");
    }

    private static void testSingleplayerAndLanLocalReload() {
        BackupService.clearPendingConfirmsForTest();
        StrategyGateway gw = new StrategyGateway(true);
        TestPlayer host = new TestPlayer("host");
        TestPlayer guest = new TestPlayer("guest");
        gw.players.add(host);
        gw.players.add(guest);

        BackupResponse preview = BackupService.restore(gw, "S1", false, "", "sp");
        HookTestSupport.check(preview.ok(), "singleplayer preview ok");
        HookTestSupport.contains(preview.code(), "preview|LOCAL_RELOAD|",
                "singleplayer selects LOCAL_RELOAD");
        HookTestSupport.eq(0, gw.haltCalls, "preview does not halt");

        BackupResponse exec = BackupService.restore(gw, "S1", true, "", "sp");
        HookTestSupport.check(exec.ok(), "singleplayer confirm ok");
        HookTestSupport.eq("armed|LOCAL_RELOAD", exec.code(), "armed LOCAL_RELOAD code");
        HookTestSupport.eq(1, gw.localReloadCalls, "local reload armed once");
        HookTestSupport.eq(List.of("host", "guest"), gw.disconnected,
                "host and guest disconnected cleanly");
        HookTestSupport.eq(RestoreHandoff.LOCAL_RELOAD_KEY, host.disconnectKey,
                "host receives local reload message");
        HookTestSupport.eq(RestoreHandoff.RECONNECT_KEY, guest.disconnectKey,
                "LAN guest receives reconnect message");
        HookTestSupport.eq(1, gw.haltCalls, "halt called once");
    }

    private static void testExtraFileImpactRequiresPreview() {
        BackupService.clearPendingConfirmsForTest();
        StrategyGateway gw = new StrategyGateway(true);
        ExtraFileStore.RestorePreview first = filePreview(1, "scope-a");
        ExtraFileStore.RestorePreview changed = filePreview(2, "scope-b");
        gw.extraPreviews.add(first); // direct confirm
        gw.extraPreviews.add(first); // explicit preview
        gw.extraPreviews.add(first); // confirm preflight
        gw.extraPreviews.add(changed); // post-save recheck

        BackupResponse direct = BackupService.restore(gw, "S1", true, "", "file-risk");
        HookTestSupport.eq("confirm-required", direct.code(), "file deletion requires preview");
        HookTestSupport.eq(0, gw.saveCalls, "direct file-risk confirm does not flush");

        BackupResponse preview = BackupService.restore(gw, "S1", false, "", "file-risk");
        HookTestSupport.check(preview.ok(), "file-impact preview succeeds");
        HookTestSupport.contains(preview.message(), "delete=1", "deletion count displayed");
        BackupResponse changedPlan = BackupService.restore(gw, "S1", true, "", "file-risk");
        HookTestSupport.contains(changedPlan.code(), "plan-changed|LOCAL_RELOAD|",
                "deletion set changes after save require a new preview");
        HookTestSupport.eq(0, gw.haltCalls, "changed file plan does not halt old server");
        HookTestSupport.eq(0, gw.prepareCalls, "changed file plan does not arm restore");

        gw.extraPreviews.add(changed); // new explicit preview
        gw.extraPreviews.add(changed); // confirmation preflight
        gw.extraPreviews.add(changed); // post-save recheck
        BackupResponse fresh = BackupService.restore(gw, "S1", false, "", "file-risk");
        HookTestSupport.contains(fresh.message(), "delete=2", "fresh preview displays expanded set");
        BackupResponse exec = BackupService.restore(gw, "S1", true, "", "file-risk");
        HookTestSupport.check(exec.ok(), "fresh file-impact preview authorizes restore");
        HookTestSupport.eq(1, gw.haltCalls, "confirmed file plan halts once");
        BackupService.clearPendingConfirmsForTest();
    }

    private static void testGuiStaleTokenRejected() {
        BackupService.clearPendingConfirmsForTest();
        StrategyGateway gw = new StrategyGateway(false);
        gw.extraPreviews.add(filePreview(1, "scope-old"));
        gw.extraPreviews.add(filePreview(2, "scope-new"));
        gw.extraPreviews.add(filePreview(2, "scope-new"));
        gw.extraPreviews.add(filePreview(2, "scope-new"));

        BackupResponse preview = BackupService.restore(gw, "S1", false, "", "gui-1");
        String oldToken = preview.code().split("\\|", 3)[2];

        BackupResponse stale = BackupService.restore(gw, "S1", true, oldToken, "gui-1");
        HookTestSupport.check(!stale.ok(), "stale GUI token rejected");
        HookTestSupport.contains(stale.code(), "plan-changed|EXTERNAL|", "plan-changed code");
        String freshToken = stale.code().split("\\|", 3)[2];
        HookTestSupport.eq(0, gw.haltCalls, "no halt on stale GUI token");

        BackupResponse ok = BackupService.restore(gw, "S1", true, freshToken, "gui-1");
        HookTestSupport.check(ok.ok(), "fresh GUI token executes");
        HookTestSupport.eq(1, gw.haltCalls, "halted once after re-confirm");
    }

    private static ExtraFileStore.RestorePreview filePreview(int deletes, String fingerprint) {
        return new ExtraFileStore.RestorePreview(ExtraFileStore.Coverage.FULL, 1, 1, deletes, 0,
                0, List.of("stats/new.json"), false, fingerprint);
    }

    private static final class TestPlayer {
        final String name;
        String disconnectKey = "";
        String disconnectFallback = "";

        TestPlayer(String name) {
            this.name = name;
        }
    }

    private static final class StrategyGateway implements BackupService.RestoreGateway<TestPlayer> {
        final boolean singleplayer;
        final List<TestPlayer> players = new ArrayList<>();
        final List<String> disconnected = new ArrayList<>();
        final List<ExtraFileStore.RestorePreview> extraPreviews = new ArrayList<>();
        int extraPreviewIndex;
        int saveCalls;
        int prepareCalls;
        int localReloadCalls;
        int haltCalls;

        StrategyGateway(boolean singleplayer) {
            this.singleplayer = singleplayer;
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
        public boolean isRestoreActive() {
            return false;
        }

        @Override
        public void validateBeforeFlush(String slot) {
        }

        @Override
        public ExtraFileStore.RestorePreview extraFilePreview(String slot) {
            int selected = Math.min(extraPreviewIndex, extraPreviews.size() - 1);
            extraPreviewIndex++;
            return extraPreviews.isEmpty()
                    ? new ExtraFileStore.RestorePreview(ExtraFileStore.Coverage.OFF, 0, 0, 0, 0,
                            0, List.of(), false, "off")
                    : extraPreviews.get(selected);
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
        public void notifyLocalReload(String slot) {
            localReloadCalls++;
        }

        @Override
        public void disconnect(TestPlayer player, Component reason) {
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
