package io.github.linkfgfgui.minimalbackup.config;

import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraftforge.common.ForgeConfigSpec;

/** Forge 1.20.1 spec builder; every key and default comes from {@link ConfigSchema}. */
public final class ForgeConfig {
    public static final ForgeConfigSpec SERVER;
    public static final ForgeConfigSpec CLIENT;

    private static final Map<String, ForgeConfigSpec.ConfigValue<?>> VALUES = new LinkedHashMap<>();

    static {
        SERVER = build(ConfigSchema.Side.SERVER);
        CLIENT = build(ConfigSchema.Side.CLIENT);
        ConfigHolder.persister(ForgeConfig::write);
    }

    /** Writes one value back to the spec and its file; used by the client config screen. */
    @SuppressWarnings("unchecked")
    private static void write(String key, Object value) {
        ForgeConfigSpec.ConfigValue<?> configValue = VALUES.get(key);
        ConfigSchema.Option option = ConfigSchema.find(key);
        if (configValue == null || option == null) {
            return;
        }
        (( ForgeConfigSpec.ConfigValue<Object>) configValue).set(value);
        (option.side() == ConfigSchema.Side.CLIENT ? CLIENT : SERVER).save();
    }

    private ForgeConfig() {
    }

    private static ForgeConfigSpec build(ConfigSchema.Side side) {
        ForgeConfigSpec.Builder builder = new ForgeConfigSpec.Builder();
        for (ConfigSchema.Option option : ConfigSchema.options(side)) {
            builder.comment(option.comment());
            ForgeConfigSpec.ConfigValue<?> value = switch (option.type()) {
                case BOOL -> builder.define(option.key(), (Boolean) option.defaultValue());
                case INT -> builder.defineInRange(option.key(),
                        ((Number) option.defaultValue()).intValue(),
                        (int) option.min(), (int) option.max());
                case LONG -> builder.defineInRange(option.key(),
                        ((Number) option.defaultValue()).longValue(),
                        (long) option.min(), (long) option.max());
                case ENUM -> defineEnum(builder, option.key(), (Enum<?>) option.defaultValue());
                case STRING_LIST -> defineStringList(builder, option.key(), option.defaultValue());
            };
            VALUES.put(option.key(), value);
        }
        return builder.build();
    }

    @SuppressWarnings("unchecked")
    private static <E extends Enum<E>> ForgeConfigSpec.EnumValue<E> defineEnum(
            ForgeConfigSpec.Builder builder, String key, Enum<?> defaultValue) {
        return builder.defineEnum(key, (E) defaultValue);
    }

    @SuppressWarnings("unchecked")
    private static ForgeConfigSpec.ConfigValue<?> defineStringList(ForgeConfigSpec.Builder builder,
            String key, Object defaultValue) {
        return builder.defineList(key, (java.util.List<String>) defaultValue,
                value -> value instanceof String);
    }

    /** Copies the loaded spec values into {@link ConfigHolder} and refreshes the engine. */
    public static void reload() {
        ConfigValues values = ConfigHolder.values();
        boolean read = false;
        for (Map.Entry<String, ForgeConfigSpec.ConfigValue<?>> entry : VALUES.entrySet()) {
            try {
                values.set(entry.getKey(), entry.getValue().get());
                read = true;
            } catch (RuntimeException ignored) {
                // A value that cannot be read yet keeps its previous value.
            }
        }
        if (read) {
            ConfigHolder.markLoaded();
        }
    }
}
