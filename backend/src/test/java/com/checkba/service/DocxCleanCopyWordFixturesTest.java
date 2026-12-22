// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 清洁稿与 Word 自己的「接受所有修订」对照（dev-board#2591、GitHub #2388）。
 * 夹具由 Word 16（Microsoft 365，Windows，COM 驱动、修订开启）生成：{@code *-tracked.docx} 是带修订的原件，
 * {@code *-accepted.docx} 是同一份文件在 Word 里接受全部修订后的结果。作者已改成「AWD Test」，账号标识已去掉。
 * 比的是正文结构：段落数与文字、每段对齐、段落标记与各 run 是否加粗、表格逐行单元格文字、网格列数——
 * rsid、paraId、textId 不参与。
 * <ul>
 * <li>para：删掉第一段的段落标记，Word 合并后用第二段的段落属性（含已接受的 pPrChange：居中）和加粗 run；</li>
 * <li>cell2 / cell3：按「右侧单元格左移」删掉一整列，这个 Word 版本只记格里文字的删除、不记 cellDel，
 *     接受后格和网格列都留着、只是空的；</li>
 * <li>col：修订状态下 Columns(2).Delete() 直接删列、不产生修订，清洁稿不该动这张表。</li>
 * </ul>
 */
class DocxCleanCopyWordFixturesTest {

    private static final String W = DocxCleanCopy.W;

    @ParameterizedTest
    @ValueSource(strings = {"para", "cell2", "cell3", "col"})
    void cleanCopyMatchesWordAcceptAll(String name) throws Exception {
        byte[] tracked = fixture(name + "-tracked.docx");
        byte[] accepted = fixture(name + "-accepted.docx");
        var r = DocxCleanCopy.apply(tracked);
        String expected = summary(accepted);
        assertEquals(expected, summary(r.bytes()), name);
        // 确认比较真的有东西可比
        assertTrue(expected.contains("P[") , expected);
        if ("col".equals(name)) assertEquals(0, r.revisions(), "Word recorded no revision for an outright column delete");
        else assertTrue(r.revisions() > 0, name);
        String xml = DocxFinalViewTest.entries(r.bytes()).get("word/document.xml");
        assertFalse(xml.matches("(?s).*<w:(ins|del|delText|cellDel|cellMerge|pPrChange|rPrChange)[\\s/>].*"), xml);
    }

    private static byte[] fixture(String file) throws Exception {
        try (InputStream in = DocxCleanCopyWordFixturesTest.class.getResourceAsStream("/docx/clean-copy-word/" + file)) {
            assertNotNull(in, file);
            return in.readAllBytes();
        }
    }

    /** 正文结构摘要：每段一行 P[对齐|段落标记加粗]文字{run…}；每张表 T[网格列数] 加每行的单元格文字。 */
    static String summary(byte[] docx) throws Exception {
        String xml = DocxFinalViewTest.entries(docx).get("word/document.xml");
        var f = DocumentBuilderFactory.newDefaultInstance();
        f.setNamespaceAware(true);
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        Element doc = f.newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8))).getDocumentElement();
        Element body = child(doc, "body");
        StringBuilder sb = new StringBuilder();
        for (Node n = body.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (!(n instanceof Element e) || !W.equals(e.getNamespaceURI())) continue;
            if ("p".equals(e.getLocalName())) {
                sb.append(paragraph(e)).append('\n');
            } else if ("tbl".equals(e.getLocalName())) {
                Element grid = child(e, "tblGrid");
                sb.append("T[").append(grid == null ? 0 : grid.getElementsByTagNameNS(W, "gridCol").getLength()).append("]\n");
                for (Node rn = e.getFirstChild(); rn != null; rn = rn.getNextSibling()) {
                    if (!(rn instanceof Element row) || !"tr".equals(row.getLocalName())) continue;
                    sb.append("  R");
                    for (Node cn = row.getFirstChild(); cn != null; cn = cn.getNextSibling()) {
                        if (!(cn instanceof Element cell) || !"tc".equals(cell.getLocalName())) continue;
                        sb.append(" |");
                        for (Node pn = cell.getFirstChild(); pn != null; pn = pn.getNextSibling()) {
                            if (pn instanceof Element p && "p".equals(p.getLocalName())) sb.append(paragraph(p));
                        }
                    }
                    sb.append('\n');
                }
            }
        }
        return sb.toString();
    }

    private static String paragraph(Element p) {
        Element pPr = child(p, "pPr");
        Element jc = pPr == null ? null : child(pPr, "jc");
        Element markRPr = pPr == null ? null : child(pPr, "rPr");
        StringBuilder sb = new StringBuilder("P[").append(jc == null ? "-" : jc.getAttributeNS(W, "val"))
                .append(bold(markRPr) ? "|b" : "").append(']');
        var runs = p.getElementsByTagNameNS(W, "r");
        for (int i = 0; i < runs.getLength(); i++) {
            Element r = (Element) runs.item(i);
            StringBuilder text = new StringBuilder();
            var ts = r.getElementsByTagNameNS(W, "t");
            for (int k = 0; k < ts.getLength(); k++) text.append(ts.item(k).getTextContent());
            if (text.isEmpty()) continue;
            sb.append('{').append(text).append(bold(child(r, "rPr")) ? "|b" : "").append('}');
        }
        return sb.toString();
    }

    private static boolean bold(Element rPr) {
        Element b = rPr == null ? null : child(rPr, "b");
        if (b == null) return false;
        String v = b.getAttributeNS(W, "val");
        return !("0".equals(v) || "false".equals(v));
    }

    private static Element child(Element parent, String local) {
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e && W.equals(e.getNamespaceURI()) && local.equals(e.getLocalName())) return e;
        }
        return null;
    }
}
