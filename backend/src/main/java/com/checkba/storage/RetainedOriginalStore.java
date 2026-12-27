// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.storage;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Properties;

/** Immutable first originals. No expiry, eviction, or automatic deletion of published entries. */
public final class RetainedOriginalStore {
    public static final long DEFAULT_BUDGET = 5L * 1024 * 1024 * 1024;
    private static final Object PROCESS_LOCK = new Object();
    private final Path root;
    private final long budget;

    public record Snapshot(long size, String sha256, String keptAt) {}

    public RetainedOriginalStore(Path root, long budget) {
        this.root = root.toAbsolutePath().normalize();
        this.budget = budget;
    }

    public static RetainedOriginalStore forProject(Path storageRoot, long projectId) {
        if (projectId <= 0) throw new IllegalArgumentException("A project identity is required");
        return new RetainedOriginalStore(storageRoot.resolve("retained-originals").resolve(Long.toString(projectId)), DEFAULT_BUDGET);
    }

    /** Call under the content publication lock, before replacing any source bytes. */
    public Snapshot retain(String identity, Path source) throws IOException {
        return locked(() -> {
                Snapshot existing = snapshot(identity);
                if (existing != null) { forceDirectory(root); return existing; }
                if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) throw new IOException("ORIGINAL_SOURCE_UNAVAILABLE");
                long size = Files.size(source);
                requireCapacity(size, 0);
                Path pending = Files.createTempDirectory(root, ".pending-");
                try {
                    Path bytes = pending.resolve("original.bin");
                    try (var input = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS);
                         var output = FileChannel.open(bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                        input.transferTo(Channels.newOutputStream(output));
                        output.force(true);
                    }
                    Snapshot saved = new Snapshot(Files.size(bytes), digest(bytes), Instant.now().toString());
                    if (saved.size() != size || !saved.sha256().equals(digest(source)))
                        throw new IOException("ORIGINAL_SOURCE_CHANGED");
                    var metadata = new Properties();
                    metadata.setProperty("identity", identity);
                    metadata.setProperty("size", Long.toString(saved.size()));
                    metadata.setProperty("sha256", saved.sha256());
                    metadata.setProperty("keptAt", saved.keptAt());
                    try (var output = FileChannel.open(pending.resolve("original.properties"),
                            StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                        metadata.store(Channels.newOutputStream(output), null);
                        output.force(true);
                    }
                    forceDirectory(pending);
                    Files.move(pending, directory(identity), StandardCopyOption.ATOMIC_MOVE);
                    forceDirectory(root);
                    return saved;
                } finally {
                    // Only this unpublished temporary copy; the source has not been replaced yet.
                    Files.deleteIfExists(pending.resolve("original.properties"));
                    Files.deleteIfExists(pending.resolve("original.bin"));
                    Files.deleteIfExists(pending);
                }
        });
    }

    @FunctionalInterface interface IOAction<T> { T run() throws IOException; }

    <T> T locked(IOAction<T> action) throws IOException {
        synchronized (PROCESS_LOCK) {
            Path ancestor = root;
            while (!Files.exists(ancestor, LinkOption.NOFOLLOW_LINKS)) ancestor = ancestor.getParent();
            Files.createDirectories(root);
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw new IOException("ORIGINAL_STORE_UNAVAILABLE");
            if (Files.getFileStore(root).supportsFileAttributeView("posix"))
                Files.setPosixFilePermissions(root, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
            for (Path directory = root; !directory.equals(ancestor); directory = directory.getParent()) forceDirectory(directory.getParent());
            forceDirectory(root);
            try (var channel = FileChannel.open(root.resolve(".lock"), StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS); var lock = channel.lock()) {
                return action.run();
            }
        }
    }

    Path root() { return root; }

    void requireCapacity(long incoming, long replacing) throws IOException {
        long used = 0;
        // Include unpublished copies left by a crashed process in the shared budget.
        try (var entries = Files.walk(root)) {
            for (Path entry : entries.filter(p -> p.getFileName().toString().equals("original.bin")).toList()) {
                if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) throw new IOException("ORIGINAL_STORE_UNAVAILABLE");
                used = Math.addExact(used, Files.size(entry));
            }
        }
        if (incoming > budget - used + replacing) throw new IOException("ORIGINAL_STORE_FULL");
    }

    public Snapshot snapshot(String identity) throws IOException {
        Path entry = directory(identity);
        if (!Files.exists(entry, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) throw new IOException("ORIGINAL_STORE_DAMAGED");
        var properties = new Properties();
        try (var input = Files.newInputStream(entry.resolve("original.properties"), LinkOption.NOFOLLOW_LINKS)) {
            properties.load(input);
        }
        try {
            if (!identity.equals(properties.getProperty("identity"))) throw new IOException("ORIGINAL_STORE_DAMAGED");
            var snapshot = new Snapshot(Long.parseLong(properties.getProperty("size")),
                    properties.getProperty("sha256"), properties.getProperty("keptAt"));
            Path bytes = entry.resolve("original.bin");
            Instant.parse(snapshot.keptAt());
            if (snapshot.size() != Files.size(bytes) || !digest(bytes).equals(snapshot.sha256()))
                throw new IOException("ORIGINAL_STORE_DAMAGED");
            return snapshot;
        } catch (RuntimeException error) {
            throw new IOException("ORIGINAL_STORE_DAMAGED", error);
        }
    }

    public InputStream open(String identity) throws IOException {
        if (snapshot(identity) == null) throw new IOException("ORIGINAL_NOT_FOUND");
        return Files.newInputStream(directory(identity).resolve("original.bin"), LinkOption.NOFOLLOW_LINKS);
    }

    private Path directory(String identity) {
        if (identity == null || identity.isBlank()) throw new IllegalArgumentException("A file identity is required");
        return root.resolve(HexFormat.of().formatHex(sha256().digest(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
    }

    static String digest(Path path) throws IOException {
        MessageDigest digest = sha256();
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[65536];
            int count;
            while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    static void forceDirectory(Path path) throws IOException {
        try (var channel = FileChannel.open(path, StandardOpenOption.READ)) { channel.force(true); }
    }
}
