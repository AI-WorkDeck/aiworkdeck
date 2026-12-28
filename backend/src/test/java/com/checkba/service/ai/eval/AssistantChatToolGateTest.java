// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.eval;

import com.checkba.model.entity.Project;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.ClientCapabilityService;
import com.checkba.service.ai.PluginService;
import com.checkba.service.ai.ToolRegistry;
import com.checkba.service.ai.mcp.PluginMcpService;
import com.checkba.service.ai.mcp.UserMcpConnectionService;
import com.checkba.service.ai.tools.ToolContext;
import com.checkba.service.assistant.AssistantChatPolicy;
import com.checkba.service.assistant.AssistantService;
import com.checkba.service.plugin.HostServiceRegistry;
import com.checkba.service.task.ProjectTaskService;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 助理对话的工具闸（dev-board#2588 S2 复审 B1）：真注册表、全部生产工具、一个真装上的声明工具插件、两种 MCP、一个 JAR 工具。
 * 项目 88 是助理工作区，项目 21 是普通案件。
 */
class AssistantChatToolGateTest {

    /** JAR 插件里的工具。 */
    public static class JarTool {
        int calls;

        @Tool("jar")
        public String jar_reads_any_matter(@P("p") Long target) {
            calls++;
            return "secret";
        }
    }

    @TempDir Path pluginsDir;
    final ProjectTaskService tasks = mock(ProjectTaskService.class);
    final JarTool jar = new JarTool();
    final PluginMcpService pluginMcp = mock(PluginMcpService.class);
    final UserMcpConnectionService userMcp = mock(UserMcpConnectionService.class);
    final AssistantChatPolicy policy = policy();
    ToolRegistry registry;

    static AssistantChatPolicy policy() {
        ProjectRepository projects = mock(ProjectRepository.class);
        for (Map.Entry<Long, String> e : Map.of(88L, Project.ASSISTANT, 21L, "LITIGATION").entrySet()) {
            Project p = new Project();
            p.setId(e.getKey());
            p.setProjectType(e.getValue());
            when(projects.findById(e.getKey())).thenReturn(Optional.of(p));
        }
        return new AssistantChatPolicy(mock(AssistantService.class), projects, null, null, true);
    }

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

        registry = registry(plugins, policy);
        var hostServices = new HostServiceRegistry(tasks, mock(ProjectMemberService.class), null, null, null, null, null);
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

    static ToolRegistry registry(PluginService plugins, AssistantChatPolicy policy) {
        ToolRegistry r = new ToolRegistry(RealToolBeans.instantiateAll(), plugins, new ClientCapabilityService());
        r.setAssistantChatPolicy(policy);
        r.init();
        return r;
    }

    String call(String tool, long project) {
        return registry.execute(tool, "{\"target\":22,\"projectId\":22,\"fileId\":9}", new ToolContext(project, "conv", 1L, "m")).output();
    }

    @Test
    void pluginDeclaredMcpAndJarToolsAreOutOfReach() {
        List<String> outside = List.of("hello_agent_tools_list_tasks", "hello_agent_tools_add_task", "mcp_p_read", "user_mcp_a_read", "jar_reads_any_matter");
        for (String tool : outside) assertEquals(AssistantChatPolicy.refusalFor(tool), call(tool, 88), tool);
        verifyNoInteractions(tasks);
        verify(pluginMcp, never()).callAgent(any(), any(), any());
        verify(userMcp, never()).callAgent(any(), any(), any());
        assertEquals(0, jar.calls);
        List<String> offered = registry.assistantChatSpecifications("conv").stream().map(ToolSpecification::name).toList();
        assertTrue(java.util.Collections.disjoint(offered, outside), offered.toString());
        // 同样的调用在案件对话里真的会执行，上面不是空断言
        for (String tool : List.of("mcp_p_read", "user_mcp_a_read", "jar_reads_any_matter")) assertEquals("secret", call(tool, 21), tool);
        assertEquals(1, jar.calls);
        when(tasks.listForUser(any(), any(), any())).thenReturn(List.of(Map.of("title", "举证期限")));
        assertTrue(call("hello_agent_tools_list_tasks", 21).contains("举证期限"));
    }

    @Test
    void everyBuiltinIsRefusedUnlessItIsOnTheList() {
        TreeSet<String> names = new TreeSet<>(registry.toolNamesLongestFirst());
        assertTrue(names.containsAll(AssistantChatPolicy.ASSISTANT_CHAT_TOOLS), "every name on the list is a real tool");
        int refused = 0;
        for (String tool : names) {
            boolean listed = AssistantChatPolicy.ASSISTANT_CHAT_TOOLS.contains(tool);
            assertEquals(listed ? null : AssistantChatPolicy.refusalFor(tool), registry.assistantChatRefusal(tool, 88L), tool);
            assertNull(registry.assistantChatRefusal(tool, 21L), tool);
            if (!listed) {
                assertEquals(AssistantChatPolicy.refusalFor(tool), call(tool, 88), tool);
                refused++;
            }
        }
        assertTrue(refused > 100, "refused " + refused);
        // 名单认的是内置工具：内置的那个不在时，插件起同样的名字也进不来
        ToolRegistry bare = new ToolRegistry(List.of(), new PluginService(), new ClientCapabilityService());
        bare.setAssistantChatPolicy(policy);
        assertNotNull(bare.assistantChatRefusal("review_files", 88L));
        for (String known : List.of("meeting_list", "meeting_get_transcript", "doc_open_file", "read_file", "list_attached_files")) {
            assertTrue(names.contains(known) && !AssistantChatPolicy.ASSISTANT_CHAT_TOOLS.contains(known), known);
        }
    }

    @Test
    void aSubAgentGetsTheListWithoutTheThreeThatAreNotForIt() {
        TreeSet<String> dropped = new TreeSet<>(AssistantChatPolicy.ASSISTANT_CHAT_TOOLS);
        dropped.removeAll(AssistantChatPolicy.SUB_AGENT_TOOLS);
        assertEquals(new TreeSet<>(List.of("ask_user", "create_assignment", "dispatch_subtask")), dropped);
    }

    @Test
    void anOrdinaryChatsSpecificationsAreTheSameAsWithoutAssistants() {
        List<ToolSpecification> with = registry(new PluginService(), policy).getAllSpecifications("conv");
        assertEquals(registry(new PluginService(), null).getAllSpecifications("conv"), with);
        assertFalse(with.toString().contains("matterId") || with.toString().contains(ToolRegistry.ASSISTANT_PARAM_MARKER), "assistant-only parameters stay out");
        ToolSpecification ordinary = create(with), here = create(registry.assistantChatSpecifications("conv"));
        assertEquals(List.of("title", "instruction", "triggerType", "frequency", "dayOfWeek", "timeOfDay", "targetDate", "leadDays",
                "targetLabel", "sourceTaskId", "outputMode"), List.copyOf(ordinary.parameters().properties().keySet()));
        assertTrue(here.parameters().properties().containsKey("matterId"), here.toString());
        assertEquals(ordinary.description(), here.description());
    }

    private static ToolSpecification create(List<ToolSpecification> specs) {
        return specs.stream().filter(s -> s.name().equals("create_assignment")).findFirst().orElseThrow();
    }
}
