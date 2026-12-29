// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.exception.UnauthorizedException;
import com.checkba.service.LangText;
import com.checkba.service.mobile.MobileWorkbenchRelayService;
import com.checkba.service.mobile.PhoneReply;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.DeferredResult;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 远程工作台的云端入口（dev-board#1918），只在云端注册。一个接口：电脑编号、动作、参数都在正文里，不进访问日志的网址。
 * 失败为 200 + {@code {code:1, kind, message}}（{@code RemoteAccessException}）；未登录 4010。
 */
@RestController
@RequestMapping("/api/mobile/workbench")
@ConditionalOnProperty(name = "security.local-mode", havingValue = "false", matchIfMissing = true)
public class MobileWorkbenchController {

    private final MobileWorkbenchRelayService relay;

    public MobileWorkbenchController(MobileWorkbenchRelayService relay) {
        this.relay = relay;
    }

    /** body: {deviceId, action, params} */
    @PostMapping("/call")
    public DeferredResult<Map<String, Object>> call(@RequestBody(required = false) Map<String, Object> body,
                                                    @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) throw new UnauthorizedException(LangText.of("请先登录", "Please sign in first"));
        Map<String, Object> given = body == null ? Map.of() : body;
        return PhoneReply.of(relay.call(userId,
                given.get("deviceId") instanceof String d ? d : null,
                given.get("action") instanceof String a ? a : null,
                given.get("params") instanceof Map<?, ?> p ? p : Map.of()), data -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("code", 0);
            out.put("message", null);
            out.put("data", data);
            return out;
        });
    }
}
