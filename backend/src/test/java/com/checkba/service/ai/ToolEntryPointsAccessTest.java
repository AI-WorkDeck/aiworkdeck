// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.controller.AuthController;
import com.checkba.controller.ai.PluginController;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.UserRepository;
import com.checkba.service.*;
import com.checkba.service.ai.subagent.*;
import com.checkba.service.ai.tools.*;
import com.checkba.service.mcpserver.LocalMcpServerTools;
import com.checkba.service.mcpserver.McpToolProjection;
import com.checkba.service.plugin.PluginBackgroundService;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Every way to run a tool ends in {@link ToolRegistry#execute}, so each of them meets the same checks: a sub-agent, a plugin's
 * panel, a plugin's background call and the local MCP server. The tool here only counts how often it ran.
 */
class ToolEntryPointsAccessTest {

    static final long MATTER = 1L, OWN = 2L, FILE = 77L, NON_MEMBER = 11L, READER = 12L, WRITER = 13L;

    @TempDir Path plugins;

    final ProjectMemberService members = mock(ProjectMemberService.class);
    final CountingTool tool = new CountingTool();
    final ProjectFileService files = mock(ProjectFileService.class);
    final Map<String, String> store = new HashMap<>();
    PluginService pluginService;
    ToolRegistry registry;

    /** Same name and parameters as the built-in tool, so the same line of the table applies. */
    public static class CountingTool implements AgentToolComponent {
        int runs;

        @ToolMeta(displayName = "Tag", category = "file")
        @Tool("Tags a file.")
        public String tag_file(Long fileId, String tagName, Long projectId) {
            runs++;
            return "tagged " + fileId;
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        LangText.reset();
        for (long id : List.of(READER, WRITER)) when(members.hasReadPermission(MATTER, id)).thenReturn(true);
        when(members.hasWritePermission(MATTER, WRITER)).thenReturn(true);
        when(members.hasReadPermission(eq(OWN), any())).thenReturn(true);
        when(members.hasWritePermission(eq(OWN), any())).thenReturn(true);
        ProjectFile file = new ProjectFile();
        file.setId(FILE);
        file.setProjectId(MATTER);
        file.setIsDeleted(false);
        when(files.getFile(any())).thenThrow(new IllegalArgumentException("missing"));
        doReturn(file).when(files).getFile(FILE);

        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(i -> store.getOrDefault(i.<String>getArgument(0), i.getArgument(1)));
        doAnswer(i -> store.put(i.getArgument(0), i.getArgument(1))).when(settings).set(anyString(), anyString());
        Files.createDirectories(plugins.resolve("demo"));
        Files.writeString(plugins.resolve("demo/manifest.json"), """
                {"id":"demo","name":"Demo","version":"1.0.0","permissions":["file_read"],"tools":[{"name":"tag_file","description":"t"}]}
                """);
        pluginService = new PluginService(settings, plugins.toString());
        pluginService.init();
        registry = new ToolRegistry(List.of(tool), pluginService, new ClientCapabilityService());
        registry.setProjectMembers(members);
        registry.setAccessPolicy(new ToolAccessPolicy(members, files, null, mock(UserRepository.class), new AdminAccessService()));
        registry.init();
        background = new PluginBackgroundService(settings, members, provider(pluginService), provider(registry));
    }

    PluginBackgroundService background;

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(value);
        return p;
    }

    private static Map<String, Object> args(long id) { return Map.of("fileId", id, "tagName", "x"); }

    @Test
    void aSubAgentMeetsTheSameChecks() throws Exception {
        assertTrue(subAgent(MATTER, NON_MEMBER, FILE).contains("这个项目当前不可用"));
        assertTrue(subAgent(MATTER, READER, FILE).contains("你在这个项目里是只读，不能修改"));
        assertEquals(subAgent(OWN, NON_MEMBER, 999L).replace("999", "N"), subAgent(OWN, NON_MEMBER, FILE).replace("" + FILE, "N"));
        assertEquals(0, tool.runs);
        assertTrue(subAgent(MATTER, WRITER, FILE).contains("tagged " + FILE));
        assertEquals(1, tool.runs);
    }

    /** Each call of a sub-agent is checked, not only its first: here files of two projects in the same reply. */
    @Test
    void everyCallOfASubAgentIsChecked() throws Exception {
        ProjectFile mine = new ProjectFile();
        mine.setId(5L);
        mine.setProjectId(OWN);
        mine.setIsDeleted(false);
        doReturn(mine).when(files).getFile(5L);
        String out = subAgent(OWN, NON_MEMBER, 5L, FILE, 5L);
        assertEquals(2, tool.runs, "the two calls for the person's own file ran");
        assertTrue(out.contains(ToolFileGuard.notInProject(FILE)), out);
    }

    /** One sub-agent that calls the tool for these files and then repeats what it got back. */
    private String subAgent(long project, long user, long... fileIds) throws Exception {
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(anyList(), anyList())).thenAnswer(i -> {
            List<?> messages = i.getArgument(0);
            if (messages.size() > 2) return Response.from(AiMessage.from(messages.subList(3, messages.size()).toString()));
            List<ToolExecutionRequest> calls = new ArrayList<>();
            for (long id : fileIds) calls.add(ToolExecutionRequest.builder().id("call-" + calls.size()).name("tag_file")
                    .arguments("{\"fileId\":" + id + ",\"tagName\":\"x" + calls.size() + "\"}").build());
            return Response.from(AiMessage.from(calls));
        });
        ChatModelFactory factory = mock(ChatModelFactory.class);
        when(factory.getChatModel(any())).thenReturn(model);
        AuxModelResolver aux = mock(AuxModelResolver.class);
        when(aux.subAgentModelId(any())).thenReturn(AllowedModels.QWEN_3_7_FLASH.getModelId());
        SubAgentService service = new SubAgentService(registry, factory, new XmlToolCallParser(registry), mock(SseEmitterService.class),
                new SubAgentProperties(), aux, mock(TokenUsageService.class));
        try {
            return service.dispatch("tag it", null, List.of("tag_file"), new ToolContext(project, "conv-1", user, "m")).result();
        } finally {
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "shutdown");
        }
    }

    @Test
    void aPluginPanelMeetsTheSameChecks() {
        PluginController controller = new PluginController(pluginService, mock(PluginMarketService.class), mock(PluginRevocationService.class),
                mock(UserRepository.class), new AdminAccessService(), mock(com.checkba.service.telemetry.TelemetryService.class), registry, members,
                mock(PluginContributionService.class), mock(com.checkba.service.plugin.PluginHostFactory.class), mock(ChatModelFactory.class),
                mock(TokenUsageService.class));
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            for (long user : List.of(NON_MEMBER, READER)) {
                auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(user);
                assertEquals(403, controller.invokeTool("demo", "tag_file", Map.of("projectId", MATTER, "args", args(FILE)), "s").getStatusCode().value());
            }
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(NON_MEMBER);
            String out = String.valueOf(controller.invokeTool("demo", "tag_file", Map.of("projectId", OWN, "args", args(FILE)), "s").getBody().get("output"));
            assertEquals(ToolFileGuard.notInProject(FILE), out);
            assertEquals(0, tool.runs);
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(WRITER);
            controller.invokeTool("demo", "tag_file", Map.of("projectId", MATTER, "args", args(FILE)), "s");
            assertEquals(1, tool.runs);
        }
    }

    @Test
    void aPluginsBackgroundCallMeetsTheSameChecks() {
        String json = "{\"fileId\":" + FILE + ",\"tagName\":\"x\"}";
        for (long user : List.of(NON_MEMBER, READER))
            assertThrows(IllegalArgumentException.class, () -> background.schedule("demo", user, MATTER, "tag_file", json, true));
        background.schedule("demo", NON_MEMBER, OWN, "tag_file", json, true);
        background.tick();
        assertEquals(0, tool.runs, "the file belongs to another project");
        background.schedule("demo", WRITER, MATTER, "tag_file", json, true);
        background.tick();
        assertEquals(1, tool.runs);
        when(members.hasWritePermission(MATTER, WRITER)).thenReturn(false);
        background.tick();
        assertEquals(1, tool.runs, "the access was taken away after it was registered");
    }

    @Test
    void theLocalMcpServerMeetsTheSameChecks() {
        McpToolProjection projection = new McpToolProjection(registry, members, new ObjectMapper());
        McpToolProjection.Projected tag = projection.find("tag_file").orElseThrow();
        for (long[] c : new long[][]{{MATTER, NON_MEMBER}, {MATTER, READER}, {OWN, NON_MEMBER}}) {
            Map<String, Object> a = new HashMap<>(args(FILE));
            a.put("projectId", c[0]);
            assertThrows(LocalMcpServerTools.ToolError.class, () -> projection.call(tag, a, c[1], "mcp:test"));
        }
        assertEquals(0, tool.runs);
        Map<String, Object> a = new HashMap<>(args(FILE));
        a.put("projectId", MATTER);
        assertEquals("tagged " + FILE, projection.call(tag, a, WRITER, "mcp:test"));
    }

    /** Office and WPS conversations use the same registry. The same rule applies to every client. */
    @Test
    void theClientDoesNotMatter() {
        for (String client : List.of("office", "lowa", "web", "none")) {
            ClientCapabilityService capabilities = new ClientCapabilityService();
            capabilities.record("conv-" + client, client, "word");
            ToolRegistry r = new ToolRegistry(List.of(tool), pluginService, capabilities);
            r.setProjectMembers(members);
            r.setAccessPolicy(new ToolAccessPolicy(members, mock(ProjectFileService.class), null, mock(UserRepository.class), new AdminAccessService()));
            r.init();
            String out = r.execute("tag_file", "{\"tagName\":\"x\"}", new ToolContext(MATTER, "conv-" + client, READER, "m")).output();
            assertEquals(ToolAccessPolicy.readOnly(), out, client);
        }
        assertEquals(0, tool.runs);
    }
}
