package io.github.linkfgfgui.minimalbackup.config;

import io.github.linkfgfgui.minimalbackup.engine.ExtraFilePolicy;
import io.github.linkfgfgui.minimalbackup.engine.Log;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Raw TOML inspection performed before a mod loader backfills missing config defaults.
 *
 * <p>Distinguishes three cases for {@code backup.copyJson}:
 * <ul>
 *   <li>Missing key (new/unconfigured install): stays {@code false}.</li>
 *   <li>Explicit {@code false}: stays {@code false}.</li>
 *   <li>Explicit legacy {@code true} without {@code backup.extraFileExtensions}: keeps
 *       {@code true} and keeps JSON-only defaults without auto-adding {@code snbt}.</li>
 * </ul>
 */
public final class ConfigMigration {
    public enum CopyJsonPresence {
        MISSING,
        EXPLICIT_TRUE,
        EXPLICIT_FALSE,
        INVALID
    }

    public record Inspection(
            boolean fileExisted,
            CopyJsonPresence copyJson,
            boolean hasExtensions,
            boolean hasExcludes,
            List<String> rawExtensions,
            List<String> rawExcludes) {

        /** True when an existing config explicitly enabled copyJson before extraFileExtensions existed. */
        public boolean isLegacyCopyJsonTrue() {
            return copyJson == CopyJsonPresence.EXPLICIT_TRUE && !hasExtensions;
        }

        /** Effective boolean decision before loader backfilling. */
        public boolean effectiveCopyJson() {
            return copyJson == CopyJsonPresence.EXPLICIT_TRUE;
        }
    }

    private ConfigMigration() {
    }

    /** Inspects an on-disk TOML file without modifying it. */
    public static Inspection inspectFile(Path tomlFile) {
        if (tomlFile == null || !Files.isRegularFile(tomlFile)) {
            return new Inspection(false, CopyJsonPresence.MISSING, false, false, null, null);
        }
        try {
            return inspectContent(Files.readString(tomlFile, StandardCharsets.UTF_8), true);
        } catch (IOException | RuntimeException e) {
            Log.LOGGER.warn("cannot inspect raw config {}: {}", tomlFile, e.toString());
            return new Inspection(true, CopyJsonPresence.INVALID, false, false, null, null);
        }
    }

    /** Inspects raw TOML content (pure helper for tests and disk reads). */
    public static Inspection inspectContent(String content) {
        return inspectContent(content, true);
    }

    private static Inspection inspectContent(String content, boolean fileExisted) {
        if (content == null || content.isEmpty()) {
            return new Inspection(fileExisted, CopyJsonPresence.MISSING, false, false, null, null);
        }
        CopyJsonPresence copyJson = CopyJsonPresence.MISSING;
        boolean hasExtensions = false;
        boolean hasExcludes = false;
        List<String> rawExtensions = null;
        List<String> rawExcludes = null;

        String section = "";
        String[] lines = content.split("\\R", -1);
        for (int i = 0; i < lines.length; i++) {
            String stripped = stripComment(lines[i]).trim();
            if (stripped.isEmpty()) {
                continue;
            }
            if (stripped.startsWith("[") && stripped.endsWith("]") && !stripped.startsWith("[[")) {
                section = stripped.substring(1, stripped.length() - 1).trim();
                continue;
            }
            int eq = stripped.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = stripped.substring(0, eq).trim();
            String value = stripped.substring(eq + 1).trim();
            String fullKey = section.isEmpty() ? key : section + "." + key;

            // Collect multi-line array values until brackets balance.
            if (value.startsWith("[") && !bracketsBalanced(value)) {
                StringBuilder joined = new StringBuilder(value);
                while (i + 1 < lines.length && !bracketsBalanced(joined.toString())) {
                    i++;
                    String next = stripComment(lines[i]).trim();
                    if (!next.isEmpty()) {
                        joined.append(' ').append(next);
                    }
                }
                value = joined.toString();
            }

            if ("backup.copyJson".equals(fullKey)) {
                if ("true".equals(value)) {
                    copyJson = CopyJsonPresence.EXPLICIT_TRUE;
                } else if ("false".equals(value)) {
                    copyJson = CopyJsonPresence.EXPLICIT_FALSE;
                } else {
                    copyJson = CopyJsonPresence.INVALID;
                }
            } else if ("backup.extraFileExtensions".equals(fullKey)) {
                hasExtensions = true;
                rawExtensions = parseStringList(value);
            } else if ("backup.extraFileExcludes".equals(fullKey)) {
                hasExcludes = true;
                rawExcludes = parseStringList(value);
            }
        }
        return new Inspection(fileExisted, copyJson, hasExtensions, hasExcludes,
                rawExtensions, rawExcludes);
    }

    /**
     * Inspects candidate server config files before loader registration/backfill and records
     * migration diagnostics on {@code target}.
     */
    public static Inspection inspectBeforeRegister(Path gameDir, ConfigValues target) {
        if (gameDir == null) {
            return new Inspection(false, CopyJsonPresence.MISSING, false, false, null, null);
        }
        Path configDir = gameDir.resolve("config");
        Path candidate = configDir.resolve("minimalbackup-server.toml");
        if (!Files.isRegularFile(candidate)) {
            candidate = configDir.resolve("minimalbackup-local.toml");
        }
        Inspection inspection = inspectFile(candidate);
        applyInspection(inspection, target);
        return inspection;
    }

