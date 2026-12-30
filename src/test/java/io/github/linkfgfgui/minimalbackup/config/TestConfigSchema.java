package io.github.linkfgfgui.minimalbackup.config;

import io.github.linkfgfgui.minimalbackup.engine.EngineSettings;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

/**
 * ConfigParityTest: the shared schema is the single source of defaults, so every platform that
 * builds its spec from it is in parity by construction. This test guards the schema itself.
 */
public final class TestConfigSchema {
    private TestConfigSchema() {
    }

    public static void run() {
        Set<String> keys = new HashSet<>();
        for (ConfigSchema.Option option : ConfigSchema.options()) {
            check(keys.add(option.key()), "duplicate key " + option.key());
            check(!option.comment().isEmpty(), "missing comment for " + option.key());
            if (option.isNumeric()) {
                double value = ((Number) option.defaultValue()).doubleValue();
                check(value >= option.min() && value <= option.max(),
                        "default out of range for " + option.key());
                check(option.min() <= option.max(), "bad range for " + option.key());
            }
        }

        eq(18L, ConfigSchema.options(ConfigSchema.Side.SERVER).stream()
                .filter(option -> option.key().startsWith("backup.")).count(), "backup keys");
        eq(3L, ConfigSchema.options(ConfigSchema.Side.SERVER).stream()
                .filter(option -> option.key().startsWith("restore.")).count(), "restore keys");
        eq(1, ConfigSchema.options(ConfigSchema.Side.CLIENT).size(), "client keys");
        check(ConfigSchema.options(ConfigSchema.Side.CLIENT).stream()
                .allMatch(option -> option.key().startsWith("ui.")), "client file only holds ui keys");

        ConfigValues values = ConfigValues.defaults();
        EngineSettings defaults = values.engineSettings();
        eq(9, defaults.zstdLevel(), "default zstd level");
        eq(-1, values.integer("backup.keyframeInterval"), "keyframes disabled by default");
        check(values.bool("backup.captureOnRead"), "captureOnRead default");
        check(!values.bool("backup.copyJson"), "copyJson off by default");
        eq(java.util.List.of("json"), values.strings("backup.extraFileExtensions"),
                "default extra-file extensions");
        eq(java.util.List.of("datapacks/**", "serverconfig/**", "generated/**"),
                values.strings("backup.extraFileExcludes"), "default extra-file excludes");
        values.set("backup.extraFileExtensions", java.util.List.of(".JSON", "snbt", "json"));
        eq(java.util.List.of("json", "snbt"), values.extraFilePolicy().extensions(),
                "extension normalization and de-duplication");
        values.set("backup.extraFileExtensions", java.util.List.of("", "json"));
        eq(java.util.List.of("json", "snbt"), values.extraFilePolicy().extensions(),
                "invalid extension list preserves last valid policy");
        check(!values.bool("debug.logEveryCow"), "logEveryCow default");

        eq(22, values.set("backup.zstdLevel", 99), "clamp high");
        eq(1, values.set("backup.zstdLevel", -5), "clamp low");
        eq(1, values.set("backup.intervalMinutes", 0), "clamp interval to minimum");
        eq(0L, values.set("backup.retentionMaxBytes", -1L), "long clamp low");
        int keyframeMax = (int) ConfigSchema.find("backup.keyframeInterval").max();
        int keyframeAbove = keyframeMax == Integer.MAX_VALUE ? keyframeMax : keyframeMax + 1;
        eq(keyframeAbove, values.set("backup.keyframeInterval", keyframeAbove),
                "keyframe clamp high");
        eq(-1, values.set("backup.keyframeInterval", -5), "keyframe clamp low");

        values.set("backup.zstdLevel", 7);
        values.set("backup.zstdLong", true);
        EngineSettings changed = values.engineSettings();
        eq(7, changed.zstdLevel(), "engine level");
        check(changed.zstdLong(), "engine long mode");
        values.set("backup.zstdLevel", 3);
        values.set("backup.zstdLong", false);
        EngineSettings restored = values.engineSettings();
        eq(3, restored.zstdLevel(), "engine level restored");
        eq(-1, restored.keyframeInterval(), "engine keyframes disabled");

        // Legacy restore.restartMode key must be silently ignored.
        eq(null, values.set("restore.restartMode", "AUTO"), "legacy restartMode ignored");
        eq(null, values.set("restore.restartMode", "BOGUS"), "legacy restartMode bogus ignored");
        check(ConfigSchema.find("restore.restartMode") == null, "restartMode removed from schema");

        testMigrationAndRuleHandling();
    }

