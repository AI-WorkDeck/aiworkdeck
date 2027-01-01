// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.aigc;

import org.apache.commons.compress.archivers.zip.ZipFile;
import org.w3c.dom.Attr;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** One change to a pptx or xlsx file: parts read so far, parts to write, parts to leave out. */
final class AigcPackage {

    private static final String TYPES = "[Content_Types].xml";

    final ZipFile zip;
    private final Map<String, Document> docs = new LinkedHashMap<>();
    private final Set<String> changed = new HashSet<>(), dropped = new HashSet<>();
    private final Map<String, byte[]> added = new LinkedHashMap<>();

    AigcPackage(ZipFile zip) {
        this.zip = zip;
    }

    Document doc(String part) throws Exception {
        Document doc = docs.get(part);
        if (doc == null) docs.put(part, doc = AigcFileMark.parse(AigcFileMark.part(zip, part, AigcVisibleMark.MAX_DOCUMENT)));
        return doc;
    }

    Document change(String part) throws Exception {
        changed.add(part);
        return doc(part);
    }

    boolean has(String part) {
        return zip.getEntry(part) != null;
    }

    static String rels(String part) {
        int slash = part.lastIndexOf('/');
        return part.substring(0, slash + 1) + "_rels/" + part.substring(slash + 1) + ".rels";
    }

    /** The relationship {@code id} of {@code part}. */
    Element relation(String part, String id) throws Exception {
        for (Element rel : AigcVisibleMark.children(doc(rels(part)).getDocumentElement())) {
            if (id.equals(rel.getAttribute("Id"))) return rel;
        }
        throw new IOException("no relationship");
    }

    /** Zip name a relationship of {@code part} points to. */
    static String target(String part, Element relation) {
        String target = relation.getAttribute("Target");
        if (target.startsWith("/")) return target.substring(1);
        return Path.of("/" + part).getParent().resolve(target).normalize().toString().replace('\\', '/').replaceFirst("^([A-Za-z]:)?/", "");
    }

    /** The part an element such as {@code <sheet r:id="…">} stands for. */
    String partOf(String part, Element element) throws Exception {
        return target(part, relation(part, relationId(element).getValue()));
    }

    /** The {@code r:id} attribute, whatever its prefix, transitional or strict. */
    static Attr relationId(Element element) throws IOException {
        NamedNodeMap all = element.getAttributes();
        for (int i = 0; i < all.getLength(); i++) {
            Attr a = (Attr) all.item(i);
            if ("id".equals(a.getLocalName()) && a.getNamespaceURI() != null && a.getNamespaceURI().endsWith("/relationships")) return a;
        }
        throw new IOException("no relationship id");
    }

    /** Adds a part next to {@code like} and links it from {@code owner} the same way; returns the relationship id. */
    String addPart(String owner, String name, byte[] data, Element like) throws Exception {
        Document rels = change(rels(owner));
        String id = AigcFileMark.freeId(rels);
        Element rel = (Element) like.cloneNode(true);
        String part = target(owner, like);
        String type = contentType(part);
        rel.setAttribute("Id", id);
        rel.setAttribute("Target", "/" + name);
        rels.getDocumentElement().appendChild(rel);
        Document types = change(TYPES);
        Element override = types.createElementNS(types.getDocumentElement().getNamespaceURI(), AigcFileMark.qualified(types, "Override"));
        override.setAttribute("PartName", "/" + name);
        override.setAttribute("ContentType", type);
        types.getDocumentElement().appendChild(override);
        added.put(name, data);
        return id;
    }

    void addFile(String name, byte[] data) {
        added.put(name, data);
    }

    String freeName(String before, String after) {
        int n = 1;
        while (has(before + n + after)) n++;
        return before + n + after;
    }

    private String contentType(String part) throws Exception {
        for (Element e : AigcVisibleMark.children(doc(TYPES).getDocumentElement(), "Override")) {
            if (("/" + part).equalsIgnoreCase(e.getAttribute("PartName"))) return e.getAttribute("ContentType");
        }
        throw new IOException("no content type");
    }

    /** Leaves a part, its relationships and its content type out. */
    void drop(String part) throws Exception {
        dropped.add(part);
        dropped.add(rels(part));
        Element types = change(TYPES).getDocumentElement();
        for (Element e : AigcVisibleMark.children(types, "Override")) {
            if (("/" + part).equalsIgnoreCase(e.getAttribute("PartName"))) types.removeChild(e);
        }
    }

    byte[] write() throws Exception {
        Map<String, byte[]> parts = new LinkedHashMap<>();
        for (Map.Entry<String, Document> e : docs.entrySet()) {
            if (changed.contains(e.getKey())) parts.put(e.getKey(), AigcFileMark.serialize(e.getValue()));
        }
        parts.putAll(added);
        return AigcFileMark.rewrite(zip, parts, dropped);
    }
}
