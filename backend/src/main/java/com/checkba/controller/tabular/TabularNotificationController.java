// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller.tabular;

import com.checkba.controller.AuthController;
import com.checkba.service.tabular.TabularText;
import com.checkba.service.plugin.PluginBridgeException;
import com.checkba.service.tabular.TabularNotificationService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.Map;
import java.util.function.Function;

@RestController
@RequestMapping("/api/plugins/{pluginId}/projects/{projectId}/tabular/notifications")
public class TabularNotificationController {
    private final TabularNotificationService service;
    public TabularNotificationController(TabularNotificationService service) { this.service = service; }

    @GetMapping
    public ResponseEntity<Map<String, Object>> list(@PathVariable String pluginId, @PathVariable Long projectId,
            @RequestParam(defaultValue = "0") int page,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handle(sessionId, user -> service.list(pluginId, projectId, user, page));
    }

    @PostMapping("/{id}/read")
    public ResponseEntity<Map<String, Object>> read(@PathVariable String pluginId, @PathVariable Long projectId,
            @PathVariable String id, @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handle(sessionId, user -> service.read(pluginId, projectId, user, id));
    }

    static ResponseEntity<Map<String, Object>> handle(String sessionId, Function<Long, Map<String, Object>> action) {
        Long user = AuthController.getUserIdFromSession(sessionId);
        if (user == null) return ResponseEntity.status(401).body(Map.of("code", 4010,
                "message", TabularText.get("signIn")));
        try { return ResponseEntity.ok(Map.of("code", 0, "data", action.apply(user))); }
        catch (PluginBridgeException e) {
            int status = "permission_denied".equals(e.code()) ? 403 : "not_found".equals(e.code()) ? 404 : 400;
            return ResponseEntity.status(status).body(Map.of("code", 1, "reason", e.code(), "message", e.getMessage()));
        }
    }
}
