// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.eval;

import com.checkba.plugin.api.evidence.EvidenceProvider;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.QichachaService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import com.checkba.service.ai.ClientCapabilityService;
import com.checkba.service.ai.PlatformAiUserScope;
import com.checkba.service.ai.PluginService;
import com.checkba.service.ai.ToolRegistry;
import com.checkba.service.ai.evidence.EvidenceItem;
import com.checkba.service.ai.evidence.EvidenceQuery;
import com.checkba.service.ai.evidence.EvidenceRetriever;
import com.checkba.service.ai.evidence.EvidenceRetrieverRegistry;
import com.checkba.service.ai.evidence.McpEvidenceRetriever;
import com.checkba.service.ai.evidence.MemoryEvidenceRetriever;
import com.checkba.service.ai.evidence.PluginSpiEvidenceRetriever;
import com.checkba.service.ai.mcp.McpClientService;
import com.checkba.service.ai.mcp.PluginMcpHttpClient;
import com.checkba.service.ai.mcp.UserMcpConnectionService;
import com.checkba.service.ai.mcp.UserMcpStdioClient;
import com.checkba.service.ai.tools.EnterpriseDataTools;
import com.checkba.service.ai.tools.EvidenceTools;
import com.checkba.service.ai.tools.LegalTools;
import com.checkba.service.ai.tools.ToolContext;
import com.checkba.service.legal.PkulawChannel;
import com.checkba.service.platform.ExternalProviderResolver;
import com.checkba.service.platform.PlatformGatewayClient;
import com.checkba.service.plugin.PluginCredentialStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 名单里的工具往下一层还会去别处取东西（dev-board#1918 复核 B1 / N3）：远程一轮进不了插件来源和配置的 MCP 来源，
 * 不在电脑上启动本机程序；被拒的结果不引着模型重试。每条都带电脑上的同样一轮作对照。
 */
class RemoteTurnOutsideSourcesTest {

    private static final long USER = 8L;
    @TempDir Path dir;

    private static ToolContext ctx(boolean remote) {
        return new ToolContext(7L, "conv", USER, "m").withRemoteReadOnly(remote);
    }

    private static ToolRegistry registry(Object... tools) {
        List<com.checkba.service.ai.tools.AgentToolComponent> beans = new ArrayList<>();
        for (Object t : tools) beans.add((com.checkba.service.ai.tools.AgentToolComponent) t);
        ToolRegistry r = new ToolRegistry(beans, new PluginService(), new ClientCapabilityService());
        r.init();
        return r;
    }

    private static EvidenceItem memoryItem() {
        return new EvidenceItem("mem-1", "memory://1", "0123456789abcdef", java.time.LocalDateTime.now(), null, "memory#1",
                "本机记忆里的依据", "text/plain", "project", List.of(), null, null, null);
    }

