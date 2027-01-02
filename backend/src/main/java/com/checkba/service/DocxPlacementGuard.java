// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * dev-board#2775: ten things the editor's save does to a .docx without a word being lost, so that {@link DocxTextGuard}
 * has nothing to say.
 * <ul><li>A drawing beside a date or plain text content control ends up inside it, or an ordinary control with a
 * drawing in it is written as a plain text one. Such a control may hold text only; Word can refuse to open the file.
 * <li>A plain text control has another control, a field, a link, a note or a formula inside it, or an ordinary one with
 * such a thing in it is written as a plain text one. Word does not open the file.
 * <li>A bookmark is written with one end inside a plain text, date, drop-down or combo box control and the other end
 * outside it. Word does not open the file.
 * <li>The mark of a comment (w:commentReference) is written without its comment. Word does not open the file.
 * <li>A chart (one without data) is written without its type and axes. Word does not open the file.
 * <li>A framed paragraph (w:framePr) above a table is written into the first cell of it, frame and all. Word then takes
 * the whole table for one frame that cannot break across pages, and what is past the end of the page is not seen.
 * <li>A paragraph is written with two frames (w:framePr), and Word shows less of it.
 * <li>White WordArt without an outline (v:textpath) is written without the gradient or shadow that made it visible.
 * <li>The mail merge settings (w:mailMerge: kind of document, data source, query) are gone.
 * <li>A date control has words where its date belongs (w:fullDate); Word does not open the file. The editor puts that
 * right itself (docxDateControls.js), so this is for a save it could not put right.</ul>
 * The losses carry no excerpt; the editor names them by their kind.
 */
final class DocxPlacementGuard {
    private DocxPlacementGuard() {}

    private static final Pattern STORIES = Pattern.compile("word/(document|header|footer|footnotes|endnotes)\\d*\\.xml");
    private static final Pattern MAIL_MERGE = Pattern.compile("<(?:\\w+:)?mailMerge[\\s/>]");
    private static final Pattern FULL_DATE = Pattern.compile("<(?:\\w+:)?date\\s(?:[^>\"']|\"[^\"]*\"|'[^']*')*?\\bfullDate\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')");
    private static final Pattern STANDARD_DATE = Pattern.compile("(?!0000)(\\d{4}-\\d\\d-\\d\\d)T(?:(?:[01]\\d|2[0-3]):[0-5]\\d:[0-5]\\d(?:\\.\\d+)?|24:00:00(?:\\.0+)?)(?:Z|[+-](?:0\\d|1[0-4]):[0-5]\\d)?");
    /** The kinds of control that hold words only. */
    private static final Set<String> WORDS = Set.of("text", "date", "dropDownList", "comboBox");
    private static final Pattern OF_WORDS = Pattern.compile("<(?:\\w+:)?(?:" + String.join("|", WORDS) + ")[\\s/>]");
    private static final Pattern COMMENT_MARK = Pattern.compile("<(?:\\w+:)?commentReference\\s[^>]*?\\bid\\s*=\\s*[\"']([^\"']+)"), COMMENT = Pattern.compile("<(?:\\w+:)?comment\\s[^>]*?\\bid\\s*=\\s*[\"']([^\"']+)");
    private static final Pattern FRAMES = Pattern.compile("<(/?)(?:\\w+:)?(tbl|p|pPr|framePr|pPrChange)(?=[\\s/>])");
    private static final Pattern CHART = Pattern.compile("<(?:\\w+:)?chart\\s[^>]*?\\w+:id\\s*=\\s*[\"']([^\"']+)");
    private static final Pattern CHART_TYPE = Pattern.compile("<(?:\\w+:)?\\w+Chart[\\s/>]");
    private static final Pattern RELATIONSHIP = Pattern.compile("<(?:\\w+:)?Relationship\\s[^>]*>");
    private static final Pattern ID = Pattern.compile("\\sId\\s*=\\s*[\"']([^\"']+)"), TARGET = Pattern.compile("\\sTarget\\s*=\\s*[\"']([^\"']+)");
    private static final Set<String> GRAPHICS = Set.of("drawing", "pict", "object", "AlternateContent");
    /** What a plain text control may not hold, besides graphics and controls. */
    private static final Set<String> FOREIGN = Set.of("fldChar", "fldSimple", "hyperlink", "footnoteReference", "endnoteReference", "oMath");
    private static final String VML = "urn:schemas-microsoft-com:vml";
    /** What a v:shape can be filled with besides one colour. */
    private static final Pattern PAINTED = Pattern.compile("gradient\\w*|pattern|tile|frame"), WHITE = Pattern.compile("(?i)(?:white|#fff|#ffffff)?(?:\\s*\\[.*)?");
    private static final XMLInputFactory XML = XMLInputFactory.newFactory();
    static {
        XML.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        XML.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
    }

