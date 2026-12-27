// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.plugin.api.PluginHost;
import com.checkba.plugin.api.ToolCall;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.ai.tools.AgentToolComponent;
import com.checkba.service.ai.tools.ToolContext;
import com.checkba.service.ai.tools.ToolContextHolder;
import com.checkba.service.assistant.AssistantChatPolicy;
import com.checkba.service.plugin.PluginHostFactory;
import dev.langchain4j.agent.tool.Tool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.LongPredicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 一个工具执行途中经注册表再调另一个工具：里层结束还原外层的线程上下文，最外层结束清空。 */
class ToolRegistryNestedCallTest {

    private static final ToolContext OUTER = new ToolContext(5L, "conv-outer", 7L, null);
    private static final ToolContext INNER = new ToolContext(6L, "conv-inner", 8L, null);

    /** 线程上由 doExecute 装填的全部内容。 */
    private record Held(ToolContext call, String projectId, String conversationId, Long userId,
                        LongPredicate readable, ToolCall pluginCall) {
    }

    private static final Held NOTHING = new Held(null, null, null, null, null, null);

    private final LongPredicate outerReadable = id -> id == 5L;
    private final LongPredicate innerReadable = id -> id == 6L;
    private ToolRegistry registry;
    private PluginHost host;
    private Held inInner;
    private Held beforeInner;
    private Held afterInner;
    private ToolRegistry.ToolResult innerResult;

    private Held held() {
        return new Held(ToolContextHolder.get(), ProjectContextHolder.getProjectId(), ProjectContextHolder.getConversationId(),
                ProjectContextHolder.getUserId(), ProjectContextHolder.getReadableProjects(), host.call());
    }

    private String callInner(String tool) {
        beforeInner = held();
        innerResult = registry.execute(tool, "{}", INNER);
        afterInner = held();
        return "outer done";
    }

    class BuiltinTools implements AgentToolComponent {
        @Tool("probe")
        public String inner_ok() {
            inInner = held();
            return "inner done";
        }

        @Tool("probe")
        public String inner_fails() {
            inInner = held();
            throw new IllegalStateException("inner failed");
        }

        @Tool("probe")
        public String outer_ok() {
            return callInner("inner_ok");
        }

        @Tool("probe")
        public String outer_inner_fails() {
            return callInner("inner_fails");
        }

        @Tool("probe")
        public String outer_plugin_inner() {
            return callInner("plugin_inner");
        }
    }

    public class PluginTools {
        @Tool("probe")
        public String plugin_inner() {
            inInner = held();
            return "plugin inner done";
        }

        @Tool("probe")
        public String plugin_outer() {
            return callInner("plugin_inner");
        }
    }

    @BeforeEach
    void setUp() {
        PluginTools plugin = new PluginTools();
        PluginService plugins = mock(PluginService.class);
        when(plugins.getPluginTools()).thenReturn(Map.of("plugin_inner", plugin, "plugin_outer", plugin));
        when(plugins.isPluginToolApproved(any())).thenReturn(true);
        PluginHostFactory hosts = new PluginHostFactory(null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null);
        host = hosts.forPlugin("p");
        AssistantChatPolicy policy = mock(AssistantChatPolicy.class);
        when(policy.readableProjects(anyLong(), anyLong()))
                .thenAnswer(call -> call.getArgument(0, Long.class) == 5L ? outerReadable : innerReadable);
        registry = new ToolRegistry(List.of(new BuiltinTools()), plugins, new ClientCapabilityService());
        registry.setPluginHostFactory(hosts);
        registry.setAssistantChatPolicy(policy);
        registry.init();
    }

    @AfterEach
    void tearDown() {
        ToolContextHolder.clear();
        ProjectContextHolder.clear();
    }

    private void assertOuterKept() {
        assertSame(OUTER, beforeInner.call());
        assertEquals("5", beforeInner.projectId());
        assertEquals("conv-outer", beforeInner.conversationId());
        assertEquals(7L, beforeInner.userId());
        assertSame(outerReadable, beforeInner.readable());
        assertSame(INNER, inInner.call());
        assertEquals("6", inInner.projectId());
        assertSame(innerReadable, inInner.readable());
        assertEquals(beforeInner, afterInner);
        assertEquals(NOTHING, held(), "最外层结束后线程上不留东西");
    }

    @Test
    @DisplayName("里层结束后外层的每一项都还在；最外层结束后全空")
    void innerCallKeepsTheOuterContext() {
        assertEquals("outer done", registry.execute("outer_ok", "{}", OUTER).output());
        assertEquals("inner done", innerResult.output());
        assertOuterKept();
    }

    @Test
    @DisplayName("里层抛异常，外层的上下文照样还在")
    void failingInnerCallKeepsTheOuterContext() {
        assertEquals("outer done", registry.execute("outer_inner_fails", "{}", OUTER).output());
        assertTrue(innerResult.output().startsWith("Error"), innerResult.output());
        assertOuterKept();
    }

    @Test
    @DisplayName("内置工具里调插件工具：里层的插件绑定不留给外层")
    void pluginInsideBuiltinLeavesNoPluginCall() {
        registry.execute("outer_plugin_inner", "{}", OUTER);
        assertEquals("plugin inner done", innerResult.output());
        assertEquals(8L, inInner.pluginCall().userId());
        assertNull(afterInner.pluginCall());
        assertOuterKept();
    }

    @Test
    @DisplayName("插件工具里再调插件工具：外层的插件绑定还在")
    void pluginInsidePluginKeepsTheOuterPluginCall() {
        registry.execute("plugin_outer", "{}", OUTER);
        assertEquals(8L, inInner.pluginCall().userId());
        assertNotNull(afterInner.pluginCall());
        assertEquals(7L, afterInner.pluginCall().userId());
        assertOuterKept();
    }

    @Test
    @DisplayName("外层没有上下文：工具结束后线程上全空，成功和抛异常都一样")
    void outermostCallLeavesNothing() {
        for (String tool : List.of("inner_ok", "inner_fails", "plugin_inner")) {
            registry.execute(tool, "{}", INNER);
            assertSame(INNER, inInner.call(), tool);
            assertEquals(NOTHING, held(), tool);
        }
    }

    @Test
    @DisplayName("没有工具在执行、线程上却有残留的项目：最外层结束后清空，不还原残留")
    void leftoversOutsideAnyToolAreCleared() {
        ProjectContextHolder.setProjectId("99");
        ProjectContextHolder.setUserId(99L);
        registry.execute("inner_ok", "{}", INNER);
        assertEquals(NOTHING, held());
    }
}