    @Test
    void evidenceComesOnlyFromOurOwnSourcesWhileRemote() {
        AtomicInteger pluginCalls = new AtomicInteger();
        AtomicInteger unknownCalls = new AtomicInteger();
        EvidenceProvider provider = new EvidenceProvider() {
            @Override public String sourceId() { return "demo.src"; }
            @Override public List<com.checkba.plugin.api.evidence.EvidenceItem> retrieve(com.checkba.plugin.api.evidence.EvidenceQuery q) {
                pluginCalls.incrementAndGet();
                return List.of(new com.checkba.plugin.api.evidence.EvidenceItem("plugin-1", "https://example.com/doc", "hash-1", null, null,
                        "para#3", "插件给的依据", "text/plain", "project", List.of("step1"), null, null, null));
            }
        };
        McpClientService mcp = mock(McpClientService.class);
        when(mcp.callTool(anyString(), anyString(), any())).thenReturn(
                "{\"items\":[{\"evidence_id\":\"mcp-1\",\"source_uri\":\"https://law.example/1\",\"content_hash\":\"abc123\",\"locator\":\"p1\",\"excerpt\":\"MCP 给的依据\"}]}");
        MemoryEvidenceRetriever memory = mock(MemoryEvidenceRetriever.class, CALLS_REAL_METHODS);
        doReturn(List.of(memoryItem())).when(memory).retrieve(any());
        EvidenceRetriever addedTomorrow = new EvidenceRetriever() {
            @Override public String sourceId() { return "tomorrow"; }
            @Override public List<EvidenceItem> retrieve(EvidenceQuery query) { unknownCalls.incrementAndGet(); return List.of(); }
        };
        EvidenceRetrieverRegistry sources = mock(EvidenceRetrieverRegistry.class);
        when(sources.all()).thenReturn(List.of(memory, new McpEvidenceRetriever("caselaw", "law-server", "retrieve_evidence", mcp),
                new PluginSpiEvidenceRetriever("demo.src", provider, () -> true), addedTomorrow));
        ToolRegistry registry = registry(new EvidenceTools(sources, null));

        String remote = registry.execute("retrieve_evidence", "{\"query\":\"违约金\"}", ctx(true)).output();
        assertEquals(0, pluginCalls.get(), "no plugin code runs in a remote turn");
        verifyNoInteractions(mcp);
        assertEquals(0, unknownCalls.get(), "a source nobody has classified is skipped");
        assertTrue(remote.contains("本机记忆里的依据"), remote);
        assertTrue(remote.contains("另有 3 个来源要在电脑上才能查"), remote);

        String desktop = registry.execute("retrieve_evidence", "{\"query\":\"违约金\"}", ctx(false)).output();
        assertEquals(1, pluginCalls.get());
        verify(mcp).callTool(eq("law-server"), eq("retrieve_evidence"), any());
        assertEquals(1, unknownCalls.get());
        assertTrue(desktop.contains("插件给的依据") && desktop.contains("MCP 给的依据") && desktop.contains("本机记忆里的依据"), desktop);
        assertFalse(desktop.contains("要在电脑上才能查"), desktop);
    }

    // ---- 法宝、企查查走用户自配连接 ----

    private static final List<Map<String, Object>> VENDOR_TOOLS = java.util.stream.Stream
            .of("search_article", "get_company_registration_info", "get_trademark_info")
            .map(n -> Map.<String, Object>of("name", n, "inputSchema", Map.of("type", "object"))).toList();
    private static final Map<String, Object> ANSWER = Map.of("content", List.of(Map.of("type", "text", "text", "查到的内容")));

    private final UserMcpStdioClient stdio = mock(UserMcpStdioClient.class);
    private final PluginMcpHttpClient http = mock(PluginMcpHttpClient.class);

