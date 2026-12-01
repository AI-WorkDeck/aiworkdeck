// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.service.sensitive.SensitiveMapping;
import com.checkba.service.sensitive.SensitiveOoxml;
import com.checkba.service.sensitive.SensitiveRecoveryKit;
import com.checkba.service.sensitive.SensitiveTextEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * dev-board#1897: one project mapping across negotiation rounds, restore of a counterparty-edited
 * DOCX with tracked changes/comments, and mapping list edits. All fixtures are synthetic.
 */
class SensitiveMultiRoundTest {
    @TempDir Path dir;
    private final SensitiveService service = new SensitiveService();
    private static final String PASSWORD = "round-trip-2026";
    private static final String CONTENT_TYPES = "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
            + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
            + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
            + "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/></Types>";
    private static final String RELS = "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
            + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/></Relationships>";
    private static final String W = "xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"";

    private SensitiveService.Options options(String... custom) {
        return new SensitiveService.Options(List.of("COMPANY", "PHONE", "EMAIL"), "TOKEN", List.of(custom), List.of(), PASSWORD);
    }

    private static List<String> tokens(String text) {
        List<String> found = new ArrayList<>();
        Matcher m = SensitiveTextEngine.TOKEN.matcher(text);
        while (m.find()) found.add(m.group());
        return found;
    }

    @Test
    void secondRoundReusesFirstRoundCodesAndAppendsNewEntities() throws Exception {
        SensitiveMapping mapping = SensitiveMapping.create();
        Path round1 = dir.resolve("r1.txt");
        Files.writeString(round1, "甲方：北京星河科技有限公司，联系人张三，电话13800001111。");
        var first = service.processFile(round1.toString(), options("张三"), null, mapping);
        String masked1 = Files.readString(Path.of(first.path()));
        List<String> codes1 = tokens(masked1);
        assertEquals(3, codes1.size());

        // Round 2: same company and phone, a new counterparty, and 张三 without the custom term:
        // the mapping alone must still catch him.
        Path round2 = dir.resolve("r2.txt");
        Files.writeString(round2, "乙方：上海云帆贸易有限公司。甲方北京星河科技有限公司由张三签署，电话13800001111。");
        var second = service.processFile(round2.toString(), options(), null, mapping);
        String masked2 = Files.readString(Path.of(second.path()));
        assertFalse(masked2.contains("张三"));
        assertFalse(masked2.contains("星河"));
        List<String> codes2 = tokens(masked2);
        assertTrue(codes2.containsAll(codes1), "old entities keep their codes");
        String newCode = codes2.stream().filter(t -> !codes1.contains(t)).findFirst().orElseThrow();
        assertTrue(newCode.startsWith("[[公司名称4_"), "new entity appended after round 1's three codes: " + newCode);
        assertEquals(1, codes2.stream().map(t -> t.substring(t.length() - 14)).distinct().count(), "one scope per project");

        // Either round restores from the project mapping alone.
        var restored1 = service.restoreFile(first.path(), mapping.restoreMap(), "r1（已脱敏）.txt");
        assertEquals(Files.readString(round1), Files.readString(Path.of(restored1.path())));
        var restored2 = service.restoreFile(second.path(), mapping.restoreMap(), null);
        assertEquals(Files.readString(round2), Files.readString(Path.of(restored2.path())));
        assertTrue(restored2.unresolved().isEmpty());

        // The per-file kit of round 2 stays a v1 kit old clients can read.
        Map<String, String> kit = SensitiveRecoveryKit.decrypt(second.recoveryKit(), PASSWORD);
        assertEquals("上海云帆贸易有限公司", kit.get(newCode));
    }

