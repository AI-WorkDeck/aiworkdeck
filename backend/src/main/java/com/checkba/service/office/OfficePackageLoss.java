// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.office;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackagePart;
import org.apache.poi.openxml4j.opc.TargetMode;

import java.io.IOException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;

/** Read-only OPC graph comparison shared by desktop publication and hosted uploads. */
public final class OfficePackageLoss {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_PART = 64 * 1024 * 1024;
    private static final long MAX_TOTAL = 256L * 1024 * 1024;
    private static final Pattern INFRASTRUCTURE = Pattern.compile("/(?:officeDocument|styles|stylesWithEffects|tableStyles|printerSettings|viewProps|settings|webSettings|fontTable|numbering|theme|themeOverride|sharedStrings|calcChain|worksheet|slide|slideLayout|slideMaster|notesMaster|notesSlide|header|footer|footnotes|endnotes|extended-properties|custom-properties|core-properties|thumbnail|hyperlink)$");
    private static final Set<String> MOVE_MARKS = Set.of("customXmlMoveFromRangeStart", "customXmlMoveFromRangeEnd",
            "customXmlMoveToRangeStart", "customXmlMoveToRangeEnd",
            "customXmlInsRangeStart", "customXmlInsRangeEnd", "customXmlDelRangeStart", "customXmlDelRangeEnd");
    private static final String STRICT_RELATION = "http://purl.oclc.org/ooxml/officeDocument/relationships/";
    private static final String TRANSITIONAL_RELATION = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/";
    private static final Set<String> SHOWN_BY_REFERENCE = Set.of("images", "charts", "media");
    public record Finding(String kind, int count, String fingerprint) {}
    private record Owner(PackagePart part, String role) {}

    private OfficePackageLoss() {}

    public static List<Finding> compare(Path source, Path exported) throws IOException {
        Map<String, Integer> before = inspect(source), after = inspect(exported);
        var counts = new TreeMap<String, Integer>();
        var fingerprints = new TreeMap<String, List<String>>();
        for (var entry : new TreeMap<>(before).entrySet()) {
            int lost = entry.getValue() - after.getOrDefault(entry.getKey(), 0);
            if (lost <= 0) continue;
            String kind = JSON.readTree(entry.getKey()).get(0).asText();
            counts.merge(kind, lost, Integer::sum);
            fingerprints.computeIfAbsent(kind, ignored -> new ArrayList<>()).add(entry.getKey() + ":" + lost);
        }
        List<Finding> findings = new ArrayList<>();
        for (var count : counts.entrySet()) findings.add(new Finding(count.getKey(), count.getValue(),
                hash(JSON.writeValueAsBytes(fingerprints.get(count.getKey())))));
        return List.copyOf(findings);
    }

