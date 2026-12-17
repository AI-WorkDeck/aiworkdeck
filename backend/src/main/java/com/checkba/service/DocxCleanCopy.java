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
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 「导出对外稿」里的清洁稿（dev-board#2460 方案 B 流程一第 4 步）：把一份带修订和批注的 DOCX
 * 变成接受全部修订、去掉全部批注的副本。源字节不动，返回新字节。
 *
 * <p>接受修订 = 删掉 {@code w:del / w:moveFrom}（连同其中的文字）、拆掉 {@code w:ins / w:moveTo} 的外壳留下内容、
 * 去掉格式修订记录（{@code *PrChange}）与移动范围标记；段落标记被删的段落若已没有文字就整段去掉。
 * 去掉批注 = 删批注范围与引用，批注部件清空成空根节点（不动关系与内容类型，Word 照常打开）。
 * 同时关掉 {@code settings.xml} 里的「修订」开关，对方打开不会继续记修订。
 */
public final class DocxCleanCopy {
    private DocxCleanCopy() { }

    static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private static final Pattern STORY = Pattern.compile("word/(?:document|header\\d*|footer\\d*|footnotes|endnotes)\\.xml");
    private static final Pattern COMMENT_PART = Pattern.compile("word/comments(?:Extended|Ids|Extensible)?\\.xml");
    private static final Set<String> DROP_WITH_CONTENT = Set.of("del", "moveFrom");
    private static final Set<String> UNWRAP = Set.of("ins", "moveTo");
    private static final Set<String> DROP_MARKERS = Set.of("rPrChange", "pPrChange", "sectPrChange", "tblPrChange",
            "tblGridChange", "trPrChange", "tcPrChange", "tblPrExChange", "numberingChange",
            "moveFromRangeStart", "moveFromRangeEnd", "moveToRangeStart", "moveToRangeEnd",
            "commentRangeStart", "commentRangeEnd", "commentReference", "cellIns", "cellDel", "cellMerge");
    private static final long MAX_TOTAL = 64L * 1024 * 1024;

    /** revisions：接受的插入/删除/移动个数；comments：去掉的批注个数。 */
    public record Result(byte[] bytes, int revisions, int comments) { }

    public static Result apply(byte[] docx) throws IOException {
        Map<String, byte[]> entries = read(docx);
        if (!entries.containsKey("word/document.xml")) throw new IOException("not a Word document");
        int[] revisions = {0};
        int comments = 0;
        try {
            var factory = DocumentBuilderFactory.newDefaultInstance();
            factory.setNamespaceAware(true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                String name = e.getKey();
                boolean story = STORY.matcher(name).matches();
                boolean commentPart = COMMENT_PART.matcher(name).matches();
                boolean settings = "word/settings.xml".equals(name);
                if (!story && !commentPart && !settings) continue;
                Document doc = factory.newDocumentBuilder().parse(new ByteArrayInputStream(e.getValue()));
                Element root = doc.getDocumentElement();
                if (story) {
                    clean(root, revisions);
                } else if (commentPart) {
                    if ("word/comments.xml".equals(name)) comments = count(root, "comment");
                    while (root.getFirstChild() != null) root.removeChild(root.getFirstChild());
                } else {
                    for (Element track : elements(root, "trackRevisions")) track.getParentNode().removeChild(track);
                }
                e.setValue(serialize(doc));
            }
        } catch (IOException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IOException("unreadable Word document", ex);
        }
        return new Result(write(entries), revisions[0], comments);
    }

    private static void clean(Element root, int[] revisions) {
        for (Element el : elements(root, null)) {
            if (!attached(el, root) || !W.equals(el.getNamespaceURI())) continue;
            String local = el.getLocalName();
            Node parent = el.getParentNode();
            boolean inProps = parent instanceof Element p && W.equals(p.getNamespaceURI())
                    && (p.getLocalName().equals("rPr") || p.getLocalName().equals("pPr") || p.getLocalName().equals("trPr"));
            if (inProps && "del".equals(local) && "trPr".equals(parent.getLocalName())
                    && parent.getParentNode() instanceof Element tr && tr.getParentNode() != null) {
                // 被删除的表格行：接受删除 = 整行去掉
                revisions[0]++;
                tr.getParentNode().removeChild(tr);
            } else if (inProps && (DROP_WITH_CONTENT.contains(local) || UNWRAP.contains(local))) {
                // 段落标记 / 行的修订记号：插入的直接接受；删除的段落标记见下方 dropEmptyDeletedParagraphs
                if (DROP_WITH_CONTENT.contains(local)) markDeletedMark(el);
                parent.removeChild(el);
            } else if (DROP_WITH_CONTENT.contains(local)) {
                revisions[0]++;
                parent.removeChild(el);
            } else if (UNWRAP.contains(local)) {
                revisions[0]++;
                while (el.getFirstChild() != null) parent.insertBefore(el.getFirstChild(), el);
                parent.removeChild(el);
            } else if (DROP_MARKERS.contains(local)) {
                Node run = parent;
                parent.removeChild(el);
                // 只剩 rPr 的批注引用 run 一并去掉
                if ("commentReference".equals(local) && run instanceof Element r && "r".equals(r.getLocalName())
                        && onlyProps(r)) {
                    r.getParentNode().removeChild(r);
                }
            }
        }
        for (Element p : elements(root, "p")) {
            if (p.getParentNode() != null && "1".equals(p.getUserData("awd-deleted-mark")) && !hasContent(p)) {
                revisions[0]++;
                p.getParentNode().removeChild(p);
            }
        }
    }

