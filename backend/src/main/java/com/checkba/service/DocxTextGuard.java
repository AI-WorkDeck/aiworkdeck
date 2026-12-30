// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * dev-board#2775: before an editor save overwrites a .docx, the words of the saved file are compared with the
 * file on disk (what the editor opened, or its own last save). The engine drops or rewrites some text it does
 * not understand (text after a field at the start of a hyperlink, page fields in comments, STYLEREF/REF results,
 * ...), and that happens in places the user never touched. Such a save does not go over the original.
 *
 * <p>Read like Word shows it: body with tables and text boxes, headers and footers that are in use, footnotes,
 * endnotes and comments the body refers to. Text inside a field's code is not text. Results of fields that
 * recalculate by themselves (page numbers, dates, TOC entries, SEQ numbers, ...) count only as "the field is
 * still there". Spaces, tabs, line breaks and invisible characters are ignored, so re-wrapped or re-split
 * paragraphs are equal. Text inside tracked deletions counts as still there; added text is never a loss.
 *
 * <p>Tracked changes and comments count too (0.99.1): each character's revision kind and author, the insert or
 * delete mark on a paragraph mark or a whole table row, and where each comment's range starts and ends. Splitting
 * or merging one revision changes nothing. Lost formatting revisions are only counted and logged. Footnote and
 * endnote references the session did not add, notes nobody refers to and fields the save left held are losses.
 *
 * <p>The editor sends what this session changed (see {@link SessionEdits}): a changed region of the file is
 * allowed when the session reports an edit in or next to it. A reported paragraph that reads exactly like a
 * paragraph of the file (edited, then undone) is not an edit.
 *
 * <p>The comparison base is always the file on disk: what the user opened, or this session's own last save that
 * passed this check. Never the document as the engine loaded it.
 */
public final class DocxTextGuard {
    private DocxTextGuard() {}
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(DocxTextGuard.class);

    /** Fields whose shown result changes by itself or on update: only their presence is compared. */
    static final Set<String> VOLATILE = Set.of("PAGE", "NUMPAGES", "SECTIONPAGES", "SECTION", "PAGEREF", "DATE", "TIME",
            "SAVEDATE", "PRINTDATE", "CREATEDATE", "EDITTIME", "NUMWORDS", "NUMCHARS", "FILENAME", "FILESIZE", "REVNUM",
            "LASTSAVEDBY", "TOC", "INDEX", "TOA", "SEQ", "NOTEREF", "LISTNUM", "AUTONUM", "AUTONUMLGL", "AUTONUMOUT",
            "BIBLIOGRAPHY", "CITATION");
    private static final long MAX_FILE_BYTES = 200L * 1024 * 1024;
    private static final int MAX_DIFF_COST = 4000;
    private static final XMLInputFactory XML = XMLInputFactory.newFactory();
    static {
        XML.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        XML.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        XML.setProperty(XMLInputFactory.IS_COALESCING, true);
    }

    /** Fields whose result may legitimately be empty (an empty TOC shows nothing): their token needs content. */
    static final Set<String> MAY_BE_EMPTY = Set.of("TOC", "INDEX", "TOA", "BIBLIOGRAPHY");
    /** A field the editor held (dev-board#2964) and a save must release again. */
    private static final java.util.regex.Pattern HELD = java.util.regex.Pattern.compile("^\\s*ADDIN\\s+awd\\b", java.util.regex.Pattern.CASE_INSENSITIVE);

    /**
     * One paragraph: raw = readable text; all = normalized words incl. tracked text; base = without ins/del;
     * rev = the words of all with revision kind and author marks, paragraph mark / table row marks and comment
     * range starts and ends (see {@link #joinRev}).
     */
    record Para(String raw, String all, String base, String rev) {
        Para(String raw, String all, String base) { this(raw, all, base, ""); }
    }

    /**
     * story name -> paragraphs, in reading order. broken: why the file could not be read (an XML part that is not
     * well-formed, a damaged zip), or null. No verdict is given on such a file: whether a save can be opened is
     * decided by the editor's own XML check before upload (#2732, docxSaveGuard.js), not here.
     * noteRefs: footnote and endnote references in the body; orphanNotes: notes nobody refers to; heldFields:
     * fields left held by the editor; formatRevisions: tracked formatting changes (only logged).
     */
    public record Snapshot(Map<String, List<Para>> stories, String broken, int noteRefs, int orphanNotes, int heldFields,
                           int formatRevisions) {
        Snapshot(Map<String, List<Para>> stories) { this(stories, null, 0, 0, 0, 0); }
        Snapshot(Map<String, List<Para>> stories, String broken) { this(stories, broken, 0, 0, 0, 0); }
    }

    /** One place where text of the original is gone or different. before/after are readable excerpts. */
    public record Loss(String story, String before, String after) {}

    /**
     * What the editor session changed, sent with the save. touched: current text of paragraphs the user or AI
     * edited without track changes; removed: text deleted that way (and deleted comments);
     * revisionsResolved: every tracked change was accepted/rejected (or a merge took sides; one change at a time
     * the editor reports its paragraphs in touched instead); fieldsUpdated: fields were refreshed everywhere,
     * fieldsUpdatedIn: only in these stories; notesAdded: the session inserted footnotes or endnotes. An edit
     * the user undid is not reported.
     */
    public record SessionEdits(List<String> touched, List<String> removed, boolean revisionsResolved, boolean fieldsUpdated,
                               boolean notesAdded, List<String> fieldsUpdatedIn) {
        static final SessionEdits NONE = new SessionEdits(List.of(), List.of(), false, false, false, List.of());

        SessionEdits(List<String> touched, List<String> removed, boolean revisionsResolved, boolean fieldsUpdated) {
            this(touched, removed, revisionsResolved, fieldsUpdated, false, List.of());
        }

        SessionEdits(List<String> touched, List<String> removed, boolean revisionsResolved, boolean fieldsUpdated,
                     boolean notesAdded) {
            this(touched, removed, revisionsResolved, fieldsUpdated, notesAdded, List.of());
        }

        /** As seen in one story: fields updated there count as updated. */
        SessionEdits inStory(String story) {
            if (fieldsUpdated || fieldsUpdatedIn == null || !fieldsUpdatedIn.contains(story)) return this;
            return new SessionEdits(touched, removed, revisionsResolved, true, notesAdded, fieldsUpdatedIn);
        }

        static SessionEdits parse(String json) {
            if (json == null || json.isBlank()) return NONE;
            try {
                JsonNode node = new ObjectMapper().readTree(json);
                return new SessionEdits(strings(node.get("touched")), strings(node.get("removed")),
                        node.path("revisionsResolved").asBoolean(false), node.path("fieldsUpdated").asBoolean(false),
                        node.path("notesAdded").asBoolean(false), strings(node.get("fieldsUpdatedIn")));
            } catch (IOException | RuntimeException bad) {
                return NONE;
            }
        }

        private static List<String> strings(JsonNode array) {
            if (array == null || !array.isArray()) return List.of();
            List<String> out = new ArrayList<>();
            for (JsonNode item : array) {
                if (out.size() >= 2000) break;
                String text = item.asText("");
                if (text.length() > 50_000) text = text.substring(0, 50_000);
                out.add(text);
            }
            return out;
        }
    }

    // ---- reading ----

