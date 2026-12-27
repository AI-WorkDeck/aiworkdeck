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
                Snapshot existing;
                try { existing = snapshot(identity); }
                catch (IOException damaged) {
                    Path entry = directory(identity);
                    if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                        Files.move(entry, root.resolve(".damaged-" + entry.getFileName() + "-" + java.util.UUID.randomUUID()), StandardCopyOption.ATOMIC_MOVE);
                        forceDirectory(root);
                    }
                    throw new IOException("ORIGINAL_STORE_DAMAGED", damaged);
                }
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
                // Every writer holds this same process/file lock until its staging directory is gone.
                // A staging directory found after acquiring it belongs to an interrupted writer.
                try (var paths = Files.walk(root)) {
                    for (Path pending : paths.filter(p -> p.getFileName().toString().startsWith(".pending-")).toList()) {
                        if (!Files.isDirectory(pending, LinkOption.NOFOLLOW_LINKS)) continue;
                        try (var children = Files.walk(pending)) {
                            for (Path child : children.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(child);
                        }
                    }
                }
                return action.run();
            }
        }
    }

    Path root() { return root; }

    void requireCapacity(long incoming, long replacing) throws IOException {
        long used = 0;
        // Published originals, quarantined evidence, drafts and input records share the budget.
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

    public record Entry(String id, String kind, long size, String keptAt, String version) {}
    public java.util.List<Entry> entries(String identity) throws IOException {
        return locked(() -> {
            var result = new java.util.ArrayList<Entry>();
            try (var paths = Files.list(root)) {
                for (Path path : paths.toList()) if (belongs(identity, path.getFileName().toString()) && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    Path bytes = path.resolve("original.bin");
                    if (!Files.isRegularFile(bytes, LinkOption.NOFOLLOW_LINKS)) continue;
                    var attributes = Files.readAttributes(bytes, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    result.add(new Entry(path.getFileName().toString(), path.getFileName().toString().startsWith(".damaged-") ? "damaged" : "original",
                            attributes.size(), attributes.lastModifiedTime().toInstant().toString(), entryVersion(path)));
                }
            }
            return java.util.List.copyOf(result);
        });
    }
    public boolean delete(String identity, String id, String expectedVersion) throws IOException {
        return locked(() -> {
            if (!belongs(identity, id)) throw new IOException("ORIGINAL_NOT_FOUND");
            Path path = root.resolve(id);
            if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || !entryVersion(path).equals(expectedVersion)) return false;
            try (var files = Files.list(path)) {
                var children = files.toList();
                if (children.stream().anyMatch(p -> !java.util.Set.of("original.bin", "original.properties").contains(p.getFileName().toString())))
                    throw new IOException("ORIGINAL_STORE_DAMAGED");
                for (Path child : children) Files.delete(child);
            }
            Files.delete(path); forceDirectory(root); return true;
        });
    }
    private boolean belongs(String identity, String id) {
        String name = directory(identity).getFileName().toString();
        return id != null && (id.equals(name) || id.matches("\\.damaged-" + name + "-[0-9a-f-]{36}"));
    }
    private String entryVersion(Path path) throws IOException {
        var a = Files.readAttributes(path.resolve("original.bin"), java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        return HexFormat.of().formatHex(sha256().digest((a.fileKey() + ":" + a.creationTime() + ":" + a.lastModifiedTime() + ":" + a.size()).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    public record Restoration(long actorId, String name, String at, String originalSha256) {}
    public void noteRestoration(String identity, Restoration value) throws IOException {
        locked(() -> {
            var properties = new Properties(); properties.setProperty("actorId", Long.toString(value.actorId()));
            properties.setProperty("name", value.name()); properties.setProperty("at", value.at()); properties.setProperty("sha256", value.originalSha256());
            try (var channel = FileChannel.open(root.resolve(".restored-" + directory(identity).getFileName()), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                properties.store(Channels.newOutputStream(channel), null); channel.force(true);
            }
            forceDirectory(root); return null;
        });
    }
    public Restoration restoration(String identity) throws IOException {
        Path path = root.resolve(".restored-" + directory(identity).getFileName());
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null;
        var properties = new Properties();
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) { properties.load(input); }
        try { return new Restoration(Long.parseLong(properties.getProperty("actorId")), properties.getProperty("name"), properties.getProperty("at"), properties.getProperty("sha256")); }
        catch (RuntimeException invalid) { return null; }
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
        if (System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows")) return;
        try (var channel = FileChannel.open(path, StandardOpenOption.READ)) { channel.force(true); }
    }
}
