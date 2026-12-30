// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ocr;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.function.LongPredicate;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Recognition results keyed by the SHA-256 of the file's bytes plus the route variant, so exporting
 * the layout Word and then the searchable PDF of the same scan recognizes (and bills) it once.
 * Stored gzip-compressed on the local disk beside project storage; holds recognized text, i.e. the
 * same content the user already keeps in that project. Oldest entries go first beyond the cap.
 * Every failure to read or store is a cache miss, never an error.
 *
 * <p>An entry can serve several cases, so each one that uses it is written down as an empty file
 * {@code used-by/<project id>/<entry name>}; an entry goes with the last case that uses it
 * (dev-board#3063). Entries of earlier versions carry no such record until a case uses them again.
 */
public class OcrResultCache {

    private static final Pattern VARIANT = Pattern.compile("[a-z0-9-]{1,32}");
    private static final Pattern PROJECT = Pattern.compile("[1-9]\\d{0,17}");
    private static final String ENTRY = ".json.gz";
    /** Entries nobody is known to use are kept this long after their last use: recognizing again may cost money. */
    static final Duration UNCLAIMED = Duration.ofDays(30);
    /** No single write takes this long: what is older was left by a process that ended. */
    private static final Duration HALF_WRITTEN = Duration.ofDays(1);

    private final Path dir;
    private final Path usedBy;
    private final int maxEntries;

    public OcrResultCache(Path dir, int maxEntries) {
        this.dir = dir;
        this.usedBy = dir.resolve("used-by");
        this.maxEntries = Math.max(1, maxEntries);
    }

    public String get(long projectId, byte[] content, String variant) {
        return read(projectId, file(content, variant));
    }

    private synchronized String read(long projectId, Path file) {
        try {
            if (!Files.isRegularFile(file)) return null;
            String value;
            try (var in = new GZIPInputStream(Files.newInputStream(file))) {
                value = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            try {
                Files.setLastModifiedTime(file, FileTime.from(Instant.now()));
                claim(projectId, file);
            } catch (IOException e) {
                // still a hit; the case is written down on its next use
            }
            return value;
        } catch (Exception e) {
            return null;
        }
    }

    public void put(long projectId, byte[] content, String variant, String value) {
        store(projectId, file(content, variant), value);
    }

    private synchronized void store(long projectId, Path file, String value) {
        Path temp = null;
        try {
            // first who uses it, then the text: text that belongs to nobody would outlive its case
            claim(projectId, file);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (var out = new GZIPOutputStream(bytes)) {
                out.write(value.getBytes(StandardCharsets.UTF_8));
            }
            temp = Files.createTempFile(dir, "put-", ".tmp");
            Files.write(temp, bytes.toByteArray());
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            temp = null;
            evict();
        } catch (Exception ignored) {
            // a cache that cannot be written only costs a future re-recognition
        } finally {
            if (temp != null) try { Files.deleteIfExists(temp); } catch (IOException ignored) { /* the sweep removes it */ }
        }
    }

    /** The case is gone: drops what no other case uses. On failure the record stays, so calling it again finishes the job. */
    public synchronized void release(long projectId) throws IOException {
        Path mine = usedBy.resolve(Long.toString(projectId));
        if (!Files.isDirectory(mine, LinkOption.NOFOLLOW_LINKS)) return;
        IOException failure = null;
        for (Path mark : list(mine)) {
            try {
                Path entry = dir.resolve(mark.getFileName());
                if (marks(entry).size() <= 1) Files.deleteIfExists(entry);
                Files.deleteIfExists(mark);
            } catch (IOException e) {
                failure = e;
            }
        }
        if (failure != null) throw failure;
        Files.deleteIfExists(mine);
    }

    /** Drops entries whose cases are all gone, and entries of unknown origin unused for {@link #UNCLAIMED}. */
    public synchronized void sweep(LongPredicate caseExists) throws IOException {
        if (!Files.isDirectory(dir)) return;
        List<Long> gone = new ArrayList<>(); // asked for all of them before anything is deleted
        for (Path project : projects()) {
            long id = Long.parseLong(project.getFileName().toString());
            if (!caseExists.test(id)) gone.add(id);
        }
        IOException failure = null;
        for (long id : gone) {
            try {
                release(id);
            } catch (IOException e) {
                failure = e;
            }
        }
        for (Path file : list(dir)) {
            String name = file.getFileName().toString();
            try {
                boolean entry = name.endsWith(ENTRY);
                if (!entry && !(name.startsWith("put-") && name.endsWith(".tmp"))) continue;
                if (Files.getLastModifiedTime(file).toInstant().isAfter(Instant.now().minus(entry ? UNCLAIMED : HALF_WRITTEN))) continue;
                if (!entry || marks(file).isEmpty()) Files.deleteIfExists(file);
            } catch (NoSuchFileException e) {
                // gone already
            } catch (IOException e) {
                failure = e;
            }
        }
        if (failure != null) throw failure;
    }

    private void claim(long projectId, Path entry) throws IOException {
        Path mark = usedBy.resolve(Long.toString(projectId)).resolve(entry.getFileName());
        if (Files.exists(mark)) return;
        Files.createDirectories(mark.getParent());
        Files.write(mark, new byte[0]);
    }

    /** One per case that uses the entry. */
    private List<Path> marks(Path entry) throws IOException {
        return projects().stream().map(project -> project.resolve(entry.getFileName())).filter(Files::exists).toList();
    }

    private List<Path> projects() throws IOException {
        if (!Files.isDirectory(usedBy, LinkOption.NOFOLLOW_LINKS)) return List.of();
        return list(usedBy).stream().filter(p -> PROJECT.matcher(p.getFileName().toString()).matches()).toList();
    }

    private static List<Path> list(Path directory) throws IOException {
        try (var files = Files.list(directory)) {
            return files.toList();
        }
    }

    /** Drops the results for a file with this SHA-256 that no case is written down for; the others go with {@link #release}. */
    public synchronized void forget(String sha256) {
        try {
            if (!Files.isDirectory(dir)) return;
            try (var files = Files.newDirectoryStream(dir, sha256 + "-*.json.gz")) {
                for (Path file : files) if (marks(file).isEmpty()) Files.deleteIfExists(file);
            }
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private Path file(byte[] content, String variant) {
        if (variant == null || !VARIANT.matcher(variant).matches())
            throw new IllegalArgumentException("invalid cache variant");
        try {
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
            return dir.resolve(hash + "-" + variant + ENTRY);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void evict() throws IOException {
        List<Path> entries = list(dir).stream().filter(p -> p.getFileName().toString().endsWith(ENTRY))
                .sorted(Comparator.comparingLong(p -> {
                    try { return Files.getLastModifiedTime(p).toMillis(); } catch (Exception e) { return 0L; }
                })).toList();
        for (int i = 0; i < entries.size() - maxEntries; i++) {
            Files.deleteIfExists(entries.get(i));
            for (Path mark : marks(entries.get(i))) {
                Files.deleteIfExists(mark);
                try { Files.deleteIfExists(mark.getParent()); } catch (DirectoryNotEmptyException e) { /* the case uses others */ }
            }
        }
    }
}
