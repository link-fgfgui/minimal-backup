package io.github.linkfgfgui.minimalbackup.engine;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Immutable, validated rules for files stored outside the NBT block pipeline. */
public final class ExtraFilePolicy {
    public static final int VERSION = 1;
    public static final List<String> DEFAULT_EXTENSIONS = List.of("json");
    public static final List<String> DEFAULT_EXCLUDES =
            List.of("datapacks/**", "serverconfig/**", "generated/**");
    private static final Set<String> NEVER_CAPTURE_EXTENSIONS = Set.of("dat", "mca", "mcc",
            "zpack", "db", "sqlite", "sqlite3", "wal", "shm", "journal", "log");

    private final List<String> extensions;
    private final List<String> excludes;
    private final List<List<String>> segments;

    private ExtraFilePolicy(List<String> extensions, List<String> excludes,
                            List<List<String>> segments) {
        this.extensions = Collections.unmodifiableList(extensions);
        this.excludes = Collections.unmodifiableList(excludes);
        this.segments = Collections.unmodifiableList(segments);
    }

    public static ExtraFilePolicy compile(List<?> rawExtensions, List<?> rawExcludes) {
        List<String> extensions = normalizeExtensions(rawExtensions);
        List<String> excludes = normalizeExcludes(rawExcludes);
        List<List<String>> segments = new ArrayList<>(excludes.size());
        for (String exclude : excludes) {
            segments.add(List.of(exclude.split("/", -1)));
        }
        return new ExtraFilePolicy(extensions, excludes, segments);
    }

    public List<String> extensions() {
        return extensions;
    }

    public List<String> excludes() {
        return excludes;
    }

    /** True when a relative path is eligible for capture under these user rules. */
    public boolean includes(String relativePath) {
        String key;
        try {
            key = strictPath(relativePath);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (VaultPaths.isExcluded(key) || matchesExclude(key)) {
            return false;
        }
        String name = key.substring(key.lastIndexOf('/') + 1);
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot == name.length() - 1) {
            return false;
        }
        return extensions.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    /** True when an excluded directory can be pruned without checking descendants. */
    public boolean excludesDirectory(String relativePath) {
        String key;
        try {
            key = strictPath(relativePath);
        } catch (IllegalArgumentException e) {
            return true;
        }
        if (VaultPaths.isExcluded(key)) {
            return true;
        }
        return matchesExclude(key);
    }

    private boolean matchesExclude(String key) {
        List<String> path = List.of(key.split("/", -1));
        for (List<String> pattern : segments) {
            if (matches(pattern, 0, path, 0)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matches(List<String> pattern, int pi, List<String> path, int xi) {
        if (pi == pattern.size()) {
            return xi == path.size();
        }
        String part = pattern.get(pi);
        if (part.equals("**")) {
            if (pi == pattern.size() - 1) {
                return true;
            }
            for (int next = xi; next <= path.size(); next++) {
                if (matches(pattern, pi + 1, path, next)) {
                    return true;
                }
            }
            return false;
        }
        return xi < path.size() && segmentMatches(part, path.get(xi))
                && matches(pattern, pi + 1, path, xi + 1);
    }

    private static boolean segmentMatches(String pattern, String value) {
        int p = 0;
        int v = 0;
        int star = -1;
        int retry = -1;
        while (v < value.length()) {
            if (p < pattern.length() && pattern.charAt(p) == value.charAt(v)) {
                p++;
                v++;
            } else if (p < pattern.length() && pattern.charAt(p) == '*') {
                star = p++;
                retry = v;
            } else if (star >= 0) {
                p = star + 1;
                v = ++retry;
            } else {
                return false;
            }
        }
        while (p < pattern.length() && pattern.charAt(p) == '*') {
            p++;
        }
        return p == pattern.length();
    }

    private static List<String> normalizeExtensions(List<?> raw) {
        if (raw == null || raw.isEmpty()) {
            throw new IllegalArgumentException("extra file extension list must not be empty");
        }
        Set<String> values = new LinkedHashSet<>();
        for (Object item : raw) {
            if (!(item instanceof String text)) {
                throw new IllegalArgumentException("extra file extensions must be strings");
            }
            String extension = text.trim();
            while (extension.startsWith(".")) {
                extension = extension.substring(1);
            }
            extension = extension.toLowerCase(Locale.ROOT);
            if (extension.isEmpty() || !extension.matches("[a-z0-9_-]+")) {
                throw new IllegalArgumentException("invalid extra file extension: " + text);
            }
            if (NEVER_CAPTURE_EXTENSIONS.contains(extension)) {
                throw new IllegalArgumentException("protected file extension cannot be captured: ."
                        + extension);
            }
            values.add(extension);
        }
        if (values.isEmpty()) {
            throw new IllegalArgumentException("extra file extension list must not be empty");
        }
        return new ArrayList<>(values);
    }

    private static List<String> normalizeExcludes(List<?> raw) {
        if (raw == null) {
            throw new IllegalArgumentException("extra file exclude list is null");
        }
        Set<String> values = new LinkedHashSet<>();
        for (Object item : raw) {
            if (!(item instanceof String text)) {
                throw new IllegalArgumentException("extra file excludes must be strings");
            }
            if (!text.equals(text.trim()) || text.isEmpty() || text.startsWith("/")
                    || text.indexOf('\\') >= 0 || text.indexOf(':') >= 0) {
                throw new IllegalArgumentException("invalid extra file exclude: " + text);
            }
            String[] parts = text.split("/", -1);
            for (String part : parts) {
                if (part.isEmpty() || part.equals(".") || part.equals("..")) {
                    throw new IllegalArgumentException("invalid extra file exclude: " + text);
                }
                if (!part.equals("**")) {
                    if (part.contains("**")) {
                        throw new IllegalArgumentException("** must occupy a complete path segment: "
                                + text);
                    }
                    for (int i = 0; i < part.length(); i++) {
                        char c = part.charAt(i);
                        if (!(c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z'
                                || c >= '0' && c <= '9' || c == '_' || c == ' ' || c == '.'
                                || c == '@' || c == '+' || c == '-' || c == '*')) {
                            throw new IllegalArgumentException("invalid extra file exclude: " + text);
                        }
                    }
                }
            }
            values.add(text);
        }
        return new ArrayList<>(values);
    }

    private static String strictPath(String raw) {
        if (raw == null || raw.isEmpty() || raw.startsWith("/") || raw.indexOf('\\') >= 0
                || raw.indexOf(':') >= 0) {
            throw new IllegalArgumentException("invalid relative path: " + raw);
        }
        String[] parts = raw.split("/", -1);
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")
                    || !portableSegment(part)) {
                throw new IllegalArgumentException("invalid relative path: " + raw);
            }
        }
        return raw;
    }

    private static boolean portableSegment(String part) {
        if (part.endsWith(".") || part.endsWith(" ")) {
            return false;
        }
        for (int i = 0; i < part.length(); i++) {
            char c = part.charAt(i);
            if (c == '<' || c == '>' || c == '"' || c == '|' || c == '?' || c == '*') {
                return false;
            }
        }
        String stem = part;
        int dot = stem.indexOf('.');
        if (dot >= 0) {
            stem = stem.substring(0, dot);
        }
        String upper = stem.toUpperCase(Locale.ROOT);
        if (upper.equals("CON") || upper.equals("PRN") || upper.equals("AUX")
                || upper.equals("NUL")) {
            return false;
        }
        return !(upper.matches("COM[1-9]") || upper.matches("LPT[1-9]"));
    }
}
