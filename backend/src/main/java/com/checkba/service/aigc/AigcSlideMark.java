// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.aigc;

import org.apache.commons.compress.archivers.zip.ZipFile;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFPictureShape;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.w3c.dom.Attr;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import java.awt.geom.AffineTransform;
import java.awt.geom.Rectangle2D;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The visible label of a presentation: a small text box in a corner of the first slide that holds nothing yet, so it
 * covers no content. With all four corners taken it gets a last slide of its own.
 */
final class AigcSlideMark {

    private static final String PRESENTATION = "ppt/presentation.xml";
    private static final String A = "http://schemas.openxmlformats.org/drawingml/2006/main";
    /** Shapes; the other children of the tree describe the tree. */
    private static final Set<String> SHAPES = Set.of("sp", "pic", "graphicFrame", "grpSp", "cxnSp", "contentPart", "AlternateContent");
    private static final int EMU = 12700;

    private AigcSlideMark() {}

    /** Where the label is: its slide (position in the list) and shape. */
    private record Found(int slide, Element shape) {}

    static boolean on(ZipFile zip) throws Exception {
        return find(new AigcPackage(zip)) != null;
    }

    static byte[] add(ZipFile zip, byte[] bytes) throws Exception {
        AigcPackage file = new AigcPackage(zip);
        List<Element> slides = slides(file);
        if (slides.isEmpty()) return null;
        String first = file.partOf(PRESENTATION, slides.get(0));
        Rectangle2D page, corner;
        try (XMLSlideShow show = new XMLSlideShow(new ByteArrayInputStream(bytes))) {
            page = new Rectangle2D.Double(0, 0, show.getPageSize().getWidth(), show.getPageSize().getHeight());
            corner = freeCorner(show.getSlides().get(0), page);
        }
        if (corner == null) {
            addSlide(file, slides, first, page);
            return file.write();
        }
        Document slide = file.change(first);
        Element tree = tree(slide);
        Element shape = (Element) slide.importNode(AigcFileMark.parse(box(slide.getDocumentElement().getNamespaceURI(),
                drawing(slide), freeShapeId(tree), corner, scale(page), 10)).getDocumentElement(), true);
        // On top of a full-page background; an empty page has nothing yet, so what comes later is drawn over the box.
        List<Element> end = AigcVisibleMark.children(tree, "extLst");
        tree.insertBefore(shape, end.isEmpty() ? null : end.get(0));
        return file.write();
    }

    static byte[] remove(ZipFile zip) throws Exception {
        AigcPackage file = new AigcPackage(zip);
        Found found = find(file);
        List<Element> slides = slides(file);
        Element entry = slides.get(found.slide());
        String part = file.partOf(PRESENTATION, entry);
        if (slides.size() == 1 || !ownSlide(found, slides)) {
            file.change(part);
            found.shape().getParentNode().removeChild(found.shape());
            return file.write();
        }
        Document presentation = file.change(PRESENTATION);
        String id = entry.getAttribute("id");
        Element relation = file.relation(PRESENTATION, AigcPackage.relationId(entry).getValue());
        file.change(AigcPackage.rels(PRESENTATION));
        relation.getParentNode().removeChild(relation);
        // The notes page an editor may have added belongs to the slide.
        for (Element rel : AigcVisibleMark.children(file.doc(AigcPackage.rels(part)).getDocumentElement())) {
            if (rel.getAttribute("Type").endsWith("/notesSlide")) file.drop(AigcPackage.target(part, rel));
        }
        file.drop(part);
        // In the list, and in the sections PowerPoint keeps in an extension.
        NodeList all = presentation.getElementsByTagNameNS("*", "sldId");
        for (int i = all.getLength() - 1; i >= 0; i--) {
            Element e = (Element) all.item(i);
            if (id.equals(e.getAttribute("id"))) e.getParentNode().removeChild(e);
        }
        return file.write();
    }

    // ---------------------------------------------------------------- finding it

    private static Found find(AigcPackage file) throws Exception {
        List<Element> slides = slides(file);
        for (int i : new int[]{0, slides.size() - 1}) {
            if (i < 0) continue;
            for (Element shape : AigcVisibleMark.children(tree(file.doc(file.partOf(PRESENTATION, slides.get(i)))), "sp")) {
                if (isLabel(shape)) return new Found(i, shape);
            }
        }
        // The first slide may have been moved since.
        for (int i = 1; i < slides.size() - 1; i++) {
            for (Element shape : AigcVisibleMark.children(tree(file.doc(file.partOf(PRESENTATION, slides.get(i)))), "sp")) {
                if (isLabel(shape)) return new Found(i, shape);
            }
        }
        return null;
    }

