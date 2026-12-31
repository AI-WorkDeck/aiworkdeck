// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.model.entity.ProjectFile;
import com.checkba.service.ProjectFileService;
import com.checkba.storage.StorageService;
import com.checkba.storage.StorageServiceFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 文档检查点按 (conversationId, fileId) 存的修复。
 *
 * 背景：此前 key 只有 conversationId，幂等判据 `checkpoints.containsKey(conversationId)`
 * 完全不看 fileId。同一轮里 doc_open_file 切换活跃文档后，第二个文件的第一次修改类工具
 * 执行前 ensureCheckpoint 会因为"本会话已有快照"直接跳过——第二个文件从未被快照。
 * restore() 用的是第一个文件的快照：覆盖 A、对 A 发 reload，却告诉用户"本轮所有修改已丢弃"
 * ——用户这一轮真正改的是 B，B 的修改一个都没回退。
 */
class DocumentCheckpointServiceTest {

    private ProjectFileService projectFileService;
    private StorageService storage;
    private EditorBridgeService editorBridgeService;
    private DocumentCheckpointService service;
    private com.checkba.service.ProjectMemberService members;

    private ProjectFile fileOf(Long id, String name, String path) {
        ProjectFile f = new ProjectFile();
        f.setId(id);
        f.setName(name);
        f.setFilePath(path);
        return f;
    }

    @BeforeEach
    void setUp() {
        projectFileService = mock(ProjectFileService.class);
        StorageServiceFactory storageServiceFactory = mock(StorageServiceFactory.class);
        storage = mock(StorageService.class);
        when(storageServiceFactory.getStorageService()).thenReturn(storage);
        editorBridgeService = mock(EditorBridgeService.class);
        when(editorBridgeService.executeEditorCommand(eq("doc_checkpoint_restore"), any())).thenReturn("{\"success\":true}");
        when(editorBridgeService.isEditorConnected(anyString())).thenReturn(true);
        members = mock(com.checkba.service.ProjectMemberService.class);
        when(members.hasWritePermission(any(), any())).thenReturn(true);
        service = new DocumentCheckpointService(projectFileService, storageServiceFactory, editorBridgeService, new com.fasterxml.jackson.databind.ObjectMapper(), members);
    }

    @Test
    @DisplayName("修复：同一轮里两个不同文件各自建快照，不会因为「本会话已有快照」互相顶掉")
    void ensureCheckpointKeepsSnapshotsForEachFileIndependently() throws Exception {
        when(projectFileService.getFile(1L)).thenReturn(fileOf(1L, "A.docx", "projects/1/A.docx"));
        when(projectFileService.getFile(2L)).thenReturn(fileOf(2L, "B.docx", "projects/1/B.docx"));
        when(projectFileService.getFileBytes(1L)).thenReturn("内容A".getBytes());
        when(projectFileService.getFileBytes(2L)).thenReturn("内容B".getBytes());
        when(storage.load(org.mockito.ArgumentMatchers.contains("1_")))
                .thenReturn(new ByteArrayResource("内容A".getBytes()));
        when(storage.load(org.mockito.ArgumentMatchers.contains("2_")))
                .thenReturn(new ByteArrayResource("内容B".getBytes()));

        service.ensureCheckpoint("conv-1", 1L, 7L);
        service.ensureCheckpoint("conv-1", 2L, 7L);

        // 两个文件的快照都要存在——用 restore() 的行为反向验证：应同时覆盖 A 与 B，
        // 而不是只覆盖第一个文件（这正是修复前的故障现象）
        String result = service.restore("conv-1", 7L);

        assertTrue(result.contains("A.docx"), "应包含第一个文件：" + result);
        assertTrue(result.contains("B.docx"), "应包含第二个文件，修复前这里会漏掉：" + result);
        verify(storage).save(eq("projects/1/A.docx"), any());
        verify(storage).save(eq("projects/1/B.docx"), any());
        verify(editorBridgeService).executeEditorCommand(eq("doc_checkpoint_restore"),
                org.mockito.ArgumentMatchers.argThat(p -> p.get("fileId").equals(1L) && p.get("phase").equals("reload")));
        verify(editorBridgeService).executeEditorCommand(eq("doc_checkpoint_restore"),
                org.mockito.ArgumentMatchers.argThat(p -> p.get("fileId").equals(2L) && p.get("phase").equals("reload")));
    }

