// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.exception.UnauthorizedException;
import com.checkba.service.LangText;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.CrossBorderConsentService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 手机端：云端功能（采集整理等）用 AI 的单独同意，dev-board#2650。GET → {state, answer}；POST 同意；DELETE 不同意。
 * 与桌面端、Office 插件同一份记录；state 见 {@link ChatModelFactory#cloudConsentState}。采集件本身照常保存，不受回答影响。
 */
@RestController
@RequestMapping("/api/mobile/ai-consent")
@RequiredArgsConstructor
public class MobileAiConsentController {

    private final CrossBorderConsentService consent;
    private final ChatModelFactory models;

    @GetMapping
    public Map<String, Object> status(@RequestHeader(value = "X-Session-Id", required = false) String session) {
        return view(user(session));
    }

    @PostMapping
    public Map<String, Object> agree(@RequestHeader(value = "X-Session-Id", required = false) String session) {
        Long user = user(session);
        consent.recordForUser(user);
        return view(user);
    }

    @DeleteMapping
    public Map<String, Object> decline(@RequestHeader(value = "X-Session-Id", required = false) String session) {
        Long user = user(session);
        consent.withdrawForUser(user);
        return view(user);
    }

    private Map<String, Object> view(Long user) {
        return Map.of("code", 0, "data", Map.of("state", models.cloudConsentState(user), "answer", consent.userAnswer(user)));
    }

    private static Long user(String session) {
        Long id = AuthController.getUserIdFromSession(session);
        if (id == null) throw new UnauthorizedException(LangText.of("请先登录", "Please sign in first"));
        return id;
    }
}
