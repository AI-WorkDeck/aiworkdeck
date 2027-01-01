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
import org.eclipse.jgit.treewalk.filter.AndTreeFilter;
import org.eclipse.jgit.treewalk.filter.PathFilter;
import org.eclipse.jgit.treewalk.filter.TreeFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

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
 *   <li>or gains a line in a topic list that links to {@code conversation/...} or to a conversation note's id.</li>
 * </ul>
 * It is also turned away when its last version holds a {@code conversation/} file that the library's current version
 * does not hold, or not with these bytes: an old version that merges keeps a file the library has since deleted, and
 * no single commit of such a push changes that file.
 *
 * <p>The ids and bytes of conversation notes are taken from every {@code conversation/} file anywhere in the
 * repository's history or the pushed commits, plus the ids the caller already knows from its database. Ids are
 * compared without regard to case. Files and index lines that were already there are left alone, so an old client is
 * not stuck on what it pushed before the upgrade.
 *
 * <p>A file larger than {@link #MAX_BLOB_BYTES} is never loaded whole: its front matter is looked for in its first
 * {@link #FRONT_MATTER_BYTES}, and its topic lists are read as a stream. It is not turned away for its size, because
 * the client exports such a note again on every sync and would never get past it.
 *
 * <p>What one push may make the check read is bounded by {@link Limits}; a push past that is turned away with a
 * reason of its own. The same bytes are not read twice for one branch, apart from files with private links that come
 * back after many others; whatever is read again counts again. History already scanned is remembered per
 * repository, so each check reads only the commits that are new since the last one (see {@link #privateNotes}).
 */
public final class MemoryReceiveGuard {

    private static final Logger log = LoggerFactory.getLogger(MemoryReceiveGuard.class);
    private static final String PRIVATE_NAME = "conversation";
    private static final String PRIVATE_DIR = PRIVATE_NAME + "/";
    /** Larger files are not loaded whole. */
    public static final long MAX_BLOB_BYTES = 4L * 1024 * 1024;
    /** How much of a large file is read to find its front matter. */
    static final int FRONT_MATTER_BYTES = 64 * 1024;
    private static final int SCANNED_REPOSITORIES = 64;
    /** No id of a memory file is longer; see the paths {@link MemorySyncService} takes. */
    private static final int MAX_UID_CHARS = 64;
    /** Readings that hold topic lines and are kept during one check, in case the same bytes come again. */
    private static final int KEPT_READINGS = 16;

    /**
     * How much one push may make the check read: new commits (a merge counts once per parent), files they add or
     * change, bytes of those files (each content once), tree entries compared to find them, and characters of front
     * matter, which take far longer to read than the rest of a file.
     *
     * <p>{@link #DEFAULT} leaves a library written by people far behind it. A computer commits at most once per 30
     * seconds of activity, so 10,000 commits are months without a connection; a memory file is a few KB and the index
     * at most 128 K characters. The entries allow each of those commits to compare 2,500 files with its parent,
     * and the front matter of 100,000 notes fits at some 300 characters each.
     */
    record Limits(int commits, int files, long bytes, long entries, long frontMatter) {
        static final Limits DEFAULT = new Limits(10_000, 100_000, 512L * 1024 * 1024, 50_000_000L,
                32L * 1024 * 1024);
    }

    enum Kind { PRIVATE, CONVERSATION_FILE, TOO_MUCH }

    /** Why a push is turned away; {@code what} is the path, or the limit that was passed. */
    record Rejection(Kind kind, String what) {
        String reason() {
            return switch (kind) {
                case PRIVATE -> rejectedReason();
                case CONVERSATION_FILE -> upgradeReason();
                case TOO_MUCH -> tooMuchReason();
            };
        }
    }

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

    static String upgradeReason() {
        return LangText.of("只属于一次对话的笔记不在案件库里共享。请把这台电脑上的软件升级到最新版，再同步一次",
                "notes of one conversation are not shared. Please upgrade the app on this computer to the latest "
                        + "version and sync again");
    }

    static String tooMuchReason() {
        return LangText.of("这次同步的内容太多，案件库没有收。请把这台电脑上的软件升级到最新版，再同步一次；如果还是不行，请联系管理案件库的人",
                "this sync holds too much for the case library to take at once. Please upgrade the app on this "
                        + "computer to the latest version and sync again; if that does not help, contact whoever runs the case library");
    }

    public static PreReceiveHook preReceive(MemoryRealm realm) {
        return preReceive(realm, Set::of);
    }

    /** {@code recordedPrivate} gives the ids of conversation notes the server's own database knows. */
    public static PreReceiveHook preReceive(MemoryRealm realm, Supplier<Set<String>> recordedPrivate) {
        return preReceive(realm, recordedPrivate, Limits.DEFAULT);
    }

    static PreReceiveHook preReceive(MemoryRealm realm, Supplier<Set<String>> recordedPrivate, Limits limits) {
        if (realm == null || realm.kind() != MemoryRealm.Kind.PROJECT) return PreReceiveHook.NULL;
        return (pack, commands) -> {
            Repository repo = pack.getRepository();
            Rejection found = null;
            try {
                List<ObjectId> known = new ArrayList<>();
                ObjectId current = repo.resolve(Constants.R_HEADS + MemoryRepoService.MAIN_BRANCH);
                for (Ref ref : repo.getRefDatabase().getRefs()) {
                    if (ref.getObjectId() != null) known.add(ref.getObjectId());
                }
                Set<String> recorded = recordedPrivate == null ? Set.of() : recordedPrivate.get();
                Budget budget = new Budget(limits);
                for (ReceiveCommand cmd : commands) {
                    if (cmd.getType() == ReceiveCommand.Type.DELETE) continue;
                    found = check(repo, cmd.getNewId(), current, known, recorded, budget);
                    if (found != null) break;
                }
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                log.warn("memory pre-receive check failed, turning the push away: repo={}", realm.repoKey(), e);
                found = new Rejection(Kind.PRIVATE, "check failed");
            }
            if (found == null) return;
            log.info("memory push turned away: repo={} kind={}{}", realm.repoKey(), found.kind(),
                    found.kind() == Kind.TOO_MUCH ? " " + found.what() : "");
            String reason = found.reason();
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
     * The path of the first file whose change may not be shared (or the limit that was passed), or null. The first of
     * {@code known} is the version the library holds now.
     */
    public static String privateChange(Repository repo, AnyObjectId tip, Collection<? extends AnyObjectId> known,
                                       Collection<String> recordedPrivate) throws IOException {
        Rejection found = check(repo, tip, known.isEmpty() ? null : known.iterator().next(), known, recordedPrivate,
                new Budget(Limits.DEFAULT));
        return found == null ? null : found.what();
    }

    /**
     * Checks the commits reachable from {@code tip} and not from {@code known}, and the tree of {@code tip} against
     * that of {@code current}, the version the library holds now (null when it holds none).
     */
    static Rejection check(Repository repo, AnyObjectId tip, AnyObjectId current, Collection<? extends AnyObjectId> known,
                           Collection<String> recordedPrivate, Budget budget) throws IOException {
        try (ObjectReader reader = repo.newObjectReader(); RevWalk walk = new RevWalk(reader)) {
            walk.markStart(walk.parseCommit(tip));
            for (AnyObjectId k : known) {
                try {
                    walk.markUninteresting(walk.parseCommit(k));
                } catch (IOException notACommit) {
                    // a ref that is not a commit says nothing about history
                }
            }
            List<RevCommit> pushed = new ArrayList<>();
            for (RevCommit c; (c = walk.next()) != null; ) {
                budget.commits(Math.max(1, c.getParentCount()));
                pushed.add(c);
            }
            // first, so that the notes of a push that is turned away are remembered
            Private seen = privateNotes(repo, reader, known, recordedPrivate, pushed, budget);
            String back = broughtBack(reader, walk, tip, current, budget);
            if (back != null) return new Rejection(Kind.CONVERSATION_FILE, back);
            Readings readings = new Readings(reader, seen, budget);
            for (RevCommit c : pushed) {
                Rejection found = privateChangeIn(reader, walk, c, readings);
                if (found != null) return found;
            }
            return null;
        } catch (TooMuch e) {
            return new Rejection(Kind.TOO_MUCH, e.getMessage());
        }
    }

    /** A {@code conversation/} file of {@code tip} that {@code current} does not hold with the same bytes, or null. */
    private static String broughtBack(ObjectReader reader, RevWalk walk, AnyObjectId tip, AnyObjectId current,
                                      Budget budget) throws IOException {
        if (current == null) return null; // an empty library: every file is new, and looked at as such
        RevCommit now;
        try {
            now = walk.parseCommit(current);
        } catch (IOException notACommit) {
            return null;
        }
        try (TreeWalk tw = new TreeWalk(reader)) {
            tw.setRecursive(true);
            tw.setFilter(new Counted(AndTreeFilter.create(PathFilter.create(PRIVATE_NAME), TreeFilter.ANY_DIFF), budget));
            tw.addTree(walk.parseCommit(tip).getTree());
            tw.addTree(now.getTree());
            while (tw.next()) {
                if (tw.getRawMode(0) != 0 && tw.getPathString().startsWith(PRIVATE_DIR)) return tw.getPathString();
            }
        }
        return null;
    }

    private static final class TooMuch extends RuntimeException {
        TooMuch(String limit) {
            super(limit, null, false, false);
        }
    }

    /** What the check of one push has read so far. */
    static final class Budget {
        private final Limits limits;
        private long commits;
        private long files;
        private long bytes;
        private long entries;
        private long frontMatter;

        Budget(Limits limits) {
            this.limits = limits;
        }

        void commits(int n) {
            if ((commits += n) > limits.commits()) throw new TooMuch("commits>" + limits.commits());
        }

        void file() {
            if (++files > limits.files()) throw new TooMuch("files>" + limits.files());
        }

        void bytes(long n) {
            if ((bytes += n) > limits.bytes()) throw new TooMuch("bytes>" + limits.bytes());
        }

        void frontMatter(long n) {
            if ((frontMatter += n) > limits.frontMatter()) throw new TooMuch("frontMatter>" + limits.frontMatter());
        }

        void entries(int n) {
            if ((entries += n) > limits.entries()) throw new TooMuch("entries>" + limits.entries());
        }
    }

    /** {@code filter}, counting every tree entry it is asked about, once per tree compared. */
    private static final class Counted extends TreeFilter {
        private final TreeFilter filter;
        private final Budget budget;

        Counted(TreeFilter filter, Budget budget) {
            this.filter = filter;
            this.budget = budget;
        }

        @Override
        public boolean include(TreeWalk walker) throws IOException {
            budget.entries(walker.getTreeCount());
            return filter.include(walker);
        }

        @Override
        public boolean shouldBeRecursive() {
            return filter.shouldBeRecursive();
        }

        @Override
        public TreeFilter clone() {
            return this;
        }
    }

    private record Private(Set<String> uids, Set<ObjectId> blobs) { }

    private record Scanned(Set<ObjectId> tips, Set<String> uids, Set<ObjectId> blobs) { }

    /**
     * Every conversation note in the whole history of {@code known} and in {@code pushed} (the newest first), plus
     * {@code recordedPrivate}.
     *
     * <p>What was found is kept per repository together with the commits the walk started from. The next call
     * starts from its own tips and stops at those commits, so it reads only the commits added since. That is enough
     * because commits never change: every commit reachable from the remembered tips was read then, and every other
     * commit reachable now is read now. What is remembered is only ever added to, so a commit that has since left
     * the repository (a dropped local commit, a push that was turned away) can only make the check stricter, and
     * only about files that were under {@code conversation/}. When a remembered tip is gone from the object store
     * (garbage collected, or the repository was made again in the same place) the whole history is read again.
     *
     * <p>A pushed conversation file counts towards the limits. The notes of a push are remembered only while all that
     * is remembered stays within the number of files one push may hold, so pushes that are turned away again and
     * again cannot fill the memory; what the library itself holds is always remembered.
     */
    private static Private privateNotes(Repository repo, ObjectReader reader, Collection<? extends AnyObjectId> known,
                                        Collection<String> recordedPrivate, List<RevCommit> pushed, Budget budget)
            throws IOException {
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
        Set<ObjectId> read = new HashSet<>();
        try (RevWalk walk = new RevWalk(reader)) {
            for (AnyObjectId s : known) {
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
            // what the library already holds is its own; only what is pushed counts towards the limits
            for (RevCommit c; (c = walk.next()) != null; ) notesIn(reader, c, read, uids, blobs, null);
        }
        if (key != null) remember(key, cached, tips, uids, blobs);
        int heldUids = uids.size(), heldBlobs = blobs.size();
        for (RevCommit c : pushed) notesIn(reader, c, read, uids, blobs, budget);
        boolean nothingNew = uids.size() == heldUids && blobs.size() == heldBlobs;
        if (key != null && !pushed.isEmpty()
                && (nothingNew || Math.max(uids.size(), blobs.size()) <= budget.limits.files())) {
            // joined with what is kept by now, which may hold more than this check has seen
            tips.add(pushed.get(0).copy());
            remember(key, cached, tips, uids, blobs);
        }
        if (recordedPrivate != null) recordedPrivate.forEach(u -> { if (u != null) uids.add(sameCase(u)); });
        return new Private(uids, blobs);
    }

    /** Adds the conversation notes of {@code c}; with a {@code budget}, each one not seen before counts as a file. */
    private static void notesIn(ObjectReader reader, RevCommit c, Set<ObjectId> read, Set<String> uids,
                                Set<ObjectId> blobs, Budget budget) throws IOException {
        TreeFilter notes = PathFilter.create(PRIVATE_NAME);
        try (TreeWalk tw = new TreeWalk(reader)) {
            tw.setFilter(budget == null ? notes : new Counted(notes, budget));
            tw.addTree(c.getTree());
            while (tw.next()) {
                if (tw.isSubtree()) {
                    if (read.add(tw.getObjectId(0))) tw.enterSubtree();
                    continue;
                }
                String path = tw.getPathString();
                if (!path.startsWith(PRIVATE_DIR)) continue;
                String uid = uidOf(path);
                boolean isNew = uid.length() <= MAX_UID_CHARS && uids.add(uid);
                isNew |= blobs.add(tw.getObjectId(0));
                if (isNew && budget != null) budget.file();
            }
        }
    }

    /**
     * Keeps {@code now} for {@code key}. When another check stored something after {@code read} was taken, the two
     * are joined instead of the later one replacing the earlier: each one's tips were read in full, so the join of
     * their tips, ids and bytes holds too, and nothing either of them found is lost.
     */
    private static void remember(String key, Scanned read, Set<ObjectId> tips, Set<String> uids, Set<ObjectId> blobs) {
        Scanned now = new Scanned(Set.copyOf(tips), Set.copyOf(uids), Set.copyOf(blobs));
        synchronized (SCANNED) {
            Scanned current = SCANNED.get(key);
            if (current != null && current != read) {
                now = new Scanned(union(current.tips(), now.tips()), union(current.uids(), now.uids()),
                        union(current.blobs(), now.blobs()));
            }
            SCANNED.put(key, now);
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

    private static Rejection privateChangeIn(ObjectReader reader, RevWalk walk, RevCommit c, Readings readings)
            throws IOException {
        Private seen = readings.seen;
        int parents = c.getParentCount();
        Map<String, ObjectId> introduced = new LinkedHashMap<>();
        try (TreeWalk tw = new TreeWalk(reader)) {
            tw.setRecursive(true);
            tw.setFilter(new Counted(TreeFilter.ANY_DIFF, readings.budget));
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
                if (!changed) continue;
                readings.budget.file();
                introduced.put(tw.getPathString(), mine);
            }
        }
        for (Map.Entry<String, ObjectId> e : introduced.entrySet()) {
            String path = e.getKey();
            ObjectId id = e.getValue();
            if (path.startsWith(PRIVATE_DIR)) return new Rejection(Kind.CONVERSATION_FILE, path);
            if (seen.blobs().contains(id) || seen.uids().contains(uidOf(path))) return new Rejection(Kind.PRIVATE, path);
            Reading mine = readings.of(id);
            if (mine.privateFrontMatter()) {
                if (mine.frontMatterNotClosed()) {
                    // a note whose front matter is longer than what is read would be turned away on every sync
                    log.warn("memory note turned away: its front matter does not end within the {} bytes read: path={}",
                            Math.min(mine.size(), mine.size() > MAX_BLOB_BYTES ? FRONT_MATTER_BYTES : Long.MAX_VALUE),
                            MemoryRepoService.oneLine(path));
                }
                return new Rejection(Kind.PRIVATE, path);
            }
            if (mine.links().inTopicList().isEmpty()) continue;
            Set<String> added = new HashSet<>(mine.links().inTopicList());
            for (RevCommit p : c.getParents()) {
                readings.budget.entries(1);
                try (TreeWalk tw = TreeWalk.forPath(reader, path, walk.parseCommit(p).getTree())) {
                    if (tw != null && !tw.isSubtree()) added.removeAll(readings.of(tw.getObjectId(0)).links().anywhere());
                }
            }
            if (!added.isEmpty()) return new Rejection(Kind.PRIVATE, path);
        }
        return null;
    }

    /** What the check needs to know about the bytes of one file. */
    private record Reading(long size, boolean privateFrontMatter, boolean frontMatterNotClosed, PrivateLinks.Found links) { }

    /** The files read for one check. The same bytes are read once, and every read counts towards the limits. */
    private static final class Readings {
        private final ObjectReader reader;
        private final Private seen;
        private final Budget budget;
        /** Files with nothing to remember, which is nearly all of them. */
        private final Set<ObjectId> plain = new HashSet<>();
        private final Map<ObjectId, Reading> kept = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<ObjectId, Reading> eldest) {
                return size() > KEPT_READINGS;
            }
        };
        private static final Reading PLAIN = new Reading(0, false, false, PrivateLinks.Found.NONE);

        Readings(ObjectReader reader, Private seen, Budget budget) {
            this.reader = reader;
            this.seen = seen;
            this.budget = budget;
        }

        Reading of(ObjectId id) throws IOException {
            if (plain.contains(id)) return PLAIN;
            Reading r = kept.get(id);
            if (r != null) return r;
            r = read(id);
            if (!r.privateFrontMatter() && r.links().anywhere().isEmpty()) plain.add(id);
            else kept.put(id, r);
            return r;
        }

        private Reading read(ObjectId id) throws IOException {
            long size = reader.getObjectSize(id, Constants.OBJ_BLOB);
            budget.bytes(size);
            ObjectLoader loader = reader.open(id, Constants.OBJ_BLOB);
            if (size <= MAX_BLOB_BYTES) return reading(size, loader.getBytes(), InputStream.nullInputStream());
            try (InputStream in = loader.openStream()) {
                return reading(size, in.readNBytes(FRONT_MATTER_BYTES), in);
            }
        }

        private Reading reading(long size, byte[] start, InputStream rest) throws IOException {
            String text = new String(start, StandardCharsets.UTF_8);
            String yaml = opensFrontMatter(text) ? frontMatter(text) : null;
            if (yaml != null) budget.frontMatter(yaml.length());
            boolean isPrivate = MemoryReceiveGuard.privateFrontMatter(text, seen.uids());
            PrivateLinks.Found links;
            try {
                links = isPrivate ? PrivateLinks.Found.NONE
                        : PrivateLinks.in(new SequenceInputStream(new ByteArrayInputStream(start), rest),
                                uid -> seen.uids().contains(sameCase(uid)));
            } catch (PrivateLinks.TooMany e) {
                throw new TooMuch("links>" + PrivateLinks.MAX_LINES);
            }
            return new Reading(size, isPrivate, isPrivate && MemoryReceiveGuard.frontMatterNotClosed(text), links);
        }
    }

    /**
     * Whether the front matter of {@code text} marks it as a conversation note. It is read the way
     * {@link MemoryFileCodec#decode} reads it (YAML with the safe constructor), so a comment, quotes or flow style
     * change nothing. Front matter that is there but cannot be read counts as private.
     */
    static boolean privateFrontMatter(String text, Set<String> privateUids) {
        if (!opensFrontMatter(text)) return false;
        String yaml = frontMatter(text);
        if (yaml == null) return true;
        Object loaded;
        try {
            loaded = new Yaml(new SafeConstructor(new LoaderOptions())).load(yaml);
        } catch (RuntimeException e) {
            return true;
        }
        if (loaded == null) return false;
        if (!(loaded instanceof Map<?, ?> fm)) return true;
        Object scope = fm.get("scope");
        if (scope != null && "conversation".equalsIgnoreCase(String.valueOf(scope).trim())) return true;
        Object uid = fm.get("uid");
        return uid != null && privateUids.contains(sameCase(String.valueOf(uid).trim()));
    }

    /** Whether {@code text} opens front matter that does not end within it. */
    static boolean frontMatterNotClosed(String text) {
        return opensFrontMatter(text) && frontMatter(text) == null;
    }

    private static boolean opensFrontMatter(String text) {
        int from = text.startsWith("\uFEFF") ? 1 : 0;
        return text.startsWith("---\n", from) || text.startsWith("---\r\n", from);
    }

    /** The YAML between the two lines of dashes, or null when the second is not there. */
    private static String frontMatter(String text) {
        int from = (text.startsWith("\uFEFF") ? 1 : 0) + 3;
        boolean windows = text.charAt(from) == '\r';
        for (int end = text.indexOf("\n---", from); end >= 0; end = text.indexOf("\n---", end + 1)) {
            if (text.startsWith("\n", end + 4) || windows && text.startsWith("\r\n", end + 4)) {
                String yaml = text.substring(from, end + 1);
                return windows ? yaml.replace("\r\n", "\n") : yaml;
            }
        }
        return null;
    }

    private static String uidOf(String path) {
        String name = path.substring(path.lastIndexOf('/') + 1);
        return sameCase(name.endsWith(".md") ? name.substring(0, name.length() - 3) : name);
    }

    /** Ids are hexadecimal; capitals name the same note. */
    private static String sameCase(String uid) {
        return uid.toLowerCase(Locale.ROOT);
    }
}