    @Test
    void mappingEncryptsAndRejectsWrongPassword() throws Exception {
        SensitiveMapping mapping = SensitiveMapping.create();
        mapping.add("北京星河科技有限公司", "COMPANY", "公司", Set.of());
        String sealed = mapping.encrypt(PASSWORD);
        assertTrue(sealed.startsWith(SensitiveMapping.PREFIX));
        assertFalse(sealed.contains("星河"));
        assertTrue(SensitiveRecoveryKit.isProjectMapping(sealed));
        assertEquals(mapping.restoreMap(), SensitiveMapping.decrypt(sealed, PASSWORD).restoreMap());
        assertThrows(IllegalArgumentException.class, () -> SensitiveMapping.decrypt(sealed, PASSWORD + "x"));
        // A mapping never opens as a per-file kit and vice versa.
        assertThrows(IllegalArgumentException.class, () -> SensitiveRecoveryKit.decrypt(sealed, PASSWORD));
        String kit = SensitiveRecoveryKit.encrypt(Map.of("[[公司1_0123456789ab]]", "x"), PASSWORD);
        assertThrows(IllegalArgumentException.class, () -> SensitiveMapping.decrypt(kit, PASSWORD));
    }

    @Test
    void mergeSteersFutureRoundsButEveryTokenRestoresItsOwnText() throws Exception {
        // CEO review #1880 item 3: a token always restores to exactly the text it replaced.
        SensitiveMapping mapping = SensitiveMapping.create();
        Path round1 = dir.resolve("r1.txt");
        Files.writeString(round1, "深圳华晟科技有限公司（下称华晟公司）承担责任。");
        var first = service.processFile(round1.toString(), options("华晟公司"), null, mapping);
        String full = mapping.tokenFor("深圳华晟科技有限公司").orElseThrow();
        String shortName = mapping.tokenFor("华晟公司").orElseThrow();

        mapping.merge(full, List.of(shortName));
        assertEquals(1, mapping.entries.size());
        String variant = mapping.tokenFor("华晟公司").orElseThrow();
        assertNotEquals(shortName, variant);
        assertTrue(variant.startsWith(full.substring(0, full.length() - 15) + "-2_"), "variant of the kept entity: " + variant);

        // Round 2: the short name now shows as a variant of the kept entity …
        Path round2 = dir.resolve("r2.txt");
        Files.writeString(round2, "华晟公司同意，深圳华晟科技有限公司盖章。");
        var second = service.processFile(round2.toString(), options(), null, mapping);
        assertEquals(variant + "同意，" + full + "盖章。", Files.readString(Path.of(second.path())));
        // … and every round restores to its own exact text, before and after the merge.
        assertEquals(Files.readString(round1), Files.readString(Path.of(service.restoreFile(first.path(), mapping.restoreMap(), null).path())));
        assertEquals(Files.readString(round2), Files.readString(Path.of(service.restoreFile(second.path(), mapping.restoreMap(), null).path())));
        for (var e : mapping.restoreMap().entrySet()) {
            assertTrue(Files.readString(round1).contains(e.getValue()) || Files.readString(round2).contains(e.getValue()), e.toString());
        }

        String li = mapping.addTerm(" 李四 ");
        assertEquals("李四", mapping.originalOf(li));
        assertThrows(IllegalArgumentException.class, () -> mapping.addTerm("华晟公司"), "already redacted");
        assertThrows(IllegalArgumentException.class, () -> mapping.addTerm("含" + full), "no placeholder inside a term");
        assertThrows(IllegalArgumentException.class, () -> mapping.merge(full, List.of(full)));
        assertThrows(IllegalArgumentException.class, () -> mapping.merge(full, List.of("[[公司9_" + mapping.scope + "]]")));
    }

    @Test
    void earlierPerFileKitsImportIntoTheMapping() throws Exception {
        Path old = dir.resolve("old.txt");
        Files.writeString(old, "甲方：北京星河科技有限公司，电话13800001111。");
        var legacy = service.processFile(old.toString(), options()); // pre-#1897 round, one-off scope
        Map<String, String> kit = SensitiveRecoveryKit.decrypt(legacy.recoveryKit(), PASSWORD);

        SensitiveMapping mapping = SensitiveMapping.create();
        assertEquals(2, mapping.importKit(kit));
        assertEquals(0, mapping.importKit(kit), "idempotent");
        // Old round restores from the mapping; a new round reuses the old placeholders.
        assertEquals(Files.readString(old), Files.readString(Path.of(
                service.restoreFile(legacy.path(), mapping.restoreMap(), null).path())));
        Path next = dir.resolve("next.txt");
        Files.writeString(next, "电话13800001111，北京星河科技有限公司。");
        String masked = Files.readString(Path.of(service.processFile(next.toString(), options(), null, mapping).path()));
        assertEquals(new HashSet<>(kit.keySet()), new HashSet<>(tokens(masked)));
    }

