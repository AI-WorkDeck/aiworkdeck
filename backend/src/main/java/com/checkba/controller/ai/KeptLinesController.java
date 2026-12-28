// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.service.ai.keep.KeptLinesService;
import com.checkba.service.ai.memory.document.MemoryDocumentException;
import com.checkba.service.LangText;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/** 「AI 记住的」页（dev-board#2816 第四步）；只有桌面端有。 */
@RestController
@RequestMapping("/api/ai/kept")
@ConditionalOnProperty(name = "security.local-mode", havingValue = "true")
public class KeptLinesController {
    private final KeptLinesService service;

    public KeptLinesController(KeptLinesService service) {
        this.service = service;
    }

    @GetMapping
    public KeptLinesService.Page page(@RequestParam(required = false) Long projectId, @RequestHeader(value = "X-Session-Id", required = false) String session) {
        return service.page(user(session), projectId);
    }

    @PostMapping("/edit")
    public KeptLinesService.Changed edit(@RequestBody KeptLinesService.Target body, @RequestHeader(value = "X-Session-Id", required = false) String session) {
        return service.edit(user(session), body);
    }

    @PostMapping("/move")
    public KeptLinesService.Changed move(@RequestBody KeptLinesService.Target body, @RequestHeader(value = "X-Session-Id", required = false) String session) {
        return service.move(user(session), body);
    }

    @PostMapping("/delete")
    public Map<String, Long> delete(@RequestBody KeptLinesService.Target body, @RequestHeader(value = "X-Session-Id", required = false) String session) {
        return Map.of("revision", service.delete(user(session), body));
    }

    @PostMapping("/restore")
    public KeptLinesService.Line restore(@RequestBody KeptLinesService.Target body, @RequestHeader(value = "X-Session-Id", required = false) String session) {
        return service.restore(user(session), body);
    }

    @ExceptionHandler(MemoryDocumentException.class)
    public ResponseEntity<Map<String, Object>> refused(MemoryDocumentException e) {
        return ResponseEntity.status(e.status()).body(Map.of("code", e.status(), "message", e.getMessage()));
    }

    /** 不接的话全局兜底会把它变成 200：页面要靠 409 知道别处改过。 */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> refused(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).body(Map.of("code", e.getStatusCode().value(), "message", LangText.of("没有改成，请重试", "Not changed. Please try again")));
    }

    private static Long user(String session) {
        return AuthController.getUserIdFromSession(session);
    }
}
