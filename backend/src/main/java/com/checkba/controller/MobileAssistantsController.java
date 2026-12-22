// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.exception.UnauthorizedException;
import com.checkba.service.LangText;
import com.checkba.service.mobile.MobileAssistantsRelayService;
import com.checkba.service.mobile.PhoneReply;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.DeferredResult;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 手机「助理」页（dev-board#2588）：列助理、看交办、与助理对话，实时转发给用户在线的电脑。
 * 失败为 200 + {@code {code:1, kind?, message}}（{@code MobileAssistantRelayException}）；未登录 4010。
 * deviceId 可选：用户有几台电脑时指明是哪一台（助理编号只在那台电脑上有意义）。
 */
@RestController
@RequestMapping("/api/mobile/assistants")
public class MobileAssistantsController {

    private static final int MAX_DEVICE_ID = 64;

    private final MobileAssistantsRelayService relay;

    public MobileAssistantsController(MobileAssistantsRelayService relay) {
        this.relay = relay;
    }

    @GetMapping
    public DeferredResult<Map<String, Object>> list(@RequestParam(value = "deviceId", required = false) String deviceId,
                                                    @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return call(sessionId, "ASSISTANTS", null, Map.of(), deviceId);
    }

    @GetMapping("/{id}/assignments")
    public DeferredResult<Map<String, Object>> tasks(@PathVariable("id") Long id,
                                                     @RequestParam(value = "deviceId", required = false) String deviceId,
                                                     @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return call(sessionId, "TASKS", id, Map.of(), deviceId);
    }

    @GetMapping("/{id}/chat")
    public DeferredResult<Map<String, Object>> history(@PathVariable("id") Long id,
                                                       @RequestParam(value = "conversationId", required = false) String conversationId,
                                                       @RequestParam(value = "after", required = false) String after,
                                                       @RequestParam(value = "deviceId", required = false) String deviceId,
                                                       @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Map<String, Object> params = new HashMap<>();
        params.put("conversationId", conversationId);
        params.put("after", after);
        return call(sessionId, "CHAT_HISTORY", id, params, deviceId);
    }

    /** body: {requestId, conversationId?, text, deviceId?}；同一 requestId 重发不产生第二条。 */
    @PostMapping("/{id}/chat")
    public DeferredResult<Map<String, Object>> send(@PathVariable("id") Long id, @RequestBody(required = false) Map<String, Object> body,
                                                    @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return post(sessionId, "CHAT_SEND", id, body);
    }

    /** body: {conversationId, questionId, optionId, deviceId?} */
    @PostMapping("/{id}/chat/answer")
    public DeferredResult<Map<String, Object>> answer(@PathVariable("id") Long id, @RequestBody(required = false) Map<String, Object> body,
                                                      @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return post(sessionId, "CHAT_ANSWER", id, body);
    }

    /** body: {conversationId, deviceId?} */
    @PostMapping("/{id}/chat/stop")
    public DeferredResult<Map<String, Object>> stop(@PathVariable("id") Long id, @RequestBody(required = false) Map<String, Object> body,
                                                    @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return post(sessionId, "CHAT_STOP", id, body);
    }

    private DeferredResult<Map<String, Object>> post(String sessionId, String action, Long id, Map<String, Object> body) {
        Map<String, Object> params = body == null ? Map.of() : body;
        return call(sessionId, action, id, params, params.get("deviceId") instanceof String s ? s : null);
    }

    private DeferredResult<Map<String, Object>> call(String sessionId, String action, Long id, Map<String, Object> given, String deviceId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) throw new UnauthorizedException(LangText.of("请先登录", "Please sign in first"));
        if (deviceId != null && deviceId.strip().length() > MAX_DEVICE_ID) {
            throw new IllegalArgumentException(LangText.of("设备标识无效", "Invalid device id"));
        }
        Map<String, Object> params = new HashMap<>(given);
        params.put("assistantId", id);
        return PhoneReply.of(relay.call(userId, action, params, deviceId), data -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("code", 0);
            out.put("message", null);
            out.put("data", data);
            return out;
        });
    }
}