    /** Empty when either file cannot be read: {@link DocxTextGuard} has the say on those. */
    static List<DocxTextGuard.Loss> compare(Path original, Path saved) {
        List<DocxTextGuard.Loss> losses = new ArrayList<>();
        try (ZipFile before = new ZipFile(original.toFile()); ZipFile after = new ZipFile(saved.toFile())) {
            Found is = scan(after);
            if (!is.controls.isEmpty() || !is.comments.isEmpty() || !is.dates.isEmpty() || !is.frames.isEmpty() || !is.unseen.isEmpty() || is.charts.values().stream().anyMatch(c -> c.contains(false))) {
                Found was = scan(before);
                report(losses, is.controls, was.controls, "control");
                report(losses, is.dates, was.dates, "date");
                is.comments.forEach((story, marks) -> {     // the ids change with every save
                    if (marks.size() > was.comments.getOrDefault(story, Set.of()).size()) losses.add(new DocxTextGuard.Loss(story, "", "", "commentRef"));
                });
                is.frames.forEach((story, now) -> {
                    Frames had = was.frames.getOrDefault(story, new Frames(0, 0));
                    if (now.inTables > had.inTables || now.twice > had.twice) losses.add(new DocxTextGuard.Loss(story, "", "", "frame"));
                });
                is.unseen.forEach((story, now) -> {
                    Map<String, Integer> helped = was.helped.getOrDefault(story, Map.of()), had = was.unseen.getOrDefault(story, Map.of());
                    if (now.keySet().stream().anyMatch(words -> helped.containsKey(words) && now.get(words) > had.getOrDefault(words, 0))) losses.add(new DocxTextGuard.Loss(story, "", "", "wordArt"));
                });
                is.charts.forEach((story, charts) -> {
                    if (emptied(was.charts.getOrDefault(story, List.of()), charts)) losses.add(new DocxTextGuard.Loss(story, "", "", "chart"));
                });
            }
            if (mailMerge(before) && !mailMerge(after)) losses.add(new DocxTextGuard.Loss("settings", "", "", "mailMerge"));
        } catch (IOException | XMLStreamException | RuntimeException unreadable) {
            return List.of();
        }
        return losses;
    }

    private static boolean mailMerge(ZipFile docx) throws IOException {
        return MAIL_MERGE.matcher(text(docx, docx.getEntry("word/settings.xml"))).find();
    }

    /** One loss for each story that has something here it did not have before. */
    private static void report(List<DocxTextGuard.Loss> losses, Map<String, Set<String>> is, Map<String, Set<String>> was, String kind) {
        is.forEach((story, found) -> {
            if (!was.getOrDefault(story, Set.of()).containsAll(found)) losses.add(new DocxTextGuard.Loss(story, "", "", kind));
        });
    }

    /** By place while there are as many as before; otherwise only when no chart was empty before. */
    private static boolean emptied(List<Boolean> was, List<Boolean> is) {
        if (was.size() != is.size()) return is.contains(false) && !was.contains(false);
        for (int i = 0; i < is.size(); i++) if (was.get(i) && !is.get(i)) return true;
        return false;
    }

    /**
     * All by story. controls: the ids of the date and plain text controls that have a graphic in them ("" without an id;
     * the engine keeps the ids), those of the plain text controls that have a control or anything else in FOREIGN in
     * them, and the names of the bookmarks with one end in a control of WORDS. comments: the ids of the marks without a
     * comment. dates: what date controls hold that is no standard date and time. frames: see Frames; the most in one
     * part, as one header may be written once for each section. charts: for each one, in order, whether it has a type.
     * unseen, helped: white WordArt without an outline, by its words, that has nothing to be seen by, and that has a
     * gradient or a shadow; how many, the most in one part.
     */
    private record Found(Map<String, Set<String>> controls, Map<String, Set<String>> comments, Map<String, Set<String>> dates, Map<String, Frames> frames, Map<String, List<Boolean>> charts,
                         Map<String, Map<String, Integer>> unseen, Map<String, Map<String, Integer>> helped) {}

    /** How many tables begin with a framed paragraph (one further down the cell does not count), and how many paragraphs have more than one frame. */
    private record Frames(int inTables, int twice) {}

