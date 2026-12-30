// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.aigc;

import org.apache.commons.compress.archivers.zip.ZipFile;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The label a reader sees (dev-board#3062). GB 45438-2025 wants it in or around the text, at the start, the end or a
 * suitable place, and says nothing about page headers:
 * <ul>
 *   <li>docx: one small paragraph of its own above the text;</li>
 *   <li>pptx: a small text box in a free corner of the first slide, or a last slide of its own ({@link AigcSlideMark});</li>
 *   <li>xlsx: a last sheet of its own, so no row or formula moves ({@link AigcSheetMark}).</li>
 * </ul>
 * Everything else in the file is copied as it is. A file that cannot take it comes back byte for byte.
 */
public final class AigcVisibleMark {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AigcVisibleMark.class);

    /** Fixed by the standard ("AI" and "生成"), the same in every interface language. */
    public static final String TEXT = "AI生成内容";

    private static final String DOCUMENT_PART = "word/document.xml";
    static final int MAX_DOCUMENT = 64 * 1024 * 1024;
    /** What a paragraph of ours may hold after an editor saved it. Anything else (a picture, a comment) is the user's. */
    private static final Set<String> OWN = Set.of("pPr", "r", "rPr", "t", "bookmarkStart", "bookmarkEnd", "proofErr", "lastRenderedPageBreak");

    private interface Change { byte[] apply(ZipFile zip) throws Exception; }

    private AigcVisibleMark() {}

    public static boolean supports(String ext) {
        return Set.of("docx", "pptx", "xlsx").contains(norm(ext));
    }

    /** {@code bytes} with the label; the same array when it is there already or cannot be added. */
    public static byte[] add(byte[] bytes, String ext) {
        if (bytes == null || !supports(ext) || on(bytes, ext)) return bytes;
        byte[] marked = change(bytes, ext, "added to", switch (norm(ext)) {
            case "docx" -> AigcVisibleMark::addToDocument;
            case "pptx" -> zip -> AigcSlideMark.add(zip, bytes);
            default -> AigcSheetMark::add;
        });
        return marked == bytes || on(marked, ext) ? marked : bytes;
    }

    /** The file has the label we put in, word for word. */
    public static boolean on(byte[] bytes, String ext) {
        if (bytes == null || !supports(ext)) return false;
        try (ZipFile zip = AigcFileMark.open(bytes)) {
            return switch (norm(ext)) {
                case "docx" -> isLabel(firstElement(body(AigcFileMark.parse(AigcFileMark.part(zip, DOCUMENT_PART, MAX_DOCUMENT)))));
                case "pptx" -> AigcSlideMark.on(zip);
                default -> AigcSheetMark.on(zip);
            };
        } catch (Exception e) {
            return false;
        }
    }

    /** {@code bytes} without our label; the same array when it has none, or the user changed it. */
    public static byte[] remove(byte[] bytes, String ext) {
        if (!on(bytes, ext)) return bytes;
        return change(bytes, ext, "removed from", switch (norm(ext)) {
            case "docx" -> AigcVisibleMark::removeFromDocument;
            case "pptx" -> AigcSlideMark::remove;
            default -> AigcSheetMark::remove;
        });
    }

    public static byte[] docx(byte[] bytes) {
        return add(bytes, "docx");
    }

    public static boolean onDocx(byte[] bytes) {
        return on(bytes, "docx");
    }

    private static byte[] change(byte[] bytes, String ext, String what, Change change) {
        try (ZipFile zip = AigcFileMark.open(bytes)) {
            byte[] changed = change.apply(zip);
            return changed == null ? bytes : changed;
        } catch (Exception e) {
            log.warn("[AIGC] visible label not {} a {} file: {}", what, norm(ext), e.getClass().getSimpleName());
            return bytes;
        }
    }

    private static String norm(String ext) {
        return ext == null ? "" : ext.toLowerCase(Locale.ROOT);
    }

    // ---------------------------------------------------------------- docx

    private static byte[] addToDocument(ZipFile zip) throws Exception {
        Document doc = AigcFileMark.parse(AigcFileMark.part(zip, DOCUMENT_PART, MAX_DOCUMENT));
        Element body = body(doc), first = firstElement(body);
        // An empty document still needs a paragraph to write in, or the text would continue the label.
        if (first == null || "sectPr".equals(first.getLocalName())) body.insertBefore(child(doc, body, null, "p"), first);
        body.insertBefore(paragraph(doc, body), body.getFirstChild());
        return AigcFileMark.rewrite(zip, Map.of(DOCUMENT_PART, AigcFileMark.serialize(doc)));
    }

    private static byte[] removeFromDocument(ZipFile zip) throws Exception {
        Document doc = AigcFileMark.parse(AigcFileMark.part(zip, DOCUMENT_PART, MAX_DOCUMENT));
        Element body = body(doc), label = firstElement(body);
        // A bookmark that starts here may end further down: both ends stay.
        for (Element e : children(label)) if (e.getLocalName().startsWith("bookmark")) body.insertBefore(e, label);
        body.removeChild(label);
        return AigcFileMark.rewrite(zip, Map.of(DOCUMENT_PART, AigcFileMark.serialize(doc)));
    }

    private static Element body(Document doc) throws IOException {
        return named(doc.getDocumentElement(), "body");
    }

    private static boolean isLabel(Element p) {
        if (p == null || !"p".equals(p.getLocalName()) || !TEXT.equals(p.getTextContent())) return false;
        for (Element e : children(p)) {
            if (!OWN.contains(e.getLocalName())) return false;
            if ("pPr".equals(e.getLocalName()) && children(e).stream().anyMatch(x -> "sectPr".equals(x.getLocalName()))) return false;
            if ("r".equals(e.getLocalName()) && children(e).stream().anyMatch(x -> !OWN.contains(x.getLocalName()))) return false;
        }
        return true;
    }

    /** Small grey text (9 pt, contrast 7:1 on white), left, without the indents the document's own style may have. */
    private static Element paragraph(Document doc, Element body) {
        Element p = child(doc, body, null, "p");
        Element pPr = child(doc, body, p, "pPr");
        attributes(child(doc, body, pPr, "spacing"), body, "before", "0", "after", "120", "line", "240", "lineRule", "auto");
        attributes(child(doc, body, pPr, "ind"), body, "left", "0", "right", "0", "firstLineChars", "0", "firstLine", "0");
        attributes(child(doc, body, pPr, "jc"), body, "val", "left");
        Element run = child(doc, body, p, "r");
        Element rPr = child(doc, body, run, "rPr");
        attributes(child(doc, body, rPr, "color"), body, "val", "595959");
        attributes(child(doc, body, rPr, "sz"), body, "val", "18");
        attributes(child(doc, body, rPr, "szCs"), body, "val", "18");
        child(doc, body, run, "t").setTextContent(TEXT);
        return p;
    }

    /** In the namespace and with the prefix the document uses, transitional or strict. */
    private static Element child(Document doc, Element body, Element parent, String name) {
        Element e = doc.createElementNS(body.getNamespaceURI(), prefixed(body, name));
        if (parent != null) parent.appendChild(e);
        return e;
    }

    private static void attributes(Element e, Element body, String... pairs) {
        for (int i = 0; i + 1 < pairs.length; i += 2) e.setAttributeNS(body.getNamespaceURI(), prefixed(body, pairs[i]), pairs[i + 1]);
    }

    private static String prefixed(Element body, String name) {
        return (body.getPrefix() == null ? "w" : body.getPrefix()) + ":" + name;
    }

    // ---------------------------------------------------------------- shared

    static List<Element> children(Node parent) {
        List<Element> found = new ArrayList<>();
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) if (n instanceof Element e) found.add(e);
        return found;
    }

    static List<Element> children(Node parent, String name) {
        List<Element> found = children(parent);
        found.removeIf(e -> !name.equals(e.getLocalName()));
        return found;
    }

    /** The only child element of that name. */
    static Element named(Node parent, String name) throws IOException {
        List<Element> found = children(parent, name);
        if (found.isEmpty()) throw new IOException("no " + name);
        return found.get(0);
    }

    private static Element firstElement(Node parent) {
        List<Element> all = children(parent);
        return all.isEmpty() ? null : all.get(0);
    }
}
