// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller.tabular;

import com.checkba.controller.AuthController;
import com.checkba.service.plugin.PluginBridgeException;
import com.checkba.service.plugin.PluginProjectGate;
import com.checkba.service.tabular.TabularAuditExportService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import java.util.Map;

@RestController
@RequestMapping("/api/plugins/{pluginId}/projects/{projectId}/tabular/tables/{tableId}/audit")
public class TabularAuditExportController {
    private final TabularAuditExportService service;
    private final PluginProjectGate gate;
    public TabularAuditExportController(TabularAuditExportService service, PluginProjectGate gate) {
        this.service = service; this.gate = gate;
    }

    @GetMapping("/page")
    public ResponseEntity<Map<String, Object>> page(@PathVariable String pluginId, @PathVariable Long projectId,
            @PathVariable String tableId, @RequestParam(required = false) Long fileId,
            @RequestParam(required = false) String columnId, @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String after,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return TabularNotificationController.handle(sessionId,
                user -> service.page(pluginId, projectId, user, tableId, fileId, columnId, limit, after));
    }

    @GetMapping("/export")
    public ResponseEntity<?> export(@PathVariable String pluginId, @PathVariable Long projectId, @PathVariable String tableId,
            @RequestParam(defaultValue = "json") String format,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long user = AuthController.getUserIdFromSession(sessionId);
        if (user == null) return ResponseEntity.status(401).build();
        try { gate.require(pluginId, projectId, user, false); }
        catch (PluginBridgeException e) { return ResponseEntity.status("permission_denied".equals(e.code()) ? 403 : 404).build(); }
        if (!"csv".equals(format) && !"json".equals(format)) return ResponseEntity.badRequest().build();
        StreamingResponseBody body = out -> service.write(pluginId, projectId, user, tableId, format, out);
        return ResponseEntity.ok().header("Content-Type", "csv".equals(format) ? "text/csv; charset=UTF-8" : "application/json")
                .header("Content-Disposition", "attachment; filename=\"audit." + format + "\"")
                .header("Cache-Control", "no-store").body(body);
    }
}
