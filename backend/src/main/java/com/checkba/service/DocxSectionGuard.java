// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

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
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Whether the sections of a Word file survive the editor: how many there are, where each starts, its paper, margins and
 * columns, its borders and the rest of its page setup, which header and footer its pages show, a first page and even
 * pages of their own, and its page numbers; and the column and page breaks of the text. {@link DocxTextGuard} reads the words
 * only and says nothing of these.
 *
 * <p>Compared by what a page shows, not by how the file says it: the editor writes headers out for every section, the
 * default paper and format too, and rounds paper to a quarter of a millimetre. One difference is let through on purpose:
 * a section that started on an odd or even page and now starts on the next one (a known limit, listed in the docs).
 */
final class DocxSectionGuard {
    private DocxSectionGuard() {}

    /** The kind of loss reported; the editor has no name of its own for it and shows its general notice. */
    static final String KIND = "section";
    private static final long MAX_FILE_BYTES = 200L * 1024 * 1024;
    /** Twentieths of a point; the editor snaps to its own list of papers. */
    private static final int PAPER_TOLERANCE = 30;
    private static final String WORD = "http://schemas.openxmlformats.org/wordprocessingml/2006/main", STRICT = "http://purl.oclc.org/ooxml/wordprocessingml/main";
    private static final String[] EDGES = {"header default", "header first", "header even", "footer default", "footer first", "footer even"};
    private static final String[] SIDES = {"top", "right", "bottom", "left", "header", "footer", "gutter"};
    private static final XMLInputFactory XML = XMLInputFactory.newFactory();
    static {
        XML.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        XML.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        XML.setProperty(XMLInputFactory.IS_COALESCING, true);
    }

    /**
     * {@code shown}: what the header and footer say on this section's first page, its even pages and the rest.
     * {@code margins}: those the file gives. {@code setup}: what else is set and not the usual, by name.
     */
    record Section(String type, int width, int height, int columns, Map<String, Integer> margins, Map<String, String> setup, String start, String format, String chapter, Map<String, String> shown) {}

    record Sections(List<Section> list, int columnBreaks, int pageBreaks, int deletedPageBreaks) {}

    /** Null when the file is not a readable .docx; the words check reports a broken one. */
    static Sections read(Path docx) {
        try {
            if (docx == null || !Files.isRegularFile(docx) || Files.size(docx) > MAX_FILE_BYTES) return null;
            try (ZipFile zip = new ZipFile(docx.toFile())) {
                if (zip.getEntry("word/document.xml") == null) return null;
                int[] breaks = {0, 0, 0};   // of columns, of pages, of pages deleted by a tracked change
                List<Raw> raw = sections(zip, breaks);
                if (raw == null) return null;
                boolean evenAndOdd = setting(zip, "evenAndOddHeaders"), mirrored = setting(zip, "mirrorMargins");
                Map<String, String> parts = parts(zip), said = new HashMap<>(), current = new HashMap<>();
                List<Section> list = new ArrayList<>();
                for (Raw one : raw) {
                    for (Map.Entry<String, String> ref : one.refs.entrySet()) {
                        String part = parts.get(ref.getValue());
                        String says = said.get(part == null ? "" : part);
                        if (says == null) said.put(part == null ? "" : part, says = part == null || zip.getEntry(part) == null ? "" : says(zip, part));
                        current.put(ref.getKey(), says);
                    }
                    Map<String, String> shown = new TreeMap<>();
                    for (String edge : EDGES) {
                        boolean own = edge.endsWith("first") ? one.firstPage : !edge.endsWith("even") || evenAndOdd;
                        shown.put(edge, current.getOrDefault(own ? edge : edge.substring(0, 7) + "default", ""));
                    }
                    if (one.pageBreak) one.setup.put(ENDING_BREAK, "on");
                    if (mirrored) one.setup.put("mirrored margins", "on");
                    list.add(new Section(one.type, one.width, one.height, one.columns(), one.margins, one.setup, one.start, one.format, one.chapter, shown));
                }
                return new Sections(list, breaks[0], breaks[1], breaks[2]);
            }
        } catch (IOException | XMLStreamException | RuntimeException unreadable) {
            return null;
        }
    }

