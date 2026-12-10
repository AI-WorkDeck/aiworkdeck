// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.storage.ProjectStorageResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * dev-board#2238：模型把「写进这份文档」填成 doc_start_stream(fileId=null, fileName=打开文档的名字)，
 * 旧实现照新建处理、重名 RENAME 出「QA2224-r2 (1).docx」，用户打开着的那份始终是空的。
 * 只认本轮活跃文档、名字逐字相同；其他打开的或相似名文件一律不碰。
 */
class DocumentEditToolsActiveTargetTest {

    private static final long PROJECT_ID = 1L;
    private static final long ACTIVE_ID = 3L;
    private static final long OTHER_OPEN_ID = 4L;
    private static final long NEW_ID = 999L;

    private record Harness(DocumentEditTools tools, ProjectFileService files, EditorBridgeService bridge,
                           ProjectFileRepository repo) {}

    private static ProjectFile file(long id, String name, Long parentId) {
        ProjectFile f = new ProjectFile();
        f.setId(id);
        f.setProjectId(PROJECT_ID);
        f.setName(name);
        f.setFileType("docx");
        f.setParentId(parentId);
        f.setFilePath("projects/" + PROJECT_ID + "/" + name);
        return f;
    }

    private static Harness harness(Path root, Long activeFileId) {
        ProjectFileService files = Mockito.mock(ProjectFileService.class);
        ProjectFileRepository repo = Mockito.mock(ProjectFileRepository.class);
        EditorBridgeService bridge = Mockito.mock(EditorBridgeService.class);
        ProjectStorageResolver resolver = Mockito.mock(ProjectStorageResolver.class);
        when(resolver.projectRoot(anyLong())).thenReturn(root);
        when(resolver.resolve(anyString())).thenAnswer(inv ->
                root.resolve(inv.getArgument(0, String.class).substring(("projects/" + PROJECT_ID + "/").length())));
        when(bridge.getCurrentConversationId()).thenReturn("conv-1");
        when(bridge.executeEditorCommand(anyString(), any())).thenReturn("{\"success\":true}");

        ProjectFile active = file(ACTIVE_ID, "QA2224-r2.docx", null);
        // 另一份同时开着、名字相近的文档：任何情况下都不能被当成目标
        ProjectFile otherOpen = file(OTHER_OPEN_ID, "QA2224-r3.docx", null);
        when(files.findFile(ACTIVE_ID)).thenReturn(Optional.of(active));
        when(files.getFile(ACTIVE_ID)).thenReturn(active);
        when(files.findFile(OTHER_OPEN_ID)).thenReturn(Optional.of(otherOpen));
        when(files.getFile(OTHER_OPEN_ID)).thenReturn(otherOpen);
        when(files.createFile(anyLong(), any(), anyString(), anyString(), any(), any(), anyString(), anyLong(), any()))
                .thenAnswer(inv -> file(NEW_ID, inv.getArgument(2), null));
        when(repo.save(any(ProjectFile.class))).thenAnswer(inv -> inv.getArgument(0));

        ToolContextHolder.set(new ToolContext(PROJECT_ID, "conv-1", 7L, "m", null, null, "run-1", null,
                null, null, activeFileId));
        ProjectContextHolder.setProjectId(String.valueOf(PROJECT_ID));
        return new Harness(new DocumentEditTools(files, repo, bridge, resolver, null, null, null, null), files, bridge, repo);
    }

    @AfterEach
    void clear() {
        ToolContextHolder.clear();
        ProjectContextHolder.clear();
    }

    private static Object openedFileId(Harness h) {
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map<String, Object>> params = (ArgumentCaptor) ArgumentCaptor.forClass(Map.class);
        verify(h.bridge()).executeEditorCommand(eq("doc_open_file_sync"), params.capture());
        return params.getValue().get("fileId");
    }

    private static void verifyNoNewFile(Harness h) {
        verify(h.files(), never()).createFile(anyLong(), any(), anyString(), anyString(), any(), any(),
                anyString(), anyLong(), any());
    }

    @Test
    @DisplayName("fileId=null + 活跃文档的文件名：写进活跃文档，不建「(1)」副本")
    void activeDocumentNameStreamsIntoTheActiveDocument(@TempDir Path dir) {
        Harness h = harness(dir, ACTIVE_ID);

        String out = h.tools().doc_start_stream(null, "QA2224-r2.docx", PROJECT_ID, null);

        assertTrue(out.contains("流式写入模式已激活"), out);
        assertFalse(out.contains("(1)"), out);
        verifyNoNewFile(h);
        assertEquals(ACTIVE_ID, openedFileId(h));
        verify(h.bridge()).setStreamingMode("conv-1", true);
    }

