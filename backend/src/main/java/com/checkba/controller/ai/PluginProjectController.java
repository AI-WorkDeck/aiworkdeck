// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.model.dto.ProjectCreateRequest;
import com.checkba.model.entity.Project;
import com.checkba.service.LangText;
import com.checkba.service.ProjectService;
import com.checkba.service.ai.PluginService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Global plugin project creation endpoint ({@code POST /api/plugins/{id}/projects}).
 *
 * <p>Enforces authentication, plugin enablement/non-revocation, and manifest {@code project_create}
 * permission server-side (paired with {@code PluginPane.vue}'s {@code userJustActedHere()} user-gesture guard).
 * Reuses {@link ProjectService#findCreatedByRequestId} and {@link ProjectService#createProject} with
 * plugin-scoped {@code clientRequestId} for idempotency.
 */
@RestController
@RequestMapping("/api/plugins")
public class PluginProjectController {

    private static final int MAX_NAME_CHARS = 120;
    private static final int MAX_REQUEST_ID_CHARS = 128;

    private final PluginService pluginService;
    private final ProjectService projectService;

    public PluginProjectController(PluginService pluginService, ProjectService projectService) {
        this.pluginService = pluginService;
        this.projectService = projectService;
    }

    @PostMapping("/{id}/projects")
    public ResponseEntity<Map<String, Object>> createPluginProject(
            @PathVariable("id") String pluginId,
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(error("not_authenticated", LangText.of("请先登录", "Please sign in first")));
        }
        PluginService.PluginMetadata meta = pluginService.getPlugin(pluginId);
        if (meta == null || !pluginService.isEnabled(pluginId) || pluginService.revokedReason(pluginId) != null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(error("plugin_unavailable", LangText.of("插件不存在或未启用: ", "Plugin not found or disabled: ") + pluginId));
        }
        List<String> perms = meta.getPermissions();
        if (perms == null || !perms.contains("project_create")) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(error("permission_denied", LangText.of("插件未声明 project_create 权限", "Plugin does not declare project_create permission")));
        }

        String name = body != null && body.get("name") instanceof String s ? s.trim() : "";
        if (name.isEmpty() || name.length() > MAX_NAME_CHARS) {
            return ResponseEntity.badRequest()
                    .body(error("invalid_params", LangText.of("项目名称不能为空且不超过 120 字", "Project name is required and must be at most 120 characters")));
        }

        String projectType = body.get("projectType") instanceof String s && !s.trim().isEmpty() ? s.trim() : "BLANK";
        if (Project.LOOSE_FILES.equals(projectType) || Project.SCRATCH.equals(projectType) || Project.ASSISTANT.equals(projectType)) {
            return ResponseEntity.badRequest()
                    .body(error("invalid_params", LangText.of("不支持的项目类型", "Unsupported project type")));
        }

        String rawRequestId = body.get("clientRequestId") instanceof String s ? s.trim() : "";
        if (rawRequestId.length() > MAX_REQUEST_ID_CHARS) {
            return ResponseEntity.badRequest()
                    .body(error("invalid_params", LangText.of("clientRequestId 超过 128 字符上限", "clientRequestId exceeds 128 characters")));
        }

        ProjectCreateRequest request = new ProjectCreateRequest();
        request.setName(name);
        request.setProjectType(projectType);
        if (body.get("listedCompanyName") instanceof String s) request.setListedCompanyName(s.trim());
        if (body.get("targetCompanyName") instanceof String s) request.setTargetCompanyName(s.trim());
        if (!rawRequestId.isEmpty()) {
            // Scope idempotency key per plugin so plugins cannot collide with or probe each other's projects.
            request.setClientRequestId("plugin:" + pluginId + ":" + rawRequestId);
        }

        try {
            var existing = projectService.findCreatedByRequestId(request, userId);
            if (existing.isPresent()) {
                return ResponseEntity.ok(ok(existing.get(), false));
            }
            Project created = projectService.createProject(request, userId);
            return ResponseEntity.ok(ok(created, true));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(error("invalid_params", e.getMessage()));
        }
    }

    private static Map<String, Object> ok(Project project, boolean created) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("projectId", String.valueOf(project.getId()));
        data.put("name", project.getName());
        data.put("created", created);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 0);
        out.put("data", data);
        return out;
    }

    private static Map<String, Object> error(String errorCode, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 1);
        out.put("errorCode", errorCode);
        out.put("message", message);
        return out;
    }
}
