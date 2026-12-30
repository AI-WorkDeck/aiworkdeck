// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.model.entity.ProjectFile;
import com.checkba.service.DocxPendingRevisionText;
import com.checkba.service.LangText;
import com.checkba.service.ProjectFileService;
import com.checkba.service.file.ProjectFileTextExtractor;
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
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * Says, inside what a doc_* read gives the model, which words are tracked changes nobody has accepted yet.
 *
 * <p>The editor hands out its final text: inserted words look like settled ones. And for some Word files (a paragraph
 * with {@code w:framePr} in a table cell is one way) the editor loses the tracked changes while opening the file, so
 * deleted words come back as ordinary text. Two sources are therefore put side by side: the changes the editor lists
 * (they include edits not saved yet) and the changes the saved file records.
 *
 * <p>Which paragraph a change belongs to is never guessed from its words, because contracts repeat themselves. A change
 * the editor lists is put on the paragraph whose number the editor gives. A change only the file records has no such
 * number, so it goes into one list in front of the text. The texts themselves are never altered.
 */
public final class TrackedChangeNotes {

    private static final Logger log = LoggerFactory.getLogger(TrackedChangeNotes.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** The most rows the editor gives; a list this long may be cut. */
    static final int REVISION_LIMIT = 500;
    private static final int MAX_ITEMS = 40;
    /** The list sent along with every message is kept shorter. */
    private static final int MAX_PASSAGE_ITEMS = 20;
    private static final int MAX_QUOTE = 200;
    /** How many characters before and after a change are quoted to find it by. */
    private static final int CONTEXT = 12;
    /** Shorter words than this are not looked for inside a longer change. */
    private static final int MIN_MATCH = 6;
    static final String FIELD = "trackedChanges";

    private TrackedChangeNotes() {}

    /**
     * Words the editor lists as inserted. {@code paragraph}: number of the body paragraph, -1 in a table, header,
     * footer or note. {@code table}/{@code cell} are empty when the editor did not name them.
     */
    private record Inserted(String text, int paragraph, boolean inTable, String table, String cell) {}

    /** {@code recorded}: what only the file says, one line each. {@code compared} = the editor's list was at hand. */
    private record Sources(List<Inserted> inserted, int deletedCount, List<String> recorded, boolean compared, List<String> warnings) {}

    /** A read result with the notes added in front; anything that is not a successful read comes back untouched. */
    static String annotate(String raw, BiFunction<String, Map<String, Object>, String> bridge, ProjectFileService files) {
        ObjectNode read = object(raw);
        if (read == null) return raw;
        try {
            String rawList = bridge.apply("list_revisions", Map.of("limit", REVISION_LIMIT));
            Sources sources = sources(fileId(read), rawList, files);
            return sources == null ? raw : notes(raw, read, sources);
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
            Sources sources = sources(fileId(list), raw, files);
            if (sources == null) return raw;
            ObjectNode out = MAPPER.createObjectNode();
            ObjectNode top = out.putObject(FIELD);
            if (!sources.inserted().isEmpty() || sources.deletedCount() > 0) {
                top.put("notice", LangText.of("以下修订都还没有被接受或拒绝：Delete 是已用修订删除的文字，不要当作有效条款；Insert 是修订插入的文字。",
                        "None of these changes has been accepted or rejected yet: Delete is text deleted as a tracked change, do not treat it as being in force; Insert is text inserted as one."));
            }
            addRecorded(top, sources);
            out.setAll(list);
            return MAPPER.writeValueAsString(out);
        } catch (Exception e) {
            log.warn("tracked change notes failed: {}", LogSafe.why(e));
            return raw;
        }
    }

    /** For a plain-text report on the document {@code readFrom}: the changes only the file records, or an empty string. */
    static String recordedLines(String readFrom, String rawList, ProjectFileService files) {
        try {
            Sources sources = sources(readFrom, rawList, files);
            if (sources == null) return "";
            StringBuilder sb = new StringBuilder();
            sources.warnings().forEach(w -> sb.append(w).append('\n'));
            if (!sources.recorded().isEmpty()) {
                sb.append(recordedNotice(sources.compared())).append('\n');
                capped(sources.recorded(), MAX_ITEMS).forEach(l -> sb.append("- ").append(l).append('\n'));
            }
            return sb.isEmpty() ? "" : sb.append('\n').toString();
        } catch (Exception e) {
            log.warn("tracked change notes failed: {}", LogSafe.why(e));
            return "";
        }
    }

    /**
     * For the selection or cursor paragraph sent along with a message, where only the saved file is at hand: every
     * change that file records, without judging which of them the passage touches. Empty when it records none.
     */
    public static String forPassage(byte[] savedFile) {
        List<DocxPendingRevisionText.Change> recorded = DocxPendingRevisionText.pendingChanges(savedFile);
        if (recorded == null) return savedFile == null ? "" : notCompared() + "\n";
        if (recorded.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(recordedNotice(false)).append('\n');
        capped(describe(recorded, Map.of()), MAX_PASSAGE_ITEMS).forEach(l -> sb.append("- ").append(l).append('\n'));
        return sb.toString();
    }

    /** What to say when the saved file could not be read at all. */
    public static String notCompared() {
        return LangText.of("没能与原文件核对修订，文中可能有已用修订删除的字没有标出来，以 Word 或 WPS 里看到的为准，并把这一点告诉用户。",
                "The tracked changes could not be checked against the saved file, so deleted words may be in this text unmarked. What Word or WPS shows is authoritative; tell the user so.");
    }

    /** Whether two replies came from the same document; one that does not say which it came from counts as another. */
    static boolean sameFile(String readFrom, String listFrom) {
        return java.util.Objects.equals(readFrom, listFrom);
    }

    static String fileId(JsonNode reply) {
        return reply == null || !reply.hasNonNull("sourceFileId") ? null : reply.get("sourceFileId").asText();
    }

    static String switched() {
        return LangText.of("读取时用户可能切换了文档，修订没有核对。请重新读取一次，再回答。",
                "The user may have switched documents during this read, so tracked changes were not checked. Read again before answering.");
    }

    // ---- the two sources ----

    private static Sources sources(String readFrom, String rawList, ProjectFileService files) {
        if (rawList == null) return null;
        List<String> warnings = new ArrayList<>();
        JsonNode list = object(rawList);
        JsonNode rows = list == null || !list.path("revisions").isArray() ? null : list.get("revisions");
        if (rows == null) {
            warnings.add(LangText.of("没能读到编辑器的修订清单，文中哪些字是尚未接受的修订可能没有标全，以 Word 或 WPS 里看到的为准，并把这一点告诉用户。",
                    "The editor's list of tracked changes could not be read, so unaccepted changes in this text may not all be marked. What Word or WPS shows is authoritative; tell the user so."));
        } else if (!sameFile(readFrom, fileId(list))) {
            // neither document's changes may be written onto the other's text
            return new Sources(List.of(), 0, List.of(), false, List.of(switched()));
        }

        List<Inserted> inserted = new ArrayList<>();
        Map<Boolean, List<String>> listed = Map.of(true, new ArrayList<>(), false, new ArrayList<>());
        if (rows != null) fromEditor(rows, inserted, listed);
        int deletedCount = listed.get(true).size();

        List<String> recorded = List.of();
        if (readFrom == null) {
            if (rows != null) warnings.add(notCompared());   // the editor could not say which file this is
        } else if (files != null) {
            List<DocxPendingRevisionText.Change> all = recorded(readFrom, files, warnings);
            Map<DocxPendingRevisionText.Change, String> remarks = new HashMap<>();
            List<DocxPendingRevisionText.Change> missing = rows == null ? all : missing(all, listed, remarks);
            if (rows != null && rows.size() >= REVISION_LIMIT) {
                if (!missing.isEmpty()) {
                    warnings.add(LangText.of("这份文件的修订太多，编辑器的清单只到第 " + REVISION_LIMIT + " 条，后面的没有逐条核对，以 Word 或 WPS 里看到的为准。",
                            "This file has so many tracked changes that the editor's list stops at " + REVISION_LIMIT + "; the rest were not checked one by one. What Word or WPS shows is authoritative."));
                }
            } else {
                recorded = describe(missing, remarks);
            }
        }
        if (inserted.isEmpty() && deletedCount == 0 && recorded.isEmpty() && warnings.isEmpty()) return null;
        return new Sources(inserted, deletedCount, recorded, rows != null, warnings);
    }

    /**
     * The editor cuts one change into several rows (formatting, paragraph ends); {@code listed} gets the words of
     * neighbouring rows of one kind joined, one entry per paragraph.
     */
    private static void fromEditor(JsonNode rows, List<Inserted> inserted, Map<Boolean, List<String>> listed) {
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
            joined.append(row.path("text").asText(""));
            if (!deleted) insertedLines(row, inserted);
        }
        flush(joined, kind, listed);
    }

    private static void flush(StringBuilder joined, Boolean kind, Map<Boolean, List<String>> listed) {
        if (kind != null) for (String piece : joined.toString().split("[\\r\\n]+")) {
            if (!strip(piece).isEmpty()) listed.get(kind).add(strip(piece));
        }
        joined.setLength(0);
    }

    /** One entry per paragraph: the row carries the number of the paragraph it starts in, the next line is the next one. */
    private static void insertedLines(JsonNode row, List<Inserted> inserted) {
        String text = row.path("text").asText("").replace("\r\n", "\n").replace('\r', '\n');
        String paragraph = row.path("paragraph").asText("");
        int start = row.path("start").asInt(-1);
        String rest = start >= 0 && start <= paragraph.length() ? paragraph.substring(start) : "";
        int number = row.path("paraKey").asInt(-1);
        int from = 0;
        for (int i = 0; i <= text.length(); i++) {
            if (i < text.length() && text.charAt(i) != '\n') continue;
            String line = text.substring(from, i).strip();
            if (!strip(line).isEmpty()) {
                inserted.add(new Inserted(line, number, row.path("inTable").asBoolean(false),
                        row.path("tableName").asText(""), row.path("cellName").asText("")));
            }
            from = i + 1;
            // a line break inside the paragraph stands in the paragraph's own text and does not start a new one
            boolean lineBreak = i < rest.length() && rest.startsWith(text.substring(0, Math.min(i + 1, text.length())));
            if (number >= 0 && !lineBreak) number++;
        }
    }

    private static List<DocxPendingRevisionText.Change> recorded(String fileId, ProjectFileService files, List<String> warnings) {
        try {
            ProjectFile file = files.getFile(Long.valueOf(fileId));
            // another project's file, or one the lawyer keeps from the AI, is not read here either
            if (file != null && ToolFileGuard.rejectIfOutsideProject(file) == null && ToolFileGuard.rejectIfCannotRead(file, null) == null) {
                String name = file.getName() == null ? "" : file.getName().toLowerCase(Locale.ROOT);
                // only docx is compared; other formats have no such record to read here
                if (!name.endsWith(".docx") && !name.endsWith(".docm")) return List.of();
                List<DocxPendingRevisionText.Change> recorded = DocxPendingRevisionText.pendingChanges(
                        files.getFileBytes(file.getId(), (int) ProjectFileTextExtractor.MAX_BYTES));
                if (recorded != null) return recorded;
            }
        } catch (Exception e) {
            log.warn("saved file not compared: {}", LogSafe.why(e));
        }
        warnings.add(notCompared());
        return List.of();
    }

    /**
     * The changes the file records and the editor does not list, each listed change answering for one recorded change
     * only. Of several recorded changes with the same words, some of them listed, nobody can say which one is missing:
     * {@code remarks} then says so.
     */
    private static List<DocxPendingRevisionText.Change> missing(List<DocxPendingRevisionText.Change> recorded,
            Map<Boolean, List<String>> listed, Map<DocxPendingRevisionText.Change, String> remarks) {
        Map<Boolean, List<String>> left = Map.of(true, new ArrayList<>(listed.get(true)), false, new ArrayList<>(listed.get(false)));
        Map<String, Integer> total = new HashMap<>();
        Map<String, Integer> found = new HashMap<>();
        List<DocxPendingRevisionText.Change> open = new ArrayList<>();
        for (DocxPendingRevisionText.Change c : recorded) {
            total.merge(key(c), 1, Integer::sum);
            if (left.get(c.deleted()).remove(strip(c.text()))) found.merge(key(c), 1, Integer::sum);
            else open.add(c);
        }
        // the user went on typing in, or deleted more around, a change the file already records
        open.removeIf(c -> {
            String words = strip(c.text());
            List<String> pieces = left.get(c.deleted());
            for (int i = 0; words.length() >= MIN_MATCH && i < pieces.size(); i++) {
                int at = pieces.get(i).indexOf(words);
                if (at < 0) continue;
                String piece = pieces.remove(i);
                pieces.add(piece.substring(0, at) + "\n" + piece.substring(at + words.length()));
                found.merge(key(c), 1, Integer::sum);
                return true;
            }
            return false;
        });
        for (DocxPendingRevisionText.Change c : open) {
            int shown = found.getOrDefault(key(c), 0);
            if (shown > 0) remarks.put(c, LangText.of("（同样的字在原文件里有 " + total.get(key(c)) + " 处修订，编辑器显示了 " + shown + " 处，分不清是哪一处）",
                    " (the file has " + total.get(key(c)) + " tracked changes with these words, the editor shows " + shown + "; which one is missing cannot be told)"));
        }
        return open;
    }

    private static String key(DocxPendingRevisionText.Change c) { return c.deleted() + strip(c.text()); }

    // ---- putting the notes where they belong ----

    private static String notes(String raw, ObjectNode read, Sources sources) throws Exception {
        boolean[] placed = new boolean[sources.inserted().size()];
        boolean marked = false;
        boolean numbered = false;
        boolean wide = false;   // a stretch of the document, where tables and notes belong to what was read
        String[][] arrays = {{"paragraphs", "index", "index"}, {"outline", "paragraphIndex", "paragraphIndex"},
                {"clauses", "startParagraph", "endParagraph"}};
        for (String[] a : arrays) {
            if (!read.path(a[0]).isArray()) continue;
            numbered = true;
            wide |= !"outline".equals(a[0]);
            for (JsonNode n : read.get(a[0])) {
                if (n instanceof ObjectNode node) marked |= mark(node, a[1], a[2], sources.inserted(), placed);
            }
        }
        if (read.path("index").isInt() && read.has("text")) {
            numbered = true;
            marked |= mark(read, "index", "index", sources.inserted(), placed);
        }

        // Without paragraph numbers (search hits, cursor) every insertion is listed; a table lists its own; otherwise
        // the insertions outside the body, and those whose number did not fit the text any more.
        String table = read.path("cells").isArray() ? read.path("table").asText("") : null;
        Set<String> elsewhere = new LinkedHashSet<>();
        for (int i = 0; i < placed.length; i++) {
            Inserted c = sources.inserted().get(i);
            if (placed[i]) continue;
            if (table != null ? c.inTable() && (c.table().isEmpty() || table.isEmpty() || c.table().equals(table))
                    : !numbered || c.paragraph() < 0 && wide || misplaced(read, c)) {
                elsewhere.add(where(c) + inserted(c));
            }
        }
        if (!marked && elsewhere.isEmpty() && sources.deletedCount() == 0 && sources.recorded().isEmpty()
                && sources.warnings().isEmpty()) return raw;

        ObjectNode out = MAPPER.createObjectNode();
        ObjectNode top = out.putObject(FIELD);
        if (marked || !elsewhere.isEmpty()) top.put("notice", LangText.of("文中有修订插入、尚未接受的文字：能对上段号的写在那一段的 trackedChanges 里，其余列在 inserted 里。它们还不是定稿内容，回答时要说明。",
                "Some words here were inserted as tracked changes and are not accepted yet: those with a paragraph number are named in the trackedChanges of that paragraph, the others are listed in inserted. They are not settled text: say so when you answer."));
        JsonNode own = read.remove(FIELD);   // a single paragraph is itself the outermost object
        if (own != null) top.set("here", own);
        if (!elsewhere.isEmpty()) put(top, "inserted", new ArrayList<>(elsewhere));
        if (sources.deletedCount() > 0) {
            top.put("deletedNotShown", LangText.of("全文另有 " + sources.deletedCount() + " 处文字已用修订删除、尚未接受，没有放进上面的正文；不要当作有效条款，要知道删了什么，用 doc_list_revisions。",
                    sources.deletedCount() + " passages of the document are deleted as tracked changes and not accepted yet; they are left out of the text. Do not treat them as being in force; use doc_list_revisions to see them."));
        }
        addRecorded(top, sources);
        out.setAll(read);
        return MAPPER.writeValueAsString(out);
    }

    /** Writes the insertions of paragraphs {@code first}..{@code last} onto the object that holds them. */
    private static boolean mark(ObjectNode node, String first, String last, List<Inserted> inserted, boolean[] placed) {
        if (!node.path(first).isInt() || !node.path(last).isInt()) return false;
        int from = node.get(first).asInt();
        int to = node.get(last).asInt();
        String text = "index".equals(first) ? strip(node.path("text").asText("")) : null;   // the paragraph in full
        StringBuilder all = new StringBuilder();
        Set<String> notes = new LinkedHashSet<>();
        for (int i = 0; i < placed.length; i++) {
            Inserted c = inserted.get(i);
            if (c.paragraph() < 0 || c.paragraph() < from || c.paragraph() > to) continue;
            // the user may have typed between the two calls: a number whose paragraph lacks the words is out of date
            if (text != null && !text.contains(strip(c.text()))) continue;
            placed[i] = true;
            all.append(strip(c.text()));
            notes.add(inserted(c));
        }
        if (notes.isEmpty()) return false;
        if (text != null && text.contentEquals(all)) {
            notes = Set.of(LangText.of("这一段全部是修订插入的文字，尚未接受", "This whole paragraph was inserted as a tracked change, not accepted yet"));
        }
        put(node, FIELD, new ArrayList<>(notes));
        return true;
    }

    /** The paragraph is in this read, but its text no longer holds the words. */
    private static boolean misplaced(ObjectNode read, Inserted c) {
        if (read.path("index").isInt()) return read.get("index").asInt() == c.paragraph();
        for (JsonNode n : read.path("paragraphs")) if (n.path("index").asInt(-1) == c.paragraph()) return true;
        return false;
    }

    // ---- wording ----

    private static void put(ObjectNode node, String field, List<String> lines) {
        ArrayNode items = node.putArray(field);
        capped(lines, MAX_ITEMS).forEach(items::add);
    }

    private static List<String> capped(List<String> lines, int max) {
        if (lines.size() <= max) return lines;
        List<String> shown = new ArrayList<>(lines.subList(0, max));
        shown.add(LangText.of("还有 " + (lines.size() - max) + " 处没有列出", (lines.size() - max) + " more are not listed"));
        return shown;
    }

    private static void addRecorded(ObjectNode top, Sources sources) {
        if (!sources.recorded().isEmpty()) {
            top.put("uncertain", recordedNotice(sources.compared()));
            put(top, "uncertainItems", sources.recorded());
        }
        if (!sources.warnings().isEmpty()) top.put("warning", String.join(" ", sources.warnings()));
    }

    /** Both explanations are given and neither is preferred: a deletion may just have been rejected by the user. */
    private static String recordedNotice(boolean compared) {
        return compared
                ? LangText.of("下列修订记在上次存盘的原文件里，编辑器没有显示：可能是编辑器打开时没认出来，也可能是用户刚接受或拒绝过、还没存盘。正文里相应的文字是不是有效，从这里判断不了。"
                                + "回答里把这两种可能都告诉用户：编辑器里看不到这几处修订，请用 Word 或 WPS 打开原文件核对，以 Word 或 WPS 里看到的为准。",
                        "The saved file records the tracked changes below, but the editor does not show them: the editor may have failed to recognise them, or the user has just accepted or rejected them without saving. Whether the words in the text are in force cannot be told from here. "
                                + "Tell the user both possibilities: the editor does not show these tracked changes, so they should open the original file in Word or WPS and rely on what it shows there.")
                : LangText.of("下列修订记在上次存盘的原文件里，没有和编辑器里现在的内容逐处核对：编辑器可能没认出来，用户也可能刚接受或拒绝过、还没存盘。回答涉及这些文字时把这两种可能都告诉用户，以 Word 或 WPS 里看到的为准。",
                        "The saved file records the tracked changes below. They were not checked against what the editor holds now: the editor may have failed to recognise them, or the user may have just accepted or rejected them without saving. If the answer touches these words, tell the user both possibilities; what Word or WPS shows is authoritative.");
    }

    /** One line per change; a deletion and an insertion that touch are one replacement: 删「20%」、加「5%」. */
    private static List<String> describe(List<DocxPendingRevisionText.Change> changes, Map<DocxPendingRevisionText.Change, String> remarks) {
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < changes.size(); i++) {
            DocxPendingRevisionText.Change first = changes.get(i);
            DocxPendingRevisionText.Change last = first;
            StringBuilder line = new StringBuilder(part(first.part())).append(words(first));
            StringBuilder remark = new StringBuilder(remarks.getOrDefault(first, ""));
            while (i + 1 < changes.size() && changes.get(i + 1).paragraphNo() == last.paragraphNo()
                    && changes.get(i + 1).part().equals(last.part()) && changes.get(i + 1).start() == last.end()) {
                last = changes.get(++i);
                line.append(LangText.of("、", ", ")).append(words(last));
                remark.append(remarks.getOrDefault(last, ""));
            }
            String text = first.paragraph();
            String before = text.substring(Math.max(0, first.start() - CONTEXT), first.start()).strip();
            String after = text.substring(last.end(), Math.min(text.length(), last.end() + CONTEXT)).strip();
            if (!before.isEmpty()) line.append(LangText.of("，前面是", ", after ")).append(quote(before));
            if (!after.isEmpty()) line.append(LangText.of("，后面是", ", before ")).append(quote(after));
            lines.add(line.append(remark).toString());
        }
        return lines;
    }

