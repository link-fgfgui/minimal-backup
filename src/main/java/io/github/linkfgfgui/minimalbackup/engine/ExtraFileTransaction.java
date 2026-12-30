package io.github.linkfgfgui.minimalbackup.engine;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Persistent, checksum-verified multi-file restore transaction journal stored at
 * {@code <snapshotRoot>/extra/restore.tx}.
 *
 * <p>Persisted atomically before any file in {@code worldDir} is created, replaced, or deleted.
 * Every operation in the journal is idempotent, so restarting after an interruption (crash,
 * partial delete, disk full) resumes and completes the exact planned operation set before the
 * world is allowed to open.
 */
public final class ExtraFileTransaction {
    public static final String FILE_NAME = "restore.tx";
    private static final byte[] MAGIC = {'M', 'B', 'T', 'X'};
    private static final int VERSION = 1;
    private static final int MAX_BYTES = 128 * 1024 * 1024;
    private static final int MAX_OPS = 2_000_000;

    public enum OpKind {
        PUT,
        DELETE
    }

    public record Op(OpKind kind, String path, long length, String sha256, long compressedLength) {
        public static Op put(ExtraFileStore.Entry entry) {
            return new Op(OpKind.PUT, entry.path(), entry.length(), entry.sha256(),
                    entry.compressedLength());
        }

        public static Op delete(String path) {
            return new Op(OpKind.DELETE, path, 0L, "", 0L);
        }
    }

    public record Journal(
            String worldDir,
            String slot,
            int generation,
            String manifestDigest,
            String expectedFingerprint,
            List<String> extensions,
            List<String> excludes,
            int skipped,
            int unchanged,
            int completedOps,
            List<Op> ops) {

        public Journal withCompletedOps(int nextCompleted) {
            return new Journal(worldDir, slot, generation, manifestDigest, expectedFingerprint,
                    extensions, excludes, skipped, unchanged, nextCompleted, ops);
        }
    }

    private ExtraFileTransaction() {
    }

    public static Path path(Path snapshotRoot) {
        return snapshotRoot.resolve("extra").resolve(FILE_NAME);
    }

    public static boolean exists(Path snapshotRoot) {
        if (snapshotRoot == null) {
            return false;
        }
        return Files.exists(path(snapshotRoot), LinkOption.NOFOLLOW_LINKS);
    }

    public static void write(Path snapshotRoot, Journal journal) throws IOException {
        if (snapshotRoot == null || journal == null) {
            throw new IllegalArgumentException("null transaction journal input");
        }
        Path tx = path(snapshotRoot);
        Files.createDirectories(tx.getParent());
        AtomicFiles.write(tx, encode(journal));
    }

