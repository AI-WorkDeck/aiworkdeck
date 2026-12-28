// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.file.ProjectFileTextExtractor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** dev-board#2810：案件里能读到的文件写着哪些数。 */
class MatterAmountsTest {
    private final ProjectFileRepository rows = mock(ProjectFileRepository.class);
    private final ProjectFileTextExtractor extractor = mock(ProjectFileTextExtractor.class);
    private final List<ProjectFile> matter = new ArrayList<>();
    private final MatterAmounts amounts = new MatterAmounts(rows, extractor);

    @BeforeEach
    void setUp() {
        when(rows.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(7L)).thenReturn(matter);
    }

    private ProjectFile add(String name, String text) throws Exception {
        ProjectFile f = LateChargeFileProbeTest.row(matter.size() + 1L, name);
        f.setFilePath("p/" + name);
        matter.add(f);
        when(extractor.extract(f)).thenReturn(text);
        return f;
    }

    private MatterAmounts.Found read() {
        return amounts.of(List.of(7L), Duration.ofSeconds(20), true, true);
    }

    private boolean has(String n) {
        return read().numbers().contains(new BigDecimal(n));
    }

    @Test
    @DisplayName("读不了的文件跳过，其余照样找；从不发起云端识别")
    void unreadableFilesAreSkipped() throws Exception {
        ProjectFile scan = add("扫描件.pdf", null);
        when(extractor.extract(scan)).thenThrow(new IOException("needs recognition"));
        add("合同.docx", "违约金叁万元整");
        assertTrue(has("30000") && read().clear());
        verify(extractor, never()).extractText(any());
        verify(extractor, never()).extractTextWithoutOcr(any());
    }

    @Test
    @DisplayName("同一遍里记下每份文件写着的法条与利率，文件只读一次（dev-board#2969）")
    void lawsAndRatesAreCollectedInTheSamePass() throws Exception {
        ProjectFile letter = add("函.docx", "依照《民法典》第五百八十五条，年利率24%");
        add("照片说明.txt", "现场照片");
        var legal = read().legal();
        assertEquals(java.util.Set.of(letter.getId()), legal.keySet());
        assertTrue(legal.get(letter.getId()).cites().contains("民法典#585"));
        verify(extractor, times(1)).extract(letter);
    }

    @Test
    @DisplayName("金额与法条各有各的结果：要哪样才找哪样；法条没找完不耽误金额，金额记不全不耽误法条（dev-board#2969）")
    void amountsAndLawsFinishSeparately() throws Exception {
        ProjectFile letter = add("函.docx", "依照《民法典》第五百八十五条，违约金 3 万元");
        var onlyAmounts = amounts.of(List.of(7L), Duration.ofSeconds(20), true, false);
        assertTrue(onlyAmounts.clear() && onlyAmounts.legal().isEmpty());
        var onlyLaws = amounts.of(List.of(7L), Duration.ofSeconds(20), false, true);
        assertTrue(onlyLaws.legalClear() && onlyLaws.numbers().isEmpty());
        assertEquals(java.util.Set.of(letter.getId()), onlyLaws.legal().keySet());

        String huge = "字".repeat(MatterAmounts.MAX_HELD + 1);
        when(extractor.extract(letter)).thenReturn(huge);
        var tooLong = read();
        assertTrue(tooLong.clear(), "the amounts were all looked at");
        assertFalse(tooLong.legalClear());

        when(extractor.extract(letter)).thenReturn("依照《民法典》第五百八十五条\n" + java.util.stream.IntStream.range(1, 300_010).mapToObj(String::valueOf).collect(java.util.stream.Collectors.joining("\n")));
        var manyNumbers = read();
        assertFalse(manyNumbers.clear());
        assertTrue(manyNumbers.legalClear() && manyNumbers.legal().containsKey(letter.getId()));
    }

    @Test
    @DisplayName("一份文件里有一个认不准的数：只跳过它，不让整个案件闭嘴")
    void oneOddNumberDoesNotSilenceTheMatter() throws Exception {
        add("检测报告.docx", "强度 3×10^2 MPa，偏差 1e999");
        add("合同.docx", "违约金 3 万元");
        assertTrue(read().clear() && has("30000"));
    }

    @Test
    @DisplayName("一份文件里不同的数超过 30 万个：记不全，clear 为假，调用方什么都不说")
    void tooManyNumbersSilenceTheNotice() throws Exception {
        add("流水.csv", java.util.stream.IntStream.range(1, 300_010).mapToObj(String::valueOf).collect(java.util.stream.Collectors.joining("\n")));
        assertFalse(read().clear());
    }

    @Test
    @DisplayName("到时限就停；没看完就说不准，clear 为假，调用方什么都不说")
    void theTimeLimitIsKept() throws Exception {
        add("合同.docx", "违约金 3 万元");
        ProjectFile slow = add("大.xlsx", null);
        when(extractor.extract(slow)).thenAnswer(inv -> { Thread.sleep(5_000); return ""; });
        long t0 = System.nanoTime();
        MatterAmounts.Found found = amounts.of(List.of(7L), Duration.ofMillis(500), true, true);
        assertTrue(System.nanoTime() - t0 < 3_000_000_000L);
        assertFalse(found.clear());
        assertFalse(found.legalClear());
    }

    @Test
    @DisplayName("助理自己的草稿不算出处：文件夹里的、挪出去的都不算")
    void theAssistantsOwnDraftsAreNotASource() throws Exception {
        ProjectFile inside = add("草稿.docx", "违约金 2,265 元"), moved = add("催告.docx", "违约金 2,266 元");
        when(rows.findTreeSkeletonByProjectId(7L)).thenReturn(List.of(
                new Object[] {99L, null, true, com.checkba.service.AiAssistantFiles.FOLDER_NAME}, new Object[] {inside.getId(), 99L, false, "草稿.docx"}));
        moved.setMetaJson(AssignmentOutputs.mergedMeta(null, 1L, 2L));
        assertTrue(amounts.draft(moved));
        assertFalse(has("2265") || has("2266"));
    }
}
