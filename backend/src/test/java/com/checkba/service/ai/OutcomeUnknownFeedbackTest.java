// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.config.AiContextProperties;
import com.checkba.config.AiFailoverProperties;
import com.checkba.controller.ai.AiAgentController;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.context.ContextCompressor;
import com.checkba.service.ai.context.RunLoopCompactor;
import com.checkba.service.ai.memory.MemoryPipelineService;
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
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * dev-board#471 / #2279: an editor-bridge timeout means "the backend stopped waiting", not "it did not run".
 * Only genuine outcomeUnknown receipts skip failure retry nudges and false-claim nudges/notices; normal tool
 * errors ("Error executing tool:", "Error from MCP server:", "Error: ...") must still nudge and remind the AI
 * to verify current state first before completing.
 */
class OutcomeUnknownFeedbackTest {

    private static final String MODEL = "qwen/qwen3.7-flash";

    @Test
    void bridgeTimeoutIsRecognisedAsOutcomeUnknown() {
        assertTrue(AgentOrchestrator.outcomeUnknown(EditorBridgeService.TIMEOUT_RESULT_JSON));
        assertTrue(AgentOrchestrator.outcomeUnknown(OfficeBridgeService.timeoutResultJson(30)));
        assertTrue(AgentOrchestrator.outcomeUnknown(
                "{\"error\":\"host failed after write\",\"partialResult\":{\"operation\":\"save\",\"outcomeUnknown\":true,\"retryable\":false}}"));
        assertFalse(AgentOrchestrator.outcomeUnknown("{\"error\": \"文件不存在\"}"));
        assertFalse(AgentOrchestrator.outcomeUnknown("{\"error\": \"x\", \"outcomeUnknown\": false}"));
        assertFalse(AgentOrchestrator.outcomeUnknown("{\"error\": \"x\", \"partialResult\": {\"outcomeUnknown\": false}}"));
        assertFalse(AgentOrchestrator.outcomeUnknown("Error: outcomeUnknown mentioned in plain text"));
        assertFalse(AgentOrchestrator.outcomeUnknown(null));
    }

    @Test
    void unknownInstructionNeverSaysItFailedAndForbidsResending() {
        String i = AgentOrchestrator.OUTCOME_UNKNOWN_INSTRUCTION;
        assertFalse(i.contains("did NOT take effect"));
        assertTrue(i.contains("Do NOT send the same call again"));
        assertTrue(i.contains("not confirmed"));
    }

    @Test
    void xmlFeedbackSwitchesToTheThirdState() throws Exception {
        String src = Files.readString(Path.of("src/main/java/com/checkba/service/ai/AgentOrchestrator.java"));
        assertTrue(src.contains("if (!xmlToolSuccess && outcomeUnknown(result)) {"));
        assertTrue(src.contains("modelStatus = \"UNKNOWN\";"));
        assertTrue(src.contains("instruction = OUTCOME_UNKNOWN_INSTRUCTION;"));
    }

    /** dev-board#2279: appendFailureNudge must skip counting/nudging on outcomeUnknown while still nudging on normal errors. */
    @Test
    void appendFailureNudgeSkipsOutcomeUnknownButCountsRegularErrors() {
        AgentOrchestrator orchestrator = newOrchestrator(mock(ChatModelFactory.class), mock(ToolRegistry.class));
        AgentOrchestrator.RunGuard unknownGuard = new AgentOrchestrator.RunGuard("conv-u", "run-u", 0L);
        String timeoutJson = OfficeBridgeService.timeoutResultJson(30);
        for (int i = 0; i < 4; i++) {
            String out = orchestrator.appendFailureNudge(unknownGuard, timeoutJson, false, false);
            assertEquals(timeoutJson, out, "outcomeUnknown must not append consecutive-failure retry nudge");
            assertEquals(0, unknownGuard.consecutiveFailures, "outcomeUnknown must not increment consecutiveFailures");
        }

        AgentOrchestrator.RunGuard regularGuard = new AgentOrchestrator.RunGuard("conv-r", "run-r", 0L);
        String regularError = "Error: 截止日期格式不对";
        String last = regularError;
        for (int i = 0; i < 3; i++) {
            last = orchestrator.appendFailureNudge(regularGuard, regularError, false, false);
        }
        assertEquals(3, regularGuard.consecutiveFailures);
        assertTrue(last.contains("System Note:"), "regular errors still receive failure nudge at threshold");
    }

