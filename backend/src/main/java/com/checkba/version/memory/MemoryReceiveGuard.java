// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.memory;

import com.checkba.service.LangText;
import com.checkba.service.ai.memory.document.MemoryDocumentService;
import org.eclipse.jgit.lib.AnyObjectId;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.PreReceiveHook;
import org.eclipse.jgit.transport.ReceiveCommand;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.treewalk.filter.PathFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The shared memory repository of a matter only takes what may be shared. A note that belongs to one
 * conversation stays on the computer where it was written; an old client still exports such notes as
 * {@code conversation/<uid>.md}.
 *
 * <p>A push is turned away when any of its new commits adds or changes a file that
 * <ul>
 *   <li>lies under {@code conversation/};</li>
 *   <li>carries, in its file name, the id of a conversation note, or has exactly the bytes of one;</li>
 *   <li>has front matter that, read as YAML the way {@link MemoryFileCodec} reads it, says
 *       {@code scope: conversation} or carries the id of a conversation note, or cannot be read;</li>
 *   <li>or gains a line in its topic list that links to {@code conversation/...} or to a conversation note's id.</li>
 * </ul>
 * The ids and bytes of conversation notes are taken from every {@code conversation/} file anywhere in the
 * repository's history or the pushed commits, plus the ids the caller already knows from its database. Files and
 * index lines that were already there are left alone, so an old client is not stuck on what it pushed before the
 * upgrade.
 *
 * <p>A file larger than {@link #MAX_BLOB_BYTES} is never loaded whole: its path, name and bytes id are checked as
 * above, and only its first {@link #FRONT_MATTER_BYTES} are read for the front matter; its topic list is not read.
 * It is not turned away for its size, because the client exports such a note again on every sync and would never
 * get past it.
 *
 * <p>History already scanned is remembered per repository, so each check reads only the commits that are new since
 * the last one (see {@link #privateNotes}).
 */
public final class MemoryReceiveGuard {

    private static final Logger log = LoggerFactory.getLogger(MemoryReceiveGuard.class);
    private static final String PRIVATE_DIR = "conversation/";
    /** Larger files are not loaded whole; only their front matter is read. */
    public static final long MAX_BLOB_BYTES = 4L * 1024 * 1024;
    /** How much of a large file is read to find its front matter. */
    static final int FRONT_MATTER_BYTES = 64 * 1024;
    private static final int SCANNED_REPOSITORIES = 64;
    private static final Pattern NOTE_LINK = Pattern.compile("\\]\\((legacy|conversation)/([^)/]+)\\.md\\)");
    /** History already read, by repository directory: the tips it was read from and what it held. */
    private static final Map<String, Scanned> SCANNED = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Scanned> eldest) {
                    return size() > SCANNED_REPOSITORIES;
                }
            });

    private MemoryReceiveGuard() {
    }

    static String rejectedReason() {
        return LangText.of("只属于一次对话的笔记不在案件库里共享", "notes of one conversation are not shared");
    }

    public static PreReceiveHook preReceive(MemoryRealm realm) {
        return preReceive(realm, Set::of);
    }

    /** {@code recordedPrivate} gives the ids of conversation notes the server's own database knows. */
    public static PreReceiveHook preReceive(MemoryRealm realm, Supplier<Set<String>> recordedPrivate) {
        if (realm == null || realm.kind() != MemoryRealm.Kind.PROJECT) return PreReceiveHook.NULL;
        return (pack, commands) -> {
            Repository repo = pack.getRepository();
            String found;
            try {
                List<ObjectId> known = new ArrayList<>();
                for (Ref ref : repo.getRefDatabase().getRefs()) {
                    if (ref.getObjectId() != null) known.add(ref.getObjectId());
                }
                Set<String> recorded = recordedPrivate == null ? Set.of() : recordedPrivate.get();
                found = null;
                for (ReceiveCommand cmd : commands) {
                    if (cmd.getType() == ReceiveCommand.Type.DELETE) continue;
                    found = privateChange(repo, cmd.getNewId(), known, recorded);
                    if (found != null) break;
                }
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                log.warn("memory pre-receive check failed, turning the push away: repo={}", realm.repoKey(), e);
                found = "check failed";
            }
            if (found == null) return;
            log.info("memory push turned away: repo={}", realm.repoKey());
            String reason = rejectedReason();
            for (ReceiveCommand cmd : commands) {
                if (cmd.getResult() == ReceiveCommand.Result.NOT_ATTEMPTED) {
                    cmd.setResult(ReceiveCommand.Result.REJECTED_OTHER_REASON, reason);
                }
            }
        };
    }

    public static String privateChange(Repository repo, AnyObjectId tip,
                                       Collection<? extends AnyObjectId> known) throws IOException {
        return privateChange(repo, tip, known, Set.of());
    }

    /**
     * Walks the commits reachable from {@code tip} and not from {@code known}. Returns the path of the
     * first file whose change may not be shared, or null.
     */
    public static String privateChange(Repository repo, AnyObjectId tip, Collection<? extends AnyObjectId> known,
                                       Collection<String> recordedPrivate) throws IOException {
        Private seen = privateNotes(repo, tip, known, recordedPrivate);
        try (RevWalk walk = new RevWalk(repo); ObjectReader reader = repo.newObjectReader()) {
            walk.markStart(walk.parseCommit(tip));
            for (AnyObjectId k : known) {
                try {
                    walk.markUninteresting(walk.parseCommit(k));
                } catch (IOException notACommit) {
                    // a ref that is not a commit says nothing about history
                }
            }
            for (RevCommit c; (c = walk.next()) != null; ) {
                String path = privateChangeIn(reader, walk, c, seen);
                if (path != null) return path;
            }
        }
        return null;
    }

    private record Private(Set<String> uids, Set<ObjectId> blobs) { }

    private record Scanned(Set<ObjectId> tips, Set<String> uids, Set<ObjectId> blobs) { }

    /**
     * Every conversation note in the whole history of {@code tip} and {@code known}, plus {@code recordedPrivate}.
     *
     * <p>What was found is kept per repository together with the commits the walk started from. The next call
     * starts from its own tips and stops at those commits, so it reads only the commits added since. That is enough
     * because commits never change: every commit reachable from the remembered tips was read then, and every other
     * commit reachable now is read now. What is remembered is only ever added to, so a commit that has since left
     * the repository (a dropped local commit, a push that was turned away) can only make the check stricter, and
     * only about files that were under {@code conversation/}. When a remembered tip is gone from the object store
     * (garbage collected, or the repository was made again in the same place) the whole history is read again.
     */
    private static Private privateNotes(Repository repo, AnyObjectId tip, Collection<? extends AnyObjectId> known,
                                        Collection<String> recordedPrivate) throws IOException {
        String key = cacheKey(repo);
        Scanned cached = key == null ? null : SCANNED.get(key);
        Scanned before = cached;
        if (before != null) {
            for (ObjectId t : before.tips()) {
                if (!repo.getObjectDatabase().has(t)) {
                    before = null;
                    break;
                }
            }
        }
        Set<String> uids = new HashSet<>(before == null ? Set.of() : before.uids());
        Set<ObjectId> blobs = new HashSet<>(before == null ? Set.of() : before.blobs());
        Set<ObjectId> tips = new HashSet<>();
        try (RevWalk walk = new RevWalk(repo)) {
            List<AnyObjectId> starts = new ArrayList<>();
            starts.add(tip);
            starts.addAll(known);
            for (AnyObjectId s : starts) {
                try {
                    walk.markStart(walk.parseCommit(s));
                    tips.add(s.copy());
                } catch (IOException notACommit) {
                    // nothing to read
                }
            }
            if (before != null) {
                for (ObjectId t : before.tips()) {
                    try {
                        walk.markUninteresting(walk.parseCommit(t));
                    } catch (IOException notACommit) {
                        // read again
                    }
                }
            }
            for (RevCommit c; (c = walk.next()) != null; ) {
                try (TreeWalk tw = new TreeWalk(repo)) {
                    tw.setRecursive(true);
                    tw.setFilter(PathFilter.create(PRIVATE_DIR.substring(0, PRIVATE_DIR.length() - 1)));
                    tw.addTree(c.getTree());
                    while (tw.next()) {
                        uids.add(uidOf(tw.getPathString()));
                        blobs.add(tw.getObjectId(0));
                    }
                }
            }
        }
        if (key != null) remember(key, cached, new Scanned(Set.copyOf(tips), Set.copyOf(uids), Set.copyOf(blobs)));
        Set<String> all = new HashSet<>(uids);
        if (recordedPrivate != null) recordedPrivate.forEach(u -> { if (u != null) all.add(u); });
        return new Private(all, blobs);
    }

    /**
     * Keeps {@code now} for {@code key}. When another check stored something after {@code read} was taken, the two
     * are joined instead of the later one replacing the earlier: each one's tips were read in full, so the join of
     * their tips, ids and bytes holds too, and nothing either of them found is lost.
     */
    private static void remember(String key, Scanned read, Scanned now) {
        synchronized (SCANNED) {
            Scanned current = SCANNED.get(key);
            if (current == null || current == read) {
                SCANNED.put(key, now);
            } else {
                SCANNED.put(key, new Scanned(union(current.tips(), now.tips()), union(current.uids(), now.uids()),
                        union(current.blobs(), now.blobs())));
            }
        }
    }

    private static <T> Set<T> union(Set<T> a, Set<T> b) {
        Set<T> all = new HashSet<>(a);
        all.addAll(b);
        return Set.copyOf(all);
    }

    private static String cacheKey(Repository repo) {
        File dir = repo.getDirectory();
        return dir == null ? null : dir.getAbsoluteFile().toPath().normalize().toString();
    }

    private static String privateChangeIn(ObjectReader reader, RevWalk walk, RevCommit c, Private seen)
            throws IOException {
        int parents = c.getParentCount();
        Map<String, ObjectId> introduced = new LinkedHashMap<>();
        try (TreeWalk tw = new TreeWalk(reader)) {
            tw.setRecursive(true);
            tw.addTree(c.getTree());
            for (RevCommit p : c.getParents()) tw.addTree(walk.parseCommit(p).getTree());
            while (tw.next()) {
                if (tw.getRawMode(0) == 0) continue;
                ObjectId mine = tw.getObjectId(0);
                boolean changed = true;
                for (int i = 1; i <= parents; i++) {
                    if (tw.getRawMode(i) != 0 && tw.getObjectId(i).equals(mine)) {
                        changed = false;
                        break;
                    }
                }
                if (changed) introduced.put(tw.getPathString(), mine);
            }
        }
        for (Map.Entry<String, ObjectId> e : introduced.entrySet()) {
            String path = e.getKey();
            ObjectId id = e.getValue();
            if (path.startsWith(PRIVATE_DIR)) return path;
            if (seen.blobs().contains(id) || seen.uids().contains(uidOf(path))) return path;
            long size = reader.getObjectSize(id, Constants.OBJ_BLOB);
            ObjectLoader loader = reader.open(id, Constants.OBJ_BLOB);
            boolean large = size > MAX_BLOB_BYTES;
            String text;
            if (large) {
                try (InputStream in = loader.openStream()) {
                    text = new String(in.readNBytes(FRONT_MATTER_BYTES), StandardCharsets.UTF_8);
                }
            } else {
                text = new String(loader.getBytes(), StandardCharsets.UTF_8);
            }
            if (privateFrontMatter(text, seen.uids())) {
                if (frontMatterNotClosed(text)) {
                    // a note whose front matter is longer than what is read would be turned away on every sync
                    log.warn("memory note turned away: its front matter does not end within the {} bytes read: path={}",
                            large ? FRONT_MATTER_BYTES : size, MemoryRepoService.oneLine(path));
                }
                return path;
            }
            if (large) continue;
            List<String> privateLines = new ArrayList<>();
            for (String line : MemoryDocumentService.topicListLines(text)) {
                Matcher link = NOTE_LINK.matcher(line);
                while (link.find()) {
                    if ("conversation".equals(link.group(1)) || seen.uids().contains(link.group(2))) {
                        privateLines.add(line);
                        break;
                    }
                }
            }
            if (privateLines.isEmpty()) continue;
            Set<String> before = new HashSet<>();
            for (RevCommit p : c.getParents()) before.addAll(linesAt(reader, walk.parseCommit(p), path));
            for (String line : privateLines) {
                if (!before.contains(line)) return path;
            }
        }
        return null;
    }

    /**
     * Whether the front matter of {@code text} marks it as a conversation note. It is read the way
     * {@link MemoryFileCodec#decode} reads it (YAML with the safe constructor), so a comment, quotes or flow style
     * change nothing. Front matter that is there but cannot be read counts as private.
     */
    static boolean privateFrontMatter(String text, Set<String> privateUids) {
        String t = frontMatterText(text);
        if (!t.startsWith("---\n")) return false;
        int end = t.indexOf("\n---\n", 3);
        if (end < 0) return true;
        Object loaded;
        try {
            loaded = new Yaml(new SafeConstructor(new LoaderOptions())).load(t.substring(4, end + 1));
        } catch (RuntimeException e) {
            return true;
        }
        if (loaded == null) return false;
        if (!(loaded instanceof Map<?, ?> fm)) return true;
        Object scope = fm.get("scope");
        if (scope != null && "conversation".equalsIgnoreCase(String.valueOf(scope).trim())) return true;
        Object uid = fm.get("uid");
        return uid != null && privateUids.contains(String.valueOf(uid).trim());
    }

    /** Whether {@code text} opens front matter that does not end within it. */
    static boolean frontMatterNotClosed(String text) {
        String t = frontMatterText(text);
        return t.startsWith("---\n") && t.indexOf("\n---\n", 3) < 0;
    }

    private static String frontMatterText(String text) {
        String t = text.startsWith("\uFEFF") ? text.substring(1) : text;
        return t.startsWith("---\r\n") ? t.replace("\r\n", "\n") : t;
    }

    /** The lines of {@code path} in {@code commit}; a version too large to read counts as having none. */
    private static List<String> linesAt(ObjectReader reader, RevCommit commit, String path) throws IOException {
        try (TreeWalk tw = TreeWalk.forPath(reader, path, commit.getTree())) {
            if (tw == null) return List.of();
            ObjectId id = tw.getObjectId(0);
            if (reader.getObjectSize(id, Constants.OBJ_BLOB) > MAX_BLOB_BYTES) return List.of();
            return new String(reader.open(id, Constants.OBJ_BLOB).getBytes(), StandardCharsets.UTF_8).lines().toList();
        }
    }

    private static String uidOf(String path) {
        String name = path.substring(path.lastIndexOf('/') + 1);
        return name.endsWith(".md") ? name.substring(0, name.length() - 3) : name;
    }
}