    /** Null when the file is not a readable .docx (or too large to check): the guard then stays out of the way. */
    public static Snapshot read(Path docx) {
        String[] reading = {""};                                                   // the part being read, for a broken file
        try {
            if (docx == null || !Files.isRegularFile(docx) || Files.size(docx) > MAX_FILE_BYTES) return null;
            try (ZipFile zip = new ZipFile(docx.toFile())) {
                ZipEntry main = zip.getEntry("word/document.xml");
                if (main == null) return null;
                boolean evenAndOdd = false;
                ZipEntry settings = zip.getEntry("word/settings.xml");
                if (settings != null) {
                    reading[0] = "word/settings.xml";
                    try (InputStream in = zip.getInputStream(settings)) { evenAndOdd = hasElement(in, "evenAndOddHeaders"); }
                }
                reading[0] = "word/document.xml";
                Reader body = new Reader(evenAndOdd, liveRels(zip, "word/document.xml"));
                body.anchors = true;
                try (InputStream in = zip.getInputStream(main)) { body.read(in); }
                body.finishAnchors();
                int held = body.held, formatRevisions = body.formatRevisions, orphanNotes = 0;
                Set<String> parsed = new java.util.HashSet<>(Set.of("word/document.xml"));
                Map<String, List<Para>> stories = new LinkedHashMap<>();
                stories.put("body", body.paragraphs);
                Map<String, String> rels = new HashMap<>();
                ZipEntry relsEntry = zip.getEntry("word/_rels/document.xml.rels");
                if (relsEntry != null) {
                    reading[0] = "word/_rels/document.xml.rels";
                    try (InputStream in = zip.getInputStream(relsEntry)) { readRels(in, rels); }
                }
                for (String section : List.of("header", "footer")) {
                    TreeSet<String> seen = new TreeSet<>();
                    Map<String, Para> unique = new LinkedHashMap<>();
                    for (String id : section.equals("header") ? body.headerRefs : body.footerRefs) {
                        String target = rels.get(id);
                        ZipEntry part = target == null ? null : zip.getEntry(target);
                        if (part == null || !seen.add(target)) continue;
                        reading[0] = target;
                        Reader reader = new Reader(false, liveRels(zip, target));
                        try (InputStream in = zip.getInputStream(part)) { reader.read(in); }
                        parsed.add(target);
                        held += reader.held; formatRevisions += reader.formatRevisions;
                        Para joined = join(reader.paragraphs);
                        if (!joined.all().isEmpty()) unique.putIfAbsent(joined.all() + "\u0001" + joined.rev(), joined);
                    }
                    List<String> keys = new ArrayList<>(unique.keySet());
                    Collections.sort(keys);
                    List<Para> paras = new ArrayList<>();
                    for (String key : keys) paras.add(unique.get(key));
                    stories.put(section, paras);
                }
                for (String[] notes : new String[][]{{"footnotes", "footnote"}, {"endnotes", "endnote"}, {"comments", "comment"}}) {
                    List<String> used = notes[1].equals("footnote") ? body.footnoteRefs : notes[1].equals("endnote") ? body.endnoteRefs : body.commentRefs;
                    ZipEntry part = zip.getEntry("word/" + notes[0] + ".xml");
                    List<Para> paras = new ArrayList<>();
                    if (part != null) {
                        reading[0] = "word/" + notes[0] + ".xml";
                        Reader reader = new Reader(false, liveRels(zip, "word/" + notes[0] + ".xml"));
                        reader.itemElement = notes[1];
                        try (InputStream in = zip.getInputStream(part)) { reader.read(in); }
                        parsed.add("word/" + notes[0] + ".xml");
                        held += reader.held; formatRevisions += reader.formatRevisions;
                        for (String id : used) {
                            List<Para> item = reader.items.get(id);
                            if (item != null) paras.add(join(item));
                        }
                        // random-45: the engine wrote notes the body no longer refers to.
                        if (!notes[1].equals("comment")) {
                            for (String id : reader.items.keySet()) if (!reader.separators.contains(id) && !used.contains(id)) orphanNotes++;
                        }
                    }
                    stories.put(notes[0], paras);
                }
                int noteRefs = body.footnoteRefs.size() + body.endnoteRefs.size();
                // dev-board#2775: Word refuses the whole file when any XML part is not well-formed (the engine has
                // written mismatched tags into footnotes.xml and duplicate attributes into document.xml). Parts the
                // reading above did not go through are only checked for being well-formed.
                java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (entry.isDirectory() || parsed.contains(name) || !wordNeeds(name)) continue;
                    try (InputStream in = zip.getInputStream(entry)) { wellFormed(in); }
                    catch (XMLStreamException bad) { return new Snapshot(Map.of(), name + ": " + where(bad)); }
                }
                return new Snapshot(stories, null, noteRefs, orphanNotes, held, formatRevisions);
            }
        } catch (XMLStreamException bad) {
            return new Snapshot(Map.of(), reading[0] + ": " + where(bad));
        } catch (java.util.zip.ZipException bad) {
            return new Snapshot(Map.of(), "zip: " + bad.getMessage());
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    /** Parts Word reads to open a document; custom XML data and the like are left out. */
    private static boolean wordNeeds(String name) {
        return name.equals("[Content_Types].xml") || name.endsWith(".rels") || (name.startsWith("word/") && name.endsWith(".xml"));
    }

    private static void wellFormed(InputStream in) throws XMLStreamException {
        XMLStreamReader r = XML.createXMLStreamReader(in);
        try { while (r.hasNext()) r.next(); } finally { r.close(); }
    }

    private static String where(XMLStreamException bad) {
        String message = String.valueOf(bad.getMessage());
        return message.length() > 300 ? message.substring(0, 300) : message;
    }

    private static Para join(List<Para> paras) {
        StringBuilder raw = new StringBuilder(), all = new StringBuilder(), base = new StringBuilder();
        List<String> revs = new ArrayList<>();
        for (Para p : paras) {
            if (p.all().isEmpty() && p.rev().isEmpty()) continue;
            if (raw.length() > 0) raw.append(" / ");
            raw.append(p.raw()); all.append(p.all()); base.append(p.base()); revs.add(p.rev());
        }
        return new Para(raw.toString(), all.toString(), base.toString(), joinRev(revs));
    }

    /**
     * Revision views of paragraphs, joined. A rev holds the paragraph's words, each run of them after a mark
     * \uE006state\uE007 (revision kinds and authors, "" outside tracked changes); \uE00A..\uE00B marks the paragraph
     * mark's or the table row's insertion/deletion, \uE008S|E n\uE009 the start or end of comment n's range. A mark
     * repeating the state already in force, or marking nothing, is left out, so one revision split or merged reads the same.
     */
    static String joinRev(List<String> revs) {
        StringBuilder out = new StringBuilder();
        String state = null, pending = null;               // a state is written once something follows it
        for (String rev : revs) {
            for (int i = 0; i < rev.length(); i++) {
                char c = rev.charAt(i);
                if (c == '\uE006') {
                    int close = rev.indexOf('\uE007', i);
                    if (close < 0) break;
                    pending = rev.substring(i + 1, close);
                    i = close;
                } else {
                    if (pending != null && !pending.equals(state)) { out.append('\uE006').append(pending).append('\uE007'); state = pending; }
                    pending = null;
                    out.append(c);
                }
            }
        }
        return out.toString();
    }

    private static boolean hasElement(InputStream in, String local) throws XMLStreamException {
        XMLStreamReader r = XML.createXMLStreamReader(in);
        try {
            while (r.hasNext()) if (r.next() == XMLStreamConstants.START_ELEMENT && local.equals(r.getLocalName())) return true;
            return false;
        } finally { r.close(); }
    }

    /**
     * Relationship ids of a part whose target is there (or is an external link). A picture whose data is
     * missing shows as an empty frame; the engine drops it, and that is not a loss.
     */
    private static Set<String> liveRels(ZipFile zip, String part) throws IOException, XMLStreamException {
        int slash = part.lastIndexOf('/');
        ZipEntry entry = zip.getEntry(part.substring(0, slash + 1) + "_rels/" + part.substring(slash + 1) + ".rels");
        Set<String> live = new java.util.HashSet<>();
        if (entry == null) return live;
        try (InputStream in = zip.getInputStream(entry)) {
            XMLStreamReader r = XML.createXMLStreamReader(in);
            try {
                while (r.hasNext()) {
                    if (r.next() != XMLStreamConstants.START_ELEMENT || !"Relationship".equals(r.getLocalName())) continue;
                    String id = r.getAttributeValue(null, "Id"), target = r.getAttributeValue(null, "Target");
                    if (id == null || target == null) continue;
                    if ("External".equals(r.getAttributeValue(null, "TargetMode"))) { live.add(id); continue; }
                    String path = target.startsWith("/") ? target.substring(1) : part.substring(0, slash + 1) + target;
                    if (zip.getEntry(Path.of(path).normalize().toString().replace('\\', '/')) != null) live.add(id);
                }
            } finally { r.close(); }
        }
        return live;
    }

    private static void readRels(InputStream in, Map<String, String> rels) throws XMLStreamException {
        XMLStreamReader r = XML.createXMLStreamReader(in);
        try {
            while (r.hasNext()) {
                if (r.next() != XMLStreamConstants.START_ELEMENT || !"Relationship".equals(r.getLocalName())) continue;
                String id = r.getAttributeValue(null, "Id"), target = r.getAttributeValue(null, "Target");
                if (id == null || target == null || "External".equals(r.getAttributeValue(null, "TargetMode"))) continue;
                String path = target.startsWith("/") ? target.substring(1) : "word/" + target;
                rels.put(id, Path.of(path).normalize().toString().replace('\\', '/'));
            }
        } finally { r.close(); }
    }

    private static String attr(XMLStreamReader r, String local) {
        for (int i = 0; i < r.getAttributeCount(); i++) if (local.equals(r.getAttributeLocalName(i))) return r.getAttributeValue(i);
        return null;
    }

    /** Streaming reader of one XML part (document, header, notes). Mirrors how Word shows the text. */
    private static final class Reader {
        private static final Set<String> SKIP = Set.of("rPr", "tblPr", "trPr", "tcPr", "sdtPr", "tabs", "Fallback",
                "rPrChange", "pPrChange", "sectPrChange", "tblPrChange", "tcPrChange", "trPrChange", "numberingChange");

        /** w: elements only (transitional or strict); DrawingML a:p / a:t in drawings are not document text. */
        private static boolean wordNamespace(XMLStreamReader r) {
            String ns = r.getNamespaceURI();
            return ns != null && ns.contains("wordprocessingml");
        }
        final boolean evenAndOdd;
        final List<Para> paragraphs = new ArrayList<>();
        final List<String> headerRefs = new ArrayList<>(), footerRefs = new ArrayList<>();
        final List<String> footnoteRefs = new ArrayList<>(), endnoteRefs = new ArrayList<>(), commentRefs = new ArrayList<>();
        String itemElement;
        final Map<String, List<Para>> items = new HashMap<>();
        /** Note ids that are separators (footnote/endnote type other than normal), not notes anyone writes. */
        final Set<String> separators = new java.util.HashSet<>();
        /** Body only: write comment range starts and ends into rev. */
        boolean anchors;
        int held, formatRevisions;
        private String currentItem;
        private final Deque<Frame> stack = new ArrayDeque<>();
        private Deque<Field> fields = new ArrayDeque<>();
        private final Deque<Deque<Field>> savedFields = new ArrayDeque<>();
        private int deleted, inserted;
        /** Open tracked changes, innermost first: "I:author", "D:author", "MT:author", "MF:author". */
        private final Deque<String> revs = new ArrayDeque<>();
        private int inObject;  // inside w:object (OLE): object and preview picture are one object
        private boolean objectCounted;
        // sectPr: which header/footer references are shown
        private boolean inSect, titlePg;
        private final List<String[]> sectRefs = new ArrayList<>();
        // pPr depth, and the paragraph-mark (pPr/rPr) or table-row (trPr) properties being read for their ins/del
        private int pPrDepth;
        private String container;
        private final Deque<String> rowMarks = new ArrayDeque<>(), cellMarks = new ArrayDeque<>();
        private final StringBuilder pendingStarts = new StringBuilder();

        final Set<String> liveRels;

        Reader(boolean evenAndOdd, Set<String> liveRels) { this.evenAndOdd = evenAndOdd; this.liveRels = liveRels; }

        /** One paragraph being read. state: revision state last written into rev (null = nothing yet). */
        private static final class Frame {
            final StringBuilder raw = new StringBuilder(), all = new StringBuilder(), base = new StringBuilder(), rev = new StringBuilder();
            String state, mark = "";
            boolean hasChar;
        }

        /** The element points at data that is in the file (r:embed, r:link, r:id, r:dm). */
        private boolean live(XMLStreamReader r) {
            for (String name : new String[]{"embed", "link", "id", "dm"}) {
                String id = attr(r, name);
                if (id != null && liveRels.contains(id)) return true;
            }
            return false;
        }

        private static final class Field { boolean code = true; String kind = ""; final StringBuilder instr = new StringBuilder(); boolean simple, marked; String pending; }

        private static String revKind(String name) {
            return switch (name) {
                case "ins", "cellIns" -> "I"; case "del", "cellDel" -> "D"; case "moveTo" -> "MT"; case "moveFrom" -> "MF";
                default -> null;
            };
        }

        void read(InputStream in) throws XMLStreamException {
            XMLStreamReader r = XML.createXMLStreamReader(in);
            try {
                int skip = 0;
                String textElement = null;
                while (r.hasNext()) {
                    int event = r.next();
                    if (event == XMLStreamConstants.START_ELEMENT) {
                        String name = r.getLocalName();
                        if (name.endsWith("PrChange") || name.equals("numberingChange")) formatRevisions++;
                        if (skip > 0) { skip++; continue; }
                        if (container != null) {
                            // A direct child of a paragraph mark's or a table row's properties: only ins/del count.
                            String kind = revKind(name);
                            if (kind != null && wordNamespace(r)) {
                                String mark = kind + ":" + String.valueOf(attr(r, "author"));
                                Deque<String> marks = container.equals("row") ? rowMarks : cellMarks;
                                if (container.equals("p")) { if (!stack.isEmpty()) stack.peek().mark = mark; }
                                else if (!marks.isEmpty()) { marks.pop(); marks.push(mark); }
                            }
                            skip = 1;
                            continue;
                        }
                        if (wordNamespace(r) && (name.equals("rPr") && pPrDepth > 0 || name.equals("trPr") || name.equals("tcPr"))) {
                            container = name.equals("trPr") ? "row" : name.equals("tcPr") ? "cell" : "p";
                            continue;
                        }
                        if (SKIP.contains(name)) { skip = 1; continue; }
                        if (!wordNamespace(r)) {
                            // Pictures, charts, SmartArt and formulas: what the user would miss. Plain shapes are
                            // not counted (the engine regroups them); text in text boxes is read as text.
                            if (name.equals("oMath") && inObject == 0) emitObject();
                            else if ((name.equals("imagedata") || name.equals("blip") || name.equals("chart") || name.equals("relIds")
                                    || name.equals("OLEObject") && inObject > 0) && live(r)) {
                                if (inObject == 0) emitObject();
                                else if (!objectCounted) { objectCounted = true; emitObject(); }
                            }
                            continue;
                        }
                        if (inSect) { sectStart(r, name); continue; }
                        start(r, name);
                        if (name.equals("t") || name.equals("delText") || name.equals("instrText") || name.equals("delInstrText")) textElement = name;
                    } else if (event == XMLStreamConstants.END_ELEMENT) {
                        String name = r.getLocalName();
                        if (skip > 0) { skip--; continue; }
                        if (container != null) { container = null; continue; }
                        if (!wordNamespace(r)) continue;
                        if (inSect) { if (name.equals("sectPr")) sectEnd(); continue; }
                        if (name.equals(textElement)) textElement = null;
                        end(name);
                    } else if ((event == XMLStreamConstants.CHARACTERS || event == XMLStreamConstants.CDATA) && skip == 0 && textElement != null) {
                        String text = r.getText();
                        if (textElement.endsWith("nstrText")) { if (!fields.isEmpty() && fields.peek().code) fields.peek().instr.append(text); }
                        else emit(text, textElement.equals("delText"));
                    }
                }
            } finally { r.close(); }
        }

        private void sectStart(XMLStreamReader r, String name) {
            if (name.equals("titlePg")) { String v = attr(r, "val"); titlePg = v == null || v.equals("1") || v.equals("true") || v.equals("on"); }
            else if (name.equals("headerReference") || name.equals("footerReference")) {
                sectRefs.add(new String[]{name, attr(r, "type"), attr(r, "id")});
            }
        }

        private void sectEnd() {
            for (String[] ref : sectRefs) {
                String type = ref[1] == null ? "default" : ref[1];
                boolean shown = type.equals("default") || type.equals("first") && titlePg || type.equals("even") && evenAndOdd;
                if (!shown || ref[2] == null) continue;
                (ref[0].equals("headerReference") ? headerRefs : footerRefs).add(ref[2]);
            }
            sectRefs.clear(); titlePg = false; inSect = false;
        }

        private void start(XMLStreamReader r, String name) {
            switch (name) {
                case "sectPr" -> { inSect = true; titlePg = false; sectRefs.clear(); }
                case "p" -> {
                    Frame frame = new Frame();
                    if (anchors && pendingStarts.length() > 0) { frame.rev.append(pendingStarts); pendingStarts.setLength(0); }
                    stack.push(frame);
                }
                case "pPr" -> pPrDepth++;
                case "tr" -> rowMarks.push("");
                case "tc" -> cellMarks.push("");
                case "txbxContent" -> { savedFields.push(fields); fields = new ArrayDeque<>(); }
                case "del", "moveFrom" -> { deleted++; revs.push(revKind(name) + ":" + attr(r, "author")); }
                case "ins", "moveTo" -> { inserted++; revs.push(revKind(name) + ":" + attr(r, "author")); }
                case "noBreakHyphen" -> emit("\u2011", false);
                case "object" -> { if (inObject++ == 0) objectCounted = false; }
                case "sym" -> {
                    String c = attr(r, "char");
                    try {
                        int code = Integer.parseInt(c == null ? "" : c, 16);
                        if (code < 0x100) code += 0xF000;
                        emit(new String(Character.toChars(code)), false);
                    } catch (RuntimeException ignored) { /* a sym without a usable char shows nothing */ }
                }
                case "footnoteReference" -> ref(footnoteRefs, r);
                case "endnoteReference" -> ref(endnoteRefs, r);
                case "commentReference" -> ref(commentRefs, r);
                case "commentRangeStart" -> { if (anchors) anchorStart(attr(r, "id")); }
                case "commentRangeEnd" -> { if (anchors) anchorEnd(attr(r, "id")); }
                case "fldChar" -> {
                    String kind = attr(r, "fldCharType");
                    if ("begin".equals(kind)) fields.push(new Field());
                    else if ("separate".equals(kind) && !fields.isEmpty()) openResult(fields.peek());
                    else if ("end".equals(kind) && !fields.isEmpty()) {
                        if (fields.peek().code) openResult(fields.peek());
                        closeResult(fields.pop());
                    }
                }
                case "fldSimple" -> {
                    Field field = new Field();
                    field.simple = true;
                    String instr = attr(r, "instr");
                    field.instr.append(instr == null ? "" : instr);
                    fields.push(field);
                    openResult(field);
                }
                default -> {
                    if (name.equals(itemElement)) {
                        currentItem = attr(r, "id");
                        items.put(currentItem, new ArrayList<>());
                        String type = attr(r, "type");
                        if (type != null && !type.equals("normal") && currentItem != null) separators.add(currentItem);
                    }
                }
            }
        }

        private void end(String name) {
            switch (name) {
                case "p" -> {
                    Frame p = stack.pop();
                    // A range start at the end of a paragraph belongs to the next one (engines move it there).
                    if (anchors) {
                        java.util.regex.Matcher tail = TRAILING_STARTS.matcher(p.rev);
                        if (tail.find()) { pendingStarts.insert(0, tail.group()); p.rev.setLength(tail.start()); }
                    }
                    // In a row or a column inserted/deleted as a whole the paragraph's own mark repeats the row's or
                    // the cell's: the engine writes only the row/cell mark, which still has to be there.
                    String row = rowMarks.isEmpty() ? "" : rowMarks.peek(), cell = cellMarks.isEmpty() ? "" : cellMarks.peek();
                    if (!p.mark.isEmpty() && row.isEmpty() && cell.isEmpty()) p.rev.append('\uE00A').append('P').append(p.mark).append('\uE00B');
                    if (!row.isEmpty()) p.rev.append('\uE00A').append('R').append(row).append('\uE00B');
                    if (!cell.isEmpty()) p.rev.append('\uE00A').append('C').append(cell).append('\uE00B');
                    Para para = new Para(p.raw.toString().strip(), norm(p.all), norm(p.base), p.rev.toString());
                    if (currentItem != null && items.containsKey(currentItem)) items.get(currentItem).add(para);
                    else paragraphs.add(para);
                }
                case "pPr" -> pPrDepth = Math.max(0, pPrDepth - 1);
                case "tr" -> { if (!rowMarks.isEmpty()) rowMarks.pop(); }
                case "tc" -> { if (!cellMarks.isEmpty()) cellMarks.pop(); }
                case "txbxContent" -> fields = savedFields.isEmpty() ? new ArrayDeque<>() : savedFields.pop();
                case "object" -> inObject = Math.max(0, inObject - 1);
                case "del", "moveFrom" -> { deleted = Math.max(0, deleted - 1); if (!revs.isEmpty()) revs.pop(); }
                case "ins", "moveTo" -> { inserted = Math.max(0, inserted - 1); if (!revs.isEmpty()) revs.pop(); }
                case "fldSimple" -> { while (!fields.isEmpty() && !fields.peek().simple) fields.pop(); if (!fields.isEmpty()) closeResult(fields.pop()); }
                default -> { if (name.equals(itemElement)) currentItem = null; }
            }
        }

        private void anchorStart(String id) {
            String token = "\uE008S" + id + "\uE009";
            if (stack.isEmpty()) pendingStarts.append(token);
            else stack.peek().rev.append(token);
        }

        /** An end before any text of a paragraph, or outside one, closes the range in the paragraph before. */
        private void anchorEnd(String id) {
            String token = "\uE008E" + id + "\uE009";
            if (!stack.isEmpty() && stack.peek().hasChar) { stack.peek().rev.append(token); return; }
            if (!stack.isEmpty() && paragraphs.isEmpty()) { stack.peek().rev.append(token); return; }
            appendToLast(token);
        }

        private void appendToLast(String token) {
            if (paragraphs.isEmpty()) { pendingStarts.append(token); return; }
            Para last = paragraphs.get(paragraphs.size() - 1);
            paragraphs.set(paragraphs.size() - 1, new Para(last.raw(), last.all(), last.base(), last.rev() + token));
        }

        /** After reading the body: starts left over go to the last paragraph; ids become the comment's order. */
        void finishAnchors() {
            if (pendingStarts.length() > 0) {
                String left = pendingStarts.toString();
                pendingStarts.setLength(0);
                appendToLast(left);
                pendingStarts.setLength(0);
            }
            Map<String, Integer> order = new HashMap<>();
            for (String id : commentRefs) order.putIfAbsent(id, order.size());
            for (int i = 0; i < paragraphs.size(); i++) {
                Para p = paragraphs.get(i);
                if (p.rev().indexOf('\uE008') < 0) continue;
                java.util.regex.Matcher m = ANCHOR.matcher(p.rev());
                StringBuilder out = new StringBuilder();
                while (m.find()) {
                    // A range whose comment is gone from the body shows nothing; the comment itself is compared apart.
                    Integer at = order.get(m.group(2));
                    m.appendReplacement(out, at == null ? "" : java.util.regex.Matcher.quoteReplacement("\uE008" + m.group(1) + at + "\uE009"));
                }
                m.appendTail(out);
                paragraphs.set(i, new Para(p.raw(), p.all(), p.base(), sortCoincident(out.toString())));
            }
        }

        /** Anchors at one place in any order mark the same ranges (the engine writes them sorted). */
        private static String sortCoincident(String rev) {
            java.util.regex.Matcher run = ANCHOR_RUN.matcher(rev);
            StringBuilder out = new StringBuilder();
            while (run.find()) {
                List<String> tokens = new ArrayList<>();
                java.util.regex.Matcher one = ANCHOR.matcher(run.group());
                while (one.find()) tokens.add(one.group());
                tokens.sort(null);
                run.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(String.join("", tokens)));
            }
            run.appendTail(out);
            return out.toString();
        }

        private void ref(List<String> refs, XMLStreamReader r) {
            String id = attr(r, "id");
            if (id != null) refs.add(id);
        }

        private void openResult(Field field) {
            String[] words = field.instr.toString().trim().split("\\s+");
            field.kind = words.length == 0 ? "" : words[0].toUpperCase(java.util.Locale.ROOT);
            field.code = false;
            if (HELD.matcher(field.instr).find()) held++;
            if (stack.isEmpty()) return;
            for (Field other : fields) if (other != field && (other.code || VOLATILE.contains(other.kind))) return;
            Frame p = stack.peek();
            if (!VOLATILE.contains(field.kind)) {
                // Other fields' results are text, marked so a session that updated fields can leave them out.
                field.marked = true;
                p.all.append(RESULT_START); p.base.append(RESULT_START); p.rev.append(RESULT_START);
                return;
            }
            String token = "\uE000" + field.kind + "\uE001";
            // An empty TOC or index shows nothing: it is only "there" once it has content.
            if (MAY_BE_EMPTY.contains(field.kind)) { field.pending = token; return; }
            p.all.append(token); p.base.append(token); p.rev.append(token);
        }

        private void closeResult(Field field) {
            if (!field.marked || stack.isEmpty()) return;
            Frame p = stack.peek();
            p.all.append(RESULT_END); p.base.append(RESULT_END); p.rev.append(RESULT_END);
        }

        /** A pending TOC/index token is written once its result shows something. */
        private boolean shown(Frame p) {
            for (Field f : fields) if (f.code) return false;
            for (Field f : fields) {
                if (f.pending != null) {
                    p.all.append(f.pending); p.base.append(f.pending); p.rev.append(f.pending);
                    f.pending = null;
                }
            }
            for (Field f : fields) if (VOLATILE.contains(f.kind)) return false;
            return true;
        }

        /**
         * Pictures, charts, SmartArt, formulas and embedded objects: each is one token. In base unless inside a tracked
         * deletion (an object in a tracked insertion stays when the changes are accepted).
         */
        private void emitObject() {
            if (stack.isEmpty()) return;
            Frame p = stack.peek();
            if (!shown(p)) return;
            p.all.append(OBJECT);
            if (deleted == 0) p.base.append(OBJECT);
        }

        private void emit(String text, boolean deletedText) {
            if (text.isEmpty() || stack.isEmpty()) return;
            Frame p = stack.peek();
            boolean visible = false;
            for (int i = 0; i < text.length() && !visible; i++) visible = !ignorable(text.charAt(i));
            if (visible) { if (!shown(p)) return; }
            else for (Field f : fields) if (f.code || VOLATILE.contains(f.kind)) return;
            boolean tracked = deletedText || deleted > 0 || inserted > 0;
            if (p.raw.length() < 400) p.raw.append(text);
            p.all.append(text);
            if (!tracked) p.base.append(text);
            if (!visible) return;
            String state = revState();
            if (!state.equals(p.state)) { p.rev.append('\uE006').append(state).append('\uE007'); p.state = state; }
            for (int i = 0; i < text.length(); i++) { char c = text.charAt(i); if (!ignorable(c)) p.rev.append(c); }
            p.hasChar = true;
        }

        /** Revision kinds and authors around the current run, outermost first. */
        private String revState() {
            if (revs.isEmpty()) return "";
            if (revs.size() == 1) return revs.peek();
            StringBuilder s = new StringBuilder();
            for (java.util.Iterator<String> it = revs.descendingIterator(); it.hasNext(); ) { if (s.length() > 0) s.append('>'); s.append(it.next()); }
            return s.toString();
        }
    }

