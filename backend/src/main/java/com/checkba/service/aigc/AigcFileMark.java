// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.aigc;

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.CRC32;

/**
 * Where the AIGC record sits inside a file, by format (GB 45438-2025 §6; places from TC260-PG-20258A for documents and
 * TC260-PG-20259A for images):
 * <ul>
 *   <li>docx / pptx / xlsx: custom document property {@code AIGC} (docProps/custom.xml);</li>
 *   <li>pdf: {@code /AIGC} in the document information dictionary;</li>
 *   <li>png: {@code TC260:AIGC} in the XMP packet (iTXt chunk).</li>
 * </ul>
 * The body of the file is never touched: zip entries are copied as they are, a PDF gets an incremental update, a PNG
 * one more chunk. A file that already has a record keeps it, the standard allows only one. Whatever cannot be marked
 * safely comes back byte for byte as it went in: the user's file matters more than the record.
 */
public final class AigcFileMark {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AigcFileMark.class);

    static final String KEY = "AIGC";
    private static final List<String> OOXML = List.of("docx", "pptx", "xlsx");

    private static final String TYPES_PART = "[Content_Types].xml";
    private static final String RELS_PART = "_rels/.rels";
    private static final String CUSTOM_PART = "docProps/custom.xml";
    private static final String TYPES_NS = "http://schemas.openxmlformats.org/package/2006/content-types";
    private static final String RELS_NS = "http://schemas.openxmlformats.org/package/2006/relationships";
    private static final String CUSTOM_REL =
            "http://schemas.openxmlformats.org/officeDocument/2006/relationships/custom-properties";
    private static final String CUSTOM_TYPE = "application/vnd.openxmlformats-officedocument.custom-properties+xml";
    private static final String CUSTOM_NS = "http://schemas.openxmlformats.org/officeDocument/2006/custom-properties";
    private static final String VT_NS = "http://schemas.openxmlformats.org/officeDocument/2006/docPropsVTypes";
    /** Format id of user-defined properties; property ids start at 2. */
    private static final String FMTID = "{D5CDD505-2E9C-101B-9397-08002B2CF9AE}";
    /** The three parts read here are small in any real file. */
    private static final int MAX_PART = 4 * 1024 * 1024;

    private static final String TC260_NS = "http://www.tc260.org.cn/ns/AIGC/1.0/";
    private static final String XMP_KEYWORD = "XML:com.adobe.xmp";
    private static final byte[] PNG_HEAD = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10};
    /** Signature + IHDR (length, type, 13 bytes, CRC): the record goes right after it. */
    private static final int PNG_AFTER_IHDR = 8 + 12 + 13;

    private AigcFileMark() {}

    public static boolean supports(String ext) {
        String e = norm(ext);
        return OOXML.contains(e) || "pdf".equals(e) || "png".equals(e);
    }

    /** {@code bytes} with the record in it; the same array when it has one already or cannot take one. */
    public static byte[] write(byte[] bytes, String ext, String record) {
        if (bytes == null || record == null || !supports(ext)) return bytes;
        String e = norm(ext);
        try {
            if (find(bytes, e) != null) return bytes;
            byte[] marked = switch (e) {
                case "pdf" -> writePdf(bytes, record);
                case "png" -> writePng(bytes, record);
                default -> writeOoxml(bytes, record);
            };
            if (record.equals(find(marked, e))) return marked;
            log.warn("[AIGC] record not readable after writing, file left as it was: {}", e);
        } catch (Exception ex) {
            log.warn("[AIGC] could not mark a {} file, left as it was: {}", e, ex.getClass().getSimpleName());
        }
        return bytes;
    }

    /** The record in the file, null when there is none or the file cannot be read. */
    public static String read(byte[] bytes, String ext) {
        if (bytes == null || !supports(ext)) return null;
        try {
            return find(bytes, norm(ext));
        } catch (Exception ex) {
            return null;
        }
    }

    private static String find(byte[] bytes, String ext) throws Exception {
        return switch (ext) {
            case "pdf" -> readPdf(bytes);
            case "png" -> readPng(bytes);
            default -> readOoxml(bytes);
        };
    }

    private static String norm(String ext) {
        return ext == null ? "" : ext.toLowerCase(Locale.ROOT);
    }

    // ---------------------------------------------------------------- docx / pptx / xlsx

    private static String readOoxml(byte[] bytes) throws Exception {
        try (ZipFile zip = open(bytes)) {
            String part = customPart(parse(part(zip, RELS_PART)));
            if (part == null || zip.getEntry(part) == null) return null;
            Element property = property(parse(part(zip, part)));
            return property == null ? null : property.getTextContent();
        }
    }

    private static byte[] writeOoxml(byte[] bytes, String record) throws Exception {
        try (ZipFile zip = open(bytes)) {
            Map<String, byte[]> changed = new LinkedHashMap<>();
            Document rels = parse(part(zip, RELS_PART));
            String target = customPart(rels);
            Document custom;
            if (target == null) {
                if (zip.getEntry(CUSTOM_PART) != null) throw new IOException("unlinked custom part");
                target = CUSTOM_PART;
                custom = builder().newDocument();
                Element root = custom.createElementNS(CUSTOM_NS, "Properties");
                root.setAttributeNS("http://www.w3.org/2000/xmlns/", "xmlns:vt", VT_NS);
                custom.appendChild(root);

                Element rel = rels.createElementNS(RELS_NS, qualified(rels, "Relationship"));
                rel.setAttribute("Id", freeId(rels));
                rel.setAttribute("Type", CUSTOM_REL);
                rel.setAttribute("Target", CUSTOM_PART);
                rels.getDocumentElement().appendChild(rel);
                changed.put(RELS_PART, serialize(rels));

                Document types = parse(part(zip, TYPES_PART));
                Element override = types.createElementNS(TYPES_NS, qualified(types, "Override"));
                override.setAttribute("PartName", "/" + CUSTOM_PART);
                override.setAttribute("ContentType", CUSTOM_TYPE);
                types.getDocumentElement().appendChild(override);
                changed.put(TYPES_PART, serialize(types));
            } else {
                custom = parse(part(zip, target));
                // The strict variant of the format uses other namespaces; mixing them makes Office report damage.
                if (!CUSTOM_NS.equals(custom.getDocumentElement().getNamespaceURI())) {
                    throw new IOException("other custom property namespace");
                }
            }
            addProperty(custom, record);
            changed.put(target, serialize(custom));
            return rewrite(zip, changed);
        }
    }

    private static void addProperty(Document custom, String record) {
        int pid = 1;
        NodeList all = custom.getElementsByTagNameNS(CUSTOM_NS, "property");
        for (int i = 0; i < all.getLength(); i++) {
            pid = Math.max(pid, Integer.parseInt(((Element) all.item(i)).getAttribute("pid")));
        }
        Element property = custom.createElementNS(CUSTOM_NS, qualified(custom, "property"));
        property.setAttribute("fmtid", FMTID);
        property.setAttribute("pid", String.valueOf(pid + 1));
        property.setAttribute("name", KEY);
        Element value = custom.createElementNS(VT_NS, "vt:lpwstr");
        value.setTextContent(record);
        property.appendChild(value);
        custom.getDocumentElement().appendChild(property);
    }

    private static Element property(Document custom) {
        NodeList all = custom.getElementsByTagNameNS("*", "property");
        for (int i = 0; i < all.getLength(); i++) {
            Element p = (Element) all.item(i);
            if (KEY.equals(p.getAttribute("name"))) return p;
        }
        return null;
    }

    /** Zip name of the custom properties part, null when the package has none. */
    private static String customPart(Document rels) {
        NodeList all = rels.getElementsByTagNameNS(RELS_NS, "Relationship");
        for (int i = 0; i < all.getLength(); i++) {
            Element rel = (Element) all.item(i);
            if (rel.getAttribute("Type").endsWith("/custom-properties")) {
                String target = rel.getAttribute("Target");
                return target.startsWith("/") ? target.substring(1) : target;
            }
        }
        return null;
    }

    static String freeId(Document rels) {
        NodeList all = rels.getElementsByTagNameNS(RELS_NS, "Relationship");
        java.util.Set<String> used = new java.util.HashSet<>();
        for (int i = 0; i < all.getLength(); i++) used.add(((Element) all.item(i)).getAttribute("Id"));
        int n = all.getLength() + 1;
        while (used.contains("rId" + n)) n++;
        return "rId" + n;
    }

    /** Same prefix as the root element, so the new element does not redeclare the namespace. */
    static String qualified(Document doc, String name) {
        String prefix = doc.getDocumentElement().getPrefix();
        return prefix == null ? name : prefix + ":" + name;
    }

    static ZipFile open(byte[] bytes) throws IOException {
        return ZipFile.builder().setSeekableByteChannel(new SeekableInMemoryByteChannel(bytes)).get();
    }

    private static byte[] part(ZipFile zip, String name) throws IOException {
        return part(zip, name, MAX_PART);
    }

    static byte[] part(ZipFile zip, String name, int max) throws IOException {
        ZipArchiveEntry entry = zip.getEntry(name);
        if (entry == null) throw new IOException("part missing");
        try (InputStream in = zip.getInputStream(entry)) {
            byte[] data = in.readNBytes(max + 1);
            if (data.length > max) throw new IOException("part too large");
            return data;
        }
    }

    /** Untouched entries are copied compressed, in their order; the parts in {@code changed} are replaced or added. */
    static byte[] rewrite(ZipFile zip, Map<String, byte[]> changed) throws IOException {
        return rewrite(zip, changed, java.util.Set.of());
    }

    /** Same, without the entries in {@code dropped}. */
    static byte[] rewrite(ZipFile zip, Map<String, byte[]> changed, java.util.Set<String> dropped) throws IOException {
        Map<String, byte[]> left = new LinkedHashMap<>(changed);
        SeekableInMemoryByteChannel sink = new SeekableInMemoryByteChannel();
        try (ZipArchiveOutputStream out = new ZipArchiveOutputStream(sink)) {
            long time = -1;
            for (ZipArchiveEntry entry : java.util.Collections.list(zip.getEntriesInPhysicalOrder())) {
                if (time < 0) time = entry.getTime();
                if (dropped.contains(entry.getName())) continue;
                byte[] data = left.remove(entry.getName());
                if (data != null) {
                    put(out, entry.getName(), data, entry.getTime());
                } else {
                    try (InputStream raw = zip.getRawInputStream(entry)) {
                        out.addRawArchiveEntry(entry, raw);
                    }
                }
            }
            // The time of the first entry: the same file marked twice with one record gives the same bytes.
            for (Map.Entry<String, byte[]> added : left.entrySet()) put(out, added.getKey(), added.getValue(), time);
            out.finish();
            return Arrays.copyOf(sink.array(), (int) sink.size());
        }
    }

    private static void put(ZipArchiveOutputStream out, String name, byte[] data, long time) throws IOException {
        ZipArchiveEntry entry = new ZipArchiveEntry(name);
        entry.setTime(time);
        out.putArchiveEntry(entry);
        out.write(data);
        out.closeArchiveEntry();
    }

    // ---------------------------------------------------------------- pdf

    private static String readPdf(byte[] bytes) throws IOException {
        try (PDDocument pdf = Loader.loadPDF(bytes)) {
            return pdf.getDocumentInformation().getCustomMetadataValue(KEY);
        }
    }

    private static byte[] writePdf(byte[] bytes, String record) throws IOException {
        try (PDDocument pdf = Loader.loadPDF(bytes)) {
            if (pdf.isEncrypted()) throw new IOException("encrypted");
            var info = pdf.getDocumentInformation();
            info.setCustomMetadataValue(KEY, record);
            info.getCOSObject().setNeedToBeUpdated(true);
            pdf.getDocument().getTrailer().setNeedToBeUpdated(true);
            ByteArrayOutputStream out = new ByteArrayOutputStream(bytes.length + 2048);
            pdf.saveIncremental(out);
            return out.toByteArray();
        }
    }

    // ---------------------------------------------------------------- png

    private static String readPng(byte[] bytes) throws Exception {
        String xmp = xmp(bytes);
        if (xmp == null) return null;
        NodeList found = parse(xmp.getBytes(StandardCharsets.UTF_8)).getElementsByTagNameNS(TC260_NS, KEY);
        return found.getLength() == 0 ? null : found.item(0).getTextContent();
    }

    private static byte[] writePng(byte[] bytes, String record) throws IOException {
        // One XMP packet per image. Someone else's is not ours to rewrite.
        if (xmp(bytes) != null) throw new IOException("has other XMP");
        String packet = "<?xpacket begin=\"\uFEFF\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>"
                + "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">"
                + "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">"
                + "<rdf:Description rdf:about=\"\" xmlns:TC260=\"" + TC260_NS + "\"><TC260:AIGC>"
                + record.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                + "</TC260:AIGC></rdf:Description></rdf:RDF></x:xmpmeta><?xpacket end=\"r\"?>";
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.writeBytes("iTXt".getBytes(StandardCharsets.US_ASCII));
        body.writeBytes(XMP_KEYWORD.getBytes(StandardCharsets.US_ASCII));
        body.writeBytes(new byte[5]); // end of keyword, not compressed, method 0, empty language, empty translation
        body.writeBytes(packet.getBytes(StandardCharsets.UTF_8));
        CRC32 crc = new CRC32();
        crc.update(body.toByteArray());
        ByteBuffer out = ByteBuffer.allocate(bytes.length + body.size() + 8);
        out.put(bytes, 0, PNG_AFTER_IHDR);
        out.putInt(body.size() - 4).put(body.toByteArray()).putInt((int) crc.getValue());
        out.put(bytes, PNG_AFTER_IHDR, bytes.length - PNG_AFTER_IHDR);
        return out.array();
    }

    /** The XMP packet, null when the image has none. Throws when this is not a complete PNG. */
    private static String xmp(byte[] bytes) throws IOException {
        if (bytes.length < PNG_AFTER_IHDR || !Arrays.equals(PNG_HEAD, Arrays.copyOf(bytes, 8))) {
            throw new IOException("not a PNG");
        }
        byte[] keyword = (XMP_KEYWORD + "\0").getBytes(StandardCharsets.US_ASCII);
        ByteBuffer in = ByteBuffer.wrap(bytes);
        for (int at = 8; at + 12 <= bytes.length; ) {
            int length = in.getInt(at);
            if (length < 0 || length > bytes.length - at - 12) throw new IOException("broken chunk");
            String type = new String(bytes, at + 4, 4, StandardCharsets.US_ASCII);
            if ("IEND".equals(type)) return null;
            int data = at + 8;
            int end = data + length;
            if ("iTXt".equals(type) && length > keyword.length + 2
                    && Arrays.equals(keyword, Arrays.copyOfRange(bytes, data, data + keyword.length))) {
                if (bytes[data + keyword.length] != 0) throw new IOException("compressed XMP");
                int text = data + keyword.length + 2;
                for (int zeros = 0; zeros < 2 && text < end; text++) if (bytes[text] == 0) zeros++;
                return new String(bytes, text, end - text, StandardCharsets.UTF_8);
            }
            at = end + 4;
        }
        throw new IOException("no IEND");
    }

    // ---------------------------------------------------------------- xml

    /** The JDK's own parser: docx4j and POI bring others onto the class path. No DTD, so no entities either. */
    private static javax.xml.parsers.DocumentBuilder builder() throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newDefaultInstance();
        factory.setNamespaceAware(true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        var builder = factory.newDocumentBuilder();
        builder.setErrorHandler(null);
        return builder;
    }

    static Document parse(byte[] xml) throws Exception {
        return builder().parse(new ByteArrayInputStream(xml));
    }

    static byte[] serialize(Document doc) throws Exception {
        doc.setXmlStandalone(true);
        var transformer = TransformerFactory.newDefaultInstance().newTransformer();
        transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        transformer.transform(new DOMSource(doc), new StreamResult(out));
        return out.toByteArray();
    }
}
