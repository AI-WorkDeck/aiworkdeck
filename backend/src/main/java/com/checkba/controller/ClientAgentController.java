// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.service.LangText;
import com.checkba.service.clientagent.ClientAgentService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * Case-server endpoints of the client Q&A agent (dev-board#1896). Server mode only: a desktop (local-mode) backend
 * answers 404 here; its builder talks to these through {@code ClientAgentBuilderController}.
 *
 * <p>Two audiences with separate routes. {@code /api/projects/{id}/client-agent/**} and
 * {@code /api/client-agent/escalations/mine}, {@code /api/client-agent/notices/mine} are for the case's lawyers and refuse clients;
 * {@code /api/client-agent/portal/**} is for access-code clients and refuses everyone else
 * (see {@code ClientAgentRouteClassificationTest}).
 */
@RestController
public class ClientAgentController {

    private final ClientAgentService service;

    @Value("${security.local-mode:false}")
    private boolean localMode;

    public ClientAgentController(ClientAgentService service) { this.service = service; }

    // ------------------------------------------------------------------ lawyers

    @GetMapping("/api/projects/{projectId}/client-agent")
    public ResponseEntity<Map<String, Object>> get(@PathVariable Long projectId, @RequestHeader(value = "X-Session-Id", required = false) String session) {
        return ok(service.get(projectId, user(session)));
    }

    @PutMapping("/api/projects/{projectId}/client-agent")
    public ResponseEntity<Map<String, Object>> publish(@PathVariable Long projectId, @RequestBody(required = false) Map<String, Object> body,
                                                       @RequestHeader(value = "X-Session-Id", required = false) String session) {
        return ok(service.publish(projectId, user(session), body));
    }

    @PostMapping("/api/projects/{projectId}/client-agent/status")
    public ResponseEntity<Map<String, Object>> status(@PathVariable Long projectId, @RequestBody(required = false) Map<String, Object> body,
                                                      @RequestHeader(value = "X-Session-Id", required = false) String session) {
        return ok(service.setStatus(projectId, user(session), body == null ? null : Objects.toString(body.get("status"), null)));
    }

    @DeleteMapping("/api/projects/{projectId}/client-agent")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable Long projectId, @RequestHeader(value = "X-Session-Id", required = false) String session) {
        Long userId = user(session);
        service.delete(projectId, userId);
        return ok(Map.of("deleted", true));
    }

    @GetMapping("/api/projects/{projectId}/client-agent/escalations")
    public ResponseEntity<Map<String, Object>> escalations(@PathVariable Long projectId, @RequestHeader(value = "X-Session-Id", required = false) String session) {
        return ok(service.escalations(projectId, user(session)));
    }

    @PostMapping("/api/projects/{projectId}/client-agent/escalations/{id}/resolve")
    public ResponseEntity<Map<String, Object>> resolve(@PathVariable Long projectId, @PathVariable Long id, @RequestBody(required = false) Map<String, Object> body,
                                                       @RequestHeader(value = "X-Session-Id", required = false) String session) {
        Object reply = body == null ? null : body.get("reply");
        return ok(service.resolve(projectId, user(session), id, reply instanceof String s ? s : null));
    }

    @PostMapping("/api/projects/{projectId}/client-agent/escalations/{id}/read")
    public ResponseEntity<Map<String, Object>> read(@PathVariable Long projectId, @PathVariable Long id,
                                                    @RequestHeader(value = "X-Session-Id", required = false) String session) {
        service.markRead(projectId, user(session), id);
        return ok(Map.of("read", true));
    }

    @GetMapping("/api/client-agent/escalations/mine")
    public ResponseEntity<Map<String, Object>> mine(@RequestHeader(value = "X-Session-Id", required = false) String session) {
        return ok(service.mine(user(session)));
    }

    /** The monthly limit per client (dev-board#3010). */
    @PostMapping("/api/projects/{projectId}/client-agent/limit")
    public ResponseEntity<Map<String, Object>> limit(@PathVariable Long projectId, @RequestBody(required = false) Map<String, Object> body,
                                                     @RequestHeader(value = "X-Session-Id", required = false) String session) {
        return ok(service.setLimit(projectId, user(session), body == null ? null : body.get("monthlyCents")));
    }

    @GetMapping("/api/client-agent/notices/mine")
    public ResponseEntity<Map<String, Object>> notices(@RequestHeader(value = "X-Session-Id", required = false) String session) {
        return ok(service.notices(user(session)));
    }

    @PostMapping("/api/projects/{projectId}/client-agent/notices/{key}/read")
    public ResponseEntity<Map<String, Object>> noticeRead(@PathVariable Long projectId, @PathVariable String key,
                                                          @RequestHeader(value = "X-Session-Id", required = false) String session) {
        service.markNoticeRead(projectId, user(session), key);
        return ok(Map.of("read", true));
    }

    // ------------------------------------------------------------------ clients

    @GetMapping("/api/client-agent/portal")
    public ResponseEntity<Map<String, Object>> portal(@RequestHeader(value = "X-Session-Id", required = false) String session) {
        return ok(service.portal(user(session)));
    }

    @GetMapping("/api/client-agent/portal/messages")
    public ResponseEntity<Map<String, Object>> messages(@RequestParam(required = false) Long afterId, @RequestParam(required = false) List<Long> ids,
                                                        @RequestHeader(value = "X-Session-Id", required = false) String session) {
        Long userId = user(session);
        Map<String, Object> out = new LinkedHashMap<>(service.clientMessages(userId, afterId));
        if (ids != null && !ids.isEmpty()) out.put("updated", service.clientMessagesById(userId, ids));
        return ok(out);
    }

    @PostMapping("/api/client-agent/portal/ask")
    public ResponseEntity<Map<String, Object>> ask(@RequestBody(required = false) Map<String, Object> body,
                                                   @RequestHeader(value = "X-Session-Id", required = false) String session) {
        Object text = body == null ? null : body.get("text");
        Object key = body == null ? null : body.get("clientMessageId");
        Long userId = user(session);
        AuthController.personAsks(userId);
        return ok(service.ask(userId, text instanceof String s ? s : null, key instanceof String k ? k : null));
    }

    @PostMapping("/api/client-agent/portal/escalate")
    public ResponseEntity<Map<String, Object>> escalate(@RequestBody(required = false) Map<String, Object> body,
                                                        @RequestHeader(value = "X-Session-Id", required = false) String session) {
        Object id = body == null ? null : body.get("messageId");
        return ok(service.requestLawyer(user(session), id instanceof Number n ? n.longValue() : null));
    }

    // ------------------------------------------------------------------ plumbing

    private Long user(String session) {
        if (localMode) throw new NotHere();
        Long userId = AuthController.getUserIdFromSession(session);
        if (userId == null) throw new SignedOut();
        return userId;
    }

    static class NotHere extends RuntimeException {}
    static class SignedOut extends RuntimeException {}

    private static ResponseEntity<Map<String, Object>> ok(Object data) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 0);
        out.put("data", data);
        return ResponseEntity.ok(out);
    }

    private static ResponseEntity<Map<String, Object>> error(HttpStatus status, Map<String, Object> extra, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", status.value());
        out.put("message", message);
        out.putAll(extra);
        return ResponseEntity.status(status).body(out);
    }

    @ExceptionHandler(NotHere.class)
    public ResponseEntity<Map<String, Object>> onNotHere() { return ResponseEntity.notFound().build(); }

    @ExceptionHandler(SignedOut.class)
    public ResponseEntity<Map<String, Object>> onSignedOut() {
        return error(HttpStatus.UNAUTHORIZED, Map.of(), LangText.of("请先登录", "Please sign in"));
    }

    @ExceptionHandler(ClientAgentService.Forbidden.class)
    public ResponseEntity<Map<String, Object>> onForbidden(ClientAgentService.Forbidden e) {
        return error(HttpStatus.FORBIDDEN, Map.of(), e.getMessage());
    }

    @ExceptionHandler(ClientAgentService.ClientDenied.class)
    public ResponseEntity<Map<String, Object>> onClientDenied(ClientAgentService.ClientDenied e) {
        return error(HttpStatus.FORBIDDEN, Map.of("reason", e.reason()), e.getMessage());
    }

    @ExceptionHandler(ClientAgentService.Limited.class)
    public ResponseEntity<Map<String, Object>> onLimited(ClientAgentService.Limited e) {
        return error(HttpStatus.TOO_MANY_REQUESTS, Map.of("retryAfter", e.retrySeconds()), e.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> onBadRequest(IllegalArgumentException e) {
        return error(HttpStatus.BAD_REQUEST, Map.of(), e.getMessage());
    }
}
