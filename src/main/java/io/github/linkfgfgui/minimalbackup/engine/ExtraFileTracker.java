package io.github.linkfgfgui.minimalbackup.engine;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Incremental extra-file tracker combining a {@link WatchService} directory watcher with a
 * nanosecond-precision stat + ctime + racy-clean cache.
 *
 * <p>Steady-state no-change checkpoints poll the watch service and avoid touching clean files on
 * disk, keeping main-thread overhead well below 5 ms for 2,000+ files. Same-timestamp rewrites
 * are caught by {@code ENTRY_MODIFY} watch events, by the racy-clean window (2 seconds), and by
 * POSIX {@code unix:ctime} comparison on fallback scans. Watch-queue overflows trigger a safe full
 * stat-cached reconciliation.
 */
public final class ExtraFileTracker implements AutoCloseable {
    /** Racy-clean window to catch sub-second / coarse-mtime same-timestamp rewrites. */
    private static final long RACY_WINDOW_MILLIS = 2_000L;

    public record CachedEntry(
            String path,
            long size,
            Instant mtime,
            Instant ctime,
            Object fileKey,
            String sha256,
            long compressedLength,
            long observedMillis) {
    }

    public record Metrics(
            long coldStartNanos,
            long lastScanNanos,
            int peakEventQueueSize,
            long incrementalScans,
            long fullRescans,
            long watcherOverflows,
            boolean watcherActive) {
    }

    private final Path worldRoot;
    private final ExtraFilePolicy policy;
    private final boolean posixCtimeSupported;
    private final Map<String, CachedEntry> cache = new LinkedHashMap<>();
    private final Map<WatchKey, Path> watchedDirs = new HashMap<>();
    private final Map<Path, WatchKey> dirToKey = new HashMap<>();
    private final Set<String> publishedHashes = new LinkedHashSet<>();

    private WatchService watchService;
    private boolean initialized;
    private boolean fullRescanRequired = true;
    private long coldStartNanos;
    private long lastScanNanos;
    private int peakEventQueueSize;
    private long incrementalScans;
    private long fullRescans;
    private long watcherOverflows;
    private Path cachedManifestPath;
    private long cachedManifestSize = -1L;
    private Instant cachedManifestMtime;
    private ExtraFileStore.Manifest cachedParentManifest;

    public ExtraFileTracker(Path worldDir, ExtraFilePolicy policy) throws IOException {
        if (worldDir == null || policy == null) {
            throw new IllegalArgumentException("null tracker input");
        }
        this.worldRoot = worldDir.toRealPath();
        this.policy = policy;
        this.posixCtimeSupported = probePosixCtime(this.worldRoot);
        try {
            this.watchService = this.worldRoot.getFileSystem().newWatchService();
        } catch (UnsupportedOperationException | IOException e) {
            this.watchService = null;
        }
    }

    public Path worldRoot() {
        return worldRoot;
    }

    public ExtraFilePolicy policy() {
        return policy;
    }

    public boolean matches(Path worldDir, ExtraFilePolicy candidate) {
        if (worldDir == null || candidate == null) {
            return false;
        }
        return worldRoot.equals(VaultPaths.canonicalPath(worldDir))
                && policy.extensions().equals(candidate.extensions())
                && policy.excludes().equals(candidate.excludes());
    }

    public Metrics metrics() {
        return new Metrics(coldStartNanos, lastScanNanos, peakEventQueueSize,
                incrementalScans, fullRescans, watcherOverflows, watchService != null);
    }

    /** Forces a full reconciliation on the next prepare (used for overflow/miss tests). */
    public void simulateWatcherMiss() {
        fullRescanRequired = true;
        watcherOverflows++;
    }

    /** Records hashes confirmed published in the vault object store. */
    void markPublished(Set<String> hashes) {
        publishedHashes.addAll(hashes);
    }

    boolean isKnownPublished(String hash) {
        return publishedHashes.contains(hash);
    }