    public static Map<String, Integer> inspect(Path file) throws IOException {
        try (var source = new OfficeInspectionZip(file); var pkg = OPCPackage.open(source)) {
            if (pkg.getParts().size() > 10000) throw new IOException("OFFICE_INSPECTION_LIMIT");
            Map<String, Integer> inventory = new HashMap<>();
            Map<String, String> hashes = new HashMap<>();
            var seen = new HashSet<String>();
            var queue = new ArrayDeque<Owner>();
            queue.add(new Owner(null, "root"));
            boolean documentFound = false;
            int ignored = 0;
            var counted = new HashSet<String>();
            long total = 0;
            while (!queue.isEmpty()) {
                Owner owner = queue.remove();
                String name = owner.part() == null ? "" : owner.part().getPartName().getName();
                if (!seen.add(name)) continue;
                var relationships = owner.part() == null ? pkg.getRelationships() : owner.part().getRelationships();
                // Relationship ids this part names somewhere; null when it cannot be read for them, which counts as named.
                Set<String> named = null;
                if (owner.part() != null && owner.part().getContentType().endsWith("+xml")
                        && !owner.role().endsWith("-properties")) {
                    byte[] xml;
                    try (var input = owner.part().getInputStream()) { xml = input.readNBytes(MAX_PART + 1); }
                    total += xml.length;
                    if (xml.length > MAX_PART || total > MAX_TOTAL) throw new IOException("OFFICE_INSPECTION_LIMIT");
                    named = new HashSet<>();
                    var ids = new HashSet<String>();
                    for (var relationship : relationships) ids.add(relationship.getId());
                    inspectXml(xml, owner.role(), inventory, ids, named);
                }
                for (var relationship : relationships) {
                    if (relationship.getTargetMode() == TargetMode.EXTERNAL) continue;
                    PackagePart target = owner.part() == null ? pkg.getPart(relationship) : owner.part().getRelatedPart(relationship);
                    if (target == null) throw new IOException("OFFICE_MISSING_PART");
                    String type = target.getContentType(), relation = transitional(relationship.getRelationshipType());
                    if (relation.endsWith("/officeDocument")) documentFound = true;
                    String kind = feature(type, relation);
                    if (kind == null && !INFRASTRUCTURE.matcher(relation).find()) ignored++;
                    // Word and others leave pictures registered that nothing shows any more; the editor does not write those back.
                    if (kind != null && SHOWN_BY_REFERENCE.contains(kind) && named != null && !named.contains(relationship.getId())) kind = null;
                    if ("charts".equals(kind) && !counted.add(kind + ":" + target.getPartName().getName())) kind = null;
                    if (kind != null) {
                        String content = type, normalizedRelation = relation;
                        if (SHOWN_BY_REFERENCE.contains(kind)) { content = kind; normalizedRelation = kind; }
                        if (kind.equals("embeddedFiles")) {
                            String targetName = target.getPartName().getName();
                            content = hashes.get(targetName);
                            if (content == null) {
                                byte[] bytes;
                                try (var input = target.getInputStream()) { bytes = input.readNBytes(MAX_PART + 1); }
                                total += bytes.length;
                                if (bytes.length > MAX_PART || total > MAX_TOTAL) throw new IOException("OFFICE_INSPECTION_LIMIT");
                                content = hash(bytes); hashes.put(targetName, content);
                            }
                            if (kind.equals("embeddedFiles")) normalizedRelation = "embeddedFiles";
                        }
                        String key = JSON.writeValueAsString(List.of(kind, content, normalizedRelation, owner.role()));
                        inventory.merge(key, 1, Integer::sum);
                    }
                    queue.add(new Owner(target, relation));
                }
            }
            if (!documentFound) throw new IOException("OFFICE_DOCUMENT_MISSING");
            if (ignored > 0) System.getLogger(OfficePackageLoss.class.getName()).log(System.Logger.Level.DEBUG,
                    "Office inspection skipped {0} internal relationships", ignored);
            return Map.copyOf(inventory);
        } catch (IOException error) { throw error; }
        catch (Exception error) { throw new IOException("OFFICE_INSPECTION_FAILED", error); }
    }

