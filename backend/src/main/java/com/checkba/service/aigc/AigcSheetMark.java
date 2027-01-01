// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.aigc;

import org.apache.commons.compress.archivers.zip.ZipFile;
import org.w3c.dom.Attr;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

/** The visible label of a workbook: a last sheet that holds nothing else. The sheet that opens first stays the same. */
final class AigcSheetMark {

    private static final String WORKBOOK = "xl/workbook.xml", STRINGS = "xl/sharedStrings.xml";
    /** The user put something of their own on the sheet. */
    private static final Set<String> CONTENT = Set.of("drawing", "legacyDrawing", "tableParts", "oleObjects", "controls", "picture");

    private AigcSheetMark() {}

    static boolean on(ZipFile zip) throws Exception {
        return find(new AigcPackage(zip)) >= 0;
    }

    static byte[] add(ZipFile zip) throws Exception {
        AigcPackage file = new AigcPackage(zip);
        Element sheets = AigcVisibleMark.named(file.change(WORKBOOK).getDocumentElement(), "sheets");
        List<Element> all = AigcVisibleMark.children(sheets, "sheet");
        Element like = null;
        long id = 0;
        String name = AigcVisibleMark.TEXT;
        for (Element sheet : all) {
            id = Math.max(id, Long.parseLong(sheet.getAttribute("sheetId")));
            // A chart sheet is another kind of part.
            if (like == null && "worksheet".equals(file.doc(file.partOf(WORKBOOK, sheet)).getDocumentElement().getLocalName())) like = sheet;
        }
        for (int n = 2; taken(all, name); n++) name = AigcVisibleMark.TEXT + " (" + n + ")";
        if (like == null) return null;
        String ns = file.doc(file.partOf(WORKBOOK, like)).getDocumentElement().getNamespaceURI();
        byte[] part = ("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?><worksheet xmlns=\"" + ns + "\">"
                + "<cols><col min=\"1\" max=\"1\" width=\"18\" customWidth=\"1\"/></cols><sheetData><row r=\"1\"><c r=\"A1\" t=\"inlineStr\"><is><t>"
                + AigcVisibleMark.TEXT + "</t></is></c></row></sheetData></worksheet>").getBytes(StandardCharsets.UTF_8);
        Attr relation = AigcPackage.relationId(like);
        Element sheet = sheets.getOwnerDocument().createElementNS(like.getNamespaceURI(), like.getTagName());
        sheet.setAttribute("name", name);
        sheet.setAttribute("sheetId", String.valueOf(id + 1));
        sheet.setAttributeNS(relation.getNamespaceURI(), relation.getName(), file.addPart(WORKBOOK,
                file.freeName("xl/worksheets/sheet", ".xml"), part, file.relation(WORKBOOK, relation.getValue())));
        sheets.appendChild(sheet);
        return file.write();
    }

    static byte[] remove(ZipFile zip) throws Exception {
        AigcPackage file = new AigcPackage(zip);
        int at = find(file);
        Element book = file.change(WORKBOOK).getDocumentElement();
        Element sheets = AigcVisibleMark.named(book, "sheets");
        List<Element> all = AigcVisibleMark.children(sheets, "sheet");
        // A workbook needs a sheet that can be seen.
        if (all.stream().filter(s -> s.getAttribute("state").isEmpty() || "visible".equals(s.getAttribute("state"))).count() < 2) return null;
        Element sheet = all.get(at);
        Element relation = file.relation(WORKBOOK, AigcPackage.relationId(sheet).getValue());
        file.drop(AigcPackage.target(WORKBOOK, relation));
        file.change(AigcPackage.rels(WORKBOOK));
        relation.getParentNode().removeChild(relation);
        sheets.removeChild(sheet);
        // Both count sheets by position.
        for (Element names : AigcVisibleMark.children(book, "definedNames")) {
            for (Element name : AigcVisibleMark.children(names)) {
                if (!name.hasAttribute("localSheetId")) continue;
                int scope = Integer.parseInt(name.getAttribute("localSheetId"));
                if (scope == at) names.removeChild(name);
                else if (scope > at) name.setAttribute("localSheetId", String.valueOf(scope - 1));
            }
            if (AigcVisibleMark.children(names).isEmpty()) book.removeChild(names);
        }
        for (Element views : AigcVisibleMark.children(book, "bookViews")) {
            for (Element view : AigcVisibleMark.children(views)) {
                for (String tab : new String[]{"activeTab", "firstSheet"}) {
                    if (!view.hasAttribute(tab)) continue;
                    int open = Integer.parseInt(view.getAttribute(tab));
                    if (open >= at) view.setAttribute(tab, String.valueOf(Math.max(0, open - 1)));
                }
            }
        }
        return file.write();
    }

    private static boolean taken(List<Element> sheets, String name) {
        return sheets.stream().anyMatch(s -> name.equalsIgnoreCase(s.getAttribute("name")));
    }

    /** Position of our sheet, -1 when there is none. */
    private static int find(AigcPackage file) throws Exception {
        List<Element> all = AigcVisibleMark.children(AigcVisibleMark.named(file.doc(WORKBOOK).getDocumentElement(), "sheets"), "sheet");
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).getAttribute("name").startsWith(AigcVisibleMark.TEXT)
                    && onlyLabel(file, file.doc(file.partOf(WORKBOOK, all.get(i))))) return i;
        }
        return -1;
    }

    private static boolean onlyLabel(AigcPackage file, Document sheet) throws Exception {
        Element root = sheet.getDocumentElement();
        if (!"worksheet".equals(root.getLocalName())) return false;
        String found = null;
        for (Element part : AigcVisibleMark.children(root)) {
            if (CONTENT.contains(part.getLocalName())) return false;
            if (!"sheetData".equals(part.getLocalName())) continue;
            for (Element row : AigcVisibleMark.children(part)) {
                for (Element cell : AigcVisibleMark.children(row)) {
                    // Editors write the styled but empty cells as well.
                    if (AigcVisibleMark.children(cell).isEmpty()) continue;
                    if (found != null || !AigcVisibleMark.children(cell, "f").isEmpty()) return false;
                    found = text(file, cell);
                }
            }
        }
        return AigcVisibleMark.TEXT.equals(found);
    }

    private static String text(AigcPackage file, Element cell) throws Exception {
        if (!"s".equals(cell.getAttribute("t"))) return cell.getTextContent();
        int index = Integer.parseInt(cell.getTextContent().trim());
        return AigcVisibleMark.children(file.doc(STRINGS).getDocumentElement(), "si").get(index).getTextContent();
    }
}
