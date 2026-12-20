// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tabular;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 纯 Java OOXML 尽调报告 Word 生成器（dev-board#2557, #2572）。
 *
 * <p>严格遵循中文法律文书排版规范（{@code rules/writing.md} &amp; {@code chinese-word-format-gate.md}）：
 * <ul>
 *   <li>正文：中文「楷体_GB2312」、西文「Arial」、黑色、12 磅、两端对齐、段前 0 / 段后 18 磅、行距最小值 16 磅、首行缩进 2 字符、无空段；</li>
 *   <li>主标题：16 磅粗体居中、无装饰横线、首行不缩进、与下段同页；</li>
 *   <li>小标题：12 磅粗体、与正文同字体、首行缩进 2 字符、与下段同页；</li>
 *   <li>表格：全网格 1.5 磅实线（{@code sz=12}）、10 磅字、段前段后 0.2 行、最小值 12 磅、无首行缩进、
 *       行不拆页（{@code cantSplit}）、首行重复表头（{@code tblHeader}）且表头段落强制 {@code keepNext} 与首行数据同页（杜绝页底孤立表头）、
 *       浅松绿底纹、垂直居中、数字右对齐；</li>
 *   <li>表后紧接段落段前 18 磅，不插空段；页脚居中标准 {@code PAGE} 页码；</li>
 *   <li>彻底剥离 Markdown 残留标记（{@code **}、{@code ##}、{@code `}）与 XML 1.0 非法控制字符。</li>
 * </ul>
 */
public final class TabularDdReportDocxBuilder {

    /** A4 纵向内容宽度（11906 - 2 * 1440 = 9026 twips）。 */
    private static final int CONTENT_WIDTH_TWIPS = 9026;
    private static final Pattern PURE_NUMERIC = Pattern.compile("^[+-]?[\\d,]+(?:\\.\\d+)?%?$");
    private static final Pattern MD_HEADING = Pattern.compile("(?m)^\\s*#{1,6}\\s+");
    private static final Pattern MD_BOLD_ITALIC = Pattern.compile("\\*{1,3}([^*\\r\\n]+)\\*{1,3}");
    private static final Pattern MD_CODE = Pattern.compile("`([^`\\r\\n]+)`");
    private static final Pattern MD_LINK = Pattern.compile("\\[([^\\]\\r\\n]+)\\]\\([^)\\r\\n]+\\)");

    private TabularDdReportDocxBuilder() {}

    public sealed interface Block permits HeadingBlock, ParagraphBlock, TableBlock {}

    public record HeadingBlock(String text) implements Block {}

    public record ParagraphBlock(String text, boolean keepNext) implements Block {
        public ParagraphBlock(String text) {
            this(text, false);
        }
    }

    public record TableBlock(List<String> headers, List<List<String>> rows, List<Integer> relativeWidths, List<String> rowShades) implements Block {
        public TableBlock(List<String> headers, List<List<String>> rows, List<Integer> relativeWidths) {
            this(headers, rows, relativeWidths, null);
        }
    }

    public record ReportDocument(String title, boolean english, List<Block> blocks) {}

    public static byte[] build(ReportDocument doc) throws IOException {
        String eastAsiaFont = doc.english() ? "Arial" : "楷体_GB2312";
        String bodyXml = buildDocumentXml(doc);
        String stylesXml = buildStylesXml(eastAsiaFont, doc.english());
        String footerXml = buildFooterXml(eastAsiaFont);

        ByteArrayOutputStream baos = new ByteArrayOutputStream(16_384);
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            writeEntry(zos, "[Content_Types].xml", CONTENT_TYPES_XML);
            writeEntry(zos, "_rels/.rels", ROOT_RELS_XML);
            writeEntry(zos, "word/_rels/document.xml.rels", DOC_RELS_XML);
            writeEntry(zos, "word/styles.xml", stylesXml);
            writeEntry(zos, "word/footer1.xml", footerXml);
            writeEntry(zos, "word/document.xml", bodyXml);
        }
        return baos.toByteArray();
    }

    /** 清理 Markdown 残留符号与 XML 1.0 非法字符，防止报告正文出现原始 ** 或 #。 */
    public static String cleanPlainText(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String s = raw.replace("\r\n", "\n").replace('\r', '\n');
        s = MD_HEADING.matcher(s).replaceAll("");
        s = MD_LINK.matcher(s).replaceAll("$1");
        // 循环剥离嵌套粗体/斜体与行内代码标记至不动点
        for (int i = 0; i < 4; i++) {
            String next = MD_BOLD_ITALIC.matcher(s).replaceAll("$1");
            next = MD_CODE.matcher(next).replaceAll("$1");
            if (next.equals(s)) break;
            s = next;
        }
        s = s.replace("**", "").replace("__", "");
        return stripXmlInvalid(s).trim();
    }

    private static String buildDocumentXml(ReportDocument doc) {
        StringBuilder sb = new StringBuilder(8192);
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n");
        sb.append("<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\" ")
                .append("xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">");
        sb.append("<w:body>");

        String title = cleanPlainText(doc.title());
        if (!title.isEmpty()) {
            sb.append("<w:p><w:pPr><w:pStyle w:val=\"Title\"/></w:pPr>")
                    .append(runXml(title, false, 0))
                    .append("</w:p>");
        }

        boolean afterTable = false;
        for (Block block : doc.blocks()) {
            if (block instanceof HeadingBlock hb) {
                String text = cleanPlainText(hb.text());
                if (text.isEmpty()) continue;
                sb.append("<w:p><w:pPr><w:pStyle w:val=\"Heading1\"/>");
                if (afterTable) {
                    sb.append("<w:spacing w:before=\"360\" w:after=\"360\" w:line=\"320\" w:lineRule=\"atLeast\"/>");
                }
                sb.append("</w:pPr>").append(runXml(text, false, 0)).append("</w:p>");
                afterTable = false;
            } else if (block instanceof ParagraphBlock pb) {
                String text = cleanPlainText(pb.text());
                if (text.isEmpty()) continue;
                String[] lines = text.split("\n");
                List<String> nonEmpty = new java.util.ArrayList<>();
                for (String line : lines) {
                    String trimmed = line.trim();
                    if (!trimmed.isEmpty()) nonEmpty.add(trimmed);
                }
                for (int li = 0; li < nonEmpty.size(); li++) {
                    String trimmed = nonEmpty.get(li);
                    sb.append("<w:p><w:pPr><w:pStyle w:val=\"Normal\"/>");
                    if (pb.keepNext() && li == nonEmpty.size() - 1) {
                        sb.append("<w:keepNext/>");
                    }
                    if (afterTable) {
                        sb.append("<w:spacing w:before=\"360\" w:after=\"360\" w:line=\"320\" w:lineRule=\"atLeast\"/>");
                    }
                    sb.append("</w:pPr>").append(runXml(trimmed, false, 0)).append("</w:p>");
                    afterTable = false;
                }
            } else if (block instanceof TableBlock tb) {
                if (tb.headers() == null || tb.headers().isEmpty()) continue;
                sb.append(buildTableXml(tb));
                afterTable = true;
            }
        }

        if (afterTable) {
            // OOXML 要求节尾表格后存在一个段落；显式给 1pt 零间距空段，避免 Word/LibreOffice 合成默认段落并溢出空白尾页
            sb.append("<w:p><w:pPr><w:spacing w:before=\"0\" w:after=\"0\" w:line=\"20\" w:lineRule=\"exact\"/>")
                    .append("<w:rPr><w:sz w:val=\"2\"/><w:szCs w:val=\"2\"/></w:rPr></w:pPr></w:p>");
        }

        sb.append("<w:sectPr>")
                .append("<w:footerReference w:type=\"default\" r:id=\"rId2\"/>")
                .append("<w:pgSz w:w=\"11906\" w:h=\"16838\"/>")
                .append("<w:pgMar w:top=\"1440\" w:right=\"1440\" w:bottom=\"1440\" w:left=\"1440\" w:header=\"851\" w:footer=\"992\" w:gutter=\"0\"/>")
                .append("</w:sectPr>");
        sb.append("</w:body></w:document>");
        return sb.toString();
    }

    private static String buildTableXml(TableBlock tb) {
        int colCount = tb.headers().size();
        int[] widths = computeColumnWidths(colCount, tb.relativeWidths());
        List<List<String>> rows = tb.rows() == null ? List.of() : tb.rows();
        boolean hasDataRows = !rows.isEmpty();

        StringBuilder sb = new StringBuilder(2048);
        sb.append("<w:tbl><w:tblPr>")
                .append("<w:tblW w:w=\"").append(CONTENT_WIDTH_TWIPS).append("\" w:type=\"dxa\"/>")
                .append("<w:tblLayout w:type=\"fixed\"/>")
                .append("<w:tblBorders>")
                .append("<w:top w:val=\"single\" w:sz=\"12\" w:space=\"0\" w:color=\"000000\"/>")
                .append("<w:left w:val=\"single\" w:sz=\"12\" w:space=\"0\" w:color=\"000000\"/>")
                .append("<w:bottom w:val=\"single\" w:sz=\"12\" w:space=\"0\" w:color=\"000000\"/>")
                .append("<w:right w:val=\"single\" w:sz=\"12\" w:space=\"0\" w:color=\"000000\"/>")
                .append("<w:insideH w:val=\"single\" w:sz=\"12\" w:space=\"0\" w:color=\"000000\"/>")
                .append("<w:insideV w:val=\"single\" w:sz=\"12\" w:space=\"0\" w:color=\"000000\"/>")
                .append("</w:tblBorders>")
                .append("<w:tblCellMar>")
                .append("<w:top w:w=\"60\" w:type=\"dxa\"/><w:left w:w=\"90\" w:type=\"dxa\"/>")
                .append("<w:bottom w:w=\"60\" w:type=\"dxa\"/><w:right w:w=\"90\" w:type=\"dxa\"/>")
                .append("</w:tblCellMar>")
                .append("</w:tblPr>");

        sb.append("<w:tblGrid>");
        for (int w : widths) {
            sb.append("<w:gridCol w:w=\"").append(w).append("\"/>");
        }
        sb.append("</w:tblGrid>");

        // Header row: tblHeader + cantSplit + keepNext on header cell paragraphs so header NEVER orphans at page bottom
        sb.append("<w:tr><w:trPr><w:tblHeader/><w:cantSplit/></w:trPr>");
        for (int i = 0; i < colCount; i++) {
            String h = cleanPlainText(tb.headers().get(i));
            if (h.isEmpty()) h = "-";
            sb.append(cellXml(h, widths[i], true, "E8EFEA", hasDataRows));
        }
        sb.append("</w:tr>");

        // Body rows
        for (int r = 0; r < rows.size(); r++) {
            List<String> row = rows.get(r);
            String shade = (tb.rowShades() != null && r < tb.rowShades().size()) ? tb.rowShades().get(r) : null;
            if ((shade == null || shade.isEmpty()) && r % 2 == 1) {
                shade = "F6FAF8"; // 极淡松绿斑马纹，克制清晰
            }
            sb.append("<w:tr><w:trPr><w:cantSplit/></w:trPr>");
            for (int c = 0; c < colCount; c++) {
                String val = (row != null && c < row.size()) ? cleanPlainText(row.get(c)) : "";
                if (val.isEmpty()) val = "—";
                sb.append(cellXml(val, widths[c], false, shade, false));
            }
            sb.append("</w:tr>");
        }
        sb.append("</w:tbl>");
        return sb.toString();
    }

    private static String cellXml(String text, int widthTwips, boolean header, String fillHex, boolean keepNext) {
        String singleLine = text.replace('\n', ' ').trim();
        if (singleLine.isEmpty()) singleLine = "—";
        String align = header ? "center" : (PURE_NUMERIC.matcher(singleLine).matches() ? "right" : "left");
        StringBuilder sb = new StringBuilder(256);
        sb.append("<w:tc><w:tcPr>")
                .append("<w:tcW w:w=\"").append(widthTwips).append("\" w:type=\"dxa\"/>");
        if (fillHex != null && !fillHex.isBlank()) {
            sb.append("<w:shd w:val=\"clear\" w:color=\"auto\" w:fill=\"").append(fillHex).append("\"/>");
        }
        sb.append("<w:vAlign w:val=\"center\"/>")
                .append("</w:tcPr>")
                .append("<w:p><w:pPr>")
                .append("<w:pStyle w:val=\"Normal\"/>");
        if (keepNext) {
            sb.append("<w:keepNext/>");
        }
        sb.append("<w:spacing w:before=\"0\" w:after=\"0\" w:beforeLines=\"20\" w:afterLines=\"20\" w:line=\"240\" w:lineRule=\"atLeast\"/>")
                .append("<w:ind w:firstLineChars=\"0\" w:firstLine=\"0\"/>")
                .append("<w:jc w:val=\"").append(align).append("\"/>")
                .append("</w:pPr>")
                .append(runXml(singleLine, header, 20))
                .append("</w:p></w:tc>");
        return sb.toString();
    }

    private static String runXml(String text, boolean bold, int szHalfPt) {
        StringBuilder sb = new StringBuilder();
        sb.append("<w:r>");
        if (bold || szHalfPt > 0) {
            sb.append("<w:rPr>");
            if (bold) sb.append("<w:b/>");
            if (szHalfPt > 0) {
                sb.append("<w:sz w:val=\"").append(szHalfPt).append("\"/>")
                        .append("<w:szCs w:val=\"").append(szHalfPt).append("\"/>");
            }
            sb.append("</w:rPr>");
        }
        sb.append("<w:t xml:space=\"preserve\">").append(escapeXml(text)).append("</w:t></w:r>");
        return sb.toString();
    }

    private static int[] computeColumnWidths(int colCount, List<Integer> rel) {
        int[] weights = new int[colCount];
        int sum = 0;
        for (int i = 0; i < colCount; i++) {
            int w = (rel != null && i < rel.size() && rel.get(i) != null && rel.get(i) > 0) ? rel.get(i) : 10;
            weights[i] = w;
            sum += w;
        }
        int[] out = new int[colCount];
        int allocated = 0;
        for (int i = 0; i < colCount; i++) {
            if (i == colCount - 1) {
                out[i] = Math.max(600, CONTENT_WIDTH_TWIPS - allocated);
            } else {
                out[i] = Math.max(600, (int) Math.floor((weights[i] / (double) sum) * CONTENT_WIDTH_TWIPS));
                allocated += out[i];
            }
        }
        return out;
    }

    private static String buildStylesXml(String eastAsiaFont, boolean english) {
        String langEa = english ? "en-US" : "zh-CN";
        return """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:docDefaults>
                    <w:rPrDefault>
                      <w:rPr>
                        <w:rFonts w:ascii="Arial" w:hAnsi="Arial" w:eastAsia="%s" w:cs="Arial"/>
                        <w:color w:val="000000"/>
                        <w:sz w:val="24"/>
                        <w:szCs w:val="24"/>
                        <w:lang w:val="en-US" w:eastAsia="%s"/>
                      </w:rPr>
                    </w:rPrDefault>
                    <w:pPrDefault>
                      <w:pPr>
                        <w:spacing w:before="0" w:after="360" w:line="320" w:lineRule="atLeast"/>
                        <w:snapToGrid w:val="0"/>
                        <w:kinsoku w:val="1"/>
                        <w:overflowPunct w:val="1"/>
                        <w:contextualSpacing w:val="0"/>
                      </w:pPr>
                    </w:pPrDefault>
                  </w:docDefaults>
                  <w:style w:type="paragraph" w:default="1" w:styleId="Normal">
                    <w:name w:val="Normal"/>
                    <w:qFormat/>
                    <w:pPr>
                      <w:spacing w:before="0" w:after="360" w:line="320" w:lineRule="atLeast"/>
                      <w:ind w:firstLineChars="200"/>
                      <w:jc w:val="both"/>
                      <w:snapToGrid w:val="0"/>
                      <w:kinsoku w:val="1"/>
                      <w:overflowPunct w:val="1"/>
                      <w:contextualSpacing w:val="0"/>
                    </w:pPr>
                    <w:rPr>
                      <w:rFonts w:ascii="Arial" w:hAnsi="Arial" w:eastAsia="%s" w:cs="Arial"/>
                      <w:color w:val="000000"/>
                      <w:sz w:val="24"/>
                      <w:szCs w:val="24"/>
                      <w:lang w:val="en-US" w:eastAsia="%s"/>
                    </w:rPr>
                  </w:style>
                  <w:style w:type="paragraph" w:styleId="Title">
                    <w:name w:val="Title"/>
                    <w:basedOn w:val="Normal"/>
                    <w:qFormat/>
                    <w:pPr>
                      <w:keepNext/>
                      <w:spacing w:before="0" w:after="360" w:line="320" w:lineRule="atLeast"/>
                      <w:ind w:firstLineChars="0" w:firstLine="0"/>
                      <w:jc w:val="center"/>
                      <w:snapToGrid w:val="0"/>
                      <w:kinsoku w:val="1"/>
                      <w:overflowPunct w:val="1"/>
                      <w:contextualSpacing w:val="0"/>
                    </w:pPr>
                    <w:rPr>
                      <w:rFonts w:ascii="Arial" w:hAnsi="Arial" w:eastAsia="%s" w:cs="Arial"/>
                      <w:b/>
                      <w:color w:val="000000"/>
                      <w:sz w:val="32"/>
                      <w:szCs w:val="32"/>
                      <w:lang w:val="en-US" w:eastAsia="%s"/>
                    </w:rPr>
                  </w:style>
                  <w:style w:type="paragraph" w:styleId="Heading1">
                    <w:name w:val="heading 1"/>
                    <w:basedOn w:val="Normal"/>
                    <w:qFormat/>
                    <w:pPr>
                      <w:keepNext/>
                      <w:spacing w:before="0" w:after="360" w:line="320" w:lineRule="atLeast"/>
                      <w:ind w:firstLineChars="200"/>
                      <w:jc w:val="both"/>
                      <w:snapToGrid w:val="0"/>
                      <w:kinsoku w:val="1"/>
                      <w:overflowPunct w:val="1"/>
                      <w:contextualSpacing w:val="0"/>
                    </w:pPr>
                    <w:rPr>
                      <w:rFonts w:ascii="Arial" w:hAnsi="Arial" w:eastAsia="%s" w:cs="Arial"/>
                      <w:b/>
                      <w:color w:val="000000"/>
                      <w:sz w:val="24"/>
                      <w:szCs w:val="24"/>
                      <w:lang w:val="en-US" w:eastAsia="%s"/>
                    </w:rPr>
                  </w:style>
                </w:styles>
                """.formatted(eastAsiaFont, langEa, eastAsiaFont, langEa, eastAsiaFont, langEa, eastAsiaFont, langEa);
    }

    private static String buildFooterXml(String eastAsiaFont) {
        return """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <w:ftr xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:p>
                    <w:pPr>
                      <w:jc w:val="center"/>
                      <w:ind w:firstLineChars="0" w:firstLine="0"/>
                    </w:pPr>
                    <w:fldSimple w:instr="PAGE">
                      <w:r>
                        <w:rPr>
                          <w:rFonts w:ascii="Arial" w:hAnsi="Arial" w:eastAsia="%s" w:cs="Arial"/>
                          <w:color w:val="000000"/>
                          <w:sz w:val="20"/>
                          <w:szCs w:val="20"/>
                        </w:rPr>
                        <w:t>1</w:t>
                      </w:r>
                    </w:fldSimple>
                  </w:p>
                </w:ftr>
                """.formatted(eastAsiaFont);
    }

    private static void writeEntry(ZipOutputStream zos, String name, String content) throws IOException {
        ZipEntry entry = new ZipEntry(name);
        zos.putNextEntry(entry);
        zos.write(content.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }

    private static String stripXmlInvalid(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        s.codePoints().forEach(cp -> {
            if (cp == 0x9 || cp == 0xA || cp == 0xD
                    || (cp >= 0x20 && cp <= 0xD7FF)
                    || (cp >= 0xE000 && cp <= 0xFFFD)
                    || (cp >= 0x10000 && cp <= 0x10FFFF)) {
                sb.appendCodePoint(cp);
            }
        });
        return sb.toString();
    }

    private static String escapeXml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    private static final String CONTENT_TYPES_XML = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
              <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
              <Default Extension="xml" ContentType="application/xml"/>
              <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
              <Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/>
              <Override PartName="/word/footer1.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.footer+xml"/>
            </Types>
            """;

    private static final String ROOT_RELS_XML = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
            </Relationships>
            """;

    private static final String DOC_RELS_XML = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
              <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/footer" Target="footer1.xml"/>
            </Relationships>
            """;
}
