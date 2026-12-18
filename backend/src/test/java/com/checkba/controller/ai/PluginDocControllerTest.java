// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.plugin.api.HostQuotaException;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.PluginService;
import com.checkba.service.ai.extraction.ExtractionRunService;
import com.checkba.service.plugin.PluginDocService;
import com.checkba.service.plugin.PluginHostFactory;
import com.checkba.service.plugin.PluginProjectGate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 插件文档库与抽取运行 REST 的闸（dev-board#2506）：未登录 401 → 插件未启用 not_found → 未声明权限 permission_denied →
 * 项目读/写 → 客户角色拒绝 → 频控；闸没过时服务一次都不调。
 */
class PluginDocControllerTest {

    @TempDir
    Path pluginsDir;

    PluginService pluginService;
    ProjectMemberService members;
    PluginDocService docs;
    ExtractionRunService extraction;
    PluginHostFactory hosts;
    PluginDocController docController;
    ExtractionController extractController;

    @BeforeEach
    void setUp() throws IOException {
        Map<String, String> store = new HashMap<>();
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), anyString())).thenAnswer(inv -> store.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        write("tabular-review", "[\"file_read\", \"ai\"]");
        write("no-ai", "[\"file_read\"]");
        pluginService = new PluginService(settings, pluginsDir.toString());
        pluginService.init();
        members = mock(ProjectMemberService.class);
        docs = mock(PluginDocService.class);
        extraction = mock(ExtractionRunService.class);
        hosts = mock(PluginHostFactory.class);
        PluginProjectGate gate = new PluginProjectGate(pluginService, members);
        docController = new PluginDocController(docs, gate, hosts);
        extractController = new ExtractionController(extraction, gate, hosts);
        when(docs.list(any(), any(), any())).thenReturn(List.of());
        when(extraction.start(any(), any(), any(), any())).thenReturn(Map.of("runId", "R1"));
    }

    private void write(String id, String perms) throws IOException {
        Path dir = pluginsDir.resolve(id);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"),
                "{\"id\": \"" + id + "\", \"name\": \"" + id + "\", \"version\": \"1.0.0\", \"permissions\": " + perms + "}");
    }

    private static Object reason(ResponseEntity<Map<String, Object>> r) {
        return r.getBody().get("reason");
    }

    @Test
    @DisplayName("未登录 401；插件不存在或停用 not_found")
    void sessionAndPlugin() {
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession(any())).thenReturn(null);
            assertEquals(401, docController.list("tabular-review", 5L, null, null).getStatusCode().value());
            assertEquals(401, extractController.start("tabular-review", 5L, Map.of(), null).getStatusCode().value());
            auth.when(() -> AuthController.getUserIdFromSession(any())).thenReturn(7L);
            assertEquals("not_found", reason(docController.list("nope", 5L, null, "s")));
            pluginService.setEnabled("tabular-review", false);
            assertEquals("not_found", reason(docController.list("tabular-review", 5L, null, "s")));
            verify(docs, never()).list(any(), any(), any());
        }
    }

    @Test
    @DisplayName("读用读权限、写用写权限；客户角色一律拒绝（文档与结果里是内部文件的摘录）")
    void projectRolesAndClient() {
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession(any())).thenReturn(7L);
            when(members.hasReadPermission(5L, 7L)).thenReturn(true);
            when(members.hasWritePermission(5L, 7L)).thenReturn(false);
            assertEquals(0, docController.list("tabular-review", 5L, null, "s").getBody().get("code"));
            assertEquals("permission_denied", reason(docController.create("tabular-review", 5L, Map.of("name", "t", "kind", "k"), "s")));
            assertEquals("permission_denied", reason(docController.patch("tabular-review", 5L, "D1", Map.of(), "s")));
            assertEquals("permission_denied", reason(docController.delete("tabular-review", 5L, "D1", "s")));
            assertEquals("permission_denied", reason(extractController.start("tabular-review", 5L, Map.of(), "s")));
            assertEquals("permission_denied", reason(extractController.cancel("tabular-review", 5L, "R1", "s")));
            when(members.isClient(5L, 7L)).thenReturn(true);
            assertEquals("permission_denied", reason(docController.list("tabular-review", 5L, null, "s")));
            assertEquals("permission_denied", reason(extractController.cells("tabular-review", 5L, "D1", null, null, "s")));
            verify(docs, never()).create(any(), any(), any(), any(), any());
            verify(extraction, never()).start(any(), any(), any(), any());
        }
    }

    @Test
    @DisplayName("抽取要求 manifest 声明 file_read 与 ai（服务端是权威）；文档库不要求")
    void manifestPermissions() {
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession(any())).thenReturn(7L);
            when(members.hasReadPermission(5L, 7L)).thenReturn(true);
            when(members.hasWritePermission(5L, 7L)).thenReturn(true);
            assertEquals("permission_denied", reason(extractController.start("no-ai", 5L, Map.of(), "s")));
            assertEquals("permission_denied", reason(extractController.aiStatus("no-ai", "s")));
            assertEquals(0, docController.list("no-ai", 5L, null, "s").getBody().get("code"));
            ResponseEntity<Map<String, Object>> ok = extractController.start("tabular-review", 5L, Map.of(), "s");
            assertEquals(0, ok.getBody().get("code"));
            assertEquals(Map.of("runId", "R1"), ok.getBody().get("data"));
        }
    }

    @Test
    @DisplayName("文档读写频控：超限回 quota_exceeded，不进服务")
    void docQuota() {
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession(any())).thenReturn(7L);
            when(members.hasReadPermission(5L, 7L)).thenReturn(true);
            doThrow(new HostQuotaException("too many")).when(hosts).acquireDocQuota("tabular-review", 7L);
            assertEquals("quota_exceeded", reason(docController.list("tabular-review", 5L, null, "s")));
            assertEquals("quota_exceeded", reason(extractController.passage("tabular-review", 5L, Map.of(), "s")));
            verify(docs, never()).list(any(), any(), any());
        }
    }
}