    // ---- counterparty-edited DOCX ----

    @Test
    void counterpartyTrackedChangesAndCommentsRestoreInsideTheirMarks() throws Exception {
        Path original = dir.resolve("contract.docx");
        writeZip(original, Map.of(
                "[Content_Types].xml", CONTENT_TYPES, "_rels/.rels", RELS,
                "word/document.xml", "<w:document " + W + "><w:body>"
                        + "<w:p><w:r><w:t>甲方：北京星河科技有限公司</w:t></w:r></w:p>"
                        + "<w:p><w:r><w:t>乙方：上海云帆贸易有限公司</w:t></w:r></w:p>"
                        + "<w:p><w:r><w:t>联系电话13800001111</w:t></w:r></w:p>"
                        + "</w:body></w:document>"));
        SensitiveMapping mapping = SensitiveMapping.create();
        var round1 = service.processFile(original.toString(), options(), "contract.docx", mapping);
        String star = mapping.tokenFor("北京星河科技有限公司").orElseThrow();
        String cloud = mapping.tokenFor("上海云帆贸易有限公司").orElseThrow();
        String phone = mapping.tokenFor("13800001111").orElseThrow();
        assertFalse(read(Path.of(round1.path()), "word/document.xml").contains("星河"));

        // The counterparty's returned version: deletes 甲方's name with tracking, inserts a sentence
        // reusing 乙方's code, bolds half of the phone placeholder (runs split by formatting), comments
        // with a placeholder, and types inside one copy of 甲方's code (damaged).
        int cut = phone.length() / 2;
        String returned = "<w:document " + W + "><w:body>"
                + "<w:p><w:r><w:t>甲方：</w:t></w:r><w:del w:id=\"1\" w:author=\"Counterparty\"><w:r><w:delText>" + star + "</w:delText></w:r></w:del>"
                + "<w:ins w:id=\"2\" w:author=\"Counterparty\"><w:r><w:t>（待定）</w:t></w:r></w:ins></w:p>"
                + "<w:p><w:r><w:t>乙方：" + cloud + "</w:t></w:r><w:ins w:id=\"3\" w:author=\"Counterparty\"><w:r><w:t>，即" + cloud + "</w:t></w:r></w:ins></w:p>"
                + "<w:p><w:commentRangeStart w:id=\"0\"/><w:r><w:t>联系电话" + phone.substring(0, cut) + "</w:t></w:r><w:r><w:rPr><w:b/></w:rPr><w:t>" + phone.substring(cut) + "</w:t></w:r><w:commentRangeEnd w:id=\"0\"/></w:p>"
                + "<w:p><w:r><w:t>备注：" + star.substring(0, 5) + "X" + star.substring(5) + "</w:t></w:r></w:p>"
                + "</w:body></w:document>";
        String comments = "<w:comments " + W + "><w:comment w:id=\"0\" w:author=\"Counterparty\"><w:p><w:r><w:t>请确认" + cloud + "的电话</w:t></w:r></w:p></w:comment></w:comments>";
        Path edited = dir.resolve("contract-returned.docx");
        writeZip(edited, Map.of("[Content_Types].xml", CONTENT_TYPES, "_rels/.rels", RELS,
                "word/document.xml", returned, "word/comments.xml", comments));

        var restored = service.restoreFile(edited.toString(), mapping.restoreMap(), "contract-returned.docx");
        String body = read(Path.of(restored.path()), "word/document.xml");
        // Deleted placeholder → restored inside the same w:del as deleted text.
        assertTrue(body.matches("(?s).*<w:del [^>]*w:author=\"Counterparty\"[^>]*><w:r><w:delText[^>]*>北京星河科技有限公司</w:delText></w:r></w:del>.*"), body);
        // Inserted placeholder → restored inside the counterparty's w:ins.
        assertTrue(body.matches("(?s).*<w:ins [^>]*><w:r><w:t[^>]*>，即上海云帆贸易有限公司</w:t></w:r></w:ins>.*"), body);
        assertTrue(body.contains("乙方：上海云帆贸易有限公司"));
        // Split by formatting: the value lands in the first run, the bold run is emptied but kept.
        assertTrue(body.contains("联系电话13800001111"), body);
        assertTrue(body.contains("<w:b/>"));
        assertTrue(read(Path.of(restored.path()), "word/comments.xml").contains("请确认上海云帆贸易有限公司的电话"));
        // The typed-in copy is reported, never guessed.
        assertEquals(1, restored.unresolved().size(), restored.unresolved().toString());
        assertEquals("damaged", restored.unresolved().get(0).get("reason"));
        assertFalse(restored.unresolved().toString().contains("星河"));
        assertEquals(5, restored.counts().get("RESTORED")); // 4 in the body + 1 in the comment
    }

