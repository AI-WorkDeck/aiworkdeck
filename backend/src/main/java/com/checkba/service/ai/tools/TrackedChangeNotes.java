// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.service.LangText;
import com.checkba.model.entity.ProjectFile;
import com.checkba.service.DocxPendingRevisionText;
import com.checkba.service.ProjectFileService;
import com.checkba.util.LogSafe;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * Says, inside what a doc_* read gives the model, which words are tracked changes nobody has accepted yet.
 *
 * <p>The editor hands out its final text: inserted words look like settled ones. And for some Word files (a paragraph
 * with {@code w:framePr} in a table cell is one way) the editor loses the tracked changes while opening the file, so
 * deleted words come back as ordinary text. Two sources are therefore put side by side: the changes the editor lists
 * (they include edits not saved yet) and the changes the saved file records. A change the file records, the editor
 * does not list, and whose words stand in the text just read is reported as uncertain: the editor may have lost it, or
 * the user may have just accepted or rejected it without saving. The texts themselves are never altered.
 */
public final class TrackedChangeNotes {

    private static final Logger log = LoggerFactory.getLogger(TrackedChangeNotes.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int REVISION_LIMIT = 500;
    private static final int MAX_ITEMS = 40;
    private static final int MAX_QUOTE = 200;
    /** How much of the paragraph around a change must be in a text before the change counts as shown there. */
    private static final int CONTEXT = 20;
    /** A shorter text than this is only recognised when it is the whole paragraph. */
    private static final int MIN_MATCH = 6;
    static final String FIELD = "trackedChanges";

    private TrackedChangeNotes() {}

    /** One change, whitespace removed: its words are {@code paragraph[start, end)}. */
    private record Change(boolean deleted, String quote, String paragraph, int start, int end) {
        String text() { return paragraph.substring(start, end); }
    }

    /** What the two sources say. {@code lost}: recorded in the file, not listed by the editor. */
    private record Sources(List<Change> inserted, int deletedCount, List<Change> lost, List<String> warnings) {}

    /** A read result with the notes added in front; anything that is not a successful read comes back untouched. */
    static String annotate(String raw, BiFunction<String, Map<String, Object>, String> bridge, ProjectFileService files) {
        ObjectNode read = object(raw);
        if (read == null) return raw;
        try {
            Sources sources = sources(read, bridge, files);
            return sources == null ? raw : MAPPER.writeValueAsString(notes(read, sources));
        } catch (Exception e) {
            log.warn("tracked change notes failed: {}", LogSafe.why(e));
            return raw;
        }
    }

    /** The same for doc_list_revisions: says none is accepted yet, and adds those only the file records. */
    static String annotateList(String raw, ProjectFileService files) {
        ObjectNode list = object(raw);
        if (list == null) return raw;
        try {
            Sources sources = sources(null, (action, params) -> raw, files);
            if (sources == null) return raw;
            ObjectNode out = MAPPER.createObjectNode();
            ObjectNode top = out.putObject(FIELD);
            top.put("notice", LangText.of("以下修订都还没有被接受或拒绝：Delete 是已用修订删除的文字，Insert 是修订插入的文字。",
                    "None of these changes has been accepted or rejected yet: Delete is text deleted as a tracked change, Insert is text inserted as one."));
            addUncertain(top, sources.lost(), sources.warnings());
            out.setAll(list);
            return MAPPER.writeValueAsString(out);
        } catch (Exception e) {
            log.warn("tracked change notes failed: {}", LogSafe.why(e));
            return raw;
        }
    }

    /** For a plain-text report over {@code texts}: the uncertain changes as lines, or an empty string. */
    static String uncertainLines(List<String> texts, String rawList, ProjectFileService files) {
        try {
            Sources sources = sources(null, (action, params) -> rawList, files);
            if (sources == null) return "";
            List<Change> shown = sources.lost().stream()
                    .filter(c -> texts.stream().anyMatch(t -> shows(c, strip(t)))).toList();
            if (shown.isEmpty() && sources.warnings().isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            sources.warnings().forEach(w -> sb.append(w).append('\n'));
            if (!shown.isEmpty()) sb.append(uncertainNotice()).append('\n');
            shown.stream().limit(MAX_ITEMS).forEach(c -> sb.append("- ").append(uncertain(c)).append('\n'));
            return sb.append('\n').toString();
        } catch (Exception e) {
            log.warn("tracked change notes failed: {}", LogSafe.why(e));
            return "";
        }
    }

    /**
     * For the selection or cursor paragraph sent along with a message, where only the saved file is at hand: which of
     * its words the file records as tracked changes. Empty when the file records none of them.
     */
    public static String forPassage(String passage, byte[] savedFile) {
        List<DocxPendingRevisionText.Change> recorded = DocxPendingRevisionText.pendingChanges(savedFile);
        if (recorded == null || recorded.isEmpty() || passage == null) return "";
        StringBuilder sb = new StringBuilder();
        List<String> texts = pieces(passage);
        Set<String> lines = new LinkedHashSet<>();
        for (DocxPendingRevisionText.Change r : recorded) {
            Change c = fromFile(r);
            if (texts.stream().anyMatch(t -> shows(c, t))) lines.add(uncertain(c));
        }
        if (lines.isEmpty()) return "";
        sb.append(LangText.of("按上次存盘的文件，这段文字里有尚未接受或拒绝的修订。已用修订删除的不要当作有效条款；拿不准时告诉用户以 Word 里看到的为准：",
                "According to the file as last saved, this passage holds tracked changes nobody has accepted or rejected yet. Do not treat words deleted as a tracked change as being in force; when unsure, tell the user that what Word shows is authoritative:")).append('\n');
        lines.stream().limit(MAX_ITEMS).forEach(l -> sb.append("- ").append(l).append('\n'));
        return sb.toString();
    }

    // ---- the two sources ----

    private static Sources sources(ObjectNode read, BiFunction<String, Map<String, Object>, String> bridge,
                                   ProjectFileService files) {
        String rawList = bridge.apply("list_revisions", Map.of("limit", REVISION_LIMIT));
        if (rawList == null) return null;
        List<String> warnings = new ArrayList<>();
        JsonNode list = object(rawList);
        if (list == null || !list.path("revisions").isArray()) {
            list = null;
            warnings.add(LangText.of("没能读到编辑器的修订清单，文中哪些字是尚未接受的修订可能没有标全，以 Word 里看到的为准，并把这一点告诉用户。",
                    "The editor's list of tracked changes could not be read, so unaccepted changes in this text may not all be marked. What Word shows is authoritative; tell the user so."));
        }
        String readFrom = read == null ? null : read.path("sourceFileId").asText(null);
        String listFrom = list == null ? null : list.path("sourceFileId").asText(null);
        if (readFrom != null && listFrom != null && !readFrom.equals(listFrom)) {
            list = null;   // the user switched documents between the two calls
            warnings.add(LangText.of("读取时用户切换了文档，修订没有核对，请重新读取一次。",
                    "The user switched documents during this read, so tracked changes were not checked. Read again."));
        }

        List<Change> inserted = new ArrayList<>();
        Map<Boolean, List<String>> listed = Map.of(true, new ArrayList<>(), false, new ArrayList<>());
        if (list != null) fromEditor(list.get("revisions"), inserted, listed);

        List<Change> lost = new ArrayList<>();
        String fileId = readFrom != null ? readFrom : listFrom;
        if (fileId != null && files != null) {
            List<DocxPendingRevisionText.Change> recorded = recorded(fileId, files, warnings);
            Map<String, Integer> inFile = new HashMap<>();
            for (DocxPendingRevisionText.Change r : recorded) {
                inFile.merge(r.deleted() + strip(r.text()), 1, Integer::sum);
            }
            for (DocxPendingRevisionText.Change r : recorded) {
                Change c = fromFile(r);
                String text = c.text();
                long inEditor = listed.get(c.deleted()).stream().filter(piece -> piece.equals(text)
                        || text.length() >= MIN_MATCH && piece.contains(text)).count();
                if (inEditor < inFile.get(c.deleted() + text)) lost.add(c);
            }
        }
        int deletedCount = listed.get(true).size();
        if (inserted.isEmpty() && deletedCount == 0 && lost.isEmpty() && warnings.isEmpty()) return null;
        return new Sources(inserted, deletedCount, lost, warnings);
    }

    /**
     * The editor cuts one change into several rows (formatting, paragraph ends); {@code listed} gets the words of
     * neighbouring rows of one kind joined, one entry per paragraph.
     */
    private static void fromEditor(JsonNode rows, List<Change> inserted, Map<Boolean, List<String>> listed) {
        StringBuilder joined = new StringBuilder();
        Boolean kind = null;
        for (JsonNode row : rows) {
            String type = row.path("type").asText("");
            Boolean deleted = "Delete".equals(type) ? Boolean.TRUE : "Insert".equals(type) ? Boolean.FALSE : null;
            if (deleted == null) continue;
            if (!deleted.equals(kind) || !row.path("contiguous").asBoolean(false)) {
                flush(joined, kind, listed);
                kind = deleted;
            }
            String text = row.path("text").asText("");
            joined.append(text);
            if (!deleted) inserted.addAll(insertedPieces(row, text));
        }
        flush(joined, kind, listed);
    }

    private static void flush(StringBuilder joined, Boolean kind, Map<Boolean, List<String>> listed) {
        if (kind != null) for (String piece : joined.toString().split("[\\r\\n]+")) {
            if (!strip(piece).isEmpty()) listed.get(kind).add(strip(piece));
        }
        joined.setLength(0);
    }

    private static List<Change> insertedPieces(JsonNode row, String text) {
        List<Change> pieces = new ArrayList<>();
        String[] lines = text.split("[\\r\\n]+");
        String paragraph = row.path("paragraph").asText("");
        for (String line : lines) {
            String words = strip(line);
            if (words.isEmpty()) continue;
            String around = words;
            int at = 0;
            int start = row.path("start").asInt(-1);
            if (lines.length == 1 && start >= 0 && start <= paragraph.length()
                    && (paragraph.startsWith(line, start) || line.startsWith(paragraph.substring(start)))) {
                String before = strip(paragraph.substring(0, start));
                String after = start + line.length() < paragraph.length() ? strip(paragraph.substring(start + line.length())) : "";
                around = before + words + after;
                at = before.length();
            }
            pieces.add(new Change(false, line.strip(), around, at, at + words.length()));
        }
        return pieces;
    }

    private static List<DocxPendingRevisionText.Change> recorded(String fileId, ProjectFileService files, List<String> warnings) {
        List<DocxPendingRevisionText.Change> recorded = null;
        try {
            ProjectFile file = ToolFileGuard.inProject(files, Long.valueOf(fileId));
            String name = file == null || file.getName() == null ? "" : file.getName().toLowerCase(java.util.Locale.ROOT);
            // only docx is compared; other formats have no such record to read here
            if (file != null && !name.endsWith(".docx") && !name.endsWith(".docm")) return List.of();
            if (file != null) recorded = DocxPendingRevisionText.pendingChanges(files.getFileBytes(file.getId()));
        } catch (Exception e) {
            log.warn("saved file not compared: {}", LogSafe.why(e));
        }
        if (recorded != null) return recorded;
        warnings.add(LangText.of("没能与原文件核对修订，文中可能有已用修订删除的字没有标出来，以 Word 里看到的为准，并把这一点告诉用户。",
                "The tracked changes could not be checked against the saved file, so deleted words may be in this text unmarked. What Word shows is authoritative; tell the user so."));
        return List.of();
    }

    private static Change fromFile(DocxPendingRevisionText.Change r) {
        String before = strip(r.paragraph().substring(0, r.start()));
        String words = strip(r.text());
        return new Change(r.deleted(), r.text().strip(), before + words + strip(r.paragraph().substring(r.end())),
                before.length(), before.length() + words.length());
    }

    // ---- where the words stand in the result ----

    private static ObjectNode notes(ObjectNode read, Sources sources) {
        Set<Change> uncertain = new LinkedHashSet<>();
        Set<String> own = new LinkedHashSet<>();
        boolean marked = mark(read, true, sources, uncertain, own);
        if (!marked && uncertain.isEmpty() && sources.warnings().isEmpty() && sources.deletedCount() == 0) return read;

        ObjectNode out = MAPPER.createObjectNode();
        ObjectNode top = out.putObject(FIELD);
        if (marked) top.put("notice", LangText.of("文中有修订插入、尚未接受的文字，逐处写在各段的 trackedChanges 里；它们还不是定稿内容，回答时要说明。",
                "Some words here were inserted as tracked changes and are not accepted yet; each is named in the trackedChanges of its paragraph. They are not settled text: say so when you answer."));
        if (!own.isEmpty()) {
            ArrayNode items = top.putArray("here");
            own.stream().limit(MAX_ITEMS).forEach(items::add);
        }
        if (sources.deletedCount() > 0) {
            top.put("deletedNotShown", LangText.of("全文另有 " + sources.deletedCount() + " 处文字已用修订删除、尚未接受，没有放进上面的正文；要知道删了什么，用 doc_list_revisions。",
                    sources.deletedCount() + " passages of the document are deleted as tracked changes and not accepted yet; they are left out of the text. Use doc_list_revisions to see them."));
        }
        addUncertain(top, new ArrayList<>(uncertain), sources.warnings());
        out.setAll(read);
        return out;
    }

    /** Adds the notes to the object each text belongs to; those of the outermost object go to {@code own}. */
    private static boolean mark(ObjectNode node, boolean outermost, Sources sources, Set<Change> uncertain, Set<String> own) {
        List<String> texts = new ArrayList<>();
        List<ObjectNode> children = new ArrayList<>();
        node.elements().forEachRemaining(n -> split(n, texts, children));
        Set<String> notes = new LinkedHashSet<>();
        boolean marked = false;
        for (String text : texts) {
            for (Change c : sources.inserted()) {
                if (!shows(c, text)) continue;
                marked = true;
                notes.add(c.text().equals(text)
                        ? LangText.of("这一段全部是修订插入的文字，尚未接受", "This whole paragraph was inserted as a tracked change, not accepted yet")
                        : LangText.of("修订插入，尚未接受：", "Inserted as a tracked change, not accepted yet: ") + quote(c));
            }
            for (Change c : sources.lost()) {
                if (!shows(c, text)) continue;
                uncertain.add(c);
                notes.add(uncertain(c));
            }
        }
        for (ObjectNode child : children) marked |= mark(child, false, sources, uncertain, own);
        if (outermost) own.addAll(notes);
        else if (!notes.isEmpty()) {
            ArrayNode items = node.putArray(FIELD);
            notes.stream().limit(MAX_ITEMS).forEach(items::add);
        }
        return marked;
    }

    private static void split(JsonNode n, List<String> texts, List<ObjectNode> children) {
        if (n.isTextual()) {
            texts.addAll(pieces(n.asText()));
        } else if (n instanceof ObjectNode o) {
            children.add(o);
        } else if (n.isArray()) {
            n.forEach(e -> split(e, texts, children));
        }
    }

    /** The text, and when it spans paragraphs also its first and last line: those two may be cut in mid-paragraph. */
    private static List<String> pieces(String raw) {
        List<String> pieces = new ArrayList<>(List.of(strip(raw)));
        String[] lines = raw.strip().split("[\\r\\n]+");
        if (lines.length > 1) {
            pieces.add(strip(lines[0]) + "…");
            pieces.add(strip(lines[lines.length - 1]) + "…");
        }
        pieces.removeIf(String::isEmpty);
        return pieces;
    }

    /** The words with their surroundings are in {@code text}, or {@code text} is a piece of that paragraph reaching into them. */
    private static boolean shows(Change c, String text) {
        String around = c.paragraph().substring(Math.max(0, c.start() - CONTEXT), Math.min(c.paragraph().length(), c.end() + CONTEXT));
        if (around.length() < MIN_MATCH) return text.equals(around);
        if (text.contains(around)) return true;
        String piece = text.endsWith("…") ? text.substring(0, text.length() - 1) : text;
        if (piece.length() < MIN_MATCH) return false;
        int at = c.paragraph().indexOf(piece);
        return at >= 0 && at < c.end() && at + piece.length() > c.start();
    }

    // ---- wording ----

    private static void addUncertain(ObjectNode top, List<Change> uncertain, List<String> warnings) {
        if (!uncertain.isEmpty()) {
            top.put("uncertain", uncertainNotice());
            ArrayNode items = top.putArray("uncertainItems");
            uncertain.stream().map(TrackedChangeNotes::uncertain).distinct().limit(MAX_ITEMS).forEach(items::add);
        }
        if (!warnings.isEmpty()) top.put("warning", String.join(" ", warnings));
    }

    private static String uncertainNotice() {
        return LangText.of("下列文字在原文件里是修订，编辑器却没有显示为修订：可能是编辑器打开时没认出来，也可能是用户刚处理过还没存盘。"
                        + "已用修订删除的不要当作有效条款；回答里要告诉用户：编辑器里看不到这几处修订，请用 Word 或 WPS 打开原文件核对，以 Word 里看到的为准。不要让用户以编辑器里看到的为准。",
                "The saved file records the words below as tracked changes, but the editor does not show them as such: the editor may have failed to recognise them, or the user has just accepted or rejected them without saving. "
                        + "Do not treat words deleted as a tracked change as being in force, and tell the user that the editor does not show these places as tracked changes, so they should open the original file in Word or WPS and rely on what it shows there. Do not tell the user to rely on what the editor shows.");
    }

    private static String uncertain(Change c) {
        return (c.deleted() ? LangText.of("原文件里已用修订删除，尚未接受：", "Deleted as a tracked change in the file, not accepted yet: ")
                : LangText.of("原文件里是修订插入，尚未接受：", "Inserted as a tracked change in the file, not accepted yet: ")) + quote(c);
    }

    private static String quote(Change c) {
        String q = c.quote();
        return LangText.of("「", "\"") + (q.length() <= MAX_QUOTE ? q : q.substring(0, MAX_QUOTE) + "…") + LangText.of("」", "\"");
    }

    private static String strip(String s) {
        return s == null ? "" : s.replaceAll("[\\s\\u00A0\\u200B\\u2060\\uFEFF]+", "");
    }

    private static ObjectNode object(String raw) {
        if (raw == null || !raw.startsWith("{")) return null;
        try {
            return MAPPER.readTree(raw) instanceof ObjectNode o && !o.hasNonNull("error")
                    && o.path("success").asBoolean(true) ? o : null;
        } catch (Exception e) {
            return null;
        }
    }
}
