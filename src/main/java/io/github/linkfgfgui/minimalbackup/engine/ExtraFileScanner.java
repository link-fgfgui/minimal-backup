package io.github.linkfgfgui.minimalbackup.engine;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Safe, deterministic recursive inventory of files covered by an {@link ExtraFilePolicy}. */
public final class ExtraFileScanner {
    private ExtraFileScanner() {
    }

    public record Entry(String path, Path source, long size, Object fileKey, long modifiedMillis) {
    }

    public record Report(List<Entry> entries, long visitedFiles, long excludedFiles,
                         long excludedDirectories, long totalBytes) {
    }

    public static Report scan(Path worldDir, ExtraFilePolicy policy) throws IOException {
        if (worldDir == null || policy == null) {
            throw new IllegalArgumentException("null extra file scan input");
        }
        Path root = worldDir.toRealPath();
        if (!Files.isDirectory(root)) {
            throw new IOException("world root is not a directory: " + root);
        }
        List<Entry> entries = new ArrayList<>();
        Map<String, String> foldedPaths = new HashMap<>();
        long[] counters = new long[4];
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
                    throws IOException {
                if (!dir.equals(root)) {
                    if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
                        counters[2]++;
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    String relative = relative(root, dir);
                    if (policy.excludesDirectory(relative)) {
                        counters[2]++;
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                counters[0]++;
                if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
                    counters[1]++;
                    return FileVisitResult.CONTINUE;
                }
                String relative = relative(root, file);
                if (!policy.includes(relative)) {
                    counters[1]++;
                    return FileVisitResult.CONTINUE;
                }
                String folded = relative.toLowerCase(Locale.ROOT);
                String previous = foldedPaths.putIfAbsent(folded, relative);
                if (previous != null && !previous.equals(relative)) {
                    throw new IOException("case-insensitive path collision: " + previous
                            + " and " + relative);
                }
                entries.add(new Entry(relative, file, attrs.size(), attrs.fileKey(),
                        attrs.lastModifiedTime().toMillis()));
                counters[3] += attrs.size();
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException error) throws IOException {
                throw new IOException("cannot inventory extra file path " + file, error);
            }
        });
        entries.sort((left, right) -> left.path().compareTo(right.path()));
        return new Report(Collections.unmodifiableList(entries), counters[0], counters[1],
                counters[2], counters[3]);
    }

    private static String relative(Path root, Path path) {
        return root.relativize(path).toString().replace(path.getFileSystem().getSeparator(), "/");
    }
}