    /** What the editor's save changed about the sections, one line each; empty when nothing did or a file cannot be read. */
    static List<String> changes(Path original, Path saved) {
        Sections before = read(original);
        return before == null ? List.of() : changes(before, read(saved));
    }

    static List<String> changes(Sections before, Sections after) {
        if (before == null || after == null) return List.of();
        List<Section> old = before.list(), now = after.list();
        if (old.size() != now.size()) return List.of("sections: " + old.size() + " -> " + now.size());
        List<String> found = new ArrayList<>();
        Map<String, String> became = new HashMap<>();
        java.util.Set<String> originals = new java.util.HashSet<>();
        for (Section section : old) originals.addAll(section.shown().values());
        for (int i = 0; i < old.size(); i++) {
            Section was = old.get(i), is = now.get(i);
            String at = "section " + (i + 1) + " ";
            // Where the first section starts says nothing: the document does.
            if (i > 0 && !was.type().equals(is.type()) && !(is.type().equals("nextPage") && (was.type().equals("oddPage") || was.type().equals("evenPage")))) {
                found.add(at + "starts: " + was.type() + " -> " + is.type());
            }
            if (was.width() > 0 && is.width() > 0 && Math.max(Math.abs(was.width() - is.width()), Math.abs(was.height() - is.height())) > PAPER_TOLERANCE) {
                found.add(at + "paper: " + was.width() + "x" + was.height() + " -> " + is.width() + "x" + is.height());
            }
            if (was.columns() != is.columns()) found.add(at + "columns: " + was.columns() + " -> " + is.columns());
            for (Map.Entry<String, Integer> margin : was.margins().entrySet()) {
                String side = margin.getKey();
                Integer set = is.margins().get(side);
                // How far a header is from the edge matters where there is one: the editor writes 0 without.
                if (set == null || (side.equals("header") || side.equals("footer")) && !shows(was, side)) continue;
                if (Math.abs(margin.getValue() - set) > PAPER_TOLERANCE) found.add(at + "margin " + side + ": " + margin.getValue() + " -> " + set);
            }
            java.util.Set<String> names = new java.util.TreeSet<>(was.setup().keySet());
            names.addAll(is.setup().keySet());
            for (String name : names) {
                String had = was.setup().get(name), has = is.setup().get(name);
                // The editor writes some a file does not have: none is lost by that.
                if (!Objects.equals(had, has) && !(had == null && name.equals(ENDING_BREAK))) found.add(at + name + ": " + had + " -> " + has);
            }
            // The first section counts from 1 whether it says so or not.
            if (!Objects.equals(was.start(), is.start()) && !(i == 0 && "1".equals(was.start() == null ? is.start() : was.start()) && (was.start() == null || is.start() == null))) found.add(at + "page number start: " + was.start() + " -> " + is.start());
            if (!was.format().equals(is.format()) || !was.chapter().equals(is.chapter())) {
                found.add(at + "page number format: " + was.format() + was.chapter() + " -> " + is.format() + is.chapter());
            }
            for (Map.Entry<String, String> edge : was.shown().entrySet()) {
                // A first or even page of its own that is switched on or off is told by what those pages then show.
                if (!sameEdge(edge.getValue(), is.shown().get(edge.getKey()), became, originals)) found.add(at + edge.getKey());
            }
        }
        if (before.columnBreaks() != after.columnBreaks()) found.add("column breaks: " + before.columnBreaks() + " -> " + after.columnBreaks());
        // The editor may write one it makes of a section or a style; only fewer are a loss.
        if (before.pageBreaks() > after.pageBreaks()) found.add("page breaks: " + before.pageBreaks() + " -> " + after.pageBreaks());
        // The editor writes one a tracked change deleted as if it had not been.
        if (before.deletedPageBreaks() > after.deletedPageBreaks()) found.add("deleted page breaks: " + before.deletedPageBreaks() + " -> " + after.deletedPageBreaks());
        return found;
    }

    private static boolean shows(Section section, String edge) {
        return section.shown().entrySet().stream().anyMatch(one -> one.getKey().startsWith(edge) && !one.getValue().isEmpty());
    }

