// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.sensitive;

import com.checkba.service.LangText;
import org.w3c.dom.*;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.*;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.*;

/**
 * Text of Office Open XML packages at paragraph/cell boundaries (dev-board#1897; formerly SensitiveDocx).
 *
 * <ul>
 *   <li>DOCX: every {@code word/*.xml} part — body, tables, headers/footers, notes, comments, text boxes.</li>
 *   <li>XLSX: shared strings, inline-string and plain numeric cells (a changed number becomes an inline
 *       string), cached string formula results, header/footer text, legacy and threaded comments, table
 *       column names, drawings/text boxes, chart text and string caches, alt text, embedded Office files.</li>
 *   <li>PPTX: slides, layouts, masters, notes, legacy and modern comments, tables, SmartArt, chart text and
 *       string caches, alt text, embedded Office files (e.g. chart source workbooks).</li>
 * </ul>
 * Not covered: document properties, sheet names, defined names, formulas, pivot caches, data validation
 * lists, hyperlink targets, comment author names, images and non-Office embedded objects.
 */
public final class SensitiveOoxml {
    private static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private static final String S = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
    private static final String A = "http://schemas.openxmlformats.org/drawingml/2006/main";
    private static final String C = "http://schemas.openxmlformats.org/drawingml/2006/chart";
    private static final String P = "http://schemas.openxmlformats.org/presentationml/2006/main";
    private static final String TC = "http://schemas.microsoft.com/office/spreadsheetml/2018/threadedcomments";
    private static final Set<String> REVISIONS = Set.of("ins", "del", "moveFrom", "moveTo");
    private static final Pattern EMBEDDED = Pattern.compile("^(?:ppt|xl)/embeddings/[^/]+\\.(docx|xlsx|pptx)$", Pattern.CASE_INSENSITIVE);

    /** One recognition unit; {@code paragraph} groups fragments split by separators or revision marks. */
    private record Fragment(List<Node> nodes, String part, int paragraph, boolean inlineCell) {}
    /** Full paragraph text, for reporting leftovers. */
    public record Located(String part, String text) {}
    /** A paragraph as the fragments the transform sees (tokens crossing a fragment edge are not restored). */
    public record ParagraphFragments(String part, List<String> fragments) {}

    /** Unpacked bytes and embedded packages are budgeted across the whole file, nesting included. */
    static long maxUnpackedBytes = 128L * 1024 * 1024;
    static int maxEmbedded = 16;
    private static final class Budget { long remaining = maxUnpackedBytes; int embedded; }
    private static final class TooLarge extends IllegalArgumentException { TooLarge(String m) { super(m); } }
    private static final Pattern PLAIN_NUMBER = Pattern.compile("-?(?:0|[1-9]\\d{0,14})(?:\\.\\d{1,10})?");

    private final String kind;
    private final boolean splitRevisions;
    private final Map<String, byte[]> entries = new LinkedHashMap<>();
    private final Map<String, Document> documents = new LinkedHashMap<>();
    private final Map<String, SensitiveOoxml> nested = new LinkedHashMap<>();
    private final List<String> skippedEmbeddings = new ArrayList<>();
    private final List<Fragment> fragments = new ArrayList<>();
    private final Set<Node> numericCells = new HashSet<>();
    private boolean formulaCacheDropped;
    /**
     * Placeholders that replaced a whole NUMBER cell carry a '#' before the scope
     * ({@code [[手机号3#_scope]]}). The marker is plain text, so it survives the counterparty re-saving
     * the file (Excel even moves it into shared strings). On reading it is stripped so everything sees
     * the ordinary token; after a restore those cells (and only those) become numbers again.
     */
    private static final Pattern NUMERIC_MARK = Pattern.compile("^(\\[\\[[^\\[\\]\\r\\n]+?)#(_[0-9a-f]{12}]])$");
    private final Set<Node> numericOriginInline = new HashSet<>();
    private final Map<Integer, Node> numericOriginShared = new HashMap<>();
    private int sharedIndex;
    private int paragraphCount;

    public SensitiveOoxml(Path source) throws Exception { this(source, false); }