    /** dev-board#2793: the front end reports the withdrawal on this mark; "undo this AI run" is reported by the chat panel itself. */
    @Test
    void onlyTheConfirmedCardRestoreIsMarkedAndOnlyOnce() throws Exception {
        for (long id : new long[]{1L, 2L}) {
            when(projectFileService.getFile(id)).thenReturn(fileOf(id, id + ".docx", "projects/1/" + id + ".docx"));
            when(projectFileService.getFileBytes(id)).thenReturn("before".getBytes());
        }
        when(storage.load(anyString())).thenAnswer(inv -> new ByteArrayResource("before".getBytes()));
        java.util.List<String> marked = new java.util.ArrayList<>();
        when(editorBridgeService.executeEditorCommand(eq("doc_checkpoint_restore"), any())).thenAnswer(inv -> {
            java.util.Map<?, ?> params = inv.getArgument(1);
            if (Boolean.TRUE.equals(params.get("lawyerConfirmed"))) marked.add(String.valueOf(params.get("phase")));
            return "{\"success\":true}";
        });
        service.ensureCheckpoint("conv-1", 1L, 7L);
        service.ensureCheckpoint("conv-1", 2L, 7L);
        assertEquals(java.util.List.of("1.docx", "2.docx"), service.restoreForUser("conv-1", 7L).outcome().restored());
        assertEquals(java.util.List.of(), marked);

        service.ensureCheckpoint("conv-1", 1L, 7L);
        service.ensureCheckpoint("conv-1", 2L, 7L);
        assertTrue(service.restore("conv-1", 7L).contains("已将"));
        assertEquals(java.util.List.of("reload"), marked);
        assertTrue(service.restore("conv-1", 7L).startsWith("Error:"), "nothing left to restore");
        assertEquals(1, marked.size());
    }

    @Test
    void restoreWaitsForSaveQuiescenceBeforeWritingAndForReloadBeforeSuccess() throws Exception {
        ProjectFile file = fileOf(1L, "A.docx", "projects/1/A.docx");
        when(projectFileService.getFile(1L)).thenReturn(file);
        when(projectFileService.getFileBytes(1L)).thenReturn("baseline".getBytes());
        when(storage.load(anyString())).thenReturn(new ByteArrayResource("baseline".getBytes()));
        service.ensureCheckpoint("conv-1", 1L, 7L);
        java.util.List<String> order = new java.util.ArrayList<>();
        doAnswer(inv -> { order.add("store"); return null; }).when(storage).save(eq(file.getFilePath()), any());
        when(editorBridgeService.executeEditorCommand(eq("doc_checkpoint_restore"), any())).thenAnswer(inv -> {
            java.util.Map<?, ?> params = inv.getArgument(1);
            order.add(String.valueOf(params.get("phase")));
            assertEquals(1L, params.get("fileId"));
            return "{\"success\":true}";
        });
        assertTrue(service.restore("conv-1", 7L).contains("已将"));
        assertEquals(java.util.List.of("prepare", "store", "reload"), order);
    }

    @Test
    void failedPrepareCannotOverwriteStorageOrClaimRecovery() throws Exception {
        ProjectFile file = fileOf(1L, "A.docx", "projects/1/A.docx");
        when(projectFileService.getFile(1L)).thenReturn(file);
        when(projectFileService.getFileBytes(1L)).thenReturn("baseline".getBytes());
        when(storage.load(anyString())).thenReturn(new ByteArrayResource("baseline".getBytes()));
        service.ensureCheckpoint("conv-1", 1L, 7L);
        when(editorBridgeService.executeEditorCommand(eq("doc_checkpoint_restore"), any()))
                .thenReturn("{\"error\":\"editor unavailable\"}");
        assertTrue(service.restore("conv-1", 7L).startsWith("Error:"));
        verify(storage, never()).save(eq(file.getFilePath()), any());
        var phases = org.mockito.ArgumentCaptor.forClass(java.util.Map.class);
        verify(editorBridgeService, times(2)).executeEditorCommand(eq("doc_checkpoint_restore"), phases.capture());
        assertEquals("prepare", phases.getAllValues().get(0).get("phase"));
        assertEquals("abort", phases.getAllValues().get(1).get("phase"));
        assertEquals(phases.getAllValues().get(0).get("restoreId"), phases.getAllValues().get(1).get("restoreId"));
    }

