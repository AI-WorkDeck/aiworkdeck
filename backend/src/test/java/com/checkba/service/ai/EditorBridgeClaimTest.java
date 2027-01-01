// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.ai.EditorBridgeService.StreamWrite;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * AI 正在写时用户切到别的对话：指令可能一直没人执行，也可能晚到。
 * 页面动手前先认领，后端放弃前先作废，两边抢同一个状态——所以既不会漏报，也不会写两遍。
 */
class EditorBridgeClaimTest {

    private static final String CONV = "conv-1";
    private final ObjectMapper json = new ObjectMapper();
    private final BlockingQueue<JsonNode> sent = new LinkedBlockingQueue<>();
    private final SseEmitterService sse = mock(SseEmitterService.class);
    private final EditorBridgeService bridge = new EditorBridgeService(sse, json,
            mock(com.checkba.service.telemetry.TelemetryService.class));
    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    private final long offlineMs = EditorBridgeService.UNCLAIMED_OFFLINE_MS;
    private final long restoreMs = EditorBridgeService.UNCLAIMED_RESTORE_MS;
    private final long receiptMs = EditorBridgeService.STREAM_END_RECEIPT_TIMEOUT_MS;

    @BeforeEach
    void setUp() {
        doAnswer(inv -> sent.add(json.readTree(String.valueOf((Object) inv.getArgument(2)))))
                .when(sse).send(any(), any(), any());
        when(sse.claimsEditorCommands(CONV)).thenReturn(true);
        when(sse.isConnected(CONV)).thenReturn(true);
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
        EditorBridgeService.UNCLAIMED_OFFLINE_MS = offlineMs;
        EditorBridgeService.UNCLAIMED_RESTORE_MS = restoreMs;
        EditorBridgeService.STREAM_END_RECEIPT_TIMEOUT_MS = receiptMs;
    }

    private Future<String> run(String action, int seconds) {
        return pool.submit(() -> {
            bridge.setCurrentConversationId(CONV);
            return bridge.executeEditorCommand(action, Map.of("text", "正文"), seconds);
        });
    }

    private String nextRequestId() throws Exception {
        return sent.poll(5, TimeUnit.SECONDS).path("requestId").asText();
    }

    private JsonNode answer(Future<String> call) throws Exception {
        return json.readTree(call.get(10, TimeUnit.SECONDS));
    }

    @ParameterizedTest
    @ValueSource(strings = {"find_replace", "sheet_write_cells", "slide_replace_text"})
    @DisplayName("Word/Excel/PPT：没人认领就等到时限，回「没有写入，可以重做」，之后再补发也不许执行")
    void unclaimedCommandIsReportedAsNotWrittenAndCanNeverRunLater(String action) throws Exception {
        Future<String> call = run(action, 1);
        String id = nextRequestId();
        JsonNode result = answer(call);
        assertEquals("EDITOR_NOT_EXECUTED", result.path("code").asText());
        assertTrue(result.path("retryable").asBoolean());
        assertTrue(result.hasNonNull("error"), "要判成失败");
        assertFalse(result.has("outcomeUnknown"), "明知没执行，不能说成结果未知");
        assertFalse(bridge.claimEditorAction(id, CONV), "后端已经放弃的指令绝不能再执行");
    }

    @Test
    @DisplayName("认领过但没等到回执：分不清写没写，仍回结果未知")
    void claimedButUnansweredStaysUnknown() throws Exception {
        Future<String> call = run("find_replace", 1);
        assertTrue(bridge.claimEditorAction(nextRequestId(), CONV));
        JsonNode result = answer(call);
        assertEquals("EDITOR_RESULT_TIMEOUT", result.path("code").asText());
        assertTrue(result.path("outcomeUnknown").asBoolean());
    }

    @Test
    @DisplayName("同一条指令只能认领一次，别的对话认领不了")
    void aCommandIsHandedOutOnce() throws Exception {
        Future<String> call = run("find_replace", 30);
        String id = nextRequestId();
        assertFalse(bridge.claimEditorAction(id, "conv-2"));
        assertTrue(bridge.claimEditorAction(id, CONV));
        assertFalse(bridge.claimEditorAction(id, CONV), "补发两次也只执行一次");
        assertFalse(bridge.claimEditorAction(null, CONV));
        assertTrue(bridge.completeEditorAction(id, CONV, true, Map.of("count", 1), null));
        assertEquals(1, answer(call).path("count").asInt());
        assertFalse(bridge.claimEditorAction(id, CONV));
    }

    @Test
    @DisplayName("页面不在了：不必等满时限，离线一段时间就回没有写入")
    void offlinePageGivesUpEarly() throws Exception {
        EditorBridgeService.UNCLAIMED_OFFLINE_MS = 200;
        when(sse.isConnected(CONV)).thenReturn(false);
        assertEquals("EDITOR_NOT_EXECUTED", answer(run("find_replace", 60)).path("code").asText());
    }

