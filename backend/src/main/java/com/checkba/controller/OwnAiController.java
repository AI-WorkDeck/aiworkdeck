// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.model.entity.User;
import com.checkba.repository.UserRepository;
import com.checkba.service.AdminAccessService;
import com.checkba.service.LangText;
import com.checkba.service.ai.own.OwnAiSelection;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Settings API for selecting the user's own AI account and its models (desktop local-mode only).
 *
 * <p>Returns 404 when {@code security.local-mode} is not {@code true}. Never accepts or returns API keys.
 */
@RestController
@RequestMapping("/api/ai/own-account")
@ConditionalOnProperty(name = "security.local-mode", havingValue = "true")
public class OwnAiController {

    private final OwnAiSelection selection;
    private final UserRepository userRepository;
    private final AdminAccessService adminAccessService;
    private final java.util.function.Function<String, Long> sessionResolver;

    @org.springframework.beans.factory.annotation.Autowired
    public OwnAiController(OwnAiSelection selection,
                           UserRepository userRepository,
                           AdminAccessService adminAccessService) {
        this(selection, userRepository, adminAccessService, AuthController::getUserIdFromSession);
    }

    OwnAiController(OwnAiSelection selection,
                    UserRepository userRepository,
                    AdminAccessService adminAccessService,
                    java.util.function.Function<String, Long> sessionResolver) {
        this.selection = selection;
        this.userRepository = userRepository;
        this.adminAccessService = adminAccessService;
        this.sessionResolver = sessionResolver;
    }

    public record ActiveRequest(String provider) {
    }

    public record ModelsRequest(String model, String auxModel) {
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> status(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (requireAdmin(sessionId) == null) return forbidden();
        return ok(selection.snapshot());
    }

    @PutMapping("/active")
    public ResponseEntity<Map<String, Object>> setActive(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            @RequestBody(required = false) ActiveRequest request) {
        if (requireAdmin(sessionId) == null) return forbidden();
        try {
            return ok(selection.setActive(request == null ? null : request.provider()));
        } catch (OwnAiSelection.SelectionException e) {
            return badRequest(e.reason(), e.getMessage());
        }
    }

    @PutMapping("/{provider}/models")
    public ResponseEntity<Map<String, Object>> setModels(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            @PathVariable("provider") String provider,
            @RequestBody(required = false) ModelsRequest request) {
        if (requireAdmin(sessionId) == null) return forbidden();
        try {
            return ok(selection.setModels(
                    provider,
                    request == null ? null : request.model(),
                    request == null ? null : request.auxModel()));
        } catch (OwnAiSelection.SelectionException e) {
            return badRequest(e.reason(), e.getMessage());
        }
    }

    private User requireAdmin(String sessionId) {
        Long userId = sessionResolver.apply(sessionId);
        if (userId == null) return null;
        return userRepository.findById(userId)
                .filter(adminAccessService::isAdmin)
                .orElse(null);
    }

    private static ResponseEntity<Map<String, Object>> ok(OwnAiSelection.Snapshot data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", 0);
        body.put("data", data);
        return ResponseEntity.ok(body);
    }

    private static ResponseEntity<Map<String, Object>> badRequest(String reason, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", 1);
        body.put("message", message);
        body.put("reason", reason);
        return ResponseEntity.badRequest().body(body);
    }

    private static ResponseEntity<Map<String, Object>> forbidden() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", 1);
        body.put("message", LangText.of("仅管理员可访问此接口", "Admin access only"));
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(body);
    }
}
