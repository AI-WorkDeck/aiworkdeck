// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.version;

import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.storage.file.FileBasedConfig;
import org.eclipse.jgit.util.FS;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.InflaterInputStream;

/**
 * What is on disk at a project's version repository (dev-board#2536). Read-only: inspecting never writes.
 *
 * <p>"Initialised" means the main branch exists. A repository without it is either absent, an empty
 * repository that only waits to be completed (an interrupted first init), the team server's repository
 * waiting for the first push, or something we must not touch. Only {@link Kind#INCOMPLETE_EMPTY} may be
 * completed, and only in place: it has no commit, no ref of any kind, no reflog, no stash, an empty or
 * absent index, no pack and no loose commit or tag object.
 */
public record RepoState(Kind kind, String reason) {

    public enum Kind {
        /** No repository directory. */
        ABSENT,
        /** The main branch exists (ours, or one created by an older app version). */
        READY,
        /** Nothing in it but an empty layout: an interrupted first init. Completable in place. */
        INCOMPLETE_EMPTY,
        /** Team server: an empty repository prepared for the sharer's first push. Never given a commit of its own. */
        AWAITING_FIRST_PUSH,
        /** No main branch but something is there (refs, commits, stash, staged files, unreadable files). Left as is. */
        INCOMPLETE_UNSAFE
    }

    /** Written by {@code initEmptyForReceive}: an empty repository that is waiting for the first push. */
    static final String KEY_AWAITING_FIRST_PUSH = "awaitingFirstPush";

    /**
     * The exact names our own repair writes through (dev-board#2536 review). A crash can leave them behind; they are
     * recognised by name and content and finished or removed by the next repair. Any other stray file stays unsafe.
     * {@code HEAD} and {@code config} are written to these and moved into place; the first commit is staged into
     * {@code index.awd-repair} so the real {@code index} is never written until the main branch exists.
     */
    static final String REPAIR_HEAD = "HEAD.awd-repair";
    static final String REPAIR_CONFIG = "config.awd-repair";
    static final String REPAIR_INDEX = "index.awd-repair";
    static final String REPAIR_INDEX_LOCK = REPAIR_INDEX + ".lock";
    /** Same threshold as the stale index.lock rule in ProjectRepoService: a younger lock may be in use. */
    static final Duration STALE_LOCK_AGE = Duration.ofMinutes(5);

    /** Entries JGit's create() and our init write at the repository root. Anything else is not ours to complete. */
    private static final Set<String> KNOWN_ROOT = Set.of(
            "HEAD", "config", "description", "objects", "refs", "logs", "hooks", "info", "branches", "index", "packed-refs");

    static final List<String> OUR_LEFTOVERS = List.of(REPAIR_HEAD, REPAIR_CONFIG, REPAIR_INDEX, REPAIR_INDEX_LOCK);

    static RepoState inspect(Path gitDir, String mainBranch) {
        if (!Files.exists(gitDir, LinkOption.NOFOLLOW_LINKS)) return new RepoState(Kind.ABSENT, null);
        try {
            if (hasBranch(gitDir, mainBranch)) return new RepoState(Kind.READY, null);
            String problem = notPristine(gitDir, mainBranch);
            if (problem != null) return new RepoState(Kind.INCOMPLETE_UNSAFE, problem);
            return new RepoState(awaitingFirstPush(gitDir) ? Kind.AWAITING_FIRST_PUSH : Kind.INCOMPLETE_EMPTY, null);
        } catch (IOException | RuntimeException e) {
            return new RepoState(Kind.INCOMPLETE_UNSAFE, "unreadable: " + e.getMessage());
        }
    }

    /** The branch exists as a loose ref or as an entry in packed-refs (gc packs refs). */
    static boolean hasBranch(Path gitDir, String branch) {
        String name = "refs/heads/" + branch;
        if (Files.isRegularFile(gitDir.resolve(name), LinkOption.NOFOLLOW_LINKS)) return true;
        Path packed = gitDir.resolve("packed-refs");
        if (!Files.isRegularFile(packed, LinkOption.NOFOLLOW_LINKS)) return false;
        try {
            for (String line : Files.readAllLines(packed, StandardCharsets.UTF_8)) {
                if (line.isEmpty() || line.charAt(0) == '#' || line.charAt(0) == '^') continue;
                int space = line.indexOf(' ');
                if (space > 0 && line.substring(space + 1).trim().equals(name)) return true;
            }
            return false;
        } catch (IOException e) {
            return false;
        }
    }