    private static final java.util.regex.Pattern TRAILING_STARTS = java.util.regex.Pattern.compile("(\uE008S[^\uE009]*\uE009)+$");
    private static final java.util.regex.Pattern ANCHOR = java.util.regex.Pattern.compile("\uE008([SE])([^\uE009]*)\uE009");
    private static final java.util.regex.Pattern ANCHOR_RUN = java.util.regex.Pattern.compile("(\uE008[SE][^\uE009]*\uE009){2,}");

    static boolean ignorable(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c) || c == '\u00AD' || c == '\uFEFF'
                || c >= '\u200B' && c <= '\u200F' || c >= '\u2060' && c <= '\u2064';
    }

    static final String OBJECT = "\uE002OBJ\uE003";

    /** How many objects (pictures etc.) a text holds. */
    static int objectCount(String text) {
        int count = 0;
        for (int at = text.indexOf(OBJECT); at >= 0; at = text.indexOf(OBJECT, at + 1)) count++;
        return count;
    }

    static String words(String text) {
        return text.replace(OBJECT, "");
    }

    /** Words only: no spaces, tabs, breaks or invisible characters. */
    static String norm(CharSequence text) {
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (ignorable(c)) continue;
            out.append(c);
        }
        return out.toString();
    }

    /** Field tokens out: the editor's paragraph text shows field results, the file only "a field is here". */
    static String stripTokens(String text) {
        return text.replaceAll("\uE000[^\uE001]*\uE001", "").replace(RESULT_START, "").replace(RESULT_END, "");
    }

    /** Field marks around results of non-recalculating fields (REF, STYLEREF, DOCPROPERTY, ...). */
    static final String RESULT_START = "\uE004", RESULT_END = "\uE005";

    /** As Word shows it; a session that updated fields also leaves out what those fields show. */
    private static String fieldView(String text, SessionEdits session) {
        if (session.fieldsUpdated()) return stripTokens(text.replaceAll("\uE004[^\uE004\uE005]*\uE005", ""));
        return text.replace(RESULT_START, "").replace(RESULT_END, "");
    }

    // ---- comparing ----

    /**
     * Places where text of {@code before} is missing or different in {@code after} and the session reports no
     * edit there; at most {@code max}. Empty = the save keeps every word.
     */
    public static List<Loss> compare(Snapshot before, Snapshot after, SessionEdits edits, int max) {
        List<Loss> losses = new ArrayList<>();
        if (before == null || after == null || before.broken() != null || after.broken() != null) return losses;
        SessionEdits session = edits == null ? SessionEdits.NONE : edits;
        List<String> touched = new ArrayList<>(), removed = new ArrayList<>();
        Set<String> unchanged = new java.util.HashSet<>();
        Original original = originalParagraphs(before);
        for (String t : session.touched()) {
            String n = norm(t).replace("\uFFFC", "");
            if (n.isEmpty()) continue;
            // Edited, then undone: the paragraph reads as it did in the file. It only covers paragraphs that still
            // read like that (a tracked deletion keeps the words), not ones that lost words (sample A).
            Set<String> like = undone(n, original);
            if (like.isEmpty()) touched.add(n); else unchanged.addAll(like);
        }
        for (String t : session.removed()) { String n = norm(t); if (!n.isEmpty()) removed.add(n); }
        if (!session.notesAdded() && after.noteRefs() > before.noteRefs()) {
            losses.add(new Loss("noteCount", String.valueOf(before.noteRefs()), String.valueOf(after.noteRefs())));
        }
        if (after.orphanNotes() > before.orphanNotes()) {
            losses.add(new Loss("noteCount", "unreferenced " + before.orphanNotes(), "unreferenced " + after.orphanNotes()));
        }
        if (after.heldFields() > before.heldFields()) {
            losses.add(new Loss("fields", "held " + before.heldFields(), "held " + after.heldFields()));
        }
        if (after.formatRevisions() < before.formatRevisions()) {
            log.info("[docx-guard] tracked formatting changes {} -> {} (not blocking)", before.formatRevisions(), after.formatRevisions());
        }
        if (losses.size() >= max) return losses.subList(0, max);
        Set<String> fileAuthors = authors(before);
        for (Map.Entry<String, List<Para>> entry : before.stories().entrySet()) {
            List<Para> old = entry.getValue(), now = after.stories().getOrDefault(entry.getKey(), List.of());
            compareStory(entry.getKey(), old, now, session.inStory(entry.getKey()), touched, removed, unchanged, fileAuthors, losses, max);
            if (losses.size() >= max) break;
        }
        return losses;
    }

    /**
     * The file's paragraphs as the editor shows them: plain texts, and patterns for paragraphs with a recalculating
     * field (its token stands for whatever the field shows).
     */
    private record Original(Set<String> texts, List<Shown> fields) {}
    private record Shown(int literal, java.util.regex.Pattern pattern, String skeleton) {}

    private static Original originalParagraphs(Snapshot before) {
        Set<String> texts = new java.util.HashSet<>();
        List<Shown> fields = new ArrayList<>();
        for (List<Para> paras : before.stories().values()) {
            for (Para p : paras) {
                for (String text : new String[]{p.all(), p.base()}) {
                    String t = words(text).replace(RESULT_START, "").replace(RESULT_END, "");
                    if (t.isEmpty() || !texts.add(t) || t.indexOf('\uE000') < 0) continue;
                    StringBuilder regex = new StringBuilder();
                    int literal = 0, at = 0;
                    java.util.regex.Matcher m = FIELD_TOKEN.matcher(t);
                    while (m.find()) {
                        regex.append(java.util.regex.Pattern.quote(t.substring(at, m.start()))).append(".*?");
                        literal += m.start() - at;
                        at = m.end();
                    }
                    regex.append(java.util.regex.Pattern.quote(t.substring(at)));
                    literal += t.length() - at;
                    if (literal > 0) fields.add(new Shown(literal, java.util.regex.Pattern.compile(regex.toString(), java.util.regex.Pattern.DOTALL), t));
                }
            }
        }
        return new Original(texts, fields);
    }

    private static final java.util.regex.Pattern FIELD_TOKEN = java.util.regex.Pattern.compile("\uE000[^\uE001]*\uE001");

    /**
     * A reported paragraph that reads exactly like one of the file (edited, then undone, or only marks changed):
     * the file's paragraphs it reads like (their words with field tokens), empty when it is a real edit.
     */
    private static Set<String> undone(String touched, Original original) {
        Set<String> like = new java.util.HashSet<>();
        if (original.texts().contains(touched)) like.add(touched);
        for (Shown shown : original.fields()) {
            // The field may show a few characters, not most of the paragraph.
            if (shown.literal() * 2 >= touched.length() && shown.pattern().matcher(touched).matches()) like.add(shown.skeleton());
        }
        return like;
    }

    /** A paragraph's words with field tokens and without result marks: what {@link #undone} returns. */
    private static String skeleton(String text) {
        return words(text).replace(RESULT_START, "").replace(RESULT_END, "");
    }

    private static String plain(Para p, SessionEdits session) {
        return fieldView(p.base(), session);
    }

    private static String text(Para p, boolean old, SessionEdits session) {
        String text = old && session.revisionsResolved() ? p.base() : p.all();
        return fieldView(text, session);
    }

    private static void compareStory(String story, List<Para> oldParas, List<Para> newParas, SessionEdits session,
                                     List<String> touched, List<String> removed, Set<String> unchanged, Set<String> fileAuthors,
                                     List<Loss> losses, int max) {
        List<Para> o = nonEmpty(oldParas), n = nonEmpty(newParas);
        // Two views. "all": every word incl. tracked insertions and deletions; none may go missing.
        // "plain": words outside tracked changes; may not change at all, else deleted text came back to life
        // or text appeared that nobody typed. Accepting/rejecting changes rewrites "plain", so then only "all".
        boolean checkPlain = !session.revisionsResolved();
        // Words and objects are compared apart: the engine moves a picture's anchor inside its paragraph.
        String[] a = new String[o.size()], b = new String[n.size()], pa = new String[o.size()], pb = new String[n.size()];
        int[] ca = new int[a.length], cb = new int[b.length];
        for (int i = 0; i < a.length; i++) {
            a[i] = words(text(o.get(i), true, session)); pa[i] = words(plain(o.get(i), session)); ca[i] = objectCount(o.get(i).base());
        }
        for (int i = 0; i < b.length; i++) {
            b[i] = words(text(n.get(i), false, session)); pb[i] = words(plain(n.get(i), session)); cb[i] = objectCount(n.get(i).base());
        }
        int storyOld = 0, storyNew = 0;
        for (int c : ca) storyOld += c;
        for (int c : cb) storyNew += c;
        boolean storyObjectsKept = storyOld <= storyNew;  // an anchor that moved to another paragraph is not a loss
        // Diff keys also carry the objects outside tracked changes: an object that went into a tracked
        // deletion leaves the words equal but would vanish when the changes are accepted.
        // Revision marks and comment ranges: checked unless the session accepted or rejected changes.
        String[] ra = new String[a.length], rb = new String[b.length];
        for (int i = 0; i < a.length; i++) ra[i] = checkPlain ? fieldView(joinRev(List.of(o.get(i).rev())), session) : "";
        for (int i = 0; i < b.length; i++) rb[i] = checkPlain ? fieldView(joinRev(List.of(n.get(i).rev())), session) : "";
        String[] ka = new String[a.length], kb = new String[b.length];
        for (int i = 0; i < a.length; i++) ka[i] = a[i] + "\u0001" + (checkPlain ? pa[i] : "") + "\u0001" + ca[i] + "\u0001" + ra[i];
        // Marks the session's paragraphs made inserted do not change how a new paragraph lines up with the old one.
        // A new empty paragraph keeps its mark, else it lines up with any old paragraph that shows no words.
        boolean typed = !touched.isEmpty();
        for (int i = 0; i < b.length; i++) kb[i] = b[i] + "\u0001" + (checkPlain ? pb[i] : "") + "\u0001" + cb[i] + "\u0001"
                + (typed && !insertedEmptyParagraph(n.get(i)) ? withoutInsertedMarks(rb[i], fileAuthors) : rb[i]);
        View view = new View(a, b, pa, pb, ca, cb, ra, rb, storyObjectsKept, checkPlain, String.join("", a), String.join("", b),
                String.join("\u0001", pa), String.join("\u0001", pb), String.join("\u0001", ra), String.join("\u0001", rb),
                typed, fileAuthors);
        for (int[] region : diff(ka, kb)) {
            int i = region[0], j = region[1], k = region[2], m = region[3];
            List<Integer> olds = new ArrayList<>(), news = new ArrayList<>();
            for (int x = i; x < j; x++) olds.add(x);
            for (int x = k; x < m; x++) news.add(x);
            if (!view.fails(olds, news)) continue;
            // An empty paragraph whose mark is a tracked insertion (Enter pressed with track changes on) adds a
            // paragraph and loses nothing. Only ones beyond those already in the file are left out.
            int extraMarks = 0;
            for (int y : news) if (insertedEmptyParagraph(n.get(y))) extraMarks++;
            for (int x : olds) if (insertedEmptyParagraph(o.get(x))) extraMarks--;
            if (extraMarks > 0) {
                int[] left = {extraMarks};
                news.removeIf(y -> left[0] > 0 && insertedEmptyParagraph(n.get(y)) && left[0]-- > 0);
                if (!view.fails(olds, news)) continue;
            }
            // Leave out what the session changed, then look again at the rest of the region.
            if (!touched.isEmpty() || !removed.isEmpty() || !unchanged.isEmpty()) {
                int before = olds.size() + news.size();
                List<Integer> regionNews = List.copyOf(news);
                olds.removeIf(x -> editedOld(stripTokens(o.get(x).all()), touched, removed)
                        || unchanged.contains(skeleton(o.get(x).all())) || unchanged.contains(skeleton(o.get(x).base())));
                news.removeIf(y -> editedNew(symbolFontText(stripTokens(n.get(y).all()).replace(OBJECT, "")), touched) || unchanged.contains(skeleton(n.get(y).all())));
                if (!view.fails(olds, news)) continue;
                // Typing next to a text box's anchor puts the box's words into the tracked insertion:
                // no word is lost, only fewer stay outside tracked changes. Paragraph marks must still be there (a paragraph
                // the session added may carry the mark of the one it was added after), and so must moves.
                if (olds.size() + news.size() < before && !view.lost(olds, news) && view.plainShrank(olds, news)
                        && view.marksKept(olds, regionNews) && view.movesKept(olds, regionNews)) continue;
            }
            String beforeText = i < j ? o.get(i).raw() : "", afterText = k < m ? n.get(k).raw() : "";
            for (int x = i, y = k; x < j || y < m; x++, y++) {                         // show the first paragraph that differs
                if (x < j && y < m && a[x].equals(b[y]) && pa[x].equals(pb[y]) && ra[x].equals(rb[y])) continue;
                beforeText = x < j ? o.get(x).raw() : ""; afterText = y < m ? n.get(y).raw() : "";
                break;
            }
            losses.add(new Loss(story, excerpt(beforeText), excerpt(afterText)));
            if (losses.size() >= max) return;
        }
    }

    /** The words of one story, old and new, in all three views. */
    private record View(String[] a, String[] b, String[] pa, String[] pb, int[] ca, int[] cb, String[] ra, String[] rb,
                        boolean storyObjectsKept, boolean checkPlain, String oldStory, String newStory,
                        String oldPlainStory, String newPlainStory, String oldRevStory, String newRevStory, boolean typed,
                        Set<String> fileAuthors) {
        /** Old paragraphs {@code olds} became new paragraphs {@code news}: did words go missing, plain text or marks change? */
        boolean fails(List<Integer> olds, List<Integer> news) {
            return lost(olds, news) || changed(olds, news) || revChanged(olds, news);
        }

        boolean lost(List<Integer> olds, List<Integer> news) {
            StringBuilder oldText = new StringBuilder(), newText = new StringBuilder();
            int oldObjects = 0, newObjects = 0;
            for (int x : olds) { oldText.append(a[x]); oldObjects += ca[x]; }
            for (int y : news) { newText.append(b[y]); newObjects += cb[y]; }
            boolean objectsKept = oldObjects <= newObjects || storyObjectsKept;
            if (objectsKept && isSubsequence(oldText, newText)) return false;
            boolean moved = objectsKept;                                               // re-ordered (text boxes)?
            for (int x : olds) if (moved) moved = a[x].isEmpty() || keptElsewhere(a[x], oldStory, newStory, olds.size());
            return !moved;
        }

        boolean changed(List<Integer> olds, List<Integer> news) {
            if (!checkPlain || plain(olds, pa).equals(plain(news, pb))) return false;
            boolean moved = true;
            for (int x : olds) if (moved) moved = pa[x].isEmpty() || keptElsewhere(pa[x], oldPlainStory, newPlainStory, olds.size());
            for (int y : news) if (moved) moved = pb[y].isEmpty() || keptElsewhere(pb[y], newPlainStory, oldPlainStory, news.size());
            return !moved;
        }

        /**
         * Revision kinds, authors, paragraph/row/cell marks or comment ranges differ. A tracked deletion plus
         * insertion of the same text by one author written as a move is not a loss; a move written as deletion
         * plus insertion is.
         */
        boolean revChanged(List<Integer> olds, List<Integer> news) {
            if (!checkPlain) return false;
            List<String> before = new ArrayList<>(), after = new ArrayList<>();
            for (int x : olds) before.add(ra[x]);
            for (int y : news) after.add(rb[y]);
            String oldRev = joinRev(before), newRev = joinRev(after);
            if (oldRev.equals(newRev)) return false;
            // A paragraph the session inserted makes the mark before it a tracked insertion, by an author
            // the file does not have. Such marks are left out when the session typed.
            if (typed) {
                newRev = withoutInsertedMarks(newRev, fileAuthors);
                if (oldRev.equals(newRev)) return false;
            }
            if (unmoved(oldRev).equals(unmoved(newRev)) && moves(oldRev) <= moves(newRev)) return false;
            boolean moved = true;
            for (int x : olds) if (moved) moved = ra[x].isEmpty() || keptElsewhere(ra[x], oldRevStory, newRevStory, olds.size());
            for (int y : news) if (moved) moved = rb[y].isEmpty() || keptElsewhere(rb[y], newRevStory, oldRevStory, news.size());
            return !moved;
        }

        /** The same tracked paragraph marks (the session's inserted ones left out when it typed). */
        boolean marksKept(List<Integer> olds, List<Integer> news) {
            List<String> before = new ArrayList<>(), after = new ArrayList<>();
            for (int x : olds) before.add(ra[x]);
            for (int y : news) after.add(rb[y]);
            String newRev = joinRev(after);
            if (typed) newRev = withoutInsertedMarks(newRev, fileAuthors);
            return paragraphMarks(joinRev(before)).equals(paragraphMarks(newRev));
        }

        /** No fewer moves than before. */
        boolean movesKept(List<Integer> olds, List<Integer> news) {
            int before = 0, after = 0;
            for (int x : olds) before += moves(ra[x]);
            for (int y : news) after += moves(rb[y]);
            return after >= before;
        }

        private static List<String> paragraphMarks(String rev) {
            List<String> out = new ArrayList<>();
            for (int at = rev.indexOf('\uE00A'); at >= 0; at = rev.indexOf('\uE00A', at + 1)) {
                int close = rev.indexOf('\uE00B', at);
                if (close < 0) break;
                out.add(rev.substring(at + 1, close));
            }
            return out;
        }

        boolean plainShrank(List<Integer> olds, List<Integer> news) {
            return isSubsequence(plain(news, pb), plain(olds, pa));
        }

        private static String plain(List<Integer> at, String[] views) {
            StringBuilder out = new StringBuilder();
            for (int x : at) out.append(views[x]);
            return out.toString();
        }
    }

    /**
     * Text of a changed region still in the story elsewhere (a re-ordered paragraph): as often in {@code to} as in
     * {@code from}, so one of two equal paragraphs going missing is not "elsewhere". Large regions: just present.
     */
    private static boolean keptElsewhere(String text, String from, String to, int regionSize) {
        if (regionSize > 50) return to.contains(text);
        return occurrences(to, text) >= occurrences(from, text);
    }

    static int occurrences(String in, String text) {
        int count = 0;
        for (int at = in.indexOf(text); at >= 0; at = in.indexOf(text, at + text.length())) count++;
        return count;
    }

    private static String unmoved(String rev) {
        return joinRev(List.of(rev.replace("\uE006MF:", "\uE006D:").replace(">MF:", ">D:").replace("\uE006MT:", "\uE006I:").replace(">MT:", ">I:")
                .replace("PMF:", "PD:").replace("PMT:", "PI:")));
    }

    private static int moves(String rev) {
        return occurrences(rev, "MF:") + occurrences(rev, "MT:");
    }

    private static final java.util.regex.Pattern INSERTED_MARK_TOKEN = java.util.regex.Pattern.compile("\uE00API:([^\uE00B]*)\uE00B");
    private static final java.util.regex.Pattern REVISION_MARK = java.util.regex.Pattern.compile("[\uE006\uE00A]([^\uE007\uE00B]*)[\uE007\uE00B]");
    private static final java.util.regex.Pattern AUTHOR = java.util.regex.Pattern.compile("[A-Z]+:([^>\uE007\uE00B]*)");

    /** Inserted paragraph marks by authors not in the file (the session's) taken out. */
    private static String withoutInsertedMarks(String rev, Set<String> fileAuthors) {
        if (rev.indexOf('\uE00A') < 0) return rev;
        java.util.regex.Matcher m = INSERTED_MARK_TOKEN.matcher(rev);
        StringBuilder out = new StringBuilder();
        while (m.find()) m.appendReplacement(out, fileAuthors.contains(m.group(1)) ? java.util.regex.Matcher.quoteReplacement(m.group()) : "");
        m.appendTail(out);
        return joinRev(List.of(out.toString()));
    }

    /** Every revision author in the file. */
    private static Set<String> authors(Snapshot snapshot) {
        Set<String> out = new java.util.HashSet<>();
        for (List<Para> paras : snapshot.stories().values()) {
            for (Para p : paras) {
                java.util.regex.Matcher state = REVISION_MARK.matcher(p.rev());
                while (state.find()) {
                    java.util.regex.Matcher a = AUTHOR.matcher(state.group(1));
                    while (a.find()) out.add(a.group(1));
                }
            }
        }
        return out;
    }

    private static final java.util.regex.Pattern INSERTED_MARK_ONLY = java.util.regex.Pattern.compile("(\uE00API:[^\uE00B]*\uE00B)+");

    /** Text typed in a symbol font comes back as U+F020..U+F07E; as typed it was ASCII. */
    private static String symbolFontText(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            out.append(c >= '\uF020' && c <= '\uF07E' ? (char) (c - 0xF000) : c);
        }
        return out.toString();
    }

    /** No words, no object, and only an inserted paragraph mark. */
    private static boolean insertedEmptyParagraph(Para p) {
        return p.base().isEmpty() && words(p.all()).isEmpty() && objectCount(p.all()) == 0
                && INSERTED_MARK_ONLY.matcher(p.rev()).matches();
    }

    /** An old paragraph the session edited (its text now is in touched) or deleted (in removed). */
    private static boolean editedOld(String text, List<String> touched, List<String> removed) {
        if (text.isEmpty()) return false;
        for (String r : removed) if (isSubsequence(text, r)) return true;
        for (String t : touched) {
            if (similar(text, t) || isSubsequence(text, t) || t.length() * 4 >= text.length() && isSubsequence(t, text)) return true;
        }
        return false;
    }

    /** A new paragraph that is (part of) what the session wrote. */
    private static boolean editedNew(String text, List<String> touched) {
        if (text.isEmpty()) return false;
        for (String t : touched) if (similar(text, t) || isSubsequence(text, t)) return true;
        return false;
    }

    /** Same paragraph seen by the editor and in the file: one holds the other's words, and is not much longer. */
    static boolean similar(String a, String b) {
        if (a.isEmpty() || b.isEmpty()) return false;
        String shorter = a.length() <= b.length() ? a : b, longer = shorter == a ? b : a;
        if (shorter.length() * 2 < longer.length()) return false;
        if (isSubsequence(shorter, longer)) return true;
        // One place typed over (100 -> 250): the start and the end around it are the same.
        int start = 0, end = 0;
        while (start < shorter.length() && shorter.charAt(start) == longer.charAt(start)) start++;
        while (end < shorter.length() - start
                && shorter.charAt(shorter.length() - 1 - end) == longer.charAt(longer.length() - 1 - end)) end++;
        return (start + end) * 2 >= longer.length();
    }

    static boolean isSubsequence(CharSequence small, CharSequence big) {
        int at = 0;
        for (int i = 0; i < small.length(); i++) {
            char c = small.charAt(i);
            while (at < big.length() && big.charAt(at) != c) at++;
            if (at >= big.length()) return false;
            at++;
        }
        return true;
    }

    private static List<Para> nonEmpty(List<Para> paras) {
        List<Para> out = new ArrayList<>(paras.size());
        for (Para p : paras) if (!p.all().isEmpty() || !p.base().isEmpty() || !p.rev().isEmpty()) out.add(p);
        return out;
    }

    private static String excerpt(String text) {
        String t = text == null ? "" : text.replaceAll("\\s+", " ").strip();
        return t.length() > 120 ? t.substring(0, 117) + "..." : t;
    }

    /**
     * Changed regions {i, j, k, m}: a[i..j) became b[k..m). Myers' diff over paragraph keys; when the edit
     * distance is too large the whole middle is one region.
     */
    static List<int[]> diff(String[] a, String[] b) {
        int start = 0, endA = a.length, endB = b.length;
        while (start < endA && start < endB && a[start].equals(b[start])) start++;
        while (endA > start && endB > start && a[endA - 1].equals(b[endB - 1])) { endA--; endB--; }
        List<int[]> regions = new ArrayList<>();
        if (start == endA && start == endB) return regions;
        int n = endA - start, m = endB - start, maxD = Math.min(n + m, MAX_DIFF_COST);
        int offset = maxD + 1;
        int[] v = new int[2 * maxD + 3];
        List<int[]> trace = new ArrayList<>();
        int found = -1;
        for (int d = 0; d <= maxD && found < 0; d++) {
            trace.add(v.clone());
            for (int kk = -d; kk <= d; kk += 2) {
                int x = kk == -d || kk != d && v[offset + kk - 1] < v[offset + kk + 1] ? v[offset + kk + 1] : v[offset + kk - 1] + 1;
                int y = x - kk;
                while (x < n && y < m && a[start + x].equals(b[start + y])) { x++; y++; }
                v[offset + kk] = x;
                if (x >= n && y >= m) { found = d; break; }
            }
        }
        if (found < 0) { regions.add(new int[]{start, endA, start, endB}); return regions; }
        // Walk back: collect matched pairs, then turn the gaps between them into regions.
        List<int[]> matches = new ArrayList<>();
        int x = n, y = m;
        for (int d = found; d > 0; d--) {
            int[] pv = trace.get(d);
            int kk = x - y;
            int prevK = kk == -d || kk != d && pv[offset + kk - 1] < pv[offset + kk + 1] ? kk + 1 : kk - 1;
            int prevX = pv[offset + prevK], prevY = prevX - prevK;
            while (x > prevX && y > prevY) { x--; y--; matches.add(new int[]{x, y}); }
            x = prevX; y = prevY;
        }
        while (x > 0 && y > 0) { x--; y--; matches.add(new int[]{x, y}); }
        Collections.reverse(matches);
        int pa = 0, pb = 0;
        for (int[] match : matches) {
            if (match[0] > pa || match[1] > pb) regions.add(new int[]{start + pa, start + match[0], start + pb, start + match[1]});
            pa = match[0] + 1; pb = match[1] + 1;
        }
        if (pa < n || pb < m) regions.add(new int[]{start + pa, start + n, start + pb, start + m});
        return regions;
    }
}