    @Test
    @DisplayName("旧页面不来认领：后端没有依据，照旧回结果未知")
    void pagesThatDoNotClaimKeepTheOldAnswer() throws Exception {
        when(sse.claimsEditorCommands(CONV)).thenReturn(false);
        EditorBridgeService.UNCLAIMED_OFFLINE_MS = 0;
        when(sse.isConnected(CONV)).thenReturn(false);
        assertEquals("EDITOR_RESULT_TIMEOUT", answer(run("find_replace", 1)).path("code").asText());
    }

    @Test
    @DisplayName("页面执行前不来认领的动作，不断言没执行")
    void actionsThatNeverClaimAreNotWithdrawn() throws Exception {
        assertEquals("EDITOR_RESULT_TIMEOUT", answer(run("project_version_action", 1)).path("code").asText());
    }

    private Future<String> restorePhase(String phase, int seconds) {
        return pool.submit(() -> {
            bridge.setCurrentConversationId(CONV);
            return bridge.executeEditorCommand("doc_checkpoint_restore", Map.of("fileId", 1, "phase", phase), seconds);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"prepare", "abort"})
    @DisplayName("撤销没有页面接手：很快收手说没执行，之后页面再来也不许做")
    void undoGivesUpSoonWhenNoPageTakesIt(String phase) throws Exception {
        EditorBridgeService.UNCLAIMED_RESTORE_MS = 200;
        Future<String> call = restorePhase(phase, 60);
        String id = nextRequestId();
        assertEquals("EDITOR_NOT_EXECUTED", answer(call).path("code").asText());
        assertFalse(bridge.claimEditorAction(id, CONV));
    }

    @Test
    @DisplayName("撤销已经被页面接手，或文件已经写回在等重新载入：不提前收手")
    void undoKeepsWaitingOnceTakenOrWrittenBack() throws Exception {
        EditorBridgeService.UNCLAIMED_RESTORE_MS = 100;
        Future<String> prepare = restorePhase("prepare", 60);
        String id = nextRequestId();
        assertTrue(bridge.claimEditorAction(id, CONV));
        Thread.sleep(1500);
        assertFalse(prepare.isDone());
        assertTrue(bridge.completeEditorAction(id, CONV, true, Map.of("success", true), null));
        assertTrue(answer(prepare).path("success").asBoolean());

        Future<String> reload = restorePhase("reload", 60);
        id = nextRequestId();
        Thread.sleep(1500);
        assertTrue(bridge.claimEditorAction(id, CONV));
        assertTrue(bridge.completeEditorAction(id, CONV, true, Map.of("success", true), null));
        assertTrue(answer(reload).path("success").asBoolean());
    }

    @Test
    @DisplayName("页面拒写（要写的文件已经换了）：原因带给模型，可以重做，整段插入的去重登记撤掉")
    void refusalFromThePageKeepsItsReasonAndAllowsRedo() throws Exception {
        String body = "这是一段足够长的正文。".repeat(20);
        for (int i = 0; i < 2; i++) {
            Future<String> call = pool.submit(() -> {
                bridge.setCurrentConversationId(CONV);
                return bridge.executeEditorCommand("insert_at_cursor", Map.of("text", body), 30);
            });
            JsonNode command = sent.poll(5, TimeUnit.SECONDS);
            assertTrue(command != null, "第 " + (i + 1) + " 次没有下发：重做被当成重复插入拦掉了");
            bridge.completeEditorAction(command.path("requestId").asText(), CONV, false,
                    Map.of("code", "EDITOR_NOT_EXECUTED"), "目标文档已不在编辑器里");
            JsonNode result = answer(call);
            assertEquals("EDITOR_NOT_EXECUTED", result.path("code").asText());
            assertTrue(result.path("error").asText().startsWith("目标文档已不在编辑器里"));
        }
    }

    @Test
    @DisplayName("别人正在执行时，没有认领到的一方说「没有写入」不算数：不会让模型重做、写两遍")
    void onlyTheHolderCanSayNotExecuted() throws Exception {
        String body = "这是一段足够长的正文。".repeat(20);
        Future<String> call = pool.submit(() -> {
            bridge.setCurrentConversationId(CONV);
            return bridge.executeEditorCommand("insert_at_cursor", Map.of("text", body), 30);
        });
        String id = nextRequestId();
        assertTrue(bridge.claimEditorAction(id, CONV));
        assertFalse(bridge.completeEditorAction(id, CONV, false,
                Map.of("code", "EDITOR_NOT_EXECUTED", "retryable", true), "内容没能写进文档"));
        assertFalse(call.isDone());
        assertTrue(bridge.completeEditorAction(id, CONV, true, Map.of("count", 1), null));
        assertEquals(1, answer(call).path("count").asInt());
    }

    @Test
    @DisplayName("认领的回答丢在路上：同一张凭证重试照样放行，别的凭证不行；持有凭证的一方说没执行才算数")
    void theSameTokenMayAskAgain() throws Exception {
        Future<String> call = run("find_replace", 30);
        String id = nextRequestId();
        assertTrue(bridge.claimEditorAction(id, CONV, "page-1"));
        assertTrue(bridge.claimEditorAction(id, CONV, "page-1"));
        assertFalse(bridge.claimEditorAction(id, CONV, "page-2"));
        assertFalse(bridge.claimEditorAction(id, CONV));
        Map<String, Object> notDone = Map.of("code", "EDITOR_NOT_EXECUTED", "retryable", true);
        assertFalse(bridge.completeEditorAction(id, CONV, false, notDone, "page-2 没写", "page-2"));
        assertFalse(call.isDone());
        assertTrue(bridge.completeEditorAction(id, CONV, false, notDone, "page-1 没写", "page-1"));
        assertEquals("EDITOR_NOT_EXECUTED", answer(call).path("code").asText());
    }

    @Test
    @DisplayName("还没人认领时说了「没有写入」：先作废，之后带任何凭证都领不走")
    void afterARefusalNobodyCanTakeTheCommand() throws Exception {
        Future<String> call = run("find_replace", 30);
        String id = nextRequestId();
        assertTrue(bridge.completeEditorAction(id, CONV, false,
                Map.of("code", "EDITOR_NOT_EXECUTED", "retryable", true), "没连上", "page-1"));
        assertFalse(bridge.claimEditorAction(id, CONV, "page-1"));
        assertFalse(bridge.claimEditorAction(id, CONV, ""));
        assertEquals("EDITOR_NOT_EXECUTED", answer(call).path("code").asText());
    }

    @Test
    @DisplayName("用户停止：没人认领的说没有写入且不重做，认领过的仍说结果未知")
    void stoppingTellsTheTwoCasesApart() throws Exception {
        Future<String> unclaimed = run("find_replace", 60);
        String id = nextRequestId();
        bridge.cancelPendingActions(CONV);
        JsonNode result = answer(unclaimed);
        assertEquals("EDITOR_NOT_EXECUTED", result.path("code").asText());
        assertFalse(result.path("retryable").asBoolean(true));
        assertFalse(bridge.claimEditorAction(id, CONV));

        Future<String> claimed = run("find_replace", 60);
        assertTrue(bridge.claimEditorAction(nextRequestId(), CONV));
        bridge.cancelPendingActions(CONV);
        assertTrue(answer(claimed).path("outcomeUnknown").asBoolean());
    }

    @Test
    @DisplayName("逐字写长文：回执说没写完整就要说，迟迟没回执就说不确定，新一轮清零")
    void streamedTextOutcome() {
        assertEquals(StreamWrite.WRITTEN, bridge.streamWriteOutcome(CONV));
        String ok = bridge.expectStreamEndReceipt(CONV);
        bridge.completeEditorAction(ok, CONV, true, Map.of(), null);
        assertEquals(StreamWrite.WRITTEN, bridge.streamWriteOutcome(CONV));

        String oldEditor = bridge.expectStreamEndReceipt(CONV);
        bridge.completeEditorAction(oldEditor, CONV, false, null, null);
        assertEquals(StreamWrite.WRITTEN, bridge.streamWriteOutcome(CONV));

        EditorBridgeService.STREAM_END_RECEIPT_TIMEOUT_MS = 50;
        bridge.expectStreamEndReceipt(CONV);
        assertEquals(StreamWrite.UNKNOWN, bridge.streamWriteOutcome(CONV));

        EditorBridgeService.STREAM_END_RECEIPT_TIMEOUT_MS = receiptMs;
        String failed = bridge.expectStreamEndReceipt(CONV);
        bridge.completeEditorAction(failed, CONV, false, null, "内容没能写进文档");
        assertEquals(StreamWrite.INCOMPLETE, bridge.streamWriteOutcome(CONV));

        bridge.clearForNewRun(CONV);
        assertEquals(StreamWrite.WRITTEN, bridge.streamWriteOutcome(CONV));
    }

    @Test
    @DisplayName("汇报第一句如实说正文没写完整；写成了就一个字不加")
    void summarySaysWhenTheTextWasNotFullyWritten() {
        String summary = "<final>已起草合同。</final>";
        assertEquals(summary, AgentOrchestrator.withStreamWriteProblem(summary, StreamWrite.WRITTEN));
        assertEquals(summary, AgentOrchestrator.withStreamWriteProblem(summary, null));
        String told = AgentOrchestrator.withStreamWriteProblem(summary, StreamWrite.INCOMPLETE);
        assertTrue(told.startsWith("<final>") && told.endsWith("已起草合同。</final>") && told.length() > summary.length() + 10, told);
    }

    @Test
    @DisplayName("认领登记跟着最近一次连接走")
    void claimFlagFollowsTheLatestConnection() {
        SseEmitterService real = new SseEmitterService();
        assertFalse(real.claimsEditorCommands(CONV));
        assertFalse(real.claimsEditorCommands(null));
        real.setClaimsEditorCommands(CONV, true);
        assertTrue(real.claimsEditorCommands(CONV));
        real.setClaimsEditorCommands(CONV, false);
        assertFalse(real.claimsEditorCommands(CONV));
    }
}
