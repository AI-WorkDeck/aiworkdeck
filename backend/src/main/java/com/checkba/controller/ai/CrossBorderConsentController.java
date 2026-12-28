// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.service.LangText;
import com.checkba.service.account.MachineAccountGuard;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.CrossBorderConsentService;
import com.checkba.service.ai.PlatformAiChannel;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 平台 AI 跨境单独同意的就地征求：{@code GET/POST/DELETE /api/ai/cross-border-consent}。
 *
 * <p>判据与 {@link ChatModelFactory#crossBorderConsentRequired} 同一份（也就是运行时闸本身），
 * 前端据此在启动时、或对话被拦下时原地征求，用户不用跳去设置页。桌面本机记录与设置页勾选写同样的键；
 * 官方云后端上每个用户记自己那份（dev-board#2650），桌面给过的同意不带过来。
 * 本机那份是整台机器共用的：任何登录用户都能给予；server 模式下只有管理员能撤回，桌面端本机用户照常。
 */
@RestController
@RequestMapping("/api/ai")
@RequiredArgsConstructor
public class CrossBorderConsentController {

    private final ChatModelFactory chatModelFactory;
    private final CrossBorderConsentService crossBorderConsent;
    private final PlatformAiChannel platformAiChannel;
    private final MachineAccountGuard machineAccountGuard;

    @GetMapping("/cross-border-consent")
    public ResponseEntity<?> status(@RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) return ResponseEntity.status(401).body(LangText.of("请先登录", "Please sign in first"));
        return ResponseEntity.ok(view(userId));
    }

    private Map<String, Object> view(Long userId) {
        var mainland = chatModelFactory.mainlandChoice(userId);
        Map<String, Object> view = new java.util.LinkedHashMap<>(Map.of(
                "required", chatModelFactory.crossBorderConsentRequired(userId),
                "applies", crossBorderConsent.appliesToCurrentSite(),
                "consentAt", ownRecord(userId) ? crossBorderConsent.userConsentAtForDisplay(userId)
                        : crossBorderConsent.consentAtForDisplay(),
                "shared", !ownRecord(userId),
                "site", crossBorderConsent.currentSite(),
                "noticeVersion", CrossBorderConsentService.NOTICE_VERSION));
        if (ownRecord(userId)) {
            view.put("answer", crossBorderConsent.userAnswer(userId));
            view.put("answeredAt", crossBorderConsent.userAnsweredAt(userId));
            view.put("cloud", chatModelFactory.cloudConsentState(userId));
        }
        // 有名单时才有：界面据此换成「可能离开内地的模型」那一套说法，并给出「改用内地模型」
        if (mainland != null) view.put("mainlandModel", Map.of("id", mainland.id(), "name", mainland.name()));
        return view;
    }

    @PostMapping("/cross-border-consent")
    public ResponseEntity<?> accept(@RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) return ResponseEntity.status(401).body(LangText.of("请先登录", "Please sign in first"));
        if (ownRecord(userId)) crossBorderConsent.recordForUser(userId);
        else crossBorderConsent.record();
        return ResponseEntity.ok(view(userId));
    }

    /** 撤回同意：当场生效，不依赖设置页的「保存」。 */
    @DeleteMapping("/cross-border-consent")
    public ResponseEntity<?> withdraw(@RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) return ResponseEntity.status(401).body(LangText.of("请先登录", "Please sign in first"));
        if (ownRecord(userId)) {
            crossBorderConsent.withdrawForUser(userId);
        } else {
            machineAccountGuard.requireServerSettingScope(sessionId);
            crossBorderConsent.withdraw();
        }
        return ResponseEntity.ok(view(userId));
    }

    /** 云端用户只动自己那份；机器级那份属于本机连着的账户。 */
    private boolean ownRecord(Long userId) {
        return !platformAiChannel.usesMachineKey(userId);
    }
}
