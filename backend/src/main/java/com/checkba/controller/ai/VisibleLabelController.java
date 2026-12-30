// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.service.LangText;
import com.checkba.service.aigc.VisibleLabelService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.function.Function;

/** The visible label on copied and exported answers (dev-board#3062); see {@link VisibleLabelService}. */
@RestController
@RequestMapping("/api/ai/visible-label")
public class VisibleLabelController {

    private final VisibleLabelService labels;

    public VisibleLabelController(VisibleLabelService labels) {
        this.labels = labels;
    }

    public record Answer(Boolean off, String termsVersion) {}
    public record Copied(String conversationId, Boolean labelled) {}

    @GetMapping
    public ResponseEntity<?> status(@RequestParam(required = false) String conversationId,
                                    @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return signedIn(sessionId, userId -> ResponseEntity.ok(labels.status(conversationId)));
    }

    @PutMapping
    public ResponseEntity<?> answer(@RequestBody Answer answer, @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return signedIn(sessionId, userId -> answer.off() != null && labels.answer(answer.off(), answer.termsVersion())
                ? ResponseEntity.ok(labels.status(null))
                : ResponseEntity.status(409).body(LangText.of("条款已更新或账户已更换，请再选一次", "The terms or the account changed. Please choose again.")));
    }

    /** Stays on this computer. */
    @PostMapping("/copied")
    public ResponseEntity<?> copied(@RequestBody Copied copied, @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return signedIn(sessionId, userId -> {
            labels.copied(userId, copied.conversationId(), Boolean.TRUE.equals(copied.labelled()));
            return ResponseEntity.noContent().build();
        });
    }

    private static ResponseEntity<?> signedIn(String sessionId, Function<Long, ResponseEntity<?>> action) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        return userId == null ? ResponseEntity.status(401).body(LangText.of("请先登录", "Please sign in first")) : action.apply(userId);
    }
}