    synchronized ExtraFileStore.Manifest cachedManifest(Path manifestPath, String slot, int generation) {
        if (cachedParentManifest == null || cachedManifestPath == null
                || !cachedManifestPath.equals(manifestPath)
                || !cachedParentManifest.slot().equals(slot)
                || cachedParentManifest.generation() != generation) {
            return null;
        }
        try {
            BasicFileAttributes attrs = Files.readAttributes(manifestPath,
                    BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isRegularFile() && attrs.size() == cachedManifestSize
                    && attrs.lastModifiedTime().toInstant().equals(cachedManifestMtime)) {
                return cachedParentManifest;
            }
        } catch (IOException ignored) {
            // fall through and re-read from disk
        }
        return null;
    }

    synchronized void rememberManifest(Path manifestPath, ExtraFileStore.Manifest manifest) {
        if (manifestPath == null || manifest == null) {
            return;
        }
        try {
            BasicFileAttributes attrs = Files.readAttributes(manifestPath,
                    BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isRegularFile()) {
                cachedManifestPath = manifestPath;
                cachedManifestSize = attrs.size();
                cachedManifestMtime = attrs.lastModifiedTime().toInstant();
                cachedParentManifest = manifest;
            }
        } catch (IOException ignored) {
            // best-effort cache
        }
    }

