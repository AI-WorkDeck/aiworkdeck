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

}
