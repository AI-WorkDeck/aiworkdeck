// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 结果文件的命名与「同一次运行只存一份」（dev-board#2509）。 */
class AssignmentOutputsTest {

    @Test
    void datesInTheModelsTitleAreDroppedBecauseTheFileNameAddsOne() {
        assertEquals("本案进展简报", AssignmentOutputs.withoutDates("2026-12-18 本案进展简报"));
        assertEquals("星河诉远帆案进展简报", AssignmentOutputs.withoutDates("星河诉远帆案进展简报（2026.12.18）"));
        assertEquals("本周进展", AssignmentOutputs.withoutDates("本周进展 2026年12月18日"));
        assertEquals("进展", AssignmentOutputs.withoutDates("12月18日进展"));
        assertEquals("Weekly update", AssignmentOutputs.withoutDates("Weekly update (2026/12/18)"));
        assertEquals("被告答辩状摘要与风险清单", AssignmentOutputs.withoutDates("被告答辩状摘要与风险清单"));
        assertEquals("2026-12-18", AssignmentOutputs.withoutDates("2026-12-18"), "a title that is only a date is kept");
        assertEquals("第3号补充协议", AssignmentOutputs.withoutDates("第3号补充协议"));
    }

    @Test
    void anOutputIsRecognisedByItsRunId() {
        String meta = AssignmentOutputs.mergedMeta(null, 4L, 77L);
        assertTrue(AssignmentOutputs.isOutputOf(meta, 77L));
        assertFalse(AssignmentOutputs.isOutputOf(meta, 78L));
        assertFalse(AssignmentOutputs.isOutputOf("{\"origin\":\"blank\",\"runId\":77}", 77L));
        assertFalse(AssignmentOutputs.isOutputOf(null, 77L));
    }

    @org.junit.jupiter.api.Test
    void theOutputIsSavedOnceEvenIfTheRunRowWasNotUpdatedBeforeAQuit() {
        com.checkba.service.ProjectFileService fileService = org.mockito.Mockito.mock(com.checkba.service.ProjectFileService.class);
        com.checkba.repository.ProjectFileRepository repo = org.mockito.Mockito.mock(com.checkba.repository.ProjectFileRepository.class);
        com.checkba.service.ai.AiDocxExportService docx = org.mockito.Mockito.mock(com.checkba.service.ai.AiDocxExportService.class);
        com.checkba.storage.ProjectStorageResolver storage = org.mockito.Mockito.mock(com.checkba.storage.ProjectStorageResolver.class);
        AssignmentOutputs outputs = new AssignmentOutputs(fileService, repo, docx, storage,
                org.mockito.Mockito.mock(com.checkba.service.LocalProjectFileChangeService.class));
        com.checkba.model.entity.ProjectFile folder = new com.checkba.model.entity.ProjectFile();
        folder.setId(50L);
        org.mockito.Mockito.when(fileService.ensureFolderPath(org.mockito.ArgumentMatchers.eq(7L), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenReturn(folder);
        java.util.List<com.checkba.model.entity.ProjectFile> inFolder = new java.util.ArrayList<>();
        org.mockito.Mockito.when(repo.findByProjectIdAndParentIdAndIsDeletedFalseOrderBySortOrderAsc(7L, 50L)).thenReturn(inFolder);
        org.mockito.Mockito.when(repo.save(org.mockito.ArgumentMatchers.any())).thenAnswer(inv -> inv.getArgument(0));
        org.mockito.Mockito.when(docx.exportMarkdownToDocx(org.mockito.ArgumentMatchers.eq(7L), org.mockito.ArgumentMatchers.eq(50L),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(inv -> {
                    com.checkba.model.entity.ProjectFile f = new com.checkba.model.entity.ProjectFile();
                    f.setId(900L);
                    f.setName(inv.getArgument(3));
                    f.setUserId(AssignmentOutputs.AGENT_USER_ID);
                    inFolder.add(f);   // the row exists from here on, without the run id in its metadata
                    throw new IllegalStateException("app quit before the metadata was written");
                });
        org.mockito.Mockito.when(repo.findById(900L)).thenAnswer(inv -> java.util.Optional.of(inFolder.get(0)));

        com.checkba.model.entity.AssistantAssignment a = new com.checkba.model.entity.AssistantAssignment();
        a.setId(4L);
        a.setTitle("本案进展");
        com.checkba.model.entity.AssistantAssignmentRun run = new com.checkba.model.entity.AssistantAssignmentRun();
        run.setId(77L);
        run.setProjectId(7L);
        run.setStartedAt(java.time.LocalDateTime.of(2026, 12, 18, 7, 46));
        AssignmentPrompt.Entry entry = new AssignmentPrompt.Entry("本案进展简报", "列了进展。", null, "正文");

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> outputs.save(a, run, entry, java.time.LocalDateTime.of(2026, 12, 18, 7, 47)));
        // relaunch: recovery harvests the same run again, a minute later
        com.checkba.model.entity.ProjectFile again = outputs.save(a, run, entry, java.time.LocalDateTime.of(2026, 12, 18, 7, 48));
        assertEquals(900L, again.getId(), "the file written before the quit is reused");
        assertTrue(AssignmentOutputs.isOutputOf(again.getMetaJson(), 77L));
        org.mockito.Mockito.verify(docx, org.mockito.Mockito.times(1)).exportMarkdownToDocx(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString());
        assertEquals(1, inFolder.size(), "still one file");
    }
}