    /** Inspects a world's serverconfig file (used on world start for Forge/NeoForge SERVER configs). */
    public static Inspection inspectWorldConfig(Path worldDir, Path gameDir, ConfigValues target) {
        Path file = findServerConfigFile(worldDir, gameDir);
        Inspection inspection = inspectFile(file);
        applyInspection(inspection, target);
        return inspection;
    }

    /** Applies a raw TOML inspection to {@code target} without broadening capture scope. */
    public static void applyInspection(Inspection inspection, ConfigValues target) {
        if (inspection == null || target == null) {
            return;
        }
        target.recordPreBackfillInspection(inspection);
        if (inspection.isLegacyCopyJsonTrue()) {
            Log.LOGGER.info("migrated legacy backup.copyJson=true (backup.extraFileExtensions absent); "
                    + "keeping JSON-only default {} without auto-adding snbt",
                    ExtraFilePolicy.DEFAULT_EXTENSIONS);
        }
    }

    /**
     * Reads the current on-disk {@link ExtraFilePolicy} directly from the server TOML file before
     * Forge/NeoForge loads {@code ModConfig.Type.SERVER}. Returns {@code null} if no config file
     * exists on disk; throws {@link IllegalArgumentException} if the file contains invalid rules.
     */
    public static ExtraFilePolicy readDiskPolicyIfPresent(Path worldDir, Path gameDir) {
        Path file = findServerConfigFile(worldDir, gameDir);
        if (file == null) {
            return null;
        }
        Inspection inspection = inspectFile(file);
        if (!inspection.fileExisted()) {
            return null;
        }
        if (inspection.hasExtensions() && inspection.rawExtensions() == null) {
            throw new IllegalArgumentException("invalid backup.extraFileExtensions syntax in " + file);
        }
        if (inspection.hasExcludes() && inspection.rawExcludes() == null) {
            throw new IllegalArgumentException("invalid backup.extraFileExcludes syntax in " + file);
        }
        List<String> extensions = inspection.hasExtensions()
                ? inspection.rawExtensions() : ExtraFilePolicy.DEFAULT_EXTENSIONS;
        List<String> excludes = inspection.hasExcludes()
                ? inspection.rawExcludes() : ExtraFilePolicy.DEFAULT_EXCLUDES;
        return ExtraFilePolicy.compile(extensions, excludes);
    }

    public static Path findServerConfigFile(Path worldDir, Path gameDir) {
        if (worldDir != null) {
            Path worldCfg = worldDir.resolve("serverconfig").resolve("minimalbackup-server.toml");
            if (Files.isRegularFile(worldCfg)) {
                return worldCfg;
            }
        }
        if (gameDir != null) {
            Path localCfg = gameDir.resolve("config").resolve("minimalbackup-local.toml");
            if (Files.isRegularFile(localCfg)) {
                return localCfg;
            }
            Path serverCfg = gameDir.resolve("config").resolve("minimalbackup-server.toml");
            if (Files.isRegularFile(serverCfg)) {
                return serverCfg;
            }
        }
        return null;
    }

    private static String stripComment(String line) {
        boolean inDouble = false;
        boolean inSingle = false;
        boolean escaped = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inDouble) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inDouble = false;
                }
            } else if (inSingle) {
                if (c == '\'') {
                    inSingle = false;
                }
            } else if (c == '"') {
                inDouble = true;
            } else if (c == '\'') {
                inSingle = true;
            } else if (c == '#') {
                return line.substring(0, i);
            }
        }
        return line;
    }

    private static boolean bracketsBalanced(String text) {
        int depth = 0;
        boolean inDouble = false;
        boolean inSingle = false;
        boolean escaped = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inDouble) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inDouble = false;
                }
            } else if (inSingle) {
                if (c == '\'') {
                    inSingle = false;
                }
            } else if (c == '"') {
                inDouble = true;
            } else if (c == '\'') {
                inSingle = true;
            } else if (c == '[') {
                depth++;
            } else if (c == ']') {
                depth--;
            }
        }
        return depth <= 0 && !inDouble && !inSingle;
    }

    /** Parses a flat TOML string array; returns {@code null} if malformed or containing non-strings. */
    static List<String> parseStringList(String raw) {
        String trimmed = raw.trim();
        if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) {
            return null;
        }
        String inner = trimmed.substring(1, trimmed.length() - 1).trim();
        if (inner.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i < inner.length()) {
            while (i < inner.length() && (Character.isWhitespace(inner.charAt(i)) || inner.charAt(i) == ',')) {
                i++;
            }
            if (i >= inner.length()) {
                break;
            }
            char quote = inner.charAt(i);
            if (quote != '"' && quote != '\'') {
                return null;
            }
            i++;
            StringBuilder item = new StringBuilder();
            boolean closed = false;
            while (i < inner.length()) {
                char c = inner.charAt(i++);
                if (quote == '"' && c == '\\') {
                    if (i >= inner.length()) {
                        return null;
                    }
                    char esc = inner.charAt(i++);
                    switch (esc) {
                        case '"', '\\' -> item.append(esc);
                        case 'n' -> item.append('\n');
                        case 'r' -> item.append('\r');
                        case 't' -> item.append('\t');
                        default -> item.append(esc);
                    }
                } else if (c == quote) {
                    closed = true;
                    break;
                } else {
                    item.append(c);
                }
            }
            if (!closed) {
                return null;
            }
            out.add(item.toString());
            while (i < inner.length() && Character.isWhitespace(inner.charAt(i))) {
                i++;
            }
            if (i < inner.length()) {
                if (inner.charAt(i) != ',') {
                    return null;
                }
                i++;
            }
        }
        return Collections.unmodifiableList(out);
    }
}