    /**
     * dev-board#2279: when a write tool fails and the model falsely claims "已新增日程事项。",
     * normal errors (threw / MCP error / validation error) MUST trigger the false-claim nudge and notice,
     * while an Office timeout (outcomeUnknown=true) MUST NOT trigger a retry nudge or false-claim notice.
     */
    @Test
    void falseClaimNudgeAndNoticeSkipOnlyOutcomeUnknownNotRegularToolErrors() {
        String userPrompt = "帮我加一个日程：明天下午三点开会";
        String falseClaim = "已新增日程事项。";

        // 1. Unparseable exception ("Error executing tool: ...") -> must nudge & remind AI to verify state first
        var threwRun = runToolThenClaim("threw", "create_task",
                "Error executing tool: Text '明天' could not be parsed at index 0", userPrompt, falseClaim);
        assertTrue(threwRun.nudged, "Error executing tool must still trigger false-claim nudge");
        assertEquals(3, threwRun.modelCalls);
        assertTrue(threwRun.nudgeText.contains("核对一遍现状") || threwRun.nudgeText.contains("verify the current state"),
                "nudge should instruct AI to check current state before completing: " + threwRun.nudgeText);

        // 2. MCP refusal ("Error from MCP server: ...") -> must nudge
        var mcpRun = runToolThenClaim("mcp-refused", "mcp_create_task",
                "Error from MCP server: project not found, nothing was created", userPrompt, falseClaim);
        assertTrue(mcpRun.nudged, "Error from MCP server must still trigger false-claim nudge");
        assertEquals(3, mcpRun.modelCalls);

        // 3. Explicit validation error ("Error: ...") -> must nudge
        var refusedRun = runToolThenClaim("refused", "create_task",
                "Error: 截止日期格式不对", userPrompt, falseClaim);
        assertTrue(refusedRun.nudged, "validation Error must trigger false-claim nudge");
        assertEquals(3, refusedRun.modelCalls);

        // 4. Office timeout (outcomeUnknown: true) -> must NOT nudge (would risk duplicate write)
        var timeoutRun = runToolThenClaim("office-timeout", "office_replace_text",
                OfficeBridgeService.timeoutResultJson(30), userPrompt, falseClaim);
        assertFalse(timeoutRun.nudged, "outcomeUnknown timeout must not trigger false-claim retry nudge");
        assertEquals(2, timeoutRun.modelCalls);

        // Verify falseClaimNotice follows the exact same boundary: regular toolChangedSomething still shows notice;
        // explicit toolOutcomeUnknown skips it.
        AgentOrchestrator.RunGuard errGuard = new AgentOrchestrator.RunGuard("conv-n1", "run-n1", 0L);
        errGuard.userMessage = userPrompt;
        errGuard.claimNudged = true;
        errGuard.toolChangedSomething = true;
        errGuard.toolOutcomeUnknown = false;
        assertNotNull(AgentOrchestrator.falseClaimNotice(errGuard, falseClaim, n -> false, n -> false),
                "regular failed tool (toolChangedSomething=true, toolOutcomeUnknown=false) must still emit falseClaimNotice");

        AgentOrchestrator.RunGuard unknownGuard = new AgentOrchestrator.RunGuard("conv-n2", "run-n2", 0L);
        unknownGuard.userMessage = userPrompt;
        unknownGuard.claimNudged = true;
        unknownGuard.toolChangedSomething = true;
        unknownGuard.toolOutcomeUnknown = true;
        assertNull(AgentOrchestrator.falseClaimNotice(unknownGuard, falseClaim, n -> false, n -> false),
                "outcomeUnknown tool must suppress falseClaimNotice");
    }

