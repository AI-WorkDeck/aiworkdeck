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
import java.text.Normalizer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * dev-board#3197: does every formula written in Word (m:oMath) still read the same after the editor saved the file?
 * The engine turns a formula into its own notation and back, and a word of that notation (sum, abs), an "=" at the
 * start or a bracket without its pair is gone afterwards, with the formula itself still there. {@link DocxTextGuard}
 * counts a formula as one object and does not look inside; formulas made from Equation Editor objects are its matter
 * too, so formulas the saved file has on top of the original's are left alone here.
 */
final class DocxFormulaGuard {
    private DocxFormulaGuard() {}

    private static final int MAX_EXCERPT = 60;
    private static final XMLInputFactory XML = XMLInputFactory.newFactory();
    static {
        XML.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        XML.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
    }

    /** Formulas of {@code original} that {@code saved} has in no place; at most max. Empty when either cannot be read. */
    static List<DocxTextGuard.Loss> compare(Path original, Path saved, int max) {
        Map<String, List<String>> before = read(original);
        if (before.isEmpty()) return List.of();
        Map<String, List<String>> after = read(saved);
        List<DocxTextGuard.Loss> losses = new ArrayList<>();
        before.forEach((story, formulas) -> {
            // By what they read, not by their number: a formula made from an old object may come before them.
            List<String> gone = new ArrayList<>(), left = new ArrayList<>(after.getOrDefault(story, List.of()));
            for (String formula : formulas) if (!left.remove(formula)) gone.add(formula);
            for (String formula : gone) {
                if (losses.size() < max) losses.add(new DocxTextGuard.Loss(story, excerpt(formula), excerpt(nearest(formula, left))));
            }
        });
        return losses;
    }

    /** What became of the formula, for the message: the unmatched one sharing the most characters, or "". */
    private static String nearest(String formula, List<String> left) {
        String best = "";
        long most = 0;
        for (String other : left) {
            long shared = other.chars().filter(c -> formula.indexOf(c) >= 0).count();
            if (shared > most) { most = shared; best = other; }
        }
        left.remove(best);
        return best;
    }

    private static String excerpt(String formula) {
        String shown = formula.replaceAll("[{}]", "").replace('«', '(').replace('»', ')');
        return shown.length() <= MAX_EXCERPT ? shown : shown.substring(0, MAX_EXCERPT) + "…";
    }

    /** story -> its formulas as they read, empty ones left out. No story without formulas. */
    static Map<String, List<String>> read(Path docx) {
        try (ZipFile zip = new ZipFile(docx.toFile())) {
            Map<String, byte[]> parts = new LinkedHashMap<>();
            for (var entries = zip.entries(); entries.hasMoreElements(); ) {
                ZipEntry entry = entries.nextElement();
                if (!entry.getName().matches("word/[^/]+\\.xml")) continue;
                byte[] bytes = bytes(zip, entry.getName());
                if (entry.getName().equals("word/document.xml") || new String(bytes, StandardCharsets.ISO_8859_1).contains("oMath")) parts.put(entry.getName(), bytes);
            }
            byte[] document = parts.remove("word/document.xml");
            if (document == null || parts.isEmpty() && !new String(document, StandardCharsets.ISO_8859_1).contains("oMath")) return Map.of();
            Map<String, List<String>> stories = new LinkedHashMap<>();
            Part body = new Part(document, null);
            add(stories, "body", body.formulas);
            // Only what the body refers to: the engine leaves out headers and notes nobody uses.
            add(stories, "footnotes", part(parts, "footnotes", body.footnotes));
            add(stories, "endnotes", part(parts, "endnotes", body.endnotes));
            add(stories, "comments", part(parts, "comments", body.comments));
            Map<String, String> targets = parts.isEmpty() ? Map.of() : targets(bytes(zip, "word/_rels/document.xml.rels"));
            // Headers and footers are written once or once per section, so each formula counts once.
            for (var section : Map.of("header", body.headers, "footer", body.footers).entrySet()) {
                Set<String> formulas = new TreeSet<>();
                for (String id : section.getValue()) {
                    byte[] xml = parts.get("word/" + targets.get(id));
                    if (xml != null) formulas.addAll(new Part(xml, null).formulas);
                }
                add(stories, section.getKey(), new ArrayList<>(formulas));
            }
            return stories;
        } catch (IOException | XMLStreamException | RuntimeException unreadable) {
            return Map.of();        // DocxTextGuard has the say on files that cannot be read
        }
    }

    private static void add(Map<String, List<String>> stories, String story, List<String> formulas) {
        if (!formulas.isEmpty()) stories.put(story, formulas);
    }

    private static List<String> part(Map<String, byte[]> parts, String name, Set<String> used) throws XMLStreamException {
        byte[] xml = parts.get("word/" + name + ".xml");
        return xml == null ? List.of() : new Part(xml, used).formulas;
    }