    private static Found scan(ZipFile docx) throws IOException, XMLStreamException {
        Found found = new Found(new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>());
        for (var entries = docx.entries(); entries.hasMoreElements(); ) {
            ZipEntry entry = entries.nextElement();
            var part = STORIES.matcher(entry.getName());
            if (!part.matches()) continue;
            String xml = text(docx, entry), story = part.group(1).equals("document") ? "body" : part.group(1);
            if (xml.contains("/chart")) {
                List<Boolean> charts = charts(docx, entry.getName(), xml);
                if (!charts.isEmpty()) found.charts.computeIfAbsent(story, s -> new ArrayList<>()).addAll(charts);
            }
            if (xml.contains("framePr")) {
                Frames frames = frames(xml);
                if (frames.inTables + frames.twice > 0) found.frames.merge(story, frames, (a, b) -> new Frames(Math.max(a.inTables, b.inTables), Math.max(a.twice, b.twice)));
            }
            if (xml.contains("textpath")) wordArt(xml.getBytes(StandardCharsets.ISO_8859_1), story, found);
            if (xml.contains("commentReference")) {
                Set<String> comments = new LinkedHashSet<>();
                for (var one = COMMENT.matcher(text(docx, docx.getEntry("word/comments.xml"))); one.find(); ) comments.add(one.group(1));
                for (var mark = COMMENT_MARK.matcher(xml); mark.find(); ) if (!comments.contains(mark.group(1))) add(found.comments, story, mark.group(1));
            }
            if (!xml.contains("sdtPr")) continue;     // most files: not parsed a second time
            if (OF_WORDS.matcher(xml).find()) read(xml.getBytes(StandardCharsets.ISO_8859_1), story, found);
            if (xml.contains("fullDate")) for (var date = FULL_DATE.matcher(xml); date.find(); ) {
                String value = date.group(1) != null ? date.group(1) : date.group(2);
                if (!standardDate(value)) add(found.dates, story, value);
            }
        }
        return found;
    }

    private static Frames frames(String xml) {
        int inTables = 0, twice = 0, here = 0;
        int first = 0;               // 2: a table has begun, 1: in its first paragraph
        boolean former = false;      // in what a tracked change replaced
        for (var tag = FRAMES.matcher(xml); tag.find(); ) {
            boolean close = !tag.group(1).isEmpty();
            switch (tag.group(2)) {
                case "tbl" -> first = close ? 0 : 2;
                case "p" -> { if (!close) first = first == 2 ? 1 : 0; }
                case "pPrChange" -> former = !close;
                case "pPr" -> { if (!former) here = 0; }
                default -> {
                    if (close || former) continue;
                    here++;
                    if (here == 2) twice++;
                    if (here == 1 && first == 1) inTables++;
                }
            }
        }
        return new Frames(inTables, twice);
    }

    /** For each chart in a part, in order: whether its own part has a chart type. */
    private static List<Boolean> charts(ZipFile docx, String part, String xml) throws IOException {
        List<Boolean> found = new ArrayList<>();
        Map<String, String> targets = new LinkedHashMap<>();
        for (var chart = CHART.matcher(xml); chart.find(); ) {
            if (targets.isEmpty()) for (var one = RELATIONSHIP.matcher(text(docx, docx.getEntry("word/_rels/" + part.substring(5) + ".rels"))); one.find(); ) {
                var id = ID.matcher(one.group());
                var target = TARGET.matcher(one.group());
                if (id.find() && target.find()) targets.put(id.group(1), target.group(1));
            }
            String target = targets.getOrDefault(chart.group(1), "");
            found.add(CHART_TYPE.matcher(text(docx, docx.getEntry(target.startsWith("/") ? target.substring(1) : "word/" + target))).find());
        }
        return found;
    }

    /** The same rule as isStandardDate in docxDateControls.js. */
    private static boolean standardDate(String value) {
        var parts = STANDARD_DATE.matcher(value);
        if (!parts.matches()) return false;
        try { return java.time.LocalDate.parse(parts.group(1)) != null; } catch (java.time.DateTimeException noSuchDay) { return false; }
    }

    /** The bytes of a part, one character each. */
    private static String text(ZipFile docx, ZipEntry entry) throws IOException {
        if (entry == null) return "";
        try (InputStream in = docx.getInputStream(entry)) { return new String(in.readAllBytes(), StandardCharsets.ISO_8859_1); }
    }

    /** A v:shape as it is read. Without a word about it, one is white and has an outline. */
    private static final class Shape {
        String words = "", colour, fill = "";
        boolean filled, outline, shadow;
    }