    private static boolean isLabel(Element shape) throws IOException {
        Element name = AigcVisibleMark.named(AigcVisibleMark.named(shape, "nvSpPr"), "cNvPr");
        List<Element> text = AigcVisibleMark.children(shape, "txBody");
        return AigcVisibleMark.TEXT.equals(name.getAttribute("name")) && !text.isEmpty()
                && AigcVisibleMark.TEXT.equals(text.get(0).getTextContent().strip());
    }

    /** A last slide with nothing but the label is one we added. */
    private static boolean ownSlide(Found found, List<Element> slides) {
        return found.slide() == slides.size() - 1
                && AigcVisibleMark.children(found.shape().getParentNode()).stream().filter(e -> SHAPES.contains(e.getLocalName())).count() == 1;
    }

    private static List<Element> slides(AigcPackage file) throws Exception {
        List<Element> lists = AigcVisibleMark.children(file.doc(PRESENTATION).getDocumentElement(), "sldIdLst");
        return lists.isEmpty() ? List.of() : AigcVisibleMark.children(lists.get(0), "sldId");
    }

    private static Element tree(Document slide) throws IOException {
        return AigcVisibleMark.named(AigcVisibleMark.named(slide.getDocumentElement(), "cSld"), "spTree");
    }

    // ---------------------------------------------------------------- a place for it

    /** Bottom right first: the usual place of a source line. null = something is in every corner. */
    private static Rectangle2D freeCorner(XSLFSlide slide, Rectangle2D page) {
        double k = scale(page), w = 78 * k, h = 18 * k, gap = 8 * k;
        List<Rectangle2D> taken = new ArrayList<>();
        for (XSLFShape shape : slide.getShapes()) {
            if (shape instanceof XSLFTextShape t && t.isPlaceholder() && t.getText().isBlank()) continue;
            if (!occupy(taken, shape, page)) return null;
        }
        // Logos and lines of the layout and the master; their placeholders are not shown.
        if (slide.getFollowMasterGraphics()) {
            List<XSLFShape> behind = new ArrayList<>(slide.getSlideLayout().getShapes());
            if (slide.getSlideLayout().getFollowMasterGraphics()) behind.addAll(slide.getSlideMaster().getShapes());
            for (XSLFShape shape : behind) {
                if (!shape.isPlaceholder() && !occupy(taken, shape, page)) return null;
            }
        }
        double right = page.getWidth() - w - gap, bottom = page.getHeight() - h - gap;
        for (double[] at : new double[][]{{right, bottom}, {gap, bottom}, {right, gap}, {gap, gap}}) {
            Rectangle2D corner = new Rectangle2D.Double(at[0], at[1], w, h);
            if (taken.stream().noneMatch(corner::intersects)) return corner;
        }
        return null;
    }

    /** false = a shape without a known place. A plain full-page rectangle is a background; a picture is content. */
    private static boolean occupy(List<Rectangle2D> taken, XSLFShape shape, Rectangle2D page) {
        Rectangle2D at = shape.getAnchor();
        if (at == null) return false;
        double turned = shape instanceof org.apache.poi.sl.usermodel.PlaceableShape<?, ?> p ? p.getRotation() : 0;
        if (turned != 0) at = AffineTransform.getRotateInstance(Math.toRadians(turned), at.getCenterX(), at.getCenterY()).createTransformedShape(at).getBounds2D();
        boolean plain = shape instanceof XSLFTextShape t && t.getText().isBlank() && !(shape instanceof XSLFPictureShape);
        if (plain && at.getWidth() >= page.getWidth() * 0.95 && at.getHeight() >= page.getHeight() * 0.95) return true;
        // A line has no height; a rectangle without one touches nothing.
        taken.add(new Rectangle2D.Double(at.getX() - 1, at.getY() - 1, at.getWidth() + 2, at.getHeight() + 2));
        return true;
    }

    private static double scale(Rectangle2D page) {
        return Math.max(0.75, Math.min(page.getWidth(), page.getHeight()) / 540);
    }

    // ---------------------------------------------------------------- writing it