    private static void testMigrationAndRuleHandling() {
        // 1. Missing key -> stays false, not legacy migration.
        ConfigMigration.Inspection missing = ConfigMigration.inspectContent("[backup]\n\tenabled = true\n");
        eq(ConfigMigration.CopyJsonPresence.MISSING, missing.copyJson(), "missing copyJson");
        check(!missing.effectiveCopyJson(), "missing stays false");
        check(!missing.isLegacyCopyJsonTrue(), "missing is not legacy true");

        // 2. Explicit legacy copyJson = true without extraFileExtensions -> keeps JSON-only default.
        ConfigMigration.Inspection legacyTrue = ConfigMigration.inspectContent(
                "[backup]\n\tcopyJson = true # legacy user choice\n");
        eq(ConfigMigration.CopyJsonPresence.EXPLICIT_TRUE, legacyTrue.copyJson(), "legacy explicit true");
        check(legacyTrue.effectiveCopyJson(), "legacy true stays enabled");
        check(legacyTrue.isLegacyCopyJsonTrue(), "detected legacy copyJson=true");
        check(!legacyTrue.hasExtensions(), "no extraFileExtensions in legacy config");

        // 3. Explicit copyJson = false -> stays false.
        ConfigMigration.Inspection explicitFalse = ConfigMigration.inspectContent(
                "[backup]\n\tcopyJson = false\n");
        eq(ConfigMigration.CopyJsonPresence.EXPLICIT_FALSE, explicitFalse.copyJson(), "explicit false");
        check(!explicitFalse.effectiveCopyJson(), "explicit false stays false");
        check(!explicitFalse.isLegacyCopyJsonTrue(), "explicit false is not legacy true");

        // 4. Modern config with explicit extensions & multi-line excludes.
        ConfigMigration.Inspection modern = ConfigMigration.inspectContent(
                "[backup]\n"
                        + "\tcopyJson = true\n"
                        + "\textraFileExtensions = [\"json\", \"snbt\"]\n"
                        + "\textraFileExcludes = [\n"
                        + "\t\t\"datapacks/**\",\n"
                        + "\t\t\"serverconfig/**\",\n"
                        + "\t\t\"generated/**\"\n"
                        + "\t]\n");
        check(!modern.isLegacyCopyJsonTrue(), "modern config has extensions");
        eq(java.util.List.of("json", "snbt"), modern.rawExtensions(), "parsed extensions");
        eq(java.util.List.of("datapacks/**", "serverconfig/**", "generated/**"),
                modern.rawExcludes(), "parsed multiline excludes");

        // 5. Cold start with invalid rules disables extra-file capture safely without broadening scope.
        ConfigValues cold = ConfigValues.defaults();
        ConfigMigration.applyInspection(legacyTrue, cold);
        cold.set("backup.copyJson", true);
        cold.set("backup.extraFileExtensions", java.util.List.of("", "json"));
        cold.set("backup.extraFileExcludes", java.util.List.of("datapacks/**"));
        cold.markLoadedFromConfig();
        check(!cold.extraFileConfig().rulesValid(), "cold start invalid extensions disables rules");
        check(!cold.extraFileCaptureEnabled(), "cold start invalid rules stops extra-file capture");
        check(!cold.extraFileConfig().error().isEmpty(), "cold start reports error");

        // 6. Fixing rules on subsequent reload re-enables capture, and later invalid hot reload
        // retains the last valid policy.
        cold.set("backup.extraFileExtensions", java.util.List.of("json", "snbt"));
        cold.markLoadedFromConfig();
        check(cold.extraFileConfig().rulesValid(), "fixed rules valid");
        check(cold.extraFileCaptureEnabled(), "capture re-enabled after fix");
        eq(java.util.List.of("json", "snbt"), cold.extraFilePolicy().extensions(), "new valid policy");

        ConfigValues.ExtraFileConfig frozen = cold.extraFileConfig();
        cold.set("backup.extraFileExtensions", java.util.List.of("dat"));
        check(cold.extraFileConfig().rulesValid(), "hot reload rejection keeps valid state");
        check(cold.extraFileCaptureEnabled(), "hot reload rejection keeps capture active");
        eq(java.util.List.of("json", "snbt"), cold.extraFilePolicy().extensions(),
                "hot reload retains previous valid extensions");
        cold.set("backup.extraFileExcludes", java.util.List.of("../escape"));
        eq(java.util.List.of("datapacks/**"), cold.extraFilePolicy().excludes(),
                "hot reload retains previous valid excludes");

        // Frozen snapshot stays immutable even after valid mutation.
        cold.set("backup.extraFileExtensions", java.util.List.of("json"));
        eq(java.util.List.of("json", "snbt"), frozen.policy().extensions(),
                "frozen checkpoint snapshot is immutable");
        eq(java.util.List.of("json"), cold.extraFilePolicy().extensions(),
                "live policy updated independently");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void eq(Object expected, Object actual, String message) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(message + ": expected=" + expected + " actual=" + actual);
        }
    }
}
