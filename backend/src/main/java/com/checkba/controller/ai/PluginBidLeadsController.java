// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.service.LangText;
import com.checkba.service.ai.PluginService;
import com.checkba.service.ai.mcp.PluginMcpException;
import com.checkba.service.bidleads.BidLeadService;
import com.checkba.service.platform.GatewayException;
import com.checkba.service.platform.PaidCallScope;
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
 * Works in global (project-less) plugin views. Translates {@link GatewayException} cleanly into structured
 * {@code { code: 1, errorCode, message }} responses without returning 500 or session-clearing 401/auth-failure copy.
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
        String priceShown = params.get("priceShown") instanceof String s ? s : null;
        // The account the price on screen belonged to: any other account may not pay for this call.
        String revision = params.get("connectionRevision") instanceof String s ? s : null;
        try {
            Object result = switch (operation) {
                case "status" -> bidLeadService.status(userId);
                case "search" -> PaidCallScope.call(bidLeadService.payerSeen(userId, revision),
                        () -> bidLeadService.search(userId, BidLeadService.queryFromMap(params), priceShown));
                case "detail" -> {
                    String leadId = params.get("leadId") instanceof String s ? s.trim()
                            : (params.get("id") instanceof String s ? s.trim() : "");
                    if (leadId.isEmpty()) {
                        throw new IllegalArgumentException(LangText.of("缺少标讯编号", "leadId is required"));
                    }
                    yield PaidCallScope.call(bidLeadService.payerSeen(userId, revision),
                            () -> bidLeadService.detail(userId, leadId, priceShown));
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
        } catch (GatewayException e) {
            return mapGatewayException(e);
        } catch (PluginMcpException e) {
            HttpStatus status = HttpStatus.resolve(e.status());
            return ResponseEntity.status(status != null && status != HttpStatus.UNAUTHORIZED ? status : HttpStatus.BAD_REQUEST)
                    .body(error(e.code(), safeBusinessMessage(e.getMessage())));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(error("invalid_params", safeBusinessMessage(e.getMessage())));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(error("SERVICE_DISABLED", safeBusinessMessage(e.getMessage())));
        }
    }

    /**
     * Maps {@link GatewayException} into structured error responses that NEVER trigger 500s or frontend
     * session-expiry logouts (never emits HTTP 401 or phrases like "登录失效"/"未授权"/"请重新登录").
     */
    private static ResponseEntity<Map<String, Object>> mapGatewayException(GatewayException e) {
        if (e.isMaintenance()) {
            Map<String, Object> body = error("MAINTENANCE", e.getMessage());
            body.put("reason", e.getReason());
            com.checkba.service.ServerMaintenance.addUntil(body, e.getReason());
            return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
        }
        GatewayException.Kind kind = e.getKind() == null ? GatewayException.Kind.UPSTREAM_FAILED : e.getKind();
        return switch (kind) {
            case NOT_CONNECTED, UNAUTHORIZED -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(error("NOT_CONNECTED", LangText.branded(
                            "连接 [[brand]] 账号后即可使用标讯服务。",
                            "Connect your [[brand]] account to use bid-lead search.")));
            case NO_CREDITS -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(error("NO_CREDITS", e.userHint()));
            case SERVICE_DISABLED -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(error("SERVICE_DISABLED", LangText.of(
                            "标讯服务当前暂未开放，请稍后再试。",
                            "Bid-lead search is not available yet. Please try again later.")));
            case BUDGET_EXCEEDED -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(error("BUDGET_EXCEEDED", LangText.of(
                            "本次检索已达到您设定的消费上限，调整后可继续。",
                            "This search has reached your spending cap. Adjust the limit to continue.")));
            case BAD_REQUEST -> ResponseEntity.badRequest()
                    .body(error("BAD_REQUEST", safeBusinessMessage(e.getMessage())));
            case UPSTREAM_FAILED, GATEWAY_UNREACHABLE, MALFORMED -> ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(error("UPSTREAM_FAILED", LangText.of(
                            "标讯服务暂时不可用，请稍后重试。",
                            "Bid-lead service is temporarily unavailable. Please try again later.")));
        };
    }

    private static String safeBusinessMessage(String raw) {
        if (raw == null || raw.isBlank()) {
            return LangText.of("标讯服务暂时不可用，请稍后重试。", "Bid-lead service is temporarily unavailable. Please try again later.");
        }
        String lower = raw.toLowerCase();
        if (raw.contains("未授权") || raw.contains("登录失效") || raw.contains("请重新登录")
                || lower.contains("unauthorized") || lower.contains("mcp") || lower.contains("token") || lower.contains("gateway")) {
            return LangText.of("标讯服务暂时不可用，请稍后重试。", "Bid-lead service is temporarily unavailable. Please try again later.");
        }
        return raw;
    }

    private static Map<String, Object> error(String errorCode, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 1);
        out.put("errorCode", errorCode);
        out.put("message", message);
        return out;
    }
}
