// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.service.LangText;
import com.checkba.service.clientagent.ClientAgentBuilderService;
import com.checkba.service.clientagent.ClientAgentPublishedCopy;
import com.checkba.service.clientagent.ClientAgentService;
import com.checkba.util.LogSafe;
import com.checkba.version.CloudSyncService;
import com.checkba.version.VersionException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * Desktop builder of the client Q&A agent (dev-board#1896): draft, vault folders, test chat, and the lawyer's
 * calls to the case server (publish, pause, delete, to-dos), forwarded with the case library's device token.
 * Desktop (local mode) only.
 */
@RestController
@RequestMapping("/api/client-agent-builder")
public class ClientAgentBuilderController {

    private static final Logger log = LoggerFactory.getLogger(ClientAgentBuilderController.class);
    private final ClientAgentBuilderService builder;
    private final ObjectMapper json = new ObjectMapper();

    @Value("${security.local-mode:false}")
    private boolean localMode;

    public ClientAgentBuilderController(ClientAgentBuilderService builder) { this.builder = builder; }

    @GetMapping("/folders")
    public ResponseEntity<Map<String, Object>> folders(@RequestHeader(value = "X-Session-Id", required = false) String session) throws Exception {
        user(session);
        return ok(builder.folders());
    }

    /** Draft, whether the case is in the case library, and the published agent's state there. */
    @GetMapping("/projects/{projectId}")
    public ResponseEntity<Map<String, Object>> project(@PathVariable Long projectId, @RequestHeader(value = "X-Session-Id", required = false) String session) {
        lawyer(projectId, session);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("draft", builder.draft(projectId));
        boolean linked = builder.linked(projectId);
        out.put("linked", linked);
        if (linked) {
            try {
                CloudSyncService.RawResponse r = builder.remote(projectId, "GET", "", null);
                Map<String, Object> body = parse(r);
                if (r.status() == 200 && body.get("data") instanceof Map<?, ?> data) out.put("remote", data);
                else if (r.status() == 404) out.put("remoteError", "unsupported");
                else out.put("remoteError", Objects.toString(body.get("message"), "HTTP " + r.status()));
            } catch (RuntimeException | java.io.IOException unreachable) {
                out.put("remoteError", "unreachable");
            }
        }
        return ok(out);
    }

    @PutMapping("/projects/{projectId}/draft")
    public ResponseEntity<Map<String, Object>> saveDraft(@PathVariable Long projectId, @RequestBody(required = false) Map<String, Object> body,
                                                         @RequestHeader(value = "X-Session-Id", required = false) String session) throws Exception {
        lawyer(projectId, session);
        return ok(builder.saveDraft(projectId, body == null ? Map.of() : body));
    }

    @PostMapping("/projects/{projectId}/test")
    public ResponseEntity<Map<String, Object>> test(@PathVariable Long projectId, @RequestBody(required = false) Map<String, Object> body,
                                                    @RequestHeader(value = "X-Session-Id", required = false) String session) throws Exception {
        Long userId = lawyer(projectId, session);
        return ok(builder.test(userId, body == null ? Map.of() : body));
    }

    @PostMapping("/projects/{projectId}/publish")
    public ResponseEntity<Map<String, Object>> publish(@PathVariable Long projectId, @RequestBody(required = false) Map<String, Object> body,
                                                       @RequestHeader(value = "X-Session-Id", required = false) String session) throws Exception {
        lawyer(projectId, session);
        return relay(builder.publish(projectId, body == null ? Map.of() : body));
    }

    /** How far the notes have moved on from the version clients see, compared on this computer only (dev-board#3010). */
    @GetMapping("/projects/{projectId}/updates")
    public ResponseEntity<Map<String, Object>> updates(@PathVariable Long projectId, @RequestParam(defaultValue = "0") long agentId, @RequestParam(defaultValue = "0") long version,
                                                       @RequestHeader(value = "X-Session-Id", required = false) String session) throws Exception {
        lawyer(projectId, session);
        ClientAgentPublishedCopy.Changes c = builder.changesSince(projectId, agentId, version);
        return ok(c == null ? Map.of("known", false) : Map.of("known", true, "updates", c.updates(), "blocked", c.blocked(), "unreadable", c.unreadable()));
    }

    @PostMapping("/projects/{projectId}/status")
    public ResponseEntity<Map<String, Object>> status(@PathVariable Long projectId, @RequestBody(required = false) Map<String, Object> body,
                                                      @RequestHeader(value = "X-Session-Id", required = false) String session) throws Exception {
        lawyer(projectId, session);
        return relay(builder.remote(projectId, "POST", "/status", body == null ? Map.of() : body));
    }

    @PostMapping("/projects/{projectId}/limit")
    public ResponseEntity<Map<String, Object>> limit(@PathVariable Long projectId, @RequestBody(required = false) Map<String, Object> body,
                                                     @RequestHeader(value = "X-Session-Id", required = false) String session) throws Exception {
        lawyer(projectId, session);
        return relay(builder.remote(projectId, "POST", "/limit", body == null ? Map.of() : body));
    }

    @DeleteMapping("/projects/{projectId}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable Long projectId, @RequestHeader(value = "X-Session-Id", required = false) String session) throws Exception {
        lawyer(projectId, session);
        return relay(builder.delete(projectId));
    }

    @GetMapping("/projects/{projectId}/escalations")
    public ResponseEntity<Map<String, Object>> escalations(@PathVariable Long projectId, @RequestHeader(value = "X-Session-Id", required = false) String session) throws Exception {
        lawyer(projectId, session);
        return relay(builder.remote(projectId, "GET", "/escalations", null));
    }

    @PostMapping("/projects/{projectId}/escalations/{id}/resolve")
    public ResponseEntity<Map<String, Object>> resolve(@PathVariable Long projectId, @PathVariable Long id, @RequestBody(required = false) Map<String, Object> body,
                                                       @RequestHeader(value = "X-Session-Id", required = false) String session) throws Exception {
        lawyer(projectId, session);
        if (id == null || id < 1) throw new IllegalArgumentException(LangText.of("待办不存在", "To-do not found"));
        Object reply = body == null ? null : body.get("reply");
        return relay(builder.remote(projectId, "POST", "/escalations/" + id + "/resolve", Map.of("reply", reply instanceof String s ? s : "")));
    }

    // ------------------------------------------------------------------ plumbing

    private Long user(String session) {
        if (!localMode) throw new NotHere();
        Long userId = AuthController.getUserIdFromSession(session);
        if (userId == null) throw new IllegalArgumentException(LangText.of("请先登录", "Please sign in"));
        return userId;
    }

    private Long lawyer(Long projectId, String session) {
        Long userId = user(session);
        builder.requireLawyer(projectId, userId);
        return userId;
    }

    static class NotHere extends RuntimeException {}

    private Map<String, Object> parse(CloudSyncService.RawResponse r) {
        try { return json.readValue(r.body(), new TypeReference<Map<String, Object>>() {}); }
        catch (Exception e) { return Map.of(); }
    }

    /** The case server's answer, status and JSON kept (its 400/403 messages are for the lawyer); 404 = not deployed there yet. */
    private ResponseEntity<Map<String, Object>> relay(CloudSyncService.RawResponse r) {
        Map<String, Object> body = parse(r);
        if (r.status() == 404 && body.isEmpty())
            return error(HttpStatus.BAD_GATEWAY, "unsupported", LangText.of("案件库尚未支持客户问答助手，请等待服务更新", "The case library doesn't support the client Q&A assistant yet; please wait for the service update"));
        if (body.isEmpty()) return error(HttpStatus.BAD_GATEWAY, "unreachable", LangText.of("案件库暂时无法连接，请稍后再试", "The case library can't be reached right now; please try again later"));
        return ResponseEntity.status(r.status()).body(body);
    }

    private static ResponseEntity<Map<String, Object>> ok(Object data) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 0);
        out.put("data", data);
        return ResponseEntity.ok(out);
    }

    private static ResponseEntity<Map<String, Object>> error(HttpStatus status, String reason, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", status.value());
        out.put("reason", reason);
        out.put("message", message);
        return ResponseEntity.status(status).body(out);
    }

    @ExceptionHandler(NotHere.class)
    public ResponseEntity<Map<String, Object>> onNotHere() { return ResponseEntity.notFound().build(); }

    @ExceptionHandler(ClientAgentService.Forbidden.class)
    public ResponseEntity<Map<String, Object>> onForbidden(ClientAgentService.Forbidden e) {
        return error(HttpStatus.FORBIDDEN, "forbidden", e.getMessage());
    }

    @ExceptionHandler(VersionException.class)
    public ResponseEntity<Map<String, Object>> onVersion(VersionException e) {
        return error(HttpStatus.CONFLICT, "not_linked", e.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> onBadRequest(IllegalArgumentException e) {
        return error(HttpStatus.BAD_REQUEST, "invalid", e.getMessage());
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, Object>> onUnreachable(IllegalStateException e) {
        log.warn("client agent builder: {}", LogSafe.why(e));
        return error(HttpStatus.BAD_GATEWAY, "unreachable", LangText.of("案件库暂时无法连接，请稍后再试", "The case library can't be reached right now; please try again later"));
    }
}