    /** 三个工具，各自接在用户自配的法宝 / 企查查连接上。 */
    private ToolRegistry vendorTools(String connection) throws Exception {
        Map<String, String> store = new HashMap<>();
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), nullable(String.class))).thenAnswer(i -> store.getOrDefault(i.getArgument(0), i.getArgument(1)));
        doAnswer(i -> { store.put(i.getArgument(0), i.getArgument(1)); return null; }).when(settings).set(anyString(), anyString());
        AccountService account = mock(AccountService.class);
        when(account.accountFingerprintOrNull()).thenReturn("account-A");
        ProjectMemberService members = mock(ProjectMemberService.class);
        when(http.listTools(anyString(), anyString(), any())).thenReturn(VENDOR_TOOLS);
        when(http.call(anyString(), anyString(), anyString(), anyMap(), anyMap(), any())).thenReturn(ANSWER);
        when(stdio.available()).thenReturn(true);
        when(stdio.listTools(any(), any())).thenReturn(VENDOR_TOOLS);
        when(stdio.call(any(), anyString(), anyMap(), anyMap(), any())).thenReturn(ANSWER);
        UserMcpConnectionService own = new UserMcpConnectionService(settings,
                new PluginCredentialStore(settings, dir.resolve("key").toString()), account, members, http);
        ReflectionTestUtils.setField(own, "stdio", stdio);
        String scope = (String) own.snapshot(USER).get("scopeToken");
        for (String preset : List.of("pkulaw", "qichacha")) {
            var saved = own.save(USER, preset, new ObjectMapper().readValue(connection, UserMcpConnectionService.Update.class), scope);
            own.test(USER, preset, scope, true, (Long) saved.get("revision"));
            own.enable(USER, preset, true, scope);
        }
        PkulawChannel channel = new PkulawChannel(mock(McpClientService.class), mock(ExternalProviderResolver.class), mock(PlatformGatewayClient.class));
        ReflectionTestUtils.setField(channel, "userMcp", own);
        QichachaService qichacha = new QichachaService();
        ReflectionTestUtils.setField(qichacha, "userMcp", own);
        return registry(new LegalTools(null, channel, null), new EnterpriseDataTools(qichacha, null));
    }

    private static final Map<String, String> VENDOR_CALLS = Map.of(
            "law_search", "{\"query\":\"违约金\"}",
            "qichacha_query", "{\"companyName\":\"示例公司\"}",
            "qichacha_ipr", "{\"companyName\":\"示例公司\",\"kind\":\"trademark\"}",
            "qichacha_equity_penetration", "{\"targetCompany\":\"示例公司\",\"holderName\":\"张三\"}");

    private static ToolRegistry.ToolResult call(ToolRegistry registry, String tool, boolean remote) {
        return PlatformAiUserScope.call(USER, () -> registry.execute(tool, VENDOR_CALLS.get(tool), ctx(remote)));
    }

    @Test
    void aLocalProgramIsNeverStartedForARemoteTurn() throws Exception {
        ToolRegistry registry = vendorTools("{\"transport\":\"stdio\",\"command\":\"python3\",\"args\":[\"server.py\"]}");
        for (String tool : VENDOR_CALLS.keySet()) {
            var refused = call(registry, tool, true);
            assertFalse(refused.success(), tool);
            assertTrue(refused.output().contains("这一步要在电脑上做") && refused.output().contains("不要重试"), tool + ": " + refused.output());
        }
        verify(stdio, never()).call(any(), anyString(), anyMap(), anyMap(), any());
        for (String tool : VENDOR_CALLS.keySet()) call(registry, tool, false);
        verify(stdio, times(VENDOR_CALLS.size())).call(any(), anyString(), anyMap(), anyMap(), any());
    }

    /** 走 HTTP 的自配连接照旧可用。 */
    @Test
    void anHttpConnectionStillAnswersARemoteTurn() throws Exception {
        ToolRegistry registry = vendorTools("{\"url\":\"https://example.com/mcp\",\"token\":\"synthetic-token\"}");
        for (String tool : List.of("law_search", "qichacha_query", "qichacha_ipr")) {
            assertTrue(call(registry, tool, true).output().contains("查到的内容"), tool);
        }
        verify(stdio, never()).call(any(), anyString(), anyMap(), anyMap(), any());
    }

    // ---- 被拒的结果不可重试 ----

    @Test
    void aRefusedStepIsNotOfferedForAnotherTry() {
        EvalCase c = new EvalCase();
        c.id = "remote-no-retry";
        c.title = c.id;
        c.remoteReadOnly = true;
        c.clientCapability = "lowa";
        c.userInput = "整理一下合同";
        for (String text : List.of(write("a"), write("b"), write("c"), write("d"), "<final>ok</final>")) {
            EvalCase.Turn turn = new EvalCase.Turn();
            turn.text = text;
            c.turns.add(turn);
        }
        EvalHarness.RunResult r = EvalHarness.run(c);
        String prompts = String.join("\n", r.promptTexts());
        assertTrue(r.dispatches().isEmpty());
        assertTrue(prompts.contains("这一步要在电脑上做"), prompts);
        assertTrue(prompts.contains("不要重试，也不要换参数或换别的工具再试"), prompts);
        assertFalse(prompts.contains("参数错了就改正参数重试同一步"), prompts);
    }

    private static String write(String name) {
        return "<process name=\"w\"><tool_code>write_file(fileName=\"" + name + ".md\", content=\"x\")</tool_code></process>";
    }
}
