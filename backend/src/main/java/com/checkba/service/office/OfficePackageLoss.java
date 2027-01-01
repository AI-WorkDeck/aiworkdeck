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
    private static final String MARKUP_COMPATIBILITY = "http://schemas.openxmlformats.org/markup-compatibility/2006";
    /** The paragraph text a range mark with no paragraph to belong to is counted under. */
    private static final String END_OF_PART = "\u0000";
    private static final String STRICT_RELATION = "http://purl.oclc.org/ooxml/officeDocument/relationships/";
    private static final String TRANSITIONAL_RELATION = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/";
    private static final Set<String> SHOWN_BY_REFERENCE = Set.of("images", "charts", "media");
    public record Finding(String kind, int count, String fingerprint) {}
    private record Owner(PackagePart part, String role) {}
    /**
     * features: what inspect() returns. rangeMarks (dev-board#3201): Word whole-paragraph revision ranges, one per
     * range like the engine counts one revision, keyed [role, family, range|start|end, text of the paragraph they
     * belong to]; paragraphs: [role, paragraph text] -> count, to tell a lost range from a deleted paragraph.
     */
    private record Inspection(Map<String, Integer> features, Map<String, Integer> rangeMarks, Map<String, Integer> paragraphs) {}

    private OfficePackageLoss() {}

    public static List<Finding> compare(Path source, Path exported) throws IOException {
        Inspection before = inspection(source), after = inspection(exported);
        var counts = new TreeMap<String, Integer>();
        var fingerprints = new TreeMap<String, List<String>>();
        for (var entry : new TreeMap<>(before.features()).entrySet()) {
            int lost = entry.getValue() - after.features().getOrDefault(entry.getKey(), 0);
            if (lost <= 0) continue;
            String kind = JSON.readTree(entry.getKey()).get(0).asText();
            counts.merge(kind, lost, Integer::sum);
            fingerprints.computeIfAbsent(kind, ignored -> new ArrayList<>()).add(entry.getKey() + ":" + lost);
        }
        // A range is compared where it was: marks the save added in another story, of another kind or around another
        // paragraph do not make up for it. When its paragraph is gone (deleted, or the other side of an accepted or
        // rejected move) the words are the text check's business, not a lost revision.
        for (var entry : new TreeMap<>(before.rangeMarks()).entrySet()) {
            int lost = entry.getValue() - after.rangeMarks().getOrDefault(entry.getKey(), 0);
            if (lost <= 0) continue;
            var key = JSON.readTree(entry.getKey());
            String paragraph = JSON.writeValueAsString(List.of(key.get(0).asText(), key.get(3).asText()));
            if (!key.get(3).asText().equals(END_OF_PART)
                    && after.paragraphs().getOrDefault(paragraph, 0) < before.paragraphs().getOrDefault(paragraph, 0)) continue;
            counts.merge("revisions", lost, Integer::sum);
            fingerprints.computeIfAbsent("revisions", ignored -> new ArrayList<>()).add(entry.getKey() + ":" + lost);
        }
        List<Finding> findings = new ArrayList<>();
        for (var count : counts.entrySet()) findings.add(new Finding(count.getKey(), count.getValue(),
                hash(JSON.writeValueAsBytes(fingerprints.get(count.getKey())))));
        return List.copyOf(findings);
    }

    public static Map<String, Integer> inspect(Path file) throws IOException { return inspection(file).features(); }

    private static Inspection inspection(Path file) throws IOException {
        try (var source = new OfficeInspectionZip(file); var pkg = OPCPackage.open(source)) {
            if (pkg.getParts().size() > 10000) throw new IOException("OFFICE_INSPECTION_LIMIT");
            Map<String, Integer> inventory = new HashMap<>(), rangeMarks = new HashMap<>(), paragraphs = new HashMap<>();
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
                    inspectXml(xml, owner.role(), inventory, ids, named, rangeMarks, paragraphs);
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
            return new Inspection(Map.copyOf(inventory), rangeMarks, paragraphs);
        } catch (IOException error) { throw error; }
        catch (Exception error) { throw new IOException("OFFICE_INSPECTION_FAILED", error); }
    }

    private static void inspectXml(byte[] xml, String role, Map<String, Integer> inventory, Set<String> ids, Set<String> named,
                                   Map<String, Integer> rangeMarks, Map<String, Integer> paragraphs) throws Exception {
        var ranges = new RangeMarks(role, rangeMarks, paragraphs);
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
                }
                ranges.start(uri, local, attrs);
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
            @Override public void endElement(String uri, String local, String qualified) {
                previous.remove(previous.size() - 1);
                ranges.end(uri, local);
            }
            @Override public void characters(char[] text, int start, int length) { ranges.text(text, start, length); }
        });
        reader.parse(new org.xml.sax.InputSource(new java.io.ByteArrayInputStream(xml)));
        try { ranges.finish(); } catch (IOException error) { throw new org.xml.sax.SAXException(error); }
    }

    private static boolean wordNamespace(String uri) {
        return uri.equals("http://schemas.openxmlformats.org/wordprocessingml/2006/main") || uri.equals("http://purl.oclc.org/ooxml/wordprocessingml/main");
    }

    /**
     * dev-board#3201: Word range marks around whole paragraphs (moves, tdf150166; inserts, deletes) are pending
     * revisions. A mark inside a paragraph belongs to it; a start between paragraphs to the next one, an end to the
     * previous one. Starts and ends of one family pair by w:id into one range. Nothing in mc:Fallback is counted: it
     * repeats the Choice, and writers drop or regenerate it.
     */
    private static final class RangeMarks {
        private static final class Mark { String family, id, paragraph; boolean start; }
        private final String role;
        private final Map<String, Integer> rangeMarks, paragraphs;
        private final List<Mark> marks = new ArrayList<>(), forNext = new ArrayList<>();
        private final Deque<StringBuilder> open = new ArrayDeque<>();
        private final Deque<List<Mark>> openMarks = new ArrayDeque<>();
        private String lastParagraph;
        private int fallback, text;

        RangeMarks(String role, Map<String, Integer> rangeMarks, Map<String, Integer> paragraphs) {
            this.role = role; this.rangeMarks = rangeMarks; this.paragraphs = paragraphs;
        }

        void start(String uri, String local, org.xml.sax.Attributes attrs) {
            if (fallback > 0 || uri.equals(MARKUP_COMPATIBILITY) && local.equals("Fallback")) { fallback++; return; }
            if (!wordNamespace(uri)) return;
            if (local.equals("p")) {
                open.push(new StringBuilder());
                openMarks.push(new ArrayList<>(forNext));
                forNext.clear();
            } else if (local.equals("t") || local.equals("delText")) text++;
            else if (MOVE_MARKS.contains(local)) {
                var mark = new Mark();
                mark.start = local.endsWith("Start");
                mark.family = local.substring(0, local.length() - (mark.start ? "Start" : "End").length());
                mark.id = attrs.getValue(uri, "id");
                marks.add(mark);
                if (!openMarks.isEmpty()) openMarks.peek().add(mark);
                else if (!mark.start && lastParagraph != null) mark.paragraph = lastParagraph;
                else forNext.add(mark);
            }
        }

        void end(String uri, String local) {
            if (fallback > 0) { fallback--; return; }
            if (!wordNamespace(uri)) return;
            if (local.equals("t") || local.equals("delText")) text = Math.max(0, text - 1);
            else if (local.equals("p") && !open.isEmpty()) {
                String paragraph = open.pop().toString();
                for (Mark mark : openMarks.pop()) mark.paragraph = paragraph;
                lastParagraph = paragraph;
                try { paragraphs.merge(JSON.writeValueAsString(List.of(role, paragraph)), 1, Integer::sum); }
                catch (IOException error) { throw new IllegalStateException(error); }
            }
        }

        void text(char[] chars, int start, int length) {
            if (fallback == 0 && text > 0 && !open.isEmpty()) open.peek().append(chars, start, length);
        }

        void finish() throws IOException {
            for (Mark mark : marks) if (mark.paragraph == null) mark.paragraph = END_OF_PART;
            // A start and the next end of the same family and id are one range, anchored where the range starts.
            var starts = new HashMap<String, Deque<Mark>>();
            for (Mark mark : marks) {
                String pair = mark.family + "\u0001" + mark.id;
                if (mark.start) { starts.computeIfAbsent(pair, k -> new ArrayDeque<>()).add(mark); continue; }
                Deque<Mark> waiting = starts.get(pair);
                Mark begin = mark.id == null || waiting == null ? null : waiting.poll();
                if (begin != null) add(mark.family, "range", begin.paragraph);
                else add(mark.family, "end", mark.paragraph);
            }
            for (Deque<Mark> waiting : starts.values()) for (Mark mark : waiting) add(mark.family, "start", mark.paragraph);
        }

        private void add(String family, String which, String paragraph) throws IOException {
            rangeMarks.merge(JSON.writeValueAsString(List.of(role, family, which, paragraph)), 1, Integer::sum);
        }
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
