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
 * <p>The editor sends what this session changed (see {@link SessionEdits}): a changed region of the file is
 * allowed when the session reports an edit in or next to it.
 */
public final class DocxTextGuard {
    private DocxTextGuard() {}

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

    /** One paragraph: raw = readable text; all = normalized words incl. tracked text; base = without ins/del. */
    record Para(String raw, String all, String base) {}

    /**
     * story name -> paragraphs, in reading order. broken: why the file could not be read (an XML part that is not
     * well-formed, a damaged zip), or null. No verdict is given on such a file: whether a save can be opened is
     * decided by the editor's own XML check before upload (#2732, docxSaveGuard.js), not here.
     */
    public record Snapshot(Map<String, List<Para>> stories, String broken) {
        Snapshot(Map<String, List<Para>> stories) { this(stories, null); }
    }

    /** One place where text of the original is gone or different. before/after are readable excerpts. */
    public record Loss(String story, String before, String after) {}

    /**
     * What the editor session changed, sent with the save. touched: current text of paragraphs the user or AI
     * edited without track changes; removed: text deleted that way (and deleted comments);
     * revisionsResolved: tracked changes were accepted/rejected; fieldsUpdated: the user updated fields.
     */
    public record SessionEdits(List<String> touched, List<String> removed, boolean revisionsResolved, boolean fieldsUpdated) {
        static final SessionEdits NONE = new SessionEdits(List.of(), List.of(), false, false);