    private static void inspectXml(byte[] xml, String role, Map<String, Integer> inventory, Set<String> ids, Set<String> named) throws Exception {
        var factory = javax.xml.parsers.SAXParserFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        var reader = factory.newSAXParser().getXMLReader();
        reader.setContentHandler(new org.xml.sax.helpers.DefaultHandler() {
            final java.util.ArrayList<String> previous = new java.util.ArrayList<>(java.util.List.of(""));
            @Override public void startElement(String uri, String local, String qualified, org.xml.sax.Attributes attrs) throws org.xml.sax.SAXException {
                if (!ids.isEmpty()) for (int i = 0; i < attrs.getLength(); i++)
                    for (var words = new StringTokenizer(attrs.getValue(i), " \t\r\n,"); words.hasMoreTokens();) {
                        String word = words.nextToken();
                        if (ids.contains(word)) named.add(word);
                    }
                String kind = null, signature = "";
                if ((uri.equals("http://schemas.openxmlformats.org/officeDocument/2006/math") || uri.equals("http://purl.oclc.org/ooxml/officeDocument/math")) && local.equals("oMath")) kind = "equations";
                if (uri.equals("http://schemas.openxmlformats.org/wordprocessingml/2006/main") || uri.equals("http://purl.oclc.org/ooxml/wordprocessingml/main")) {
                    if (local.equals("sdt")) kind = "contentControls";
                    else if (local.equals("comment")) kind = "comments";
                    else if (Set.of("ins", "del", "moveFrom", "moveTo").contains(local)) {
                        signature = local + ":" + attrs.getValue(uri, "author");
                        if (!signature.equals(previous.get(previous.size() - 1))) kind = "revisions";
                    }
                    // dev-board#3201: range marks around whole paragraphs (moves, tdf150166; inserts/deletes) are pending revisions too.
                    else if (MOVE_MARKS.contains(local)) kind = "revisions";
                }
                if (local.equals("comment") && uri.equals("http://schemas.openxmlformats.org/spreadsheetml/2006/main")) kind = "comments";
                if (local.equals("cm") && uri.equals("http://schemas.openxmlformats.org/presentationml/2006/main")) kind = "comments";
                if (uri.equals("urn:schemas-microsoft-com:office:office") && local.equals("signatureline")) kind = "signatures";
                previous.set(previous.size() - 1, signature); previous.add("");
                if (kind != null) {
                    try { inventory.merge(JSON.writeValueAsString(List.of(kind, "xml", local, role)), 1, Integer::sum); }
                    catch (IOException error) { throw new org.xml.sax.SAXException(error); }
                }
                // Modern Word metadata represents these distinct visible features, not extra comments.
                if (local.equals("commentEx") && uri.equals("http://schemas.microsoft.com/office/word/2012/wordml")) {
                    try {
                        if (Set.of("1", "true").contains(String.valueOf(attrs.getValue(uri, "done"))))
                            inventory.merge(JSON.writeValueAsString(List.of("commentResolved", "xml")), 1, Integer::sum);
                        if (attrs.getValue(uri, "paraIdParent") != null)
                            inventory.merge(JSON.writeValueAsString(List.of("commentReplies", "xml")), 1, Integer::sum);
                    } catch (IOException error) { throw new org.xml.sax.SAXException(error); }
                }
            }
            @Override public void endElement(String uri, String local, String qualified) { previous.remove(previous.size() - 1); }
        });
        reader.parse(new org.xml.sax.InputSource(new java.io.ByteArrayInputStream(xml)));
    }

    /** Strict Open XML spells the same relationship with another address; the editor writes the transitional one. */
    private static String transitional(String relation) {
        return relation.startsWith(STRICT_RELATION) ? TRANSITIONAL_RELATION + relation.substring(STRICT_RELATION.length()) : relation;
    }

    private static String feature(String type, String relation) {
        if (INFRASTRUCTURE.matcher(relation).find()) return null;
        String description = (type + " " + relation).toLowerCase(Locale.ROOT);
        if (description.matches(".*(?:diagramdata|diagramlayout|diagramcolors|diagramquickstyle|diagramdrawing).*")) return "smartArt";
        if (description.contains("activex") || relation.matches(".*/control(?:s|Binary)?$")) return "activeX";
        if (description.contains("oleobject") || relation.endsWith("/package") || description.contains("embeddedpackage")) return "embeddedFiles";
        if (relation.endsWith("/chart")) return "charts";
        if (type.startsWith("image/") || relation.endsWith("/image")) return "images";
        if (type.startsWith("audio/") || type.startsWith("video/") || relation.matches(".*/(?:audio|video|media)$")) return "media";
        // Comments are counted as visible entries in XML, not their supporting relationships.
        return null;
    }

    private static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
