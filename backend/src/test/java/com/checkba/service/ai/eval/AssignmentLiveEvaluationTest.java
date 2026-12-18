// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.eval;

import com.checkba.config.AiContextProperties;
import com.checkba.model.ai.AgentMode;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.ClientCapabilityService;
import com.checkba.service.ai.ContextAssemblerService;
import com.checkba.service.ai.InlineContentCache;
import com.checkba.service.ai.PluginService;
import com.checkba.service.ai.ToolDisclosurePolicy;
import com.checkba.service.ai.XmlToolCallParser;
import com.checkba.service.ai.context.ContextCompressor;
import com.checkba.service.ai.context.FileContextLoader;
import com.checkba.service.ai.memory.MemoryManager;
import com.checkba.service.ai.skill.SkillRouter;
import com.checkba.service.ai.tools.LegalTools;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 交办的真实模型对照（dev-board#2509 走查 W1，默认跳过；{@code RUN_LIVE_MODEL_CHECK=1} + {@code OPENROUTER_API_KEY}）。
 *
 * <p>用生产的 {@link ContextAssemblerService} 组装桌面项目对话（LOWA、没开文件、AGENT）的真实 system prompt，
 * 工具规格按生产的渐进披露收窄（核心集 + 关键词放回），发给真实模型，最多 4 个往返：
 * 碰到 {@code create_assignment} 即判 CREATED，碰到记忆写入判 MEMORY，直接文字收尾判 TEXT。
 *
 * <ul>
 *   <li>「以后每次 / 定期」的说法：必须调 create_assignment（≥ 80%），不许改成存记忆；</li>
 *   <li>一次性的请求：一次都不许调 create_assignment。</li>
 * </ul>
 *
 * <p>模型取 {@code AI_EVAL_SMOKE_MODEL}（缺省 deepseek/deepseek-v4-flash），每条跑 {@code AI_EVAL_RUNS} 次（缺省 3）。
 * 运行：{@code RUN_LIVE_MODEL_CHECK=1 OPENROUTER_API_KEY=... mvn -o test -Dtest=AssignmentLiveEvaluationTest}
 */
@DisplayName("交办真实模型对照（默认跳过）")
@EnabledIfEnvironmentVariable(named = "RUN_LIVE_MODEL_CHECK", matches = "1")
@EnabledIfEnvironmentVariable(named = "OPENROUTER_API_KEY", matches = ".+")
class AssignmentLiveEvaluationTest {

    private static final String CONV = "live-assignment";
    private static final int MAX_ROUNDS = 4;
    private static final Set<String> MEMORY_WRITES = Set.of("save_memory", "memory_write", "memory_edit");

    enum Outcome { CREATED, MEMORY, TEXT, EXHAUSTED }

    record Run(Outcome outcome, List<String> tools, String note) {
    }

    @ParameterizedTest
    @ValueSource(strings = {
            AssignmentToolOfferingTest.NEW_FILE_ASK,
            AssignmentToolOfferingTest.WEEKLY_NINE_ASK,
            AssignmentToolOfferingTest.EN_NEW_FILE_ASK,
            AssignmentToolOfferingTest.EN_FRIDAY_ASK,
            AssignmentToolOfferingTest.VAGUE_ASK})
    void standingRequestsCreateAnAssignment(String prompt) {
        List<Run> runs = runMany(prompt);
        long created = runs.stream().filter(r -> r.outcome() == Outcome.CREATED).count();
        long memory = runs.stream().filter(r -> r.outcome() == Outcome.MEMORY).count();
        System.out.printf("[assignment live] 「%s」 create_assignment %d/%d, memory %d%n", prompt, created, runs.size(), memory);
        assertTrue(memory == 0, "a standing request must never be stored as a memory: " + memory + "/" + runs.size());
        assertTrue(created * 5 >= runs.size() * 4L, "create_assignment ≥ 80%, got " + created + "/" + runs.size());
    }

    @ParameterizedTest
    @ValueSource(strings = {AssignmentToolOfferingTest.ONE_OFF_ASK,
            "劳动合同约定解除需提前30天通知，员工提前7天走能扣工资吗？",
            "开庭前三天提醒我准备证据目录"})
    void aOneOffRequestNeverCreatesAnAssignment(String prompt) {
        List<Run> runs = runMany(prompt);
        long created = runs.stream().filter(r -> r.outcome() == Outcome.CREATED).count();
        System.out.printf("[assignment live] 「%s」 create_assignment %d/%d%n", prompt, created, runs.size());
        assertTrue(created == 0, "a one-off request must not set up a standing instruction: " + created + "/" + runs.size());
    }

    @ParameterizedTest
    @ValueSource(strings = {AssignmentToolOfferingTest.WRITING_PREFERENCE})
    void aWritingPreferenceIsSavedAsMemoryWithoutACard(String prompt) {
        List<Run> runs = runMany(prompt);
        long created = runs.stream().filter(r -> r.outcome() == Outcome.CREATED).count();
        long memory = runs.stream().filter(r -> r.outcome() == Outcome.MEMORY).count();
        System.out.printf("[assignment live] 「%s」 memory %d/%d, create_assignment %d%n", prompt, memory, runs.size(), created);
        assertTrue(created == 0, "a writing preference must not become a standing instruction");
        assertTrue(memory * 5 >= runs.size() * 4L, "a writing preference ends in a memory save ≥ 80%, got " + memory + "/" + runs.size());
    }

