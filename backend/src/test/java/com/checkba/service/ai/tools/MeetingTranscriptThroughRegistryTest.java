// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.service.ai.ClientCapabilityService;
import com.checkba.service.ai.PluginService;
import com.checkba.service.ai.ToolRegistry;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.meeting.MeetingRecordingService;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 读腾讯会议逐字稿走真注册表：插件第一次回「处理中」，再查一次才有正文。 */
class MeetingTranscriptThroughRegistryTest {

    private static final String MEETING_ID = "123e4567-e89b-12d3-a456-426614174000";

    /** 腾讯会议插件的替身：带 key 回任务号，带任务号回正文。 */
    public static class PluginStandIn {
        final List<String> requests = new ArrayList<>();
        final List<Long> users = new ArrayList<>();

        @Tool("stand-in")
        public String tencent_meeting_action(@P("action") String action, @P("json") String json) {
            requests.add(action + " " + json);
            users.add(ToolContextHolder.get().userId());
            return json.contains("job-1")
                    ? "{\"success\":true,\"data\":{\"subject\":\"股权激励签约会\",\"startTime\":\"2026-11-08\","
                            + "\"paragraphs\":[{\"speaker\":\"张三\",\"text\":\"同意\",\"startTime\":\"00:01\"}]}}"
                    : "{\"success\":true,\"data\":{\"pending\":true,\"jobId\":\"job-1\"}}";
        }
    }

    @Test
    @DisplayName("先回处理中、再查一次：AI 拿到逐字稿，两次都带着本人的身份")
    @SuppressWarnings("unchecked")
    void transcriptArrivesOnTheSecondLook() {
        PluginStandIn plugin = new PluginStandIn();
        PluginService plugins = mock(PluginService.class);
        when(plugins.getPluginTools()).thenReturn(Map.of("tencent_meeting_action", plugin));
        when(plugins.getPluginIdForTool("tencent_meeting_action")).thenReturn("tencent-meeting");
        when(plugins.isEnabled("tencent-meeting")).thenReturn(true);
        when(plugins.isPluginToolApproved(any())).thenReturn(true);
        ObjectProvider<ToolRegistry> provider = mock(ObjectProvider.class);
        MeetingTools tools = new MeetingTools(mock(MeetingRecordingService.class), mock(TencentMeetingTools.class), provider);
        tools.pollIntervalMs = 1;
        ToolRegistry registry = new ToolRegistry(List.of(tools), plugins, new ClientCapabilityService());
        when(provider.getIfAvailable()).thenReturn(registry);
        registry.init();

        String out = registry.execute("meeting_get_transcript",
                "{\"meetingId\":\"" + MEETING_ID + "\",\"source\":\"tencent\"}", new ToolContext(7L, "c1", 3L, null)).output();

        assertTrue(out.contains("股权激励签约会") && out.contains("[00:01] 张三") && out.contains("同意"), out);
        assertEquals(2, plugin.requests.size());
        assertTrue(plugin.requests.get(0).contains(MEETING_ID) && plugin.requests.get(1).contains("job-1"), plugin.requests.toString());
        assertEquals(List.of(3L, 3L), plugin.users);
        assertNull(ToolContextHolder.get());
        assertNull(ProjectContextHolder.getProjectId());
    }
}
