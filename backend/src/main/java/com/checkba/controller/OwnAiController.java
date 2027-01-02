// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.model.entity.User;
import com.checkba.repository.UserRepository;
import com.checkba.service.AdminAccessService;
import com.checkba.service.LangText;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ai.own.ConversationAiAccountService;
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

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ConversationAiAccountService conversationAccounts;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ProjectAiMessageService messageService;

    void setConversationAccountServicesForTest(ConversationAiAccountService conversationAccounts,
                                               ProjectAiMessageService messageService) {
        this.conversationAccounts = conversationAccounts;
        this.messageService = messageService;
    }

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

    public record PlanAutocompleteRequest(Boolean enabled) {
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
            @RequestBody(required = false) Map<String, Object> body) {
        if (requireAdmin(sessionId) == null) return forbidden();
        if (body == null || !body.containsKey("provider")) {
            return badRequest(OwnAiSelection.REASON_UNKNOWN_PROVIDER,
                    LangText.of("请明确指定要切换的 AI 账户类型", "Specify the target AI provider explicitly"));
        }
        Object rawProvider = body.get("provider");
        // Only an explicit null means Official AI; a blank string must not switch who pays.
        if (rawProvider != null && !(rawProvider instanceof String s && !s.isBlank())) {
            return badRequest(OwnAiSelection.REASON_UNKNOWN_PROVIDER,
                    LangText.of("不支持的 AI 账户类型", "Unsupported AI provider"));
        }
        try {
            return ok(selection.setActive((String) rawProvider));
        } catch (OwnAiSelection.SelectionException e) {
            return badRequest(e.reason(), e.getMessage());
        }
    }

    ResponseEntity<Map<String, Object>> setActive(String sessionId, ActiveRequest request) {
        if (request == null) {
            return setActive(sessionId, (Map<String, Object>) null);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("provider", request.provider());
        return setActive(sessionId, body);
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

    @PutMapping("/plan-autocomplete")
    public ResponseEntity<Map<String, Object>> setPlanAutocomplete(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            @RequestBody(required = false) PlanAutocompleteRequest request) {
        if (requireAdmin(sessionId) == null) return forbidden();
        return ok(selection.setPlanAutocompleteEnabled(request != null && Boolean.TRUE.equals(request.enabled())));
    }

    @GetMapping("/conversations/{conversationId}")
    public ResponseEntity<Map<String, Object>> conversationAccount(
            @PathVariable("conversationId") String conversationId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        User admin = requireAdmin(sessionId);
        if (admin == null) return forbidden();
        if (messageService != null && !messageService.canUseConversation(conversationId, admin.getId())) {
            return forbidden();
        }
        if (conversationAccounts == null) {
            return okData(new ConversationAiAccountService.ConversationAccountView(
                    conversationId, false, null, selection.globalRawActive().isEmpty() ? null : selection.globalRawActive(), true, null));
        }
        return okData(conversationAccounts.getForConversation(conversationId));
    }

    @PutMapping("/conversations/{conversationId}")
    public ResponseEntity<Map<String, Object>> setConversationAccount(
            @PathVariable("conversationId") String conversationId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            @RequestBody(required = false) Map<String, Object> body) {
        User admin = requireAdmin(sessionId);
        if (admin == null) return forbidden();
        if (messageService != null && !messageService.canUseConversation(conversationId, admin.getId())) {
            return forbidden();
        }
        if (conversationAccounts == null) {
            return badRequest(OwnAiSelection.REASON_NOT_READY,
                    LangText.of("个人 AI 账户正在准备中，请稍后重试", "Your AI accounts are still loading; retry shortly"));
        }
        if (body == null || !body.containsKey("provider")) {
            return badRequest(OwnAiSelection.REASON_UNKNOWN_PROVIDER,
                    LangText.of("请明确指定要切换的 AI 账户类型", "Specify the target AI provider explicitly"));
        }
        Object rawProvider = body.get("provider");
        // Only an explicit null means Official AI; a blank string must not switch who pays.
        if (rawProvider != null && !(rawProvider instanceof String s && !s.isBlank())) {
            return badRequest(OwnAiSelection.REASON_UNKNOWN_PROVIDER,
                    LangText.of("不支持的 AI 账户类型", "Unsupported AI provider"));
        }
        try {
            return okData(conversationAccounts.setForConversation(conversationId, admin.getId(), (String) rawProvider));
        } catch (OwnAiSelection.SelectionException e) {
            return badRequest(e.reason(), e.getMessage());
        } catch (IllegalArgumentException e) {
            return badRequest(OwnAiSelection.REASON_UNKNOWN_PROVIDER, e.getMessage());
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
        return okData(data);
    }

    private static ResponseEntity<Map<String, Object>> okData(Object data) {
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
