// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.tabular;

import com.checkba.controller.AuthController;
import com.checkba.plugin.api.HostQuotaException;
import com.checkba.service.LangText;
import com.checkba.service.plugin.PluginBridgeException;
import com.checkba.service.plugin.PluginHostFactory;
import com.checkba.service.plugin.PluginProjectGate;
import com.checkba.service.tabular.TabularCollabService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tabular Review collaboration REST controller (dev-board#2558):
 * row assignees, cell comments, and append-only cell/row activity audit log.
 */
@RestController
@RequestMapping("/api/plugins/{pluginId}/projects/{projectId}/tabular")
public class TabularCollabController {

    private final TabularCollabService service;
    private final PluginProjectGate gate;
    private final PluginHostFactory hostFactory;
    private final com.checkba.service.tabular.TabularAuditExportService auditExport;

    public TabularCollabController(TabularCollabService service,
                                   PluginProjectGate gate,
                                   PluginHostFactory hostFactory,
                                   com.checkba.service.tabular.TabularAuditExportService auditExport) {
        this.service = service;
        this.gate = gate;
        this.hostFactory = hostFactory;
        this.auditExport = auditExport;
    }

    @GetMapping("/members")
    public ResponseEntity<Map<String, Object>> members(
            @PathVariable String pluginId,
            @PathVariable Long projectId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handle(sessionId, pluginId, projectId, false,
                userId -> service.listAssignableMembers(projectId, userId));
    }

    @GetMapping("/tables/{tableId}/assignments")
    public ResponseEntity<Map<String, Object>> listAssignments(
            @PathVariable String pluginId,
            @PathVariable Long projectId,
            @PathVariable String tableId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handle(sessionId, pluginId, projectId, false,
                userId -> service.listAssignments(pluginId, projectId, tableId));
    }

    @PostMapping("/tables/{tableId}/assignments")
    public ResponseEntity<Map<String, Object>> assignRows(
            @PathVariable String pluginId,
            @PathVariable Long projectId,
            @PathVariable String tableId,
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Map<String, Object> b = body == null ? Map.of() : body;
        return handle(sessionId, pluginId, projectId, true, userId -> {
            List<Long> fileIds = parseFileIds(b);
            Long assigneeUserId = parseNullableLong(b.get("assigneeUserId"), "assigneeUserId");
            return service.assignRows(pluginId, projectId, tableId, userId, fileIds, assigneeUserId);
        });
    }

    @GetMapping("/tables/{tableId}/comments/counts")
    public ResponseEntity<Map<String, Object>> commentCounts(
            @PathVariable String pluginId,
            @PathVariable Long projectId,
            @PathVariable String tableId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handle(sessionId, pluginId, projectId, false,
                userId -> service.commentCounts(pluginId, projectId, tableId));
    }

    @GetMapping("/tables/{tableId}/comments")
    public ResponseEntity<Map<String, Object>> listComments(
            @PathVariable String pluginId,
            @PathVariable Long projectId,
            @PathVariable String tableId,
            @RequestParam(value = "fileId", required = false) Long fileId,
            @RequestParam(value = "columnId", required = false) String columnId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handle(sessionId, pluginId, projectId, false,
                userId -> service.listComments(pluginId, projectId, tableId, fileId, columnId));
    }

    @PostMapping("/tables/{tableId}/comments")
    public ResponseEntity<Map<String, Object>> addComment(
            @PathVariable String pluginId,
            @PathVariable Long projectId,
            @PathVariable String tableId,
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Map<String, Object> b = body == null ? Map.of() : body;
        // Any non-CLIENT project team member with project read access may post comments/replies
        return handle(sessionId, pluginId, projectId, false, userId -> {
            Long fileId = parseNullableLong(b.get("fileId"), "fileId");
            String columnId = b.get("columnId") instanceof String s ? s : null;
            String parentId = b.get("parentId") instanceof String s ? s : null;
            String text = b.get("body") instanceof String s ? s : null;
            return service.addComment(pluginId, projectId, tableId, fileId, columnId, parentId, userId, text);
        });
    }

    @PostMapping("/tables/{tableId}/comments/{commentId}/resolve")
    public ResponseEntity<Map<String, Object>> resolveComment(
            @PathVariable String pluginId,
            @PathVariable Long projectId,
            @PathVariable String tableId,
            @PathVariable String commentId,
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Map<String, Object> b = body == null ? Map.of() : body;
        return handle(sessionId, pluginId, projectId, false, userId -> {
            boolean resolved = !Boolean.FALSE.equals(b.get("resolved"));
            return service.resolveComment(pluginId, projectId, tableId, commentId, userId, resolved);
        });
    }

    @PostMapping("/tables/{tableId}/audit")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Map<String, Object>> recordAudit(
            @PathVariable String pluginId,
            @PathVariable Long projectId,
            @PathVariable String tableId,
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Map<String, Object> b = body == null ? Map.of() : body;
        return handle(sessionId, pluginId, projectId, true, userId -> {
            Long fileId = parseNullableLong(b.get("fileId"), "fileId");
            String columnId = b.get("columnId") instanceof String s ? s : null;
            String eventType = b.get("eventType") instanceof String s ? s : null;
            String oldValue = b.get("oldValue") instanceof String s ? s : null;
            String newValue = b.get("newValue") instanceof String s ? s : null;
            Map<String, Object> detail = b.get("detail") instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
            return service.recordCellAudit(pluginId, projectId, tableId, userId,
                    fileId, columnId, eventType, oldValue, newValue, detail);
        });
    }

    @GetMapping("/tables/{tableId}/audit")
    public ResponseEntity<Map<String, Object>> listAudit(
            @PathVariable String pluginId,
            @PathVariable Long projectId,
            @PathVariable String tableId,
            @RequestParam(value = "fileId", required = false) Long fileId,
            @RequestParam(value = "columnId", required = false) String columnId,
            @RequestParam(value = "limit", required = false) Integer limit,
            @RequestParam(value = "after", required = false) String after,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handle(sessionId, pluginId, projectId, false,
                userId -> auditExport.page(pluginId, projectId, userId, tableId, fileId, columnId, limit, after));
    }

    private interface Body {
        Map<String, Object> apply(Long userId);
    }

    private ResponseEntity<Map<String, Object>> handle(String sessionId, String pluginId, Long projectId,
                                                       boolean write, Body body) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("code", 4010, "message", LangText.of("请先登录", "Please sign in first")));
        }
        try {
            gate.require(pluginId, projectId, userId, write);
            hostFactory.acquireDocQuota(pluginId, userId);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("code", 0);
            m.put("data", body.apply(userId));
            return ResponseEntity.ok(m);
        } catch (HostQuotaException e) {
            return err("quota_exceeded", e.getMessage());
        } catch (PluginBridgeException e) {
            return err(e.code(), e.getMessage());
        }
    }

    private static ResponseEntity<Map<String, Object>> err(String reason, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", 1);
        m.put("reason", reason);
        m.put("message", message == null ? "" : message);
        return ResponseEntity.status("permission_denied".equals(reason) ? 403 : 200).body(m);
    }

    private static List<Long> parseFileIds(Map<String, Object> b) {
        Object listRaw = b.get("fileIds");
        List<Long> out = new ArrayList<>();
        if (listRaw instanceof List<?> list) {
            for (Object item : list) {
                Long id = parseNullableLong(item, "fileIds");
                if (id != null) out.add(id);
            }
            return out;
        }
        Long single = parseNullableLong(b.get("fileId"), "fileId");
        if (single != null) out.add(single);
        return out;
    }

    private static Long parseNullableLong(Object raw, String field) {
        if (raw == null) return null;
        if (raw instanceof Number n) return n.longValue();
        if (raw instanceof String s) {
            String t = s.trim();
            if (t.isEmpty()) return null;
            try {
                return Long.parseLong(t);
            } catch (NumberFormatException e) {
                throw PluginBridgeException.invalid(field + LangText.of(" 必须是数字", " must be a number"));
            }
        }
        throw PluginBridgeException.invalid(field + LangText.of(" 必须是数字", " must be a number"));
    }
}
