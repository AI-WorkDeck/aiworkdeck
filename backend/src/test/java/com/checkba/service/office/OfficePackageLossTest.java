// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.office;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class OfficePackageLossTest {
    @TempDir Path root;
    private static final String REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/";
    private static final String MAIN = "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml";
    private record Part(String name, String type, String relation, byte[] body) {}
    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    private Path document(String main, String text, Part... parts) throws Exception {
        Path file = Files.createTempFile(root, "synthetic-", ".docx");
        try (var zip = new ZipOutputStream(Files.newOutputStream(file))) {
            String types = "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Override PartName=\"/" + main + "\" ContentType=\"" + MAIN + "\"/>";
            String relations = "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">";
            for (int i = 0; i < parts.length; i++) {
                var part = parts[i];
                types += "<Override PartName=\"/" + part.name() + "\" ContentType=\"" + part.type() + "\"/>";
                relations += "<Relationship Id=\"r" + i + "\" Type=\"" + part.relation() + "\" Target=\"/" + part.name() + "\"/>";
                entry(zip, part.name(), part.body());
            }
            entry(zip, "[Content_Types].xml", bytes(types + "</Types>"));
            entry(zip, "_rels/.rels", bytes("<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"main\" Type=\"" + REL + "officeDocument\" Target=\"/" + main + "\"/></Relationships>"));
            int slash = main.lastIndexOf('/');
            entry(zip, main.substring(0, slash + 1) + "_rels/" + main.substring(slash + 1) + ".rels", bytes(relations + "</Relationships>"));
            entry(zip, main, bytes("<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><w:p><w:r><w:t>" + text + "</w:t></w:r></w:p></w:body></w:document>"));
        }
        return file;
    }

    private static void entry(ZipOutputStream zip, String name, byte[] bytes) throws Exception {
        zip.putNextEntry(new ZipEntry(name)); zip.write(bytes); zip.closeEntry();
    }

    @Test void ordinaryContractAndRenamedMainPartDoNotAlarm() throws Exception {
        assertTrue(OfficePackageLoss.compare(document("word/document.xml", "Agreement"), document("renamed/main.xml", "Edited agreement")).isEmpty());
    }

    @Test void namesSmartArtAndActiveXWhileTheirPreviewRemains() throws Exception {
        var diagram = new Part("word/diagrams/data1.xml", "application/vnd.openxmlformats-officedocument.drawingml.diagramData+xml", REL + "diagramData", bytes("<data/>"));
        var control = new Part("word/activeX/one.xml", "application/vnd.ms-office.activeX+xml", "http://schemas.microsoft.com/office/2006/relationships/control", bytes("<control/>"));
        var image = new Part("word/media/image.png", "image/png", REL + "image", new byte[]{1});
        var result = OfficePackageLoss.compare(document("word/document.xml", "Contract", diagram, control, image), document("word/document.xml", "Contract", image));
        assertEquals(List.of("activeX", "smartArt"), result.stream().map(OfficePackageLoss.Finding::kind).toList());
    }

    @Test void unchangedPayloadSurvivesRenamingAndAnOleToPackageEnvelopeChange() throws Exception {
        var first = new Part("word/embeddings/one.bin", "application/vnd.openxmlformats-officedocument.oleObject", REL + "oleObject", new byte[]{0, 1, -1});
        var second = new Part("objects/renamed.pdf", "application/pdf", REL + "package", first.body());
        assertTrue(OfficePackageLoss.compare(document("word/document.xml", "Contract", first), document("other/main.xml", "Contract", second)).isEmpty());
    }

    @Test void survivingOpaquePartWithMissingBytesIsNotIntact() throws Exception {
        var first = new Part("word/embeddings/one.bin", "application/vnd.openxmlformats-officedocument.oleObject", REL + "oleObject", new byte[]{0, 1, -1});
        var second = new Part(first.name(), first.type(), first.relation(), new byte[]{0, 1});
        assertEquals("embeddedFiles", OfficePackageLoss.compare(document("word/document.xml", "Contract", first), document("word/document.xml", "Contract", second)).get(0).kind());
    }

    @Test void imageEncodingAloneDoesNotCountAsLosingThePreview() throws Exception {
        var first = new Part("word/media/image.wmf", "image/x-wmf", REL + "image", new byte[]{1});
        var second = new Part("word/media/image.png", "image/png", REL + "image", new byte[]{2});
        assertTrue(OfficePackageLoss.compare(document("word/document.xml", "Contract", first), document("word/document.xml", "Contract", second)).isEmpty());
    }

    @Test void unnamedInternalContentDoesNotAskTheLawyer() throws Exception {
        var custom = new Part("vendor/data.bin", "application/vnd.example.contract-data", "https://example.test/contractData", new byte[]{1});
        assertTrue(OfficePackageLoss.compare(document("word/document.xml", "Contract", custom), document("word/document.xml", "Contract")).isEmpty());
    }

    @Test void unnamedCustomPartChangesDoNotAskTheLawyer() throws Exception {
        var before = new Part("vendor/data.bin", "application/vnd.example.contract-data", "https://example.test/contractData", new byte[]{1, 2, 3});
        var after = new Part("renamed/data.bin", before.type(), before.relation(), new byte[]{1});
        assertTrue(OfficePackageLoss.compare(document("word/document.xml", "Contract", before), document("word/document.xml", "Contract", after)).isEmpty());
    }

    @Test void anEquationLostInsideTheSurvivingMainPartIsNamed() throws Exception {
        Path source = document("word/document.xml", "Contract");
        Path exported = document("word/document.xml", "Contract");
        try (var zip = java.nio.file.FileSystems.newFileSystem(source)) {
            Path main = zip.getPath("word/document.xml");
            String xml = Files.readString(main).replace("</w:body>", "<m:oMath xmlns:m=\"http://schemas.openxmlformats.org/officeDocument/2006/math\"><m:r><m:t>x+1</m:t></m:r></m:oMath></w:body>");
            Files.writeString(main, xml);
        }
        assertEquals("equations", OfficePackageLoss.compare(source, exported).get(0).kind());
    }

    @Test void aContentControlLostInsideTheSurvivingMainPartIsNamed() throws Exception {
        Path source = document("word/document.xml", "Contract");
        Path exported = document("word/document.xml", "Contract");
        try (var zip = java.nio.file.FileSystems.newFileSystem(source)) {
            Path main = zip.getPath("word/document.xml");
            Files.writeString(main, Files.readString(main).replace("<w:p>", "<w:sdt><w:sdtContent><w:p>").replace("</w:p>", "</w:p></w:sdtContent></w:sdt>"));
        }
        assertEquals("contentControls", OfficePackageLoss.compare(source, exported).get(0).kind());
    }

    // dev-board#3201: Word move-range marks around paragraphs (as in LibreOffice's tdf150166 sample) are pending revisions.
    private static final String MOVE_MARKS = "<w:customXmlMoveFromRangeStart w:id=\"4\" w:author=\"Synthetic Reviewer\" w:date=\"2026-01-01T00:00:00Z\"/><w:p><w:r><w:t>Moved clause</w:t></w:r></w:p><w:customXmlMoveFromRangeEnd w:id=\"4\"/><w:customXmlMoveToRangeStart w:id=\"17\" w:author=\"Synthetic Reviewer\" w:date=\"2026-01-01T00:00:00Z\"/><w:p/><w:customXmlMoveToRangeEnd w:id=\"17\"/>";

    private Path withBodyXml(String extra) throws Exception {
        Path file = document("word/document.xml", "Contract");
        try (var zip = java.nio.file.FileSystems.newFileSystem(file)) {
            Path main = zip.getPath("word/document.xml");
            Files.writeString(main, Files.readString(main).replace("</w:body>", extra + "</w:body>"));
        }
        return file;
    }

    @Test void customXmlMoveMarksDroppedOnSaveAreNamedAsRevisions() throws Exception {
        Path source = withBodyXml(MOVE_MARKS);
        Path exported = withBodyXml("<w:p><w:r><w:t>Moved clause</w:t></w:r></w:p><w:p/>");
        var result = OfficePackageLoss.compare(source, exported);
        assertEquals(List.of("revisions"), result.stream().map(OfficePackageLoss.Finding::kind).toList());
    }

    @Test void customXmlInsAndDelMarksDroppedOnSaveAreNamedAsRevisions() throws Exception {
        String marks = "<w:customXmlInsRangeStart w:id=\"21\" w:author=\"Synthetic Reviewer\" w:date=\"2026-01-01T00:00:00Z\"/><w:p/><w:customXmlInsRangeEnd w:id=\"21\"/>"
                + "<w:customXmlDelRangeStart w:id=\"22\" w:author=\"Synthetic Reviewer\" w:date=\"2026-01-01T00:00:00Z\"/><w:p/><w:customXmlDelRangeEnd w:id=\"22\"/>";
        var result = OfficePackageLoss.compare(withBodyXml(marks), withBodyXml("<w:p/><w:p/>"));
        assertEquals(List.of("revisions"), result.stream().map(OfficePackageLoss.Finding::kind).toList());
        assertTrue(OfficePackageLoss.compare(withBodyXml(marks), withBodyXml(marks)).isEmpty());
    }

    @Test void customXmlMoveMarksKeptOnSaveDoNotAlarm() throws Exception {
        assertTrue(OfficePackageLoss.compare(withBodyXml(MOVE_MARKS), withBodyXml(MOVE_MARKS)).isEmpty());
        assertTrue(OfficePackageLoss.compare(document("word/document.xml", "Contract"), withBodyXml(MOVE_MARKS)).isEmpty(),
                "marks that appear only after the save are not a loss");
    }

    @Test void unreadablePackageCannotBeCertifiedLossless() throws Exception {
        var invalid = Files.write(root.resolve("invalid.docx"), new byte[]{1, 2, 3});
        assertThrows(Exception.class, () -> OfficePackageLoss.compare(invalid, document("word/document.xml", "Contract")));
    }

    @Test void publishedEngineCorpusHasNoFalseAlarmsOnThePreservedControls() throws Exception {
        Path corpus = Path.of(getClass().getResource("/office-loss-2891/manifest.json").toURI()).getParent();
        var manifest = new com.fasterxml.jackson.databind.ObjectMapper().readTree(corpus.resolve("manifest.json").toFile());
        for (var row : manifest) {
            String name = row.get("name").asText();
            List<String> expected = new java.util.ArrayList<>();
            row.get("expectedLoss").forEach(value -> expected.add(value.asText()));
            var result = OfficePackageLoss.compare(corpus.resolve("source").resolve(name), corpus.resolve("exported").resolve(name));
            assertEquals(expected, result.stream().map(OfficePackageLoss.Finding::kind).toList(), name);
        }
    }
    @Test void modernCommentStatusAndRepliesAreComparedSeparatelyFromCommentCount() throws Exception {
        Path source = Path.of(getClass().getResource("/office-loss-2891/source/comments-thread.docx").toURI());
        Path roundTrip = Path.of(getClass().getResource("/office-loss-2891/exported/comments-thread.docx").toURI());
        assertTrue(OfficePackageLoss.compare(source, roundTrip).isEmpty(), "complete anchored thread survives actual LOWA export");
        Path lost = Files.copy(roundTrip, root.resolve("missing-thread-metadata.docx"));
        try (var zip = java.nio.file.FileSystems.newFileSystem(lost)) {
            Path extended = zip.getPath("word/commentsExtended.xml");
            Files.writeString(extended, Files.readString(extended).replaceAll(" w15:(?:done|paraIdParent)=\"[^\"]*\"", ""));
        }
        assertEquals(List.of("commentReplies", "commentResolved"), OfficePackageLoss.compare(source, lost).stream().map(OfficePackageLoss.Finding::kind).toList());
    }

    private static final String IMAGE_NAMED = "<a:blip xmlns:a=\"urn:a\" xmlns:r=\"" + REL.substring(0, REL.length() - 1) + "\" r:embed=\"rPic\"/>";
    private static final String VML_NAMED = "<v:shape xmlns:v=\"urn:schemas-microsoft-com:vml\"><v:imagedata xmlns:r=\"" + REL.substring(0, REL.length() - 1) + "\" r:id=\"rPic\"/></v:shape>";

    /** A package whose {@code owner} part registers one image/chart/media part as rPic; owner == main means the body itself. */
    private Path registered(String owner, String ownerType, String ownerXml, Part target) throws Exception {
        String main = "word/document.xml", head = "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">";
        boolean body = owner.equals(main);
        Path file = Files.createTempFile(root, "registered-", ".docx");
        try (var zip = new ZipOutputStream(Files.newOutputStream(file))) {
            String types = "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Override PartName=\"/" + main + "\" ContentType=\"" + MAIN + "\"/>";
            if (!body) types += "<Override PartName=\"/" + owner + "\" ContentType=\"" + ownerType + "\"/>";
            if (target != null) types += "<Override PartName=\"/" + target.name() + "\" ContentType=\"" + target.type() + "\"/>";
            entry(zip, "[Content_Types].xml", bytes(types + "</Types>"));
            entry(zip, "_rels/.rels", bytes(head + "<Relationship Id=\"main\" Type=\"" + REL + "officeDocument\" Target=\"/" + main + "\"/></Relationships>"));
            String toTarget = target == null ? "" : "<Relationship Id=\"rPic\" Type=\"" + target.relation() + "\" Target=\"/" + target.name() + "\"/>";
            String role = owner.substring(owner.lastIndexOf('/') + 1).replaceAll("[0-9]*\\.\\w+$", "");
            entry(zip, "word/_rels/document.xml.rels", bytes(head + (body ? toTarget : "<Relationship Id=\"rOwner\" Type=\"" + REL + role + "\" Target=\"/" + owner + "\"/>") + "</Relationships>"));
            if (target != null) entry(zip, target.name(), target.body());
            String w = "xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"";
            entry(zip, main, bytes("<w:document " + w + ">" + (body ? ownerXml : "<w:body/>") + "</w:document>"));
            if (!body) {
                int slash = owner.lastIndexOf('/');
                entry(zip, owner.substring(0, slash + 1) + "_rels/" + owner.substring(slash + 1) + ".rels", bytes(head + toTarget + "</Relationships>"));
                entry(zip, owner, bytes("<root " + w + ">" + ownerXml + "</root>"));
            }
        }
        return file;
    }

    private static List<String> kinds(List<OfficePackageLoss.Finding> findings) { return findings.stream().map(value -> value.kind() + "=" + value.count()).toList(); }
    private static final Part PICTURE = new Part("word/media/image1.png", "image/png", REL + "image", new byte[]{1});

    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> placesThatShowAPicture() {
        String word = "application/vnd.openxmlformats-officedocument.wordprocessingml.", main = "word/document.xml";
        return java.util.stream.Stream.of(
                new String[]{"body", main, MAIN, "<w:body><w:p>" + IMAGE_NAMED + "</w:p></w:body>"},
                new String[]{"text box", main, MAIN, "<w:body><w:p><wps:txbx xmlns:wps=\"urn:wps\"><w:txbxContent><w:p>" + IMAGE_NAMED + "</w:p></w:txbxContent></wps:txbx></w:p></w:body>"},
                new String[]{"VML shape", main, MAIN, "<w:body><w:p><w:pict>" + VML_NAMED + "</w:pict></w:p></w:body>"},
                new String[]{"fallback only", main, MAIN, "<w:body><mc:AlternateContent xmlns:mc=\"urn:mc\"><mc:Choice Requires=\"x\"/><mc:Fallback><w:pict>" + VML_NAMED + "</w:pict></mc:Fallback></mc:AlternateContent></w:body>"},
                new String[]{"page background", main, MAIN, "<w:background>" + VML_NAMED.replace("v:imagedata", "v:fill") + "</w:background><w:body/>"},
                new String[]{"header", "word/header1.xml", word + "header+xml", IMAGE_NAMED},
                new String[]{"footer", "word/footer1.xml", word + "footer+xml", IMAGE_NAMED},
                new String[]{"footnote", "word/footnotes.xml", word + "footnotes+xml", IMAGE_NAMED},
                new String[]{"endnote", "word/endnotes.xml", word + "endnotes+xml", IMAGE_NAMED},
                new String[]{"comment", "word/comments.xml", word + "comments+xml", IMAGE_NAMED},
                new String[]{"picture bullet", "word/numbering.xml", word + "numbering+xml", "<w:numPicBullet w:numPicBulletId=\"0\"><w:pict>" + VML_NAMED + "</w:pict></w:numPicBullet>"},
                new String[]{"theme", "word/theme/theme1.xml", "application/vnd.openxmlformats-officedocument.theme+xml", IMAGE_NAMED},
                new String[]{"slide", "ppt/slides/slide1.xml", "application/vnd.openxmlformats-officedocument.presentationml.slide+xml", IMAGE_NAMED},
                new String[]{"sheet background", "xl/worksheets/worksheet1.xml", "application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml", IMAGE_NAMED.replace("a:blip", "a:picture").replace("r:embed", "r:id")},
                new String[]{"sheet drawing", "xl/drawings/drawing1.xml", "application/vnd.openxmlformats-officedocument.drawing+xml", IMAGE_NAMED}
        ).map(row -> org.junit.jupiter.params.provider.Arguments.of((Object[]) row));
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.MethodSource("placesThatShowAPicture")
    void aPictureIsMissedWhereItIsShownAndNotWhereItIsOnlyRegistered(String place, String owner, String type, String xml) throws Exception {
        String without = xml.replace("rPic", "");
        Path exported = registered(owner, type, without, null);
        assertEquals(List.of("images=1"), kinds(OfficePackageLoss.compare(registered(owner, type, xml, PICTURE), exported)), "shown, then lost");
        assertEquals(List.of(), kinds(OfficePackageLoss.compare(registered(owner, type, without, PICTURE), exported)), "registered, never shown");
        assertEquals(List.of(), kinds(OfficePackageLoss.compare(registered(owner, type, xml, PICTURE), registered(owner, type, xml, PICTURE))), "kept");
        assertEquals(List.of("images=1"), kinds(OfficePackageLoss.compare(registered(owner, type, xml, PICTURE), registered(owner, type, without, PICTURE))), "a file left behind that nothing shows is still a loss");
    }

    @Test void aPictureInAPartThatCannotBeReadForReferencesCountsAsShown() throws Exception {
        String owner = "xl/drawings/vmlDrawing1.vml", type = "application/vnd.openxmlformats-officedocument.vmlDrawing";
        assertEquals(List.of("images=1"), kinds(OfficePackageLoss.compare(registered(owner, type, "", PICTURE), registered(owner, type, "", null))));
    }

    @Test void chartsAndMediaFollowTheSameRule() throws Exception {
        String type = "application/vnd.openxmlformats-officedocument.presentationml.slide+xml", owner = "ppt/slides/slide1.xml";
        for (Part target : List.of(new Part("ppt/charts/chart1.xml", "application/vnd.openxmlformats-officedocument.drawingml.chart+xml", REL + "chart", bytes("<chart/>")),
                new Part("ppt/media/media1.mp4", "video/mp4", REL + "video", new byte[]{1}))) {
            String kind = target.relation().endsWith("chart") ? "charts=1" : "media=1";
            Path exported = registered(owner, type, "", null);
            assertEquals(List.of(kind), kinds(OfficePackageLoss.compare(registered(owner, type, IMAGE_NAMED, target), exported)));
            assertEquals(List.of(), kinds(OfficePackageLoss.compare(registered(owner, type, "", target), exported)));
        }
    }

    @Test void anEmbeddedFileNothingPointsAtIsStillAskedAbout() throws Exception {
        var file = new Part("word/embeddings/one.bin", "application/vnd.openxmlformats-officedocument.oleObject", REL + "oleObject", new byte[]{1});
        assertEquals(List.of("embeddedFiles=1"), kinds(OfficePackageLoss.compare(registered("word/document.xml", MAIN, "<w:body/>", file), registered("word/document.xml", MAIN, "<w:body/>", null))));
    }

    private static final String STRICT = "http://purl.oclc.org/ooxml/officeDocument/relationships/";
    /** The same package written in the Strict variant: every relationship and namespace address the test uses, in its strict spelling. */
    private Path strict(Path file) throws Exception {
        try (var zip = java.nio.file.FileSystems.newFileSystem(file); var files = Files.walk(zip.getPath("/"))) {
            for (Path part : files.filter(value -> value.toString().endsWith(".rels") || value.toString().endsWith(".xml")).toList())
                Files.writeString(part, Files.readString(part).replace(REL.substring(0, REL.length() - 1), STRICT.substring(0, STRICT.length() - 1))
                        .replace("http://schemas.openxmlformats.org/wordprocessingml/2006/main", "http://purl.oclc.org/ooxml/wordprocessingml/main"));
        }
        return file;
    }

    /** The editor always writes the transitional spelling, so a strict original is compared across the two. */
    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.MethodSource("placesThatShowAPicture")
    void aStrictOriginalIsComparedWithItsTransitionalExport(String place, String owner, String type, String xml) throws Exception {
        String without = xml.replace("rPic", "");
        assertEquals(List.of(), kinds(OfficePackageLoss.compare(strict(registered(owner, type, xml, PICTURE)), registered(owner, type, xml, PICTURE))), "kept");
        assertEquals(List.of("images=1"), kinds(OfficePackageLoss.compare(strict(registered(owner, type, xml, PICTURE)), registered(owner, type, without, null))), "shown, then lost");
        assertEquals(List.of("images=1"), kinds(OfficePackageLoss.compare(strict(registered(owner, type, xml, PICTURE)), registered(owner, type, without, PICTURE))), "left behind, no longer shown");
        assertEquals(List.of(), kinds(OfficePackageLoss.compare(strict(registered(owner, type, without, PICTURE)), registered(owner, type, without, null))), "registered, never shown");
    }

    @Test void everyCountedPartOfAStrictOriginalIsFoundAgainAndStillMissedWhenGone() throws Exception {
        String slide = "application/vnd.openxmlformats-officedocument.presentationml.slide+xml", owner = "ppt/slides/slide1.xml", drawing = "application/vnd.openxmlformats-officedocument.drawingml.";
        for (Part target : List.of(new Part("ppt/charts/chart1.xml", drawing + "chart+xml", REL + "chart", bytes("<chart/>")),
                new Part("ppt/media/media1.mp4", "video/mp4", REL + "video", new byte[]{1}),
                new Part("ppt/diagrams/data1.xml", drawing + "diagramData+xml", REL + "diagramData", bytes("<data/>")),
                new Part("ppt/embeddings/one.bin", "application/vnd.openxmlformats-officedocument.oleObject", REL + "oleObject", new byte[]{1}))) {
            Path source = strict(registered(owner, slide, IMAGE_NAMED, target));
            assertEquals(List.of(), kinds(OfficePackageLoss.compare(source, registered(owner, slide, IMAGE_NAMED, target))), target.name());
            assertEquals(1, OfficePackageLoss.compare(source, registered(owner, slide, "", null)).size(), target.name());
        }
    }

    @Test void onlyTheKnownStrictAddressIsReadAsTheTransitionalOne() throws Exception {
        var elsewhere = new Part(PICTURE.name(), "image/png", "http://purl.oclc.org/ooxml/other/relationships/diagramData", PICTURE.body());
        assertEquals(List.of("smartArt=1"), kinds(OfficePackageLoss.compare(registered("word/document.xml", MAIN, "<w:body>" + IMAGE_NAMED + "</w:body>", elsewhere),
                registered("word/document.xml", MAIN, "<w:body>" + IMAGE_NAMED + "</w:body>", new Part(PICTURE.name(), "image/png", REL + "diagramData", PICTURE.body())))));
    }
}
