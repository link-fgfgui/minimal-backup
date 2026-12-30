package io.github.linkfgfgui.minimalbackup.config;

import io.github.linkfgfgui.minimalbackup.engine.EngineSettings;
import io.github.linkfgfgui.minimalbackup.engine.ExtraFilePolicy;
import io.github.linkfgfgui.minimalbackup.engine.Log;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Validated configuration values shared by every platform.
 *
 * <p>Platform code reads its spec and calls {@link #set(String, Object)}; out-of-range numerics are
 * clamped with a warning, never an exception. Extra-file rules follow strict P0/P1 safety:
 * invalid rules on cold start disable extra-file capture safely without broadening scope, while
 * invalid rules on hot reload are rejected and preserve the last valid {@link ExtraFilePolicy}.
 */
public final class ConfigValues {
    /** Immutable checkpoint-frozen extra-file configuration snapshot. */
    public record ExtraFileConfig(boolean enabled, ExtraFilePolicy policy, boolean rulesValid,
                                  String error) {
        /** True only when backup.copyJson is enabled AND extra-file rules are valid. */
        public boolean captureActive() {
            return enabled && rulesValid && policy != null;
        }
    }

    // Config reloads may run on a loader thread while the server thread reads values.
    private final Map<String, Object> values = new ConcurrentHashMap<>();
    private volatile ExtraFileConfig extraFileConfig;
    private boolean hasValidLoadedPolicy;
    private boolean extensionsValid = true;
    private boolean excludesValid = true;
    private String extensionsError = "";
    private String excludesError = "";
    private volatile ConfigMigration.Inspection preBackfillInspection;

    public ConfigValues() {
        for (ConfigSchema.Option option : ConfigSchema.options()) {
            values.put(option.key(), option.defaultValue());
        }
        ExtraFilePolicy defaults = ExtraFilePolicy.compile(strings("backup.extraFileExtensions"),
                strings("backup.extraFileExcludes"));
        extraFileConfig = new ExtraFileConfig(bool("backup.copyJson"), defaults, true, "");
    }

    /** A fresh holder with all defaults. */
    public static ConfigValues defaults() {
        return new ConfigValues();
    }

    public boolean bool(String key) {
        Object value = values.get(key);
        return value instanceof Boolean flag ? flag : (Boolean) defaultFor(key);
    }

    public int integer(String key) {
        Object value = values.get(key);
        return value instanceof Number number ? number.intValue() : ((Number) defaultFor(key)).intValue();
    }

    public long longValue(String key) {
        Object value = values.get(key);
        return value instanceof Number number ? number.longValue() : ((Number) defaultFor(key)).longValue();
    }

    public List<String> strings(String key) {
        Object value = values.get(key);
        if (value instanceof List<?> list) {
            List<String> result = new ArrayList<>(list.size());
            for (Object item : list) {
                if (item instanceof String text) {
                    result.add(text);
                }
            }
            return Collections.unmodifiableList(result);
        }
        @SuppressWarnings("unchecked")
        List<String> fallback = (List<String>) defaultFor(key);
        return fallback;
    }

    public ExtraFilePolicy extraFilePolicy() {
        return extraFileConfig.policy();
    }

    /** Returns an atomic, immutable extra-file config snapshot for one checkpoint or restore. */
    public ExtraFileConfig extraFileConfig() {
        return extraFileConfig;
    }

    /** True when extra-file capture is enabled and backed by valid rules. */
    public boolean extraFileCaptureEnabled() {
        return extraFileConfig.captureActive();
    }

    public ConfigMigration.Inspection preBackfillInspection() {
        return preBackfillInspection;
    }

    synchronized void recordPreBackfillInspection(ConfigMigration.Inspection inspection) {
        this.preBackfillInspection = inspection;
    }

    /**
     * Marks that a platform config load has completed. If extra-file rules were valid during this
     * load, subsequent invalid reloads will preserve the last valid policy instead of disabling
     * capture.
     */
    public synchronized void markLoadedFromConfig() {
        if (extensionsValid && excludesValid) {
            hasValidLoadedPolicy = true;
        }
    }

    /**
     * Stores one value, clamping numerics and rejecting unknown keys.
     *
     * @return the value actually stored
     */
    public synchronized Object set(String key, Object rawValue) {
        if ("restore.restartMode".equals(key)) {
            // Silently ignore the removed legacy dedicated-server restart-mode option.
            return null;
        }
        ConfigSchema.Option option = ConfigSchema.find(key);
        if (option == null) {
            throw new IllegalArgumentException("unknown config key: " + key);
        }
        if (option.type() == ConfigSchema.Type.STRING_LIST) {
            return setExtraFileRule(option, rawValue);
        }
        Object stored = coerce(option, rawValue);
        values.put(key, stored);
        if ("backup.copyJson".equals(key)) {
            rebuildExtraFileConfig(extraFileConfig.policy());
        }
        return stored;
    }

    private Object setExtraFileRule(ConfigSchema.Option option, Object rawValue) {
        String key = option.key();
        boolean isExtensions = key.equals("backup.extraFileExtensions");
        try {
            List<String> candidate = castStrings(coerceStrings(option, rawValue));
            List<String> extensions = isExtensions ? candidate : strings("backup.extraFileExtensions");
            List<String> excludes = isExtensions ? strings("backup.extraFileExcludes") : candidate;
            ExtraFilePolicy validated = ExtraFilePolicy.compile(extensions, excludes);
            values.put(key, candidate);
            if (isExtensions) {
                extensionsValid = true;
                extensionsError = "";
            } else {
                excludesValid = true;
                excludesError = "";
            }
            rebuildExtraFileConfig(validated);
            return candidate;
        } catch (IllegalArgumentException e) {
            if (!hasValidLoadedPolicy) {
                if (isExtensions) {
                    extensionsValid = false;
                    extensionsError = e.getMessage();
                } else {
                    excludesValid = false;
                    excludesError = e.getMessage();
                }
                rebuildExtraFileConfig(extraFileConfig.policy());
                Log.LOGGER.error("config {} invalid on cold start; disabling extra-file capture: {}",
                        key, e.getMessage());
            } else {
                Log.LOGGER.error("config {} rejected; preserving previous extra-file policy: {}",
                        key, e.getMessage());
            }
            return values.get(key);
        }
    }

    private void rebuildExtraFileConfig(ExtraFilePolicy policy) {
        boolean valid = extensionsValid && excludesValid;
        String error = !extensionsError.isEmpty() ? extensionsError : excludesError;
        extraFileConfig = new ExtraFileConfig(bool("backup.copyJson"), policy, valid, error);
    }

    /** Builds the immutable settings object the engine takes as a parameter. */
    public EngineSettings engineSettings() {
        return new EngineSettings(integer("backup.zstdLevel"), bool("backup.zstdLong"),
                EngineSettings.MAX_ZSTD_LONG_WINDOW_LOG, integer("backup.keyframeInterval"),
                bool("backup.verifyAfterWrite"));
    }

    private static Object coerce(ConfigSchema.Option option, Object rawValue) {
        if (rawValue == null) {
            return option.defaultValue();
        }
        return switch (option.type()) {
            case BOOL -> rawValue instanceof Boolean ? rawValue : option.defaultValue();
            case INT -> {
                if (rawValue instanceof Number number) {
                    yield (int) clampNumber(option, number);
                }
                yield option.defaultValue();
            }
            case LONG -> {
                if (rawValue instanceof Number number) {
                    yield clampNumber(option, number);
                }
                yield option.defaultValue();
            }
            case STRING_LIST -> coerceStrings(option, rawValue);
        };
    }

    private static Object coerceStrings(ConfigSchema.Option option, Object rawValue) {
        if (!(rawValue instanceof List<?> list)) {
            throw new IllegalArgumentException("config " + option.key() + " must be a string list");
        }
        List<String> result = new ArrayList<>(list.size());
        for (Object item : list) {
            if (!(item instanceof String text)) {
                throw new IllegalArgumentException("config " + option.key()
                        + " contains a non-string list item");
            }
            result.add(text);
        }
        return Collections.unmodifiableList(result);
    }

    @SuppressWarnings("unchecked")
    private static List<String> castStrings(Object value) {
        return (List<String>) value;
    }

    private static long clampNumber(ConfigSchema.Option option, Number number) {
        long clamped = clamp(number.longValue(), (long) option.min(), (long) option.max());
        if (clamped != number.longValue()) {
            Log.LOGGER.warn("config {}={} out of range; clamped to {}", option.key(),
                    number.longValue(), clamped);
        }
        return clamped;
    }

    private static long clamp(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    private Object defaultFor(String key) {
        ConfigSchema.Option option = ConfigSchema.find(key);
        return option == null ? null : option.defaultValue();
    }
}
