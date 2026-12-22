// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.exception.UnauthorizedException;
import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.service.LangText;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ai.AgentInboxService;
import com.checkba.service.ai.AgentRunStateService;
import com.checkba.service.ai.SseEmitterService;
import com.checkba.service.ai.tools.AssignmentTools;
import com.checkba.service.assignment.AssignmentConfirmation;
import com.checkba.service.assignment.AssignmentCost;
import com.checkba.service.assignment.AssignmentDraft;
import com.checkba.service.assignment.AssignmentService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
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
    private AgentInboxService inboxService;
    private ProjectAiMessageService messageService;
    private AgentRunStateService runStateService;
    private SseEmitterService sseEmitterService;

    public AssignmentController(AssignmentService assignments, AssignmentCost cost) {
        this.assignments = assignments;
        this.cost = cost;
    }

    @Autowired(required = false)
    public void setConfirmCardDeps(AgentInboxService inboxService,
                                   ProjectAiMessageService messageService,
                                   AgentRunStateService runStateService,
                                   SseEmitterService sseEmitterService) {
        this.inboxService = inboxService;
        this.messageService = messageService;
        this.runStateService = runStateService;
        this.sseEmitterService = sseEmitterService;
    }

    private com.checkba.service.assistant.AssignmentTargets targets;

    @Autowired(required = false)
    public void setTargets(com.checkba.service.assistant.AssignmentTargets targets) {
        this.targets = targets;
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

    /** 查找指定文件对应的待处理交办回报（无匹配时返回 data:null；Round-5 P1 #4c）。 */
    @GetMapping("/api/projects/{projectId}/assignments/pending-entry")
    public ResponseEntity<Map<String, Object>> pendingEntryForFile(
            @PathVariable Long projectId,
            @RequestParam Long fileId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireUser(sessionId);
        assignments.requireProject(projectId, userId);
        return ok(assignments.pendingEntryForFile(projectId, userId, fileId).orElse(null));
    }

    /** body: {instruction?, capCents?, state?: ACTIVE | PAUSED, targetDate?: yyyy-MM-dd, leadDays?: int, targetLabel?: string,
     *  assistantId?: 转给另一个助理，它须负责该案件；与现在的归属相同则不算转交} */
    @PutMapping("/api/assignments/{id}")
    public ResponseEntity<Map<String, Object>> update(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body,
                                                      @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireUser(sessionId);
        Map<String, Object> b = body == null ? Map.of() : body;
        String instruction = b.get("instruction") instanceof String s ? s : null;
        Long capCents = toLong(b.get("capCents"));
        String state = b.get("state") instanceof String s ? s : null;
        LocalDate targetDate = null;
        if (b.containsKey("targetDate") && b.get("targetDate") != null) {
            String raw = String.valueOf(b.get("targetDate")).strip();
            if (!raw.isEmpty()) {
                targetDate = AssignmentDraft.parseDate(raw);
                if (targetDate == null) {
                    throw new IllegalArgumentException(LangText.of("目标日期格式无效", "Invalid target date"));
                }
            }
        }
        Integer leadDays = toInteger(b.get("leadDays"));
        String targetLabel = b.get("targetLabel") instanceof String s ? s : null;
        Long assistantId = AssistantController.optionalId(b.get("assistantId"));
        // 归属没变就不算转交：助理的负责范围后来收窄过，也照样能改这件交办的其他内容
        if (assistantId != null && assignments.belongsTo(id, userId, assistantId)) assistantId = null;
        // 先核对再改：目标助理不对时，同一次请求里的其他修改也不落库
        if (assistantId != null) assignments.requireTransferable(id, userId, assistantId);
        AssistantAssignment a = assignments.update(id, userId, instruction, capCents, state, targetDate, leadDays, targetLabel);
        if (assistantId != null) a = assignments.transfer(id, userId, assistantId);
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

    /** body: {decision: ACCEPTED | IGNORED | PENDING (idempotent undo on IGNORED)} */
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

    /**
     * 交办确认卡的确定性确认 / 取消（dev-board#2509 Round-2 P0）：
     * 零 LLM 调用、$0.00 额外费用、不触发版本脏标记，双击幂等。
     * body: {conversationId, projectId, questionId, decision: CONFIRM | CANCEL, modelId?}
     */
    @PostMapping("/api/assignments/confirm-card")
    public ResponseEntity<Map<String, Object>> confirmCard(@RequestBody(required = false) Map<String, Object> body,
                                                           @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireUser(sessionId);
        Map<String, Object> b = body == null ? Map.of() : body;
        String conversationId = b.get("conversationId") instanceof String s ? s.strip() : "";
        Long projectId = toLong(b.get("projectId"));
        String questionId = b.get("questionId") instanceof String s ? s.strip() : "";
        String decision = b.get("decision") instanceof String s ? s.strip().toUpperCase() : "";
        String modelId = b.get("modelId") instanceof String s && !s.isBlank() ? s.strip() : null;
        if (conversationId.isEmpty() || projectId == null || questionId.isEmpty()
                || (!"CONFIRM".equals(decision) && !"CANCEL".equals(decision))) {
            throw new IllegalArgumentException(LangText.of("确认参数不完整", "Confirmation parameters are incomplete"));
        }
        assignments.requireProject(projectId, userId);
        if (inboxService == null) {
            throw new IllegalStateException(LangText.of("确认服务未就绪", "Confirmation service is unavailable"));
        }
        if ("CANCEL".equals(decision)) {
            AgentInboxService.PendingCall pending = inboxService.takePendingCallByQuestionId(
                    conversationId, projectId, userId, questionId, AssignmentConfirmation.TOOL);
            if (pending == null) {
                Map<String, Object> already = new LinkedHashMap<>();
                already.put("status", "ALREADY_HANDLED");
                already.put("assignment", null);
                already.put("reply", null);
                return ok(already);
            }
            String reply = AssignmentTools.cancellationSentence();
            if (messageService != null) {
                messageService.saveMessage(String.valueOf(projectId), userId, conversationId, "ASSISTANT", reply);
            }
            if (runStateService != null) {
                runStateService.mark(conversationId, AgentRunStateService.RunStatus.FINISHED, projectId, userId);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "CANCELLED");
            out.put("assignment", null);
            out.put("reply", reply);
            out.put("decisionLabel", LangText.of("取消", "Cancel"));
            return ok(out);
        }
        // 与工具执行同一份判定（dev-board#2588）：助理对话里建到 matterId 那个案件、归这个助理
        com.checkba.service.assistant.AssignmentTargets.Target[] target = {null};
        AssistantAssignment created = inboxService.consumePendingCallByQuestionId(
                conversationId, projectId, userId, questionId, AssignmentConfirmation.TOOL,
                pending -> {
                    AssignmentDraft draft = AssignmentDraft.fromArgsJson(pending.argsJson()).validate();
                    target[0] = targets == null ? null : targets.resolve(pending.argsJson(), projectId, userId);
                    if (target[0] == null || !target[0].fromAssistant() && target[0].problem() == null) {
                        return assignments.create(draft, projectId, userId, conversationId, modelId, LangText.localeCode());
                    }
                    if (target[0].problem() != null) throw new IllegalArgumentException(target[0].problem());
                    return assignments.create(draft, target[0].projectId(), userId, conversationId, modelId,
                            LangText.localeCode(), target[0].assistantId());
                });
        if (created == null) {
            Map<String, Object> already = new LinkedHashMap<>();
            already.put("status", "ALREADY_HANDLED");
            already.put("assignment", null);
            already.put("reply", null);
            return ok(already);
        }
        String reply = AssignmentTools.confirmationSentence(created, target[0]);
        if (messageService != null) {
            messageService.saveMessage(String.valueOf(projectId), userId, conversationId, "ASSISTANT", reply);
        }
        if (runStateService != null) {
            runStateService.mark(conversationId, AgentRunStateService.RunStatus.FINISHED, projectId, userId);
        }
        if (sseEmitterService != null) {
            sseEmitterService.send(conversationId, "client_action",
                    "{\"action\":\"assignment_changed\",\"projectId\":"
                            + (target[0] == null ? projectId : target[0].projectId()) + "}");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "CONFIRMED");
        out.put("assignment", assignments.assignmentView(created));
        out.put("reply", reply);
        out.put("decisionLabel", LangText.of("确认", "Confirm"));
        return ok(out);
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

    private static Integer toInteger(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) {
            double d = n.doubleValue();
            if (d != Math.rint(d)) throw new IllegalArgumentException(LangText.of("提前天数无效", "Invalid lead days"));
            return n.intValue();
        }
        String s = String.valueOf(v).strip();
        if (s.isEmpty()) return null;
        try {
            return Integer.valueOf(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(LangText.of("提前天数无效", "Invalid lead days"));
        }
    }
}