    private static byte[] bytes(ZipFile zip, String name) throws IOException {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null) return new byte[0];
        try (InputStream in = zip.getInputStream(entry)) { return in.readAllBytes(); }
    }

    private static Map<String, String> targets(byte[] rels) throws XMLStreamException {
        Map<String, String> targets = new LinkedHashMap<>();
        XMLStreamReader r = XML.createXMLStreamReader(new ByteArrayInputStream(rels));
        while (r.hasNext()) {
            if (r.next() == XMLStreamConstants.START_ELEMENT && r.getLocalName().equals("Relationship")) {
                targets.put(r.getAttributeValue(null, "Id"), String.valueOf(r.getAttributeValue(null, "Target")).replaceFirst("^(/word/|\\./)", ""));
            }
        }
        return targets;
    }

    /** An open element of a formula; the characters are those its properties name. */
    private static final class Node {
        final String name;
        String chr, begin = "(", end = ")", separator = "|", type = "bar", close = "";
        int start = -1, children;

        Node(String name) { this.name = name; }
        boolean script() { return name.equals("sSub") || name.equals("sSup") || name.equals("sSubSup"); }
        /** A fraction without a line comes back as two lines, one over the other. */
        boolean line() { return name.equals("f") && !type.equals("noBar"); }
    }

    /** One XML part: its formulas, and what the body refers to. used: the note ids to read, null = everything. */
    private static final class Part {
        final List<String> formulas = new ArrayList<>();
        final Set<String> footnotes = new HashSet<>(), endnotes = new HashSet<>(), comments = new HashSet<>(),
                headers = new HashSet<>(), footers = new HashSet<>();
        private final StringBuilder out = new StringBuilder();
        private final Deque<Node> open = new ArrayDeque<>();

        Part(byte[] xml, Set<String> used) throws XMLStreamException {
            XMLStreamReader r = XML.createXMLStreamReader(new ByteArrayInputStream(xml));
            int skip = 0;
            while (r.hasNext()) {
                int event = r.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    if (skip > 0) { skip++; continue; }
                    String name = r.getLocalName();
                    // The other version of a drawing, and notes nobody refers to.
                    if (name.equals("Fallback") || used != null && (name.equals("footnote") || name.equals("endnote") || name.equals("comment"))
                            && !used.contains(attribute(r, "id"))) { skip = 1; continue; }
                    if (!String.valueOf(r.getNamespaceURI()).endsWith("/math")) { if (open.isEmpty()) reference(r, name); continue; }
                    if (open.isEmpty() && !name.equals("oMath")) continue;
                    start(r, name);
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    if (skip > 0) { skip--; continue; }
                    if (!open.isEmpty() && String.valueOf(r.getNamespaceURI()).endsWith("/math")) end();
                } else if ((event == XMLStreamConstants.CHARACTERS || event == XMLStreamConstants.CDATA)
                        && skip == 0 && !open.isEmpty() && open.peek().name.equals("t")) out.append(r.getText());
            }
        }

        private void reference(XMLStreamReader r, String name) {
            Set<String> ids = switch (name) {
                case "footnoteReference" -> footnotes;
                case "endnoteReference" -> endnotes;
                case "commentReference" -> comments;
                case "headerReference" -> headers;
                case "footerReference" -> footers;
                default -> null;
            };
            if (ids != null) ids.add(attribute(r, "id"));
        }

        private void start(XMLStreamReader r, String name) {
            Node parent = open.peek(), node = new Node(name);
            open.push(node);
            if (parent == null) return;
            if (parent.name.endsWith("Pr")) {
                Node owner = open.stream().skip(2).findFirst().orElse(node);
                String value = java.util.Objects.requireNonNullElse(attribute(r, "val"), "");
                switch (name) {
                    case "chr" -> owner.chr = value;
                    case "begChr" -> owner.begin = value;
                    case "endChr" -> owner.end = value;
                    case "sepChr" -> owner.separator = value;
                    case "type" -> owner.type = value;
                    default -> { }
                }
                return;
            }
            if (name.endsWith("Pr")) return;
            boolean first = parent.children++ == 0;
            if (parent.name.equals("d")) out.append(first ? parent.begin : parent.separator);
            else if (parent.name.equals("nary") && first) out.append(parent.chr == null ? "∫" : parent.chr);
            else if (parent.line()) { out.append(first ? "«" : "/"); if (!first) node.close = "»"; }
            else if (parent.script() && (name.equals("sub") || name.equals("sup"))) {
                node.start = out.length();
                out.append(name.equals("sub") ? "_{" : "^{");
                node.close = "}";
            }
        }

        private void end() {
            Node node = open.pop();
            if (node.start >= 0 && out.length() == node.start + 2) out.setLength(node.start);     // an empty script
            else out.append(node.close);
            if (node.name.equals("d")) out.append(node.children == 0 ? node.begin + node.end : node.end);
            else if (node.name.equals("groupChr") && node.chr != null) out.append(node.chr);     // an arrow under or over it
            if (!open.isEmpty()) return;
            String formula = plain(out.toString());
            out.setLength(0);
            if (!formula.isEmpty()) formulas.add(formula);
        }
    }

    private static String attribute(XMLStreamReader r, String local) {
        for (int i = 0; i < r.getAttributeCount(); i++) if (r.getAttributeLocalName(i).equals(local)) return r.getAttributeValue(i);
        return null;
    }

    /** Without spaces, and with one character for the ones the engine writes differently (its minus is U+2212). */
    private static String plain(String formula) {
        return Normalizer.normalize(formula, Normalizer.Form.NFKC).replaceAll("[\\s\\p{Z}\\p{Cf}]", "")
                .replace('\u2212', '-').replace('\u3008', '\u27E8').replace('\u3009', '\u27E9').replace('\u2225', '\u2016');
    }
}
