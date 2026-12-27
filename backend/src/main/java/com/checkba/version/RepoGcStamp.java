// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Remembers what a repository looked like after its last repack, so the nightly job can leave it alone while nothing
 * changed (dev-board#2792). Compared are the branches, the pack files and the loose objects; no content is read.
 *
 * <p>JGit deletes some leftovers only after a waiting time: a replaced pack after an hour, an unreachable loose object
 * after two weeks. While any are left, the stamp also carries the moment from which one more repack is due.
 */
final class RepoGcStamp {
    private static final String FILE = "awd-gc-stamp";
    private static final Duration REPLACED_PACK_WAIT = Duration.ofHours(1);     // gc.prunePackExpire default
    private static final Duration LOOSE_OBJECT_WAIT = Duration.ofDays(15);      // gc.pruneExpire default + 1 day

    private RepoGcStamp() {}

    static boolean isCurrent(Repository repo, Instant now) throws IOException {
        Path file = file(repo);
        if (!Files.isRegularFile(file)) return false;
        List<String> lines = Files.readAllLines(file);
        if (lines.size() != 2 || !lines.get(0).equals(fingerprint(repo))) return false;
        try {
            return now.toEpochMilli() < Long.parseLong(lines.get(1));
        } catch (NumberFormatException damaged) {
            return false;
        }
    }

    /** Call only after a successful repack. {@code packsBefore} comes from {@link #packs} right before it. */
    static void write(Repository repo, Map<String, String> packsBefore, Instant now) throws IOException {
        long recheckAt = Long.MAX_VALUE;
        if (!looseObjects(repo).isEmpty()) recheckAt = now.plus(LOOSE_OBJECT_WAIT).toEpochMilli();
        // A pack the repack did not write is one that was replaced but is still too young to delete.
        if (packs(repo).entrySet().stream().anyMatch(p -> p.getValue().equals(packsBefore.get(p.getKey())))) {
            recheckAt = now.plus(REPLACED_PACK_WAIT).toEpochMilli();
        }
        Path file = file(repo);
        Path temporary = file.resolveSibling(FILE + ".tmp");
        Files.writeString(temporary, fingerprint(repo) + "\n" + recheckAt + "\n");
        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
    }

    /** Pack file name to size and write time. */
    static Map<String, String> packs(Repository repo) throws IOException {
        Map<String, String> packs = new TreeMap<>();
        Path dir = repo.getDirectory().toPath().resolve("objects").resolve("pack");
        if (!Files.isDirectory(dir)) return packs;
        try (var files = Files.newDirectoryStream(dir, "*.pack")) {
            for (Path f : files) packs.put(f.getFileName().toString(), Files.size(f) + " " + Files.getLastModifiedTime(f));
        }
        return packs;
    }

    private static List<String> looseObjects(Repository repo) throws IOException {
        List<String> names = new ArrayList<>();
        Path objects = repo.getDirectory().toPath().resolve("objects");
        try (var dirs = Files.newDirectoryStream(objects, "[0-9a-f][0-9a-f]")) {
            for (Path dir : dirs) {
                try (var files = Files.newDirectoryStream(dir)) {
                    for (Path f : files) names.add(dir.getFileName() + "/" + f.getFileName());
                }
            }
        }
        names.sort(null);
        return names;
    }

    private static String fingerprint(Repository repo) throws IOException {
        List<String> state = new ArrayList<>();
        Ref head = repo.exactRef(Constants.HEAD);
        if (head != null) state.add("HEAD " + head.getTarget().getName() + " " + head.getObjectId());
        for (Ref ref : repo.getRefDatabase().getRefs()) state.add(ref.getName() + " " + ref.getObjectId());
        state.sort(null);
        packs(repo).forEach((name, sizeAndTime) -> state.add(name + " " + sizeAndTime));
        state.addAll(looseObjects(repo));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(String.join("\n", state).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Path file(Repository repo) {
        return repo.getDirectory().toPath().resolve(FILE);
    }
}
