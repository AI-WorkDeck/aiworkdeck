// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.DocumentTextService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.file.ProjectFileTextExtractor;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** dev-board#2810：什么叫「全部文件都读全了」。拿不准就是没读全。 */
class MatterAmountsTest {
    private final ProjectFileRepository rows = mock(ProjectFileRepository.class);
    private final ProjectFileService storage = mock(ProjectFileService.class);
    private final ProjectFileTextExtractor extractor = mock(ProjectFileTextExtractor.class);
    private final List<ProjectFile> matter = new ArrayList<>();
    private final MatterAmounts amounts = new MatterAmounts(rows, storage, new DocumentTextService(null), extractor);

    @BeforeEach
    void setUp() {
        when(rows.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(7L)).thenReturn(matter);
    }

    private ProjectFile add(String name, byte[] bytes) throws Exception {
        ProjectFile f = new ProjectFile();
        f.setId(matter.size() + 1L);
        f.setProjectId(7L);
        f.setIsFolder(false);
        f.setName(name);
        matter.add(f);
        when(storage.getFileBytes(eq(f.getId()), anyInt())).thenReturn(bytes);
        return f;
    }

    private MatterAmounts.Found read() {
        return amounts.of(List.of(7L), Duration.ofSeconds(20));
    }

    private boolean has(String n) {
        return read().numbers().contains(new BigDecimal(n));
    }

    private static byte[] text(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static byte[] docx(String text, int imageBytes) throws Exception {
        try (XWPFDocument doc = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            var run = doc.createParagraph().createRun();
            run.setText(text);
            if (imageBytes > 0) {
                byte[] noise = new byte[imageBytes];
                new java.util.Random(1).nextBytes(noise);
                run.addPicture(new ByteArrayInputStream(noise), XWPFDocument.PICTURE_TYPE_PNG, "a.png", 9525, 9525);
            }
            doc.write(out);
            return out.toByteArray();
        }
    }

    private static byte[] pdf(int imageSide, String... pages) throws Exception {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (String text : pages) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream c = new PDPageContentStream(doc, page)) {
                    if (imageSide > 0) c.drawImage(LosslessFactory.createFromImage(doc, new BufferedImage(imageSide, imageSide, BufferedImage.TYPE_INT_RGB)), 0, 0, 50, 50);
                    c.beginText();
                    c.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    c.newLineAtOffset(50, 700);
                    c.showText(text);
                    c.endText();
                }
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    @Test
    @DisplayName("Word、有文字层的 PDF、纯文本都读全：complete，数都在")
    void aMatterThatCanBeReadInFull() throws Exception {
        add("合同.docx", docx("违约金为人民币叁万元整", 0));
        add("letter.pdf", pdf(100, "The late charge is RMB 4,321 in total.", "Second page with plenty of text."));
        add("记录.txt", text("已还利息 6,000 元"));
        assertTrue(read().complete());
        assertTrue(has("30000") && has("4321") && has("6000"));
        assertTrue(amounts.of(List.of(8L), Duration.ofSeconds(5)).complete(), "a matter with no files");
    }

    @Test
    @DisplayName("有一份读不全就不算：各种情形，能读到的数照样收")
    void oneFileThatIsNotReadInFullIsEnough() throws Exception {
        record Case(String name, byte[] bytes) {}
        String page = "This page has a perfectly good text layer.";
        for (Case c : List.of(new Case("旧版.doc", text("x")), new Case("照片.jpg", text("x")), new Case("录音.m4a", text("x")), new Case("包.zip", text("x")),
                new Case("丢失.docx", null), new Case("坏的.docx", text("not a zip")), new Case("空白.docx", docx("", 0)),
                new Case("带扫描页图.docx", docx("合同全文如下", 60_000)), new Case("乱码.txt", text("金额\uFFFD元")),
                new Case("夹扫描页.pdf", pdf(0, page, "1")), new Case("整页大图.pdf", pdf(900, page)), new Case("坏的.pdf", text("x")))) {
            matter.clear();
            add("合同.txt", text("违约金 3 万元"));
            add(c.name(), c.bytes());
            assertFalse(read().complete(), c.name());
            assertTrue(has("30000"), c.name());
        }
        matter.clear();
        add("合同.docx", docx("合同全文，页眉有徽标", 5_000));
        assertTrue(read().complete(), "a small logo is not a scanned page");
    }

    @Test
    @DisplayName("超出长度、大小、份数、时间上限：按没读全")
    void everyLimitCountsAsNotReadInFull() throws Exception {
        ProjectFile big = add("大.txt", null);
        when(storage.getFileBytes(eq(big.getId()), anyInt())).thenThrow(new ProjectFileService.FileReadLimitException());
        assertFalse(read().complete());
        matter.clear();
        // 不重复的字：重复的压得太狠，POI 会当成压缩炸弹拒收，测不到截断
        StringBuilder lots = new StringBuilder("违约金 3 万元");
        new java.util.Random(1).ints(MatterAmounts.MAX_CHARS + 10L, 0x4E00, 0x9FA5).forEach(c -> lots.append((char) c));
        add("长.docx", docx(lots.toString(), 0));
        MatterAmounts.Found cut = read();
        assertTrue(cut.numbers().contains(new BigDecimal("30000")), "the file itself was read");
        assertFalse(cut.complete(), "cut silently at five million characters");
        matter.clear();
        for (int i = 0; i <= MatterAmounts.MAX_FILES; i++) add("a" + i + ".txt", text("1"));
        assertFalse(read().complete());
        matter.clear();
        ProjectFile slow = add("慢.txt", null);
        when(storage.getFileBytes(eq(slow.getId()), anyInt())).thenAnswer(inv -> { Thread.sleep(5_000); return text("1"); });
        long t0 = System.nanoTime();
        assertFalse(amounts.of(List.of(7L), Duration.ofMillis(200)).complete());
        assertTrue(System.nanoTime() - t0 < 3_000_000_000L);
    }

    @Test
    @DisplayName("扫描件以前识别过的文字能用来找数，但仍不算读全；从不发起识别")
    void cachedRecognitionHelpsButNeverCounts() throws Exception {
        ProjectFile scan = add("扫描件.pdf", pdf(0, "1"));
        when(extractor.extractTextWithoutOcr(scan)).thenReturn("--- 第 1 页 ---\n违约金 5,000 元");
        assertFalse(read().complete());
        assertTrue(has("5000"));
        verify(extractor, never()).extractText(any());
    }

    @Test
    @DisplayName("助理自己的草稿：文件夹里的跳过；挪出去的不算出处，并且拿不准")
    void theAssistantsOwnDraftsAreNotASource() throws Exception {
        add("合同.txt", text("月租金 3 万元"));
        ProjectFile inside = add("草稿.txt", text("违约金 2,265 元"));
        when(rows.findTreeSkeletonByProjectId(7L)).thenReturn(List.of(
                new Object[] {99L, null, true, com.checkba.service.AiAssistantFiles.FOLDER_NAME}, new Object[] {inside.getId(), 99L, false, "草稿.txt"}));
        assertTrue(read().complete());
        assertFalse(has("2265"));
        ProjectFile moved = add("催告.txt", text("违约金 2,266 元"));
        moved.setMetaJson(AssignmentOutputs.mergedMeta(null, 1L, 2L));
        assertTrue(amounts.draft(moved));
        assertFalse(read().complete());
        assertFalse(has("2266"));
    }
}
