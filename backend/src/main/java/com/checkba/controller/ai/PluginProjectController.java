// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.model.dto.ProjectCreateRequest;
import com.checkba.model.entity.Project;
import com.checkba.service.LangText;
import com.checkba.service.ProjectCreationPolicy;
import com.checkba.service.ProjectService;
import com.checkba.service.ai.PluginService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Global plugin project creation endpoint ({@code POST /api/plugins/{id}/projects}).
 *
 * <p>Enforces authentication, account/workspace project-creation authorization ({@link ProjectCreationPolicy}),
 * plugin enablement/non-revocation, and manifest {@code project_create} permission server-side (paired with
 * {@code PluginPane.vue}'s {@code userJustActedHere()} user-gesture guard). Reuses
 * {@link ProjectService#findCreatedByRequestId} and {@link ProjectService#createProject} with a plugin-scoped
 * {@code clientRequestId} bounded to {@link Project#MAX_CREATE_REQUEST_ID_LENGTH} (100 chars).
 */
@RestController
@RequestMapping("/api/plugins")
public class PluginProjectController {

    private static final int MAX_NAME_CHARS = 120;
    private static final int MAX_REQUEST_ID_CHARS = 128;

    private final PluginService pluginService;
    private final ProjectService projectService;
    private final ProjectCreationPolicy creationPolicy;

    @Autowired
    public PluginProjectController(
            PluginService pluginService,
            ProjectService projectService,
            ProjectCreationPolicy creationPolicy) {
        this.pluginService = pluginService;
        this.projectService = projectService;
        this.creationPolicy = creationPolicy;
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

        // Enforce account role and workspace/tenant project creation policy BEFORE both idempotent reuse and creation.
        try {
            if (creationPolicy == null) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN)
                        .body(error("permission_denied", LangText.of("当前账号无权新建项目", "This account is not permitted to create projects")));
            }
            creationPolicy.assertAllowed(userId);
        } catch (ProjectCreationPolicy.ProjectCreationForbiddenException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(error("permission_denied", e.getMessage()));
        }

        String rawName = body != null && body.get("name") instanceof String s ? s : "";
        String name = ProjectService.normalizeProjectName(rawName);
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
            // Scope idempotency key per plugin and strictly bound length to the DB column (<= 100 chars).
            request.setClientRequestId(buildScopedRequestId(userId, pluginId, rawRequestId));
        }

        try {
            var existing = projectService.findCreatedByRequestId(request, userId);
            if (existing.isPresent()) {
                return ResponseEntity.ok(ok(existing.get(), false));
            }
            Project created = projectService.createProject(request, userId);
            return ResponseEntity.ok(ok(created, true));
        } catch (ProjectCreationPolicy.ProjectCreationForbiddenException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error("permission_denied", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(error("invalid_params", e.getMessage()));
        }
    }

    /**
     * Builds a plugin-scoped idempotency key that always fits within {@link Project#MAX_CREATE_REQUEST_ID_LENGTH}
     * (100 chars). Short keys keep the readable {@code plugin:<pluginId>:<rawRequestId>} form; keys that would
     * exceed the column width collapse to a deterministic user+plugin-scoped SHA-256 digest ({@code plugin:h:<64hex>},
     * 73 chars).
     */
    static String buildScopedRequestId(Long userId, String pluginId, String rawRequestId) {
        String direct = "plugin:" + pluginId + ":" + rawRequestId;
        if (direct.length() <= Project.MAX_CREATE_REQUEST_ID_LENGTH) {
            return direct;
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest((userId + "\n" + pluginId + "\n" + rawRequestId).getBytes(StandardCharsets.UTF_8));
            return "plugin:h:" + HexFormat.of().formatHex(hash);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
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
