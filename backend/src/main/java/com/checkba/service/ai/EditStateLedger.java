// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * What became of the AI's edits after its turn ended (dev-board#2604).
 *
 * <p>The user accepts or rejects the AI's tracked changes in the editor, clicks "Undo this AI edit", or edits the
 * text by hand. None of that reaches the chat: the next turn replays the AI's earlier reply ("changed 0.05% to
 * 0.1%") and its quoted earlier reads, and the model answered from them, quoting a clause the user had rejected.
 *
 * <p>So at the end of a turn in which the AI wrote to the open Word document, the orchestrator reads the document
 * as the AI left it (final text paragraphs plus the AI's pending revisions) and records it here. At the start of
 * every later turn in the same conversation on the same file it reads the document again; {@link #reconcile}
 * compares the two and returns a reminder for the end of the user message: which AI revisions were accepted,
 * which are gone (rejected, undone or edited away), which are still pending, which paragraphs changed (as the AI
 * left them / now), and whether the user used "Undo this AI edit". Withdrawn edits are carried over when the AI
 * edits again, so a later turn still knows. In memory only: a backend restart forgets it.
 */
final class EditStateLedger {

    /** Author the editor worker signs AI edits with (office_thread.js AI_AUTHOR). */
    static final String AI_AUTHOR = "AI WorkDeck";
    static final int MAX_CONVERSATIONS = 200;
    static final int MAX_HUNKS = 8;
    static final int MAX_HUNK_PARAGRAPHS = 3;
    static final int EXCERPT = 300;
    static final int MAX_REVISIONS = 20;
    static final int MAX_EARLIER = 8;
    static final long LCS_CELL_LIMIT = 1_000_000L;

    record Revision(String type, String text) {}

    /** {@code aiRevisions} null = could not be listed. */
    record Snapshot(Long fileId, String fileName, List<String> paragraphs, List<Revision> aiRevisions) {}

    enum Verdict { ACCEPTED, WITHDRAWN, PENDING, RESOLVED }

    private static final class State {
        Snapshot baseline;
        boolean undone;
        List<String> withdrawnNow = List.of();
        final LinkedHashSet<String> earlier = new LinkedHashSet<>();
    }

    private final Map<String, State> states = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, State> eldest) {
            return size() > MAX_CONVERSATIONS;
        }
    });

    /** Whether the AI edited this file earlier in this conversation (worth reading the editor at turn start). */
    boolean tracks(String conversationId, Long fileId) {
        State s = conversationId == null ? null : states.get(conversationId);
        return s != null && s.baseline != null && fileId != null && Objects.equals(s.baseline.fileId(), fileId);
    }

    /** End of a turn in which the AI wrote to the document: this is the document as the AI left it. */
    void recordAiLeft(String conversationId, Snapshot snapshot) {
        if (conversationId == null || snapshot == null) return;
        synchronized (states) {
            State s = states.computeIfAbsent(conversationId, k -> new State());
            if (s.baseline != null && Objects.equals(s.baseline.fileId(), snapshot.fileId())) {
                for (String line : s.withdrawnNow) {
                    s.earlier.remove(line);
                    s.earlier.add(line);
                }
                while (s.earlier.size() > MAX_EARLIER) s.earlier.remove(s.earlier.iterator().next());
            } else {
                s.earlier.clear();
            }
            s.withdrawnNow = List.of();
            s.baseline = snapshot;
            s.undone = false;
        }
    }

    /** The user clicked "Undo this AI edit" for this conversation's latest round. */
    void noteUndo(String conversationId) {
        State s = conversationId == null ? null : states.get(conversationId);
        if (s != null) s.undone = true;
    }

    /**
     * Compares the document now with how the AI left it. Returns the reminder for the user message, or null when
     * nothing changed (or this conversation never edited this file).
     */
    String reconcile(String conversationId, Snapshot now, boolean english) {
        if (conversationId == null || now == null) return null;
        State s = states.get(conversationId);
        if (s == null || s.baseline == null || !Objects.equals(s.baseline.fileId(), now.fileId())) return null;
        Snapshot base = s.baseline;

        List<String> revisionLines = new ArrayList<>();
        List<String> withdrawn = new ArrayList<>();
        boolean revisionChange = false;
        if (base.aiRevisions() != null && now.aiRevisions() != null) {
            String baseText = String.join("\n", base.paragraphs());
            String nowText = String.join("\n", now.paragraphs());
            Map<String, Integer> remaining = new HashMap<>();
            for (Revision r : now.aiRevisions()) remaining.merge(key(r), 1, Integer::sum);
            int listed = 0;
            for (Revision r : base.aiRevisions()) {
                Verdict v;
                Integer left = remaining.get(key(r));
                if (left != null && left > 0) {
                    remaining.put(key(r), left - 1);
                    v = Verdict.PENDING;
                } else {
                    v = verdict(r, baseText, nowText);
                    revisionChange = true;
                }
                if (listed++ >= MAX_REVISIONS) continue;
                String line = revisionLine(r, v, english);
                revisionLines.add(line);
                if (v == Verdict.WITHDRAWN) withdrawn.add(line);
            }
            if (base.aiRevisions().size() > MAX_REVISIONS) {
                revisionLines.add(english ? "- … and " + (base.aiRevisions().size() - MAX_REVISIONS) + " more"
                        : "- ……另有 " + (base.aiRevisions().size() - MAX_REVISIONS) + " 处未列出");
            }
        }
        List<Hunk> hunks = diff(base.paragraphs(), now.paragraphs());
        s.withdrawnNow = List.copyOf(withdrawn);
        if (hunks.isEmpty() && !revisionChange && !s.undone && s.earlier.isEmpty()) return null;
        return render(now.fileName() != null ? now.fileName() : base.fileName(), s.undone, revisionLines,
                revisionChange || s.undone, hunks, new ArrayList<>(s.earlier), english);
    }

    // ---------------------------------------------------------------- verdicts

    private static String key(Revision r) {
        return (r.type() == null ? "" : r.type()) + '\u0000' + (r.text() == null ? "" : r.text());
    }

    /** A revision that is no longer pending: did its effect stay in the text or go away? */
    static Verdict verdict(Revision r, String baseText, String nowText) {
        String t = r.text() == null ? "" : r.text();
        if (t.isBlank()) return Verdict.RESOLVED;
        int before = count(baseText, t);
        int after = count(nowText, t);
        if ("Insert".equalsIgnoreCase(r.type())) return after >= before ? Verdict.ACCEPTED : Verdict.WITHDRAWN;
        if ("Delete".equalsIgnoreCase(r.type())) return after > before ? Verdict.WITHDRAWN : Verdict.ACCEPTED;
        return Verdict.RESOLVED;
    }

    static int count(String haystack, String needle) {
        if (needle.isEmpty()) return 0;
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + needle.length())) n++;
        return n;
    }

    private static String revisionLine(Revision r, Verdict v, boolean english) {
        boolean insert = "Insert".equalsIgnoreCase(r.type());
        boolean delete = "Delete".equalsIgnoreCase(r.type());
        String text = excerpt(r.text() == null ? "" : r.text().replace('\n', ' '));
        String what = english
                ? (insert ? "Inserted \"" + text + "\"" : delete ? "Deleted \"" + text + "\""
                        : "Formatting change" + (text.isBlank() ? "" : " on \"" + text + "\""))
                : (insert ? "新增「" + text + "」" : delete ? "删除「" + text + "」"
                        : "格式修改" + (text.isBlank() ? "" : "「" + text + "」"));
        String state = switch (v) {
            case ACCEPTED -> english ? "accepted by the user (now part of the document)" : "用户已接受（已成为正文）";
            case WITHDRAWN -> english
                    ? (insert ? "withdrawn: no longer in the document (rejected, undone or edited away)"
                            : "withdrawn: the deleted text is back in the document (rejected or undone)")
                    : (insert ? "已撤回：文档里已没有这段文字（被拒绝、撤销或改掉）"
                            : "已撤回：被删的文字已恢复（被拒绝或撤销）");
            case PENDING -> english ? "still pending (neither accepted nor rejected yet)" : "仍待处理（尚未接受或拒绝）";
            case RESOLVED -> english ? "no longer pending" : "已不再是待处理修订";
        };
        return "- " + what + english(english, ": ", "：") + state;
    }

    private static String english(boolean english, String en, String zh) {
        return english ? en : zh;
    }

    // ---------------------------------------------------------------- paragraph diff

    record Hunk(List<String> before, List<String> after) {}

    static List<Hunk> diff(List<String> b, List<String> a) {
        int nb = b.size();
        int na = a.size();
        int pre = 0;
        while (pre < nb && pre < na && b.get(pre).equals(a.get(pre))) pre++;
        int suf = 0;
        while (suf < nb - pre && suf < na - pre && b.get(nb - 1 - suf).equals(a.get(na - 1 - suf))) suf++;
        List<String> mb = b.subList(pre, nb - suf);
        List<String> ma = a.subList(pre, na - suf);
        List<Hunk> hunks = new ArrayList<>();
        if (mb.isEmpty() && ma.isEmpty()) return hunks;
        int n = mb.size();
        int m = ma.size();
        if ((long) (n + 1) * (m + 1) > LCS_CELL_LIMIT) {
            hunks.add(new Hunk(mb, ma));
            return hunks;
        }
        int[][] lcs = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--) {
            for (int j = m - 1; j >= 0; j--) {
                lcs[i][j] = mb.get(i).equals(ma.get(j)) ? lcs[i + 1][j + 1] + 1 : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
            }
        }
        int i = 0;
        int j = 0;
        List<String> hb = new ArrayList<>();
        List<String> ha = new ArrayList<>();
        while (i < n || j < m) {
            if (i < n && j < m && mb.get(i).equals(ma.get(j))) {
                flush(hunks, hb, ha);
                i++;
                j++;
            } else if (j >= m || (i < n && lcs[i + 1][j] >= lcs[i][j + 1])) {
                hb.add(mb.get(i++));
            } else {
                ha.add(ma.get(j++));
            }
        }
        flush(hunks, hb, ha);
        return hunks;
    }

    private static void flush(List<Hunk> hunks, List<String> hb, List<String> ha) {
        if (hb.isEmpty() && ha.isEmpty()) return;
        hunks.add(new Hunk(List.copyOf(hb), List.copyOf(ha)));
        hb.clear();
        ha.clear();
    }

    // ---------------------------------------------------------------- rendering

    private static String render(String fileName, boolean undone, List<String> revisionLines, boolean showRevisions,
                                 List<Hunk> hunks, List<String> earlier, boolean english) {
        String name = fileName == null || fileName.isBlank() ? (english ? "the open document" : "当前文档") : fileName;
        StringBuilder out = new StringBuilder("\n\n");
        if (english) {
            out.append("[System reminder] Since your last edits to ").append(name)
                    .append(" in this conversation, the user has acted on the document. The system read the editor's current ")
                    .append("content; it is authoritative. Your earlier replies, and document text quoted from earlier turns, ")
                    .append("describe the document before these changes: do not quote them as its current wording. Answer from ")
                    .append("the current text (re-read the document if you need more than is shown here), and do not describe ")
                    .append("a withdrawn edit as pending or in force.\n");
            if (undone) out.append("- The user clicked \"Undo this AI edit\": all your edits from your last editing reply were undone.\n");
        } else {
            out.append("[系统提醒] 自你在本对话中上次修改「").append(name)
                    .append("」以来，用户动过这份文档。以下由系统读取编辑器当前内容得出，以此为准；")
                    .append("你之前的回答、以及之前各轮读到并引用的文档内容，描述的是这些改动之前的版本，不要再当作文档现在的措辞引用。")
                    .append("回答以当前正文为准（这里没列出的内容需要时重新读取文档），已撤回的修改不要再说成待处理或已生效。\n");
            if (undone) out.append("- 用户点了「撤销本次 AI 修改」：你上一轮修改文档的内容已全部撤销。\n");
        }
        if (showRevisions && !revisionLines.isEmpty()) {
            out.append(english ? "Your tracked changes, as of now:\n" : "你此前留下的修订，现在的状态：\n");
            revisionLines.forEach(l -> out.append(l).append('\n'));
        }
        if (!hunks.isEmpty()) {
            out.append(english ? "Content that changed (as you left it → now):\n" : "有变化的内容（你上次改完时 → 现在）：\n");
            int shown = 0;
            for (Hunk h : hunks) {
                if (shown++ >= MAX_HUNKS) break;
                String was = paragraphs(h.before(), h.after(), english);
                String now = paragraphs(h.after(), h.before(), english);
                out.append(english ? "- Was: " : "- 原：").append(was).append('\n')
                        .append(english ? "  Now: " : "  现：").append(now).append('\n');
            }
            if (hunks.size() > MAX_HUNKS) {
                out.append(english ? "- … " + (hunks.size() - MAX_HUNKS) + " more changed places not listed; re-read the document.\n"
                        : "- ……另有 " + (hunks.size() - MAX_HUNKS) + " 处变化未列出，需要时重新读取文档。\n");
            }
        }
        if (!earlier.isEmpty()) {
            out.append(english ? "Earlier in this conversation the user also withdrew these edits of yours:\n"
                    : "本对话更早时，用户还撤回过你的这些修改：\n");
            earlier.forEach(l -> out.append(l).append('\n'));
        }
        return out.toString().stripTrailing();
    }

    /** The paragraphs of one side, cut around where they differ from the other side when long. */
    private static String paragraphs(List<String> side, List<String> other, boolean english) {
        if (side.isEmpty()) return english ? "(nothing)" : "（无）";
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < side.size() && k < MAX_HUNK_PARAGRAPHS; k++) {
            if (k > 0) sb.append(" / ");
            String p = side.get(k);
            String o = k < other.size() ? other.get(k) : "";
            sb.append(english ? "\"" : "「").append(window(p, o)).append(english ? "\"" : "」");
        }
        if (side.size() > MAX_HUNK_PARAGRAPHS) {
            sb.append(english ? " (+" + (side.size() - MAX_HUNK_PARAGRAPHS) + " more)"
                    : "（另有 " + (side.size() - MAX_HUNK_PARAGRAPHS) + " 段）");
        }
        return sb.toString();
    }

    private static String window(String p, String other) {
        String text = p.replace('\n', ' ');
        if (text.length() <= EXCERPT) return text;
        int common = 0;
        while (common < text.length() && common < other.length() && text.charAt(common) == other.charAt(common)) common++;
        int start = Math.max(0, Math.min(common - 100, text.length() - EXCERPT));
        return (start > 0 ? "…" : "") + text.substring(start, start + EXCERPT) + (start + EXCERPT < text.length() ? "…" : "");
    }

    private static String excerpt(String s) {
        return s.length() <= 120 ? s : s.substring(0, 120) + "…";
    }
}
