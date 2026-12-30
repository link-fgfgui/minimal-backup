package io.github.linkfgfgui.minimalbackup.engine;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** P0 range validation and recursive scanner checks. */
final class TestExtraFilePolicy {
    private TestExtraFilePolicy() {
    }

    static void run() throws Exception {
        ExtraFilePolicy policy = ExtraFilePolicy.compile(List.of(".JSON", "snbt", "json"),
                List.of("datapacks/**", "serverconfig/**", "generated/**", "**/cache/**"));
        TestSupport.eq(List.of("json", "snbt"), policy.extensions(), "extensions normalized");
        TestSupport.check(policy.includes("root.json"), "root JSON included");
        TestSupport.check(policy.includes("stats/player/data.JSON"), "recursive uppercase JSON included");
        TestSupport.check(policy.includes("ftbquests/team.snbt"), "SNBT included");
        TestSupport.check(!policy.includes("stats/player/data.json.tmp"), "last extension only");
        TestSupport.check(!policy.includes("serverconfig/mod.json"), "serverconfig excluded");
        TestSupport.check(!policy.includes("datapacks/a/data.json"), "datapacks excluded");
        TestSupport.check(policy.excludesDirectory("generated"), "root excluded directory pruned");
        TestSupport.check(policy.excludesDirectory("mods/cache"), "recursive cache directory pruned");
        TestSupport.check(!policy.excludesDirectory("stats"), "ordinary directory not pruned");

        expectInvalid(List.of(""), List.of(), "empty extension rejected");
        expectInvalid(List.of("json"), List.of("/absolute/**"), "absolute exclude rejected");
        expectInvalid(List.of("json"), List.of("a/../b"), "parent segment rejected");
        expectInvalid(List.of("json"), List.of("a\\b/**"), "backslash rejected");
        expectInvalid(List.of("json"), List.of("foo**bar"), "embedded double star rejected");
        expectInvalid(List.of("dat"), List.of(), "protected NBT extension rejected");

        Path temp = TestSupport.tempDir("extra-policy");
        try {
            Path world = temp.resolve("world");
            TestSupport.write(world.resolve("root.json"), TestSupport.text("{}"));
            TestSupport.write(world.resolve("stats/player.json"), TestSupport.text("{}"));
            TestSupport.write(world.resolve("ftbquests/team.snbt"), TestSupport.text("{}"));
            TestSupport.write(world.resolve("serverconfig/mod.json"), TestSupport.text("{}"));
            TestSupport.write(world.resolve("nested/cache/hidden.json"), TestSupport.text("{}"));
            Path outside = temp.resolve("outside.json");
            TestSupport.write(outside, TestSupport.text("outside"));
            try {
                Files.createSymbolicLink(world.resolve("linked.json"), outside);
            } catch (UnsupportedOperationException | java.io.IOException | SecurityException ignored) {
                // The platform may not allow symlink creation; policy behavior is tested above.
            }
            ExtraFileScanner.Report report = ExtraFileScanner.scan(world, policy);
            TestSupport.eq(3, report.entries().size(), "recursive scanner captures supported files");
            TestSupport.eq(2L, report.excludedDirectories(), "excluded directories pruned");
            TestSupport.check(report.entries().stream().noneMatch(entry -> entry.path().equals("linked.json")),
                    "symlink target is not captured");
            TestSupport.check(report.entries().get(0).path().equals("ftbquests/team.snbt"),
                    "scan order is deterministic");
        } finally {
            TestSupport.deleteTree(temp);
        }
    }

    private static void expectInvalid(List<String> extensions, List<String> excludes, String message) {
        try {
            ExtraFilePolicy.compile(extensions, excludes);
            throw new AssertionError(message);
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }
}