    @Test
    @DisplayName("模型漏写 .docx 也认得出活跃文档")
    void activeDocumentNameWithoutExtension(@TempDir Path dir) {
        Harness h = harness(dir, ACTIVE_ID);

        h.tools().doc_start_stream(null, "QA2224-r2", PROJECT_ID, null);

        verifyNoNewFile(h);
        assertEquals(ACTIVE_ID, openedFileId(h));
    }

    @Test
    @DisplayName("另一份开着的相似名文档：不匹配活跃文档、也不落到那份上，照常新建")
    void otherOpenSimilarNameIsNeverTheTarget(@TempDir Path dir) {
        Harness h = harness(dir, ACTIVE_ID);

        h.tools().doc_start_stream(null, "QA2224-r3.docx", PROJECT_ID, null);

        verify(h.files(), times(1)).createFile(eq(PROJECT_ID), any(), eq("QA2224-r3.docx"), eq("docx"), any(), any(),
                anyString(), anyLong(), any());
        assertEquals(NEW_ID, openedFileId(h));
        verify(h.files(), never()).getFile(ACTIVE_ID);
        verify(h.files(), never()).getFile(OTHER_OPEN_ID);
    }

    @Test
    @DisplayName("只是相似（大小写不同、带「 (1)」）不算同名：照常新建")
    void nearMissNamesCreateANewFile(@TempDir Path dir) {
        for (String name : new String[]{"qa2224-r2.docx", "QA2224-r2 (1).docx", "QA2224-r2 草稿.docx"}) {
            Harness h = harness(dir, ACTIVE_ID);
            h.tools().doc_start_stream(null, name, PROJECT_ID, null);
            assertEquals(NEW_ID, openedFileId(h), name);
            clear();
        }
    }

    @Test
    @DisplayName("没有活跃文档：同名照常新建（旧行为不变）")
    void noActiveDocumentKeepsCreating(@TempDir Path dir) {
        Harness h = harness(dir, null);

        h.tools().doc_start_stream(null, "QA2224-r2.docx", PROJECT_ID, null);

        assertEquals(NEW_ID, openedFileId(h));
    }

    @Test
    @DisplayName("明确指定了另一个文件夹：按新建处理，不改写活跃文档")
    void explicitOtherFolderCreatesANewFile(@TempDir Path dir) {
        Harness h = harness(dir, ACTIVE_ID);
        ProjectFile folder = new ProjectFile();
        folder.setId(50L);
        folder.setProjectId(PROJECT_ID);
        folder.setIsFolder(true);
        folder.setName("草稿");
        when(h.repo().findById(50L)).thenReturn(Optional.of(folder));

        h.tools().doc_start_stream(null, "QA2224-r2.docx", PROJECT_ID, 50L);

        verify(h.files(), times(1)).createFile(eq(PROJECT_ID), eq(50L), eq("QA2224-r2.docx"), eq("docx"), any(), any(),
                anyString(), anyLong(), any());
    }

    @Test
    @DisplayName("插入文本里的空行不变成空段落：连续空行收成一个分段")
    void insertCollapsesBlankLines() {
        assertEquals("民事起诉状\n原告：甲\n被告：乙\n诉讼请求",
                DocumentEditTools.collapseBlankLines("民事起诉状\n\n原告：甲\n\n被告：乙\n \n　\n诉讼请求"));
        assertEquals("一\n二\n", DocumentEditTools.collapseBlankLines("一\r\n\r\n二\n\n"));
        assertEquals("单行", DocumentEditTools.collapseBlankLines("单行"));
        assertEquals("甲\n乙", DocumentEditTools.collapseBlankLines("甲\n乙"));
    }

    @Test
    @DisplayName("doc_insert_at_cursor 下发给编辑器的文本没有空行")
    void insertSendsCollapsedText(@TempDir Path dir) {
        Harness h = harness(dir, ACTIVE_ID);

        h.tools().doc_insert_at_cursor("第一段\n\n第二段\n\n\n第三段", null, null, null);

        verify(h.bridge()).executeEditorCommand(eq("insert_at_cursor"),
                eq(Map.of("text", "第一段\n第二段\n第三段")));
    }
}
