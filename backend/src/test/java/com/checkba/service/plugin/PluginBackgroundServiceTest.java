// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.plugin;

import com.checkba.service.ProjectMemberService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.PluginService;
import com.checkba.service.ai.ToolRegistry;
import com.checkba.service.ai.tools.ToolContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 插件后台周期调用（dev-board#1888）：登记校验、可信身份、与面板直调同一条执行链、失权清理。 */
class PluginBackgroundServiceTest {

    SystemSettingService settings = mock(SystemSettingService.class);
    ProjectMemberService members = mock(ProjectMemberService.class);
    PluginService plugins = mock(PluginService.class);
    ToolRegistry registry = mock(ToolRegistry.class);
    Map<String, String> store = new HashMap<>();
    PluginBackgroundService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        when(settings.get(anyString(), any())).thenAnswer(i -> store.getOrDefault(i.getArgument(0), i.getArgument(1)));
        doAnswer(i -> store.put(i.getArgument(0), i.getArgument(1))).when(settings).set(anyString(), anyString());
        PluginService.PluginToolInfo tool = new PluginService.PluginToolInfo();
        tool.setName("tencent_meeting_action");
        PluginService.PluginMetadata meta = new PluginService.PluginMetadata();
        meta.setId("tencent-meeting");
        meta.setTools(List.of(tool));
        when(plugins.getPlugin("tencent-meeting")).thenReturn(meta);
        when(plugins.isEnabled("tencent-meeting")).thenReturn(true);
        when(members.hasWritePermission(7L, 3L)).thenReturn(true);
        when(registry.execute(anyString(), anyString(), any(), anyString()))
                .thenReturn(new ToolRegistry.ToolResult("{\"success\":true}", null, true));
        ObjectProvider<PluginService> pp = mock(ObjectProvider.class);
        when(pp.getIfAvailable()).thenReturn(plugins);
        ObjectProvider<ToolRegistry> tp = mock(ObjectProvider.class);
        when(tp.getIfAvailable()).thenReturn(registry);
        service = new PluginBackgroundService(settings, members, pp, tp);
    }

    static final String ARGS = "{\"action\":\"autosync\",\"json\":\"{}\"}";

    @Test
    void registeredCallRunsWithTheRegisteredIdentityThroughTheNormalToolPath() {
        service.schedule("tencent-meeting", 3L, 7L, "tencent_meeting_action", ARGS, true);
        service.tick();
        ArgumentCaptor<ToolContext> ctx = ArgumentCaptor.forClass(ToolContext.class);
        verify(registry).execute(eq("tencent_meeting_action"), eq(ARGS), ctx.capture(), eq("plugin-background"));
        assertEquals(7L, ctx.getValue().projectId());
        assertEquals(3L, ctx.getValue().userId());
    }

    @Test
    void reRegisteringReplacesAndDisablingRemoves() {
        service.schedule("tencent-meeting", 3L, 7L, "tencent_meeting_action", ARGS, true);
        service.schedule("tencent-meeting", 3L, 7L, "tencent_meeting_action", "{\"action\":\"autosync\"}", true);
        assertEquals(1, service.read().size());
        service.schedule("tencent-meeting", 3L, 7L, "tencent_meeting_action", null, false);
        assertTrue(service.read().isEmpty());
        service.tick();
        verify(registry, never()).execute(anyString(), anyString(), any(), anyString());
    }

    @Test
    void rejectsUndeclaredToolsForeignProjectsAndBadArguments() {
        assertThrows(IllegalArgumentException.class,
                () -> service.schedule("tencent-meeting", 3L, 7L, "run_python", ARGS, true));
        assertThrows(IllegalArgumentException.class,
                () -> service.schedule("tencent-meeting", 3L, 8L, "tencent_meeting_action", ARGS, true));
        assertThrows(IllegalArgumentException.class,
                () -> service.schedule("tencent-meeting", 3L, 7L, "tencent_meeting_action", "[1]", true));
        assertThrows(IllegalArgumentException.class,
                () -> service.schedule("tencent-meeting", 3L, 7L, "tencent_meeting_action", "{\"x\":\"" + "y".repeat(3000) + "\"}", true));
        assertThrows(IllegalArgumentException.class,
                () -> service.schedule("tencent-meeting", 3L, null, "tencent_meeting_action", ARGS, true));
        assertTrue(service.read().isEmpty());
    }

    @Test
    void disabledPluginIsSkippedButKeptAndLostAccessDropsTheRegistration() {
        service.schedule("tencent-meeting", 3L, 7L, "tencent_meeting_action", ARGS, true);
        when(plugins.isEnabled("tencent-meeting")).thenReturn(false);
        service.tick();
        verify(registry, never()).execute(anyString(), anyString(), any(), anyString());
        assertEquals(1, service.read().size());

        when(plugins.isEnabled("tencent-meeting")).thenReturn(true);
        when(members.hasWritePermission(7L, 3L)).thenReturn(false);
        service.tick();
        verify(registry, never()).execute(anyString(), anyString(), any(), anyString());
        assertTrue(service.read().isEmpty());
    }

    /** 案卷删了，登记也跟着走，插件停用着也一样；别的案卷的照旧（dev-board#3032）。 */
    @Test
    void theRegistrationOfADeletedCaseGoesEvenWhileThePluginIsOff() {
        var presence = mock(com.checkba.service.ProjectPresence.class);
        when(presence.exists(anyLong())).thenReturn(true);
        service.setPresence(presence);
        when(members.hasWritePermission(8L, 3L)).thenReturn(true);
        service.schedule("tencent-meeting", 3L, 7L, "tencent_meeting_action", ARGS, true);
        service.schedule("tencent-meeting", 3L, 8L, "tencent_meeting_action", ARGS, true);
        when(plugins.isEnabled("tencent-meeting")).thenReturn(false);
        when(presence.exists(7L)).thenReturn(false);
        service.tick();
        assertEquals(List.of(8L), service.read().stream().map(PluginBackgroundService.Entry::projectId).toList());
        verify(registry, never()).execute(anyString(), anyString(), any(), anyString());
    }

    @Test
    void oneFailingCallDoesNotStopTheOthers() {
        when(members.hasWritePermission(9L, 3L)).thenReturn(true);
        service.schedule("tencent-meeting", 3L, 7L, "tencent_meeting_action", ARGS, true);
        service.schedule("tencent-meeting", 3L, 9L, "tencent_meeting_action", ARGS, true);
        when(registry.execute(anyString(), anyString(), argThat(c -> c != null && c.projectId() == 7L), anyString()))
                .thenThrow(new IllegalStateException("boom"));
        assertDoesNotThrow(() -> service.tick());
        verify(registry, times(2)).execute(anyString(), anyString(), any(), anyString());
    }
}