    @Test
    void failedReloadCannotClaimThatEditorRecovered() throws Exception {
        ProjectFile file = fileOf(1L, "A.docx", "projects/1/A.docx");
        when(projectFileService.getFile(1L)).thenReturn(file);
        when(projectFileService.getFileBytes(1L)).thenReturn("baseline".getBytes());
        when(storage.load(anyString())).thenReturn(new ByteArrayResource("baseline".getBytes()));
        service.ensureCheckpoint("conv-1", 1L, 7L);
        when(editorBridgeService.executeEditorCommand(eq("doc_checkpoint_restore"), any())).thenAnswer(inv -> {
            java.util.Map<?, ?> params = inv.getArgument(1);
            return "reload".equals(params.get("phase")) ? "{\"error\":\"load failed\"}" : "{\"success\":true}";
        });
        String result = service.restore("conv-1", 7L);
        assertTrue(result.startsWith("Error:"), result);
        assertFalse(result.contains("已完成重新加载"));
    }

    @Test
    @DisplayName("幂等：同一文件重复 ensureCheckpoint 只建一次快照（不因为改了别的文件而重建）")
    void ensureCheckpointIsIdempotentPerFile() throws Exception {
        when(projectFileService.getFile(1L)).thenReturn(fileOf(1L, "A.docx", "projects/1/A.docx"));
        when(projectFileService.getFileBytes(1L)).thenReturn("v1".getBytes());

        service.ensureCheckpoint("conv-1", 1L, 7L);
        service.ensureCheckpoint("conv-1", 1L, 7L); // 重复调用（同一文件的下一个修改类工具执行前也会调）
        service.ensureCheckpoint("conv-1", 1L, 7L);

        verify(projectFileService, times(1)).getFileBytes(1L);
        verify(storage, times(1)).save(any(), any());
    }

    @Test
    @DisplayName("hasCheckpoint / clearForNewRun 对齐新的按文件存储语义")
    void hasCheckpointAndClearForNewRun() throws Exception {
        assertFalse(service.hasCheckpoint("conv-1"));

        when(projectFileService.getFile(1L)).thenReturn(fileOf(1L, "A.docx", "projects/1/A.docx"));
        when(projectFileService.getFileBytes(1L)).thenReturn("v1".getBytes());
        service.ensureCheckpoint("conv-1", 1L, 7L);
        assertTrue(service.hasCheckpoint("conv-1"));

        service.clearForNewRun("conv-1");
        assertFalse(service.hasCheckpoint("conv-1"), "新一轮开始应清空上一轮全部文件的快照");
        assertTrue(service.restore("conv-1", 7L).startsWith("Error"), "清空后 restore 应回落到既有的无快照提示");
    }

    @Test
    @DisplayName("修复：clearForNewRun 要把存储里的 blob 一并删掉，不能只摘内存条目")
    void clearForNewRunDeletesUnderlyingStorageBlob() throws Exception {
        when(projectFileService.getFile(1L)).thenReturn(fileOf(1L, "A.docx", "projects/1/A.docx"));
        when(projectFileService.getFileBytes(1L)).thenReturn("v1".getBytes());
        service.ensureCheckpoint("conv-1", 1L, 7L);

        org.mockito.ArgumentCaptor<String> savedKey = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(storage).save(savedKey.capture(), any());

        service.clearForNewRun("conv-1");

        verify(storage).delete(eq(savedKey.getValue()));
    }

