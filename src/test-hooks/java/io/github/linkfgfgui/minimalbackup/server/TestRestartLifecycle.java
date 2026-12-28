package io.github.linkfgfgui.minimalbackup.server;

public final class TestRestartLifecycle {
    private TestRestartLifecycle() {
    }

    public static void run() {
        var held = new TestRestoreTransaction.FakeHoldTarget("held");
        HookTestSupport.check(RestoreHold.holdTargets(java.util.List.of(held), "S1", 5000, 0),
                "held for replacement");
        // 未就绪即退出：清理 swapping
        RestoreSwap.swapping = true;
        ServerRestartCoordinator.Startup notStarted = ServerRestartCoordinator.beginStartup();
        ServerRestartCoordinator.finishStartup(notStarted, "minecraft:overworld");
        HookTestSupport.check(!RestoreSwap.swapping, "未就绪退出应清理 swapping");

        HookTestSupport.eq(1, held.disconnects.get(), "failed startup releases held client");
        HookTestSupport.check(!RestoreHold.holding(), "failed startup stops heartbeats");

        // 已 markStarted 的当前轮退出：swapping=false
        RestoreSwap.swapping = true;
        ServerRestartCoordinator.Startup started = ServerRestartCoordinator.beginStartup();
        ServerRestartCoordinator.markStarted();
        ServerRestartCoordinator.finishStartup(started, "minecraft:overworld");
        HookTestSupport.check(!RestoreSwap.swapping, "markStarted 后退出 swapping 应为 false");

        // 连续两轮启动：前一轮的 finish 不得清理下一轮
        RestoreSwap.swapping = true;
        ServerRestartCoordinator.Startup first = ServerRestartCoordinator.beginStartup();
        ServerRestartCoordinator.markStarted();
        RestoreSwap.swapping = true;
        ServerRestartCoordinator.Startup second = ServerRestartCoordinator.beginStartup();
        var next = new TestRestoreTransaction.FakeHoldTarget("next");
        HookTestSupport.check(RestoreHold.holdTargets(java.util.List.of(next), "S2", 5000, 0),
                "next hold established");
        ServerRestartCoordinator.finishStartup(first, "minecraft:overworld");
        HookTestSupport.check(RestoreSwap.swapping, "前一轮的 finish 不应清理下一轮");

        HookTestSupport.eq(0, next.disconnects.get(), "stale completion keeps next hold alive");

        // 过期重复 finish：不得清理新轮
        ServerRestartCoordinator.finishStartup(second, "minecraft:overworld");
        RestoreSwap.swapping = true;
        ServerRestartCoordinator.Startup newRound = ServerRestartCoordinator.beginStartup();
        ServerRestartCoordinator.finishStartup(second, "minecraft:overworld");
        HookTestSupport.check(RestoreSwap.swapping, "过期重复 finish 不应清理下一轮");
        ServerRestartCoordinator.markStarted();
        ServerRestartCoordinator.finishStartup(newRound, "minecraft:overworld");
    }
}