    private static void wordArt(byte[] xml, String story, Found found) throws XMLStreamException {
        Map<String, Integer> unseen = new LinkedHashMap<>(), helped = new LinkedHashMap<>();
        Deque<Shape> open = new ArrayDeque<>();
        for (XMLStreamReader r = XML.createXMLStreamReader(new ByteArrayInputStream(xml)); r.hasNext(); ) {
            int event = r.next();
            if (event != XMLStreamConstants.START_ELEMENT && event != XMLStreamConstants.END_ELEMENT || !VML.equals(r.getNamespaceURI())) continue;
            String name = r.getLocalName();
            if (event == XMLStreamConstants.END_ELEMENT) {
                if (!name.equals("shape")) continue;
                Shape shape = open.pop();
                if (shape.words.isEmpty() || shape.outline || shape.filled && !WHITE.matcher(shape.colour).matches()) continue;
                (shape.shadow || shape.filled && PAINTED.matcher(shape.fill).matches() ? helped : unseen).merge(shape.words, 1, Integer::sum);
            } else if (name.equals("shape")) {
                Shape shape = new Shape();
                shape.colour = attribute(r, "fillcolor").trim();
                shape.filled = on(r, "filled", true);
                shape.outline = on(r, "stroked", true);
                open.push(shape);
            } else if (!open.isEmpty()) switch (name) {
                case "textpath" -> open.peek().words = attribute(r, "string").replaceAll("\\s+", "");     // line ends are written differently
                case "fill" -> {
                    open.peek().fill = attribute(r, "type");
                    open.peek().filled = on(r, "on", open.peek().filled);
                    if (!attribute(r, "color").isBlank()) open.peek().colour = attribute(r, "color").trim();
                }
                case "stroke" -> open.peek().outline = on(r, "on", open.peek().outline);
                case "shadow" -> open.peek().shadow = on(r, "on", false);
                default -> {}
            }
        }
        unseen.forEach((words, n) -> found.unseen.computeIfAbsent(story, s -> new LinkedHashMap<>()).merge(words, n, Math::max));
        helped.forEach((words, n) -> found.helped.computeIfAbsent(story, s -> new LinkedHashMap<>()).merge(words, n, Math::max));
    }

    private static boolean on(XMLStreamReader r, String name, boolean otherwise) {
        String value = attribute(r, name);
        return value.isEmpty() ? otherwise : value.startsWith("t") || value.equals("1");
    }

    private static final class Control {
        String id = "";
        boolean words, textOnly, plain;     // of WORDS; a date or plain text one; a plain text one
    }

    /** A bookmark's start: its name and the controls it is in. */
    private record Mark(String name, List<Control> in) {}

    private static void read(byte[] xml, String story, Found found) throws XMLStreamException {
        Deque<Control> open = new ArrayDeque<>();
        XMLStreamReader r = XML.createXMLStreamReader(new ByteArrayInputStream(xml));
        Map<String, Mark> marks = new LinkedHashMap<>();
        int depth = 0, properties = 0;
        while (r.hasNext()) {
            int event = r.next();
            if (event == XMLStreamConstants.END_ELEMENT) {
                if (depth == properties) properties = 0;
                if (r.getLocalName().equals("sdt")) open.pop();
                depth--;
            } else if (event == XMLStreamConstants.START_ELEMENT) {
                depth++;
                String name = r.getLocalName();
                if (name.equals("sdt")) {
                    for (Control control : open) if (control.plain) add(found.controls, story, control.id);
                    open.push(new Control());
                }
                else if (name.equals("bookmarkStart")) marks.put(attribute(r, "id"), new Mark(attribute(r, "name"), List.copyOf(open)));
                else if (name.equals("bookmarkEnd")) {
                    Mark start = marks.remove(attribute(r, "id"));
                    if (start == null) continue;
                    if (open.stream().anyMatch(c -> c.words && !start.in.contains(c)) || start.in.stream().anyMatch(c -> c.words && !open.contains(c))) add(found.controls, story, "bookmark " + start.name);
                }
                else if (open.isEmpty()) continue;
                else if (name.equals("sdtPr")) properties = depth;
                else if (properties > 0) {
                    if (depth != properties + 1) continue;
                    if (name.equals("text")) open.peek().plain = true;
                    if (WORDS.contains(name)) open.peek().words = true;
                    if (name.equals("date") || name.equals("text")) open.peek().textOnly = true;
                    else if (name.equals("id")) open.peek().id = attribute(r, "val");
                } else if (GRAPHICS.contains(name)) {
                    for (Control control : open) if (control.textOnly) add(found.controls, story, "graphic " + control.id);
                } else if (FOREIGN.contains(name)) {
                    for (Control control : open) if (control.plain) add(found.controls, story, control.id);
                }
            }
        }
    }

    private static void add(Map<String, Set<String>> found, String story, String what) {
        found.computeIfAbsent(story, s -> new LinkedHashSet<>()).add(what);
    }

    private static String attribute(XMLStreamReader r, String name) {
        for (int i = 0; i < r.getAttributeCount(); i++) if (r.getAttributeLocalName(i).equals(name)) return r.getAttributeValue(i);
        return "";
    }
}