    @Test
    @DisplayName("清理时存储删除失败只记日志，不阻断新一轮：内存条目照样摘除")
    void clearForNewRunToleratesStorageDeleteFailure() throws Exception {
        when(projectFileService.getFile(1L)).thenReturn(fileOf(1L, "A.docx", "projects/1/A.docx"));
        when(projectFileService.getFileBytes(1L)).thenReturn("v1".getBytes());
        service.ensureCheckpoint("conv-1", 1L, 7L);
        org.mockito.Mockito.doThrow(new RuntimeException("存储抖动"))
                .when(storage).delete(any());

        service.clearForNewRun("conv-1");

        assertFalse(service.hasCheckpoint("conv-1"), "即便物理删除失败，内存登记也应正常清空");
    }

    @Test
    @DisplayName("单文件完成重载后才确认该文件修改已丢弃")
    void singleFileRestoreMessageConfirmsCompletedReload() throws Exception {
        when(projectFileService.getFile(1L)).thenReturn(fileOf(1L, "合同.docx", "projects/1/合同.docx"));
        when(projectFileService.getFileBytes(1L)).thenReturn("内容".getBytes());
        when(storage.load(any())).thenReturn(new ByteArrayResource("内容".getBytes()));

        service.ensureCheckpoint("conv-1", 1L, 7L);
        String result = service.restore("conv-1", 7L);

        assertTrue(result.contains("已将《合同.docx》恢复到本轮开始前的快照"), result);
        assertTrue(result.contains("编辑器已完成重新加载。这些文件的本轮修改（含修订）已丢弃"), result);
    }
    @Test
    void writeStateRemainsActiveThroughStorageAndEndsBeforeLostReloadOrAbort() throws Exception {
        for (String failure : new String[] {"none", "prepare", "storage"}) {
            setUp();
            when(projectFileService.getFile(1L)).thenReturn(fileOf(1L, "A.docx", "projects/1/A.docx"));
            when(projectFileService.getFileBytes(1L)).thenReturn("baseline".getBytes());
            when(storage.load(anyString())).thenReturn(new ByteArrayResource("baseline".getBytes()));
            service.ensureCheckpoint("conv-1", 1L, 7L);
            var token = new java.util.concurrent.atomic.AtomicReference<String>();
            doAnswer(inv -> {
                assertTrue(service.restoreMayWrite("conv-1", 1L, token.get()), "storage call is still in flight");
                if (failure.equals("storage")) throw new java.io.IOException("write failed");
                return null;
            }).when(storage).save(eq("projects/1/A.docx"), any());
            when(editorBridgeService.executeEditorCommand(eq("doc_checkpoint_restore"), any())).thenAnswer(inv -> {
                java.util.Map<?, ?> params = inv.getArgument(1);
                String id = (String) params.get("restoreId");
                token.set(id);
                String phase = (String) params.get("phase");
                if (phase.equals("prepare")) {
                    assertTrue(service.restoreMayWrite("conv-1", 1L, id));
                    org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                            () -> service.restoreMayWrite("other-conversation", 1L, id));
                    org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                            () -> service.restoreMayWrite("conv-1", 2L, id));
                    return failure.equals("prepare") ? "{\"error\":\"timeout\"}" : "{\"success\":true}";
                }
                assertFalse(service.restoreMayWrite("conv-1", 1L, id), "lost editor ACK cannot retain a storage-write lock");
                return "{\"error\":\"SSE disconnected\"}";
            });
            assertTrue(service.restore("conv-1", 7L).startsWith("Error"));
            assertFalse(service.restoreMayWrite("conv-1", 1L, token.get()));
        }
    }

    @Test
    @DisplayName("TTL 清理：过期快照从内存移除并删除存储 blob，未过期的保留")
    void cleanupExpiredCheckpointsRemovesOnlyExpiredOnes() throws Exception {
        when(projectFileService.getFile(1L)).thenReturn(fileOf(1L, "A.docx", "projects/1/A.docx"));
        when(projectFileService.getFileBytes(1L)).thenReturn("v1".getBytes());
        service.ensureCheckpoint("conv-old", 1L, 7L);
        org.mockito.ArgumentCaptor<String> savedKey = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(storage).save(savedKey.capture(), any());

        // 未过期：TTL 之内不清理
        long freshNow = System.currentTimeMillis() + 1000;
        assertEquals(0, service.cleanupExpiredCheckpoints(freshNow));
        assertTrue(service.hasCheckpoint("conv-old"));
        verify(storage, never()).delete(any());

        // 已过期：内存条目移除，且调用 storage.delete 删除 blob
        long expiredNow = System.currentTimeMillis() + DocumentCheckpointService.CHECKPOINT_TTL_MS + 1000;
        assertEquals(1, service.cleanupExpiredCheckpoints(expiredNow));
        assertFalse(service.hasCheckpoint("conv-old"));
        verify(storage).delete(eq(savedKey.getValue()));

        // 未过期的另一会话不受影响
        when(projectFileService.getFile(2L)).thenReturn(fileOf(2L, "B.docx", "projects/1/B.docx"));
        when(projectFileService.getFileBytes(2L)).thenReturn("v2".getBytes());
        service.ensureCheckpoint("conv-new", 2L, 7L);
        assertEquals(0, service.cleanupExpiredCheckpoints(System.currentTimeMillis()));
        assertTrue(service.hasCheckpoint("conv-new"));
        verify(storage, never()).delete(org.mockito.ArgumentMatchers.contains("conv-new"));
    }

    @Test
    @DisplayName("清理时存储删除失败只记 warn，不影响返回计数与其余清理")
    void cleanupToleratesStorageDeleteFailure() throws Exception {
        when(projectFileService.getFile(1L)).thenReturn(fileOf(1L, "A.docx", "projects/1/A.docx"));
        when(projectFileService.getFileBytes(1L)).thenReturn("v1".getBytes());
        service.ensureCheckpoint("conv-1", 1L, 7L);
        org.mockito.Mockito.doThrow(new RuntimeException("存储抖动")).when(storage).delete(any());

        long expiredNow = System.currentTimeMillis() + DocumentCheckpointService.CHECKPOINT_TTL_MS + 1000;
        service.cleanupExpiredCheckpoints(expiredNow);
        assertFalse(service.hasCheckpoint("conv-1"));
    }

    @Test
    @DisplayName("用户撤销：没有快照直接报 NO_CHECKPOINT，不碰存储与编辑器")
    void userRestoreWithoutCheckpointTouchesNothing() throws Exception {
        var result = service.restoreForUser("conv-none", 7L);
        assertEquals(DocumentCheckpointService.UserRestoreStatus.NO_CHECKPOINT, result.status());
        verify(storage, never()).save(anyString(), any());
        verify(editorBridgeService, never()).executeEditorCommand(anyString(), any());
        assertTrue(service.describeCheckpoint("conv-none", 7L).isEmpty());
    }

    @Test
    @DisplayName("用户撤销：多文件全部恢复、编辑器指令按本会话寻址；全部成功后快照清掉，不能再撤一次")
    void userRestoreRestoresEveryFileRoutesToTheConversationAndClears() throws Exception {
        when(projectFileService.getFile(1L)).thenReturn(fileOf(1L, "A.docx", "projects/1/A.docx"));
        when(projectFileService.getFile(2L)).thenReturn(fileOf(2L, "B.docx", "projects/1/B.docx"));
        when(projectFileService.getFileBytes(anyLong())).thenReturn("baseline".getBytes());
        when(storage.load(anyString())).thenReturn(new ByteArrayResource("baseline".getBytes()));
        service.ensureCheckpoint("conv-1", 1L, 7L);
        service.ensureCheckpoint("conv-1", 2L, 7L);
        assertEquals(2, service.describeCheckpoint("conv-1", 7L).size());

        var result = service.restoreForUser("conv-1", 7L);

        assertEquals(DocumentCheckpointService.UserRestoreStatus.DONE, result.status());
        assertEquals(java.util.Set.of("A.docx", "B.docx"), new java.util.HashSet<>(result.outcome().restored()));
        assertTrue(result.outcome().failures().isEmpty());
        verify(editorBridgeService).setCurrentConversationId("conv-1");
        verify(editorBridgeService).clearCurrentConversationId();
        verify(storage).save(eq("projects/1/A.docx"), any());
        verify(storage).save(eq("projects/1/B.docx"), any());
        assertFalse(service.hasCheckpoint("conv-1"), "撤销成功后再点一次会把此后的手动修改也抹掉");
    }

    @Test
    @DisplayName("用户撤销：部分失败时点名失败的文件并保留快照以便重试")
    void userRestorePartialFailureKeepsCheckpoint() throws Exception {
        when(projectFileService.getFile(1L)).thenReturn(fileOf(1L, "A.docx", "projects/1/A.docx"));
        when(projectFileService.getFileBytes(1L)).thenReturn("baseline".getBytes());
        when(storage.load(anyString())).thenReturn(new ByteArrayResource("baseline".getBytes()));
        service.ensureCheckpoint("conv-1", 1L, 7L);
        when(editorBridgeService.executeEditorCommand(eq("doc_checkpoint_restore"), any())).thenAnswer(inv -> {
            java.util.Map<?, ?> params = inv.getArgument(1);
            return "prepare".equals(params.get("phase"))
                    ? "{\"error\":\"Target editor is not ready yet; snapshot was not restored\"}"
                    : "{\"success\":true}";
        });

        var result = service.restoreForUser("conv-1", 7L);

        assertEquals(DocumentCheckpointService.UserRestoreStatus.DONE, result.status());
        assertTrue(result.outcome().restored().isEmpty());
        assertEquals(1, result.outcome().failures().size());
        assertEquals("A.docx", result.outcome().failures().get(0).name());
        assertTrue(result.outcome().failures().get(0).error().contains("not ready"),
                "编辑器回的本地化原因原样交给用户：" + result.outcome().failures());
        verify(storage, never()).save(eq("projects/1/A.docx"), any());
        assertTrue(service.hasCheckpoint("conv-1"));
    }

    @Test
    @DisplayName("dev-board#1963：用户撤销时本会话没有连着的编辑器（轮次结束后 SSE 已关）：立即报 EDITOR_DISCONNECTED，不发指令、不写存储、保留快照")
    void userRestoreWithoutConnectedEditorFailsFastAndTouchesNothing() throws Exception {
        when(projectFileService.getFile(1L)).thenReturn(fileOf(1L, "A.docx", "projects/1/A.docx"));
        when(projectFileService.getFileBytes(1L)).thenReturn("baseline".getBytes());
        service.ensureCheckpoint("conv-1", 1L, 7L);
        when(editorBridgeService.isEditorConnected("conv-1")).thenReturn(false);

        var result = service.restoreForUser("conv-1", 7L);

        assertEquals(DocumentCheckpointService.UserRestoreStatus.EDITOR_DISCONNECTED, result.status());
        verify(editorBridgeService, never()).executeEditorCommand(anyString(), any());
        verify(storage, never()).save(eq("projects/1/A.docx"), any());
        assertTrue(service.hasCheckpoint("conv-1"), "没撤成，快照要留着重试");
    }

    @Test
    @DisplayName("dev-board#1963：编辑器超时不把写给模型的「不要重发……」原文交给用户，换成用户能照做的说明")
    void editorTimeoutBecomesAUserFacingMessage() throws Exception {
        when(projectFileService.getFile(1L)).thenReturn(fileOf(1L, "A.docx", "projects/1/A.docx"));
        when(projectFileService.getFileBytes(1L)).thenReturn("baseline".getBytes());
        service.ensureCheckpoint("conv-1", 1L, 7L);
        when(editorBridgeService.executeEditorCommand(eq("doc_checkpoint_restore"), any()))
                .thenReturn(EditorBridgeService.TIMEOUT_RESULT_JSON);

        var result = service.restoreForUser("conv-1", 7L);

        String error = result.outcome().failures().get(0).error();
        assertFalse(error.contains("不要重发") || error.contains("连锁超时"), error);
        assertEquals(com.checkba.service.LangText.of(DocumentCheckpointService.EDITOR_TIMEOUT_ZH, DocumentCheckpointService.EDITOR_TIMEOUT_EN), error);
        verify(storage, never()).save(eq("projects/1/A.docx"), any());
    }

    private DocumentCheckpointService.RestoreFailure undoWith(String failingPhase, String answer) throws Exception {
        when(projectFileService.getFile(1L)).thenReturn(fileOf(1L, "A.docx", "projects/1/A.docx"));
        fakeStorage(1L, "projects/1/A.docx", "baseline".getBytes());
        service.ensureCheckpoint("conv-1", 1L, 7L);
        when(editorBridgeService.executeEditorCommand(eq("doc_checkpoint_restore"), any())).thenAnswer(inv ->
                failingPhase.equals(((java.util.Map<?, ?>) inv.getArgument(1)).get("phase")) ? answer : "{\"success\":true}");
        var result = service.restoreForUser("conv-1", 7L);
        assertTrue(service.hasCheckpoint("conv-1"), "没退回就要留着快照，可以再点一次");
        return result.outcome().failures().get(0);
    }

    @Test
    @DisplayName("撤销没有页面接手：文件一个字节没动，如实报「没变」，也不再等一次收尾")
    void undoNobodyTookLeavesTheFileUnchanged() throws Exception {
        var failure = undoWith("prepare", "{\"error\":\"x\",\"code\":\"EDITOR_NOT_EXECUTED\",\"retryable\":true}");
        assertTrue(failure.unchanged());
        assertFalse(failure.error().contains("EDITOR_"), failure.error());
        verify(storage, never()).save(eq("projects/1/A.docx"), any());
        verify(editorBridgeService, org.mockito.Mockito.times(1)).executeEditorCommand(eq("doc_checkpoint_restore"), any());
    }

    @Test
    @DisplayName("文件已经写回、编辑器没有重新载入：不能说文件没变")
    void undoWrittenBackButNotReloadedIsNotReportedAsUnchanged() throws Exception {
        var failure = undoWith("reload", EditorBridgeService.TIMEOUT_RESULT_JSON);
        assertFalse(failure.unchanged());
        assertEquals(com.checkba.service.LangText.of(DocumentCheckpointService.NOT_RELOADED_ZH, DocumentCheckpointService.NOT_RELOADED_EN), failure.error());
        verify(storage).save(eq("projects/1/A.docx"), any());
    }

    @Test
    @DisplayName("读不出修改前的内容：文件没变，原因不带技术报错")
    void unreadableSnapshotIsReportedInPlainWords() throws Exception {
        when(projectFileService.getFile(1L)).thenReturn(fileOf(1L, "A.docx", "projects/1/A.docx"));
        when(projectFileService.getFileBytes(1L)).thenReturn("baseline".getBytes());
        service.ensureCheckpoint("conv-1", 1L, 7L);
        when(editorBridgeService.executeEditorCommand(eq("doc_checkpoint_restore"), any())).thenReturn("{\"success\":true}");
        when(storage.load(anyString())).thenThrow(new RuntimeException("NoSuchKey: 0xDEAD"));
        var failure = service.restoreForUser("conv-1", 7L).outcome().failures().get(0);
        assertTrue(failure.unchanged());
        assertFalse(failure.error().contains("NoSuchKey"), failure.error());
    }

    /** 字节级假存储：save 记下、load 读回同一份字节，「文件当前内容」也从这里取（dev-board#2087）。 */
    private java.util.Map<String, byte[]> fakeStorage(Long fileId, String path, byte[] initial) throws Exception {
        java.util.Map<String, byte[]> blobs = new java.util.concurrent.ConcurrentHashMap<>();
        blobs.put(path, initial);
        doAnswer(inv -> {
            java.io.InputStream in = inv.getArgument(1);
            blobs.put(inv.getArgument(0), in.readAllBytes());
            return null;
        }).when(storage).save(anyString(), any(java.io.InputStream.class));
        when(storage.load(anyString())).thenAnswer(inv -> new ByteArrayResource(blobs.get((String) inv.getArgument(0))));
        when(projectFileService.getFileBytes(fileId)).thenAnswer(inv -> blobs.get(path));
        return blobs;
    }

    @Test
    @DisplayName("dev-board#2087：AI 整篇改写 .md 后撤销，文件逐字节回到改写前")
    void undoRestoresAnAiEditedMarkdownFileByteForByte() throws Exception {
        String path = "projects/1/notes.md";
        when(projectFileService.getFile(7L)).thenReturn(fileOf(7L, "notes.md", path));
        // CRLF、BOM、中文、无结尾换行：任何「按文本重写」都会改掉其中一样
        byte[] original = "\uFEFF# 案件笔记\r\n- 第一次开庭：12 月 3 日\r\n结尾没有换行".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        java.util.Map<String, byte[]> blobs = fakeStorage(7L, path, original);

        service.ensureCheckpoint("conv-md", 7L, 7L);
        blobs.put(path, "# AI 改写后的笔记\n".getBytes(java.nio.charset.StandardCharsets.UTF_8)); // write_file overwrite
        service.noteAiWrite("conv-md", 7L);

        DocumentCheckpointService.UserRestoreResult r = service.restoreForUser("conv-md", 7L);

        assertEquals(DocumentCheckpointService.UserRestoreStatus.DONE, r.status());
        assertTrue(r.outcome().failures().isEmpty(), r.outcome().failures().toString());
        assertEquals(java.util.List.of("notes.md"), r.outcome().restored());
        org.junit.jupiter.api.Assertions.assertArrayEquals(original, blobs.get(path));
        assertFalse(service.hasCheckpoint("conv-md"), "全部恢复后清掉快照，再点不会抹掉之后的修改");
    }

    @Test
    @DisplayName("dev-board#2087：AI 改写之后用户又改过这份文本，撤销不覆盖，说明原因，快照保留")
    void undoDoesNotOverwriteAUserEditMadeAfterTheAiWrite() throws Exception {
        String path = "projects/1/notes.md";
        when(projectFileService.getFile(7L)).thenReturn(fileOf(7L, "notes.md", path));
        java.util.Map<String, byte[]> blobs = fakeStorage(7L, path, "原文".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        service.ensureCheckpoint("conv-md", 7L, 7L);
        blobs.put(path, "AI 写的".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        service.noteAiWrite("conv-md", 7L);
        byte[] userEdited = "AI 写的\n用户接着补的一段".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        blobs.put(path, userEdited); // 编辑器自动保存了用户的修改

        DocumentCheckpointService.UserRestoreResult r = service.restoreForUser("conv-md", 7L);

        assertEquals(DocumentCheckpointService.UserRestoreStatus.DONE, r.status());
        assertTrue(r.outcome().restored().isEmpty(), r.outcome().restored().toString());
        assertEquals(1, r.outcome().failures().size());
        assertTrue(r.outcome().failures().get(0).error().contains("又被改过")
                || r.outcome().failures().get(0).error().contains("changed after the AI edit"), r.outcome().failures().get(0).error());
        org.junit.jupiter.api.Assertions.assertArrayEquals(userEdited, blobs.get(path), "用户的修改原样保留");
        verify(editorBridgeService, never()).executeEditorCommand(eq("doc_checkpoint_restore"), any());
        assertTrue(service.hasCheckpoint("conv-md"), "没恢复成功就保留快照");
    }

    @Test
    @DisplayName("没有 AI 写入摘要的快照（Word 等编辑器文档）照旧恢复，不做内容比对")
    void editorDocumentsAreRestoredWithoutTheDigestCheck() throws Exception {
        String path = "projects/1/A.docx";
        when(projectFileService.getFile(1L)).thenReturn(fileOf(1L, "A.docx", path));
        java.util.Map<String, byte[]> blobs = fakeStorage(1L, path, "before".getBytes());
        service.ensureCheckpoint("conv-docx", 1L, 7L);
        blobs.put(path, "autosaved after the AI edit".getBytes());
        assertEquals(java.util.List.of("A.docx"), service.restoreForUser("conv-docx", 7L).outcome().restored());
        org.junit.jupiter.api.Assertions.assertArrayEquals("before".getBytes(), blobs.get(path));
    }
}
