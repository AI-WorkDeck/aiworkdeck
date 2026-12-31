// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.model.entity.ProjectFile;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.context.ProjectContextHolder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TrackedChangeAiBlockedTest {

    @Test
    @DisplayName("「不给 AI 看」的文件：核对修订时也不读它的原文件")
    void fileKeptFromTheAiIsNotRead() throws Exception {
        EditorBridgeService bridge = mock(EditorBridgeService.class);
        ProjectFileService files = mock(ProjectFileService.class);
        ProjectFile file = new ProjectFile();
        file.setId(77L);
        file.setProjectId(7L);
        file.setName("机密.docx");
        file.setAiBlocked(true);
        byte[] saved = TrackedDocx.of(TrackedDocx.p("", TrackedDocx.del("保密条款")));
        when(files.getFile(77L)).thenReturn(file);
        when(files.getFileBytes(77L)).thenReturn(saved);
        when(files.getFileBytes(eq(77L), anyInt())).thenReturn(saved);
        when(bridge.executeEditorCommand(eq("get_document_text"), any()))
                .thenReturn("{\"success\":true,\"paragraphs\":[{\"index\":0,\"text\":\"保密条款\"}],\"sourceFileId\":\"77\"}");
        when(bridge.executeEditorCommand(eq("list_revisions"), any())).thenReturn("{\"success\":true,\"revisions\":[],\"sourceFileId\":\"77\"}");
        ProjectContextHolder.setProjectId("7");
        try {
            String read = new DocumentEditTools(files, null, bridge, null, null, null, null, null).doc_get_document_text(null, null);
            assertFalse(read.contains("删「"), read);
            verify(files, never()).getFileBytes(any());
            verify(files, never()).getFileBytes(any(), anyInt());
        } finally {
            ProjectContextHolder.clear();
        }
    }
}
