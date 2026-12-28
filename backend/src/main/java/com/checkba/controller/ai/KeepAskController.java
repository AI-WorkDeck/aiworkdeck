// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.service.ai.keep.KeepAskService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/ai/keep")
@ConditionalOnProperty(name = "security.local-mode", havingValue = "true")
public class KeepAskController {
    private final KeepAskService service;

    public KeepAskController(KeepAskService service) {
        this.service = service;
    }

    public record Save(List<KeepAskService.Choice> lines, boolean allMatters) {}

    public record Undo(List<KeepAskService.Saved> saved) {}

    /** 刚答完的这一轮要不要问、问哪几条；没有要问的为 {@code {}}。 */
    @PostMapping("/{conversationId}")
    public Object ask(@PathVariable String conversationId, @RequestHeader(value = "X-Session-Id", required = false) String session) {
        KeepAskService.Question question = service.question(AuthController.getUserIdFromSession(session), conversationId);
        return question == null ? Map.of() : question;
    }

    @PostMapping("/{conversationId}/save")
    public KeepAskService.Result save(@PathVariable String conversationId, @RequestBody Save body,
                                      @RequestHeader(value = "X-Session-Id", required = false) String session) {
        return service.save(AuthController.getUserIdFromSession(session), conversationId, body.lines(), body.allMatters());
    }

    @PostMapping("/{conversationId}/undo")
    public Map<String, Boolean> undo(@PathVariable String conversationId, @RequestBody Undo body,
                                     @RequestHeader(value = "X-Session-Id", required = false) String session) {
        service.undo(AuthController.getUserIdFromSession(session), conversationId, body.saved());
        return Map.of("ok", true);
    }
}