    /** Null when the repository holds nothing but an empty layout; otherwise what was found. */
    private static String notPristine(Path gitDir, String mainBranch) throws IOException {
        if (Files.isSymbolicLink(gitDir)) return "repository path is a symbolic link";
        if (!Files.isDirectory(gitDir, LinkOption.NOFOLLOW_LINKS)) return "repository path is not a directory";
        try (Stream<Path> entries = Files.list(gitDir)) {
            for (Path entry : entries.toList()) {
                String name = entry.getFileName().toString();
                String leftover = ourLeftoverProblem(entry, name, mainBranch);
                if (leftover != null) {
                    if (leftover.isEmpty()) continue;   // ours, finished or removed by the repair
                    return leftover;
                }
                if (name.endsWith(".lock")) return "lock file " + name + " (something is writing, or a crash left it)";
                if (!KNOWN_ROOT.contains(name)) return "unexpected entry " + name;
                if (Files.isSymbolicLink(entry)) return "symbolic link " + name;
            }
        }
        String found = anyFile(gitDir.resolve("refs"));
        if (found != null) return "ref " + found;
        found = anyFile(gitDir.resolve("logs"));
        if (found != null) return "reflog " + found;
        found = anyFile(gitDir.resolve("branches"));
        if (found != null) return "legacy remote " + found;
        Path packed = gitDir.resolve("packed-refs");
        if (Files.exists(packed, LinkOption.NOFOLLOW_LINKS)) {
            for (String line : Files.readAllLines(packed, StandardCharsets.UTF_8)) {
                String t = line.trim();
                if (!t.isEmpty() && !t.startsWith("#")) return "packed ref " + t;
            }
        }
        Path head = gitDir.resolve("HEAD");
        if (Files.exists(head, LinkOption.NOFOLLOW_LINKS)) {
            String target = Files.readString(head, StandardCharsets.UTF_8).trim();
            if (!target.equals("ref: refs/heads/" + mainBranch)) return "HEAD is " + (target.startsWith("ref: ") ? target.substring(5) : "detached");
        }
        Path index = gitDir.resolve("index");
        if (Files.exists(index, LinkOption.NOFOLLOW_LINKS)) {
            try {
                if (DirCache.read(index.toFile(), FS.DETECTED).getEntryCount() > 0) return "staged files in the index";
            } catch (Exception e) {
                return "unreadable index";
            }
        }
        Path config = gitDir.resolve("config");
        if (Files.exists(config, LinkOption.NOFOLLOW_LINKS)) {
            try {
                new FileBasedConfig(config.toFile(), FS.DETECTED).load();
            } catch (Exception e) {
                return "corrupted config";
            }
        }
        return objectsProblem(gitDir.resolve("objects"));
    }

    /** The reason {@link #inspect} gives for our own staging lock while it is young enough to be in use. */
    static final String REPAIR_RUNNING = "lock file " + REPAIR_INDEX_LOCK + " (a repair may be running)";

    /** Our own staging lock is young: a repair may be running, or a crash a moment ago. Heals at {@link #STALE_LOCK_AGE}. */
    boolean repairMayBeRunning() {
        return kind == Kind.INCOMPLETE_UNSAFE && REPAIR_RUNNING.equals(reason);
    }

