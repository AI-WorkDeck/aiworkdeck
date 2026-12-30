// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.eval;

import com.checkba.controller.ai.AiAgentController;
import com.checkba.service.AppLanguageScope;
import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.ClientCapabilityService;
import com.checkba.service.ai.PluginService;
import com.checkba.service.ai.ToolRegistry;
import com.checkba.service.ai.mcp.PluginMcpService;
import com.checkba.service.ai.mcp.UserMcpConnectionService;
import com.checkba.service.ai.tools.ToolContext;
import com.checkba.service.ai.tools.ToolContextHolder;
import com.checkba.service.mobile.RemoteTurnPolicy;
import com.checkba.service.plugin.HostServiceRegistry;
import com.checkba.service.task.ProjectTaskService;
import dev.langchain4j.agent.tool.ToolSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 远程一轮只读（dev-board#1918）：真注册表、全部生产工具、一个真装上的声明工具插件、两种 MCP、一个 JAR 工具；
 * 编排器这一侧用回放评测的整条循环。
 */
class RemoteToolSurfaceTest {

    static final List<String> PLUGIN_TOOLS = List.of("hello_agent_tools_list_tasks", "hello_agent_tools_add_task",
            "mcp_p_read", "user_mcp_a_read", "jar_reads_any_matter");

    @TempDir Path pluginsDir;
    final ProjectTaskService tasks = mock(ProjectTaskService.class);
    final AssistantChatToolGateTest.JarTool jar = new AssistantChatToolGateTest.JarTool();
    final PluginMcpService pluginMcp = mock(PluginMcpService.class);
    final UserMcpConnectionService userMcp = mock(UserMcpConnectionService.class);
    HostServiceRegistry hostServices;
    ToolRegistry registry;

