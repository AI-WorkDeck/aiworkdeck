// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.controller.ai.AiAgentController;
import com.checkba.model.entity.AgentInboxItem;
import com.checkba.repository.AgentInboxItemRepository;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentInboxServiceTest {
    private final Map<String, AgentInboxItem> table = new LinkedHashMap<>();
    private AgentInboxItemRepository repository;
    private SseEmitterService sse;
    private AgentInboxService service;

    @BeforeEach
    void setUp() {
        table.clear();
        repository = mock(AgentInboxItemRepository.class);
        when(repository.saveAndFlush(any())).thenAnswer(inv -> save(inv.getArgument(0)));
        when(repository.save(any())).thenAnswer(inv -> save(inv.getArgument(0)));
        when(repository.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(table.get(inv.getArgument(0))));
        when(repository.findConversationIdById(anyString())).thenAnswer(inv ->
                Optional.ofNullable(table.get(inv.getArgument(0))).map(AgentInboxItem::getConversationId));
        when(repository.findByConversationIdOrderByPositionAscCreatedAtAsc(anyString()))
                .thenAnswer(inv -> rows(inv.getArgument(0), null));
        when(repository.findByConversationIdAndStateOrderByPositionAscCreatedAtAsc(anyString(), anyString()))
                .thenAnswer(inv -> rows(inv.getArgument(0), inv.getArgument(1)));
        when(repository.findByConversationIdAndUserIdAndClientRequestId(anyString(), anyLong(), anyString()))
                .thenAnswer(inv -> table.values().stream().filter(i ->
                        Objects.equals(i.getConversationId(), inv.getArgument(0))
                                && Objects.equals(i.getUserId(), inv.getArgument(1))
                                && Objects.equals(i.getClientRequestId(), inv.getArgument(2))).findFirst());
        when(repository.findByRunIdAndState(anyString(), anyString()))
                .thenAnswer(inv -> table.values().stream().filter(i ->
                        Objects.equals(i.getRunId(), inv.getArgument(0))
                                && Objects.equals(i.getState(), inv.getArgument(1))).toList());
        doAnswer(inv -> { table.remove(((AgentInboxItem) inv.getArgument(0)).getId()); return null; })
                .when(repository).delete(any());

        sse = mock(SseEmitterService.class);
        AgentRunStateService states = mock(AgentRunStateService.class);
        when(states.statusName(anyString())).thenReturn("RUNNING");
        service = new AgentInboxService(repository, sse, states);
    }

    @Test
    void inlineBodiesStayOutOfDurableJsonAndQueuedVersionsRemainIndependent() throws Exception {
        var first = request("review", "body-1", "queue");
        var body = new AiAgentController.ContextItem();
        body.setId("doc"); body.setInlineContent("synthetic first document");
        body.setInlineContentHash("untrusted-client-hash");
        first.setActiveContext(body);
        var attached = new AiAgentController.ContextItem();
        attached.setInlineContent("synthetic attachment");
        first.setContextItems(List.of(attached));
        var row = service.submit(first, 7L);
        var json = new ObjectMapper().readTree(row.getRequestJson());
        assertFalse(row.getRequestJson().contains("synthetic first document"));
        assertFalse(row.getRequestJson().contains("synthetic attachment"));
        assertFalse(json.path("activeContext").has("inlineContent"));
        assertEquals(InlineContentCache.sha256Hex(body.getInlineContent()), json.path("activeContext").path("inlineContentHash").asText());
        assertEquals("synthetic first document", first.getActiveContext().getInlineContent(), "serialization must not mutate caller");

        body.setInlineContent("synthetic next version");
        first.setClientRequestId("body-2");
        var next = service.submit(first, 7L);
        assertEquals("synthetic first document", service.requestOf(row).getActiveContext().getInlineContent());
        assertEquals("synthetic attachment", service.requestOf(row).getContextItems().get(0).getInlineContent());
        assertEquals("synthetic next version", service.requestOf(next).getActiveContext().getInlineContent());
        service.edit("conv-1", row.getId(), "edited review", null, null, row.getRevision());
        assertFalse(row.getRequestJson().contains("synthetic first document"));
        assertEquals("synthetic first document", service.requestOf(row).getActiveContext().getInlineContent());
    }

    @Test
    void restartFailsExplicitlyInsteadOfReplayingWithoutRequiredDocument() {
        var request = request("review", "body", "queue");
        var body = new AiAgentController.ContextItem(); body.setInlineContent("synthetic body");
        request.setActiveContext(body);
        var row = service.submit(request, 7L);
        var restarted = new AgentInboxService(repository, sse, mock(AgentRunStateService.class));
        assertThrows(AgentInboxService.InlineContentUnavailable.class, () -> restarted.requestOf(row));
        var same = restarted.submit(request, 7L);
        assertEquals(row.getId(), same.getId());
        assertEquals("synthetic body", restarted.requestOf(same).getActiveContext().getInlineContent());
    }

    @Test
    void deletedInputErasesPayloadButRetainsIdempotencyTombstone() {
        var request = request("private question", "private-key", "queue");
        request.setDisplayText("private display");
        var body = new AiAgentController.ContextItem(); body.setInlineContent("synthetic private body");
        request.setActiveContext(body);
        var row = service.submit(request, 7L);
        String previousJson = row.getRequestJson();
        service.delete("conv-1", row.getId(), row.getRevision());
        assertEquals("", row.getMessage());
        assertNull(row.getDisplayText());
        assertEquals("{}", row.getRequestJson());
        assertEquals(row.getId(), service.submit(request, 7L).getId());
        row.setRequestJson(previousJson); // Probe only the transient store, using synthetic metadata.
        assertThrows(AgentInboxService.InlineContentUnavailable.class, () -> service.requestOf(row));
    }

    @Test
    void startupScrubsHistoricalBodiesAndDerivedOfficeSummaryIdempotently() throws Exception {
        var row = service.submit(request("question", "legacy", "queue"), 7L);
        row.setRequestJson("{\"message\":\"question\",\"clientCapability\":\"office\",\"activeContext\":{\"inlineContent\":\"legacy synthetic body\"}}");
        var summaries = mock(com.checkba.repository.ConversationSummaryRepository.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "conversationSummaries", summaries);
        when(repository.findIdsAfter(eq(""), any())).thenReturn(List.of(row.getId()));
        when(repository.findIdsAfter(eq(row.getId()), any())).thenReturn(List.of());
        service.run(null);
        String cleaned = row.getRequestJson();
        assertFalse(cleaned.contains("legacy synthetic body"));
        assertEquals(InlineContentCache.sha256Hex("legacy synthetic body"), new ObjectMapper().readTree(cleaned).path("activeContext").path("inlineContentHash").asText());
        assertThrows(AgentInboxService.InlineContentUnavailable.class, () -> service.requestOf(row));
        verify(summaries).deleteByConversationId("conv-1");
        verify(summaries).deleteOrphanedSummaries();
        service.run(null);
        assertEquals(cleaned, row.getRequestJson());
    }

    @Test
    void persistsBeforeReceiptAndDeduplicatesClientRequestId() {
        AiAgentController.AgentChatRequest request = request("first", "same-key", "queue");
        AiAgentController.ContextItem attachment = new AiAgentController.ContextItem();
        attachment.setId("88");
        attachment.setName("contract.docx");
        request.setContextItems(List.of(attachment));

        AgentInboxItem first = service.submit(request, 7L);
        AgentInboxItem duplicate = service.submit(request("retry body", "same-key", "steer"), 7L);

        assertEquals(first.getId(), duplicate.getId());
        assertEquals(1, table.size());
        assertEquals("first", duplicate.getMessage());
        assertEquals("contract.docx", service.requestOf(first).getContextItems().get(0).getName(),
                "attachment metadata must survive durable serialization");
        assertEquals(AgentInboxService.PENDING, service.receipt(first, "run-active").state());
    }

    @Test
    void claimIsIdempotentAndEmitsTypedAppliedEventOnce() {
        AgentInboxItem row = service.submit(request("steer now", "k", null), 7L);
        clearInvocations(sse);

        service.claim(row.getId(), "run-1");
        service.claim(row.getId(), "run-1");

        AgentInboxItem applied = table.get(row.getId());
        assertEquals(AgentInboxService.APPLIED, applied.getState());
        assertEquals(1L, applied.getAppliedSequence());
        verify(sse, times(1)).send(eq("conv-1"), eq("input_applied"), contains("\"messageId\""));
    }

    @Test
    void pendingEditsAndDeletesRequireExactRevision() {
        AgentInboxItem row = service.submit(request("old", null, "queue"), 7L);
        AgentInboxService.ItemView edited = service.edit("conv-1", row.getId(), "new", "steer", 10L, 1L);
        assertEquals("new", edited.message());
        assertNull(edited.displayText(), "edited canonical text must not retain stale displayText");
        assertEquals("steer", service.requestOf(table.get(row.getId())).getSubmissionMode());
        assertEquals(2L, edited.revision());
        assertThrows(AgentInboxService.RevisionConflict.class,
                () -> service.edit("conv-1", row.getId(), "stale", null, null, 1L));
        assertThrows(AgentInboxService.RevisionConflict.class,
                () -> service.delete("conv-1", row.getId(), 1L));

        service.delete("conv-1", row.getId(), 2L);
        assertTrue(service.snapshot("conv-1").items().isEmpty());
        assertEquals(AgentInboxService.DELETED, table.get(row.getId()).getState());
        AgentInboxItem retry = service.submit(request("old", null, "queue"), 7L);
        assertNotEquals(row.getId(), retry.getId(), "requests without an idempotency key are independent");
    }

    @Test
    void deletedIdempotentRequestCannotBeResurrected() {
        AgentInboxItem row = service.submit(request("later", "durable-key", "queue"), 7L);
        service.delete("conv-1", row.getId(), row.getRevision());

        AgentInboxItem delayedRetry = service.submit(request("later", "durable-key", "queue"), 7L);

        assertEquals(row.getId(), delayedRetry.getId());
        assertEquals(AgentInboxService.DELETED, delayedRetry.getState());
        assertTrue(service.snapshot("conv-1").items().isEmpty());
    }

    @Test
    void reorderUsesZeroBasedIndexAndShiftsOtherPendingItemsDeterministically() {
        AgentInboxItem a = service.submit(request("a", "a", "queue"), 7L);
        AgentInboxItem b = service.submit(request("b", "b", "queue"), 7L);
        AgentInboxItem c = service.submit(request("c", "c", "queue"), 7L);

        service.edit("conv-1", c.getId(), null, null, 0L, c.getRevision());
        assertEquals(List.of("c", "a", "b"), service.snapshot("conv-1").items().stream()
                .map(AgentInboxService.ItemView::message).toList());

        AgentInboxItem currentC = table.get(c.getId());
        service.edit("conv-1", c.getId(), null, null, 2L, currentC.getRevision());
        assertEquals(List.of("a", "b", "c"), service.snapshot("conv-1").items().stream()
                .map(AgentInboxService.ItemView::message).toList());
    }

    @Test
    void concurrentClientsReceiveDistinctOrderedRowsWithoutLoss() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<AgentInboxItem> out = new CopyOnWriteArrayList<>();
        Thread a = new Thread(() -> awaitThenSubmit(start, out, request("a", "a", "queue")));
        Thread b = new Thread(() -> awaitThenSubmit(start, out, request("b", "b", "queue")));
        a.start(); b.start(); start.countDown(); a.join(); b.join();

        assertEquals(2, out.size());
        assertEquals(2, table.size());
        List<Long> positions = table.values().stream().map(AgentInboxItem::getPosition).sorted().toList();
        assertEquals(List.of(0L, 1L), positions);
    }

    @Test
    void restartKeepsPendingAndMarksOnlyUncertainAppliedInputInterrupted() {
        AgentInboxItem pending = service.submit(request("later", "p", "queue"), 7L);
        AgentInboxItem applied = service.submit(request("running", "a", "steer"), 7L);
        service.claim(applied.getId(), "run-old");

        AgentInboxService restarted = new AgentInboxService(repository, sse, mock(AgentRunStateService.class));
        restarted.interruptConversationRuns("conv-1");

        assertEquals(AgentInboxService.PENDING, table.get(pending.getId()).getState());
        assertEquals(AgentInboxService.INTERRUPTED, table.get(applied.getId()).getState());
    }

    @Test
    void decisionOptInRequiresLiteralJsonBooleanWithoutChangingOtherDtoCoercion() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        assertTrue(mapper.readValue("{\"decisionAssistEnabled\":true}",
                AiAgentController.AgentChatRequest.class).isDecisionAssistEnabled());
        for (String body : List.of("{}", "{\"decisionAssistEnabled\":false}", "{\"decisionAssistEnabled\":null}")) {
            assertFalse(mapper.readValue(body, AiAgentController.AgentChatRequest.class).isDecisionAssistEnabled());
        }
        for (String value : List.of("\"true\"", "\"false\"", "1", "0", "\"\"", "{}", "[]")) {
            assertThrows(JsonMappingException.class, () -> mapper.readValue(
                    "{\"decisionAssistEnabled\":" + value + "}", AiAgentController.AgentChatRequest.class), value);
        }
        assertTrue(mapper.readValue("{\"isDir\":\"true\"}", AiAgentController.ContextItem.class).isDir(),
                "strict consent must not alter Jackson coercion for unrelated DTO properties");
    }

    @Test
    void decisionOptInSurvivesDurableSerializationPendingEditAndRestart() throws Exception {
        for (boolean enabled : List.of(false, true)) {
            var request = request("queued", "consent-" + enabled, "queue");
            request.setDecisionAssistEnabled(enabled);
            AgentInboxItem row = service.submit(request, 7L);
            assertEquals(enabled, new ObjectMapper().readTree(row.getRequestJson()).path("decisionAssistEnabled").booleanValue());

            service.edit("conv-1", row.getId(), "edited text", "steer", null, row.getRevision());
            AgentInboxService restarted = new AgentInboxService(repository, sse, mock(AgentRunStateService.class));
            var restored = restarted.requestOf(restarted.require(row.getId()));
            assertEquals("edited text", restored.getMessage());
            assertEquals("steer", restored.getSubmissionMode());
            assertEquals(enabled, restored.isDecisionAssistEnabled(),
                    "editing text/mode and restarting must not change the submission's consent");
        }
    }

    @Test
    void idempotentRetryCannotUpgradeOrDowngradeTheOriginalConsent() {
        for (boolean originallyEnabled : List.of(false, true)) {
            var original = request("original", "retry-consent-" + originallyEnabled, "queue");
            original.setDecisionAssistEnabled(originallyEnabled);
            var row = service.submit(original, 7L);
            var retry = request("changed retry", original.getClientRequestId(), "steer");
            retry.setDecisionAssistEnabled(!originallyEnabled);
            var same = service.submit(retry, 7L);
            assertEquals(row.getId(), same.getId());
            assertEquals(originallyEnabled, service.requestOf(same).isDecisionAssistEnabled());
            assertEquals("original", service.requestOf(same).getMessage());
        }
        assertEquals(2, table.size());
    }

    @Test
    void newDisabledSubmissionAndLegacyPayloadDoNotInheritEarlierConsent() {
        var enabled = request("enabled", "on", "queue");
        enabled.setDecisionAssistEnabled(true);
        service.submit(enabled, 7L);
        var disabled = service.submit(request("off", "off", "queue"), 7L);
        assertFalse(service.requestOf(disabled).isDecisionAssistEnabled());
        var legacy = new AgentInboxItem();
        legacy.setId("legacy");
        legacy.setRequestJson("{\"projectId\":42,\"conversationId\":\"conv-1\",\"message\":\"older client\"}");
        assertFalse(service.requestOf(legacy).isDecisionAssistEnabled());
    }

    private void awaitThenSubmit(CountDownLatch start, List<AgentInboxItem> out,
                                 AiAgentController.AgentChatRequest request) {
        try { start.await(); out.add(service.submit(request, 7L)); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private AgentInboxItem save(AgentInboxItem row) { table.put(row.getId(), row); return row; }

    private List<AgentInboxItem> rows(String conversationId, String state) {
        return table.values().stream()
                .filter(i -> Objects.equals(conversationId, i.getConversationId()))
                .filter(i -> state == null || Objects.equals(state, i.getState()))
                .sorted(Comparator.comparing(AgentInboxItem::getPosition)
                        .thenComparing(AgentInboxItem::getCreatedAt))
                .toList();
    }

    private static AiAgentController.AgentChatRequest request(String message, String key, String mode) {
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(42L);
        request.setConversationId("conv-1");
        request.setMessage(message);
        request.setDisplayText("display " + message);
        request.setModel("qwen/qwen3.7-flash");
        request.setClientRequestId(key);
        request.setSubmissionMode(mode);
        return request;
    }
    @Test
    void clarificationSnapshotSurvivesServiceRestartAndIsConsumedOnce() {
        AgentInboxItem original = service.submit(request("修订这份法律意见书", "review", null), 7L);
        service.claim(original.getId(), "review-run");
        AgentInboxService.Clarification context = new AgentInboxService.Clarification(
                List.of("修订这份法律意见书"), List.of("legal-opinion-review"), 5L, "意见书.docx");
        service.rememberClarification("review-run", "ask-review", context);
        AgentInboxService restarted = new AgentInboxService(repository, sse, mock(AgentRunStateService.class));
        String answer = "<ask_user_answer id=\"ask-review\">Selected:\n- 核对事实后修订</ask_user_answer>";
        assertNull(restarted.takeClarification("conv-1", 42L, 8L, answer, "5"), "其他用户不能取得原范围");
        assertNull(restarted.takeClarification("conv-1", 43L, 7L, answer, "5"), "其他项目不能取得原范围");
        assertNull(restarted.takeClarification("conv-1", 42L, 7L, answer.replace("ask-review", "ask-stale"), "5"));
        assertEquals(context, restarted.takeClarification("conv-1", 42L, 7L, answer, "99"),
                "切文件时返回原目标但不消费待回答范围");
        AgentInboxItem switchedAnswer = service.submit(request(answer, "switched-answer", null), 7L);
        service.claim(switchedAnswer.getId(), "switched-run");
        assertEquals(context, restarted.takeClarification("conv-1", 42L, 7L, answer, "5"),
                "切文件失败后同问题重答仍可恢复未消费范围");
        assertNull(restarted.takeClarification("conv-1", 42L, 7L, answer, "5"), "迟到的重复回答不能再次恢复旧范围");
        assertEquals("修订这份法律意见书", restarted.requestOf(original).getMessage());
    }

    @Test
    void openQuestionIsTheTurnRightBeforeThisOneAndIsNotConsumed() {
        AgentInboxItem original = service.submit(request("审一下这份合同，把问题标出来", "mark", null), 7L);
        service.claim(original.getId(), "mark-run");
        AgentInboxService.Clarification context = new AgentInboxService.Clarification(
                List.of("审一下这份合同，把问题标出来"), List.of("contract-review"), null, null);
        service.rememberClarification("mark-run", "ask-side", context);
        AgentInboxItem typed = service.submit(request("买方", "typed", null), 7L);
        service.claim(typed.getId(), "typed-run");
        assertEquals(context, service.openQuestion("conv-1", 42L, 7L, "typed-run"));
        assertEquals(context, service.openQuestion("conv-1", 42L, 7L, "typed-run"), "只读，不消费");
        assertNull(service.openQuestion("conv-1", 42L, 8L, "typed-run"), "其他用户取不到");
        AgentInboxItem later = service.submit(request("把这些都改好", "later", null), 7L);
        service.claim(later.getId(), "later-run");
        assertNull(service.openQuestion("conv-1", 42L, 7L, "later-run"), "隔了一轮就不再是对那个提问的回答");
    }

    @Test
    void unrelatedNewTurnInvalidatesOlderClarification() {
        AgentInboxItem original = service.submit(request("修订这份法律意见书", "review", null), 7L);
        service.claim(original.getId(), "review-run");
        service.rememberClarification("review-run", "ask-review", new AgentInboxService.Clarification(
                List.of("修订这份法律意见书"), List.of("legal-opinion-review"), 5L, "意见书.docx"));
        AgentInboxItem newer = service.submit(request("另一个任务", "new", null), 7L);
        service.claim(newer.getId(), "new-run");
        assertNull(service.takeClarification("conv-1", 42L, 7L,
                "<ask_user_answer id=\"ask-review\">Selected:\n- 继续</ask_user_answer>", "5"));
    }

    @Test
    void unstartedSteeringReturnsAheadOfNewInputsWithoutReplayingTheStartedOne() {
        var active = service.submit(request("first", "release-first", "steer"), 7L);
        var secondRequest = request("second", "release-second", "steer");
        var attachment = new AiAgentController.ContextItem(); attachment.setId("88"); attachment.setName("certificate.pdf");
        secondRequest.setContextItems(List.of(attachment));
        var second = service.submit(secondRequest, 7L);
        var third = service.submit(request("third", "release-third", "steer"), 7L);
        service.claimPendingSteering("conv-1", "interrupted-run", false);
        var later = service.submit(request("later queued", "release-later", "queue"), 7L);
        long secondRevision = second.getRevision(), laterRevision = later.getRevision();
        String payload = second.getRequestJson();
        clearInvocations(sse);

        service.releaseUnstartedSteering("conv-1", "interrupted-run", List.of(third.getId(), second.getId(), second.getId()));

        assertEquals(AgentInboxService.APPLIED, active.getState());
        assertEquals(List.of(second.getId(), third.getId(), later.getId()), rows("conv-1", AgentInboxService.PENDING)
                .stream().map(AgentInboxItem::getId).toList());
        assertNull(second.getRunId()); assertNull(second.getAppliedSequence());
        assertEquals(secondRevision + 1, second.getRevision());
        assertEquals(laterRevision + 1, later.getRevision());
        assertEquals(payload, second.getRequestJson());
        assertEquals("88", service.requestOf(second).getContextItems().get(0).getId());
        verify(sse).send(eq("conv-1"), eq("inbox_updated"), any());
        verify(sse, never()).send(any(), eq("input_applied"), any());
        service.interruptRun("interrupted-run");
        assertEquals(AgentInboxService.INTERRUPTED, active.getState());
        assertEquals(AgentInboxService.PENDING, second.getState());
        assertEquals(second.getId(), service.nextPending("conv-1").orElseThrow().getId());
    }

    @Test
    void staleReleaseCannotMoveAnotherRunConversationOrAlreadyPendingInput() {
        var old = service.submit(request("old", "stale-old", "steer"), 7L);
        service.claim(old.getId(), "new-run");
        var foreignRequest = request("foreign", "stale-foreign", "steer"); foreignRequest.setConversationId("other");
        var foreign = service.submit(foreignRequest, 7L); service.claim(foreign.getId(), "old-run");
        var pending = service.submit(request("pending", "stale-pending", "steer"), 7L);
        long revision = pending.getRevision();
        clearInvocations(sse);
        service.releaseUnstartedSteering("conv-1", "old-run", List.of(old.getId(), foreign.getId(), pending.getId(), "missing"));
        assertEquals(AgentInboxService.APPLIED, old.getState()); assertEquals("new-run", old.getRunId());
        assertEquals(AgentInboxService.APPLIED, foreign.getState());
        assertEquals(AgentInboxService.PENDING, pending.getState()); assertEquals(revision, pending.getRevision());
        verifyNoInteractions(sse);
    }

    private AgentInboxItem started(String message, String key, String runId) {
        AgentInboxItem row = service.submit(request(message, key, "queue"), 7L);
        return service.claim(row.getId(), runId);
    }

    /** dev-board#2588：编号留在历史里、模型写得出来；只有最近开跑的那条上挂着的才算数。 */
    @Test
    void onlyTheLatestTurnsCardCanBeAnswered() {
        var row = started("delete it", "k1", "run-1");
        String conv = row.getConversationId();
        Long project = row.getProjectId();
        service.rememberPendingCall("run-1", "ask-2", new AgentInboxService.PendingCall("move_to_trash", "{}"));
        assertEquals("move_to_trash", service.awaitingTool(conv, project, 7L, "ask-2"));
        assertNull(service.awaitingTool(conv, project, 7L, "ask-1"));
        assertNull(service.awaitingTool(conv, project, 8L, "ask-2"));
        assertNull(service.awaitingTool(conv, project + 1, 7L, "ask-2"));

        var later = started("something else", "k2", "run-2");
        String answer = "<ask_user_answer id=\"ask-2\">\nSelected:\n- Run\n</ask_user_answer>";
        for (String state : List.of(AgentInboxService.APPLIED, AgentInboxService.INTERRUPTED)) {
            if (state.equals(AgentInboxService.INTERRUPTED)) service.interruptRun("run-2");
            assertEquals(state, service.require(later.getId()).getState());
            assertNull(service.awaitingTool(conv, project, 7L, "ask-2"));
            assertNull(service.takePendingCallByQuestionId(conv, project, 7L, "ask-2"));
            assertNull(service.takePendingCall(conv, project, 7L, answer));
        }
    }

    /** dev-board#2863: the account the card was shown for is kept with it; a card stored by an older version has none. */
    @Test
    void aStoredCardKeepsTheAccountItWasShownForAndOlderCardsStillOpen() {
        var row = started("make a picture", "k1", "run-1");
        String conv = row.getConversationId();
        Long project = row.getProjectId();
        var call = new AgentInboxService.PendingCall("image_generate_asset", "{}", null, "deepseek", null);
        service.rememberPendingCall("run-1", "ask-1", call);
        assertEquals(call, service.takePendingCallByQuestionId(conv, project, 7L, "ask-1"));

        service.rememberPendingCall("run-1", "ask-2", new AgentInboxService.PendingCall("move_to_trash", "{}"));
        var stored = table.values().stream().filter(r -> r.getRequestJson().contains("_pendingCall")).findFirst().orElseThrow();
        stored.setRequestJson(stored.getRequestJson().replace(",\"ownAccount\":null", ""));
        assertFalse(stored.getRequestJson().contains("ownAccount"));
        assertEquals(new AgentInboxService.PendingCall("move_to_trash", "{}"),
                service.takePendingCallByQuestionId(conv, project, 7L, "ask-2"));
    }

    /** dev-board#3111：删表格的卡存下的指纹跟着落库，重启后仍能核对；升级前出的卡没有这一项，照样取得出来。 */
    @Test
    void theTableSnapshotIsStoredWithTheCard() {
        var row = started("delete the row", "k1", "run-1");
        var call = new AgentInboxService.PendingCall("doc_table_delete", "{}", null, null, null, "0/6x3/abc");
        service.rememberPendingCall("run-1", "ask-1", call);
        assertEquals(call, service.takePendingCallByQuestionId(row.getConversationId(), row.getProjectId(), 7L, "ask-1"));

        service.rememberPendingCall("run-1", "ask-2", new AgentInboxService.PendingCall("doc_table_delete", "{}"));
        var stored = table.values().stream().filter(r -> r.getRequestJson().contains("_pendingCall")).findFirst().orElseThrow();
        stored.setRequestJson(stored.getRequestJson().replace(",\"tableSnapshot\":null", ""));
        assertFalse(stored.getRequestJson().contains("tableSnapshot"));
        assertEquals(new AgentInboxService.PendingCall("doc_table_delete", "{}"),
                service.takePendingCallByQuestionId(row.getConversationId(), row.getProjectId(), 7L, "ask-2"));
    }

    @Test
    void aNewTurnDropsEveryUnansweredCardExceptTheOneItAnswers() {
        var row = started("delete it", "k1", "run-1");
        String conv = row.getConversationId();
        Long project = row.getProjectId();
        var call = new AgentInboxService.PendingCall("law_search", "{}", null, null, "cn:a#1"); // 价格卡给哪个账户看的也要落库
        service.rememberPendingCall("run-1", "ask-1", call);
        String answer = "<ask_user_answer id=\"ask-1\">\nSelected:\n- Run\n</ask_user_answer>";
        started(answer, "k2", "run-2");
        assertNull(service.abandonPendingCalls(conv, project, 7L, answer, "run-2"));
        assertEquals(call, service.takePendingCall(conv, project, 7L, answer));

        service.rememberPendingCall("run-2", "ask-2", call);
        started("never mind", "k3", "run-3");
        assertEquals(call, service.abandonPendingCalls(conv, project, 7L, "never mind", "run-3"));
        assertTrue(table.values().stream().noneMatch(r -> r.getRequestJson().contains("_pendingCall")));
        assertNull(service.abandonPendingCalls(conv, project, 7L, "never mind", "run-3"), "said once");
    }

    /** 带过插话的一轮被重启打断：接着跑之后它又是最近开跑的，新出的卡答得上（dev-board#2588）。 */
    @Test
    void aCardShownAfterARestartResumesASteeredTurnCanBeAnswered() {
        var row = started("review the contract", "k1", "run-1");
        started("and the annex", "k2", "run-1");
        service.saveRestartCheckpoint(row.getId(), new ObjectMapper().createObjectNode().put("version", 1));
        service.interruptRun("run-1");
        service.resumeRestartCheckpoint(row.getId());
        service.rememberPendingCall("run-1", "ask-1", new AgentInboxService.PendingCall("move_to_trash", "{}"));
        assertEquals("move_to_trash", service.awaitingTool(row.getConversationId(), row.getProjectId(), 7L, "ask-1"));
    }

    /** 没有接着跑、另起了一轮：旧检查点作废时不能让旧的一条排到新一轮后面。 */
    @Test
    void droppingAnOldCheckpointDoesNotOutrankTheNewTurn() {
        var old = started("review the contract", "k1", "run-1");
        service.saveRestartCheckpoint(old.getId(), new ObjectMapper().createObjectNode().put("version", 1));
        service.interruptRun("run-1");
        started("something else", "k2", "run-2");
        service.consumeRestartCheckpoint(old.getId());
        service.rememberPendingCall("run-2", "ask-2", new AgentInboxService.PendingCall("move_to_trash", "{}"));
        assertEquals("move_to_trash", service.awaitingTool(old.getConversationId(), old.getProjectId(), 7L, "ask-2"));
    }

    /** 进程停在「收下、还没开跑」之间：手机那边已是失败或超时，重启后不能再跑它；电脑上自己排的队照旧。 */
    @Test
    void aPhoneMessageThatNeverStartedDoesNotSurviveARestart() {
        AgentInboxItem phone = service.submit(request("from the phone", "mobile-r1", "queue"), 7L);
        AgentInboxItem desk = service.submit(request("from the desk", "desk-1", "queue"), 7L);
        AgentInboxItem fresh = service.submit(request("after the restart", "mobile-r2", "queue"), 7L);
        fresh.setCreatedAt(java.time.LocalDateTime.now().plusMinutes(1));
        when(repository.findIdsAfter(anyString(), any())).thenAnswer(inv -> "".equals(inv.getArgument(0))
                ? List.of(phone.getId(), desk.getId(), fresh.getId()) : List.of());
        new AgentInboxService(repository, sse, mock(AgentRunStateService.class)).run(null);
        assertEquals(List.of(AgentInboxService.DELETED, AgentInboxService.PENDING, AgentInboxService.PENDING),
                List.of(table.get(phone.getId()).getState(), table.get(desk.getId()).getState(), table.get(fresh.getId()).getState()));
        assertNull(table.get(phone.getId()).getClientRequestId(), "the phone may send it again under the same id");
        assertEquals("", table.get(phone.getId()).getMessage());
    }
}
