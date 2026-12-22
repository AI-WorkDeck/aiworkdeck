// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.exception.UnauthorizedException;
import com.checkba.service.LangText;
import com.checkba.service.mobile.MobileAssignmentInboxService;
import com.checkba.service.mobile.MobileAssignmentRelayStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 手机端「待你决定」交办回报接口与桌面实时中转取件/回传接口（dev-board#2509 Slice 3）。
 *
 * <p>鉴权一律 {@code X-Session-Id}（未登录抛 {@link UnauthorizedException} → 200 + code 4010 信封）。
 * 业务校验失败（无权、终态 {@code ACCEPTED} 不可改）抛 {@link IllegalArgumentException}
 * → 全局处理器统一转 200 + {@code {code:1, message}}。桌面不在线时三条路由都回 code 0 加在线状态外壳，
 * 决定路由的 {@code entry} 为空 = 没有送到。
 */
@RestController
@RequestMapping("/api/mobile/assignments")
@Slf4j
public class MobileAssignmentInboxController {

    private static final int MAX_DEVICE_ID = 64;

    private final MobileAssignmentInboxService inbox;
    private final MobileAssignmentRelayStore relayStore;

    public MobileAssignmentInboxController(MobileAssignmentInboxService inbox,
                                           MobileAssignmentRelayStore relayStore) {
        this.inbox = inbox;
        this.relayStore = relayStore;
    }

    private static Long requireUser(String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new UnauthorizedException(LangText.of("请先登录", "Please sign in first"));
        }
        return userId;
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", 0);
        body.put("data", data);
        return body;
    }

    public Map<String, Object> listInbox(Long projectId, String status, String deviceId, Integer limit, String sessionId) {
        return listInbox(projectId, null, status, deviceId, limit, sessionId);
    }

    @GetMapping("/inbox")
    public Map<String, Object> listInbox(
            @RequestParam(value = "projectId", required = false) Long projectId,
            @RequestParam(value = "assistantId", required = false) Long assistantId,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "deviceId", required = false) String deviceId,
            @RequestParam(value = "limit", required = false) Integer limit,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireUser(sessionId);
        validateOptionalDeviceId(deviceId);
        return ok(inbox.listInbox(userId, projectId, assistantId, status, deviceId, limit));
    }

    @GetMapping("/inbox/{id}")
    public Map<String, Object> entry(
            @PathVariable("id") Long id,
            @RequestParam(value = "deviceId", required = false) String deviceId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireUser(sessionId);
        validateOptionalDeviceId(deviceId);
        return ok(inbox.getEntry(userId, id, deviceId));
    }

    /** body: {decision: "ACCEPTED" | "IGNORED" | "PENDING", deviceId?: string} */
    @PostMapping("/inbox/{id}/decision")
    public Map<String, Object> decide(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireUser(sessionId);
        Map<String, Object> payload = body == null ? Map.of() : body;
        String decision = payload.get("decision") instanceof String s ? s : null;
        String deviceId = payload.get("deviceId") instanceof String s ? s : null;
        validateOptionalDeviceId(deviceId);
        return ok(inbox.decide(userId, id, decision, deviceId));
    }

    // ==================== 桌面端实时中转取件 / 回传 ====================

    public Map<String, Object> takeRelayRequests(String deviceId, String sessionId) {
        return takeRelayRequests(deviceId, null, sessionId);
    }

    /** assistants：桌面是否处理助理动作（on / off，dev-board#2588）；旧版本不带。 */
    @GetMapping("/relay/requests")
    public Map<String, Object> takeRelayRequests(
            @RequestParam(value = "deviceId", required = false) String deviceId,
            @RequestParam(value = "assistants", required = false) String assistants,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireUser(sessionId);
        if (!validDeviceId(deviceId)) {
            throw new IllegalArgumentException(LangText.of("缺少设备标识", "Missing device id"));
        }
        List<Map<String, Object>> taken = relayStore.take(userId, deviceId, assistants);
        if (!taken.isEmpty()) {
            log.debug("桌面端取走交办手机中转请求 {} 条：deviceId={}", taken.size(), deviceId);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 0);
        out.put("requests", taken);
        return out;
    }

    @PostMapping("/relay/{id}/result")
    public ResponseEntity<Map<String, Object>> relayResult(
            @PathVariable("id") String id,
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireUser(sessionId);
        MobileAssignmentRelayStore.Outcome outcome = relayStore.complete(userId, id, body);
        log.debug("桌面端交办手机中转结果回传：id={}, ok={}, outcome={}",
                id, body == null ? null : body.get("ok"), outcome);
        return switch (outcome) {
            case FORBIDDEN -> ResponseEntity.status(403).body(Map.of("code", 1,
                    "message", LangText.of("无权访问该请求", "You do not have access to this request")));
            case STALE -> ResponseEntity.ok(Map.of("code", 0, "stale", true));
            case OK -> ResponseEntity.ok(Map.of("code", 0));
        };
    }

    private static boolean validDeviceId(String deviceId) {
        return deviceId != null && !deviceId.isBlank() && deviceId.length() <= MAX_DEVICE_ID;
    }

    private static void validateOptionalDeviceId(String deviceId) {
        if (deviceId != null && !deviceId.isBlank() && deviceId.strip().length() > MAX_DEVICE_ID) {
            throw new IllegalArgumentException(LangText.of("设备标识无效", "Invalid device id"));
        }
    }
}
