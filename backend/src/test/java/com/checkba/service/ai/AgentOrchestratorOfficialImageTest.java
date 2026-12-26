// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.checkba.config.AiContextProperties;
import com.checkba.config.AiFailoverProperties;
import com.checkba.controller.ai.AiAgentController;
import com.checkba.model.entity.ImageAssetGeneration;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ImageAssetGenerationRepository;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.context.ContextCompressor;
import com.checkba.service.ai.context.RunLoopCompactor;
import com.checkba.service.ai.memory.MemoryPipelineService;
import com.checkba.service.ai.own.OfficialImageConfirmation;
import com.checkba.service.ai.own.OfficialImagePermits;
import com.checkba.service.ai.own.OfficialImagePermits.Action;
import com.checkba.service.ai.own.OfficialImagePermits.Scope;
import com.checkba.service.ai.own.OwnAiAccounts;
import com.checkba.service.ai.own.OwnAiRoutingFixture;
import com.checkba.service.ai.skill.SkillRouter;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.StreamingChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * "Ask before official AI makes an image" (dev-board#2863, INTERFACE.md section 7), from the AI's tool call to the
 * permit the PPT window holds. Permits and account routing are the real ones; {@link #startOfficial} stands in for
 * the controller and counts the official starts: 0, or exactly 1 after the user pressed the button.
 */
class AgentOrchestratorOfficialImageTest {

    private static final String MODEL = "deepseek-v4-pro";
    private static final String DECK = "pptx_generate";
    private static final String IMAGE = "image_generate_asset";
    private static final String DECK_ARGS =
            "{\"topic\":\"股东会材料\",\"parentId\":30,\"fileName\":\"材料\",\"style\":\"简约\",\"language\":\"zh\"}";
    private static final String IMAGE_ARGS =
            "{\"requestKey\":\"cover-1\",\"prompt\":\"天平\",\"aspectRatio\":\"16:9\"}";

    private ChatModelFactory chatModelFactory;
    private ProjectAiMessageService messageService;
    private ProjectFileService projectFiles;
    private ToolRegistry toolRegistry;
    private ImageAssetGenerationRepository imageTasks;
    private AgentOrchestrator orchestrator;
    private OwnAiRoutingFixture account;
    private OfficialImagePermits permits;
    private final List<String> cards = new CopyOnWriteArrayList<>();
    private final List<String> errors = new CopyOnWriteArrayList<>();
    /** Tool, arguments and permit of every image tool that really ran. */
    private record Ran(String tool, String args, String permit) {}
    private final List<Ran> ran = new CopyOnWriteArrayList<>();
    private volatile Runnable whileToolRuns = () -> { };
    private int official;

    private static class ScriptModel implements StreamingChatLanguageModel {
        private final List<AiMessage> script;
        final AtomicInteger calls = new AtomicInteger();
        volatile List<ChatMessage> lastMessages = List.of();

        ScriptModel(List<AiMessage> script) {
            this.script = script;
        }

        @Override
        public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
            lastMessages = new ArrayList<>(messages);
            AiMessage msg = script.get(Math.min(calls.getAndIncrement(), script.size() - 1));
            if (msg.text() != null && !msg.text().isEmpty()) handler.onNext(msg.text());
            handler.onComplete(Response.from(msg));
        }

        @Override
        public void generate(List<ChatMessage> messages, List<ToolSpecification> tools,
                             StreamingResponseHandler<AiMessage> handler) {
            generate(messages, handler);
        }

        String seen() {
            return String.valueOf(lastMessages);
        }
    }

    @BeforeEach
    void setUp() {
        account = new OwnAiRoutingFixture("http://127.0.0.1:9");
        account.selection.setActive("deepseek");
        permits = new OfficialImagePermits(Clock.systemUTC(), account.accounts, account.selection);

        chatModelFactory = mock(ChatModelFactory.class);
        when(chatModelFactory.usesOwnAccount()).thenReturn(true);
        when(chatModelFactory.resolveEffectiveModelId(any())).thenReturn(MODEL);
        when(chatModelFactory.effectiveModelSupportsTools(any())).thenReturn(true);
        SseEmitterService sse = mock(SseEmitterService.class);
        doAnswer(inv -> {
            String data = String.valueOf((Object) inv.getArgument(2));
            if ("ask_user".equals(inv.getArgument(1))) cards.add(data);
            if ("error".equals(inv.getArgument(1))) errors.add(data);
            return null;
        }).when(sse).send(any(), any(), any());

        messageService = mock(ProjectAiMessageService.class);
        when(messageService.countByConversationId(any())).thenReturn(2L);
        when(messageService.listByConversationId(any()))
                .thenReturn(List.of(mock(ProjectAiMessage.class), mock(ProjectAiMessage.class)));
        when(messageService.upsertAssistantMessage(any(), any(), any(), any(), any())).thenReturn(1L);
        when(messageService.conversationScopeOf(startsWith("assign-run")))
                .thenReturn(ConversationIssuanceService.ASSIGNMENT_SCOPE);

        ContextAssemblerService assembler = mock(ContextAssemblerService.class);
        when(assembler.assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> new ArrayList<ChatMessage>(List.of(
                        SystemMessage.from("system"), UserMessage.from("做一份股东会 PPT"))));

        projectFiles = mock(ProjectFileService.class);
        file(30L, true, null);
        file(12L, false, 30L);

        toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of());
        when(toolRegistry.resolve(anyString())).thenReturn(Optional.empty());
        when(toolRegistry.execute(any(), any(), any())).thenAnswer(inv -> {
            String tool = inv.getArgument(0);
            // As the real tools do: take the approval staged for this conversation. The PPT window then holds it.
            String conversationId = ((com.checkba.service.ai.tools.ToolContext) inv.getArgument(2)).conversationId();
            ran.add(new Ran(tool, inv.getArgument(1), OfficialImageConfirmation.takeApprovedPermit(conversationId,
                    DECK.equals(tool) ? Action.DECK : Action.IMAGE)));
            whileToolRuns.run();
            return new ToolRegistry.ToolResult("started", null, true);
        });

        SkillRouter skillRouter = mock(SkillRouter.class);
        when(skillRouter.visibleTools(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(skillRouter.activeSkill(any())).thenReturn(Optional.empty());
        XmlToolCallParser parser = mock(XmlToolCallParser.class);
        when(parser.containsToolCall(any())).thenReturn(false);

        AiContextProperties contextProperties = new AiContextProperties();
        AgentRunStateService runState = new AgentRunStateService(
                mock(com.checkba.repository.AgentRunRecordRepository.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class));
        orchestrator = new AgentOrchestrator(
                chatModelFactory, messageService, sse, mock(TokenUsageService.class), assembler,
                toolRegistry, skillRouter, parser, mock(MemoryPipelineService.class),
                projectFiles, mock(EditorBridgeService.class),
                mock(ConversationFileChangeService.class), mock(TodoListService.class),
                mock(DocumentCheckpointService.class), runState,
                mock(com.checkba.version.WorkSessionService.class), new AiFailoverProperties(),
                new RunLoopCompactor(contextProperties, new ContextCompressor(null, null, contextProperties)),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class),
                mock(com.checkba.service.telemetry.MatterClassifierService.class),
                new com.checkba.service.ai.OfficePassStateStore());
        orchestrator.setOfficialImageForTest(account.routing, permits);
        imageTasks = mock(ImageAssetGenerationRepository.class);
        when(imageTasks.findByUserIdAndProjectIdAndRequestKey(any(), any(), any())).thenReturn(Optional.empty());
        ReflectionTestUtils.setField(orchestrator, "imageAssetTasks", imageTasks);
    }

    @AfterEach
    void noRunReportedAnError() {
        assertEquals(List.of(), errors);
    }

    private void file(Long id, boolean folder, Long parent) {
        ProjectFile f = new ProjectFile();
        f.setId(id);
        f.setProjectId(1L);
        f.setIsFolder(folder);
        f.setParentId(parent);
        f.setName(folder ? "底稿" : "章程.docx");
        when(projectFiles.findFile(id)).thenReturn(Optional.of(f));
    }

    private ScriptModel run(String conversationId, String message, String mode, String openFile, AiMessage... script) {
        ScriptModel model = new ScriptModel(List.of(script));
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId(conversationId);
        request.setMessage(message);
        request.setModel(MODEL);
        request.setMode(mode);
        if (openFile != null) {
            AiAgentController.ContextItem open = new AiAgentController.ContextItem();
            open.setId(openFile);
            open.setName("章程.docx");
            request.setActiveContext(open);
        }
        orchestrator.handleUserMessage(request, 7L);
        return model;
    }

    private ScriptModel ask(String conversationId, String tool, String args) {
        return run(conversationId, "做一份股东会 PPT", null, null, call(tool, args), AiMessage.from("好的"));
    }

    private ScriptModel press(String conversationId, String card, String label) {
        return run(conversationId, answer(card, label), null, null, AiMessage.from("好的"));
    }

    private static AiMessage call(String tool, String args) {
        return AiMessage.from(List.of(ToolExecutionRequest.builder().id("t1").name(tool).arguments(args).build()));
    }

    private static String answer(String card, String label) {
        return "<ask_user_answer id=\"" + JSONUtil.parseObj(card).getStr("id") + "\">\nQuestion: q\nSelected:\n- "
                + label + "\n</ask_user_answer>";
    }

    private String onlyCard() {
        assertEquals(1, cards.size(), cards.toString());
        assertEquals("official_image", JSONUtil.parseObj(cards.get(0)).getStr("confirmKind"));
        assertEquals(List.of(), ran, "nothing runs before the user answers");
        return cards.get(0);
    }

    /** What the controller does with the permit the PPT window sends, for the arguments the tool ran with. */
    private boolean startOfficial(String conversationId, Ran r) {
        JSONObject a = JSONUtil.parseObj(r.args());
        boolean ok = permits.consume(r.permit(), DECK.equals(r.tool())
                ? Scope.forDeck(7L, 1L, conversationId, account.routing.activeProviderId(), a.getStr("topic"),
                        a.getLong("parentId"), a.getStr("fileName"), a.getStr("style"), a.getStr("language"))
                : Scope.forImage(7L, 1L, conversationId, account.routing.activeProviderId(), a.getStr("requestKey"),
                        a.getStr("prompt"), a.getStr("aspectRatio"), a.getLong("parentFolderId")));
        if (ok) official++;
        return ok;
    }

    private void approved(String conversationId, String tool, String args) {
        ask(conversationId, tool, args);
        press(conversationId, onlyCard(), OfficialImageConfirmation.USE_OFFICIAL_ZH);
        assertEquals(1, ran.size());
        assertNotNull(ran.get(0).permit());
    }

    // ---- the three buttons

    @ParameterizedTest
    @CsvSource({DECK + ",3", IMAGE + ",2"})
    void usingOfficialOnceStartsExactlyOnce(String tool, int buttons) {
        String args = DECK.equals(tool) ? DECK_ARGS : IMAGE_ARGS;
        ScriptModel asked = ask("conv-once", tool, args);
        assertEquals(1, asked.calls.get(), "the run stops at the card");
        String card = onlyCard();
        assertEquals(buttons, JSONUtil.parseObj(card).getJSONArray("options").size());

        press("conv-once", card, OfficialImageConfirmation.USE_OFFICIAL_ZH);
        press("conv-once", card, OfficialImageConfirmation.USE_OFFICIAL_ZH);   // a second click finds nothing to run
        assertEquals(1, ran.size());
    }

    @ParameterizedTest
    @CsvSource({DECK, IMAGE})
    void thePermitStartsOfficialOnceAndTheNextImageAsksAgain(String tool) {
        String args = DECK.equals(tool) ? DECK_ARGS : IMAGE_ARGS;
        approved("conv-permit", tool, args);
        assertTrue(startOfficial("conv-permit", ran.get(0)));
        assertFalse(startOfficial("conv-permit", ran.get(0)));
        assertEquals(1, official);
        ask("conv-permit", tool, args);
        assertEquals(2, cards.size(), "the consent was for one time only");
        assertEquals(1, ran.size());
    }

    @Test
    void theOtherButtonsRunNothing() {
        ask("conv-switch", DECK, DECK_ARGS);
        ScriptModel switched = press("conv-switch", onlyCard(), OfficialImageConfirmation.SWITCH_ACCOUNT_ZH);
        assertTrue(switched.seen().contains(OfficialImageConfirmation.switchAccountNote()), switched.seen());
        assertEquals("deepseek", account.routing.activeProviderId(), "the user switches in Settings, not we");

        cards.clear();
        ask("conv-slides", DECK, DECK_ARGS);
        ScriptModel slides = press("conv-slides", onlyCard(), OfficialImageConfirmation.SLIDE_BY_SLIDE_ZH);
        assertTrue(slides.seen().contains(OfficialImageConfirmation.slideBySlideNote()), slides.seen());

        cards.clear();
        ask("conv-other", DECK, DECK_ARGS);
        ScriptModel other = press("conv-other", onlyCard(), "执行");   // the ordinary approval word is not this consent
        assertTrue(other.seen().contains(OfficialImageConfirmation.cancelledNote()), other.seen());
        assertEquals(List.of(), ran);
    }

    @Test
    void switchingTheAccountEndsTheCardAndTheApproval() {
        account.accounts.replaceAll(Map.of(
                "deepseek", new OwnAiAccounts.Account("fake-deepseek", null),
                "claude", new OwnAiAccounts.Account("fake-claude", null)));
        ask("conv-acc", DECK, DECK_ARGS);
        account.selection.setActive("claude");
        ScriptModel late = press("conv-acc", onlyCard(), OfficialImageConfirmation.USE_OFFICIAL_ZH);
        assertEquals(List.of(), ran);
        assertTrue(late.seen().contains(OfficialImageConfirmation.cancelledNote()), late.seen());

        account.selection.setActive("deepseek");
        cards.clear();
        approved("conv-acc2", DECK, DECK_ARGS);
        account.selection.setActive("claude");
        account.selection.setActive("deepseek");
        assertFalse(startOfficial("conv-acc2", ran.get(0)));
    }

    // ---- nobody to ask

    @Test
    void anAssignmentRunIsToldNoInsteadOfWaitingForAnAnswer() {
        ScriptModel model = ask("assign-run-1", DECK, DECK_ARGS);
        assertEquals(List.of(), cards);
        assertEquals(List.of(), ran);
        assertTrue(model.seen().contains(OfficialImageConfirmation.nonInteractiveRefusal("deepseek")), model.seen());
    }

    @Test
    void askModeShowsNoCardAndRunsNothing() {
        run("conv-ask", "做一份 PPT", "ASK", null, call(DECK, DECK_ARGS), AiMessage.from("好的"));
        assertEquals(List.of(), cards);
        assertEquals(List.of(), ran);
    }

    // ---- stop, a new message, another conversation

    @Test
    void stoppingEndsAnApprovalAlreadyHandedOver() {
        whileToolRuns = () -> assertTrue(orchestrator.setCancelled("conv-stop"));
        approved("conv-stop", DECK, DECK_ARGS);
        assertFalse(startOfficial("conv-stop", ran.get(0)));
    }

    @Test
    void stoppingBeforeTheApprovalIsWrittenIssuesNothing() {
        ask("conv-early", DECK, DECK_ARGS);
        String card = onlyCard();
        when(toolRegistry.resolve(DECK)).thenAnswer(inv -> {
            orchestrator.setCancelled("conv-early");
            return Optional.empty();
        });
        press("conv-early", card, OfficialImageConfirmation.USE_OFFICIAL_ZH);
        assertEquals(List.of(), ran);
        assertNull(OfficialImageConfirmation.takeApprovedPermit("conv-early", Action.DECK));
    }

    @ParameterizedTest
    @CsvSource({"conv-a,false", "conv-b,true"})
    void onlyANewMessageInTheSameConversationEndsIt(String next, boolean stillGood) {
        approved("conv-a", DECK, DECK_ARGS);
        run(next, "先不做了", null, null, AiMessage.from("好的"));
        assertEquals(stillGood, startOfficial("conv-a", ran.get(0)));
        assertEquals(stillGood ? 1 : 0, official);
    }

    // ---- what is approved is what runs

    @Test
    void theArgumentsAreFrozenWhenTheCardIsShown() {
        // No folder in the call: the folder of the open document, filled in before the user sees the card
        run("conv-frozen", "做一份 PPT", null, "12", call(DECK, "{\"topic\":\"股东会材料\"}"), AiMessage.from("好的"));
        press("conv-frozen", onlyCard(), OfficialImageConfirmation.USE_OFFICIAL_ZH);   // no document open any more
        assertEquals(30L, JSONUtil.parseObj(ran.get(0).args()).getLong("parentId"));
        assertTrue(startOfficial("conv-frozen", ran.get(0)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            DECK + "|{\"topic\":\"t\",\"parentId\":30}|parentId|30",
            // Not a name pptx_generate knows: ignored, the same as without an own account
            DECK + "|{\"topic\":\"t\",\"parentFolderId\":30}|parentId|0",
            DECK + "|{\"topic\":\"t\"}|parentId|0",
            IMAGE + "|{\"requestKey\":\"k\",\"prompt\":\"p\",\"aspectRatio\":\"1:1\",\"parentId\":30}|parentFolderId|30",
            IMAGE + "|{\"requestKey\":\"k\",\"prompt\":\"p\",\"aspectRatio\":\"1:1\"}|parentFolderId|0"})
    void otherNamesAndTheProjectRootAreWrittenOut(String tool, String args, String key, long folder) {
        approved("conv-alias", tool, args);
        assertEquals(folder, JSONUtil.parseObj(ran.get(0).args()).getLong(key));
        assertTrue(startOfficial("conv-alias", ran.get(0)));
    }

    @Test
    void anUnusableFolderIsReportedInsteadOfAsked() {
        ScriptModel model = ask("conv-folder", DECK, "{\"topic\":\"t\",\"parentId\":999}");
        assertEquals(List.of(), cards);
        assertEquals(List.of(), ran);
        assertTrue(model.seen().contains("999"), model.seen());
    }

    @Test
    void anImageAlreadyRequestedIsNotAskedAgain() {
        when(imageTasks.findByUserIdAndProjectIdAndRequestKey(7L, 1L, "cover-1"))
                .thenReturn(Optional.of(new ImageAssetGeneration()));
        ask("conv-again", IMAGE, IMAGE_ARGS);
        assertEquals(List.of(), cards);
        assertEquals(1, ran.size(), "the tool returns the existing task");
        assertNull(ran.get(0).permit());
    }
}
