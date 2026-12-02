// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.service.LangText;
import com.checkba.service.ocr.OcrCloudConsent;
import com.checkba.service.ocr.OcrRoutingService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * The user's answer to the in-chat cloud OCR prompt for AI reads (dev-board#1901): allow once, always allow
 * (saved as the 扫描件识别 preference, same versioned notice as Settings), or skip. Choices come only from an
 * authenticated UI request, never from model tool parameters.
 */
@RestController
@RequestMapping("/api/ocr/consent")
public class OcrConsentController {
    private final OcrCloudConsent consent;
    private final OcrRoutingService routing;

    public OcrConsentController(OcrCloudConsent consent, OcrRoutingService routing) {
        this.consent = consent;
        this.routing = routing;
    }

    @PostMapping("/choice")
    public Map<String, Object> choose(@RequestHeader(value = "X-Session-Id", required = false) String session,
                                      @RequestBody JsonNode body) {
        Long user = AuthController.getUserIdFromSession(session);
        if (user == null) throw new IllegalArgumentException(LangText.of("未登录", "Not signed in"));
        String choice = body.path("choice").asText();
        String conversation = body.path("conversationId").asText();
        String decision = body.path("decisionId").asText();
        if (OcrCloudConsent.CHOICE_ALWAYS.equals(choice)) {
            String version = body.path("version").asText();
            if (!OcrRoutingService.VERSION.equals(version)) throw new IllegalArgumentException(LangText.of(
                    "识别说明已更新，请重新确认", "OCR notice has been updated; please confirm again"));
            // Validate the decision before saving, so a stale or foreign card cannot change the preference.
            consent.choose(user, conversation, decision, choice);
            routing.savePreference(user, "cloud", version);
        } else {
            consent.choose(user, conversation, decision, choice);
        }
        return Map.of("code", 0, "data", Map.of("accepted", true));
    }
}