    private static boolean attached(Node n, Element root) {
        while (n != null && n != root) n = n.getParentNode();
        return n == root;
    }

    private static void markDeletedMark(Element marker) {
        Node n = marker.getParentNode();
        while (n != null && !(n instanceof Element e && W.equals(e.getNamespaceURI()) && "p".equals(e.getLocalName()))) {
            n = n.getParentNode();
        }
        if (n != null) n.setUserData("awd-deleted-mark", "1", null);
    }

    private static boolean onlyProps(Element run) {
        for (Node c = run.getFirstChild(); c != null; c = c.getNextSibling()) {
            if (c instanceof Element e && !"rPr".equals(e.getLocalName())) return false;
        }
        return true;
    }

    private static boolean hasContent(Element p) {
        for (Element el : elements(p, null)) {
            String l = el.getLocalName();
            if ("t".equals(l) || "tab".equals(l) || "drawing".equals(l) || "pict".equals(l) || "object".equals(l)
                    || "fldSimple".equals(l) || "instrText".equals(l)) return true;
        }
        return false;
    }

    private static int count(Element root, String local) {
        return elements(root, local).size();
    }

    /** 文档序快照（先收齐再改，改的时候不会漏掉兄弟节点）。local 为 null 时收全部 w: 元素。 */
    private static List<Element> elements(Element root, String local) {
        NodeList list = root.getElementsByTagNameNS(W, local == null ? "*" : local);
        List<Element> out = new ArrayList<>(list.getLength());
        for (int i = 0; i < list.getLength(); i++) out.add((Element) list.item(i));
        return out;
    }

    private static byte[] serialize(Document doc) throws Exception {
        var tf = TransformerFactory.newDefaultInstance();
        tf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        tf.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "");
        var t = tf.newTransformer();
        t.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
        t.setOutputProperty(OutputKeys.STANDALONE, "yes");
        var out = new ByteArrayOutputStream();
        t.transform(new DOMSource(doc), new StreamResult(out));
        return out.toByteArray();
    }

    private static Map<String, byte[]> read(byte[] docx) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        long total = 0;
        try (var zip = org.apache.commons.compress.archivers.zip.ZipFile.builder()
                .setSeekableByteChannel(new org.apache.commons.compress.utils.SeekableInMemoryByteChannel(docx)).get()) {
            for (var entry : Collections.list(zip.getEntries())) {
                if (entry.isDirectory()) continue;
                if (!zip.canReadEntryData(entry)) throw new IOException("unreadable entry " + entry.getName());
                byte[] bytes;
                try (InputStream in = zip.getInputStream(entry)) {
                    bytes = in.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, MAX_TOTAL - total + 1));
                }
                total += bytes.length;
                if (total > MAX_TOTAL) throw new IOException("Word document too large after decompression");
                if (entries.putIfAbsent(entry.getName(), bytes) != null) throw new IOException("duplicate entry " + entry.getName());
            }
        }
        return entries;
    }

    private static byte[] write(Map<String, byte[]> entries) throws IOException {
        var buf = new ByteArrayOutputStream();
        try (var out = new ZipOutputStream(buf)) {
            // [Content_Types].xml 放第一个，与 Word 自己写的顺序一致
            List<String> names = new ArrayList<>(entries.keySet());
            names.sort((a, b) -> Boolean.compare(!"[Content_Types].xml".equals(a), !"[Content_Types].xml".equals(b)));
            for (String name : names) {
                out.putNextEntry(new ZipEntry(name));
                out.write(entries.get(name));
                out.closeEntry();
            }
        }
        return buf.toByteArray();
    }
}