    /**
     * Whether a section still shows the header it had. The editor may word one slightly differently, so what counts is
     * that every section that showed it shows the same thing, and that this is not another header of the file, or none.
     * Words lost inside a header are for {@link DocxTextGuard}.
     */
    private static boolean sameEdge(String was, String is, Map<String, String> became, java.util.Set<String> originals) {
        if (was.isEmpty() || is.isEmpty()) return was.equals(is);
        if (!was.equals(is) && originals.contains(is)) return false;
        String earlier = became.putIfAbsent(was, is);
        return earlier == null || earlier.equals(is);
    }

    // ---- reading ----

    private static final String ENDING_BREAK = "page break at its end";
    private static final java.util.Set<String> ENDINGS = java.util.Set.of("t", "tab", "br", "sym", "drawing", "pict", "object");

    private static final class Raw {
        String type = "nextPage", start, format = "decimal", chapter = "";
        int width = 12240, height = 15840;
        int number = 1, listed;   // of columns
        boolean firstPage, unequal, pageBreak;
        final Map<String, String> refs = new TreeMap<>(), setup = new TreeMap<>();
        final Map<String, Integer> margins = new TreeMap<>();

        void set(String name, String value, String usual) { if (value != null && !value.equals(usual)) setup.put(name, value); }

        /** Columns of different widths are the ones listed, whatever number is given. */
        int columns() { return Math.max(1, unequal && listed > 0 ? listed : number); }
    }

    private static final java.util.Set<String> DELETED = java.util.Set.of("del", "moveFrom");

    private static List<Raw> sections(ZipFile zip, int[] breaks) throws IOException, XMLStreamException {
        List<Raw> found = new ArrayList<>();
        try (InputStream in = zip.getInputStream(zip.getEntry("word/document.xml"))) {
            XMLStreamReader r = XML.createXMLStreamReader(in);
            Raw open = null;
            int paragraphs = 0, deleted = 0;
            boolean borders = false, unsaid = true;   // text no section properties have followed yet
            while (r.hasNext()) {
                int event = r.next();
                if (event == XMLStreamConstants.END_ELEMENT && open != null && r.getLocalName().equals("sectPr")) { open = null; unsaid = false; }
                if (event == XMLStreamConstants.END_ELEMENT && r.getLocalName().equals("p") && word(r)) paragraphs--;
                if (event == XMLStreamConstants.END_ELEMENT && r.getLocalName().equals("pgBorders")) borders = false;
                if (event == XMLStreamConstants.END_ELEMENT && DELETED.contains(r.getLocalName()) && word(r)) deleted--;
                if (event != XMLStreamConstants.START_ELEMENT) continue;
                String name = r.getLocalName();
                if (name.equals("p") && word(r) && paragraphs++ == 0) unsaid = true;
                if (DELETED.contains(name) && word(r)) deleted++;
                // Text brought in from another file comes with that file's sections.
                if (name.equals("altChunk")) return null;
                // Former properties a tracked change keeps, and the second copy of a drawing.
                if (name.equals("sectPrChange") || name.equals("pPrChange") || name.equals("Fallback")) { skip(r); continue; }
                if (name.equals("sectPr") && word(r)) { found.add(open = new Raw()); continue; }
                if (name.equals("br") && "column".equals(attr(r, "type"))) breaks[0]++;
                // The editor writes a break at the start of a paragraph for a paragraph set to start on a new page.
                if (word(r) && (name.equals("br") ? "page".equals(attr(r, "type")) : name.equals("pageBreakBefore") && on(attr(r, "val")))) breaks[deleted > 0 ? 2 : 1]++;
                // A page break at the very end of a section, behind its properties: a section that runs on starts on a new page by it.
                if (open == null && !unsaid && paragraphs == 1 && ENDINGS.contains(name) && word(r)) {
                    found.get(found.size() - 1).pageBreak = name.equals("br") && "page".equals(attr(r, "type"));
                }
                if (open == null) continue;
                if (borders && !name.equals("sectPr")) {
                    String line = or(attr(r, "val"), "nil");
                    if (!line.equals("nil") && !line.equals("none")) open.set(name + " border", line, null);
                    continue;
                }
                switch (name) {
                    case "headerReference", "footerReference" -> open.refs.put(name.substring(0, 6) + " " + or(attr(r, "type"), "default"), or(attr(r, "id"), ""));
                    case "type" -> open.type = or(attr(r, "val"), "nextPage");
                    case "pgSz" -> { open.width = twips(attr(r, "w"), open.width); open.height = twips(attr(r, "h"), open.height); }
                    case "cols" -> { open.number = twips(attr(r, "num"), 1); open.unequal = attr(r, "equalWidth") != null && !on(attr(r, "equalWidth")); }
                    case "col" -> open.listed++;
                    case "pgMar" -> {
                        for (String side : SIDES) {
                            Integer margin = signed(attr(r, side));
                            if (margin != null) open.margins.put(side, margin);
                        }
                    }
                    case "pgBorders" -> borders = true;
                    case "textDirection" -> open.set("text direction", attr(r, "val"), "lrTb");
                    case "vAlign" -> open.set("vertical alignment", attr(r, "val"), "top");
                    case "docGrid" -> open.set("grid", attr(r, "type"), "default");
                    case "lnNumType" -> open.set("line numbers", attr(r, "countBy"), "0");
                    case "bidi" -> open.set("right to left", on(attr(r, "val")) ? "on" : null, null);
                    case "rtlGutter" -> open.set("gutter on the right", on(attr(r, "val")) ? "on" : null, null);
                    case "titlePg" -> open.firstPage = on(attr(r, "val"));
                    case "pgNumType" -> {
                        open.start = attr(r, "start");
                        open.format = or(attr(r, "fmt"), "decimal");
                        String style = attr(r, "chapStyle");
                        open.chapter = style == null ? "" : " by heading " + style + " " + or(attr(r, "chapSep"), "hyphen");
                    }
                    default -> { }
                }
            }
            // The last section need not be written down, nor its paper: the editor writes both.
            if (unsaid) { found.add(open = new Raw()); open.width = open.height = 0; }
        }
        return found;
    }

