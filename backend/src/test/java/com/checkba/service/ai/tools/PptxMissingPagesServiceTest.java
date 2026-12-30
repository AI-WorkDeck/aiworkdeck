// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.model.entity.ProjectFile;
import com.checkba.service.LangText;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.BackgroundTaskService;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.PptOutcome;
import com.checkba.service.ai.PptxServiceClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Regenerate only the missing slides: the deck language is kept and the original file is never overwritten. */
class PptxMissingPagesServiceTest {

    private PptxTools tools;
    private PptxServiceClient client;
    private ProjectFileService files;
    private EditorBridgeService bridge;
    private PptxMissingPagesService service;
    @org.junit.jupiter.api.io.TempDir Path projectFolder;

    @BeforeEach
    void setUp() throws Exception {
        LangText.reset();
        tools = mock(PptxTools.class);
        client = mock(PptxServiceClient.class);
        files = mock(ProjectFileService.class);
        bridge = mock(EditorBridgeService.class);
        service = new PptxMissingPagesService(tools, client, files, mock(BackgroundTaskService.class), bridge);
        when(client.regenerateMissingPages(anyString(), any(), anyString(), any(), anyBoolean(), any())).thenAnswer(call -> {
            Files.write(Path.of((String) call.getArgument(2)), new byte[]{'P', 'K', 3, 4});
            var r = new PptxServiceClient.PptxGenerationResult();
            r.setSuccess(true);
            r.setPlannedPages(5);
            r.setPagesCount(5);
            r.setMissingPages(List.of());
            return r;
        });
        ProjectFile made = new ProjectFile();
        made.setId(91L);
        made.setName("汇报 (补全).pptx");
        when(tools.saveRegeneratedDeck(any(), eq(42L), eq(3L), anyString(), eq("svc-1"), any())).thenReturn(made);
        when(tools.tempNextTo(eq(42L), eq(3L), anyString()))
                .thenAnswer(call -> projectFolder.resolve("~$awd-pptx-test.tmp"));
    }

    @AfterEach
    void tearDown() {
        LangText.reset();
    }

    private void deck(String meta) {
        ProjectFile f = new ProjectFile();
        f.setId(7L);
        f.setProjectId(42L);
        f.setParentId(3L);
        f.setName("汇报.pptx");
        f.setMetaJson(meta);
        when(files.findFile(7L)).thenReturn(Optional.of(f));
    }

    @Test
    void theLanguageRecordedAtGenerationIsUsedNotTheDefault() {
        deck("{\"pptxServiceProjectId\":\"svc-1\",\"pptxLanguage\":\"en\"}");
        service.retry(42L, 7L, "conv", 5L, false, null);
        verify(client).regenerateMissingPages(eq("svc-1"), eq("en"), anyString(), any(), eq(false), any());
    }

    @Test
    void aDeckWithoutARecordedLanguageUsesTheRequestedOne() {
        deck("{\"pptxServiceProjectId\":\"svc-1\"}");
        service.retry(42L, 7L, "conv", 5L, false, "ja");
        verify(client).regenerateMissingPages(eq("svc-1"), eq("ja"), anyString(), any(), eq(false), any());
    }

    @Test
    void theCompletedDeckIsANewFileAndTheOriginalIsNotOverwritten() throws Exception {
        deck("{\"pptxServiceProjectId\":\"svc-1\",\"pptxLanguage\":\"zh\"}");
        String out = service.retry(42L, 7L, "conv", 5L, false, null);
        verify(tools).saveRegeneratedDeck(any(), eq(42L), eq(3L), eq("汇报 (补全).pptx"), eq("svc-1"), eq("zh"));
        verify(files, never()).overwriteBinaryContent(any(), any(), any(), any());
        verify(bridge, never()).sendReloadFileAction(any());
        verify(bridge).sendClientAction("refresh_files", "conv", null);
        var p = PptOutcome.payload(out, null);
        assertEquals("succeeded", p.get("status"));
        assertEquals(91L, p.get("fileId"));
        assertEquals("汇报 (补全).pptx", p.get("fileName"));
        assertEquals("汇报.pptx", p.get("savedAsNewOf"));
    }