        static SessionEdits parse(String json) {
            if (json == null || json.isBlank()) return NONE;
            try {
                JsonNode node = new ObjectMapper().readTree(json);
                return new SessionEdits(strings(node.get("touched")), strings(node.get("removed")),
                        node.path("revisionsResolved").asBoolean(false), node.path("fieldsUpdated").asBoolean(false));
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
                try (InputStream in = zip.getInputStream(main)) { body.read(in); }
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
                        Para joined = join(reader.paragraphs);
                        if (!joined.all().isEmpty()) unique.putIfAbsent(joined.all(), joined);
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
                    if (part != null && !used.isEmpty()) {
                        reading[0] = "word/" + notes[0] + ".xml";
                        Reader reader = new Reader(false, liveRels(zip, "word/" + notes[0] + ".xml"));
                        reader.itemElement = notes[1];
                        try (InputStream in = zip.getInputStream(part)) { reader.read(in); }
                        parsed.add("word/" + notes[0] + ".xml");
                        for (String id : used) {
                            List<Para> item = reader.items.get(id);
                            if (item != null) paras.add(join(item));
                        }
                    }
                    stories.put(notes[0], paras);
                }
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
                return new Snapshot(stories);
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
        for (Para p : paras) {
            if (p.all().isEmpty()) continue;
            if (raw.length() > 0) raw.append(" / ");
            raw.append(p.raw()); all.append(p.all()); base.append(p.base());
        }
        return new Para(raw.toString(), all.toString(), base.toString());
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
        private String currentItem;
        private final Deque<StringBuilder[]> stack = new ArrayDeque<>();
        private Deque<Field> fields = new ArrayDeque<>();
        private final Deque<Deque<Field>> savedFields = new ArrayDeque<>();
        private int deleted, inserted;
        private int inObject;  // inside w:object (OLE): object and preview picture are one object
        private boolean objectCounted;
        // sectPr: which header/footer references are shown
        private boolean inSect, titlePg;
        private final List<String[]> sectRefs = new ArrayList<>();

        final Set<String> liveRels;

        Reader(boolean evenAndOdd, Set<String> liveRels) { this.evenAndOdd = evenAndOdd; this.liveRels = liveRels; }

        /** The element points at data that is in the file (r:embed, r:link, r:id, r:dm). */
        private boolean live(XMLStreamReader r) {
            for (String name : new String[]{"embed", "link", "id", "dm"}) {
                String id = attr(r, name);
                if (id != null && liveRels.contains(id)) return true;
            }
            return false;
        }

        private static final class Field { boolean code = true; String kind = ""; final StringBuilder instr = new StringBuilder(); boolean simple, marked; }

        void read(InputStream in) throws XMLStreamException {
            XMLStreamReader r = XML.createXMLStreamReader(in);
            try {
                int skip = 0;
                String textElement = null;
                while (r.hasNext()) {
                    int event = r.next();
                    if (event == XMLStreamConstants.START_ELEMENT) {
                        String name = r.getLocalName();
                        if (skip > 0) { skip++; continue; }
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
                case "p" -> stack.push(new StringBuilder[]{new StringBuilder(), new StringBuilder(), new StringBuilder()});
                case "txbxContent" -> { savedFields.push(fields); fields = new ArrayDeque<>(); }
                case "del", "moveFrom" -> deleted++;
                case "ins", "moveTo" -> inserted++;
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
                    if (name.equals(itemElement)) { currentItem = attr(r, "id"); items.put(currentItem, new ArrayList<>()); }
                }
            }
        }

        private void end(String name) {
            switch (name) {
                case "p" -> {
                    StringBuilder[] p = stack.pop();
                    Para para = new Para(p[0].toString().strip(), norm(p[1]), norm(p[2]));
                    if (currentItem != null && items.containsKey(currentItem)) items.get(currentItem).add(para);
                    else paragraphs.add(para);
                }
                case "txbxContent" -> fields = savedFields.isEmpty() ? new ArrayDeque<>() : savedFields.pop();
                case "object" -> inObject = Math.max(0, inObject - 1);
                case "del", "moveFrom" -> deleted = Math.max(0, deleted - 1);
                case "ins", "moveTo" -> inserted = Math.max(0, inserted - 1);
                case "fldSimple" -> { while (!fields.isEmpty() && !fields.peek().simple) fields.pop(); if (!fields.isEmpty()) closeResult(fields.pop()); }
                default -> { if (name.equals(itemElement)) currentItem = null; }
            }
        }

        private void ref(List<String> refs, XMLStreamReader r) {
            String id = attr(r, "id");
            if (id != null) refs.add(id);
        }

        private void openResult(Field field) {
            String[] words = field.instr.toString().trim().split("\\s+");
            field.kind = words.length == 0 ? "" : words[0].toUpperCase(java.util.Locale.ROOT);
            field.code = false;
            if (stack.isEmpty()) return;
            for (Field other : fields) if (other != field && (other.code || VOLATILE.contains(other.kind))) return;
            StringBuilder[] p = stack.peek();
            if (!VOLATILE.contains(field.kind)) {
                // Other fields' results are text, marked so a session that updated fields can leave them out.
                field.marked = true;
                p[1].append(RESULT_START); p[2].append(RESULT_START);
                return;
            }
            String token = "\uE000" + field.kind + "\uE001";
            p[1].append(token); p[2].append(token);
        }

        private void closeResult(Field field) {
            if (!field.marked || stack.isEmpty()) return;
            StringBuilder[] p = stack.peek();
            p[1].append(RESULT_END); p[2].append(RESULT_END);
        }

        /**
         * Pictures, charts, SmartArt, formulas and embedded objects: each is one token. In base unless inside a tracked
         * deletion (an object in a tracked insertion stays when the changes are accepted).
         */
        private void emitObject() {
            if (stack.isEmpty()) return;
            for (Field f : fields) if (f.code || VOLATILE.contains(f.kind)) return;
            StringBuilder[] p = stack.peek();
            p[1].append(OBJECT);
            if (deleted == 0) p[2].append(OBJECT);
        }

        private void emit(String text, boolean deletedText) {
            if (text.isEmpty() || stack.isEmpty()) return;
            for (Field f : fields) if (f.code || VOLATILE.contains(f.kind)) return;
            StringBuilder[] p = stack.peek();
            boolean tracked = deletedText || deleted > 0 || inserted > 0;
            if (p[0].length() < 400) p[0].append(text);
            p[1].append(text);
            if (!tracked) p[2].append(text);
        }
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
            if (Character.isWhitespace(c) || Character.isSpaceChar(c) || c == '\u00AD' || c == '\uFEFF'
                    || c >= '\u200B' && c <= '\u200F' || c >= '\u2060' && c <= '\u2064') continue;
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
        for (String t : session.touched()) { String n = norm(t); if (!n.isEmpty()) touched.add(n); }
        for (String t : session.removed()) { String n = norm(t); if (!n.isEmpty()) removed.add(n); }
        for (Map.Entry<String, List<Para>> entry : before.stories().entrySet()) {
            List<Para> old = entry.getValue(), now = after.stories().getOrDefault(entry.getKey(), List.of());
            compareStory(entry.getKey(), old, now, session, touched, removed, losses, max);
            if (losses.size() >= max) break;
        }
        return losses;
    }

    private static String plain(Para p, SessionEdits session) {
        return fieldView(p.base(), session);
    }

    private static String text(Para p, boolean old, SessionEdits session) {
        String text = old && session.revisionsResolved() ? p.base() : p.all();
        return fieldView(text, session);
    }

    private static void compareStory(String story, List<Para> oldParas, List<Para> newParas, SessionEdits session,
                                     List<String> touched, List<String> removed, List<Loss> losses, int max) {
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
        String[] ka = new String[a.length], kb = new String[b.length];
        for (int i = 0; i < a.length; i++) ka[i] = a[i] + "\u0001" + (checkPlain ? pa[i] : "") + "\u0001" + ca[i];
        for (int i = 0; i < b.length; i++) kb[i] = b[i] + "\u0001" + (checkPlain ? pb[i] : "") + "\u0001" + cb[i];
        View view = new View(a, b, pa, pb, ca, cb, storyObjectsKept, checkPlain, String.join("", b),
                String.join("\u0001", pa), String.join("\u0001", pb));
        for (int[] region : diff(ka, kb)) {
            int i = region[0], j = region[1], k = region[2], m = region[3];
            List<Integer> olds = new ArrayList<>(), news = new ArrayList<>();
            for (int x = i; x < j; x++) olds.add(x);
            for (int x = k; x < m; x++) news.add(x);
            if (!view.fails(olds, news)) continue;
            // Leave out what the session changed, then look again at the rest of the region.
            if (!touched.isEmpty() || !removed.isEmpty()) {
                int before = olds.size() + news.size();
                olds.removeIf(x -> editedOld(stripTokens(o.get(x).all()), touched, removed));
                news.removeIf(y -> editedNew(stripTokens(n.get(y).all()), touched));
                if (!view.fails(olds, news)) continue;
                // Typing next to a text box's anchor puts the box's words into the tracked insertion:
                // no word is lost, only fewer stay outside tracked changes.
                if (olds.size() + news.size() < before && !view.lost(olds, news) && view.plainShrank(olds, news)) continue;
            }
            String beforeText = i < j ? o.get(i).raw() : "", afterText = k < m ? n.get(k).raw() : "";
            for (int x = i, y = k; x < j || y < m; x++, y++) {                         // show the first paragraph that differs
                if (x < j && y < m && a[x].equals(b[y]) && pa[x].equals(pb[y])) continue;
                beforeText = x < j ? o.get(x).raw() : ""; afterText = y < m ? n.get(y).raw() : "";
                break;
            }
            losses.add(new Loss(story, excerpt(beforeText), excerpt(afterText)));
            if (losses.size() >= max) return;
        }
    }

    /** The words of one story, old and new, in both views. */
    private record View(String[] a, String[] b, String[] pa, String[] pb, int[] ca, int[] cb, boolean storyObjectsKept,
                        boolean checkPlain, String newStory, String oldPlainStory, String newPlainStory) {
        /** Old paragraphs {@code olds} became new paragraphs {@code news}: did words go missing or plain text change? */
        boolean fails(List<Integer> olds, List<Integer> news) {
            return lost(olds, news) || changed(olds, news);
        }

        boolean lost(List<Integer> olds, List<Integer> news) {
            StringBuilder oldText = new StringBuilder(), newText = new StringBuilder();
            int oldObjects = 0, newObjects = 0;
            for (int x : olds) { oldText.append(a[x]); oldObjects += ca[x]; }
            for (int y : news) { newText.append(b[y]); newObjects += cb[y]; }
            boolean objectsKept = oldObjects <= newObjects || storyObjectsKept;
            if (objectsKept && isSubsequence(oldText, newText)) return false;
            boolean moved = objectsKept;                                               // re-ordered (text boxes)?
            for (int x : olds) if (moved) moved = a[x].isEmpty() || newStory.contains(a[x]);
            return !moved;
        }

        boolean changed(List<Integer> olds, List<Integer> news) {
            if (!checkPlain || plain(olds, pa).equals(plain(news, pb))) return false;
            boolean moved = true;
            for (int x : olds) if (moved) moved = pa[x].isEmpty() || newPlainStory.contains(pa[x]);
            for (int y : news) if (moved) moved = pb[y].isEmpty() || oldPlainStory.contains(pb[y]);
            return !moved;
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
        for (Para p : paras) if (!p.all().isEmpty() || !p.base().isEmpty()) out.add(p);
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
