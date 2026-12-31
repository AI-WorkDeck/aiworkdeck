// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.aigc;

import org.apache.commons.compress.archivers.zip.ZipFile;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.io.IOException;
import java.util.Map;

/**
 * The label a reader sees (dev-board#3062). GB 45438-2025 wants it in or around the text, at the start, the end or a
 * suitable place, and says nothing about page headers; so a Word file gets one small paragraph of its own above the text.
 * Everything else in the file is copied as it is. A file that cannot take it comes back byte for byte.
 */
public final class AigcVisibleMark {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AigcVisibleMark.class);

    /** Fixed by the standard ("AI" and "生成"), the same in every interface language. */
    public static final String TEXT = "AI生成内容";

    private static final String DOCUMENT_PART = "word/document.xml";
    private static final int MAX_DOCUMENT = 64 * 1024 * 1024;

    private AigcVisibleMark() {}

    /** {@code bytes} with the label as its first paragraph; the same array when it is there already or cannot be added. */
    public static byte[] docx(byte[] bytes) {
        try (ZipFile zip = AigcFileMark.open(bytes)) {
            Document doc = AigcFileMark.parse(AigcFileMark.part(zip, DOCUMENT_PART, MAX_DOCUMENT));
            Element body = body(doc);
            Element first = firstElement(body);
            if (isLabel(first)) return bytes;
            body.insertBefore(paragraph(doc, body), body.getFirstChild());
            return AigcFileMark.rewrite(zip, Map.of(DOCUMENT_PART, AigcFileMark.serialize(doc)));
        } catch (Exception e) {
            log.warn("[AIGC] no visible label on a docx file: {}", e.getClass().getSimpleName());
            return bytes;
        }
    }

    /** The first paragraph is the label, word for word. */
    public static boolean onDocx(byte[] bytes) {
        try (ZipFile zip = AigcFileMark.open(bytes)) {
            return isLabel(firstElement(body(AigcFileMark.parse(AigcFileMark.part(zip, DOCUMENT_PART, MAX_DOCUMENT)))));
        } catch (Exception e) {
            return false;
        }
    }

    private static Element body(Document doc) throws IOException {
        Element body = firstElement(doc.getDocumentElement());
        while (body != null && !"body".equals(body.getLocalName())) body = nextElement(body);
        if (body == null) throw new IOException("no body");
        return body;
    }

    private static boolean isLabel(Element e) {
        return e != null && "p".equals(e.getLocalName()) && TEXT.equals(e.getTextContent());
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

    private static Element firstElement(Node parent) {
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) if (n instanceof Element e) return e;
        return null;
    }

    private static Element nextElement(Node node) {
        for (Node n = node.getNextSibling(); n != null; n = n.getNextSibling()) if (n instanceof Element e) return e;
        return null;
    }
}
