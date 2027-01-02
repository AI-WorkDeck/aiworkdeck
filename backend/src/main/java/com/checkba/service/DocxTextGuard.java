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
    static final XMLInputFactory XML = XMLInputFactory.newFactory();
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
     * fields left held by the editor; formatRevisions: tracked formatting changes (only logged); drawings: per story
     * (body, header, footer, footnotes, endnotes, comments), {pictures + charts + SmartArt, drawing shapes};
     * tocs: tables of contents that show something, chapterTocs: those with chapter numbers before the page numbers;
     * rangeMarks: per story, Word whole-paragraph revision range marks (customXmlMoveFrom/To, Ins, Del RangeStart/End,
     * dev-board#3201) by the paragraph they belong to: tag + U+0001 + the paragraph's text -> count; rangeTexts: per story,
     * every paragraph's text -> count (is that paragraph still there);
     * looks: what decides whether Word shows certain words ({@link DocxLookGuard}).
     */
    public record Snapshot(Map<String, List<Para>> stories, String broken, int noteRefs, int orphanNotes, int heldFields,
                           int formatRevisions, Map<String, int[]> drawings, int tocs, int chapterTocs,
                           Map<String, Map<String, Integer>> rangeMarks, Map<String, Map<String, Integer>> rangeTexts,
                           DocxLookGuard.Looks looks) {
        Snapshot(Map<String, List<Para>> stories) { this(stories, null, 0, 0, 0, 0, Map.of(), 0, 0, Map.of(), Map.of(), DocxLookGuard.Looks.NONE); }
        Snapshot(Map<String, List<Para>> stories, String broken) { this(stories, broken, 0, 0, 0, 0, Map.of(), 0, 0, Map.of(), Map.of(), DocxLookGuard.Looks.NONE); }
    }

    /** Adds a part's range marks and paragraph texts to its story. */
    private static void addRangeMarks(Map<String, Map<String, Integer>> marks, Map<String, Map<String, Integer>> texts, String story, Reader reader) {
        reader.rangeMarks.forEach((key, n) -> marks.computeIfAbsent(story, k -> new HashMap<>()).merge(key, n, Integer::sum));
        reader.paraTexts.forEach((key, n) -> texts.computeIfAbsent(story, k -> new HashMap<>()).merge(key, n, Integer::sum));
    }

    /** One place where text of the original is gone or different. before/after are readable excerpts. */
    /**
     * One place where text of the original is gone or different. before/after are readable excerpts. kind: what
     * went: "text" (words, plain text, notes, fields), "revision" (tracked changes), "comment" (comment ranges),
     * "link" (a link address), "picture" (a picture, chart, SmartArt or drawing shape fewer in a story),
     * "toc" (the chapter numbers before the page numbers of a table of contents), "mailMerge" (the mail merge
     * settings), "date" (a date control that Word cannot read), "control" (a content control with something it may not hold),
     * "chart" (a chart without its type), "frame" (a framed paragraph inside the table it stood above, or with two frames),
     * "commentRef" (the mark of a comment that is not there), "wordArt" (white WordArt without
     * what made it visible). Without excerpts the editor shows the name of the kind.
     */
    public record Loss(String story, String before, String after, String kind) {
        public Loss(String story, String before, String after) { this(story, before, after, "text"); }
    }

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
                Reader body = reader(zip, evenAndOdd, "word/document.xml");
                body.anchors = true;
                try (InputStream in = zip.getInputStream(main)) { body.read(in); }
                Map<String, String> commentKeys = new HashMap<>();
                int held = body.held, formatRevisions = body.formatRevisions, orphanNotes = 0;
                Map<String, Map<String, Integer>> rangeMarks = new HashMap<>(), rangeTexts = new HashMap<>();
                addRangeMarks(rangeMarks, rangeTexts, "body", body);
                Map<String, int[]> drawings = new LinkedHashMap<>();
                drawings.put("body", new int[]{body.pictures, body.shapes});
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
                        Reader reader = reader(zip, false, target);
                        try (InputStream in = zip.getInputStream(part)) { reader.read(in); }
                        parsed.add(target);
                        held += reader.held; formatRevisions += reader.formatRevisions;
                        addRangeMarks(rangeMarks, rangeTexts, section, reader);
                        int[] count = drawings.computeIfAbsent(section, k -> new int[2]);
                        count[0] += reader.pictures; count[1] += reader.shapes;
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
                        Reader reader = reader(zip, false, "word/" + notes[0] + ".xml");
                        reader.itemElement = notes[1];
                        try (InputStream in = zip.getInputStream(part)) { reader.read(in); }
                        parsed.add("word/" + notes[0] + ".xml");
                        held += reader.held; formatRevisions += reader.formatRevisions;
                        addRangeMarks(rangeMarks, rangeTexts, notes[0], reader);
                        drawings.put(notes[0], new int[]{reader.pictures, reader.shapes});
                        Map<String, Integer> sameText = new HashMap<>();
                        for (String id : used) {
                            List<Para> item = reader.items.get(id);
                            if (item != null) paras.add(join(item));
                            if (notes[1].equals("comment") && item != null && !commentKeys.containsKey(id)) {
                                String text = join(item).rev();
                                commentKeys.put(id, Integer.toHexString(text.hashCode()) + "." + sameText.merge(text, 1, Integer::sum));
                            }
                        }
                        // random-45: the engine wrote notes the body no longer refers to.
                        if (!notes[1].equals("comment")) {
                            for (String id : reader.items.keySet()) if (!reader.separators.contains(id) && !used.contains(id)) orphanNotes++;
                        }
                    }
                    stories.put(notes[0], paras);
                }
                body.finishAnchors(commentKeys);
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
                return new Snapshot(stories, null, noteRefs, orphanNotes, held, formatRevisions, drawings, body.tocs, body.chapterTocs, rangeMarks, rangeTexts, DocxLookGuard.read(zip));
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
     * mark's or the table row's insertion/deletion, \uE008S|E n\uE009 the start or end of comment n's range,
     * \uE008P n\uE009 a comment on no words. A mark repeating the state already in force, or marking nothing, is left out,
     * so one revision split or merged reads the same.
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
    /** A reader for one part, with the part's live relationships and its external link targets. */
    private static Reader reader(ZipFile zip, boolean evenAndOdd, String part) throws IOException, XMLStreamException {
        Map<String, String> targets = new HashMap<>();
        Reader reader = new Reader(evenAndOdd, liveRels(zip, part, targets));
        reader.linkTargets.putAll(targets);
        return reader;
    }

    private static Set<String> liveRels(ZipFile zip, String part, Map<String, String> external) throws IOException, XMLStreamException {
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
                    if ("External".equals(r.getAttributeValue(null, "TargetMode"))) { live.add(id); external.put(id, target); continue; }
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

    /**
     * Whether the package links its document properties (title, author, subject) with a relationship type Word does not
     * know: Word then shows a content control bound to one of them empty. False when there is none or it cannot be read.
     */
    static boolean wrongCoreLink(Path docx) {
        try (ZipFile zip = new ZipFile(docx.toFile())) {
            ZipEntry entry = zip.getEntry("_rels/.rels");
            if (entry == null) return false;
            try (InputStream in = zip.getInputStream(entry)) {
                XMLStreamReader r = XML.createXMLStreamReader(in);
                try {
                    while (r.hasNext()) {
                        if (r.next() != XMLStreamConstants.START_ELEMENT || !"Relationship".equals(r.getLocalName())) continue;
                        String type = r.getAttributeValue(null, "Type");
                        if (type != null && type.endsWith("/metadata/core-properties") && !CORE_LINKS.contains(type)) return true;
                    }
                } finally { r.close(); }
            }
        } catch (IOException | XMLStreamException unreadable) { /* the other checks answer for such a file */ }
        return false;
    }

    /** Transitional and strict. */
    private static final Set<String> CORE_LINKS = Set.of("http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties",
            "http://purl.oclc.org/ooxml/package/relationships/metadata/core-properties");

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
        /**
         * dev-board#3201: range marks by the paragraph they belong to (tag + U+0001 + its text -> count), and the texts of
         * all paragraphs read. A mark inside a paragraph belongs to it; a start between paragraphs to the next one, an
         * end to the previous one (the next one when there is none); one with no paragraph to END_OF_PART.
         */
        final Map<String, Integer> rangeMarks = new HashMap<>(), paraTexts = new HashMap<>();
        private final List<String> marksForNext = new ArrayList<>();
        private String lastParaText;
        /** Tables of contents that show something, and those of them with chapter numbers before the page numbers. */
        int tocs, chapterTocs;
        /** Pictures, charts and SmartArt whose parts exist; drawing shapes (text box shapes, canvas leaves). */
        int pictures, shapes;
        private String currentItem;
        private final Deque<Frame> stack = new ArrayDeque<>();
        private Deque<Field> fields = new ArrayDeque<>();
        private final Deque<Deque<Field>> savedFields = new ArrayDeque<>();
        private int deleted, inserted;
        /** Open tracked changes, innermost first: "I:author", "D:author", "MT:author", "MF:author". */
        private final Deque<String> revs = new ArrayDeque<>();
        /** Open w:hyperlink elements: {token, where its text starts}. */
        private final Deque<Object[]> openLinks = new ArrayDeque<>();
        private int inObject;  // inside w:object (OLE): object and preview picture are one object
        private boolean objectCounted;
        // inside w:pict: its pictures are held until its end, and dropped if it is an OLE object (preview only)
        private int inPict, pictPictures;
        // inside lc:lockedCanvas: Word draws only DrawingML shapes there; wpg/wps ones (the engine writes those) show nothing
        private int inCanvas, canvasForeign;
        private boolean pictOle;
        // sectPr: which header/footer references are shown
        private boolean inSect, titlePg;
        private final List<String[]> sectRefs = new ArrayList<>();
        // pPr depth, and the paragraph-mark (pPr/rPr) or table-row (trPr) properties being read for their ins/del
        private int pPrDepth;
        private String container;
        private final Deque<String> rowMarks = new ArrayDeque<>(), cellMarks = new ArrayDeque<>();
        private final StringBuilder pendingStarts = new StringBuilder();

        final Set<String> liveRels;
        /** Relationship id -> external target, for w:hyperlink r:id. */
        final Map<String, String> linkTargets = new HashMap<>();

        Reader(boolean evenAndOdd, Set<String> liveRels) { this.evenAndOdd = evenAndOdd; this.liveRels = liveRels; }

        /** One paragraph being read. state: revision state last written into rev (null = nothing yet). */
        private static final class Frame {
            final StringBuilder raw = new StringBuilder(), all = new StringBuilder(), base = new StringBuilder(), rev = new StringBuilder();
            String state, mark = "";
            boolean hasChar;
            /** Range marks (dev-board#3201) that belong to this paragraph. */
            final List<String> rangeMarks = new ArrayList<>();
            /** Link addresses in this paragraph (field or element), written sorted at its end. */
            final List<String> links = new ArrayList<>();
            /** The last link and where its text ended: a link with the same address right after it is the same link. */
            String lastLink; int lastLinkEnd = -1;
        }

        /** The element points at data that is in the file (r:embed, r:link, r:id, r:dm). */
        private void countDrawing(XMLStreamReader r, String name) {
            String ns = String.valueOf(r.getNamespaceURI());
            if (name.equals("lockedCanvas")) inCanvas++;
            else if (inCanvas > 0 && (ns.contains("wordprocessingGroup") || ns.contains("wordprocessingShape"))) canvasForeign++;
            if (canvasForeign > 0) return;
            if (name.equals("OLEObject") && inPict > 0) pictOle = true;
            // An OLE object's picture is its preview (the engine saves equations as native formulas): not counted.
            if ((name.equals("blip") || name.equals("imagedata") || name.equals("chart") && ns.endsWith("/chart")
                    || name.equals("relIds")) && live(r)) {  // SmartArt relIds: some files write it in the main namespace
                if (inObject > 0) return;
                if (inPict > 0) pictPictures++; else pictures++;
            }
            else if (name.equals("wsp") && ns.contains("wordprocessingShape")
                    || (name.equals("sp") || name.equals("cxnSp")) && ns.endsWith("drawingml/2006/main")) shapes++;
        }

        private boolean live(XMLStreamReader r) {
            for (String name : new String[]{"embed", "link", "id", "dm"}) {
                String id = attr(r, name);
                if (id != null && liveRels.contains(id)) return true;
            }
            return false;
        }

        private static final class Field { boolean code = true; String kind = ""; final StringBuilder instr = new StringBuilder();
            /** The code with tracked deletions left out, and with tracked insertions left out. */
            final StringBuilder accepted = new StringBuilder(), rejected = new StringBuilder();
            boolean simple, marked, showed; String pending; int at = -1;
            /** A link field's tokens: counted once its result shows something (an empty link shows nothing). */
            final List<String> links = new ArrayList<>();
            final java.util.Set<String> instrRevs = new java.util.HashSet<>(); }

        private static final java.util.regex.Pattern QUOTED = java.util.regex.Pattern.compile("\"(?:\\\\.|[^\"\\\\])*\"");
        private static final java.util.regex.Pattern CHAPTER_SWITCH = java.util.regex.Pattern.compile("\\\\s", java.util.regex.Pattern.CASE_INSENSITIVE);

        /** The paragraph text a range mark with no paragraph to belong to is counted under. */
        static final String END_OF_PART = "\u0000";
        private static final Set<String> MOVE_MARKS = Set.of("customXmlMoveFromRangeStart", "customXmlMoveFromRangeEnd",
                "customXmlMoveToRangeStart", "customXmlMoveToRangeEnd",
                "customXmlInsRangeStart", "customXmlInsRangeEnd", "customXmlDelRangeStart", "customXmlDelRangeEnd");

        private static String revKind(String name) {
            return switch (name) {
                case "ins", "cellIns" -> "I"; case "del", "cellDel" -> "D"; case "moveTo" -> "MT"; case "moveFrom" -> "MF";
                default -> null;
            };
        }

        /** Elements that show nothing themselves: a comment range with only these inside is empty. */
        private static final Set<String> NO_CONTENT = Set.of("r", "ins", "del", "commentRangeStart", "commentRangeEnd",
                "commentReference", "bookmarkStart", "bookmarkEnd", "proofErr", "lastRenderedPageBreak");
        private int contentSeen;                                                       // elements with content read so far
        private final Set<String> ranged = new java.util.HashSet<>();                  // comments with a range marker
        private final Map<String, Integer> startedAt = new HashMap<>(), emptyEndedAt = new HashMap<>();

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
                                // A mark can be inserted by one author and deleted by another: both count.
                                if (container.equals("p")) { if (!stack.isEmpty()) stack.peek().mark = joinMark(stack.peek().mark, mark); }
                                else if (!marks.isEmpty()) marks.push(joinMark(marks.pop(), mark));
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
                            contentSeen++;
                            countDrawing(r, name);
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
                        if (name.equals("instrText") && !fields.isEmpty() && !fields.peek().code) hiddenField();  // result written as code
                    } else if (event == XMLStreamConstants.END_ELEMENT) {
                        String name = r.getLocalName();
                        if (skip > 0) { skip--; continue; }
                        if (container != null) { container = null; continue; }
                        if (!wordNamespace(r)) {
                            String ns = String.valueOf(r.getNamespaceURI());
                            if (name.equals("lockedCanvas")) { inCanvas = Math.max(0, inCanvas - 1); if (inCanvas == 0) canvasForeign = 0; }
                            else if (inCanvas > 0 && canvasForeign > 0 && (ns.contains("wordprocessingGroup") || ns.contains("wordprocessingShape"))) canvasForeign--;
                            continue;
                        }
                        if (inSect) { if (name.equals("sectPr")) sectEnd(); continue; }
                        if (name.equals(textElement)) textElement = null;
                        end(name);
                    } else if ((event == XMLStreamConstants.CHARACTERS || event == XMLStreamConstants.CDATA) && skip == 0 && textElement != null) {
                        String text = r.getText();
                        if (textElement.endsWith("nstrText")) { if (!fields.isEmpty() && fields.peek().code) {
                            Field f = fields.peek();
                            f.instr.append(text); instrRevision(f, text);
                            if (!textElement.equals("delInstrText") && deleted == 0) f.accepted.append(text);
                            if (inserted == 0) f.rejected.append(text);
                        } }
                        else emit(text, textElement.equals("delText"));
                    }
                }
                for (String mark : marksForNext) rangeMarks.merge(mark + "\u0001" + END_OF_PART, 1, Integer::sum);
                marksForNext.clear();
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
                // A type the format does not know (60293 has "odd") counts as shown: the engine drops that header.
                boolean shown = type.equals("first") ? titlePg : !type.equals("even") || evenAndOdd;
                if (!shown || ref[2] == null) continue;
                (ref[0].equals("headerReference") ? headerRefs : footerRefs).add(ref[2]);
            }
            sectRefs.clear(); titlePg = false; inSect = false;
        }

        private void start(XMLStreamReader r, String name) {
            if (!NO_CONTENT.contains(name)) contentSeen++;
            if (MOVE_MARKS.contains(name)) {                                       // not reached inside mc:Fallback (skipped)
                if (!stack.isEmpty()) stack.peek().rangeMarks.add(name);
                else if (name.endsWith("End") && lastParaText != null) rangeMarks.merge(name + "\u0001" + lastParaText, 1, Integer::sum);
                else marksForNext.add(name);
            }
            switch (name) {
                case "sectPr" -> { inSect = true; titlePg = false; sectRefs.clear(); }
                case "p" -> {
                    Frame frame = new Frame();
                    frame.rangeMarks.addAll(marksForNext);
                    marksForNext.clear();
                    if (anchors && pendingStarts.length() > 0) { frame.rev.append(pendingStarts); pendingStarts.setLength(0); }
                    stack.push(frame);
                }
                case "pPr" -> pPrDepth++;
                case "tr" -> rowMarks.push("");
                case "tc" -> cellMarks.push("");
                case "txbxContent" -> { savedFields.push(fields); fields = new ArrayDeque<>(); }
                case "del", "moveFrom" -> { deleted++; revs.push(revKind(name) + ":" + attr(r, "author")); }
                case "ins", "moveTo" -> { inserted++; revs.push(revKind(name) + ":" + attr(r, "author")); }
                case "hyperlink" -> {
                    String id = attr(r, "id");
                    openLinks.push(new Object[]{linkToken(id == null ? null : linkTargets.get(id), attr(r, "anchor")),
                            stack.isEmpty() ? -1 : stack.peek().raw.length()});
                }
                case "noBreakHyphen" -> emit("\u2011", false);
                case "object" -> { if (inObject++ == 0) objectCounted = false; }
                case "pict" -> { if (inPict++ == 0) { pictPictures = 0; pictOle = false; } }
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
                case "commentReference" -> { ref(commentRefs, r); if (anchors) anchorReference(attr(r, "id")); }
                case "commentRangeStart" -> { if (anchors) anchorStart(attr(r, "id")); }
                case "commentRangeEnd" -> { if (anchors) anchorEnd(attr(r, "id")); }
                case "fldChar" -> {
                    String kind = attr(r, "fldCharType");
                    if ("begin".equals(kind)) {
                        for (Field f : fields) if (f.code) { hiddenField(); break; }   // a field inside another's code
                        fields.push(new Field());
                    }
                    else if ("separate".equals(kind) && !fields.isEmpty()) openResult(fields.peek());
                    else if ("end".equals(kind) && !fields.isEmpty()) {
                        if (fields.peek().code) {
                            openResult(fields.peek());
                            if (fields.peek().kind.equals("MACROBUTTON")) hiddenField();  // shows its code, has no result
                        }
                        closeResult(fields.pop());
                    }
                }
                case "fldSimple" -> {
                    Field field = new Field();
                    field.simple = true;
                    String instr = attr(r, "instr");
                    field.instr.append(instr == null ? "" : instr);
                    field.accepted.append(field.instr); field.rejected.append(field.instr);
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
                        if (tail.find()) {
                            String points = START.matcher(tail.group()).replaceAll("");
                            pendingStarts.insert(0, POINT.matcher(tail.group()).replaceAll(""));
                            p.rev.setLength(tail.start());
                            p.rev.append(points);
                        }
                    }
                    // In a row or a column inserted/deleted as a whole the paragraph's own mark repeats the row's or
                    // the cell's: the engine writes only the row/cell mark, which still has to be there.
                    String row = rowMarks.isEmpty() ? "" : rowMarks.peek(), cell = cellMarks.isEmpty() ? "" : cellMarks.peek();
                    if (!p.mark.isEmpty() && row.isEmpty() && cell.isEmpty()) p.rev.append('\uE00A').append('P').append(p.mark).append('\uE00B');
                    if (!row.isEmpty()) p.rev.append('\uE00A').append('R').append(row).append('\uE00B');
                    if (!cell.isEmpty()) p.rev.append('\uE00A').append('C').append(cell).append('\uE00B');
                    p.links.sort(null);
                    for (String link : p.links) p.rev.append(link);
                    Para para = new Para(p.raw.toString().strip(), norm(p.all), norm(p.base), p.rev.toString());
                    if (currentItem != null && items.containsKey(currentItem)) items.get(currentItem).add(para);
                    else paragraphs.add(para);
                    for (String mark : p.rangeMarks) rangeMarks.merge(mark + "\u0001" + para.all(), 1, Integer::sum);
                    paraTexts.merge(para.all(), 1, Integer::sum);
                    lastParaText = para.all();
                }
                case "pPr" -> pPrDepth = Math.max(0, pPrDepth - 1);
                case "tr" -> { if (!rowMarks.isEmpty()) rowMarks.pop(); }
                case "tc" -> { if (!cellMarks.isEmpty()) cellMarks.pop(); }
                case "txbxContent" -> fields = savedFields.isEmpty() ? new ArrayDeque<>() : savedFields.pop();
                case "object" -> inObject = Math.max(0, inObject - 1);
                case "pict" -> { if (inPict > 0 && --inPict == 0 && !pictOle) pictures += pictPictures; }
                case "hyperlink" -> { if (!openLinks.isEmpty()) { Object[] l = openLinks.pop(); addLink((String) l[0], (int) l[1]); } }
                case "del", "moveFrom" -> { deleted = Math.max(0, deleted - 1); if (!revs.isEmpty()) revs.pop(); }
                case "ins", "moveTo" -> { inserted = Math.max(0, inserted - 1); if (!revs.isEmpty()) revs.pop(); }
                case "fldSimple" -> { while (!fields.isEmpty() && !fields.peek().simple) fields.pop(); if (!fields.isEmpty()) closeResult(fields.pop()); }
                default -> { if (name.equals(itemElement)) currentItem = null; }
            }
        }

        private void anchorStart(String id) {
            String token = "\uE008S" + id + "\uE009";
            ranged.add(id);
            startedAt.put(id, contentSeen);
            if (stack.isEmpty()) pendingStarts.append(token);
            else stack.peek().rev.append(token);
        }

        /**
         * An end before any text of a paragraph, or outside one, closes the range in the paragraph before. A range that
         * holds nothing is one mark (Z) where it stands.
         */
        private void anchorEnd(String id) {
            String token = "\uE008E" + id + "\uE009";
            ranged.add(id);
            Integer started = startedAt.remove(id);
            if (started != null && started == contentSeen && !stack.isEmpty()) {
                StringBuilder rev = stack.peek().rev;
                String start = "\uE008S" + id + "\uE009";
                int at = rev.lastIndexOf(start);
                if (at >= 0) {
                    rev.replace(at, at + start.length(), "\uE008Z" + id + "\uE009");
                    emptyEndedAt.put(id, contentSeen);
                    return;
                }
            }
            if (!stack.isEmpty() && stack.peek().hasChar) { stack.peek().rev.append(token); return; }
            if (!stack.isEmpty() && paragraphs.isEmpty()) { stack.peek().rev.append(token); return; }
            appendToLast(token);
        }

        /**
         * The mark of a comment whose range holds nothing and ends right where its reference stands (Z becomes P),
         * or of a comment with a reference only (R). The engine writes the first as the second; {@link #samePoints}
         * lines them up. An empty range whose reference is elsewhere stays a range.
         */
        private void anchorReference(String id) {
            if (id == null || stack.isEmpty()) return;
            StringBuilder rev = stack.peek().rev;
            Integer ended = emptyEndedAt.remove(id);
            if (ended != null && ended == contentSeen) {
                String empty = "\uE008Z" + id + "\uE009";
                int at = rev.lastIndexOf(empty);
                if (at >= 0) rev.setCharAt(at + 1, 'P');
            } else if (!ranged.contains(id)) rev.append("\uE008R").append(id).append('\uE009');
        }

        private void appendToLast(String token) {
            if (paragraphs.isEmpty()) { pendingStarts.append(token); return; }
            Para last = paragraphs.get(paragraphs.size() - 1);
            paragraphs.set(paragraphs.size() - 1, new Para(last.raw(), last.all(), last.base(), last.rev() + token));
        }

        /**
         * After reading the body and the comments: starts left over go to the last paragraph; each id becomes its
         * comment's text, so comments the engine renumbers or reorders mark the same ranges (drift.md), and a
         * comment that ends up on other words is a changed range.
         */
        void finishAnchors(Map<String, String> commentKeys) {
            if (pendingStarts.length() > 0) {
                String left = pendingStarts.toString();
                pendingStarts.setLength(0);
                appendToLast(left);
                pendingStarts.setLength(0);
            }
            Set<String> referenced = new java.util.HashSet<>(commentRefs);
            for (int i = 0; i < paragraphs.size(); i++) {
                Para p = paragraphs.get(i);
                if (p.rev().indexOf('\uE008') < 0) continue;
                java.util.regex.Matcher m = ANCHOR.matcher(p.rev());
                StringBuilder out = new StringBuilder();
                while (m.find()) {
                    // A range whose comment is gone from the body shows nothing; the comment itself is compared apart.
                    String at = referenced.contains(m.group(2)) ? commentKeys.getOrDefault(m.group(2), "?") : null;
                    String kind = m.group(1), mark = "";
                    if (at != null && kind.equals("Z")) mark = "\uE008E" + at + "\uE009\uE008S" + at + "\uE009";
                    else if (at != null && !(kind.equals("R") && ranged.contains(m.group(2)))) mark = "\uE008" + kind + at + "\uE009";
                    m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(mark));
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
            // "\PAGE" is read as PAGE (Word and the engine both do; the engine saves it back as " PAGE ").
            field.kind = words.length == 0 ? "" : words[0].replaceFirst("^\\\\+", "").toUpperCase(java.util.Locale.ROOT);
            field.code = false;
            if (HELD.matcher(field.instr).find()) held++;
            if (stack.isEmpty()) return;
            field.at = stack.peek().raw.length();
            boolean hyperlink = field.kind.equals("HYPERLINK");
            if (hyperlink) {
                String[] accepted = linkCode(field.accepted), rejected = linkCode(field.rejected);
                String token = linkToken(accepted[0], accepted[1]);
                if (token != null) field.links.add(token);
                token = linkToken(rejected[0], rejected[1]);
                if (token != null && !java.util.Arrays.equals(accepted, rejected)) field.links.add(token);
            }
            for (Field other : fields) if (other != field && (other.code || VOLATILE.contains(other.kind))) return;
            Frame p = stack.peek();
            if (!VOLATILE.contains(field.kind)) {
                // Other fields' results are text, marked so a session that updated fields can leave them out.
                field.marked = true;
                // A link's address is compared on its own (link tokens); a change that encloses the whole field is
                // already in the result's marks.
                if (!hyperlink) for (String state : new java.util.TreeSet<>(field.instrRevs)) if (!state.equals(revState())) p.rev.append(FIELD_REV_START).append('F').append(state).append(FIELD_REV_END);
                p.all.append(RESULT_START); p.base.append(RESULT_START); p.rev.append(RESULT_START);
                return;
            }
            String token = "\uE000" + field.kind + "\uE001";
            // An empty TOC or index shows nothing: it is only "there" once it has content.
            if (MAY_BE_EMPTY.contains(field.kind)) { field.pending = token; return; }
            p.all.append(token); p.base.append(token); p.rev.append(token);
        }

        /** The TOC code has the \s switch (chapter numbers before page numbers); text in quotes is not a switch. */
        private static boolean chapterNumbers(CharSequence instr) {
            return CHAPTER_SWITCH.matcher(QUOTED.matcher(instr).replaceAll("\"\"")).find();
        }

        private void closeResult(Field field) {
            if (field.showed && !stack.isEmpty()) for (String token : field.links) addLink(token, field.at);
            if (!field.marked || stack.isEmpty()) return;
            Frame p = stack.peek();
            p.all.append(RESULT_END); p.base.append(RESULT_END); p.rev.append(RESULT_END);
            // Word draws an EQ (a circled number, a fraction) or SYMBOL field from its code and stores no result: the
            // field is all there is of it, so it counts as a formula does. The engine drops such a field on opening.
            if (field.showed || !field.kind.equals("EQ") && !field.kind.equals("SYMBOL")) return;
            emitObject();
            // It has no words to carry the mark of a deletion: without it, a deleted field that comes back looks the same.
            if (deleted > 0) p.rev.append(FIELD_REV_START).append('F').append(revState()).append(FIELD_REV_END);
        }

        /** A field Word shows nothing of (or only its code): the editor may write a result for it. */
        private void hiddenField() {
            if (!stack.isEmpty()) stack.peek().all.append(HIDDEN_FIELD);
        }

        /** A pending TOC/index token is written once its result shows something. */
        private boolean shown(Frame p) {
            for (Field f : fields) if (f.code) return false;
            for (Field f : fields) {
                if (f.pending != null) {
                    p.all.append(f.pending); p.base.append(f.pending); p.rev.append(f.pending);
                    f.pending = null;
                    if (f.kind.equals("TOC")) { tocs++; if (chapterNumbers(f.instr)) chapterTocs++; }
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
            markShowed();
            if (!shown(p)) return;
            p.all.append(OBJECT);
            if (deleted == 0) p.base.append(OBJECT);
        }

        private void emit(String text, boolean deletedText) {
            if (text.isEmpty() || stack.isEmpty()) return;
            Frame p = stack.peek();
            boolean visible = false;
            for (int i = 0; i < text.length() && !visible; i++) visible = !ignorable(text.charAt(i));
            if (visible) { markShowed(); if (!shown(p)) return; }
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

        /** Something visible is shown in every open field's result (a link inside a TOC's result shows too). */
        private void markShowed() {
            for (Field f : fields) if (f.code) return;
            for (Field f : fields) f.showed = true;
        }

        /**
         * A link (address and bookmark) whose text started at {@code start}, counted in the paragraph whether or not
         * it is in a tracked change. One that starts where a link to the same place ended is that link: the engine
         * splits links at tabs and comment anchors and joins neighbours (baseline-cost/drift.md).
         */
        private void addLink(String token, int start) {
            if (token == null || stack.isEmpty()) return;
            Frame p = stack.peek();
            int end = p.raw.length();
            if (!token.equals(p.lastLink) || start != p.lastLinkEnd) p.links.add(token);
            p.lastLink = token; p.lastLinkEnd = end;
        }

        private static String linkToken(String address, String anchor) {
            if ((anchor == null || anchor.isBlank()) && address != null && address.indexOf('#') >= 0) {
                anchor = address.substring(address.indexOf('#') + 1);       // "a/#b" is written back as "a/" with bookmark "b"
                address = address.substring(0, address.indexOf('#'));
            }
            // A bookmark name has no spaces: the engine writes "a b" as "a_b" and renames the bookmark the same way.
            String a = linkAddress(address), b = anchor == null ? "" : anchor.strip().replaceAll("\\s", "_");
            if (a.isEmpty() && b.isEmpty()) return null;
            return LINK_START + a + (b.isEmpty() ? "" : "#" + b) + LINK_END;
        }

        /** Address and \\l bookmark of a HYPERLINK field's code. */
        private static String[] linkCode(CharSequence code) {
            List<String> args = new ArrayList<>();
            String s = code.toString();
            for (int i = 0; i < s.length(); ) {
                char c = s.charAt(i);
                if (Character.isWhitespace(c)) { i++; continue; }
                StringBuilder arg = new StringBuilder();
                if (c == '"') {
                    for (i++; i < s.length() && s.charAt(i) != '"'; i++) {
                        if (s.charAt(i) == '\\' && i + 1 < s.length() && (s.charAt(i + 1) == '\\' || s.charAt(i + 1) == '"')) i++;
                        arg.append(s.charAt(i));
                    }
                    i++;
                    args.add("\u0000" + arg);                                  // quoted: never a switch
                } else {
                    for (; i < s.length() && !Character.isWhitespace(s.charAt(i)); i++) arg.append(s.charAt(i));
                    args.add(arg.toString());
                }
            }
            String address = null, anchor = null;
            for (int i = 1; i < args.size(); i++) {
                String arg = args.get(i);
                if (arg.startsWith("\\") ) {
                    String sw = arg.toLowerCase(java.util.Locale.ROOT);
                    String next = i + 1 < args.size() ? args.get(i + 1) : null;
                    if ((sw.equals("\\l") || sw.equals("\\o") || sw.equals("\\t")) && next != null) {
                        if (sw.equals("\\l") && anchor == null) anchor = next.replace("\u0000", "");
                        i++;
                    }
                } else if (address == null) address = arg.replace("\u0000", "");
            }
            return new String[]{address, anchor};
        }

        /** A tracked change inside a field's code (a link's address, a reference's target): kept in the revision text
         *  once per field and kind just before its result, so a save that drops it (the field written as a plain
         *  link) differs. Fields whose result is not compared (page numbers, dates, ...) leave it out too. */
        private void instrRevision(Field f, String text) {
            if (revs.isEmpty()) return;
            for (int i = 0; i < text.length(); i++) if (!ignorable(text.charAt(i))) { f.instrRevs.add(revState()); return; }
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

    private static final java.util.regex.Pattern TRAILING_STARTS = java.util.regex.Pattern.compile("(\uE008[SPRZ][^\uE009]*\uE009)+$");
    private static final java.util.regex.Pattern START = java.util.regex.Pattern.compile("\uE008S[^\uE009]*\uE009");
    private static final java.util.regex.Pattern POINT = java.util.regex.Pattern.compile("\uE008[PRZ][^\uE009]*\uE009");
    private static final java.util.regex.Pattern ANCHOR = java.util.regex.Pattern.compile("\uE008([SEPRZ])([^\uE009]*)\uE009");
    private static final java.util.regex.Pattern ANCHOR_RUN = java.util.regex.Pattern.compile("(\uE008[SEPRZ][^\uE009]*\uE009){2,}");

    static boolean ignorable(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c) || c == '\u00AD' || c == '\uFEFF'
                || c >= '\u200B' && c <= '\u200F' || c >= '\u2060' && c <= '\u2064';
    }

    static final String OBJECT = "\uE002OBJ\uE003";

    /** In a paragraph's "all" text only: a field there shows nothing in Word (or only its code), see {@link #onlyResultsGrew}. */
    static final String HIDDEN_FIELD = "\uE010";

    /** How many objects (pictures etc.) a text holds. */
    static int objectCount(String text) {
        int count = 0;
        for (int at = text.indexOf(OBJECT); at >= 0; at = text.indexOf(OBJECT, at + 1)) count++;
        return count;
    }

    static String words(String text) {
        return text.replace(OBJECT, "").replace(HIDDEN_FIELD, "");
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
        return text.replaceAll("\uE000[^\uE001]*\uE001", "").replace(RESULT_START, "").replace(RESULT_END, "").replace(HIDDEN_FIELD, "");
    }

    /** Field marks around results of non-recalculating fields (REF, STYLEREF, DOCPROPERTY, ...). */
    static final String RESULT_START = "\uE004", RESULT_END = "\uE005";

    /** Marks around a link token in the revision text. */
    static final char LINK_START = '\uE00E', LINK_END = '\uE00F';

    /** A link address as it is compared: trimmed, backslashes as slashes, percent-decoded, no trailing slash.
     *  Scheme, host and path case are kept. */
    static String linkAddress(String address) {
        if (address == null) return "";
        String a = address.strip().replace('\\', '/');
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < a.length(); i++) {
            char c = a.charAt(i);
            if (c == '%' && i + 2 < a.length() && Character.digit(a.charAt(i + 1), 16) >= 0 && Character.digit(a.charAt(i + 2), 16) >= 0) {
                bytes.write(Integer.parseInt(a.substring(i + 1, i + 3), 16));
                i += 2;
                continue;
            }
            if (bytes.size() > 0) { out.append(bytes.toString(java.nio.charset.StandardCharsets.UTF_8)); bytes.reset(); }
            out.append(c);
        }
        if (bytes.size() > 0) out.append(bytes.toString(java.nio.charset.StandardCharsets.UTF_8));
        if (out.length() > 0 && out.charAt(out.length() - 1) == '/') out.setLength(out.length() - 1);
        return out.toString();
    }

    private static final java.util.regex.Pattern LINK = java.util.regex.Pattern.compile("\uE00E[^\uE00F]*\uE00F");

    /** The link tokens of a revision text, sorted. */
    static List<String> links(String rev) {
        List<String> out = new ArrayList<>();
        java.util.regex.Matcher m = LINK.matcher(rev);
        while (m.find()) out.add(m.group());
        out.sort(null);
        return out;
    }

    /** Every link of {@code before} is also in {@code after} (as many times). */
    static boolean linksKept(List<String> before, List<String> after) {
        Map<String, Integer> left = new HashMap<>();
        for (String l : after) left.merge(l, 1, Integer::sum);
        for (String l : before) if (left.merge(l, -1, Integer::sum) < 0) return false;
        return true;
    }

    /** Marks around a tracked change in a field's code. */
    static final char FIELD_REV_START = '\uE00C', FIELD_REV_END = '\uE00D';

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
        // A table of contents is still there but no longer has its \s switch: the engine drops the switch and the
        // chapter number before every page number (tdf154319-ToC_with_s_and_d). A deleted table is not this.
        if (after.chapterTocs() < before.chapterTocs()
                && after.tocs() - after.chapterTocs() > before.tocs() - before.chapterTocs()) {
            losses.add(new Loss("body", "TOC \\s", "", "toc"));
        }
        // A picture, chart, SmartArt or drawing shape fewer in a story is gone (fdo76249, tdf143476, testComment).
        for (Map.Entry<String, int[]> d : before.drawings().entrySet()) {
            int[] now = after.drawings().getOrDefault(d.getKey(), new int[2]);
            if (now[0] < d.getValue()[0] || now[1] < d.getValue()[1]) losses.add(new Loss(d.getKey(),
                    "pictures " + d.getValue()[0] + ", shapes " + d.getValue()[1], "pictures " + now[0] + ", shapes " + now[1], "picture"));
        }
        losses.addAll(DocxLookGuard.compare(before.looks(), after.looks()));
        // dev-board#3201: the engine drops Word range marks around whole paragraphs (moves, tdf150166; inserts and
        // deletes) while the paragraphs stay, so the text compare does not see that the pending revision is gone.
        // Compared per story and per paragraph, so marks the same save added elsewhere (another tag, story or
        // paragraph) do not make up for lost ones. A mark whose paragraph is gone or reads differently is left to the
        // text compare: the user deleted or edited that paragraph (session.removed/touched), or the words are lost.
        if (!session.revisionsResolved()) {
            for (Map.Entry<String, Map<String, Integer>> story : before.rangeMarks().entrySet()) {
                Map<String, Integer> now = after.rangeMarks().getOrDefault(story.getKey(), Map.of());
                Map<String, Integer> textsBefore = before.rangeTexts().getOrDefault(story.getKey(), Map.of());
                Map<String, Integer> textsAfter = after.rangeTexts().getOrDefault(story.getKey(), Map.of());
                int lost = 0;
                for (Map.Entry<String, Integer> mark : story.getValue().entrySet()) {
                    int gone = mark.getValue() - now.getOrDefault(mark.getKey(), 0);
                    if (gone <= 0) continue;
                    String text = mark.getKey().substring(mark.getKey().indexOf('\u0001') + 1);
                    if (!text.equals(Reader.END_OF_PART) && textsAfter.getOrDefault(text, 0) < textsBefore.getOrDefault(text, 0)) continue;
                    lost += gone;
                }
                if (lost == 0) continue;
                // No excerpt: the paragraphs are still there; the editor names the kind ("修订") and the story instead.
                losses.add(new Loss(story.getKey(), "", "", "revision"));
                log.info("[docx-guard] Word revision range marks lost in {}: {}", story.getKey(), lost);
            }
        }
        if (after.formatRevisions() < before.formatRevisions()) {
            log.info("[docx-guard] tracked formatting changes {} -> {} (not blocking)", before.formatRevisions(), after.formatRevisions());
        }
        if (losses.size() >= max) return losses.subList(0, max);
        Set<String> fileAuthors = authors(before);
        for (Map.Entry<String, List<Para>> entry : before.stories().entrySet()) {
            List<Para> old = entry.getValue(), now = after.stories().getOrDefault(entry.getKey(), List.of());
            if (entry.getKey().equals("body")) {
                Set<String> points = new java.util.HashSet<>();
                points(old, points); points(now, points);
                old = samePoints(old, points); now = samePoints(now, points);
            }
            compareStory(entry.getKey(), old, now, session.inStory(entry.getKey()), touched, removed, unchanged, fileAuthors, losses, max);
            if (losses.size() >= max) break;
        }
        return losses;
    }

    /** The comments whose range holds nothing and ends at its reference (see {@code anchorReference}). */
    private static void points(List<Para> paras, Set<String> out) {
        for (Para p : paras) {
            java.util.regex.Matcher m = ANCHOR.matcher(p.rev());
            while (m.find()) if (m.group(1).equals("P")) out.add(m.group(2));
        }
    }

    /**
     * dev-board#3197: the engine leaves out the empty range of a comment that marks no words and keeps its
     * reference in the same place. For a comment that is such a point on either side, a reference alone is the same
     * mark. Other references without a range are left out: the place of those is not compared.
     */
    private static List<Para> samePoints(List<Para> paras, Set<String> points) {
        List<Para> out = new ArrayList<>(paras.size());
        for (Para p : paras) {
            if (p.rev().indexOf("\uE008R") < 0) { out.add(p); continue; }
            java.util.regex.Matcher m = ANCHOR.matcher(p.rev());
            StringBuilder rev = new StringBuilder();
            while (m.find()) {
                String mark = !m.group(1).equals("R") ? m.group() : points.contains(m.group(2)) ? "\uE008P" + m.group(2) + "\uE009" : "";
                m.appendReplacement(rev, java.util.regex.Matcher.quoteReplacement(mark));
            }
            m.appendTail(rev);
            out.add(new Para(p.raw(), p.all(), p.base(), Reader.sortCoincident(rev.toString())));
        }
        return out;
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
            // Fields that showed nothing in the file and show text after saving (a field inside another field's code
            // taken out, a result written as code, a MACROBUTTON's text moved to its result): nothing outside the
            // results changed and every result word of the file is still there.
            if (checkPlain && onlyResultsGrew(o, n, olds, news)) continue;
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
            losses.add(new Loss(story, excerpt(beforeText), excerpt(afterText), view.kindOf(olds, news)));
            if (losses.size() >= max) return;
        }
    }

    /**
     * The old paragraphs hold a field Word shows nothing of, and {@code olds} and {@code news} differ only inside
     * field results and by added recalculating fields or objects: the same words, plain words and revision marks outside results, and
     * every result word and field of the old side still there in the same order.
     */
    private static boolean onlyResultsGrew(List<Para> o, List<Para> n, List<Integer> olds, List<Integer> news) {
        StringBuilder oldRes = new StringBuilder(), newRes = new StringBuilder();
        String[] before = new String[3], after = new String[3];
        List<String> oldFields = new ArrayList<>(), newFields = new ArrayList<>();
        int oldObjects = 0, newObjects = 0;
        boolean hidden = false;
        for (int x : olds) hidden |= o.get(x).all().contains(HIDDEN_FIELD);
        if (!hidden) return false;
        for (int side = 0; side < 2; side++) {
            List<Para> paras = side == 0 ? o : n;
            StringBuilder all = new StringBuilder(), base = new StringBuilder(), rev = new StringBuilder();
            for (int x : side == 0 ? olds : news) {
                Para p = paras.get(x);
                all.append(outsideResults(words(p.all()), side == 0 ? oldRes : newRes));
                base.append(outsideResults(words(p.base()), null));
                rev.append(outsideResults(LINK.matcher(joinRev(List.of(p.rev()))).replaceAll(""), null));
                java.util.regex.Matcher m = FIELD_TOKEN.matcher(p.all());
                while (m.find()) (side == 0 ? oldFields : newFields).add(m.group());
                if (side == 0) oldObjects += objectCount(p.base()); else newObjects += objectCount(p.base());
            }
            String[] views = side == 0 ? before : after;
            views[0] = all.toString(); views[1] = base.toString(); views[2] = rev.toString();
        }
        if (!java.util.Arrays.equals(before, after) || oldObjects > newObjects || !linksKept(oldFields, newFields)) return false;
        return isSubsequence(norm(oldRes), norm(newRes));
    }

    /**
     * A text without field results and recalculating-field tokens; the result words go to {@code results}. Tracked
     * change marks inside a result stay, so a result whose text was a tracked deletion still counts.
     */
    private static String outsideResults(String text, StringBuilder results) {
        StringBuilder out = new StringBuilder(text.length());
        int depth = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\uE000') {                                                      // <field token>
                int close = text.indexOf('\uE001', i);
                if (close > 0) { i = close; continue; }
            }
            if (c == RESULT_START.charAt(0)) { depth++; continue; }
            if (c == RESULT_END.charAt(0)) { if (depth > 0) depth--; continue; }
            if (depth == 0) { out.append(c); continue; }
            if (c == '\uE006') {
                int close = text.indexOf('\uE007', i);
                if (close > 0) { if (close > i + 1) out.append(text, i, close + 1); i = close; continue; }
            }
            if (results != null) results.append(c);
        }
        return out.toString();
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

        /** What a failing region lost (see {@link Loss}): words first, then a link, comment ranges, tracked changes. */
        String kindOf(List<Integer> olds, List<Integer> news) {
            if (lost(olds, news)) return wordsKept(olds, news) ? "picture" : "text";   // only objects went
            if (changed(olds, news)) return sameWords(olds, news) ? "revision" : "text";   // tracked words turned plain, or back
            List<String> before = new ArrayList<>(), after = new ArrayList<>();
            for (int x : olds) before.add(ra[x]);
            for (int y : news) after.add(rb[y]);
            String oldRev = joinRev(before), newRev = joinRev(after);
            if (!linksKept(links(oldRev), links(newRev))) return "link";
            oldRev = ANCHOR.matcher(LINK.matcher(oldRev).replaceAll("")).replaceAll("");
            newRev = ANCHOR.matcher(LINK.matcher(newRev).replaceAll("")).replaceAll("");
            return oldRev.equals(newRev) ? "comment" : "revision";
        }

        /** All words (deleted, inserted and plain, in order) are the same, links aside: only their tracked state changed. */
        boolean sameWords(List<Integer> olds, List<Integer> news) {
            return LINK.matcher(plain(olds, a)).replaceAll("").equals(LINK.matcher(plain(news, b)).replaceAll(""));
        }

        /** Every word of olds is still in news, in order: what lost() found missing is objects only. */
        boolean wordsKept(List<Integer> olds, List<Integer> news) {
            StringBuilder oldText = new StringBuilder(), newText = new StringBuilder();
            for (int x : olds) oldText.append(a[x]);
            for (int y : news) newText.append(b[y]);
            return isSubsequence(oldText, newText);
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
            // Links: a multiset of addresses (a field link and an element link are the same); only a lost one counts,
            // and one that went to another place in the story is not lost.
            if (!linksKept(links(oldRev), links(newRev)) && !linksKept(links(oldRevStory), links(newRevStory))) return true;
            oldRev = LINK.matcher(oldRev).replaceAll(""); newRev = LINK.matcher(newRev).replaceAll("");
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

    private static final java.util.regex.Pattern INSERTED_MARK_TOKEN = java.util.regex.Pattern.compile("\uE00API:([^\uE00B>]*)\uE00B");
    private static final java.util.regex.Pattern REVISION_MARK = java.util.regex.Pattern.compile("[\uE006\uE00A]([^\uE007\uE00B]*)[\uE007\uE00B]");
    private static final java.util.regex.Pattern AUTHOR = java.util.regex.Pattern.compile("[A-Z]+:([^>\uE007\uE00B]*)");

    private static String joinMark(String was, String mark) { return was.isEmpty() ? mark : was + ">" + mark; }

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

    private static final java.util.regex.Pattern INSERTED_MARK_ONLY = java.util.regex.Pattern.compile("(\uE00API:[^\uE00B>]*\uE00B)+");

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
