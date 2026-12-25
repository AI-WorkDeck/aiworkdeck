// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.service.LangText;
import com.checkba.service.ai.CloudAiConsentService;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.function.LongFunction;

/** 桌面端：云端功能用 AI 的单独同意（dev-board#2650）。GET → {state, answer}；POST 同意；DELETE 不同意。只在本机注册。 */
@RestController
@RequestMapping("/api/ai/cloud-consent")
@RequiredArgsConstructor
@ConditionalOnProperty(name = "security.local-mode", havingValue = "true")
public class CloudAiConsentController {

    private final CloudAiConsentService consent;

    @GetMapping
    public ResponseEntity<?> status(@RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return with(sessionId, consent::status);
    }

    @PostMapping
    public ResponseEntity<?> agree(@RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return with(sessionId, user -> consent.answer(user, true));
    }

    @DeleteMapping
    public ResponseEntity<?> decline(@RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return with(sessionId, user -> consent.answer(user, false));
    }

    private ResponseEntity<?> with(String sessionId, LongFunction<CloudAiConsentService.Status> action) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) return ResponseEntity.status(401).body(LangText.of("请先登录", "Please sign in first"));
        return ResponseEntity.ok(consent.view(action.apply(userId)));
    }
}
