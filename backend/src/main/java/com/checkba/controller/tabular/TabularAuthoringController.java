// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.tabular;

import com.checkba.controller.AuthController;
import com.checkba.plugin.api.HostQuotaException;
import com.checkba.service.LangText;
import com.checkba.service.plugin.PluginBridgeException;
import com.checkba.service.plugin.PluginHostFactory;
import com.checkba.service.plugin.PluginProjectGate;
import com.checkba.service.tabular.TabularColumnAuthoringService;
import com.checkba.service.tabular.TabularTemplateService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * REST endpoints for Tabular Review column authoring & reusable team templates (dev-board#2574, P1-3 / P2-2):
 * <ul>
 *   <li>{@code POST .../extract/suggest-columns} — Guided Column Builder</li>
 *   <li>{@code POST .../extract/improve-prompt} — One-Click Improve Prompt</li>
 *   <li>{@code GET/POST/DELETE .../tabular/templates} — Project/Team Templates</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/plugins/{pluginId}/projects/{projectId}")
public class TabularAuthoringController {

    private final TabularColumnAuthoringService authoringService;
    private final TabularTemplateService templateService;
    private final PluginProjectGate gate;
    private final PluginHostFactory hostFactory;

    public TabularAuthoringController(TabularColumnAuthoringService authoringService,
                                      TabularTemplateService templateService,
                                      PluginProjectGate gate,
                                      PluginHostFactory hostFactory) {
        this.authoringService = authoringService;
        this.templateService = templateService;
        this.gate = gate;
        this.hostFactory = hostFactory;
    }

    @PostMapping("/extract/suggest-columns")
    public ResponseEntity<Map<String, Object>> suggestColumns(
            @PathVariable String pluginId,
            @PathVariable Long projectId,
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handleExtract(sessionId, pluginId, projectId,
                userId -> authoringService.suggestColumns(pluginId, projectId, userId, body));
    }

    @PostMapping("/extract/improve-prompt")
    public ResponseEntity<Map<String, Object>> improvePrompt(
            @PathVariable String pluginId,
            @PathVariable Long projectId,
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handleExtract(sessionId, pluginId, projectId,
                userId -> authoringService.improvePrompt(pluginId, projectId, userId, body));
    }

    @GetMapping("/tabular/templates")
    public ResponseEntity<Map<String, Object>> listTemplates(
            @PathVariable String pluginId,
            @PathVariable Long projectId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handleTemplate(sessionId, pluginId, projectId, false,
                userId -> templateService.listTemplates(pluginId, projectId, userId));
    }

    @PostMapping("/tabular/templates")
    public ResponseEntity<Map<String, Object>> saveTemplate(
            @PathVariable String pluginId,
            @PathVariable Long projectId,
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handleTemplate(sessionId, pluginId, projectId, true,
                userId -> templateService.saveTemplate(pluginId, projectId, userId, body));
    }

    @DeleteMapping("/tabular/templates/{templateId}")
    public ResponseEntity<Map<String, Object>> deleteTemplate(
            @PathVariable String pluginId,
            @PathVariable Long projectId,
            @PathVariable String templateId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handleTemplate(sessionId, pluginId, projectId, true,
                userId -> templateService.deleteTemplate(pluginId, projectId, userId, templateId));
    }

    private interface Body {
        Map<String, Object> apply(Long userId);
    }

    private ResponseEntity<Map<String, Object>> handleExtract(String sessionId, String pluginId, Long projectId, Body body) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) return unauthorized();
        try {
            gate.require(pluginId, projectId, userId, true, "file_read", "ai");
            hostFactory.acquireDocQuota(pluginId, userId);
            return ok(body.apply(userId));
        } catch (HostQuotaException e) {
            return error("quota_exceeded", e.getMessage());
        } catch (PluginBridgeException e) {
            return error(e.code(), e.getMessage());
        }
    }

    private ResponseEntity<Map<String, Object>> handleTemplate(String sessionId, String pluginId, Long projectId,
                                                               boolean write, Body body) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) return unauthorized();
        try {
            gate.require(pluginId, projectId, userId, write);
            hostFactory.acquireDocQuota(pluginId, userId);
            return ok(body.apply(userId));
        } catch (HostQuotaException e) {
            return error("quota_exceeded", e.getMessage());
        } catch (PluginBridgeException e) {
            return error(e.code(), e.getMessage());
        }
    }

    private static ResponseEntity<Map<String, Object>> ok(Map<String, Object> data) {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("code", 0);
        res.put("data", data);
        return ResponseEntity.ok(res);
    }

    private static ResponseEntity<Map<String, Object>> error(String reason, String message) {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("code", 1);
        res.put("reason", reason);
        res.put("message", message);
        return ResponseEntity.ok(res);
    }

    private static ResponseEntity<Map<String, Object>> unauthorized() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(Map.of("code", 401, "message", LangText.of("请先登录", "Please sign in first")));
    }
}