    private static void addSlide(AigcPackage file, List<Element> slides, String first, Rectangle2D page) throws Exception {
        Document like = file.doc(first);
        Element layout = null;
        for (Element rel : AigcVisibleMark.children(file.doc(AigcPackage.rels(first)).getDocumentElement())) {
            if (rel.getAttribute("Type").endsWith("/slideLayout")) layout = rel;
        }
        if (layout == null) throw new IOException("no layout");
        String p = like.getDocumentElement().getNamespaceURI(), a = drawing(like);
        double k = scale(page), w = 240 * k, h = 40 * k;
        String box = new String(box(p, a, 2, new Rectangle2D.Double((page.getWidth() - w) / 2, (page.getHeight() - h) / 2, w, h), k, 20), StandardCharsets.UTF_8);
        byte[] slide = ("<p:sld xmlns:p=\"" + p + "\" xmlns:a=\"" + a + "\" showMasterSp=\"0\"><p:cSld><p:bg><p:bgPr><a:solidFill><a:srgbClr val=\"FFFFFF\"/></a:solidFill><a:effectLst/></p:bgPr></p:bg>"
                + "<p:spTree><p:nvGrpSpPr><p:cNvPr id=\"1\" name=\"\"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/>" + box
                + "</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>").getBytes(StandardCharsets.UTF_8);

        String name = file.freeName("ppt/slides/slide", ".xml");
        Element last = slides.get(slides.size() - 1);
        Attr relation = AigcPackage.relationId(last);
        String linked = file.addPart(PRESENTATION, name, slide, file.relation(PRESENTATION, AigcPackage.relationId(slides.get(0)).getValue()));
        Document rels = AigcFileMark.parse(("<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"/>").getBytes(StandardCharsets.UTF_8));
        Element own = (Element) rels.importNode(layout, true);
        own.setAttribute("Id", "rId1");
        own.setAttribute("Target", "/" + AigcPackage.target(first, layout));
        rels.getDocumentElement().appendChild(own);
        file.addFile(AigcPackage.rels(name), AigcFileMark.serialize(rels));

        Document presentation = file.change(PRESENTATION);
        long id = 255;
        NodeList ids = presentation.getElementsByTagNameNS("*", "sldId");
        for (int i = 0; i < ids.getLength(); i++) id = Math.max(id, Long.parseLong(((Element) ids.item(i)).getAttribute("id")));
        Element entry = presentation.createElementNS(last.getNamespaceURI(), last.getTagName());
        entry.setAttribute("id", String.valueOf(id + 1));
        entry.setAttributeNS(relation.getNamespaceURI(), relation.getName(), linked);
        last.getParentNode().appendChild(entry);
        NodeList sections = presentation.getElementsByTagNameNS("*", "section");
        if (sections.getLength() > 0) {
            Element list = AigcVisibleMark.named(sections.item(sections.getLength() - 1), "sldIdLst");
            String prefix = list.getPrefix() == null ? "" : list.getPrefix() + ":";
            Element member = presentation.createElementNS(list.getNamespaceURI(), prefix + "sldId");
            member.setAttribute("id", String.valueOf(id + 1));
            list.appendChild(member);
        }
    }

    /** Dark grey on a white box: readable on any background (7:1). */
    private static byte[] box(String p, String a, int id, Rectangle2D at, double k, int points) {
        return ("<p:sp xmlns:p=\"" + p + "\" xmlns:a=\"" + a + "\"><p:nvSpPr><p:cNvPr id=\"" + id + "\" name=\"" + AigcVisibleMark.TEXT + "\"/><p:cNvSpPr txBox=\"1\"/><p:nvPr/></p:nvSpPr>"
                + "<p:spPr><a:xfrm><a:off x=\"" + emu(at.getX()) + "\" y=\"" + emu(at.getY()) + "\"/><a:ext cx=\"" + emu(at.getWidth()) + "\" cy=\"" + emu(at.getHeight()) + "\"/></a:xfrm>"
                + "<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom><a:solidFill><a:srgbClr val=\"FFFFFF\"/></a:solidFill><a:ln><a:noFill/></a:ln></p:spPr>"
                + "<p:txBody><a:bodyPr wrap=\"none\" lIns=\"0\" tIns=\"0\" rIns=\"0\" bIns=\"0\" anchor=\"ctr\"><a:noAutofit/></a:bodyPr><a:lstStyle/><a:p><a:pPr marL=\"0\" indent=\"0\" algn=\"ctr\"><a:lnSpc><a:spcPct val=\"100000\"/></a:lnSpc><a:spcBef><a:spcPts val=\"0\"/></a:spcBef><a:buNone/></a:pPr>"
                + "<a:r><a:rPr lang=\"zh-CN\" sz=\"" + Math.round(points * k * 100) + "\" b=\"0\"><a:solidFill><a:srgbClr val=\"595959\"/></a:solidFill></a:rPr><a:t>" + AigcVisibleMark.TEXT + "</a:t></a:r></a:p></p:txBody></p:sp>")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static long emu(double points) {
        return Math.round(points * EMU);
    }

    /** The drawing namespace of the file, transitional or strict. */
    private static String drawing(Document slide) {
        NodeList any = slide.getElementsByTagNameNS("*", "clrMapOvr");
        if (any.getLength() > 0) for (Element e : AigcVisibleMark.children(any.item(0))) return e.getNamespaceURI();
        return A;
    }

    private static int freeShapeId(Element tree) {
        int id = 1;
        NodeList all = tree.getElementsByTagNameNS("*", "cNvPr");
        for (int i = 0; i < all.getLength(); i++) id = Math.max(id, Integer.parseInt(((Element) all.item(i)).getAttribute("id")));
        return id + 1;
    }
}