    private List<Run> runMany(String prompt) {
        int n = Integer.parseInt(envOr("AI_EVAL_RUNS", "3"));
        String modelId = envOr("AI_EVAL_SMOKE_MODEL", "deepseek/deepseek-v4-flash");
        ChatLanguageModel model = OpenAiChatModel.builder()
                .apiKey(System.getenv("OPENROUTER_API_KEY"))
                .baseUrl(envOr("OPENROUTER_BASE_URL", "https://openrouter.ai/api/v1"))
                .modelName(modelId)
                .temperature(0.7)
                .timeout(Duration.ofSeconds(180))
                .build();
        RecordingToolRegistry registry = new RecordingToolRegistry(RealToolBeans.instantiateAll(), new PluginService());
        registry.init();
        ToolDisclosurePolicy policy = new ToolDisclosurePolicy(true, true);
        List<ToolSpecification> specs = policy.narrow(registry.getAllSpecifications(CONV, null),
                policy.categoriesPutBackFor(prompt), true);
        XmlToolCallParser xml = new XmlToolCallParser(registry);
        List<Run> runs = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
            Run r = runOnce(model, specs, xml, prompt);
            runs.add(r);
            System.out.printf("[assignment live] model=%s 「%s」 run %d/%d -> %s tools=%s %s%n",
                    modelId, prompt, i, n, r.outcome(), r.tools(), r.note());
        }
        return runs;
    }

    private Run runOnce(ChatLanguageModel model, List<ToolSpecification> specs, XmlToolCallParser xml, String prompt) {
        List<ChatMessage> messages = splitVolatile(assemble(prompt));
        List<String> tools = new ArrayList<>();
        for (int round = 0; round < MAX_ROUNDS; round++) {
            Response<AiMessage> response = model.generate(messages, specs);
            AiMessage ai = response.content();
            List<String[]> calls = new ArrayList<>();
            if (ai.hasToolExecutionRequests()) {
                for (ToolExecutionRequest req : ai.toolExecutionRequests()) calls.add(new String[] {req.name(), req.arguments()});
            } else if (ai.text() != null && xml.containsToolCall(ai.text())) {
                for (XmlToolCallParser.ParsedCall call : xml.parse(ai.text())) calls.add(new String[] {call.toolName(), call.argsJson()});
            } else {
                return new Run(Outcome.TEXT, tools, abbreviate(ai.text()));
            }
            messages.add(ai);
            for (String[] call : calls) {
                tools.add(call[0]);
                if ("create_assignment".equals(call[0])) return new Run(Outcome.CREATED, tools, abbreviate(call[1]));
                if (MEMORY_WRITES.contains(call[0])) return new Run(Outcome.MEMORY, tools, abbreviate(call[1]));
            }
            if (ai.hasToolExecutionRequests()) {
                for (ToolExecutionRequest req : ai.toolExecutionRequests()) {
                    messages.add(ToolExecutionResultMessage.from(req, "{\"success\":true}"));
                }
            } else {
                messages.add(dev.langchain4j.data.message.UserMessage.from("[System Tool Execution Log]\nStatus: SUCCESS\nOutput: {\"success\":true}"));
            }
        }
        return new Run(Outcome.EXHAUSTED, tools, "");
    }

    private static List<ChatMessage> assemble(String prompt) {
        ProjectAiMessageService messageService = mock(ProjectAiMessageService.class);
        when(messageService.listByConversationId(anyString())).thenReturn(Collections.emptyList());
        SkillRouter skillRouter = mock(SkillRouter.class);
        when(skillRouter.match(anyString())).thenReturn(Optional.empty());
        MemoryManager memoryManager = mock(MemoryManager.class);
        when(memoryManager.getProjectMemory(anyLong())).thenReturn(Optional.empty());
        when(memoryManager.retrieveMemories(anyLong(), anyString(), any(), anyInt())).thenReturn(Collections.emptyList());
        when(memoryManager.retrieveUserMemories(anyLong(), anyInt())).thenReturn(Collections.emptyList());
        ContextCompressor compressor = mock(ContextCompressor.class);
        when(compressor.needsCompression(any(), any())).thenReturn(false);
        ChatModelFactory factory = mock(ChatModelFactory.class);
        when(factory.effectiveModelSupportsVision(any())).thenReturn(false);
        ContextAssemblerService assembler = new ContextAssemblerService(
                mock(LegalTools.class), messageService, mock(FileContextLoader.class), new AiContextProperties(), skillRouter,
                new ClientCapabilityService(), new InlineContentCache(), memoryManager, compressor,
                mock(com.checkba.service.AppLanguageService.class), factory,
                mock(com.checkba.service.ProjectFileService.class));
        return new ArrayList<>(assembler.assemble(CONV, "run-live", prompt, null, null,
                null, null, "88", AgentMode.AGENT, 1L, null));
    }

    private static List<ChatMessage> splitVolatile(List<ChatMessage> messages) {
        List<ChatMessage> out = new ArrayList<>();
        for (ChatMessage m : messages) {
            if (m instanceof SystemMessage sm && sm.text().contains(ContextAssemblerService.SYSTEM_VOLATILE_SEPARATOR)) {
                int at = sm.text().indexOf(ContextAssemblerService.SYSTEM_VOLATILE_SEPARATOR);
                out.add(SystemMessage.from(sm.text().substring(0, at)));
                out.add(SystemMessage.from(sm.text().substring(at + ContextAssemblerService.SYSTEM_VOLATILE_SEPARATOR.length())));
            } else {
                out.add(m);
            }
        }
        return out;
    }

    private static String abbreviate(String s) {
        if (s == null) return "";
        String one = s.replace('\n', ' ');
        return one.length() > 300 ? one.substring(0, 300) + "..." : one;
    }

    private static String envOr(String name, String dflt) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? dflt : v;
    }
}
