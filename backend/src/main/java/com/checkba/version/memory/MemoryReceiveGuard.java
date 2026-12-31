// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.memory;

import com.checkba.service.LangText;
import com.checkba.service.ai.memory.document.MemoryDocumentService;
import org.eclipse.jgit.lib.AnyObjectId;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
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
 *   <li>says {@code scope: conversation} in its front matter;</li>
 *   <li>carries, in its file name or its front matter, the id of a conversation note;</li>
 *   <li>has exactly the bytes of a conversation note;</li>
 *   <li>is larger than {@link #MAX_BLOB_BYTES};</li>
 *   <li>or gains a line in its topic list that links to {@code conversation/...} or to a conversation note's id.</li>
 * </ul>
 * The ids and bytes of conversation notes are taken from every {@code conversation/} file anywhere in the
 * repository's history or the pushed commits, plus the ids the caller already knows from its database. Files and
 * index lines that were already there are left alone, so an old client is not stuck on what it pushed before the
 * upgrade.
 */
public final class MemoryReceiveGuard {

    private static final Logger log = LoggerFactory.getLogger(MemoryReceiveGuard.class);
    private static final String PRIVATE_DIR = "conversation/";
    /** No memory note comes near this; anything larger is turned away unread. */
    public static final long MAX_BLOB_BYTES = 4L * 1024 * 1024;
    private static final Pattern NOTE_LINK = Pattern.compile("\\]\\((legacy|conversation)/([^)/]+)\\.md\\)");
    private static final Pattern FM_SCOPE = Pattern.compile("(?m)^scope:\\s*['\"]?conversation['\"]?\\s*$");
    private static final Pattern FM_UID = Pattern.compile("(?m)^uid:\\s*['\"]?([^'\"\\s]+)['\"]?\\s*$");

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

    /** Every conversation note in the whole history of {@code tip} and {@code known}. */
    private static Private privateNotes(Repository repo, AnyObjectId tip, Collection<? extends AnyObjectId> known,
                                        Collection<String> recordedPrivate) throws IOException {
        Set<String> uids = new HashSet<>();
        if (recordedPrivate != null) recordedPrivate.forEach(u -> { if (u != null) uids.add(u); });
        Set<ObjectId> blobs = new HashSet<>();
        try (RevWalk walk = new RevWalk(repo)) {
            walk.markStart(walk.parseCommit(tip));
            for (AnyObjectId k : known) {
                try {
                    walk.markStart(walk.parseCommit(k));
                } catch (IOException notACommit) {
                    // nothing to read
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
        return new Private(uids, blobs);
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
            if (reader.getObjectSize(id, Constants.OBJ_BLOB) > MAX_BLOB_BYTES) return path;
            String text = new String(reader.open(id, Constants.OBJ_BLOB).getBytes(), StandardCharsets.UTF_8);
            String front = frontMatter(text);
            if (FM_SCOPE.matcher(front).find()) return path;
            Matcher uid = FM_UID.matcher(front);
            if (uid.find() && seen.uids().contains(uid.group(1))) return path;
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

    private static String frontMatter(String text) {
        if (!text.startsWith("---\n")) return "";
        int end = text.indexOf("\n---\n", 3);
        return end < 0 ? "" : text.substring(4, end + 1);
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
