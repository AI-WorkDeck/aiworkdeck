// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.objects;

import com.checkba.storage.ProjectStorageResolver;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/** Immutable, project-scoped snapshots. Cloud backup is a separate, opt-in consumer. */
@Component
public class LocalVersionObjectStore {
    public record ObjectRef(String sha256, long size) {
        public ObjectRef {
            if (sha256 == null || !sha256.matches("[0-9a-f]{64}") || size < 0) {
                throw new IllegalArgumentException("Invalid version object reference");
            }
        }
    }

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(LocalVersionObjectStore.class);

    /** How often a file is read again because another program changed it meanwhile (dev-board#2913). */
    private static final int COPY_ATTEMPTS = 3;
    interface FileOpener { InputStream open(Path file) throws IOException; }
    /** {@code fileKey} is null where the system has none; then it is equal on both sides and does not count. */
    private record FileState(long size, java.nio.file.attribute.FileTime modified, Object fileKey) {
        static FileState of(Path file) throws IOException {
            var now = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class);
            return new FileState(now.size(), now.lastModifiedTime(), now.fileKey());
        }
    }
    private interface Check { boolean accepts(ObjectRef written) throws IOException; }

    private final ProjectStorageResolver storage;
    private FileCloner cloner = FileCloner.SYSTEM;
    private FileOpener opener = Files::newInputStream;

    public LocalVersionObjectStore(ProjectStorageResolver storage) { this.storage = storage; }

    public Path path(long projectId, String sha256) {
        return path(storage.globalRoot(), projectId, sha256);
    }

    /** Shared with the desktop core's read-only check of an existing version. */
    public static Path path(Path storageRoot, long projectId, String sha256) {
        new ObjectRef(sha256, 0);
        if (projectId < 0) throw new IllegalArgumentException("Invalid project id");
        Path root = storageRoot.toAbsolutePath().normalize().resolve("version-objects").resolve("project-" + projectId);
        Path resolved = root.resolve("sha256").resolve(sha256.substring(0, 2)).resolve(sha256).normalize();
        if (!resolved.startsWith(root)) throw new IllegalArgumentException("Invalid version object path");
        return resolved;
    }

    public Path projectRoot(long projectId) {
        if (projectId < 0) throw new IllegalArgumentException("Invalid project id");
        Path base = storage.globalRoot().toAbsolutePath().normalize();
        Path root = base.resolve("version-objects").resolve("project-" + projectId).normalize();
        if (!root.startsWith(base)) throw new IllegalArgumentException("Invalid project id");
        return root;
    }

    public InputStream open(long projectId, String sha256) throws IOException {
        Path object = path(projectId, sha256);
        requireRegular(object);
        return Files.newInputStream(object);
    }

    public ObjectRef put(long projectId, InputStream source) throws IOException {
        return write(projectId, null, source, written -> true);
    }

    public void importObject(long projectId, ObjectRef expected, InputStream source) throws IOException {
        write(projectId, expected, source, written -> true);
    }

    /**
     * Stores the current state of a project file. Where the system can clone it, the snapshot takes no extra disk
     * space until the file changes (dev-board#2792); otherwise it is copied.
     *
     * <p>A copy takes time, and a program that rewrites the file meanwhile would leave old bytes at the start and new
     * ones at the end, with a checksum that fits (dev-board#2913). So size, time of change and file identity are
     * compared before and after, and the file is opened here, after the first look: git has already read part of the
     * stream it holds. Then the file is read a second time and must give the same bytes, because a program can put the
     * time back. This is no lock and no snapshot: a writer that stands still half way through both readings, or that
     * goes back and forth in step with them, cannot be seen from outside.
     */
    ObjectRef putFile(long projectId, Path file) throws IOException {
        ObjectRef cloned = putClone(projectId, file);
        if (cloned != null) return cloned;
        for (int attempt = 1; attempt <= COPY_ATTEMPTS; attempt++) {
            try {
                FileState before = FileState.of(file);
                try (InputStream source = opener.open(file)) {
                    ObjectRef copied = write(projectId, null, source,
                            written -> written.size() == before.size()
                                    && before.equals(FileState.of(file))
                                    && written.equals(fingerprintOf(file))
                                    && before.equals(FileState.of(file)));
                    if (copied != null) return copied;
                }
            } catch (java.nio.file.NoSuchFileException e) {
                // Some programs save by removing the file and writing it again: also a change.
            }
            log.info("File changed while it was copied into the version history: project={}, attempt={}", projectId, attempt);
        }
        throw com.checkba.version.VersionException.fileChanging(file.getFileName().toString());
    }

    private ObjectRef fingerprintOf(Path file) throws IOException {
        try (InputStream again = opener.open(file)) { return fingerprint(again); }
    }

    /** Any problem returns null: the copy that follows either works or reports the error. */
    private ObjectRef putClone(long projectId, Path file) {
        Path temporary = null;
        try {
            Path root = objectsRoot(projectId);
            requireSafeParents(root);
            Files.createDirectories(root);
            temporary = root.resolve(".incoming-" + java.util.UUID.randomUUID() + ".tmp");
            if (!cloner.clone(file, temporary)) return null;
            // The name comes from the clone itself. The original may already have changed again.
            ObjectRef actual;
            try (InputStream in = Files.newInputStream(temporary, LinkOption.NOFOLLOW_LINKS)) { actual = fingerprint(in); }
            markClones(projectId);
            String clone = fileId(temporary);
            publish(projectId, temporary, actual);
            if (clone.equals(fileId(path(projectId, actual.sha256())))) recordShared(projectId, actual, file);
            return actual;
        } catch (IOException | RuntimeException e) {
            log.debug("Version object is copied, not cloned: project={}", projectId, e);
            return null;
        } finally {
            if (temporary != null) {
                try { Files.deleteIfExists(temporary); }
                catch (IOException e) { log.warn("Temporary clone was not removed: project={}", projectId, e); }
            }
        }
    }

    /** True when objects may share disk space with project files, so {@link #usageBytes} is an upper limit. */
    public boolean hasClones(long projectId) {
        return Files.exists(cloneMarker(projectId), LinkOption.NOFOLLOW_LINKS);
    }

    /** Comes before the first clone gets its place, and is never taken back: a number too careful is no harm. */
    void markClones(long projectId) throws IOException {
        if (!hasClones(projectId)) Files.createFile(cloneMarker(projectId));
    }

    /**
     * Remembers which object shares its space with which project file, so "free up space" does not offer it again.
     * Only a hint: when either file is replaced, or the storage folder is copied elsewhere, the line no longer matches.
     */
    void recordShared(long projectId, ObjectRef object, Path file) throws IOException {
        Files.writeString(cloneMarker(projectId), sharedLine(projectId, object, file) + "\n",
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
    }

    java.util.Set<String> sharedLines(long projectId) throws IOException {
        return hasClones(projectId) ? new java.util.HashSet<>(Files.readAllLines(cloneMarker(projectId))) : java.util.Set.of();
    }

    String sharedLine(long projectId, ObjectRef object, Path file) throws IOException {
        return object.sha256() + " " + fileId(path(projectId, object.sha256())) + " " + fileId(file);
    }

    private static String fileId(Path file) throws IOException {
        return String.valueOf(Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS).fileKey());
    }

    FileCloner cloner() { return cloner; }

    /**
     * Old copies that "free up space" keeps until everything has been checked (dev-board#2792). They are outside
     * sha256/, so {@link #list} and the cloud backup never take them for objects, and {@link #usageBytes} skips them.
     */
    Path keptRoot(long projectId) { return projectRoot(projectId).resolve("replaced"); }

    private Path cloneMarker(long projectId) { return projectRoot(projectId).resolve("has-clones"); }

    public Path objectsRoot(long projectId) { return projectRoot(projectId).resolve("sha256"); }

    void setClonerForTest(FileCloner cloner) { this.cloner = cloner; }

    void setOpenerForTest(FileOpener opener) { this.opener = opener; }

    /** @return null, and nothing is stored, when {@code check} refuses what was written. */
    private ObjectRef write(long projectId, ObjectRef expected, InputStream source, Check check) throws IOException {
        Path root = path(projectId, "0".repeat(64)).getParent().getParent();
        requireSafeParents(root);
        Files.createDirectories(root);
        Path temporary = Files.createTempFile(root, ".incoming-", ".tmp");
        try {
            MessageDigest digest = digest();
            long size = 0;
            try (OutputStream out = Files.newOutputStream(temporary)) {
                byte[] buffer = new byte[64 * 1024];
                int n;
                while ((n = source.read(buffer)) != -1) {
                    size += n;
                    if (expected != null && size > expected.size()) throw new IOException("Version object size mismatch");
                    digest.update(buffer, 0, n);
                    out.write(buffer, 0, n);
                }
            }
            ObjectRef actual = new ObjectRef(HexFormat.of().formatHex(digest.digest()), size);
            if (expected != null && !expected.equals(actual)) throw new IOException("Version object checksum mismatch");
            if (!check.accepts(actual)) return null;
            publish(projectId, temporary, actual);
            return actual;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /** Gives a complete, hashed temporary file its final name in one step. A crash before it leaves no object. */
    private void publish(long projectId, Path temporary, ObjectRef actual) throws IOException {
        try (var channel = java.nio.channels.FileChannel.open(temporary, java.nio.file.StandardOpenOption.WRITE)) {
            channel.force(true);
        }
        Path destination = path(projectId, actual.sha256());
        requireSafeParents(destination.getParent());
        Files.createDirectories(destination.getParent());
        boolean publish = true;
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            requireRegular(destination);
            try { verify(projectId, actual); publish = false; }
            catch (IOException corrupt) { /* Verified incoming bytes can repair a damaged local cache. */ }
        }
        if (publish) {
            try {
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    public void verify(long projectId, ObjectRef object) throws IOException {
        Path file = path(projectId, object.sha256());
        requireRegular(file);
        if (Files.size(file) != object.size()) throw new IOException("Version object size mismatch");
        try (InputStream in = Files.newInputStream(file)) {
            if (!fingerprint(in).equals(object)) throw new IOException("Version object checksum mismatch");
        }
    }

    public List<ObjectRef> list(long projectId) throws IOException {
        Path root = path(projectId, "0".repeat(64)).getParent().getParent();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return List.of();
        List<ObjectRef> result = new ArrayList<>();
        try (var paths = Files.walk(root, 2)) {
            for (Path file : paths.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).toList()) {
                String name = file.getFileName().toString();
                if (name.matches("[0-9a-f]{64}") && file.equals(path(projectId, name))) {
                    result.add(new ObjectRef(name, Files.size(file)));
                }
            }
        }
        return List.copyOf(result);
    }

    public List<Long> projectIds() throws IOException {
        Path root = storage.globalRoot().resolve("version-objects");
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return List.of();
        try (var paths = Files.list(root)) {
            return paths.filter(p -> Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS))
                    .map(p -> p.getFileName().toString()).filter(n -> n.matches("project-[0-9]+"))
                    .map(n -> Long.parseLong(n.substring(8))).toList();
        }
    }

    public long usageBytes(long projectId) throws IOException {
        Path root = path(projectId, "0".repeat(64)).getParent().getParent().getParent();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return 0;
        long total = 0;
        Path kept = keptRoot(projectId);
        try (var paths = Files.walk(root)) {
            for (Path file : paths.filter(p -> !p.startsWith(kept)).filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).toList()) {
                total = Math.addExact(total, Files.size(file));
            }
        }
        return total;
    }

    /**
     * Only used by an explicit project/history deletion or failed-clone compensation.
     * dev-board#2028: the project's cloud copies (file cloud backup) must go too. A marker is written first, so
     * the backup worker purges them even if this process stops halfway or the cloud is unreachable right now.
     */
    public void deleteProject(long projectId) throws IOException {
        Path root = path(projectId, "0".repeat(64)).getParent().getParent().getParent();
        requireSafeParents(root);
        Path marker = cloudPurgeDir().resolve(Long.toString(projectId));
        Files.createDirectories(marker.getParent());
        if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) Files.createFile(marker);
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }

    /** Projects whose deleted history still has to be removed from the cloud backup (dev-board#2028). */
    public List<Long> pendingCloudPurges() throws IOException {
        Path dir = cloudPurgeDir();
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return List.of();
        try (var paths = Files.list(dir)) {
            return paths.map(p -> p.getFileName().toString()).filter(n -> n.matches("[0-9]{1,18}"))
                    .map(Long::parseLong).sorted().toList();
        }
    }

    public void clearCloudPurge(long projectId) throws IOException {
        if (projectId < 0) throw new IllegalArgumentException("Invalid project id");
        Files.deleteIfExists(cloudPurgeDir().resolve(Long.toString(projectId)));
    }

    /** Sibling of the project-N folders; its name never matches project-[0-9]+, so it is not a project. */
    private Path cloudPurgeDir() {
        return storage.globalRoot().toAbsolutePath().normalize().resolve("version-objects").resolve(".cloud-purge");
    }

    public static ObjectRef fingerprint(InputStream source) throws IOException {
        MessageDigest digest = digest();
        long size = 0;
        byte[] buffer = new byte[64 * 1024];
        int n;
        while ((n = source.read(buffer)) != -1) {
            digest.update(buffer, 0, n);
            size += n;
        }
        return new ObjectRef(HexFormat.of().formatHex(digest.digest()), size);
    }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private void requireRegular(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Version object is unavailable");
        requireSafeParents(path.getParent());
    }

    void requireSafeParents(Path directory) throws IOException {
        for (Path p = directory; p != null && !p.equals(storage.globalRoot()); p = p.getParent()) {
            if (Files.isSymbolicLink(p)) throw new IOException("Version object path is a symbolic link");
        }
    }
}