    /** The regenerated deck is written next to its destination: the final rename is atomic and cannot cross disks. */
    @Test
    void theDeckIsWrittenInsideTheDestinationFolder() throws Exception {
        deck("{\"pptxServiceProjectId\":\"svc-1\"}");
        service.retry(42L, 7L, "conv", 5L, false, "zh");
        verify(tools).labelRegeneratedDeck(any(), eq(projectFolder.resolve("~$awd-pptx-test.tmp")), eq(5L), eq("conv")); // dev-board#3049
        verify(tools).tempNextTo(42L, 3L, "汇报 (补全).pptx");
        verify(client).regenerateMissingPages(eq("svc-1"), eq("zh"), eq(projectFolder.resolve("~$awd-pptx-test.tmp").toString()),
                any(), eq(false), any());
        verify(tools).saveRegeneratedDeck(eq(projectFolder.resolve("~$awd-pptx-test.tmp")), eq(42L), eq(3L), anyString(), eq("svc-1"), any());
    }

    /** A save that fails (e.g. a move across disks) says so in plain words, without server paths, and keeps the original. */
    @Test
    void aFailedSaveDoesNotShowServerPaths() throws Exception {
        deck("{\"pptxServiceProjectId\":\"svc-1\"}");
        org.mockito.Mockito.doThrow(new java.nio.file.AtomicMoveNotSupportedException("/tmp/awd-1.pptx", "/Volumes/NAS/projects/42/x.pptx",
                "Cross-device link")).when(tools).saveRegeneratedDeck(any(), any(), any(), anyString(), anyString(), any());
        String out = service.retry(42L, 7L, "conv", 5L, false, "zh");
        assertTrue(!out.contains("/tmp") && !out.contains("/Volumes") && !out.contains("Cross-device"), out);
        assertEquals("SAVE_FAILED", PptOutcome.payload(out, null).get("code"));
        verify(files, never()).overwriteBinaryContent(any(), any(), any(), any());
    }

    @Test
    void anUnexpectedErrorIsReportedWithoutItsText() {
        deck("{\"pptxServiceProjectId\":\"svc-1\"}");
        org.mockito.Mockito.doThrow(new IllegalStateException("boom at /srv/data/projects/42"))
                .when(client).regenerateMissingPages(anyString(), any(), anyString(), any(), anyBoolean(), any());
        String out = service.retry(42L, 7L, "conv", 5L, false, "zh");
        assertTrue(out.startsWith("错误：") && !out.contains("/srv") && !out.contains("boom"), out);
    }

    @Test
    void aCompletedDeckDoesNotStackTheSuffix() {
        assertEquals("汇报 (补全).pptx", PptxMissingPagesService.completedName("汇报 (补全).pptx"));
        assertEquals("汇报 (补全).pptx", PptxMissingPagesService.completedName("汇报 (补全) (1).pptx"));
        assertEquals("汇报 (1) (补全).pptx", PptxMissingPagesService.completedName("汇报 (1).pptx"));
    }

    @Test
    void theCompletedNameFollowsTheAppLanguage() {
        assertEquals("汇报 (补全).pptx", PptxMissingPagesService.completedName("汇报.pptx"));
        com.checkba.service.AppLanguageScope.run("en-US", () ->
                assertEquals("deck (completed).pptx", PptxMissingPagesService.completedName("deck.PPTX")));
    }

    @Test
    void aFailedRetryLeavesTheOriginalAlone() {
        deck("{\"pptxServiceProjectId\":\"svc-1\"}");
        org.mockito.Mockito.doAnswer(call -> {
            var r = new PptxServiceClient.PptxGenerationResult();
            r.setSuccess(false);
            r.setError(PptxServiceClient.imageFailure("busy", null));
            return r;
        }).when(client).regenerateMissingPages(anyString(), any(), anyString(), any(), anyBoolean(), any());
        String out = service.retry(42L, 7L, "conv", 5L, false, "zh");
        assertTrue(out.startsWith("错误："), out);
        verify(files, never()).overwriteBinaryContent(any(), any(), any(), any());
        assertEquals("IMAGES_BUSY", PptOutcome.payload(out, null).get("code"));
    }
}