    /** The words, fields and pictures of a header or footer, without the results of its fields. */
    private static String says(ZipFile zip, String part) throws IOException, XMLStreamException {
        StringBuilder out = new StringBuilder();
        try (InputStream in = zip.getInputStream(zip.getEntry(part))) {
            XMLStreamReader r = XML.createXMLStreamReader(in);
            Deque<StringBuilder> codes = new ArrayDeque<>();   // of the open fields; RESULT once the code is over
            int results = 0, simple = 0;
            boolean text = false, code = false;
            while (r.hasNext()) {
                int event = r.next();
                if (event == XMLStreamConstants.CHARACTERS) {
                    if (code && !codes.isEmpty()) codes.peek().append(r.getText());
                    else if (text && results == 0 && simple == 0) out.append(r.getText());
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    switch (r.getLocalName()) {
                        case "t" -> text = false;
                        case "instrText" -> code = false;
                        case "fldSimple" -> simple--;
                        case "p" -> out.append(' ');
                        default -> { }
                    }
                } else if (event == XMLStreamConstants.START_ELEMENT) {
                    switch (r.getLocalName()) {
                        case "Fallback", "del", "moveFrom", "pPr", "rPr" -> skip(r);
                        case "t" -> text = word(r);
                        case "instrText" -> code = true;
                        case "tab", "br", "ptab" -> { if (results == 0 && simple == 0) out.append(' '); }
                        // WPS gives every text box an imagedata that names no picture.
                        case "blip", "imagedata" -> { if (results == 0 && simple == 0 && pictured(r)) out.append("[picture]"); }
                        case "fldSimple" -> { if (simple++ == 0 && results == 0) out.append(field(attr(r, "instr"))); }
                        case "fldChar" -> {
                            String type = attr(r, "fldCharType");
                            if ("begin".equals(type)) codes.push(new StringBuilder());
                            else if (codes.isEmpty()) break;
                            else if ("separate".equals(type)) {
                                if (results++ == 0 && simple == 0) out.append(field(codes.peek()));
                                codes.peek().setLength(0);
                                codes.peek().append(RESULT);
                            } else if ("end".equals(type)) {
                                StringBuilder ended = codes.pop();
                                if (ended.indexOf(RESULT) == 0) results--;
                                else if (results == 0 && simple == 0) out.append(field(ended));
                            }
                        }
                        default -> { }
                    }
                }
            }
        }
        return out.toString().replaceAll("[\\s\\p{Cf}]+", " ").trim();
    }
    private static final String RESULT = "\uE000";

