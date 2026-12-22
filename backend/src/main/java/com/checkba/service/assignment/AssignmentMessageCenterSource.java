// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.model.entity.Project;
import com.checkba.repository.AssistantAssignmentRepository;
import com.checkba.repository.AssistantAssignmentRunRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LangText;
import com.checkba.service.messagecenter.MessageCenterSource;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 交办回报进消息中心「待处理」（dev-board#2509）：每次结束的运行一条，只给创建人。
 * pending = 待处理，done = 已接受，cancelled = 已忽略。读不会替律师做任何决定。
 */
@Component
public class AssignmentMessageCenterSource implements MessageCenterSource {

    static final String ID = "assignment";

    private final AssistantAssignmentRunRepository runs;
    private final AssistantAssignmentRepository assignments;
    private final ProjectRepository projects;
    private final AssignmentService service;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public AssignmentMessageCenterSource(AssistantAssignmentRunRepository runs, AssistantAssignmentRepository assignments,
                                         ProjectRepository projects, AssignmentService service) {
        this(runs, assignments, projects, service, Clock.systemDefaultZone());
    }

    AssignmentMessageCenterSource(AssistantAssignmentRunRepository runs, AssistantAssignmentRepository assignments,
                                  ProjectRepository projects, AssignmentService service, Clock clock) {
        this.runs = runs;
        this.assignments = assignments;
        this.projects = projects;
        this.service = service;
        this.clock = clock;
    }

    @Override public String id() { return ID; }
    @Override public boolean localOnly() { return true; }

    @Override
    public Snapshot list(Long userId, int limit) {
        List<Entry> rows = new ArrayList<>();
        Map<Long, Boolean> access = new HashMap<>();
        Map<Long, AssistantAssignment> owners = new HashMap<>();
        Map<Long, String> assistants = new HashMap<>();
        for (AssistantAssignmentRun r : runs.findByUserIdAndStatusInOrderByFinishedAtDesc(userId, AssignmentService.TERMINAL)) {
            if (!access.computeIfAbsent(r.getProjectId(), p -> service.canUse(p, userId))) continue;
            AssistantAssignment a = owners.computeIfAbsent(r.getAssignmentId(), id -> assignments.findById(id).orElse(null));
            // 没有归属的也只查一次：computeIfAbsent 不缓存 null，用空串占位
            String assistant = a == null ? "" : assistants.computeIfAbsent(a.getId(),
                    id -> java.util.Objects.requireNonNullElse(service.assistantNameOf(a), ""));
            rows.add(entry(r, a, assistant));
        }
        long unread = rows.stream().filter(e -> !e.read()).count();
        long pending = rows.stream().filter(e -> "pending".equals(e.actionState())).count();
        long attention = rows.stream().filter(e -> !e.read() || "pending".equals(e.actionState())).count();
        return new Snapshot(rows.stream().limit(limit).toList(), unread, pending, List.of(), rows.size() > limit, attention);
    }

    @Override
    public void markRead(Long userId, String itemId) {
        AssistantAssignmentRun r = service.requireOwnEntry(parse(itemId), userId);
        runs.markRead(r.getId(), LocalDateTime.now(clock));
    }

    @Override
    public Map<String, Object> target(Long userId, String itemId) {
        AssistantAssignmentRun r = service.requireOwnEntry(parse(itemId), userId);
        return target(r);
    }

    private Entry entry(AssistantAssignmentRun r, AssistantAssignment a, String assistant) {
        String projectName = projects.findById(r.getProjectId()).map(Project::getName).orElse("");
        // 条目标题用这次运行自己的标题（如「被告答辩状摘要与风险清单」），没有才退回交办的标题；
        // 交办的标题另放在 target.assignmentTitle，前端拼「来自 交办 · …」
        // 失败的回报标题说什么没成（dev-board#2509 G），交办名字只在「来自」行（target.assignmentTitle）
        String title = AssistantAssignmentRun.FAILED.equals(r.getStatus())
                ? AssignmentTexts.failureHeading(r.getFailureCode(), r.getFailureMessage())
                : r.getTitle() != null && !r.getTitle().isBlank() ? r.getTitle()
                : a == null ? AssignmentTexts.sourceName() : a.getTitle();
        Instant created = instant(r.getFinishedAt() == null ? r.getQueuedAt() : r.getFinishedAt());
        String kind = AssistantAssignmentRun.FAILED.equals(r.getStatus()) ? KIND_FAILED : KIND_REPORT;
        return new Entry(String.valueOf(r.getId()), ID, AssignmentTexts.sourceName(), kind,
                title, service.entryBody(r), r.getProjectId(), "local-project:" + r.getProjectId(), projectName,
                created, instant(r.getReadAt()), actionState(r.getDecision()), target(r, a, assistant));
    }

    static String actionState(String decision) {
        if (AssistantAssignmentRun.ACCEPTED.equals(decision)) return "done";
        if (AssistantAssignmentRun.IGNORED.equals(decision)) return "cancelled";
        return "pending";
    }

    private static Map<String, Object> target(AssistantAssignmentRun r) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("kind", "assignment");
        t.put("projectId", r.getProjectId());
        t.put("recordId", String.valueOf(r.getId()));
        return t;
    }

    private static Map<String, Object> target(AssistantAssignmentRun r, AssistantAssignment a, String assistant) {
        Map<String, Object> t = target(r);
        String label = AssignmentService.triggerLabel(r, a);
        if (label != null && !label.isBlank()) t.put(TRIGGER_LABEL, label);
        // 「没能读取」的回报：前端据此把同一批的提示收成一条（拍摄走查）
        if (AssignmentTexts.UNREADABLE.equals(r.getFailureCode())) t.put(FAILURE_CODE, AssignmentTexts.UNREADABLE);
        if (a != null && a.getTitle() != null && !a.getTitle().isBlank()) {
            t.put(ASSIGNMENT_TITLE, a.getTitle().replaceAll("[\\r\\n]+", " ").strip());
        }
        if (!assistant.isBlank()) t.put(ASSISTANT_NAME, assistant);
        return t;
    }

    /** 交办归属的助理（dev-board#2588），在 target 内。 */
    public static final String ASSISTANT_NAME = "assistantName";
    /** 条目载荷里交办标题的字段（target 内）：消息中心的目标白名单已放行。 */
    public static final String ASSIGNMENT_TITLE = "assignmentTitle";
    /** 触发说明（「鉴定申请书.docx 等 3 个文件」「每天 09:00」），在 target 内。 */
    public static final String TRIGGER_LABEL = "triggerLabel";
    /** 失败代码（目前只给 UNREADABLE），在 target 内。 */
    public static final String FAILURE_CODE = "failureCode";
    public static final String KIND_REPORT = "ASSIGNMENT_REPORT";
    public static final String KIND_FAILED = "ASSIGNMENT_FAILED";

    private Instant instant(LocalDateTime t) {
        return t == null ? null : t.atZone(clock.getZone()).toInstant();
    }

    private static Long parse(String itemId) {
        if (itemId == null || !itemId.matches("[1-9][0-9]{0,18}")) {
            throw new IllegalArgumentException(LangText.of("这条回报不存在", "This report doesn't exist"));
        }
        return Long.valueOf(itemId);
    }
}
