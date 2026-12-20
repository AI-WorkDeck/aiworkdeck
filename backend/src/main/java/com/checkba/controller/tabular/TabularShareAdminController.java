// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.tabular;

import com.checkba.controller.AuthController;
import com.checkba.plugin.api.HostQuotaException;
import com.checkba.service.LangText;
import com.checkba.service.plugin.PluginBridgeException;
import com.checkba.service.plugin.PluginHostFactory;
import com.checkba.service.plugin.PluginProjectGate;
import com.checkba.service.tabular.TabularShareException;
import com.checkba.service.tabular.TabularShareService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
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
 * Admin-only REST controller for managing External Scoped Read-Only Shares of a Tabular Review table
 * (dev-board#2558). Returns HTTP 403 Forbidden for non-admin, READ_ONLY, CLIENT, or cross-project callers.
 */
@RestController
@RequestMapping("/api/plugins/{pluginId}/projects/{projectId}/tabular/tables/{tableId}/shares")
public class TabularShareAdminController {

    private final TabularShareService shareService;
    private final PluginProjectGate gate;
    private final PluginHostFactory hostFactory;

    public TabularShareAdminController(TabularShareService shareService,
                                       PluginProjectGate gate,
                                       PluginHostFactory hostFactory) {
        this.shareService = shareService;
        this.gate = gate;
        this.hostFactory = hostFactory;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> list(
            @PathVariable String pluginId,
            @PathVariable Long projectId,
            @PathVariable String tableId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handle(sessionId, pluginId, projectId,
                userId -> shareService.listShares(pluginId, projectId, tableId, userId));
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(
            @PathVariable String pluginId,
            @PathVariable Long projectId,
            @PathVariable String tableId,
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handle(sessionId, pluginId, projectId,
                userId -> shareService.createShare(pluginId, projectId, tableId, userId, body));
    }

    @PostMapping("/{shareId}/revoke")
    public ResponseEntity<Map<String, Object>> revoke(
            @PathVariable String pluginId,
            @PathVariable Long projectId,
            @PathVariable String tableId,
            @PathVariable String shareId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handle(sessionId, pluginId, projectId,
                userId -> shareService.revokeShare(pluginId, projectId, tableId, shareId, userId));
    }

    private interface Body {
        Map<String, Object> apply(Long userId);
    }

    private ResponseEntity<Map<String, Object>> handle(String sessionId, String pluginId, Long projectId, Body body) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("code", 4010, "reason", "unauthorized",
                            "message", LangText.of("请先登录", "Please sign in first")));
        }
        try {
            gate.require(pluginId, projectId, userId, true);
            hostFactory.acquireDocQuota(pluginId, userId);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("code", 0);
            out.put("data", body.apply(userId));
            return ResponseEntity.ok(out);
        } catch (TabularShareException e) {
            return statusError(e.status(), e.reason(), e.getMessage());
        } catch (HostQuotaException e) {
            return statusError(HttpStatus.TOO_MANY_REQUESTS, "quota_exceeded", e.getMessage());
        } catch (PluginBridgeException e) {
            HttpStatus status = switch (e.code()) {
                case "permission_denied" -> HttpStatus.FORBIDDEN;
                case "not_found" -> HttpStatus.NOT_FOUND;
                case "quota_exceeded" -> HttpStatus.TOO_MANY_REQUESTS;
                default -> HttpStatus.BAD_REQUEST;
            };
            return statusError(status, e.code(), e.getMessage());
        }
    }

    private static ResponseEntity<Map<String, Object>> statusError(HttpStatus status, String reason, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", status.value());
        m.put("reason", reason);
        m.put("message", message == null ? "" : message);
        return ResponseEntity.status(status).body(m);
    }
}
