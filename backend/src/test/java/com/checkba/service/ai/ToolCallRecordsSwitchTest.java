// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.model.entity.UserActivityLog;
import com.checkba.repository.UserActivityLogRepository;
import com.checkba.service.ProjectService;
import com.checkba.service.UserActivityLogService;
import com.checkba.service.ai.tools.AgentToolComponent;
import com.checkba.service.ai.tools.ToolContext;
import com.checkba.service.mcpserver.LocalMcpServerTools;
import com.checkba.service.mobile.MobileAssistantContentSafetyService;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/** 工具调用记录开关：两处写入点（ToolRegistry、本机 MCP）都听它；内容安全检查记录照常写。默认写。 */
@DataJpaTest
@Import({UserActivityLogService.class, com.checkba.service.ProjectMemberService.class, MobileAssistantContentSafetyService.class})
class ToolCallRecordsSwitchTest {

    static class SampleTools implements AgentToolComponent {
        @Tool("sample")
        public String get_sample(@P("v") String v) { return v; }
    }

    @Autowired UserActivityLogService activity;
    @Autowired UserActivityLogRepository logs;
    @Autowired MobileAssistantContentSafetyService safety;

    protected List<String> expected() { return List.of("ai_tool", "ai_tool", "mobile_assistant_content"); }

    @Test
    void toolCallsAreRecordedOnlyWhenTheServerSaysSo() {
        ToolRegistry registry = new ToolRegistry(List.of(new SampleTools()), new PluginService(), new ClientCapabilityService());
        registry.init();
        ReflectionTestUtils.setField(registry, "activityLogService", activity);
        registry.auditExecutor = Runnable::run;
        assertEquals("x", registry.execute("get_sample", "{\"v\":\"x\"}", new ToolContext(5L, "c", 7L, null)).output());
        new LocalMcpServerTools(mock(ProjectService.class), null, null, null, null, null, null, activity)
                .call("list_projects", Map.of(), 7L);
        safety.checkInput(7L, "c", "r", "hello", null);

        assertEquals(expected(), logs.findAll().stream().map(UserActivityLog::getActionType).sorted().toList());
    }
}