    /** @param splitRevisions end fragments where Word tracked-change marks begin/end (restore keeps marks intact) */
    public SensitiveOoxml(Path source, boolean splitRevisions) throws Exception {
        this(Files.readAllBytes(source), extension(source), splitRevisions, 0, new Budget());
    }

    private static String extension(Path source) {
        String name = source.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".xlsx") ? "xlsx" : name.endsWith(".pptx") ? "pptx" : "docx";
    }

    private SensitiveOoxml(byte[] zipBytes, String kind, boolean splitRevisions, int depth, Budget budget) throws Exception {
        this.kind = kind;
        this.splitRevisions = splitRevisions;
        var factory = DocumentBuilderFactory.newDefaultInstance();
        factory.setNamespaceAware(true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        // Central-directory reader: local-header sizes are not trusted (POI SXSSF writes data-descriptor
        // entries whose local header says size 0, which java.util.zip.ZipInputStream rejects). Each entry
        // is still read through the shared budget, never by its declared size.
        org.apache.commons.compress.archivers.zip.ZipFile zip;
        try {
            zip = org.apache.commons.compress.archivers.zip.ZipFile.builder()
                    .setSeekableByteChannel(new org.apache.commons.compress.utils.SeekableInMemoryByteChannel(zipBytes)).get();
        } catch (IOException e) {
            throw unreadable();
        }
        try (zip) {
            for (var entry : Collections.list(zip.getEntries())) {
                if (!zip.canReadEntryData(entry)) throw unreadable();
                byte[] bytes;
                try (InputStream in = zip.getInputStream(entry)) {
                    bytes = in.readNBytes((int) Math.min(32L * 1024 * 1024, Math.max(0, budget.remaining)) + 1);
                } catch (IOException e) {
                    throw unreadable();
                }
                budget.remaining -= bytes.length;
                if (bytes.length > 32 * 1024 * 1024 || budget.remaining < 0) {
                    throw new TooLarge(LangText.of("Office 文件解压后过大，请拆分处理", "Office file is too large after decompression; please split it before processing"));
                }
                String name = entry.getName();
                if (entries.putIfAbsent(name, bytes) != null) throw new IllegalArgumentException(LangText.of("Office 文件存在重复条目", "Office file contains duplicate entries"));
                if (textPart(name)) {
                    Document document = factory.newDocumentBuilder().parse(new ByteArrayInputStream(bytes));
                    documents.put(name, document);
                    walk(document.getDocumentElement(), name);
                } else if (depth == 0 && EMBEDDED.matcher(name).matches()) {
                    if (++budget.embedded > maxEmbedded) throw new TooLarge(LangText.of(
                            "嵌入的 Office 对象超过" + maxEmbedded + "个，请拆分处理", "More than " + maxEmbedded + " embedded Office objects; please split the file"));
                    String ext = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
                    try {
                        SensitiveOoxml inner = new SensitiveOoxml(bytes, ext, splitRevisions, depth + 1, budget);
                        nested.put(name, inner);
                    } catch (TooLarge e) {
                        throw e;
                    } catch (Exception e) {
                        skippedEmbeddings.add(name);
                    }
                }
            }
        }
        if (formulaCacheDropped && entries.containsKey("xl/workbook.xml")) {
            Document workbook = factory.newDocumentBuilder().parse(new ByteArrayInputStream(entries.get("xl/workbook.xml")));
            recalculateOnLoad(workbook.getDocumentElement());
            documents.put("xl/workbook.xml", workbook);
        }
        String main = switch (kind) { case "xlsx" -> "xl/workbook.xml"; case "pptx" -> "ppt/presentation.xml"; default -> "word/document.xml"; };
        if (!entries.containsKey(main)) throw new IllegalArgumentException(LangText.of(
                "不是有效的 " + kind.toUpperCase(Locale.ROOT) + " 文件", "Not a valid " + kind.toUpperCase(Locale.ROOT) + " file"));
    }

    private static IllegalArgumentException unreadable() {
        return new IllegalArgumentException(LangText.of("无法读取该 Office 文件：压缩包已损坏或使用了不支持的压缩方式",
                "Cannot read this Office file: the archive is damaged or uses an unsupported compression method"));
    }

    private boolean textPart(String name) {
        if (!name.endsWith(".xml")) return false;
        return switch (kind) {
            case "xlsx" -> name.equals("xl/sharedStrings.xml")
                    || name.matches("xl/(worksheets|comments\\d*|threadedComments|drawings|charts|tables)[^/]*(/[^/]+)?\\.xml")
                    && !name.contains("/_rels/");
            case "pptx" -> name.matches("ppt/(slides|notesSlides|slideLayouts|slideMasters|notesMasters|handoutMasters|comments|diagrams|charts)/[^/]+\\.xml");
            default -> name.startsWith("word/");
        };
    }

    // ---- paragraph rules ----

    private boolean isParagraph(Element e) {
        String ns = e.getNamespaceURI(), local = e.getLocalName();
        if (kind.equals("docx")) return W.equals(ns) && "p".equals(local);
        if (A.equals(ns) && "p".equals(local)) return true;
        if (C.equals(ns) && "v".equals(local)) return chartString(e);
        if (kind.equals("pptx")) return P.equals(ns) && "text".equals(local);
        if (TC.equals(ns) && "text".equals(local)) return true;
        if (!S.equals(ns)) return false;
        return switch (local) {
            case "si", "is" -> true;
            case "text" -> e.getParentNode() instanceof Element p && "comment".equals(p.getLocalName());
            case "oddHeader", "oddFooter", "evenHeader", "evenFooter", "firstHeader", "firstFooter" -> true;
            case "v" -> cellValue(e);
            default -> false;
        };
    }

    private boolean isText(Element e) {
        String ns = e.getNamespaceURI(), local = e.getLocalName();
        if (kind.equals("docx")) return W.equals(ns) && Set.of("t", "delText", "instrText", "br", "cr", "tab").contains(local);
        if (A.equals(ns)) return "t".equals(local) || "br".equals(local);
        return S.equals(ns) && "t".equals(local);
    }

    private boolean isSeparator(Node node) {
        return Set.of("br", "cr", "tab").contains(node.getLocalName());
    }

    /** Self-contained paragraphs whose element is its own text node. */
    private boolean selfText(Element e) {
        String local = e.getLocalName();
        return (C.equals(e.getNamespaceURI()) && "v".equals(local))
                || (P.equals(e.getNamespaceURI()) && "text".equals(local))
                || (TC.equals(e.getNamespaceURI()) && "text".equals(local))
                || (S.equals(e.getNamespaceURI()) && (local.equals("v") || local.endsWith("Header") || local.endsWith("Footer")));
    }

    private static boolean chartString(Element v) {
        Node parent = v.getParentNode();
        if (parent == null) return false;
        if ("tx".equals(parent.getLocalName())) return true; // series name literal
        if (!"pt".equals(parent.getLocalName())) return false;
        for (Node n = parent.getParentNode(); n != null; n = n.getParentNode()) {
            String local = n.getLocalName();
            if (local == null) continue;
            if (Set.of("strCache", "multiLvlStrCache", "strLit").contains(local)) return true;
            if (Set.of("numCache", "numLit").contains(local)) return false;
        }
        return false;
    }

    /** Worksheet {@code <c><v>}: string formula results, and plain (non-formula) numbers. */
    private boolean cellValue(Element v) {
        if (!(v.getParentNode() instanceof Element cell) || !"c".equals(cell.getLocalName())) return false;
        String type = cell.getAttribute("t");
        if (!(type.isEmpty() || type.equals("n"))) return false;
        for (Node n = cell.getFirstChild(); n != null; n = n.getNextSibling()) if ("f".equals(n.getLocalName())) return false;
        // Some writers store 13800001111 as 1.3800001111E10 and 500 as 500.0; the same integer in plain
        // digits is what the rules see. Only exact integers below 1e15 are rewritten (identical value).
        String raw = v.getTextContent().trim();
        if (raw.matches("[-+]?\\d+(?:\\.\\d+)?(?:[eE][-+]?\\d+)?") && !raw.matches("-?\\d+")) {
            try {
                var number = new java.math.BigDecimal(raw);
                if (number.abs().compareTo(java.math.BigDecimal.valueOf(1_000_000_000_000_000L)) < 0 && number.stripTrailingZeros().scale() <= 0) {
                    v.setTextContent(number.toBigIntegerExact().toString());
                }
            } catch (ArithmeticException | NumberFormatException ignored) {
                // leave as written
            }
        }
        numericCells.add(v);
        return true;
    }

    private void walk(Element element, String part) {
        if (S.equals(element.getNamespaceURI()) && "rPh".equals(element.getLocalName())) return; // phonetic guide
        if (S.equals(element.getNamespaceURI()) && "c".equals(element.getLocalName())) dropFormulaCache(element);
        if (isParagraph(element)) addParagraph(element, part);
        if (!kind.equals("docx")) attributes(element, part);
        for (Node child = element.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element e) walk(e, part);
        }
    }

    /**
     * A formula's cached result can repeat a sensitive input (=A1 caches 13800001111). Drop every
     * cached value of a formula cell; the workbook is flagged to recalculate on open.
     */
    private void dropFormulaCache(Element cell) {
        boolean formula = false;
        for (Node n = cell.getFirstChild(); n != null; n = n.getNextSibling()) if ("f".equals(n.getLocalName())) formula = true;
        if (!formula) return;
        for (Node n = cell.getFirstChild(); n != null; ) {
            Node next = n.getNextSibling();
            if ("v".equals(n.getLocalName()) || "is".equals(n.getLocalName())) { cell.removeChild(n); formulaCacheDropped = true; }
            n = next;
        }
    }

    private static final List<String> AFTER_CALC_PR = List.of("oleSize", "customWorkbookViews", "pivotCaches", "smartTagPr",
            "smartTagTypes", "webPublishing", "fileRecoveryPr", "webPublishObjects", "extLst");

    private static void recalculateOnLoad(Element workbook) {
        Element calcPr = null;
        Node before = null;
        for (Node n = workbook.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (!(n instanceof Element e)) continue;
            if ("calcPr".equals(e.getLocalName())) calcPr = e;
            if (before == null && AFTER_CALC_PR.contains(e.getLocalName())) before = e;
        }
        if (calcPr == null) {
            String prefix = workbook.getPrefix();
            calcPr = workbook.getOwnerDocument().createElementNS(S, prefix == null ? "calcPr" : prefix + ":calcPr");
            workbook.insertBefore(calcPr, before);
        }
        calcPr.setAttribute("fullCalcOnLoad", "1");
    }

    /** Alt text ({@code cNvPr@descr/@title}) and Excel table column names (must keep matching their header cells). */
    private void attributes(Element element, String part) {
        List<String> names = "cNvPr".equals(element.getLocalName()) ? List.of("descr", "title")
                : S.equals(element.getNamespaceURI()) && "tableColumn".equals(element.getLocalName()) ? List.of("name") : List.of();
        for (String name : names) {
            Attr attr = element.getAttributeNode(name);
            if (attr != null && !attr.getValue().isEmpty()) fragments.add(new Fragment(List.of(attr), part, paragraphCount++, false));
        }
    }

    private void addParagraph(Element paragraph, String part) {
        List<Node> texts = new ArrayList<>();
        if (selfText(paragraph)) texts.add(paragraph);
        else collect(paragraph, texts, true);
        int id = paragraphCount++;
        boolean inlineCell = S.equals(paragraph.getNamespaceURI()) && "is".equals(paragraph.getLocalName());
        boolean sharedString = S.equals(paragraph.getNamespaceURI()) && "si".equals(paragraph.getLocalName());
        int si = sharedString ? sharedIndex++ : -1;
        if ((inlineCell || sharedString) && texts.size() == 1) {
            Matcher mark = NUMERIC_MARK.matcher(texts.get(0).getTextContent());
            if (mark.matches()) {
                texts.get(0).setTextContent(mark.group(1) + mark.group(2));
                if (inlineCell) numericOriginInline.add(texts.get(0));
                else numericOriginShared.put(si, texts.get(0));
            }
        }
        // Separators are layout nodes, not text runs. Keep them in the XML and end the
        // recognition fragment at each boundary; with splitRevisions also at tracked-change edges.
        List<Node> fragment = new ArrayList<>();
        String revision = null;
        for (Node node : texts) {
            if (isSeparator(node)) {
                if (!fragment.isEmpty()) fragments.add(new Fragment(fragment, part, id, inlineCell));
                fragment = new ArrayList<>();
                continue;
            }
            String current = splitRevisions ? revision(node, paragraph) : "";
            if (!fragment.isEmpty() && !current.equals(revision)) {
                fragments.add(new Fragment(fragment, part, id, inlineCell));
                fragment = new ArrayList<>();
            }
            revision = current;
            fragment.add(node);
        }
        if (!fragment.isEmpty()) fragments.add(new Fragment(fragment, part, id, inlineCell));
    }

    private void collect(Node node, List<Node> texts, boolean root) {
        if (!root && node instanceof Element e && (isParagraph(e) || (S.equals(e.getNamespaceURI()) && "rPh".equals(e.getLocalName())))) return;
        if (!root && node instanceof Element e && isText(e)) {
            texts.add(node);
            return;
        }
        for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling()) collect(child, texts, false);
    }

    /** Nearest enclosing Word revision element (ins/del/moveFrom/moveTo), or "" for untracked text. */
    private static String revision(Node node, Node paragraph) {
        for (Node n = node.getParentNode(); n != null && n != paragraph; n = n.getParentNode()) {
            if (W.equals(n.getNamespaceURI()) && REVISIONS.contains(n.getLocalName())) return n.getLocalName();
        }
        return "";
    }

    /** The edits, with every edit that covers runs of more than one revision cut into one edit per revision. */
    private static List<SensitiveTextEngine.Edit> splitAtRevisionEdges(List<SensitiveTextEngine.Edit> edits, List<Node> nodes,
            int[] starts, int length, String text, BiFunction<SensitiveTextEngine.Edit, String, String> part) {
        List<SensitiveTextEngine.Edit> out = new ArrayList<>();
        for (var edit : edits) {
            List<int[]> parts = new ArrayList<>(); // [start, end) per revision, in order
            Node current = null;
            for (int i = 0; i < nodes.size(); i++) {
                int from = Math.max(starts[i], edit.start());
                int to = Math.min(i + 1 < nodes.size() ? starts[i + 1] : length, edit.end());
                if (from >= to) continue;
                Node owner = revisionElement(nodes.get(i));
                if (!parts.isEmpty() && owner == current) parts.get(parts.size() - 1)[1] = to;
                else parts.add(new int[]{from, to});
                current = owner;
            }
            if (parts.size() < 2) { out.add(edit); continue; }
            for (int[] p : parts) {
                String original = text.substring(p[0], p[1]);
                out.add(new SensitiveTextEngine.Edit(p[0], p[1], part.apply(edit, original), edit.code()));
            }
        }
        return out;
    }

    /** Nearest enclosing ins/del/moveFrom/moveTo element (identity, so two touching revisions differ), or null. */
    private static Node revisionElement(Node node) {
        for (Node n = node.getParentNode(); n != null; n = n.getParentNode()) {
            if (W.equals(n.getNamespaceURI()) && REVISIONS.contains(n.getLocalName())) return n;
            if (W.equals(n.getNamespaceURI()) && "p".equals(n.getLocalName())) return null;
        }
        return null;
    }

    /** Paragraphs as transform fragments, nested packages prefixed with their entry name. */
    public List<ParagraphFragments> paragraphFragments() {
        Map<Integer, ParagraphFragments> grouped = new LinkedHashMap<>();
        for (Fragment f : fragments) grouped.computeIfAbsent(f.paragraph, k -> new ParagraphFragments(f.part, new ArrayList<>())).fragments().add(text(f.nodes));
        List<ParagraphFragments> result = new ArrayList<>(grouped.values());
        nested.forEach((name, inner) -> inner.paragraphFragments().forEach(p -> result.add(new ParagraphFragments(name + "!" + p.part(), p.fragments()))));
        return result;
    }

    public List<String> texts() {
        List<String> texts = new ArrayList<>(fragments.stream().map(f -> text(f.nodes)).toList());
        nested.values().forEach(inner -> texts.addAll(inner.texts()));
        return texts;
    }

    /** Embedded objects that could not be opened as Office files and were left untouched. */
    public List<String> skippedEmbeddings() { return List.copyOf(skippedEmbeddings); }

    /** Whole paragraphs (revision splits joined back) with their part name, nested packages prefixed. */
    public List<Located> paragraphs() {
        List<Located> result = new ArrayList<>();
        Map<Integer, StringBuilder> joined = new LinkedHashMap<>();
        Map<Integer, String> parts = new HashMap<>();
        for (Fragment f : fragments) {
            joined.computeIfAbsent(f.paragraph, k -> new StringBuilder()).append(text(f.nodes));
            parts.put(f.paragraph, f.part);
        }
        joined.forEach((id, text) -> result.add(new Located(parts.get(id), text.toString())));
        nested.forEach((name, inner) -> inner.paragraphs().forEach(p -> result.add(new Located(name + "!" + p.part(), p.text()))));
        return result;
    }

    private static String text(List<Node> nodes) {
        StringBuilder result = new StringBuilder();
        nodes.forEach(node -> result.append(node.getTextContent()));
        return result.toString();
    }

    public void transform(Function<String, List<SensitiveTextEngine.Edit>> transform) {
        transform(transform, null);
    }

    /**
     * @param part mints the replacement for one part of an edit that crosses a Word tracked-change
     *             edge (dev-board#1939). Recognition still sees the whole paragraph, so a term that
     *             starts in untracked text and ends in a pending insertion is found; it is then
     *             replaced per revision, each part inside its own w:ins/w:del. Without this the whole
     *             placeholder landed in the first run and the insertion was emptied (silently accepted).
     *             Null keeps the old behaviour (restore splits its fragments at revision edges already).
     */
    public void transform(Function<String, List<SensitiveTextEngine.Edit>> transform,
                          BiFunction<SensitiveTextEngine.Edit, String, String> part) {
        for (Fragment fragment : fragments) {
            List<Node> nodes = fragment.nodes;
            String text = text(nodes);
            List<SensitiveTextEngine.Edit> edits = transform.apply(text);
            // A number cell is one value: a term may only replace all of it (「500」 must not cut 15000).
            if (nodes.size() == 1 && numericCells.contains(nodes.get(0))) {
                edits = edits.stream().filter(e -> e.start() == 0 && e.end() == text.length()).toList();
            }
            int[] starts = new int[nodes.size()];
            int length = 0;
            for (int i = 0; i < nodes.size(); i++) {
                starts[i] = length;
                length += nodes.get(i).getTextContent().length();
            }
            if (part != null && kind.equals("docx")) edits = splitAtRevisionEdges(edits, nodes, starts, length, text, part);
            // Work backwards: only the characters covered by a match move; untouched runs keep their formatting.
            for (int k = edits.size() - 1; k >= 0; k--) {
                var edit = edits.get(k);
                for (int i = nodes.size() - 1; i >= 0; i--) {
                    Node node = nodes.get(i);
                    int end = i + 1 < nodes.size() ? starts[i + 1] : length;
                    if (starts[i] >= edit.end() || end <= edit.start()) continue;
                    String value = node.getTextContent();
                    int from = Math.max(0, edit.start() - starts[i]);
                    int to = Math.min(end, edit.end()) - starts[i];
                    String insertion = edit.start() >= starts[i] ? edit.replacement() : "";
                    node.setTextContent(value.substring(0, from) + insertion + value.substring(to));
                    if (node instanceof Element element && (W.equals(element.getNamespaceURI()) || S.equals(element.getNamespaceURI()) && "t".equals(element.getLocalName()))) {
                        element.setAttributeNS(XMLConstants.XML_NS_URI, "xml:space", "preserve");
                    }
                }
            }
        }
        for (Node v : numericCells) toInlineString((Element) v);
        // Cells that were numbers before redaction: a plain number again after restore; still a
        // placeholder (not restored / another round) → keep the marker so a later restore knows.
        for (Node t : numericOriginInline) {
            String value = t.getTextContent();
            if (PLAIN_NUMBER.matcher(value).matches()) toNumber((Element) t);
            else mark(t);
        }
        if (!numericOriginShared.isEmpty()) {
            Set<Integer> numbers = new HashSet<>();
            numericOriginShared.forEach((index, t) -> {
                if (PLAIN_NUMBER.matcher(t.getTextContent()).matches()) numbers.add(index);
                else mark(t);
            });
            if (!numbers.isEmpty()) sharedCellsToNumbers(numbers);
        }
        nested.values().forEach(inner -> inner.transform(transform, part));
    }

    /** A plain number cell whose value was replaced becomes an inline string cell. */
    /** Re-adds the number-origin marker to a cell that still holds exactly one placeholder. */
    private static void mark(Node t) {
        String value = t.getTextContent();
        if (SensitiveTextEngine.TOKEN.matcher(value).matches()) t.setTextContent(value.substring(0, value.length() - 15) + "#" + value.substring(value.length() - 15));
    }

    /** Worksheet cells {@code t="s"} pointing at a restored number-origin shared string become numbers. */
    private void sharedCellsToNumbers(Set<Integer> indexes) {
        Map<Integer, String> values = new HashMap<>();
        numericOriginShared.forEach((index, t) -> { if (indexes.contains(index)) values.put(index, t.getTextContent()); });
        documents.forEach((name, document) -> {
            if (!name.startsWith("xl/worksheets/")) return;
            NodeList cells = document.getElementsByTagNameNS(S, "c");
            for (int i = 0; i < cells.getLength(); i++) {
                Element cell = (Element) cells.item(i);
                if (!"s".equals(cell.getAttribute("t"))) continue;
                for (Node n = cell.getFirstChild(); n != null; n = n.getNextSibling()) {
                    if (!"v".equals(n.getLocalName())) continue;
                    try {
                        String number = values.get(Integer.parseInt(n.getTextContent().trim()));
                        if (number != null) { n.setTextContent(number); cell.removeAttribute("t"); }
                    } catch (NumberFormatException ignored) {
                        // not a shared-string index; leave the cell alone
                    }
                }
            }
        });
    }

    private static void toInlineString(Element v) {
        String value = v.getTextContent();
        if (value.matches("[-+]?\\d*\\.?\\d+(?:[eE][-+]?\\d+)?")) return;
        if (SensitiveTextEngine.TOKEN.matcher(value).matches()) value = value.substring(0, value.length() - 15) + "#" + value.substring(value.length() - 15);
        Element cell = (Element) v.getParentNode();
        Document doc = cell.getOwnerDocument();
        String prefix = cell.getPrefix();
        Element is = doc.createElementNS(S, prefix == null ? "is" : prefix + ":is");
        Element t = doc.createElementNS(S, prefix == null ? "t" : prefix + ":t");
        t.setTextContent(value);
        t.setAttributeNS(XMLConstants.XML_NS_URI, "xml:space", "preserve");
        is.appendChild(t);
        cell.replaceChild(is, v);
        cell.setAttribute("t", "inlineStr");
    }

    /** {@code <c t="inlineStr"><is><t>123</t></is></c>} → {@code <c><v>123</v></c>}. */
    private static void toNumber(Element t) {
        if (!(t.getParentNode() instanceof Element is) || !(is.getParentNode() instanceof Element cell)) return;
        Document doc = cell.getOwnerDocument();
        String prefix = cell.getPrefix();
        Element v = doc.createElementNS(S, prefix == null ? "v" : prefix + ":v");
        v.setTextContent(t.getTextContent());
        cell.replaceChild(v, is);
        cell.removeAttribute("t");
    }

    public void write(Path destination) throws Exception {
        Files.write(destination, bytes());
    }

    private byte[] bytes() throws Exception {
        TransformerFactory factory = TransformerFactory.newDefaultInstance();
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "");
        Transformer transformer = factory.newTransformer();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (var entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                Document document = documents.get(entry.getKey());
                SensitiveOoxml inner = nested.get(entry.getKey());
                if (document != null) transformer.transform(new DOMSource(document), new StreamResult(zip));
                else if (inner != null) zip.write(inner.bytes());
                else zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }
}
