// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SensitiveRecoveryTest {
    @TempDir Path dir;
    private final SensitiveService service = new SensitiveService();
    private final String password = "test-passphrase-2026";

    private SensitiveService.Options options() {
        return new SensitiveService.Options(List.of("COMPANY", "PHONE", "EMAIL"),
                "TOKEN", List.of("星河", "张三"), List.of(), password);
    }

    @Test
    void shortPasswordsRoundTripWithoutWeakeningEncryptionOrAcceptingBlank() throws Exception {
        Path source = dir.resolve("short.txt");
        Files.writeString(source, "电话13800001111");
        for (String value : List.of("1", "中文", "123456")) {
            var result = service.processFile(source.toString(), new SensitiveService.Options(
                    List.of("PHONE"), "TOKEN", List.of(), List.of(), value));
            assertEquals(Files.readString(source), Files.readString(Path.of(service.restoreFile(
                    result.path(), result.recoveryKit(), value).path())));
            assertThrows(IllegalArgumentException.class, () -> service.restoreFile(result.path(), result.recoveryKit(), value + "x"));
        }
        for (String value : List.of("", "   ")) assertThrows(IllegalArgumentException.class,
                () -> com.checkba.service.sensitive.SensitiveRecoveryKit.validatePassword(value));
    }

    @Test
    void reversibleTextAndEditedOutputUseExactTokens() throws Exception {
        String text = "甲方：北京星河科技有限公司。联系人：张三。电话13800001111。\n张三代表星河签字。";
        Path source = dir.resolve("company.txt");
        Files.writeString(source, text);
        var result = service.processFile(source.toString(), options());
        String masked = Files.readString(Path.of(result.path()));
        assertFalse(masked.contains("张三"));
        assertFalse(masked.contains("星河"));
        assertFalse(result.recoveryKit().contains("张三"));
        assertFalse(result.recoveryKit().contains("13800001111"));
        String restored = service.restoreFile(result.path(), result.recoveryKit(), password).path();
        assertEquals(text, Files.readString(Path.of(restored)));
        Path edited = dir.resolve("edited.md");
        Files.writeString(edited, "审阅意见：\n" + masked + "\n条款有效。");
        assertEquals("审阅意见：\n" + text + "\n条款有效。",
                Files.readString(Path.of(service.restoreFile(edited.toString(), result.recoveryKit(), password).path())));
    }

    @Test
    void wrongPasswordAndUnrelatedMapNeverProduceAFile() throws Exception {
        Path source = dir.resolve("input.txt");
        Files.writeString(source, "电话13800001111");
        var result = service.processFile(source.toString(), options());
        assertThrows(IllegalArgumentException.class,
                () -> service.restoreFile(result.path(), result.recoveryKit(), "wrong-password"));
        var other = service.processFile(source.toString(), options());
        assertThrows(IllegalArgumentException.class,
                () -> service.restoreFile(result.path(), other.recoveryKit(), password));
        try (var files = Files.list(dir)) {
            assertEquals(3, files.count());
        }
    }

    @Test
    void customTermsAreLiteralAndExclusionsAreRespected() throws Exception {
        Path source = dir.resolve("custom.txt");
        String text = "Project(A)+ 是代号。北京星河科技有限公司保留。13800001111";
        Files.writeString(source, text);
        var result = service.processFile(source.toString(), new SensitiveService.Options(
                List.of("COMPANY", "PHONE"), "TOKEN", List.of("Project(A)+"),
                List.of("北京星河科技有限公司"), password));
        String masked = Files.readString(Path.of(result.path()));
        assertFalse(masked.contains("Project(A)+"));
        assertTrue(masked.contains("北京星河科技有限公司保留。"));
        assertFalse(masked.contains("13800001111"));
    }

    @Test
    void docxPreservesUnrelatedRunFormattingAndAllTextNodes() throws Exception {
        Path source = dir.resolve("runs.docx");
        try (var doc = new XWPFDocument()) {
            var p = doc.createParagraph();
            p.createRun().setText("电话：");
            var a = p.createRun(); a.setText("138"); a.setText("0000", 1);
            p.createRun().setText("1111");
            var last = p.createRun(); last.setBold(true); last.setText(" 合同正文");
            doc.createParagraph().createRun().setText("13800001111");
            try (var out = Files.newOutputStream(source)) { doc.write(out); }
        }
        var result = service.processFile(source.toString(), options());
        try (var doc = new XWPFDocument(Files.newInputStream(Path.of(result.path())))) {
            var p = doc.getParagraphs().get(0);
            // Tokens end in a random 12-hex scope that can itself contain "138" (~1 run in 300), so look
            // for the phone digits only outside the tokens.
            var token = com.checkba.service.sensitive.SensitiveTextEngine.TOKEN;
            assertTrue(token.matcher(p.getText()).find(), p.getText());
            assertFalse(token.matcher(p.getText()).replaceAll("").contains("138"), p.getText());
            assertTrue(p.getRuns().get(3).isBold());
            assertEquals(" 合同正文", p.getRuns().get(3).text());
            assertTrue(p.getText().contains(doc.getParagraphs().get(1).getText()));
        }
        var restored = service.restoreFile(result.path(), result.recoveryKit(), password);
        try (var doc = new XWPFDocument(Files.newInputStream(Path.of(restored.path())))) {
            assertEquals("电话：13800001111 合同正文", doc.getParagraphs().get(0).getText());
        }
    }

    @Test
    void previewDoesNotWriteFilesAndReportsZeroMatches() throws Exception {
        Path source = dir.resolve("plain.txt");
        Files.writeString(source, "双方应当履行合同。");
        var preview = service.previewFile(source.toString(), options());
        assertEquals("双方应当履行合同。", preview.text());
        assertTrue(preview.counts().isEmpty());
        try (var files = Files.list(dir)) { assertEquals(1, files.count()); }
    }

    @Test
    void tamperedKitAndForeignTokensAreHandledWithoutInventingOriginals() throws Exception {
        Path source = dir.resolve("source.txt"); Files.writeString(source, "电话13800001111");
        var result = service.processFile(source.toString(), options());
        String kit = result.recoveryKit();
        int index = kit.length() - 12;
        String broken = kit.substring(0, index) + (kit.charAt(index) == 'A' ? 'B' : 'A') + kit.substring(index + 1);
        assertThrows(IllegalArgumentException.class, () -> service.restoreFile(result.path(), broken, password));
        Path edited = dir.resolve("mixed.txt");
        String foreign = "[[公司1_0123456789ab]]";
        Files.writeString(edited, Files.readString(Path.of(result.path())) + foreign);
        var restored = service.restoreFile(edited.toString(), kit, password);
        assertEquals("电话13800001111" + foreign, Files.readString(Path.of(restored.path())));
        assertTrue(restored.warnings().stream().anyMatch(w -> w.contains("不属于")));
    }

    @Test
    void restorationIsOnePassEvenIfOriginalContainsAnotherToken() {
        String a = "[[公司1_0123456789ab]]", b = "[[公司2_0123456789ab]]";
        var map = java.util.Map.of(a, b, b, "original");
        assertEquals(b + "original", com.checkba.service.sensitive.SensitiveTextEngine.apply(a + b,
                com.checkba.service.sensitive.SensitiveTextEngine.restoreEdits(a + b, map)));
    }

    @Test
    void docxTextBoxesAreProcessedAndRestored() throws Exception {
        Path source = dir.resolve("textbox.docx");
        byte[] original;
        try (var doc = new XWPFDocument(); var out = new java.io.ByteArrayOutputStream()) {
            doc.createParagraph().createRun().setText("BODY"); doc.write(out); original = out.toByteArray();
        }
        try (var in = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(original));
             var out = new java.util.zip.ZipOutputStream(Files.newOutputStream(source))) {
            java.util.zip.ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                byte[] bytes = in.readAllBytes();
                if (entry.getName().equals("word/document.xml")) {
                    String xml = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
                    xml = xml.replace("</w:body>", "<w:p><w:r><w:pict><v:shape xmlns:v=\"urn:schemas-microsoft-com:vml\"><v:textbox><w:txbxContent><w:p><w:r><w:t>电话13800001111</w:t></w:r></w:p></w:txbxContent></v:textbox></v:shape></w:pict></w:r></w:p></w:body>");
                    bytes = xml.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                }
                out.putNextEntry(new java.util.zip.ZipEntry(entry.getName())); out.write(bytes); out.closeEntry();
            }
        }
        var result = service.processFile(source.toString(), options());
        var masked = new com.checkba.service.sensitive.SensitiveOoxml(Path.of(result.path())).texts();
        assertTrue(masked.stream().anyMatch(t -> t.equals("BODY")));
        assertFalse(String.join("", masked).contains("13800001111"));
        var restored = service.restoreFile(result.path(), result.recoveryKit(), password);
        assertTrue(String.join("", new com.checkba.service.sensitive.SensitiveOoxml(Path.of(restored.path())).texts()).contains("电话13800001111"));
    }

    @Test
    void outputNamesReuseTheEngineAndRestoreWithTheSameMapping() throws Exception {
        // dev-board#1713 #98：副本名 = 原文件名经同一引擎处理 +「（已脱敏）」，复敏同理还原
        Path source = dir.resolve("disk-123.txt");
        Files.writeString(source, "甲方：北京星河科技有限公司。联系人：张三。");
        var result = service.processFile(source.toString(), options(), "北京星河科技有限公司-张三 起诉状.txt");
        assertTrue(result.name().endsWith("（已脱敏）.txt"), result.name());
        assertTrue(result.name().contains(" 起诉状"), result.name());
        assertFalse(result.name().contains("星河"), result.name());
        assertFalse(result.name().contains("张三"), result.name());
        // 统计只算正文，不把文件名里的命中算进去
        var bare = service.processFile(source.toString(), options(), "plain.txt");
        assertEquals(bare.counts(), result.counts());
        // 登记时加的重名序号在复敏时一并去掉
        String copyName = result.name().replace("（已脱敏）.txt", "（已脱敏） (2).txt");
        var restored = service.restoreFile(result.path(), result.recoveryKit(), password, copyName);
        assertEquals("北京星河科技有限公司-张三 起诉状（已复敏）.txt", restored.name());
        // 没有显示名时退回磁盘文件名；MASK 模式的星号换成全角，避开文件名非法字符
        var masked = service.processFile(source.toString(), new SensitiveService.Options(
                List.of(), "MASK", List.of("张三"), List.of(), null), "张三/合同.txt");
        assertEquals("＊＊_合同（已脱敏）.txt", masked.name());
        assertEquals("disk-123（已脱敏）.txt", service.processFile(source.toString(), options()).name());
    }

    @Test
    void aFileNameWithPartOfAHiddenNameGivesANeutralCopyName() throws Exception {
        // dev-board#2801: the text says the full name, the file name only the short one
        Path source = dir.resolve("disk-9.txt");
        Files.writeString(source, "甲方：青禾示例有限公司。乙方：Bluewater Trading Co., Ltd.");
        for (String mode : List.of("TOKEN", "MASK")) {
            var options = new SensitiveService.Options(List.of("COMPANY"), mode, List.of(), List.of(), mode.equals("TOKEN") ? password : null);
            for (String leaking : List.of("青禾合同.txt", "bluewater NDA.txt", "青禾示例有限公司-青禾 往来函.txt")) {
                var result = service.processFile(source.toString(), options, leaking);
                assertEquals("文件（已脱敏）.txt", result.name(), leaking);
                assertTrue(result.warnings().stream().anyMatch(w -> w.contains("中性的文件名")), leaking);
            }
            // the whole name is replaced as before, and a name that tells nothing stays
            for (String fine : List.of("青禾示例有限公司 采购合同.txt", "采购合同.txt")) {
                var result = service.processFile(source.toString(), options, fine);
                assertTrue(result.name().contains("采购合同"), result.name());
                assertFalse(result.name().contains("青禾示例"), result.name());
                assertTrue(result.warnings().stream().noneMatch(w -> w.contains("中性的文件名")), fine);
            }
        }
        // a word the lawyer chose to keep does not count
        var kept = service.processFile(source.toString(), new SensitiveService.Options(
                List.of("COMPANY"), "TOKEN", List.of(), List.of("青禾"), password), "青禾合同.txt");
        assertEquals("青禾合同（已脱敏）.txt", kept.name());
    }
}