    /**
     * null = not one of our names; "" = our own leftover, safe for the repair to remove; otherwise why it is not.
     *
     * <p>A leftover is ours only if it is a regular file (no symlink, no directory) with the exact name and its content
     * is empty (a crash between creating and writing it; deleting it destroys nothing) or complete and valid as what we
     * write: HEAD exactly {@code ref: refs/heads/master}, a config that parses and has core.repositoryformatversion, a
     * staging index that reads as an index. Anything else (an unrelated INI, arbitrary text, a short HEAD) is not ours.
     * Our staging lock is ours once it is older than {@link #STALE_LOCK_AGE}.
     */
    private static String ourLeftoverProblem(Path entry, String name, String mainBranch) throws IOException {
        if (!name.equals(REPAIR_HEAD) && !name.equals(REPAIR_CONFIG) && !name.equals(REPAIR_INDEX) && !name.equals(REPAIR_INDEX_LOCK)) {
            return null;
        }
        if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) return "unexpected entry " + name;
        if (name.equals(REPAIR_INDEX_LOCK)) {
            Instant modified = Files.getLastModifiedTime(entry, LinkOption.NOFOLLOW_LINKS).toInstant();
            return modified.isBefore(Instant.now().minus(STALE_LOCK_AGE)) ? "" : REPAIR_RUNNING;
        }
        if (Files.size(entry) == 0) return "";
        boolean valid = switch (name) {
            case REPAIR_HEAD -> Files.readString(entry, StandardCharsets.UTF_8).equals("ref: refs/heads/" + mainBranch + "\n");
            case REPAIR_CONFIG -> isOurConfig(entry);
            default -> isIndex(entry);
        };
        return valid ? "" : "unexpected content in " + name;
    }

    /** Parses as a git config and carries core.repositoryformatversion, as every config we write does. */
    static boolean isOurConfig(Path file) {
        try {
            FileBasedConfig cfg = new FileBasedConfig(file.toFile(), FS.DETECTED);
            cfg.load();
            return cfg.getString("core", null, "repositoryformatversion") != null;
        } catch (Exception e) {
            return false;
        }
    }

    /** Reads as a git index (what JGit writes for our staging). */
    static boolean isIndex(Path file) {
        try {
            DirCache.read(file.toFile(), FS.DETECTED);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String objectsProblem(Path objects) throws IOException {
        if (!Files.exists(objects, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isDirectory(objects, LinkOption.NOFOLLOW_LINKS)) return "objects is not a directory";
        String pack = anyFile(objects.resolve("pack"));
        if (pack != null) return "pack " + pack;
        String info = anyFile(objects.resolve("info"));
        if (info != null) return "objects/info " + info;
        try (Stream<Path> dirs = Files.list(objects)) {
            for (Path dir : dirs.toList()) {
                String name = dir.getFileName().toString();
                if (name.equals("pack") || name.equals("info")) continue;
                if (!name.matches("[0-9a-f]{2}") || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return "unexpected object entry " + name;
                try (Stream<Path> files = Files.list(dir)) {
                    for (Path file : files.toList()) {
                        String type = looseType(file);
                        if (!"blob".equals(type) && !"tree".equals(type)) return "loose " + type + " object " + name + file.getFileName();
                    }
                }
            }
        }
        return null;
    }

    /** Object type from a loose object's header; "unreadable" when it cannot be decoded. */
    private static String looseType(Path file) {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return "unreadable";
        try (InputStream in = new InflaterInputStream(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS))) {
            StringBuilder type = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                int c = in.read();
                if (c == ' ') return type.toString();
                if (c < 0) break;
                type.append((char) c);
            }
            return "unreadable";
        } catch (IOException e) {
            return "unreadable";
        }
    }

    /** First regular file (or symbolic link) under {@code dir}, relative to it; null when there is none. */
    private static String anyFile(Path dir) throws IOException {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return dir.getFileName().toString();
        try (Stream<Path> walk = Files.walk(dir)) {
            List<Path> files = walk.filter(p -> !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)).limit(1).toList();
            return files.isEmpty() ? null : dir.relativize(files.get(0)).toString();
        }
    }

    /**
     * The marker {@code initEmptyForReceive} writes, or (repositories prepared by older versions, which wrote
     * no marker) the non-bare layout their create() wrote: {@code core.worktree} without {@code core.bare}, or an
     * explicit {@code core.bare = false}. init's create(true) always writes {@code bare = true} and no worktree.
     */
    private static boolean awaitingFirstPush(Path gitDir) {
        Path config = gitDir.resolve("config");
        if (!Files.exists(config, LinkOption.NOFOLLOW_LINKS)) return false;
        try {
            FileBasedConfig cfg = new FileBasedConfig(config.toFile(), FS.DETECTED);
            cfg.load();
            if (cfg.getBoolean(RepoIdentityGuard.SECTION, KEY_AWAITING_FIRST_PUSH, false)) return true;
            String bare = cfg.getString("core", null, "bare");
            if (bare != null) return bare.trim().equalsIgnoreCase("false");
            return cfg.getString("core", null, "worktree") != null;
        } catch (Exception e) {
            return false;
        }
    }
}
