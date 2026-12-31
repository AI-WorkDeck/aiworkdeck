// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * docx 待处理修订的文本口径（gap-analysis R1）：正文按「接受修订后」显示，修订处内联标记。
 *
 * <p>Tika 抽 docx 时把 {@code w:delText} 与插入文字一起输出：第三条「7 → 15」抽成
 * 「收到货物后 715 日内验收」，模型以为是笔误、停下来问。这里在交给 Tika 之前改写
 * 正文部件，把修订换成下列标记（{@code ⟦⟧} 在法律文书里不会出现，〔〕会——文号「〔2020〕」）：
 * <ul>
 *   <li>{@code 15⟦原:7⟧}：改写（删除紧邻插入），插入文字照常输出，后面跟被删原文；</li>
 *   <li>{@code ⟦删:7⟧}：单纯删除；</li>
 *   <li>{@code ⟦增:违约方…⟧}：单纯插入；</li>
 *   <li>{@code ⟦注:这份文件的修订没能标出来…⟧}：改写失败时放在正文最前面的说明（{@link #mark}）。</li>
 * </ul>
 * 编辑器里的 doc_* 读取本来就是最终文本、不带标记；标记只出现在后端抽取的正文
 *（活跃文档注入、附件、extract_file_text、read_file 等）。{@link #stripMarkers} 还原为最终文本，
 * 供 doc_find_text 与全文检索使用。
 *
 * <p>任何异常都退回原字节：抽取不能因为这一步失败，但要在结果里写明修订没能标出来。
 */
public final class DocxPendingRevisionText {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(DocxPendingRevisionText.class);

    static final String W_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    static final String W_NS_STRICT = "http://purl.oclc.org/ooxml/wordprocessingml/main";

    private static final Pattern TEXT_PART = Pattern.compile(
            "word/(document|header\\d*|footer\\d*|footnotes|endnotes)\\.xml");
    private static final Pattern HAS_REVISION = Pattern.compile("<(\\w+:)?(ins|del|moveFrom|moveTo)[\\s>/]");
    private static final int MAX_ENTRY_BYTES = 64 * 1024 * 1024;

    private static final Pattern REPLACED_OR_DELETED = Pattern.compile("⟦(?:原|删):[^⟧]*⟧|⟦注:[^⟧]*⟧\\n*");
    private static final Pattern INSERTED = Pattern.compile("⟦增:([^⟧]*)⟧");

    private DocxPendingRevisionText() {}

    /** 还原为接受修订后的文本：去掉 ⟦原:…⟧/⟦删:…⟧/⟦注:…⟧，⟦增:X⟧ 只留 X。 */
    public static String stripMarkers(String text) {
        if (text == null || text.indexOf('⟦') < 0) return text;
        return INSERTED.matcher(REPLACED_OR_DELETED.matcher(text).replaceAll("")).replaceAll("$1");
    }

    /** 不是 docx 或没有修订时原样返回同一个数组。 */
    public static byte[] render(byte[] bytes) {
        return mark(bytes).bytes();
    }

    /** {@code notice} is null unless the file holds changes that could not be marked: its text then runs deleted and inserted words together. */
    public record Marked(byte[] bytes, String notice) {}

    /** {@link #render}, and a sentence for the reader when the changes could not be marked. */
    public static Marked mark(byte[] bytes) {
        byte[] marked = rewriteTextParts(bytes, DocxPendingRevisionText::rewritePart, "Pending-revision rendering");
        if (marked != null) return new Marked(marked, null);
        List<Change> changes = pendingChanges(bytes);
        boolean affected = changes != null ? !changes.isEmpty()
                : new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1).contains("word/document.xml");
        return new Marked(bytes, !affected ? null : LangText.of(
                "这份文件的修订没能标出来：下面的正文里，已用修订删除的字和修订插入的字连在一起，分不出来。不要据此断定哪些条款、数字有效，请用 Word 或 WPS 打开原文件核对，以 Word 里看到的为准。",
                "The tracked changes in this file could not be marked: in the text below, words deleted and words inserted as tracked changes run together and cannot be told apart. Do not conclude from it which clauses or figures are in force; open the original file in Word or WPS and rely on what it shows there."));
    }

    /**
     * 去掉正文里的批注锚点（commentRangeStart/End、commentReference），抽出的文本就不再把批注
     * 内联到段尾（「\tComment by …」）。朗读导入用（patrol 20261203-1110）；AI 口径保留批注。
     */
    public static byte[] withoutComments(byte[] bytes) {
        byte[] stripped = rewriteTextParts(bytes, xml -> {
            String s = new String(xml, java.nio.charset.StandardCharsets.UTF_8);
            String t = COMMENT_ANCHOR.matcher(s).replaceAll("");
            return t.length() == s.length() ? xml : t.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        }, "Comment stripping");
        return stripped == null ? bytes : stripped;
    }

    private static final Pattern COMMENT_ANCHOR =
            Pattern.compile("<w:comment(?:RangeStart|RangeEnd|Reference)\\b[^>]*/>");

    private interface PartRewriter { byte[] apply(byte[] xml) throws Exception; }

    /** The same array when nothing had to change; {@code null} when the package could not be rewritten. */
    private static byte[] rewriteTextParts(byte[] bytes, PartRewriter rewriter, String what) {
        if (bytes == null || bytes.length < 4 || bytes[0] != 'P' || bytes[1] != 'K') return bytes;
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(bytes.length);
            boolean changed = false;
            try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(bytes));
                 ZipOutputStream zout = new ZipOutputStream(out)) {
                ZipEntry entry;
                while ((entry = zin.getNextEntry()) != null) {
                    byte[] data = zin.readNBytes(MAX_ENTRY_BYTES + 1);
                    if (data.length > MAX_ENTRY_BYTES) return null;
                    if (TEXT_PART.matcher(entry.getName()).matches()) {
                        byte[] rewritten = rewriter.apply(data);
                        if (rewritten != data) {
                            data = rewritten;
                            changed = true;
                        }
                    }
                    zout.putNextEntry(new ZipEntry(entry.getName()));
                    zout.write(data);
                    zout.closeEntry();
                }
            }
            return changed ? out.toByteArray() : bytes;
        } catch (Exception e) {
            log.warn("{} skipped: {}", what, e.toString());
            return null;
        }
    }

    /**
     * One pending change of the file: the words, and the paragraph they stand in with deleted and inserted words both
     * present. {@code start}/{@code end} are the words' place in {@code paragraph}; {@code part} is the package part
     * ({@code word/header1.xml}) and {@code paragraphNo} tells paragraphs of one part apart.
     */
    public record Change(boolean deleted, String text, String paragraph, int start, int end, String part, int paragraphNo) {}

    /**
     * The pending insertions and deletions the file itself records, in reading order; neighbouring runs of the same
     * kind are one change. {@code null} = this is not a docx or it cannot be read, so nothing is known about it.
     */
    public static List<Change> pendingChanges(byte[] bytes) {
        if (bytes == null || bytes.length < 4 || bytes[0] != 'P' || bytes[1] != 'K') return null;
        List<Change> changes = new ArrayList<>();
        boolean docx = false;
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zin.getNextEntry()) != null) {
                if (!TEXT_PART.matcher(entry.getName()).matches()) continue;
                byte[] xml = zin.readNBytes(MAX_ENTRY_BYTES + 1);
                if (xml.length > MAX_ENTRY_BYTES) return null;
                docx |= "word/document.xml".equals(entry.getName());
                if (!HAS_REVISION.matcher(new String(xml, java.nio.charset.StandardCharsets.UTF_8)).find()) continue;
                Document doc = parseXml(xml);
                for (String ns : new String[]{W_NS, W_NS_STRICT}) {
                    NodeList paragraphs = doc.getElementsByTagNameNS(ns, "p");
                    for (int i = 0; i < paragraphs.getLength(); i++) collectChanges((Element) paragraphs.item(i), entry.getName(), i, changes);
                }
            }
        } catch (Exception e) {
            log.warn("Pending changes not read: {}", e.toString());
            return null;
        }
        return docx ? changes : null;
    }

    private static void collectChanges(Element paragraph, String part, int paragraphNo, List<Change> changes) {
        StringBuilder text = new StringBuilder();
        List<int[]> spans = new ArrayList<>();   // {kind, start, end}: 0 plain, 1 inserted, 2 deleted
        collectSpans(paragraph, 0, text, spans);
        for (int[] span : spans) {
            if (span[0] == 0 || text.substring(span[1], span[2]).isBlank()) continue;
            changes.add(new Change(span[0] == 2, text.substring(span[1], span[2]), text.toString(), span[1], span[2], part, paragraphNo));
        }
    }

    private static void collectSpans(Node node, int kind, StringBuilder text, List<int[]> spans) {
        for (Node n = node.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n.getNodeType() != Node.ELEMENT_NODE) continue;
            String name = n.getLocalName();
            if ("Fallback".equals(name)) continue;   // the same text box a second time
            if (!isW(n)) { collectSpans(n, kind, text, spans); continue; }
            switch (name) {
                case "p", "pPr", "rPr" -> { }        // a text box paragraph is read on its own
                case "del", "moveFrom" -> collectSpans(n, 2, text, spans);
                case "ins", "moveTo" -> collectSpans(n, Math.max(kind, 1), text, spans);
                case "t", "delText" -> {
                    String t = n.getTextContent();
                    if (t.isEmpty()) break;
                    int[] last = spans.isEmpty() ? null : spans.get(spans.size() - 1);
                    if (last != null && last[0] == kind) last[2] += t.length();
                    else spans.add(new int[]{kind, text.length(), text.length() + t.length()});
                    text.append(t);
                }
                default -> collectSpans(n, kind, text, spans);
            }
        }
    }

    private static Document parseXml(byte[] xml) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newDefaultInstance();
        f.setNamespaceAware(true);
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        return f.newDocumentBuilder().parse(new ByteArrayInputStream(xml));
    }

    private static byte[] rewritePart(byte[] xml) throws Exception {
        if (!HAS_REVISION.matcher(new String(xml, java.nio.charset.StandardCharsets.UTF_8)).find()) return xml;
        Document doc = parseXml(xml);

        List<Element> deletions = runLevel(doc, "del", "moveFrom");
        List<Element> insertions = runLevel(doc, "ins", "moveTo");
        if (deletions.isEmpty() && insertions.isEmpty()) return xml;

        Set<Element> paired = new HashSet<>();
        for (Element del : deletions) {
            String text = textOf(del, "delText", "t");
            Element after = nextElement(del);
            Element before = previousElement(del);
            Element ins = isInsertion(after) && !paired.contains(after) ? after
                    : isInsertion(before) && !paired.contains(before) ? before : null;
            Node parent = del.getParentNode();
            if (text.isEmpty()) {
                parent.removeChild(del);
                continue;
            }
            if (ins != null) {
                paired.add(ins);
                parent.insertBefore(markerRun(doc, del, "⟦原:" + text + "⟧"), ins.getNextSibling());
                parent.removeChild(del);
            } else {
                parent.replaceChild(markerRun(doc, del, "⟦删:" + text + "⟧"), del);
            }
        }
        for (Element ins : insertions) {
            if (paired.contains(ins) || textOf(ins, "t").isEmpty()) continue;
            Node parent = ins.getParentNode();
            parent.insertBefore(markerRun(doc, ins, "⟦增:"), ins);
            parent.insertBefore(markerRun(doc, ins, "⟧"), ins.getNextSibling());
        }

        var t = TransformerFactory.newDefaultInstance();
        t.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        t.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "");
        var transformer = t.newTransformer();
        transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
        ByteArrayOutputStream out = new ByteArrayOutputStream(xml.length + 256);
        transformer.transform(new DOMSource(doc), new StreamResult(out));
        return out.toByteArray();
    }

    /** 只取包住 run 的修订；rPr/pPr/trPr 里的同名元素是段落标记、表格行等属性修订，不是文字。 */
    private static List<Element> runLevel(Document doc, String... names) {
        List<Element> result = new ArrayList<>();
        for (String ns : new String[]{W_NS, W_NS_STRICT}) {
            for (String name : names) {
                NodeList list = doc.getElementsByTagNameNS(ns, name);
                for (int i = 0; i < list.getLength(); i++) {
                    Element e = (Element) list.item(i);
                    String parent = e.getParentNode().getLocalName();
                    if (parent != null && !parent.endsWith("Pr")) result.add(e);
                }
            }
        }
        return result;
    }

    private static boolean isInsertion(Element e) {
        if (e == null || !isW(e)) return false;
        String n = e.getLocalName();
        return "ins".equals(n) || "moveTo".equals(n);
    }

    private static boolean isW(Node n) {
        return W_NS.equals(n.getNamespaceURI()) || W_NS_STRICT.equals(n.getNamespaceURI());
    }

    private static String textOf(Element root, String... localNames) {
        StringBuilder sb = new StringBuilder();
        for (String name : localNames) {
            NodeList list = root.getElementsByTagNameNS(root.getNamespaceURI(), name);
            for (int i = 0; i < list.getLength(); i++) sb.append(list.item(i).getTextContent());
        }
        return sb.toString();
    }

    private static Element nextElement(Node n) {
        Node s = n.getNextSibling();
        while (s != null && s.getNodeType() != Node.ELEMENT_NODE) s = s.getNextSibling();
        return (Element) s;
    }

    private static Element previousElement(Node n) {
        Node s = n.getPreviousSibling();
        while (s != null && s.getNodeType() != Node.ELEMENT_NODE) s = s.getPreviousSibling();
        return (Element) s;
    }

    private static Element markerRun(Document doc, Element near, String text) {
        String ns = near.getNamespaceURI();
        String prefix = near.getPrefix() == null ? "" : near.getPrefix() + ":";
        Element r = doc.createElementNS(ns, prefix + "r");
        Element t = doc.createElementNS(ns, prefix + "t");
        t.setAttributeNS(XMLConstants.XML_NS_URI, "xml:space", "preserve");
        t.setTextContent(text);
        r.appendChild(t);
        return r;
    }
}