    /**
     * dev-board#2279: read-only tools and NO_CHANGE_TOOLS timing out still wrote nothing, so if the AI
     * falsely claims "已新增日程事项。", it MUST still receive the false-claim nudge on the native tool-call path (line 3340),
     * while write-tool timeouts remain exempt.
     */
    @Test
    void readOnlyAndNoChangeToolTimeoutStillTriggersFalseClaimNudgeOnNativePath() {
        String userPrompt = "帮我加一个日程：明天下午三点开会";
        String falseClaim = "已新增日程事项。";

        var editorReadTimeout = runToolThenClaim("native-read-editor-timeout", "doc_get_document_text", true, false,
                EditorBridgeService.TIMEOUT_RESULT_JSON, userPrompt, falseClaim);
        assertTrue(editorReadTimeout.nudged, "read-only tool editor timeout must still trigger false-claim nudge");
        assertEquals(3, editorReadTimeout.modelCalls);

        var officeReadTimeout = runToolThenClaim("native-read-office-timeout", "doc_get_document_text", true, false,
                OfficeBridgeService.timeoutResultJson(30), userPrompt, falseClaim);
        assertTrue(officeReadTimeout.nudged, "read-only tool Office timeout must still trigger false-claim nudge");
        assertEquals(3, officeReadTimeout.modelCalls);

        var noChangeTimeout = runToolThenClaim("native-nochange-timeout", "doc_open_file", false, false,
                EditorBridgeService.TIMEOUT_RESULT_JSON, userPrompt, falseClaim);
        assertTrue(noChangeTimeout.nudged, "NO_CHANGE_TOOLS timeout must still trigger false-claim nudge");
        assertEquals(3, noChangeTimeout.modelCalls);

        var writeTimeout = runToolThenClaim("native-write-timeout", "office_replace_text", false, false,
                OfficeBridgeService.timeoutResultJson(30), userPrompt, falseClaim);
        assertFalse(writeTimeout.nudged, "write tool outcomeUnknown timeout must keep skipping false-claim nudge");
        assertEquals(2, writeTimeout.modelCalls);
    }

    /**
     * dev-board#2279: same boundary on the XML text-tool-call path (line 5977): read-only tools and
     * NO_CHANGE_TOOLS timing out must still trigger the false-claim nudge, while write-tool timeouts skip it.
     */
    @Test
    void readOnlyAndNoChangeToolTimeoutStillTriggersFalseClaimNudgeOnXmlTextPath() {
        String userPrompt = "帮我加一个日程：明天下午三点开会";
        String falseClaim = "已新增日程事项。";

        var editorReadTimeout = runToolThenClaim("xml-read-editor-timeout", "doc_get_document_text", true, true,
                EditorBridgeService.TIMEOUT_RESULT_JSON, userPrompt, falseClaim);
        assertTrue(editorReadTimeout.nudged, "XML path read-only editor timeout must still trigger false-claim nudge");
        assertEquals(3, editorReadTimeout.modelCalls);

        var officeReadTimeout = runToolThenClaim("xml-read-office-timeout", "doc_get_document_text", true, true,
                OfficeBridgeService.timeoutResultJson(30), userPrompt, falseClaim);
        assertTrue(officeReadTimeout.nudged, "XML path read-only Office timeout must still trigger false-claim nudge");
        assertEquals(3, officeReadTimeout.modelCalls);

        var noChangeTimeout = runToolThenClaim("xml-nochange-timeout", "doc_open_file", false, true,
                EditorBridgeService.TIMEOUT_RESULT_JSON, userPrompt, falseClaim);
        assertTrue(noChangeTimeout.nudged, "XML path NO_CHANGE_TOOLS timeout must still trigger false-claim nudge");
        assertEquals(3, noChangeTimeout.modelCalls);

        var writeTimeout = runToolThenClaim("xml-write-timeout", "office_replace_text", false, true,
                OfficeBridgeService.timeoutResultJson(30), userPrompt, falseClaim);
        assertFalse(writeTimeout.nudged, "XML path write tool outcomeUnknown timeout must keep skipping false-claim nudge");
        assertEquals(2, writeTimeout.modelCalls);
    }

    private record ProbeRun(int modelCalls, boolean nudged, String nudgeText) {}

    private ProbeRun runToolThenClaim(String label, String tool, String toolOutput, String userMsg, String claim) {
        return runToolThenClaim(label, tool, false, false, toolOutput, userMsg, claim);
    }

    private ProbeRun runToolThenClaim(String label, String tool, boolean readOnly, boolean xmlPath,
                                      String toolOutput, String userMsg, String claim) {
        ChatModelFactory chatModelFactory = mock(ChatModelFactory.class);
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of(
                ToolSpecification.builder().name(tool).description(readOnly ? "read" : "write").build()));
        when(toolRegistry.resolve(anyString())).thenReturn(Optional.empty());
        when(toolRegistry.hasTool(anyString())).thenReturn(true);
        when(toolRegistry.isReadOnlyTool(tool)).thenReturn(readOnly);
        when(toolRegistry.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(toolOutput, null, true));

