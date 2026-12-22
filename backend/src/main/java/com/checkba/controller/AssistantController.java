// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.exception.UnauthorizedException;
import com.checkba.service.LangText;
import com.checkba.service.assignment.AssignmentCost;
import com.checkba.service.assistant.AssistantFiles;
import com.checkba.service.assistant.AssistantService;
import com.checkba.service.assistant.AssistantTemplates;
import com.checkba.service.mobile.MobileAssignmentInboxService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 助理（dev-board#2588），契约见 docs/superpowers/specs/2026-12-22-assistants-api-contract.md。只有本人看得到自己的助理
 * （别人的一律 404）；与交办一样只在桌面端注册。
 */
@RestController
@RequestMapping("/api/assistants")
@ConditionalOnProperty(name = "security.local-mode", havingValue = "true")
public class AssistantController {

    private final AssistantService assistants;
    private final MobileAssignmentInboxService inbox;
    private final AssignmentCost cost;
    private final AssistantFiles files;

    public AssistantController(AssistantService assistants, MobileAssignmentInboxService inbox, AssignmentCost cost,
                               AssistantFiles files) {
        this.assistants = assistants;
        this.inbox = inbox;
        this.cost = cost;
        this.files = files;
    }

    private static Long requireUser(String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) throw new UnauthorizedException(LangText.of("请先登录", "Please sign in"));
        return userId;
    }

    private static ResponseEntity<Map<String, Object>> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", 0);
        body.put("data", data);
        return ResponseEntity.ok(body);
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> list(@RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Map<String, Object> view = assistants.listView(requireUser(sessionId));
        cost.refreshRecentAsync();
        return ok(view);
    }

    @GetMapping("/templates")
    public ResponseEntity<Map<String, Object>> templates(@RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        requireUser(sessionId);
        return ok(AssistantTemplates.list());
    }

    /** body: {name, avatar?, templateKey?, persona?, coversAll?, projectIds?} */
    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@RequestBody(required = false) Map<String, Object> body,
                                                      @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireUser(sessionId);
        Map<String, Object> b = body == null ? Map.of() : body;
        Long id = assistants.create(userId, text(b, "name"), text(b, "avatar"), text(b, "templateKey"), text(b, "persona"),
                flag(b, "coversAll"), ids(b, "projectIds")).getId();
        return ok(assistants.detailView(userId, id));
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> detail(@PathVariable Long id,
                                                      @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return ok(assistants.detailView(requireUser(sessionId), id));
    }

    /** body: {name?, avatar?, persona?} */
    @PutMapping("/{id}")
    public ResponseEntity<Map<String, Object>> update(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body,
                                                      @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireUser(sessionId);
        Map<String, Object> b = body == null ? Map.of() : body;
        assistants.update(userId, id, text(b, "name"), text(b, "avatar"), text(b, "persona"));
        return ok(assistants.detailView(userId, id));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable Long id,
                                                      @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return ok(Map.of("movedAssignments", assistants.delete(requireUser(sessionId), id)));
    }

    @GetMapping("/{id}/matters")
    public ResponseEntity<Map<String, Object>> matters(@PathVariable Long id,
                                                       @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return ok(assistants.mattersView(requireUser(sessionId), id));
    }

    /** body: {coversAll, projectIds} */
    @PutMapping("/{id}/matters")
    public ResponseEntity<Map<String, Object>> setMatters(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body,
                                                          @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireUser(sessionId);
        Map<String, Object> b = body == null ? Map.of() : body;
        return ok(assistants.setMatters(userId, id, flag(b, "coversAll"), ids(b, "projectIds")));
    }

    @GetMapping("/{id}/memories")
    public ResponseEntity<Map<String, Object>> memories(@PathVariable Long id,
                                                        @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        assistants.requireOwn(requireUser(sessionId), id);
        return ok(assistants.memories(id).stream().map(AssistantService::memoryView).toList());
    }

    /** body: {text} */
    @PostMapping("/{id}/memories")
    public ResponseEntity<Map<String, Object>> addMemory(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body,
                                                         @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireUser(sessionId);
        return ok(AssistantService.memoryView(assistants.addMemory(userId, id, body == null ? null : text(body, "text"), null)));
    }

    /** body: {text} */
    @PutMapping("/{id}/memories/{memoryId}")
    public ResponseEntity<Map<String, Object>> updateMemory(@PathVariable Long id, @PathVariable Long memoryId,
                                                            @RequestBody(required = false) Map<String, Object> body,
                                                            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireUser(sessionId);
        return ok(AssistantService.memoryView(
                assistants.updateMemory(userId, id, memoryId, body == null ? null : text(body, "text"))));
    }

    @DeleteMapping("/{id}/memories/{memoryId}")
    public ResponseEntity<Map<String, Object>> deleteMemory(@PathVariable Long id, @PathVariable Long memoryId,
                                                            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        assistants.deleteMemory(requireUser(sessionId), id, memoryId);
        return ok(Map.of());
    }

    @GetMapping("/{id}/assignments")
    public ResponseEntity<Map<String, Object>> assignments(@PathVariable Long id,
                                                           @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        List<Map<String, Object>> rows = assistants.assignmentsView(requireUser(sessionId), id);
        cost.refreshRecentAsync();
        return ok(rows);
    }

    @GetMapping("/{id}/entries")
    public ResponseEntity<Map<String, Object>> entries(@PathVariable Long id, @RequestParam(required = false) String status,
                                                       @RequestParam(required = false) Integer limit,
                                                       @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireUser(sessionId);
        assistants.requireOwn(userId, id);
        return ok(inbox.listForAssistant(userId, id, status, limit));
    }

    /** 律师在界面上亲手把助理写的一份文件存进案件（不是模型能调用的工具）。body: {projectId} */
    @PostMapping("/{id}/files/{fileId}/save-to-matter")
    public ResponseEntity<Map<String, Object>> saveToMatter(@PathVariable Long id, @PathVariable Long fileId,
                                                            @RequestBody(required = false) Map<String, Object> body,
                                                            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireUser(sessionId);
        return ok(files.saveToMatter(userId, id, fileId, body == null ? null : optionalId(body.get("projectId"))));
    }

    // ---------------------------------------------------------------- body fields

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException(LangText.of("请求参数错误", "Invalid request parameters"));
    }

    private static String text(Map<String, Object> body, String key) {
        Object v = body.get(key);
        if (v == null) return null;
        if (v instanceof String s) return s;
        throw invalid();
    }

    private static Boolean flag(Map<String, Object> body, String key) {
        Object v = body.get(key);
        if (v == null) return null;
        if (v instanceof Boolean f) return f;
        throw invalid();
    }

    private static List<Long> ids(Map<String, Object> body, String key) {
        Object v = body.get(key);
        if (v == null) return null;
        if (!(v instanceof List<?> list)) throw invalid();
        List<Long> out = new ArrayList<>();
        for (Object item : list) {
            Long id = optionalId(item);
            if (id == null) throw invalid();
            out.add(id);
        }
        return out;
    }

    /** 请求体里的一个 id：没有为 null，不是整数就拒绝。 */
    static Long optionalId(Object v) {
        if (v == null) return null;
        if (v instanceof Integer || v instanceof Long) return ((Number) v).longValue();
        if (v instanceof String s) {
            try {
                return Long.valueOf(s.strip());
            } catch (NumberFormatException e) {
                throw invalid();
            }
        }
        throw invalid();
    }
}