    public static Journal read(Path snapshotRoot) throws IOException {
        if (snapshotRoot == null) {
            return null;
        }
        Path tx = path(snapshotRoot);
        if (!Files.exists(tx, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        if (Files.isSymbolicLink(tx) || !Files.isRegularFile(tx, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("unsafe extra-file restore transaction journal: " + tx);
        }
        long size = Files.size(tx);
        if (size > MAX_BYTES) {
            throw new IOException("extra-file restore transaction journal is too large");
        }
        try (InputStream in = Files.newInputStream(tx, LinkOption.NOFOLLOW_LINKS)) {
            return decode(in.readNBytes(MAX_BYTES + 1));
        }
    }

    public static void delete(Path snapshotRoot) throws IOException {
        if (snapshotRoot == null) {
            return;
        }
        Files.deleteIfExists(path(snapshotRoot));
    }

    /** Returns all object SHA-256 hashes needed by an unfinished restore transaction. */
    public static Set<String> referencedHashes(Path snapshotRoot) throws IOException {
        Journal journal = read(snapshotRoot);
        if (journal == null) {
            return Set.of();
        }
        Set<String> hashes = new LinkedHashSet<>();
        for (Op op : journal.ops()) {
            if (op.kind() == OpKind.PUT && !op.sha256().isEmpty()) {
                hashes.add(op.sha256());
            }
        }
        return Collections.unmodifiableSet(hashes);
    }

    private static byte[] encode(Journal journal) throws IOException {
        ByteArrayOutputStream bodyBytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bodyBytes)) {
            out.write(MAGIC);
            out.writeInt(VERSION);
            out.writeUTF(journal.worldDir());
            out.writeUTF(journal.slot());
            out.writeInt(journal.generation());
            out.writeUTF(journal.manifestDigest());
            out.writeUTF(journal.expectedFingerprint());
            writeStrings(out, journal.extensions());
            writeStrings(out, journal.excludes());
            out.writeInt(journal.skipped());
            out.writeInt(journal.unchanged());
            out.writeInt(journal.completedOps());
            out.writeInt(journal.ops().size());
            for (Op op : journal.ops()) {
                out.writeByte(op.kind().ordinal());
                out.writeUTF(op.path());
                out.writeLong(op.length());
                out.writeUTF(op.sha256());
                out.writeLong(op.compressedLength());
            }
        }
        byte[] body = bodyBytes.toByteArray();
        byte[] hash = sha256().digest(body);
        ByteArrayOutputStream result = new ByteArrayOutputStream(body.length + hash.length);
        result.write(body);
        result.write(hash);
        return result.toByteArray();
    }

    private static Journal decode(byte[] bytes) throws IOException {
        if (bytes.length < MAGIC.length + Integer.BYTES + 32 || bytes.length > MAX_BYTES) {
            throw new IOException("corrupt extra-file restore transaction journal length");
        }
        int bodyLen = bytes.length - 32;
        byte[] body = java.util.Arrays.copyOf(bytes, bodyLen);
        byte[] savedHash = java.util.Arrays.copyOfRange(bytes, bodyLen, bytes.length);
        if (!MessageDigest.isEqual(sha256().digest(body), savedHash)) {
            throw new IOException("corrupt extra-file restore transaction journal checksum");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(body))) {
            byte[] magic = in.readNBytes(MAGIC.length);
            if (!java.util.Arrays.equals(magic, MAGIC) || in.readInt() != VERSION) {
                throw new IOException("unsupported extra-file restore transaction journal version");
            }
            String worldDir = in.readUTF();
            String slot = in.readUTF();
            int generation = in.readInt();
            String manifestDigest = in.readUTF();
            String expectedFingerprint = in.readUTF();
            List<String> extensions = readStrings(in);
            List<String> excludes = readStrings(in);
            int skipped = in.readInt();
            int unchanged = in.readInt();
            int completedOps = in.readInt();
            int opCount = in.readInt();
            if (worldDir.isEmpty() || !VaultPaths.isValidSnapshotName(slot) || generation < 1
                    || skipped < 0 || unchanged < 0 || completedOps < 0
                    || opCount < 0 || opCount > MAX_OPS || completedOps > opCount) {
                throw new IOException("corrupt extra-file restore transaction journal header");
            }
            List<Op> ops = new ArrayList<>(opCount);
            for (int i = 0; i < opCount; i++) {
                int kindOrdinal = in.readUnsignedByte();
                if (kindOrdinal >= OpKind.values().length) {
                    throw new IOException("invalid transaction op kind");
                }
                OpKind kind = OpKind.values()[kindOrdinal];
                String path = in.readUTF();
                long length = in.readLong();
                String hash = in.readUTF();
                long compressedLength = in.readLong();
                if (path.isEmpty() || length < 0 || compressedLength < 0) {
                    throw new IOException("corrupt transaction op entry: " + path);
                }
                if (kind == OpKind.PUT && !hash.matches("[0-9a-f]{64}")) {
                    throw new IOException("corrupt PUT hash in transaction journal: " + path);
                }
                ops.add(new Op(kind, path, length, hash, compressedLength));
            }
            if (in.available() != 0) {
                throw new IOException("trailing bytes in extra-file restore transaction journal");
            }
            return new Journal(worldDir, slot, generation, manifestDigest, expectedFingerprint,
                    extensions, excludes, skipped, unchanged, completedOps,
                    Collections.unmodifiableList(ops));
        } catch (RuntimeException e) {
            throw new IOException("corrupt extra-file restore transaction journal", e);
        }
    }

    private static void writeStrings(DataOutputStream out, List<String> values) throws IOException {
        out.writeInt(values.size());
        for (String value : values) {
            out.writeUTF(value);
        }
    }

    private static List<String> readStrings(DataInputStream in) throws IOException {
        int size = in.readInt();
        if (size < 0 || size > 10_000) {
            throw new IOException("invalid rule count in transaction journal");
        }
        List<String> out = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            out.add(in.readUTF());
        }
        return Collections.unmodifiableList(out);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