    @Test
    void placeholderSplitAcrossARevisionEdgeIsReportedNotMisplaced() throws Exception {
        SensitiveMapping mapping = SensitiveMapping.create();
        String code = mapping.add("北京星河科技有限公司", "COMPANY", "公司", Set.of());
        String other = mapping.add("上海云帆贸易有限公司", "COMPANY", "公司", Set.of());
        Path edited = dir.resolve("split.docx");
        writeZip(edited, Map.of("[Content_Types].xml", CONTENT_TYPES, "_rels/.rels", RELS,
                "word/document.xml", "<w:document " + W + "><w:body><w:p><w:r><w:t>" + code.substring(0, 6) + "</w:t></w:r>"
                        + "<w:ins w:id=\"1\" w:author=\"C\"><w:r><w:t>" + code.substring(6) + "</w:t></w:r></w:ins></w:p>"
                        + "<w:p><w:r><w:t>" + other + "与[[公司7_0123456789ab]]</w:t></w:r></w:p></w:body></w:document>"));
        var restored = service.restoreFile(edited.toString(), mapping.restoreMap(), null);
        String body = read(Path.of(restored.path()), "word/document.xml");
        assertTrue(body.contains(code.substring(6)), "untouched across the revision edge");
        var reasons = restored.unresolved().stream().map(u -> u.get("reason") + ":" + u.get("placeholder")).toList();
        assertTrue(reasons.contains("split:" + code), reasons.toString());
        assertTrue(reasons.contains("unknown:[[公司7_0123456789ab]]"), reasons.toString());
        assertTrue(body.contains("上海云帆贸易有限公司"));
    }

    @Test
    void redactionStillSeesTextAcrossRevisionMarks() throws Exception {
        // Splitting at revision edges is for restore only: detection must not miss a name whose
        // halves sit in different marks (missing would leak).
        Path source = dir.resolve("tracked.docx");
        writeZip(source, Map.of("[Content_Types].xml", CONTENT_TYPES, "_rels/.rels", RELS,
                "word/document.xml", "<w:document " + W + "><w:body><w:p><w:r><w:t>电话1380000</w:t></w:r>"
                        + "<w:ins w:id=\"1\" w:author=\"C\"><w:r><w:t>1111</w:t></w:r></w:ins></w:p></w:body></w:document>"));
        var result = service.processFile(source.toString(), options(), null, SensitiveMapping.create());
        assertFalse(String.join("", new SensitiveOoxml(Path.of(result.path())).texts()).contains("1380000"));
    }

    static void writeZip(Path target, Map<String, String> parts) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (var part : new TreeMap<>(parts).entrySet()) {
                zip.putNextEntry(new ZipEntry(part.getKey()));
                zip.write(part.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        Files.write(target, out.toByteArray());
    }

    static String read(Path zipFile, String part) throws Exception {
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(zipFile))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.getName().equals(part)) return new String(zip.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("missing part " + part);
    }

    /** Every XML part of the package, for leak checks. */
    static String allXml(Path zipFile) throws Exception {
        StringBuilder all = new StringBuilder();
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(zipFile))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                byte[] bytes = zip.readAllBytes();
                if (entry.getName().endsWith(".xml")) all.append(new String(bytes, StandardCharsets.UTF_8));
            }
        }
        return all.toString();
    }
}