    /**
     * Evaluates incremental changes since the last prepare. Returns the exact set of dirty paths
     * that must be re-hashed (empty when nothing changed), plus whether a full scan was needed.
     */
    synchronized ScanDelta pollAndAnalyze(Path snapshotRoot) throws IOException {
        long start = System.nanoTime();
        if (!initialized) {
            registerTree(worldRoot);
            fullRescanRequired = true;
        }

        Set<String> dirtyPaths = new LinkedHashSet<>();
        Set<String> deletedPaths = new LinkedHashSet<>();
        boolean overflowed = false;

        if (watchService != null) {
            int batchEvents = 0;
            // Brief initial poll window lets the OS/JDK WatchService background thread enqueue
            // in-flight inotify events emitted immediately before prepare() without exceeding
            // the 5 ms steady-state budget.
            WatchKey key;
            try {
                key = watchService.poll(2L, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                key = watchService.poll();
            }
            while (key != null) {
                Path dir = watchedDirs.get(key);
                List<WatchEvent<?>> events = key.pollEvents();
                batchEvents += events.size();
                if (dir == null) {
                    key.reset();
                    overflowed = true;
                    continue;
                }
                for (WatchEvent<?> event : events) {
                    WatchEvent.Kind<?> kind = event.kind();
                    if (kind == StandardWatchEventKinds.OVERFLOW) {
                        overflowed = true;
                        continue;
                    }
                    Object ctx = event.context();
                    if (!(ctx instanceof Path name)) {
                        overflowed = true;
                        continue;
                    }
                    Path full = dir.resolve(name);
                    String rel = relative(worldRoot, full);
                    if (kind == StandardWatchEventKinds.ENTRY_CREATE) {
                        if (Files.isDirectory(full, LinkOption.NOFOLLOW_LINKS)
                                && !Files.isSymbolicLink(full)) {
                            if (!policy.excludesDirectory(rel)) {
                                registerTreeAndCollect(full, dirtyPaths);
                            }
                        } else if (policy.includes(rel)) {
                            dirtyPaths.add(rel);
                        }
                    } else if (kind == StandardWatchEventKinds.ENTRY_MODIFY) {
                        if (policy.includes(rel)) {
                            dirtyPaths.add(rel);
                        }
                    } else if (kind == StandardWatchEventKinds.ENTRY_DELETE) {
                        if (dirToKey.containsKey(full) || hasPrefixInCache(rel + "/")) {
                            unregisterSubtree(full);
                            removePrefixFromCache(rel + "/", deletedPaths);
                        } else if (policy.includes(rel)) {
                            deletedPaths.add(rel);
                            dirtyPaths.remove(rel);
                        }
                    }
                }
                boolean valid = key.reset();
                if (!valid) {
                    watchedDirs.remove(key);
                    dirToKey.remove(dir);
                    if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
                        overflowed = true;
                    }
                }
                key = watchService.poll();
            }
            if (batchEvents > peakEventQueueSize) {
                peakEventQueueSize = batchEvents;
            }
        } else {
            fullRescanRequired = true;
        }

        if (overflowed) {
            watcherOverflows++;
            fullRescanRequired = true;
        }

        if (fullRescanRequired) {
            fullRescans++;
            ExtraFileScanner.Report report = ExtraFileScanner.scan(worldRoot, policy);
            if (watchService != null) {
                registerTree(worldRoot);
            }
            Set<String> seen = new LinkedHashSet<>(report.entries().size());
            long nowMillis = System.currentTimeMillis();
            for (ExtraFileScanner.Entry entry : report.entries()) {
                seen.add(entry.path());
                CachedEntry cached = cache.get(entry.path());
                if (cached == null || !isStatMatch(entry.source(), cached, nowMillis)) {
                    dirtyPaths.add(entry.path());
                }
            }
            for (String existing : new ArrayList<>(cache.keySet())) {
                if (!seen.contains(existing)) {
                    deletedPaths.add(existing);
                }
            }
            long elapsed = System.nanoTime() - start;
            if (!initialized) {
                coldStartNanos = elapsed;
                initialized = true;
            }
            lastScanNanos = elapsed;
            fullRescanRequired = false;
            return new ScanDelta(true, report, dirtyPaths, deletedPaths, nowMillis);
        }

        incrementalScans++;
        // Check racy-clean entries (files whose mtime was within RACY_WINDOW_MILLIS of observation).
        long nowMillis = System.currentTimeMillis();
        for (CachedEntry cached : cache.values()) {
            if (deletedPaths.contains(cached.path()) || dirtyPaths.contains(cached.path())) {
                continue;
            }
            if (isRacyClean(cached)) {
                Path file = worldRoot.resolve(cached.path());
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    deletedPaths.add(cached.path());
                } else {
                    dirtyPaths.add(cached.path());
                }
            }
        }
        long elapsed = System.nanoTime() - start;
        lastScanNanos = elapsed;
        return new ScanDelta(false, null, dirtyPaths, deletedPaths, nowMillis);
    }

    synchronized Map<String, CachedEntry> snapshotCache() {
        return new LinkedHashMap<>(cache);
    }

    synchronized void applyUpdates(Map<String, CachedEntry> updatedEntries, Set<String> deletedPaths) {
        for (String deleted : deletedPaths) {
            cache.remove(deleted);
        }
        cache.putAll(updatedEntries);
    }

    synchronized CachedEntry buildCachedEntry(String relPath, Path file, String sha256,
                                              long compressedLength, long observedMillis)
            throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        Instant ctime = readCtime(file);
        return new CachedEntry(relPath, attrs.size(), attrs.lastModifiedTime().toInstant(),
                ctime, attrs.fileKey(), sha256, compressedLength, observedMillis);
    }

    private boolean isStatMatch(Path file, CachedEntry cached, long nowMillis) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile() || attrs.isSymbolicLink()) {
            return false;
        }
        if (attrs.size() != cached.size()) {
            return false;
        }
        if (!Objects.equals(attrs.fileKey(), cached.fileKey())) {
            return false;
        }
        if (!attrs.lastModifiedTime().toInstant().equals(cached.mtime())) {
            return false;
        }
        Instant currentCtime = readCtime(file);
        if (cached.ctime() != null && currentCtime != null && !currentCtime.equals(cached.ctime())) {
            return false;
        }
        // Racy-clean guard: if mtime was close to previous scan, re-hash to catch same-tick rewrites.
        return !isRacyClean(cached);
    }

    private static boolean isRacyClean(CachedEntry cached) {
        long mtimeMillis = cached.mtime().toEpochMilli();
        return cached.observedMillis() - mtimeMillis < RACY_WINDOW_MILLIS;
    }

    private void registerTree(Path startDir) throws IOException {
        if (watchService == null || !Files.isDirectory(startDir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Files.walkFileTree(startDir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (!dir.equals(worldRoot)) {
                    if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (policy.excludesDirectory(relative(worldRoot, dir))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                }
                registerSingleDir(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private void registerTreeAndCollect(Path startDir, Set<String> dirtyPaths) throws IOException {
        Files.walkFileTree(startDir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                String rel = relative(worldRoot, dir);
                if (!rel.isEmpty() && policy.excludesDirectory(rel)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                registerSingleDir(dir);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (!attrs.isSymbolicLink() && attrs.isRegularFile()) {
                    String rel = relative(worldRoot, file);
                    if (policy.includes(rel)) {
                        dirtyPaths.add(rel);
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private void registerSingleDir(Path dir) {
        if (watchService == null || dirToKey.containsKey(dir)) {
            return;
        }
        try {
            WatchKey key = dir.register(watchService,
                    StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_MODIFY,
                    StandardWatchEventKinds.ENTRY_DELETE);
            watchedDirs.put(key, dir);
            dirToKey.put(dir, key);
        } catch (IOException e) {
            // Inotify watch limit hit or permission issue: degrade safely to stat-cached full scans.
            fullRescanRequired = true;
        }
    }

    private void unregisterSubtree(Path dir) {
        List<Path> toRemove = new ArrayList<>();
        for (Path watched : dirToKey.keySet()) {
            if (watched.equals(dir) || watched.startsWith(dir)) {
                toRemove.add(watched);
            }
        }
        for (Path p : toRemove) {
            WatchKey k = dirToKey.remove(p);
            if (k != null) {
                watchedDirs.remove(k);
                k.cancel();
            }
        }
    }

    private boolean hasPrefixInCache(String prefix) {
        for (String key : cache.keySet()) {
            if (key.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private void removePrefixFromCache(String prefix, Set<String> deletedPaths) {
        for (String key : cache.keySet()) {
            if (key.startsWith(prefix)) {
                deletedPaths.add(key);
            }
        }
    }

    private Instant readCtime(Path file) {
        if (!posixCtimeSupported) {
            return null;
        }
        try {
            Object raw = Files.getAttribute(file, "unix:ctime", LinkOption.NOFOLLOW_LINKS);
            if (raw instanceof FileTime ft) {
                return ft.toInstant();
            }
        } catch (IOException | UnsupportedOperationException | IllegalArgumentException ignored) {
            // fall through
        }
        return null;
    }

    private static boolean probePosixCtime(Path path) {
        try {
            Object raw = Files.getAttribute(path, "unix:ctime", LinkOption.NOFOLLOW_LINKS);
            return raw instanceof FileTime;
        } catch (IOException | UnsupportedOperationException | IllegalArgumentException e) {
            return false;
        }
    }

    private static String relative(Path root, Path path) {
        return root.relativize(path).toString().replace(path.getFileSystem().getSeparator(), "/");
    }

    static void checkCaseCollision(Map<String, ?> entries) throws IOException {
        Map<String, String> folded = new HashMap<>(entries.size());
        for (String path : entries.keySet()) {
            String lower = path.toLowerCase(Locale.ROOT);
            String prev = folded.putIfAbsent(lower, path);
            if (prev != null && !prev.equals(path)) {
                throw new IOException("case-insensitive path collision: " + prev + " and " + path);
            }
        }
    }

    @Override
    public synchronized void close() throws IOException {
        for (WatchKey key : watchedDirs.keySet()) {
            key.cancel();
        }
        watchedDirs.clear();
        dirToKey.clear();
        if (watchService != null) {
            watchService.close();
            watchService = null;
        }
    }

    record ScanDelta(
            boolean fullRescan,
            ExtraFileScanner.Report fullReport,
            Set<String> dirtyPaths,
            Set<String> deletedPaths,
            long observedMillis) {
    }
}
