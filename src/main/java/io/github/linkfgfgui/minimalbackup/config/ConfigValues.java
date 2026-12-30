package io.github.linkfgfgui.minimalbackup.config;

import io.github.linkfgfgui.minimalbackup.engine.EngineSettings;
import io.github.linkfgfgui.minimalbackup.engine.ExtraFilePolicy;
import io.github.linkfgfgui.minimalbackup.engine.Log;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Validated configuration values shared by every platform.
 *
 * <p>Platform code reads its spec and calls {@link #set(String, Object)}; out-of-range numerics are
 * clamped with a warning, never an exception. The engine receives values through
 * {@link #engineSettings()}.
 */
public final class ConfigValues {
    // Config reloads may run on a loader thread while the server thread reads values.
    private final Map<String, Object> values = new ConcurrentHashMap<>();
    private volatile ExtraFilePolicy extraFilePolicy;

    public ConfigValues() {
        for (ConfigSchema.Option option : ConfigSchema.options()) {
            values.put(option.key(), option.defaultValue());
        }
        extraFilePolicy = ExtraFilePolicy.compile(strings("backup.extraFileExtensions"),
                strings("backup.extraFileExcludes"));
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

    public <E extends Enum<E>> E enumValue(String key, Class<E> enumType) {
        Object value = values.get(key);
        if (enumType.isInstance(value)) {
            return enumType.cast(value);
        }
        return enumType.cast(defaultFor(key));
    }

    public RestartMode restartMode() {
        return enumValue("restore.restartMode", RestartMode.class);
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
        return extraFilePolicy;
    }

    /**
     * Stores one value, clamping numerics and rejecting unknown keys.
     *
     * @return the value actually stored
     */
    public synchronized Object set(String key, Object rawValue) {
        ConfigSchema.Option option = ConfigSchema.find(key);
        if (option == null) {
            throw new IllegalArgumentException("unknown config key: " + key);
        }
        Object stored;
        try {
            stored = coerce(option, rawValue);
        } catch (IllegalArgumentException e) {
            Log.LOGGER.error("config {} rejected; preserving previous extra-file policy: {}",
                    key, e.getMessage());
            return values.get(key);
        }
        if (option.type() == ConfigSchema.Type.STRING_LIST) {
            try {
                List<String> candidate = castStrings(stored);
                List<String> extensions = key.equals("backup.extraFileExtensions")
                        ? candidate : strings("backup.extraFileExtensions");
                List<String> excludes = key.equals("backup.extraFileExcludes")
                        ? candidate : strings("backup.extraFileExcludes");
                ExtraFilePolicy validated = ExtraFilePolicy.compile(extensions, excludes);
                values.put(key, stored);
                extraFilePolicy = validated;
            } catch (IllegalArgumentException e) {
                Log.LOGGER.error("config {} rejected; preserving previous extra-file policy: {}",
                        key, e.getMessage());
                return values.get(key);
            }
        } else {
            values.put(key, stored);
        }
        return stored;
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
            case ENUM -> coerceEnum(option, rawValue);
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

    private static Object coerceEnum(ConfigSchema.Option option, Object rawValue) {
        Enum<?> fallback = (Enum<?>) option.defaultValue();
        Class<?> enumClass = fallback.getDeclaringClass();
        if (enumClass.isInstance(rawValue)) {
            return rawValue;
        }
        if (rawValue instanceof String text) {
            String normalized = text.trim().toUpperCase(Locale.ROOT);
            for (Object constant : enumClass.getEnumConstants()) {
                if (((Enum<?>) constant).name().equals(normalized)) {
                    return constant;
                }
            }
        }
        Log.LOGGER.warn("config {}={} invalid enum value; using {}", option.key(),
                rawValue, fallback.name());
        return fallback;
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