    private static String words(DocxPendingRevisionText.Change c) {
        return (c.deleted() ? LangText.of("删", "deleted ") : LangText.of("加", "inserted ")) + quote(c.text().strip());
    }

    private static String part(String name) {
        return name.contains("header") ? LangText.of("页眉：", "Header: ") : name.contains("footer") ? LangText.of("页脚：", "Footer: ")
                : name.contains("footnotes") ? LangText.of("脚注：", "Footnote: ") : name.contains("endnotes") ? LangText.of("尾注：", "Endnote: ")
                : LangText.of("正文：", "Body: ");
    }

    private static String where(Inserted c) {
        if (c.inTable()) return LangText.of("表格" + (c.table().isEmpty() ? "" : "「" + c.table() + "」") + (c.cell().isEmpty() ? "" : " " + c.cell() + " 格") + "里，",
                "In table" + (c.table().isEmpty() ? "" : " \"" + c.table() + "\"") + (c.cell().isEmpty() ? "" : " cell " + c.cell()) + ": ");
        return c.paragraph() < 0 ? LangText.of("正文以外（页眉、页脚、脚注等），", "Outside the body (header, footer, note): ")
                : LangText.of("段落 " + c.paragraph() + "，", "Paragraph " + c.paragraph() + ": ");
    }

    private static String inserted(Inserted c) {
        return LangText.of("修订插入，尚未接受：", "Inserted as a tracked change, not accepted yet: ") + quote(c.text());
    }

    private static String quote(String q) {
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