        AtomicInteger calls = new AtomicInteger();
        List<ChatMessage> lastMessages = new ArrayList<>();
        AiMessage firstTurn = xmlPath
                ? AiMessage.from("<process name=\"call\"><tool_code>" + tool + "(x=1)</tool_code></process>")
                : AiMessage.from(List.of(ToolExecutionRequest.builder().id("c-" + label).name(tool).arguments("{\"x\":1}").build()));
        List<AiMessage> script = List.of(
                firstTurn,
                AiMessage.from(claim),
                AiMessage.from("<final>这一步没有做成。</final>"));
        StreamingChatLanguageModel fakeModel = new StreamingChatLanguageModel() {
            @Override
            public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                lastMessages.clear();
                lastMessages.addAll(messages);
                AiMessage msg = script.get(Math.min(calls.getAndIncrement(), script.size() - 1));
                if (msg.text() != null && !msg.text().isEmpty()) handler.onNext(msg.text());
                handler.onComplete(Response.from(msg));
            }
            @Override
            public void generate(List<ChatMessage> messages, List<ToolSpecification> tools, StreamingResponseHandler<AiMessage> handler) {
                generate(messages, handler);
            }
        };
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(fakeModel);

        AgentOrchestrator orchestrator = newOrchestrator(chatModelFactory, toolRegistry, xmlPath);
        AiAgentController.AgentChatRequest req = new AiAgentController.AgentChatRequest();
        req.setProjectId(1L);
        req.setConversationId("conv-outcome-" + label);
        req.setMessage(userMsg);
        req.setModel(MODEL);
        orchestrator.handleUserMessage(req, 7L);

        String lastMsgText = lastMessages.isEmpty() ? "" : lastMessages.get(lastMessages.size() - 1).toString();
        boolean nudged = lastMsgText.contains("[系统提醒]") || lastMsgText.contains("[System reminder]");
        return new ProbeRun(calls.get(), nudged, lastMsgText);
    }

    private static AgentOrchestrator newOrchestrator(ChatModelFactory chatModelFactory, ToolRegistry toolRegistry) {
        return newOrchestrator(chatModelFactory, toolRegistry, false);
    }

    private static AgentOrchestrator newOrchestrator(ChatModelFactory chatModelFactory, ToolRegistry toolRegistry, boolean realXmlParser) {
        ProjectAiMessageService messageService = mock(ProjectAiMessageService.class);
        when(messageService.listByConversationId(any()))
                .thenReturn(List.of(mock(ProjectAiMessage.class), mock(ProjectAiMessage.class)));
        when(messageService.countByConversationId(any())).thenReturn(2L);
        when(messageService.upsertAssistantMessage(any(), any(), any(), any(), any())).thenReturn(1L);

        ContextAssemblerService assembler = mock(ContextAssemblerService.class);
        when(assembler.assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> new ArrayList<ChatMessage>(List.of(SystemMessage.from("system"), UserMessage.from("u"))));

        SkillRouter skillRouter = mock(SkillRouter.class);
        when(skillRouter.visibleTools(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(skillRouter.activeSkill(any())).thenReturn(Optional.empty());

        XmlToolCallParser parser;
        if (realXmlParser) {
            parser = new XmlToolCallParser(toolRegistry);
        } else {
            parser = mock(XmlToolCallParser.class);
            when(parser.containsToolCall(any())).thenReturn(false);
        }

        AiContextProperties contextProperties = new AiContextProperties();
        return new AgentOrchestrator(
                chatModelFactory, messageService, mock(SseEmitterService.class), mock(TokenUsageService.class), assembler,
                toolRegistry, skillRouter, parser, mock(MemoryPipelineService.class),
                mock(ProjectFileService.class), mock(EditorBridgeService.class),
                mock(ConversationFileChangeService.class), mock(TodoListService.class),
                mock(DocumentCheckpointService.class),
                new AgentRunStateService(
                        mock(com.checkba.repository.AgentRunRecordRepository.class),
                        mock(com.checkba.service.telemetry.TelemetryTurnTracker.class)),
                mock(com.checkba.version.WorkSessionService.class), new AiFailoverProperties(),
                new RunLoopCompactor(contextProperties, new ContextCompressor(null, null, contextProperties)),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class),
                new com.checkba.service.ai.OfficePassStateStore());
    }
}
