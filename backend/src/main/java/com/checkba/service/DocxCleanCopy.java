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
 * 去掉格式修订记录（{@code *PrChange}）与移动范围标记；段落标记被删的段落并进下一段（与 Word「接受所有修订」一致，
 * 合并后的段落用下一段的段落属性，见 {@link #mergeDeletedParagraphMarks}）；
 * 表格里被删的行、被删的单元格（{@code w:cellDel}）整行/整格去掉，空出来的网格列一并去掉；
 * 单元格纵向合并修订（{@code w:cellMerge}）按修订后的状态落成 {@code w:vMerge}。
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
        // 先处理表格行/单元格级修订：要用原始网格算列号，之后的通用循环会把剩下的记号剥掉
        for (Element tbl : elements(root, "tbl")) {
            if (attached(tbl, root)) acceptCellRevisions(tbl, revisions);
        }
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
                // 段落标记 / 行的修订记号：插入的直接接受；删除的段落标记见 mergeDeletedParagraphMarks
                if (DROP_WITH_CONTENT.contains(local)) markDeletedMark(el);
                parent.removeChild(el);
            } else if (DROP_WITH_CONTENT.contains(local)) {
                revisions[0]++;
                parent.removeChild(el);
            } else if (UNWRAP.contains(local)) {
                revisions[0]++;
                while (el.getFirstChild() != null) parent.insertBefore(el.getFirstChild(), el);
                parent.removeChild(el);
            } else if ("cellDel".equals(local) && parent.getParentNode() instanceof Element tc
                    && "tc".equals(tc.getLocalName()) && tc.getParentNode() != null) {
                // acceptCellRevisions 认不出所在表格结构的单元格：至少把格去掉，不让删掉的内容留下
                revisions[0]++;
                tc.getParentNode().removeChild(tc);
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
        mergeDeletedParagraphMarks(root, revisions);
    }

    /** 段落之间可以夹着、不算内容的标记；遇到别的（表格、内容控件）就不跨过去合并。 */
    private static final Set<String> BETWEEN_PARAGRAPHS = Set.of("bookmarkStart", "bookmarkEnd", "permStart", "permEnd", "proofErr");

    /**
     * 段落标记被删（{@code w:pPr/w:rPr/w:del}）= 这一段与下一段合成一段（ECMA-376 17.13.5.15：内容「combined with the
     * following paragraph」）。做法：本段除 {@code w:pPr} 外的内容挪到下一段开头，本段连同它的段落属性去掉——
     * 段落属性属于段落标记，被删的标记带着自己的属性一起走，留下的是下一段的标记与属性。按文档顺序处理，
     * 连续几段的标记都被删时会一路并到最后那一段。下面各条都与 Word 16 的「接受所有修订」逐一对照过
     * （夹具 {@code docx/clean-copy-word/w2388-*}）：
     * <ul>
     * <li>本段的段落属性里带分节符（{@code w:pPr/w:sectPr}）：照样合并，这个分节符随本段的段落属性一起去掉；空段也一样；</li>
     * <li>下一个块是表格：内容并进表格第一行第一格的第一个段落（见 {@link #firstCellParagraph}）；</li>
     * <li>本段是单元格里的最后一段：Word 会跨过单元格边界把后面的格并进来（两格变一格），这里<b>不</b>这样做——
     *     段落原样留下、内容不丢，与 Word 的结果不同，是有意的保守处理；</li>
     * <li>其他没有可并的下一段的情形（后面紧跟内容控件等）：空段且容器里还有别的段落就去掉，否则原样保留
     *     （单元格至少要有一个段落）。</li>
     * </ul>
     */
    private static void mergeDeletedParagraphMarks(Element root, int[] revisions) {
        for (Element p : elements(root, "p")) {
            if (!"1".equals(p.getUserData("awd-deleted-mark")) || !attached(p, root)) continue;
            Node parent = p.getParentNode();
            // 接受的段落标记删除都记一处修订，无论最后合并、去掉还是保留
            revisions[0]++;
            Element next = nextParagraph(p);
            if (next != null) {
                // 插在下一段第一个非 pPr 的元素前（跳过空白、注释），保证 pPr 仍是第一个子元素
                Node anchor = null;
                for (Node c = next.getFirstChild(); c != null; c = c.getNextSibling()) {
                    if (c instanceof Element e && !(W.equals(e.getNamespaceURI()) && "pPr".equals(e.getLocalName()))) {
                        anchor = e;
                        break;
                    }
                }
                for (Node c = p.getFirstChild(); c != null; ) {
                    Node following = c.getNextSibling();
                    if (!(c instanceof Element e && W.equals(e.getNamespaceURI()) && "pPr".equals(e.getLocalName()))) {
                        next.insertBefore(c, anchor);
                    }
                    c = following;
                }
                parent.removeChild(p);
            } else if (!hasContent(p) && parent instanceof Element container && children(container, "p").size() > 1) {
                parent.removeChild(p);
            }
        }
    }

    private static Element nextParagraph(Element p) {
        for (Node n = p.getNextSibling(); n != null; n = n.getNextSibling()) {
            if (!(n instanceof Element e)) continue;
            if (!W.equals(e.getNamespaceURI())) return null;
            if ("p".equals(e.getLocalName())) return e;
            if ("tbl".equals(e.getLocalName())) return firstCellParagraph(e);
            if (!BETWEEN_PARAGRAPHS.contains(e.getLocalName())) return null;
        }
        return null;
    }

    /**
     * 段落标记被删、后面紧跟表格时 Word 把内容并进的段落：第一行第一格的第一个段落（行、格可以包在内容控件里）。
     * 拿不准的情形返回 null，走保守处理（不合并）：第一格是纵向合并的续接格（它的字不显示；acceptCellRevisions
     * 已把第一行的孤立续接格改成起点，这里只是兜底）、第一格的第一个块不是段落（比如嵌套表格或内容控件）、表格没有行或格。
     */
    private static Element firstCellParagraph(Element tbl) {
        List<Element> rows = effective(tbl, "tr");
        if (rows.isEmpty()) return null;
        List<Element> cells = effective(rows.get(0), "tc");
        if (cells.isEmpty() || "".equals(vMergeOf(cells.get(0)))) return null;
        for (Node n = cells.get(0).getFirstChild(); n != null; n = n.getNextSibling()) {
            if (!(n instanceof Element e) || !W.equals(e.getNamespaceURI())) continue;
            if ("tcPr".equals(e.getLocalName()) || BETWEEN_PARAGRAPHS.contains(e.getLocalName())) continue;
            return "p".equals(e.getLocalName()) ? e : null;
        }
        return null;
    }

    /** tcPr 里排在 vMerge 之后的子元素（ECMA-376 CT_TcPr 顺序），新建 vMerge 时插在它们前面。 */
    private static final Set<String> AFTER_VMERGE = Set.of("tcBorders", "shd", "noWrap", "tcMar", "textDirection",
            "tcFitText", "vAlign", "hideMark", "headers", "cellIns", "cellDel", "cellMerge", "tcPrChange");

    /** 表格行、单元格外面可以包的结构（内容控件、自定义 XML）：找有效的行/格时穿过它们，但不进嵌套表格。 */
    private static final Set<String> WRAPPERS = Set.of("sdt", "sdtContent", "customXml");

    /** parent 下有效的 local 子元素（穿过 WRAPPERS）。 */
    private static List<Element> effective(Element parent, String local) {
        List<Element> out = new ArrayList<>();
        for (Node c = parent.getFirstChild(); c != null; c = c.getNextSibling()) {
            if (!(c instanceof Element e) || !W.equals(e.getNamespaceURI())) continue;
            if (local.equals(e.getLocalName())) out.add(e);
            else if (WRAPPERS.contains(e.getLocalName())) out.addAll(effective(e, local));
        }
        return out;
    }

    /** 每个单元格的起始网格列（算 gridBefore 与 gridSpan）。 */
    private static Map<Element, Integer> startColumns(List<Element> rows) {
        Map<Element, Integer> start = new java.util.HashMap<>();
        for (Element row : rows) {
            int col = intProp(row, "trPr", "gridBefore", 0);
            for (Element cell : effective(row, "tc")) {
                start.put(cell, col);
                col += intProp(cell, "tcPr", "gridSpan", 1);
            }
        }
        return start;
    }

    private static Element cellAt(Element row, int col, Map<Element, Integer> start) {
        for (Element c : effective(row, "tc")) {
            if (start.get(c) == col) return c;
        }
        return null;
    }

    /** null = 没有纵向合并；"restart" = 合并起点；"" = 续接上一格。 */
    private static String vMergeOf(Element cell) {
        List<Element> v = tcPrChildren(cell, "vMerge");
        if (v.isEmpty()) return null;
        return "restart".equals(v.get(0).getAttributeNS(W, "val")) ? "restart" : "";
    }

    /** 每个格所在纵向合并区的首格（不在合并区里的格就是它自己）。 */
    private static Map<Element, Element> mergeHeads(List<Element> rows, Map<Element, Integer> start) {
        Map<Element, Element> head = new java.util.HashMap<>();
        for (int r = 0; r < rows.size(); r++) {
            for (Element cell : effective(rows.get(r), "tc")) {
                Element above = "".equals(vMergeOf(cell)) && r > 0 ? cellAt(rows.get(r - 1), start.get(cell), start) : null;
                head.put(cell, above != null ? head.get(above) : cell);
            }
        }
        return head;
    }

    /**
     * 单元格级修订，按这个顺序做，后一步只看前一步留下的表：
     * <ol>
     * <li>被删的行（{@code w:trPr/w:del}）整行去掉——先去掉，免得后面的合并把被删行里的字挪到留下的格里；</li>
     * <li>被删的格（{@code w:cellDel}）整格去掉，去空的行、去空的表一并去掉，所有留下的格都不再占用的网格列从
     *     {@code w:tblGrid} 去掉，固定表宽同步减去；</li>
     * <li>{@code w:cellMerge} 按修订后的纵向合并状态改写 {@code w:vMerge}（ECMA-376 17.13.5.3，vMerge=rest/cont 是修订后的
     *     状态，vMergeOrig 是原状态）；</li>
     * <li>检查纵向合并链：续接格正上方必须是同一合并区的格，删行删格把合并区打断、或把别的格挪到正上方时，
     *     这个续接格改成新的合并起点，不让它接到不相干的格上，也不让它的字被藏起来。</li>
     * </ol>
     * 包在内容控件里的行和格照样算（{@link #effective}），嵌套表格各自处理。
     */
    private static void acceptCellRevisions(Element tbl, int[] revisions) {
        List<Element> rows = effective(tbl, "tr");
        int effectiveRowsBefore = rows.size();
        // 原本就没有单元格的行（不规范，但不是修订造成的）不动
        Set<Element> emptyBefore = new java.util.HashSet<>();
        for (Element row : rows) if (effective(row, "tc").isEmpty()) emptyBefore.add(row);
        Map<Element, Element> head = mergeHeads(rows, startColumns(rows));
        for (Element row : rows) {
            boolean deletedRow = false;
            for (Element trPr : children(row, "trPr")) deletedRow |= !children(trPr, "del").isEmpty();
            if (deletedRow) {
                revisions[0]++;
                row.getParentNode().removeChild(row);
            }
        }
        rows = effective(tbl, "tr");
        Set<Integer> kept = new java.util.HashSet<>();
        Set<Integer> gone = new java.util.TreeSet<>(Collections.reverseOrder());
        List<Element> deleted = new ArrayList<>();
        for (Element row : rows) {
            int col = 0;
            for (int i = intProp(row, "trPr", "gridBefore", 0); i > 0; i--) kept.add(col++);
            for (Element cell : effective(row, "tc")) {
                boolean del = !tcPrChildren(cell, "cellDel").isEmpty();
                if (del) deleted.add(cell);
                for (int span = intProp(cell, "tcPr", "gridSpan", 1); span > 0; span--) (del ? gone : kept).add(col++);
            }
            for (int i = intProp(row, "trPr", "gridAfter", 0); i > 0; i--) kept.add(col++);
        }
        boolean removedAny = rows.size() < effectiveRowsBefore;
        for (Element cell : deleted) {
            revisions[0]++;
            removedAny = true;
            cell.getParentNode().removeChild(cell);
        }
        for (Element row : rows) {
            if (effective(row, "tc").isEmpty() && !emptyBefore.contains(row)) row.getParentNode().removeChild(row);
        }
        rows = effective(tbl, "tr");
        if (rows.isEmpty() && removedAny) {
            tbl.getParentNode().removeChild(tbl);
            return;
        }
        gone.removeAll(kept);
        removeGridColumns(tbl, gone);

        Map<Element, Integer> start = startColumns(rows);
        for (int r = 0; r < rows.size(); r++) {
            for (Element cell : effective(rows.get(r), "tc")) {
                for (Element merge : tcPrChildren(cell, "cellMerge")) {
                    Element tcPr = (Element) merge.getParentNode();
                    String vMerge = merge.getAttributeNS(W, "vMerge");
                    Element oldHead = head.get(cell);
                    Element newHead = cell;
                    if ("rest".equals(vMerge)) {
                        setVMerge(tcPr, "restart");
                    } else if ("cont".equals(vMerge)) {
                        Element origin = mergeOrigin(rows, r, start.get(cell), start);
                        if (origin != null) {
                            setVMerge(tcPr, null);
                            // 首格自己没写纵向合并（ECMA 例子就是这样）：它成为合并区的起点
                            if (vMergeOf(origin) == null) setVMerge(tcPr(origin), "restart");
                            newHead = head.get(origin);
                            if (hasContent(cell)) moveCellContent(cell, origin);
                        }
                        // 上面没有可接的格：不合并，格里的字照常显示
                    } else if (merge.hasAttributeNS(W, "vMergeOrig")) {
                        // 修订后不再纵向合并（拆分）：它自己换一个新的合并区标识，原合并区里它下面的格就接不上它，
                        // 由下面的合并链检查把第一个改成新起点——它原本是合并起点时也一样
                        for (Element v : children(tcPr, "vMerge")) tcPr.removeChild(v);
                        head.put(cell, cell.getOwnerDocument().createElementNS(W, "w:splitMarker"));
                        oldHead = null;
                    }
                    // 它自己和下面原来跟它同一合并区的格，改记到新的合并区
                    for (int k = r; oldHead != null && k < rows.size(); k++) {
                        Element below = cellAt(rows.get(k), start.get(cell), start);
                        if (below == null || head.get(below) != oldHead) break;
                        head.put(below, newHead);
                    }
                    revisions[0]++;
                    tcPr.removeChild(merge);
                }
            }
        }

        for (int r = 0; r < rows.size(); r++) {
            for (Element cell : effective(rows.get(r), "tc")) {
                if (!"".equals(vMergeOf(cell))) continue;
                Element above = r > 0 ? cellAt(rows.get(r - 1), start.get(cell), start) : null;
                if (above != null && head.get(above) == head.get(cell)) continue;
                setVMerge(tcPr(cell), "restart");
                // 原合并区里它下面的格改接到它
                Element old = head.get(cell);
                for (int k = r; k < rows.size(); k++) {
                    Element below = cellAt(rows.get(k), start.get(cell), start);
                    if (below == null || head.get(below) != old) break;
                    head.put(below, cell);
                }
            }
        }
    }

    private static void removeGridColumns(Element tbl, Set<Integer> gone) {
        long removedWidth = 0;
        for (Element grid : children(tbl, "tblGrid")) {
            List<Element> cols = children(grid, "gridCol");
            for (int i : gone) {
                if (i >= cols.size()) continue;
                try {
                    removedWidth += Long.parseLong(cols.get(i).getAttributeNS(W, "w"));
                } catch (NumberFormatException ignored) {
                    // 没写宽度的网格列不影响表宽
                }
                grid.removeChild(cols.get(i));
            }
        }
        if (removedWidth > 0) {
            for (Element tblPr : children(tbl, "tblPr")) {
                for (Element w : children(tblPr, "tblW")) {
                    if (!"dxa".equals(w.getAttributeNS(W, "type"))) continue;
                    try {
                        long width = Long.parseLong(w.getAttributeNS(W, "w"));
                        w.setAttributeNS(W, "w:w", Long.toString(Math.max(0, width - removedWidth)));
                    } catch (NumberFormatException ignored) {
                        // 表宽写法不认识就不动
                    }
                }
            }
        }
    }

    private static List<Element> tcPrChildren(Element cell, String local) {
        List<Element> out = new ArrayList<>();
        for (Element pr : children(cell, "tcPr")) out.addAll(children(pr, local));
        return out;
    }

    private static Element tcPr(Element cell) {
        List<Element> existing = children(cell, "tcPr");
        if (!existing.isEmpty()) return existing.get(0);
        Element pr = cell.getOwnerDocument().createElementNS(W, "w:tcPr");
        cell.insertBefore(pr, cell.getFirstChild());
        return pr;
    }

    /** val 为 null = 续接上一格（{@code <w:vMerge/>}）。 */
    private static void setVMerge(Element tcPr, String val) {
        List<Element> existing = children(tcPr, "vMerge");
        Element v;
        if (!existing.isEmpty()) {
            v = existing.get(0);
        } else {
            v = tcPr.getOwnerDocument().createElementNS(W, "w:vMerge");
            Node before = tcPr.getFirstChild();
            while (before != null && !(before instanceof Element e && AFTER_VMERGE.contains(e.getLocalName()))) {
                before = before.getNextSibling();
            }
            tcPr.insertBefore(v, before);
        }
        if (val == null) v.removeAttributeNS(W, "val");
        else v.setAttributeNS(W, "w:val", val);
    }

    /** 同一网格列往上找，第一个不是「续接」的格就是合并区的首格。 */
    private static Element mergeOrigin(List<Element> rows, int row, int col, Map<Element, Integer> startCol) {
        for (int r = row - 1; r >= 0; r--) {
            Element above = cellAt(rows.get(r), col, startCol);
            if (above == null) return null;
            if (!"".equals(vMergeOf(above))) return above;
        }
        return null;
    }

    /**
     * 合并后被续接的格不显示自己的内容（Word 交互合并时把内容并进首格）。对外稿里不能留着看不见的文字，
     * 所以把它的段落挪到首格末尾，续接格只留一个空段落。
     */
    private static void moveCellContent(Element from, Element to) {
        for (Node c = from.getFirstChild(); c != null; ) {
            Node following = c.getNextSibling();
            if (!(c instanceof Element e && "tcPr".equals(e.getLocalName()))) to.appendChild(c);
            c = following;
        }
        from.appendChild(from.getOwnerDocument().createElementNS(W, "w:p"));
    }

    private static List<Element> children(Element parent, String local) {
        List<Element> out = new ArrayList<>();
        for (Node c = parent.getFirstChild(); c != null; c = c.getNextSibling()) {
            if (c instanceof Element e && W.equals(e.getNamespaceURI()) && local.equals(e.getLocalName())) out.add(e);
        }
        return out;
    }

    private static int intProp(Element parent, String props, String local, int fallback) {
        for (Element pr : children(parent, props)) {
            for (Element e : children(pr, local)) {
                try {
                    return Math.max(fallback, Math.min(63, Integer.parseInt(e.getAttributeNS(W, "val"))));
                } catch (NumberFormatException ignored) {
                    return fallback;
                }
            }
        }
        return fallback;
    }

    private static boolean attached(Node n, Element root) {
        while (n != null && n != root) n = n.getParentNode();
        return n == root;
    }

    private static void markDeletedMark(Element marker) {
        // 只有段落标记（w:pPr/w:rPr 里）的删除才合并段落
        Node rPr = marker.getParentNode();
        if (!(rPr instanceof Element r && "rPr".equals(r.getLocalName())
                && r.getParentNode() instanceof Element pPr && "pPr".equals(pPr.getLocalName()))) return;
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

    /** 不显示内容的元素：属性、范围标记，以及接受修订后会去掉的删除。 */
    private static final Set<String> INVISIBLE = Set.of("pPr", "rPr", "tcPr", "sdtPr", "sdtEndPr", "customXmlPr", "smartTagPr",
            "bookmarkStart", "bookmarkEnd", "proofErr", "permStart", "permEnd", "commentRangeStart", "commentRangeEnd",
            "commentReference", "lastRenderedPageBreak", "del", "moveFrom", "moveFromRangeStart", "moveFromRangeEnd",
            "moveToRangeStart", "moveToRangeEnd");
    /** 本身不算内容、要看里面有没有内容的容器。 */
    private static final Set<String> CONTAINERS = Set.of("p", "r", "ins", "moveTo", "hyperlink", "smartTag", "customXml",
            "sdt", "sdtContent");

    /**
     * 段落或单元格里有没有会显示的内容。按「排除」判断：除了属性、范围标记和删除，什么都算内容——
     * 符号（w:sym）、公式（m:oMath）、图、域、换行、嵌套表格……都不会被当成空的而丢掉或藏起来。
     */
    private static boolean hasContent(Element el) {
        for (Node c = el.getFirstChild(); c != null; c = c.getNextSibling()) {
            if (!(c instanceof Element e)) continue;
            boolean w = W.equals(e.getNamespaceURI());
            if (w && INVISIBLE.contains(e.getLocalName())) continue;
            if (w && CONTAINERS.contains(e.getLocalName())) {
                if (hasContent(e)) return true;
                continue;
            }
            return true;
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
