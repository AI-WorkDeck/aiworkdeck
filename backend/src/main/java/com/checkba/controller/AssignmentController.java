// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.exception.UnauthorizedException;
import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.service.LangText;
import com.checkba.service.assignment.AssignmentCost;
import com.checkba.service.assignment.AssignmentService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 交办列表与回报（dev-board#2509）。只有创建人看得到、改得了，并且要求此刻仍能读该项目、不是客户；
 * 权限不过抛 IllegalArgumentException，由 GlobalExceptionHandler 统一转 {code,message}；没登录抛
 * UnauthorizedException（code=4010，前端据此清会话）。交办只在桌面端，团队服务器 / 云端不注册这些接口。
 */
@RestController
@ConditionalOnProperty(name = "security.local-mode", havingValue = "true")
public class AssignmentController {

    private final AssignmentService assignments;
    private final AssignmentCost cost;

    public AssignmentController(AssignmentService assignments, AssignmentCost cost) {
        this.assignments = assignments;
        this.cost = cost;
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

    @GetMapping("/api/projects/{projectId}/assignments")
    public ResponseEntity<Map<String, Object>> list(@PathVariable Long projectId,
                                                    @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireUser(sessionId);
        List<Map<String, Object>> rows = assignments.list(projectId, userId).stream().map(assignments::assignmentView).toList();
        cost.refreshRecentAsync();
        return ok(rows);
    }

    /** body: {instruction?, capCents?, state?: ACTIVE | PAUSED} */
    @PutMapping("/api/assignments/{id}")
    public ResponseEntity<Map<String, Object>> update(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body,
                                                      @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireUser(sessionId);
        Map<String, Object> b = body == null ? Map.of() : body;
        String instruction = b.get("instruction") instanceof String s ? s : null;
        Long capCents = toLong(b.get("capCents"));
        String state = b.get("state") instanceof String s ? s : null;
        AssistantAssignment a = assignments.update(id, userId, instruction, capCents, state);
        return ok(assignments.assignmentView(a));
    }

    @DeleteMapping("/api/assignments/{id}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable Long id,
                                                      @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireUser(sessionId);
        assignments.delete(id, userId);
        return ok(Map.of("id", id, "deleted", true));
    }

    @GetMapping("/api/assignment-entries/{id}")
    public ResponseEntity<Map<String, Object>> entry(@PathVariable Long id,
                                                     @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireUser(sessionId);
        AssistantAssignmentRun r = assignments.requireOwnEntry(id, userId);
        if (AssistantAssignmentRun.COST_PENDING.equals(r.getCostState())) {
            try {
                cost.settle(r);
                r = assignments.requireOwnEntry(id, userId);
            } catch (RuntimeException ignored) {
                // 结算查不到就照旧显示「结算中」
            }
        }
        return ok(assignments.entryView(r));
    }

    /** body: {decision: ACCEPTED | IGNORED} */
    @PostMapping("/api/assignment-entries/{id}/decision")
    public ResponseEntity<Map<String, Object>> decide(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body,
                                                      @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireUser(sessionId);
        String decision = body != null && body.get("decision") instanceof String s ? s : null;
        assignments.decide(id, userId, decision);
        return ok(assignments.entryView(assignments.requireOwnEntry(id, userId)));
    }

    @PostMapping("/api/assignment-entries/{id}/retry")
    public ResponseEntity<Map<String, Object>> retry(@PathVariable Long id,
                                                     @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireUser(sessionId);
        AssistantAssignmentRun fresh = assignments.retry(id, userId);
        return ok(assignments.entryView(fresh));
    }

    private static Long toLong(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(String.valueOf(v).strip());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(LangText.of("每月上限无效", "Invalid monthly limit"));
        }
    }
}
