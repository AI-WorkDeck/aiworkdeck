// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.writing;

import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.CancellableStreamingChatModel;
import com.checkba.service.ai.OpenRouterStreamingChatModel;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.TokenUsageService;
import com.checkba.service.ai.own.OwnAiAccounts;
import com.checkba.service.ai.own.OwnAiProvider;
import com.checkba.service.ai.own.OwnAiRouting;
import com.checkba.service.ai.own.OwnAiSelection;
import com.checkba.service.ai.own.plan.PlanPrograms;
import com.checkba.service.ai.own.plan.PlanProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static com.checkba.service.writing.WritingContextService.*;
import static com.checkba.service.writing.WritingTypes.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WritingSuggestionOwnAiTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private WritingContextService contexts;
    private ChatModelFactory factory;
    private TokenUsageService usage;
    private OwnAiAccounts accounts;
    private Map<String, String> db;
    private OwnAiSelection selection;
    private WritingSuggestionService service;
    private Snapshot snapshot;

    @BeforeEach
    void setUp() {
        contexts = mock(WritingContextService.class);
        factory = mock(ChatModelFactory.class);
        usage = mock(TokenUsageService.class);
        accounts = new OwnAiAccounts();
        db = new HashMap<>();
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(inv -> db.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        doAnswer(inv -> { db.put(inv.getArgument(0), inv.getArgument(1)); return null; })
                .when(settings).set(anyString(), anyString());
        selection = new OwnAiSelection(accounts, settings, true);

        String body = "甲方：北京澄屿设备有限公司\n乙方：杭州禾序商贸有限公司\n合同价款为人民币50万元，乙方应于2026年5月1日前交付全部设备。";
        String before = "乙方应于2026年5月1日前";
        ContractWritingProfile profile = new ContractWritingProfile();
        Context c = new Context(profile.id(), profile.label(), "正文", before, "", "甲方", "");
        Source src = new Source("active-document", 100L, "合同", "v1", "正文", body);
        Request r = new Request(100L, "rev-1", body, before, "", "", profile.label(), "正文", profile.id(), List.of());
        snapshot = new Snapshot(10L, 1L, r, new Settings("甲方", "", List.of()), c, profile, List.of(src),
                List.of(new Fact("f1", "CLAUSE", "交付义务", "交付全部设备", "乙方", "CONTRACT_TERM", "active-document",
                        "乙方应于2026年5月1日前交付全部设备")),
                List.of());
        when(contexts.capture(eq(1L), eq(10L), any())).thenReturn(snapshot);
    }

    @AfterEach
    void tearDown() {
        if (service != null) service.close();
    }

    @Test
    void customWithSingleModelSkipsAutocompleteWithExplanationAndNeverCallsOfficial() {
        accounts.replaceAll(Map.of("custom", new OwnAiAccounts.Account("sk-c", "https://api.example.com/v1")));
        selection.setModels("custom", "only-one-model", "");
        selection.setActive("custom");
        OwnAiRouting routing = new OwnAiRouting(accounts, selection);
        service = new WritingSuggestionService(contexts, factory, usage, JSON, routing);

        WritingSuggestionService.View view = service.start(1L, 10L,
                new WritingSuggestionService.Input("autocomplete", snapshot.request()));

        assertEquals("EMPTY", view.status());
        assertTrue(view.advice().isEmpty());
        assertFalse(view.error().isBlank(), "must explain why autocomplete was skipped");
        assertTrue(view.warnings().stream().anyMatch(w -> w.contains("两种不同模型") || w.contains("two distinct models")));
        verifyNoInteractions(factory, usage);
    }

    @Test
    void ownAccountDualReviewUsesTwoDistinctModelsFromSameProviderViaInterface() throws Exception {
        OwnAiRouting routing = mock(OwnAiRouting.class);
        when(routing.active()).thenReturn(true);
        when(routing.modelFor(null)).thenReturn("deepseek-v4-pro");
        when(routing.automaticReviewModels()).thenReturn(List.of("deepseek-v4-pro", "deepseek-flash"));

        List<String> calledModels = new CopyOnWriteArrayList<>();
        String candidateText = "交付全部设备。";
        String genJson = JSON.writeValueAsString(Map.of(
                "abstain", false,
                "usefulness", "completes_current_thought",
                "evidence", "direct_support",
                "suggestions", List.of(Map.of(
                        "text", candidateText,
                        "kind", "sentence",
                        "factIds", List.of("F1"),
                        "sourceIds", List.of("active-document"),
                        "explanation", "合同载明交付义务"))));
        String assembled = snapshot.context().before() + candidateText + snapshot.context().after();
        String rev0Json = JSON.writeValueAsString(Map.of(
                "correctedText", assembled,
                "reason", "来源支持完整表述",
                "facts", "entailed",
                "grammar", "valid",
                "continuation", "appropriate",
                "reviewedCandidate", candidateText,
                "evidence", List.of(Map.of("factId", "f1", "quote", "乙方应于2026年5月1日前交付全部设备"))));
        String rev1Json = JSON.writeValueAsString(Map.of(
                "reason", "无反例，来源确定支持",
                "facts", "entailed",
                "grammar", "valid",
                "continuation", "appropriate",
                "reviewedCandidate", candidateText,
                "evidence", List.of(Map.of("factId", "f1", "quote", "乙方应于2026年5月1日前交付全部设备"))));

        CancellableStreamingChatModel genModel = stubModel("deepseek-v4-pro", genJson, calledModels);
        CancellableStreamingChatModel rev0Model = stubModel("deepseek-v4-pro", rev0Json, calledModels);
        CancellableStreamingChatModel rev1Model = stubModel("deepseek-flash", rev1Json, calledModels);

        when(routing.streaming(eq("deepseek-v4-pro"), any(Duration.class))).thenReturn(genModel, rev0Model);
        when(routing.streaming(eq("deepseek-flash"), any(Duration.class))).thenReturn(rev1Model);

        service = new WritingSuggestionService(contexts, factory, usage, JSON, routing);
        WritingSuggestionService.View view = service.start(1L, 10L,
                new WritingSuggestionService.Input("autocomplete", snapshot.request()));

        assertEquals("READY", view.status());
        assertEquals(1, view.advice().size());
        assertEquals(candidateText, view.advice().get(0).text());
        assertEquals(List.of("deepseek-v4-pro", "deepseek-v4-pro", "deepseek-flash"), calledModels);
        verifyNoInteractions(factory, usage);
    }

    @Test
    void subscriptionPlanBlocksAutocompleteByDefaultAndAllowsWhenExplicitlyEnabled() {
        PlanPrograms planPrograms = new PlanPrograms();
        planPrograms.replaceAll(Map.of(
                PlanProvider.CLAUDE_PLAN,
                new PlanPrograms.ProgramInfo(List.of("/usr/local/bin/claude"), "/tmp/ignored-home", "2.1.355", PlanPrograms.PlanState.OK)
        ));
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(inv -> db.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        doAnswer(inv -> { db.put(inv.getArgument(0), inv.getArgument(1)); return null; })
                .when(settings).set(anyString(), anyString());

        OwnAiSelection planSelection = new OwnAiSelection(accounts, settings, true, planPrograms, null);
        planSelection.setActive("claude-plan");

        // Spy on routing so we prove ZERO model calls are even attempted when plan autocomplete is off
        OwnAiRouting routing = spy(new OwnAiRouting(accounts, planSelection, Map.of(), Duration.ofSeconds(10), planPrograms, null));
        service = new WritingSuggestionService(contexts, factory, usage, JSON, routing);

        // Default off: backend blocks autocomplete without calling streaming() or official factory
        assertTrue(routing.isPlanAutocompleteBlocked());
        WritingSuggestionService.View blocked = service.start(1L, 10L,
                new WritingSuggestionService.Input("autocomplete", snapshot.request()));
        assertEquals("EMPTY", blocked.status());
        assertTrue(blocked.advice().isEmpty());
        verify(routing, never()).streaming(any(), any());
        verifyNoInteractions(factory, usage);

        // Switching back to API-key provider restores normal autocomplete (plan toggle does not interfere)
        accounts.replaceAll(Map.of("deepseek", new OwnAiAccounts.Account("sk-ds", null)));
        planSelection.setActive("deepseek");
        assertFalse(routing.isPlanAutocompleteBlocked());

        // Switching back to claude-plan remembers default off; enabling it unblocks dual review
        planSelection.setActive("claude-plan");
        assertTrue(routing.isPlanAutocompleteBlocked());
        planSelection.setPlanAutocompleteEnabled(true);
        assertFalse(routing.isPlanAutocompleteBlocked());
        assertEquals(List.of("claude-opus-5-6", "claude-haiku-5-5"), routing.automaticReviewModels());
    }

    /** The account can be switched while a suggestion is running; its usage stays with the account that ran it. */
    @Test
    void usageFollowsTheAccountThatStartedTheAutomaticSuggestion() {
        for (boolean startedOnOwn : new boolean[]{true, false}) {
            OwnAiRouting routing = mock(OwnAiRouting.class);
            java.util.concurrent.atomic.AtomicBoolean own = new java.util.concurrent.atomic.AtomicBoolean(startedOnOwn);
            when(routing.active()).thenAnswer(inv -> own.get());
            when(routing.modelFor(null)).thenReturn("m-a");
            when(routing.automaticReviewModels()).thenReturn(List.of("m-a", "m-b"));
            CancellableStreamingChatModel gen = stubModel("m-a", "{}", new ArrayList<>(), () -> own.set(!startedOnOwn));
            CancellableStreamingChatModel other = stubModel("m-b", "{}", new ArrayList<>());
            when(routing.streaming(eq("m-a"), any(Duration.class))).thenReturn(gen);
            when(routing.streaming(eq("m-b"), any(Duration.class))).thenReturn(other);
            OpenRouterStreamingChatModel officialGen = official(gen);
            OpenRouterStreamingChatModel officialOther = official(other);
            when(factory.getAutomaticWritingModel(any(Duration.class))).thenReturn(officialGen);
            when(factory.getAutomaticWritingReviewModel(any(Duration.class), eq(0))).thenReturn(officialGen);
            when(factory.getAutomaticWritingReviewModel(any(Duration.class), eq(1))).thenReturn(officialOther);
            clearInvocations(usage);

            service = new WritingSuggestionService(contexts, factory, usage, JSON, routing);
            service.start(1L, 10L, new WritingSuggestionService.Input("autocomplete", snapshot.request()));
            service.close();

            assertEquals(!startedOnOwn, own.get(), "the switch must have happened mid-request");
            verify(usage, times(startedOnOwn ? 0 : 1)).recordUsage(any(), any(), eq("m-a"), any(), any());
        }
    }

    /** The official factory returns the concrete class, so the stub has to be one too. */
    private static OpenRouterStreamingChatModel official(CancellableStreamingChatModel to) {
        OpenRouterStreamingChatModel m = mock(OpenRouterStreamingChatModel.class);
        when(m.modelName()).thenAnswer(inv -> to.modelName());
        when(m.generateCancellable(any(), anyInt(), any())).thenAnswer(inv -> {
            to.generateForBlocking(inv.getArgument(0), null, inv.getArgument(1), inv.getArgument(2));
            return null;
        });
        return m;
    }

    private static CancellableStreamingChatModel stubModel(String name, String output, List<String> recorder) {
        return stubModel(name, output, recorder, () -> {});
    }

    private static CancellableStreamingChatModel stubModel(String name, String output, List<String> recorder, Runnable before) {
        return new CancellableStreamingChatModel() {
            @Override public String modelName() { return name; }
            @Override public Runnable generateWithCanceller(List<ChatMessage> m, List<ToolSpecification> t, StreamingResponseHandler<AiMessage> h) { return () -> {}; }
            @Override public Runnable generateForBlocking(List<ChatMessage> m, List<ToolSpecification> t, Integer maxTokens, StreamingResponseHandler<AiMessage> h) {
                recorder.add(name);
                before.run();
                h.onComplete(Response.from(AiMessage.from(output), new TokenUsage(10, 10)));
                return () -> {};
            }
            @Override public Runnable consultRound(List<ChatMessage> m, List<ToolSpecification> t, String tc, StreamingResponseHandler<AiMessage> h) { return () -> {}; }
            @Override public CancellableStreamingChatModel oneShot() { return this; }
            @Override public void generate(List<ChatMessage> m, StreamingResponseHandler<AiMessage> h) {}
        };
    }
}
