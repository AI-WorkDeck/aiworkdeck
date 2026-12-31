// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.memory;

import com.checkba.service.ai.memory.document.MemoryDocumentService;
import org.eclipse.jgit.lib.AnyObjectId;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.PreReceiveHook;
import org.eclipse.jgit.transport.ReceiveCommand;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The shared memory repository of a matter only takes what may be shared. A note that belongs to one
 * conversation stays on the computer where it was written; an old client still exports such notes as
 * {@code conversation/<uid>.md}. A push is turned away when any of its new commits brings in a change to
 * such a file, or a new line in the topic index that links to one. Files that were already there are
 * left alone, so an old client is not stuck on what it pushed before the upgrade.
 */
public final class MemoryReceiveGuard {

    private static final Logger log = LoggerFactory.getLogger(MemoryReceiveGuard.class);
    private static final String PRIVATE_DIR = "conversation/";
    static final String REJECTED = "notes of one conversation are not shared";

    private MemoryReceiveGuard() {
    }

    public static PreReceiveHook preReceive(MemoryRealm realm) {
        if (realm == null || realm.kind() != MemoryRealm.Kind.PROJECT) return PreReceiveHook.NULL;
        return (pack, commands) -> {
            Repository repo = pack.getRepository();
            String found;
            try {
                List<ObjectId> known = new ArrayList<>();
                for (Ref ref : repo.getRefDatabase().getRefs()) {
                    if (ref.getObjectId() != null) known.add(ref.getObjectId());
                }
                found = null;
                for (ReceiveCommand cmd : commands) {
                    if (cmd.getType() == ReceiveCommand.Type.DELETE) continue;
                    found = privateChange(repo, cmd.getNewId(), known);
                    if (found != null) break;
                }
            } catch (IOException | RuntimeException e) {
                log.warn("memory pre-receive check failed, turning the push away: repo={}", realm.repoKey(), e);
                found = "check failed";
            }
            if (found == null) return;
            log.info("memory push turned away: repo={}", realm.repoKey());
            for (ReceiveCommand cmd : commands) {
                if (cmd.getResult() == ReceiveCommand.Result.NOT_ATTEMPTED) {
                    cmd.setResult(ReceiveCommand.Result.REJECTED_OTHER_REASON, REJECTED);
                }
            }
        };
    }

    /**
     * Walks the commits reachable from {@code tip} and not from {@code known}. Returns the path of the
     * first file whose change may not be shared, or null.
     */
    public static String privateChange(Repository repo, AnyObjectId tip,
                                       Collection<? extends AnyObjectId> known) throws IOException {
        try (RevWalk walk = new RevWalk(repo)) {
            walk.markStart(walk.parseCommit(tip));
            for (AnyObjectId k : known) {
                try {
                    walk.markUninteresting(walk.parseCommit(k));
                } catch (IOException notACommit) {
                    // a ref that is not a commit says nothing about history
                }
            }
            for (RevCommit c; (c = walk.next()) != null; ) {
                String path = privateChangeIn(repo, walk, c);
                if (path != null) return path;
            }
        }
        return null;
    }

    private static String privateChangeIn(Repository repo, RevWalk walk, RevCommit c) throws IOException {
        int parents = c.getParentCount();
        Set<String> privateUids = new HashSet<>();
        Map<String, ObjectId> introduced = new HashMap<>();
        try (TreeWalk tw = new TreeWalk(repo)) {
            tw.setRecursive(true);
            tw.addTree(c.getTree());
            for (RevCommit p : c.getParents()) tw.addTree(walk.parseCommit(p).getTree());
            while (tw.next()) {
                String path = tw.getPathString();
                ObjectId mine = tw.getObjectId(0);
                boolean present = tw.getRawMode(0) != 0;
                if (present && path.startsWith(PRIVATE_DIR)) privateUids.add(uidOf(path));
                if (!present) continue;
                boolean changed = true;
                for (int i = 1; i <= parents; i++) {
                    if (tw.getRawMode(i) != 0 && tw.getObjectId(i).equals(mine)) {
                        changed = false;
                        break;
                    }
                }
                if (changed) introduced.put(path, mine);
            }
        }
        for (String path : introduced.keySet()) {
            if (path.startsWith(PRIVATE_DIR)) return path;
        }
        if (privateUids.isEmpty()) return null;
        for (Map.Entry<String, ObjectId> e : introduced.entrySet()) {
            String text = new String(repo.open(e.getValue(), Constants.OBJ_BLOB).getBytes(), StandardCharsets.UTF_8);
            List<String> privateLines = removedLines(text,
                    MemoryDocumentService.withLinksOnlyTo(text, uid -> !privateUids.contains(uid)));
            if (privateLines.isEmpty()) continue;
            Set<String> before = new HashSet<>();
            for (RevCommit p : c.getParents()) before.addAll(linesAt(repo, walk.parseCommit(p), e.getKey()));
            for (String line : privateLines) {
                if (!before.contains(line)) return e.getKey();
            }
        }
        return null;
    }

    private static List<String> removedLines(String text, String filtered) {
        if (text.equals(filtered)) return List.of();
        Map<String, Integer> left = new HashMap<>();
        filtered.lines().forEach(l -> left.merge(l, 1, Integer::sum));
        List<String> removed = new ArrayList<>();
        text.lines().forEach(l -> {
            Integer n = left.get(l);
            if (n == null || n == 0) removed.add(l);
            else left.put(l, n - 1);
        });
        return removed;
    }

    private static List<String> linesAt(Repository repo, RevCommit commit, String path) throws IOException {
        try (TreeWalk tw = TreeWalk.forPath(repo, path, commit.getTree())) {
            if (tw == null) return List.of();
            return new String(repo.open(tw.getObjectId(0), Constants.OBJ_BLOB).getBytes(),
                    StandardCharsets.UTF_8).lines().toList();
        }
    }

    private static String uidOf(String path) {
        String name = path.substring(path.lastIndexOf('/') + 1);
        return name.endsWith(".md") ? name.substring(0, name.length() - 3) : name;
    }
}