    /** A field by its name alone: the editor words switches its own way. */
    private static String field(CharSequence code) {
        return "{" + (code == null ? "" : code.toString().trim().split("[\\s\\\\]", 2)[0].toUpperCase(java.util.Locale.ROOT)) + "}";
    }

    private static boolean setting(ZipFile zip, String name) throws IOException, XMLStreamException {
        ZipEntry settings = zip.getEntry("word/settings.xml");
        if (settings == null) return false;
        try (InputStream in = zip.getInputStream(settings)) {
            XMLStreamReader r = XML.createXMLStreamReader(in);
            while (r.hasNext()) if (r.next() == XMLStreamConstants.START_ELEMENT && r.getLocalName().equals(name)) return on(attr(r, "val"));
        }
        return false;
    }

    /** Relationship id -> part of the document. */
    private static Map<String, String> parts(ZipFile zip) throws IOException, XMLStreamException {
        Map<String, String> parts = new HashMap<>();
        ZipEntry rels = zip.getEntry("word/_rels/document.xml.rels");
        if (rels == null) return parts;
        try (InputStream in = zip.getInputStream(rels)) {
            XMLStreamReader r = XML.createXMLStreamReader(in);
            while (r.hasNext()) {
                if (r.next() != XMLStreamConstants.START_ELEMENT || !r.getLocalName().equals("Relationship") || "External".equals(attr(r, "TargetMode"))) continue;
                String id = attr(r, "Id"), target = attr(r, "Target");
                if (id != null && target != null) parts.put(id, Path.of(target.startsWith("/") ? target.substring(1) : "word/" + target).normalize().toString().replace('\\', '/'));
            }
        }
        return parts;
    }

    /** From the start of an element to its end. */
    private static void skip(XMLStreamReader r) throws XMLStreamException {
        for (int depth = 1; depth > 0;) {
            int event = r.next();
            if (event == XMLStreamConstants.START_ELEMENT) depth++;
            else if (event == XMLStreamConstants.END_ELEMENT) depth--;
        }
    }

    private static boolean word(XMLStreamReader r) { return WORD.equals(r.getNamespaceURI()) || STRICT.equals(r.getNamespaceURI()); }

    private static String attr(XMLStreamReader r, String local) {
        for (int i = 0; i < r.getAttributeCount(); i++) if (r.getAttributeLocalName(i).equals(local)) return r.getAttributeValue(i);
        return null;
    }

    private static boolean pictured(XMLStreamReader r) {
        for (String local : List.of("embed", "link", "id", "relid", "href")) if (!or(attr(r, local), "").isEmpty()) return true;
        return false;
    }

    private static String or(String value, String other) { return value == null ? other : value; }

    private static boolean on(String value) { return !("0".equals(value) || "false".equals(value) || "off".equals(value)); }

    private static final java.util.regex.Pattern MEASURE = java.util.regex.Pattern.compile("(\\d+(?:\\.\\d+)?)(mm|cm|in|pt|pc|pi)?");
    /** Above and below, a minus says that a header may run into the text. */
    private static Integer signed(String value) {
        if (value == null) return null;
        boolean minus = value.trim().startsWith("-");
        int size = twips(minus ? value.trim().substring(1) : value, -1);
        return size < 0 ? null : minus ? -size : size;
    }
    private static int twips(String value, int other) {
        var m = MEASURE.matcher(value == null ? "" : value.trim());
        if (!m.matches()) return other;
        double unit = m.group(2) == null ? 1 : switch (m.group(2)) { case "mm" -> 1440 / 25.4; case "cm" -> 1440 / 2.54; case "in" -> 1440; case "pt" -> 20; default -> 240; };
        return (int) Math.round(Double.parseDouble(m.group(1)) * unit);
    }
}