    @BeforeEach
    void setUp() throws Exception {
        Path dir = pluginsDir.resolve("hello-agent-tools");
        Files.createDirectories(dir.resolve("web"));
        Files.writeString(dir.resolve("web/index.html"), "<html></html>");
        Files.copy(Path.of("..", "examples", "hello-agent-tools", "manifest.json"), dir.resolve("manifest.json"));
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), anyString())).thenAnswer(i -> i.getArgument(1));
        PluginService plugins = new PluginService(settings, pluginsDir.toString());
        plugins.init();
        @SuppressWarnings("unchecked")
        Map<String, Object> jars = (Map<String, Object>) ReflectionTestUtils.getField(plugins, "pluginTools");
        jars.put("jar_reads_any_matter", jar);
        registry = AssistantChatToolGateTest.registry(plugins, AssistantChatToolGateTest.policy());
        hostServices = new HostServiceRegistry(tasks, mock(com.checkba.service.ProjectMemberService.class), null, null, null, null, null);
        var access = mock(com.checkba.service.ProjectFileAccessService.class);
        when(access.hideBlockedNames(any(), any())).thenAnswer(i -> i.getArgument(1));
        hostServices.setFileAccess(access);
        ReflectionTestUtils.invokeMethod(registry, "setHostServiceRegistry", hostServices);
        var pluginBinding = new PluginMcpService.Binding("p", null, null, ToolSpecification.builder().name("mcp_p_read").description("d").build());
        when(pluginMcp.bindings()).thenReturn(List.of(pluginBinding));
        when(pluginMcp.find("mcp_p_read")).thenReturn(pluginBinding);
        when(pluginMcp.callAgent(any(), any(), any())).thenReturn("secret");
        registry.setPluginMcpService(pluginMcp);
        var userBinding = new UserMcpConnectionService.Binding(null, null, ToolSpecification.builder().name("user_mcp_a_read").description("d").build());
        when(userMcp.bindings()).thenReturn(List.of(userBinding));
        when(userMcp.find(any(), any())).thenAnswer(i -> "user_mcp_a_read".equals(i.getArgument(0)) ? userBinding : null);
        when(userMcp.callAgent(any(), any(), any())).thenReturn("secret");
        registry.setUserMcpService(userMcp);
    }

    static ToolContext ctx(boolean remote) {
        return new ToolContext(21L, "conv", 1L, "m").withRemoteReadOnly(remote);
    }

    String call(String tool, boolean remote) {
        return registry.execute(tool, "{\"target\":22,\"projectId\":21,\"fileId\":9}", ctx(remote)).output();
    }

    static String refused() {
        return RemoteTurnPolicy.toolRefusal();
    }

    @Test
    void everyBuiltinIsRefusedUnlessItIsOnTheList() {
        Set<String> names = new TreeSet<>(registry.toolNamesLongestFirst());
        Set<String> unknown = new TreeSet<>(RemoteTurnPolicy.READ_ONLY_TOOLS);
        unknown.removeAll(names);
        assertEquals(Set.of(), unknown, "every name on the list is a real tool");
        int refused = 0;
        for (String tool : names) {
            boolean listed = RemoteTurnPolicy.READ_ONLY_TOOLS.contains(tool);
            assertEquals(listed ? null : refused(), registry.remoteTurnRefusal(tool), tool);
            if (!listed) {
                assertEquals(refused(), call(tool, true), tool);
                refused++;
            }
        }
        assertTrue(refused > 100, "refused " + refused);
        for (String write : List.of("write_file", "write_docx", "run_python", "move_files", "move_to_trash", "create_folder",
                "rename_project_file", "copy_files", "pdf_merge", "generate_documents_batch", "create_assignment", "task_create",
                "save_memory", "browse_url", "docx_inspect_template")) {
            assertTrue(names.contains(write) && registry.remoteTurnRefusal(write) != null, write);
        }
        // 没见过的名字、以及内置的不在时插件顶替同名，都进不来
        assertEquals(refused(), registry.remoteTurnRefusal("a_tool_added_tomorrow"));
        assertNotNull(new ToolRegistry(List.of(), new PluginService(), new ClientCapabilityService()).remoteTurnRefusal("read_file"));
    }

    /** 名单里的每一个都没有声明「会改文件」，也不要确认。 */
    @Test
    void nothingOnTheListDeclaresAFileEffect() {
        for (String tool : RemoteTurnPolicy.READ_ONLY_TOOLS) {
            var meta = registry.resolve(tool).orElseThrow().meta();
            assertTrue(meta == null || meta.fileEffect().isEmpty() || "NONE".equals(meta.fileEffect()), tool + ": " + (meta == null ? "" : meta.fileEffect()));
            assertFalse(registry.requiresConfirmation(tool), tool);
        }
    }

    @Test
    void pluginMcpAndJarToolsAreOutOfReachOnlyWhileRemote() {
        for (String tool : PLUGIN_TOOLS) assertEquals(refused(), call(tool, true), tool);
        verifyNoInteractions(tasks);
        verify(pluginMcp, never()).callAgent(any(), any(), any());
        verify(userMcp, never()).callAgent(any(), any(), any());
        assertEquals(0, jar.calls);
        List<String> offered = registry.remoteTurnSpecifications("conv", false).stream().map(ToolSpecification::name).toList();
        assertTrue(Collections.disjoint(offered, PLUGIN_TOOLS), offered.toString());
        assertTrue(RemoteTurnPolicy.READ_ONLY_TOOLS.containsAll(offered), offered.toString());
        assertTrue(offered.contains("read_file") && offered.contains("search_project_content"), offered.toString());
        // 同一对话、电脑上的一轮：同样的调用真的会执行，上面不是空断言
        for (String tool : List.of("mcp_p_read", "user_mcp_a_read", "jar_reads_any_matter")) assertEquals("secret", call(tool, false), tool);
        when(tasks.listForUser(any(), any(), any())).thenReturn(List.of(Map.of("title", "举证期限")));
        assertTrue(call("hello_agent_tools_list_tasks", false).contains("举证期限"));
    }

    /** 工具里再调工具时没带标记：看外层那次调用，照样拦；插件宿主的第二道也拦。 */
    @Test
    void aNestedCallCannotDropTheMark() {
        ToolContext previous = ToolContextHolder.get();
        ToolContextHolder.set(ctx(true));
        try {
            assertEquals(refused(), call("write_file", false));
            assertEquals(refused(), call("jar_reads_any_matter", false));
            assertEquals(RemoteTurnPolicy.refusal(), assertThrows(IllegalArgumentException.class,
                    () -> hostServices.invoke("calendar", "list", 1L, 21L, Map.of())).getMessage());
        } finally {
            if (previous == null) ToolContextHolder.clear(); else ToolContextHolder.set(previous);
        }
        assertEquals("secret", call("jar_reads_any_matter", false));
    }

    @Test
    void inAnAssistantChatBothListsApply() {
        Set<String> both = new HashSet<>(com.checkba.service.assistant.AssistantChatPolicy.ASSISTANT_CHAT_TOOLS);
        both.retainAll(RemoteTurnPolicy.READ_ONLY_TOOLS);
        List<String> offered = registry.remoteTurnSpecifications("conv", true).stream().map(ToolSpecification::name).toList();
        assertTrue(!offered.isEmpty() && both.containsAll(offered), offered.toString());
    }

    @Test
    void aSubAgentGetsTheListWithoutTheTwoThatAreNotForIt() {
        Set<String> dropped = new TreeSet<>(RemoteTurnPolicy.READ_ONLY_TOOLS);
        dropped.removeAll(RemoteTurnPolicy.SUB_AGENT_TOOLS);
        assertEquals(Set.of("ask_user", "dispatch_subtask"), dropped);
    }

    @Test
    void theRefusalIsWrittenInAllTwentyLanguages() {
        Set<String> said = new HashSet<>();
        Set<String> price = new HashSet<>();
        for (String locale : List.of("zh-CN", "zh-TW", "en-US", "ja-JP", "ko-KR", "th-TH", "ms-MY", "id-ID", "vi-VN", "fr-FR",
                "de-DE", "es-ES", "pt-BR", "it-IT", "ru-RU", "el-GR", "tr-TR", "nl-NL", "hi-IN", "ar-SA")) {
            AppLanguageScope.run(locale, () -> {
                said.add(RemoteTurnPolicy.refusal());
                price.add(RemoteTurnPolicy.priceRefusal());
                assertTrue(RemoteTurnPolicy.isToolRefusal(RemoteTurnPolicy.toolRefusal()) && RemoteTurnPolicy.isToolRefusal(RemoteTurnPolicy.priceRefusal()), locale);
            });
        }
        assertEquals(20, said.size());
        assertEquals(20, price.size());
    }

    @Test
    void theEntryIsOffByDefaultAndMarksTheRequestWhenOn() {
        var request = new AiAgentController.AgentChatRequest();
        request.setClientCapability("lowa");
        request.setActiveContext(new AiAgentController.ContextItem());
        assertThrows(IllegalStateException.class, () -> new RemoteTurnPolicy(false).prepare(request));
        assertFalse(request.isRemoteReadOnly());
        assertEquals("lowa", request.getClientCapability());
        new RemoteTurnPolicy(true).prepare(request);
        assertTrue(request.isRemoteReadOnly());
        assertEquals("none", request.getClientCapability());
        assertNull(request.getActiveContext());
    }

    // ---- 整条循环 ----

    private static EvalCase chat(boolean remote, String... turns) {
        EvalCase c = new EvalCase();
        c.id = "remote-turn";
        c.title = c.id;
        c.remoteReadOnly = remote;
        c.clientCapability = "lowa";
        c.userInput = "看一下合同";
        EvalCase.ActiveDocument open = new EvalCase.ActiveDocument();
        open.id = "9001";
        open.name = "合同.docx";
        open.fileType = "docx";
        c.activeDocument = open;
        for (String text : turns) {
            EvalCase.Turn turn = new EvalCase.Turn();
            turn.text = text;
            c.turns.add(turn);
        }
        return c;
    }

    private static final String WRITE = "<process name=\"w\"><tool_code>write_file(fileName=\"a.md\", content=\"x\")</tool_code></process>";

    @Test
    void aRemoteTurnIsOfferedOnlyTheListAndAForcedWriteIsRefusedInPlainWords() {
        EvalHarness.RunResult r = EvalHarness.run(chat(true, WRITE, "<final>ok</final>"));
        for (List<String> names : r.toolNamesOfferedPerLlmCall()) {
            assertTrue(RemoteTurnPolicy.READ_ONLY_TOOLS.containsAll(names), names.toString());
        }
        assertTrue(r.dispatches().isEmpty(), r.dispatches().toString());
        assertTrue(r.checkpointFileIds().isEmpty());
        assertTrue(r.sseEvents().toString().contains("这一步要在电脑上做"));
        assertTrue(String.join("\n", r.promptTexts()).contains("从手机或网页发来的"));
        String told = String.join("\n", r.promptTexts());
        assertTrue(told.contains("Status: FAILURE"));
        assertFalse(told.contains("fix the call"), "a refusal is final, the model must not be told to try again");

        EvalHarness.RunResult desktop = EvalHarness.run(chat(false, WRITE, "<final>ok</final>"));
        assertEquals(1, desktop.dispatches().size(), "the same call runs in a desktop turn");
        assertTrue(desktop.toolNamesOfferedPerLlmCall().get(0).stream().anyMatch(n -> n.startsWith("doc_")));
        assertFalse(String.join("\n", desktop.promptTexts()).contains("从手机或网页发来的"));
    }

    /** 不经工具的计划落盘只在电脑端发生；AI 回复带 <title> 时两边都不改会话文件夹名（dev-board#2117）。 */
    @Test
    void aPlanAndATitleStayOutOfTheProjectFolder() {
        String plan = "<artifact type=\"task_list\" name=\"办案计划\">\n- [ ] 起草\n</artifact>\n<title>新标题</title>\n<final>ok</final>";
        EvalHarness.RunResult remote = EvalHarness.run(chat(true, plan));
        assertTrue(remote.artifactSaves().isEmpty(), remote.artifactSaves().toString());
        assertTrue(remote.folderRenames().isEmpty(), remote.folderRenames().toString());
        EvalHarness.RunResult desktop = EvalHarness.run(chat(false, plan));
        assertEquals(1, desktop.artifactSaves().size());
        assertTrue(desktop.folderRenames().isEmpty(),
                "AI <title> must not rename conversation folders on desktop either: " + desktop.folderRenames());
    }
}
