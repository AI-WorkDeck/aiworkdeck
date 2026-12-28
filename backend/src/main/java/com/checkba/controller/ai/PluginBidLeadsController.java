// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.service.LangText;
import com.checkba.service.ai.PluginService;
import com.checkba.service.ai.mcp.PluginMcpException;
import com.checkba.service.bidleads.BidLeadService;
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
 * Global-capable plugin bridge endpoint for bid/tender leads ({@code POST /api/plugins/{id}/bid-leads/{operation}}).
 *
 * <p>Requires authenticated session, enabled non-revoked plugin, and manifest {@code network} permission.
 * Works in global (project-less) plugin views. Credentials stay 100% inside host {@code PluginCredentialStore}.
 */
@RestController
@RequestMapping("/api/plugins")
public class PluginBidLeadsController {

    private final PluginService pluginService;
    private final BidLeadService bidLeadService;

    public PluginBidLeadsController(PluginService pluginService, BidLeadService bidLeadService) {
        this.pluginService = pluginService;
        this.bidLeadService = bidLeadService;
    }

    @PostMapping("/{id}/bid-leads/{operation}")
    public ResponseEntity<Map<String, Object>> invoke(
            @PathVariable("id") String pluginId,
            @PathVariable("operation") String operation,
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
        if (perms == null || !perms.contains("network")) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(error("permission_denied", LangText.of("插件未声明 network 权限", "Plugin does not declare network permission")));
        }

        Map<String, Object> params = body == null ? Map.of() : body;
        try {
            Object result = switch (operation) {
                case "status" -> bidLeadService.status(userId);
                case "search" -> bidLeadService.search(userId, BidLeadService.queryFromMap(params));
                case "detail" -> {
                    String leadId = params.get("leadId") instanceof String s ? s.trim()
                            : (params.get("id") instanceof String s ? s.trim() : "");
                    if (leadId.isEmpty()) {
                        throw new IllegalArgumentException(LangText.of("缺少标讯 ID（leadId）", "leadId is required"));
                    }
                    yield bidLeadService.detail(userId, leadId);
                }
                default -> throw new UnsupportedOperationException(operation);
            };
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("code", 0);
            out.put("data", result);
            return ResponseEntity.ok(out);
        } catch (UnsupportedOperationException e) {
            return ResponseEntity.badRequest()
                    .body(error("unknown_operation", LangText.of("不支持的标讯操作: ", "Unsupported bid-leads operation: ") + operation));
        } catch (PluginMcpException e) {
            HttpStatus status = HttpStatus.resolve(e.status());
            return ResponseEntity.status(status != null ? status : HttpStatus.BAD_REQUEST)
                    .body(error(e.code(), e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(error("invalid_params", e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.PRECONDITION_FAILED).body(error("bid_leads_unavailable", e.getMessage()));
        }
    }

    private static Map<String, Object> error(String errorCode, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 1);
        out.put("errorCode", errorCode);
        out.put("message", message);
        return out;
    }
}
