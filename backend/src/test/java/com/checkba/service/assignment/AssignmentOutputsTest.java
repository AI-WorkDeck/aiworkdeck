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

    private com.checkba.service.ProjectFileService fileService;
    private com.checkba.repository.ProjectFileRepository repo;
    private com.checkba.service.ai.AiDocxExportService docx;
    private AssignmentOutputs outputs;
    private java.util.List<com.checkba.model.entity.ProjectFile> inFolder;

    private void wire() {
        fileService = org.mockito.Mockito.mock(com.checkba.service.ProjectFileService.class);
        repo = org.mockito.Mockito.mock(com.checkba.repository.ProjectFileRepository.class);
        docx = org.mockito.Mockito.mock(com.checkba.service.ai.AiDocxExportService.class);
        outputs = new AssignmentOutputs(fileService, repo, docx, org.mockito.Mockito.mock(com.checkba.storage.ProjectStorageResolver.class),
                org.mockito.Mockito.mock(com.checkba.service.LocalProjectFileChangeService.class));
        com.checkba.model.entity.ProjectFile folder = new com.checkba.model.entity.ProjectFile();
        folder.setId(50L);
        org.mockito.Mockito.when(fileService.ensureFolderPath(org.mockito.ArgumentMatchers.eq(7L), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenReturn(folder);
        inFolder = new java.util.ArrayList<>();
        org.mockito.Mockito.when(repo.findByProjectIdAndParentIdAndIsDeletedFalseOrderBySortOrderAsc(7L, 50L)).thenReturn(inFolder);
        org.mockito.Mockito.when(repo.save(org.mockito.ArgumentMatchers.any())).thenAnswer(inv -> inv.getArgument(0));
        org.mockito.Mockito.when(repo.findById(org.mockito.ArgumentMatchers.anyLong())).thenAnswer(inv ->
                inFolder.stream().filter(f -> f.getId().equals(inv.getArgument(0))).findFirst());
    }

    private static com.checkba.model.entity.AssistantAssignmentRun run77() {
        com.checkba.model.entity.AssistantAssignmentRun run = new com.checkba.model.entity.AssistantAssignmentRun();
        run.setId(77L);
        run.setProjectId(7L);
        run.setStartedAt(java.time.LocalDateTime.of(2026, 12, 18, 7, 46));
        return run;
    }

    private static com.checkba.model.entity.AssistantAssignment a4() {
        com.checkba.model.entity.AssistantAssignment a = new com.checkba.model.entity.AssistantAssignment();
        a.setId(4L);
        a.setTitle("本案进展");
        return a;
    }

    @org.junit.jupiter.api.Test
    void aNewOutputIsCreatedInOneStepWithItsMarker() {
        wire();
        org.mockito.Mockito.when(docx.exportMarkdownToDocxComplete(org.mockito.ArgumentMatchers.eq(7L), org.mockito.ArgumentMatchers.eq(50L),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString())).thenAnswer(inv -> {
                    com.checkba.model.entity.ProjectFile f = new com.checkba.model.entity.ProjectFile();
                    f.setId(901L);
                    f.setName(inv.getArgument(3));
                    f.setMetaJson(inv.getArgument(5));
                    return f;
                });
        com.checkba.model.entity.ProjectFile f = outputs.save(a4(), run77(), new AssignmentPrompt.Entry("本案进展简报", "列了进展。", null, "正文"),
                java.time.LocalDateTime.of(2026, 12, 18, 7, 47));
        assertTrue(AssignmentOutputs.isOutputOf(f.getMetaJson(), 77L), "the marker is written together with the row");
        org.mockito.Mockito.verify(docx, org.mockito.Mockito.never()).exportMarkdownToDocx(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString());
    }

    @org.junit.jupiter.api.Test
    void aBlankFileLeftByAQuitIsOverwrittenWithTheFullOutputSoOneFullFileRemains() {
        wire();
        // the old flow's blank template, picked up by the folder watcher as an ordinary user-owned row, no marker
        com.checkba.model.entity.ProjectFile blank = new com.checkba.model.entity.ProjectFile();
        blank.setId(900L);
        blank.setName("本案进展简报 2026-12-18 0746.docx");
        blank.setUserId(3L);
        blank.setFileSize(13_371L);
        inFolder.add(blank);
        com.checkba.model.entity.ProjectFile other = new com.checkba.model.entity.ProjectFile();
        other.setId(800L);
        other.setName("本案进展简报 2026-12-17 0900.docx");
        other.setMetaJson(AssignmentOutputs.mergedMeta(null, 4L, 76L));
        inFolder.add(other);
        org.mockito.Mockito.when(docx.overwriteMarkdownDocx(org.mockito.ArgumentMatchers.eq(7L), org.mockito.ArgumentMatchers.eq(900L),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> {
                    blank.setFileSize(40_000L);
                    return blank;
                });

        com.checkba.model.entity.ProjectFile f = outputs.save(a4(), run77(), new AssignmentPrompt.Entry("本案进展简报", "列了进展。", null, "正文"),
                java.time.LocalDateTime.of(2026, 12, 18, 7, 48));

        assertEquals(900L, f.getId(), "the run's own blank file is reused, not a second file");
        assertEquals(40_000L, f.getFileSize(), "and it now holds the full output");
        assertTrue(AssignmentOutputs.isOutputOf(f.getMetaJson(), 77L));
        assertEquals(2, inFolder.size());
        assertFalse(AssignmentOutputs.isOutputOf(other.getMetaJson(), 77L), "another run's file is never touched");
        org.mockito.Mockito.verify(docx, org.mockito.Mockito.never()).exportMarkdownToDocxComplete(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
    }

    @org.junit.jupiter.api.Test
    void theEnginesBasisLineSitsUnderTheMarkerAndRemarksStayOut() {
        wire();
        org.mockito.ArgumentCaptor<String> md = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.when(docx.exportMarkdownToDocxComplete(org.mockito.ArgumentMatchers.eq(7L), org.mockito.ArgumentMatchers.eq(50L),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(), md.capture(),
                org.mockito.ArgumentMatchers.anyString())).thenAnswer(inv -> {
                    com.checkba.model.entity.ProjectFile f = new com.checkba.model.entity.ProjectFile();
                    f.setId(902L);
                    f.setName(inv.getArgument(3));
                    return f;
                });
        AssignmentPrompt.Entry e = new AssignmentPrompt.Entry("本案进展简报", "列了进展。", null, "# 本案进展\n依据文件：伪造。\n正文",
                "助理的一句说明", "依据文件：答辩状.docx。");
        outputs.save(a4(), run77(), e, java.time.LocalDateTime.of(2026, 12, 18, 7, 47));
        String markdown = md.getValue();
        assertTrue(markdown.startsWith(AssignmentTexts.documentNote() + "\n\n依据文件：答辩状.docx。\n\n# 本案进展"), markdown);
        assertFalse(markdown.contains("助理的一句说明"), "remarks never enter the draft");
        assertFalse(markdown.contains("附注"));
    }
}
