// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.AssistantAssignmentRepository;
import com.checkba.repository.AssistantAssignmentRunRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LangText;
import com.checkba.service.ProjectMemberService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 交办的增删改查、暂停与恢复、回报的接受 / 忽略 / 重试（dev-board#2509）。
 * 只有创建人看得到、改得了自己的交办与回报，并且要求此刻仍能读这个项目、不是客户。
 */
@Service
public class AssignmentService {

    static final Set<String> TERMINAL = Set.of(AssistantAssignmentRun.SUCCEEDED, AssistantAssignmentRun.FAILED);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final AssistantAssignmentRepository assignments;
    private final AssistantAssignmentRunRepository runs;
    private final ProjectMemberService members;
    private final ProjectRepository projects;
    private final ProjectFileRepository files;
    private final AssignmentCost cost;
    private final Clock clock;

    @Autowired
    public AssignmentService(AssistantAssignmentRepository assignments, AssistantAssignmentRunRepository runs,
                             ProjectMemberService members, ProjectRepository projects, ProjectFileRepository files,
                             AssignmentCost cost) {
        this(assignments, runs, members, projects, files, cost, Clock.systemDefaultZone());
    }

    AssignmentService(AssistantAssignmentRepository assignments, AssistantAssignmentRunRepository runs,
                      ProjectMemberService members, ProjectRepository projects, ProjectFileRepository files,
                      AssignmentCost cost, Clock clock) {
        this.assignments = assignments;
        this.runs = runs;
        this.members = members;
        this.projects = projects;
        this.files = files;
        this.cost = cost;
        this.clock = clock;
    }

    private LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    // ---------------------------------------------------------------- access

    public boolean canUse(Long projectId, Long userId) {
        return projectId != null && userId != null && members.hasReadPermission(projectId, userId)
                && !members.isClient(projectId, userId);
    }

    public void requireProject(Long projectId, Long userId) {
        if (!canUse(projectId, userId)) {
            throw new IllegalArgumentException(LangText.of("无权查看该项目", "You don't have access to this project"));
        }
    }

    public AssistantAssignment requireOwn(Long id, Long userId) {
        AssistantAssignment a = id == null ? null : assignments.findById(id).orElse(null);
        if (a == null || AssistantAssignment.DELETED.equals(a.getState()) || !Objects.equals(a.getUserId(), userId)
                || !canUse(a.getProjectId(), userId)) {
            throw new IllegalArgumentException(LangText.of("这件交办不存在，或你无权查看", "This standing instruction doesn't exist, or you can't see it"));
        }
        return a;
    }

    public AssistantAssignmentRun requireOwnEntry(Long runId, Long userId) {
        AssistantAssignmentRun r = runId == null ? null : runs.findById(runId).orElse(null);
        if (r == null || !Objects.equals(r.getUserId(), userId) || !canUse(r.getProjectId(), userId)) {
            throw new IllegalArgumentException(LangText.of("这条回报不存在，或你无权查看", "This report doesn't exist, or you can't see it"));
        }
        return r;
    }

    // ---------------------------------------------------------------- create / edit

    /** 工具确认后建交办。appLanguage 是此刻的界面语言，之后每次运行都按它出提示与文件。 */
    public AssistantAssignment create(AssignmentDraft draft, Long projectId, Long userId, String conversationId,
                                      String modelId, String appLanguage) {
        requireProject(projectId, userId);
        AssignmentDraft d = draft.validate();
        LocalDateTime now = now();
        AssistantAssignment a = new AssistantAssignment();
        a.setProjectId(projectId);
        a.setUserId(userId);
        a.setTitle(d.title());
        a.setInstruction(d.instruction());
        a.setTriggerType(d.triggerType());
        a.setFrequency(d.frequency());
        a.setDayOfWeek(d.dayOfWeek());
        a.setTimeOfDay(d.timeOfDay());
        a.setState(AssistantAssignment.ACTIVE);
        String currency = cost.accountCurrency();
        a.setCapCurrency(currency);
        a.setCapCents(cost.defaultCapCents(currency));
        a.setModelId(modelId);
        a.setAppLanguage(appLanguage);
        a.setSourceConversationId(conversationId);
        a.setActivatedAt(now);
        a.setCreatedAt(now);
        a.setUpdatedAt(now);
        a.setNextFireAt(AssignmentSchedule.nextAfter(a, now));
        return assignments.save(a);
    }

    public List<AssistantAssignment> list(Long projectId, Long userId) {
        requireProject(projectId, userId);
        return assignments.findByProjectIdAndUserIdAndStateNotOrderByCreatedAtDesc(projectId, userId, AssistantAssignment.DELETED);
    }

    /** 改说明、上限、状态（ACTIVE / PAUSED）。 */
    public AssistantAssignment update(Long id, Long userId, String instruction, Long capCents, String state) {
        AssistantAssignment a = requireOwn(id, userId);
        LocalDateTime now = now();
        if (instruction != null) {
            String i = instruction.strip();
            if (i.isEmpty() || i.length() > AssignmentDraft.MAX_INSTRUCTION) {
                throw new IllegalArgumentException(LangText.of("交办内容不能为空，也不能超过 2000 字",
                        "The instruction can't be empty or longer than 2,000 characters"));
            }
            a.setInstruction(i);
        }
        if (capCents != null) {
            if (capCents < 100 || capCents > 1_000_000) {
                throw new IllegalArgumentException(LangText.of("每月上限须在 1 到 10000 之间", "The monthly limit must be between 1 and 10,000"));
            }
            a.setCapCents(capCents);
            // 调高上限后，因上限暂停的交办自动恢复
            if (AssistantAssignment.PAUSED.equals(a.getState()) && AssignmentTexts.CAP.equals(a.getPausedReason())
                    && state == null && cost.monthSpent(a, now).cents() < capCents) {
                resume(a, now);
            }
        }
        if (state != null) {
            if (AssistantAssignment.PAUSED.equals(state)) {
                if (!AssistantAssignment.PAUSED.equals(a.getState())) pause(a, AssignmentTexts.USER, now);
            } else if (AssistantAssignment.ACTIVE.equals(state)) {
                if (AssistantAssignment.PAUSED.equals(a.getState())) {
                    if (AssignmentTexts.CAP.equals(a.getPausedReason()) && cost.monthSpent(a, now).cents() >= a.getCapCents()) {
                        throw new IllegalArgumentException(LangText.of("本月上限已到。调高上限后再恢复。",
                                "This month's limit is reached. Raise the limit to resume."));
                    }
                    resume(a, now);
                }
            } else {
                throw new IllegalArgumentException(LangText.of("状态无效", "Invalid state"));
            }
        }
        a.setUpdatedAt(now);
        return assignments.save(a);
    }

    /** 删除交办；已有回报保留，还没开始的运行一并撤掉。 */
    public void delete(Long id, Long userId) {
        AssistantAssignment a = requireOwn(id, userId);
        a.setState(AssistantAssignment.DELETED);
        a.setNextFireAt(null);
        a.setUpdatedAt(now());
        assignments.save(a);
        runs.deleteAll(runs.findByAssignmentIdAndStatus(a.getId(), AssistantAssignmentRun.QUEUED));
    }

    void pause(AssistantAssignment a, String reason, LocalDateTime now) {
        a.setState(AssistantAssignment.PAUSED);
        a.setPausedReason(reason);
        a.setPausedAt(now);
        a.setUpdatedAt(now);
    }

    /** 恢复：新文件只看恢复之后进来的；定时从现在起算下一次，暂停期间错过的不补。 */
    void resume(AssistantAssignment a, LocalDateTime now) {
        a.setState(AssistantAssignment.ACTIVE);
        a.setPausedReason(null);
        a.setPausedAt(null);
        if (AssistantAssignment.NEW_FILE.equals(a.getTriggerType())) a.setActivatedAt(now);
        a.setNextFireAt(AssignmentSchedule.nextAfter(a, now));
        a.setUpdatedAt(now);
    }

    /** 因上限暂停、且已经进了新的月份的交办，自动恢复。返回恢复的条数。 */
    public int resumeCapPausedInNewMonth(LocalDateTime now) {
        int resumed = 0;
        for (AssistantAssignment a : assignments.findByStateAndPausedReason(AssistantAssignment.PAUSED, AssignmentTexts.CAP)) {
            LocalDateTime pausedAt = a.getPausedAt() == null ? a.getUpdatedAt() : a.getPausedAt();
            if (pausedAt != null && YearMonth.from(pausedAt).isBefore(YearMonth.from(now))) {
                resume(a, now);
                assignments.save(a);
                resumed++;
            }
        }
        return resumed;
    }

    // ---------------------------------------------------------------- entries

    public void decide(Long runId, Long userId, String decision) {
        AssistantAssignmentRun r = requireOwnEntry(runId, userId);
        if (!AssistantAssignmentRun.ACCEPTED.equals(decision) && !AssistantAssignmentRun.IGNORED.equals(decision)) {
            throw new IllegalArgumentException(LangText.of("处理方式无效", "Invalid decision"));
        }
        if (!TERMINAL.contains(r.getStatus())) {
            throw new IllegalArgumentException(LangText.of("这次运行还没结束", "This run hasn't finished yet"));
        }
        runs.updateDecision(r.getId(), decision);
        runs.markRead(r.getId(), now());
    }

    /** 重试失败的那次：旧回报标为已忽略，按同样的触发内容排一次新的。重复点只会有一次新的。 */
    public AssistantAssignmentRun retry(Long runId, Long userId) {
        AssistantAssignmentRun old = requireOwnEntry(runId, userId);
        AssistantAssignment a = assignments.findById(old.getAssignmentId()).orElse(null);
        if (!AssistantAssignmentRun.FAILED.equals(old.getStatus())) {
            throw new IllegalArgumentException(LangText.of("只有失败的那次可以重试", "Only a failed run can be retried"));
        }
        if (a == null || AssistantAssignment.DELETED.equals(a.getState())) {
            throw new IllegalArgumentException(LangText.of("这件交办已删除", "This standing instruction was deleted"));
        }
        String key = "retry:" + old.getId();
        var existing = runs.findByAssignmentIdAndIdempotencyKey(a.getId(), key);
        if (existing.isPresent()) return existing.get();
        AssistantAssignmentRun fresh = new AssistantAssignmentRun();
        fresh.setAssignmentId(a.getId());
        fresh.setProjectId(old.getProjectId());
        fresh.setUserId(old.getUserId());
        fresh.setIdempotencyKey(key);
        fresh.setTriggerType(old.getTriggerType());
        fresh.setTriggerDetail(old.getTriggerDetail());
        fresh.setStatus(AssistantAssignmentRun.QUEUED);
        fresh.setQueuedAt(now());
        try {
            fresh = runs.saveAndFlush(fresh);
        } catch (DataIntegrityViolationException race) {
            return runs.findByAssignmentIdAndIdempotencyKey(a.getId(), key).orElseThrow(() -> race);
        }
        runs.updateDecision(old.getId(), AssistantAssignmentRun.IGNORED);
        runs.markRead(old.getId(), now());
        return fresh;
    }

    public boolean canRetry(AssistantAssignmentRun r, AssistantAssignment a) {
        return AssistantAssignmentRun.FAILED.equals(r.getStatus())
                && !AssistantAssignmentRun.IGNORED.equals(r.getDecision())
                && a != null && !AssistantAssignment.DELETED.equals(a.getState());
    }

    // ---------------------------------------------------------------- views

    public Map<String, Object> assignmentView(AssistantAssignment a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", a.getId());
        m.put("projectId", a.getProjectId());
        m.put("title", a.getTitle());
        m.put("instruction", a.getInstruction());
        Map<String, Object> trigger = new LinkedHashMap<>();
        trigger.put("type", a.getTriggerType());
        trigger.put("frequency", a.getFrequency());
        trigger.put("dayOfWeek", a.getDayOfWeek());
        trigger.put("timeOfDay", a.getTimeOfDay());
        m.put("trigger", trigger);
        m.put("state", a.getState());
        m.put("pausedReason", a.getPausedReason());
        m.put("capCents", a.getCapCents());
        m.put("capCurrency", a.getCapCurrency());
        AssignmentCost.Money spent = cost.monthSpent(a, now());
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("cents", spent.cents());
        s.put("currency", spent.currency());
        s.put("pending", spent.pending());
        s.put("estimate", spent.estimate());
        m.put("spentMonth", s);
        m.put("lastRun", lastRun(a));
        m.put("nextFireAt", a.getNextFireAt());
        m.put("createdAt", a.getCreatedAt());
        return m;
    }

    private Map<String, Object> lastRun(AssistantAssignment a) {
        List<AssistantAssignmentRun> running = runs.findByAssignmentIdAndStatus(a.getId(), AssistantAssignmentRun.RUNNING);
        AssistantAssignmentRun r = !running.isEmpty() ? running.get(0)
                : runs.findFirstByAssignmentIdAndStatusInOrderByFinishedAtDesc(a.getId(), TERMINAL).orElse(null);
        if (r == null) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getId());
        m.put("status", r.getStatus());
        m.put("finishedAt", r.getFinishedAt());
        return m;
    }

    public Map<String, Object> entryView(AssistantAssignmentRun r) {
        AssistantAssignment a = assignments.findById(r.getAssignmentId()).orElse(null);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getId());
        m.put("assignmentId", r.getAssignmentId());
        m.put("assignmentTitle", a == null ? null : a.getTitle());
        m.put("assignmentState", a == null ? null : a.getState());
        m.put("assignmentPausedReason", a == null ? null : a.getPausedReason());
        m.put("projectId", r.getProjectId());
        m.put("projectName", projects.findById(r.getProjectId()).map(Project::getName).orElse(null));
        m.put("status", r.getStatus());
        m.put("decision", r.getDecision());
        m.put("did", r.getDid());
        m.put("needs", r.getNeeds());
        m.put("outputFile", outputFile(r));
        if (AssistantAssignmentRun.FAILED.equals(r.getStatus())) {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("code", r.getFailureCode());
            f.put("message", AssignmentTexts.failure(r.getFailureCode(), r.getFailureMessage()));
            m.put("failure", f);
        } else {
            m.put("failure", null);
        }
        m.put("pausedAssignment", Boolean.TRUE.equals(r.getPausedAssignment()));
        m.put("cost", AssignmentCost.view(r));
        m.put("trigger", triggerView(r));
        m.put("canRetry", canRetry(r, a));
        m.put("createdAt", r.getQueuedAt());
        m.put("finishedAt", r.getFinishedAt());
        return m;
    }

    private Map<String, Object> outputFile(AssistantAssignmentRun r) {
        if (r.getOutputFileId() == null) return null;
        ProjectFile f = files.findById(r.getOutputFileId()).orElse(null);
        if (f == null || Boolean.TRUE.equals(f.getIsDeleted())) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", f.getId());
        m.put("name", f.getName());
        return m;
    }

    static Map<String, Object> triggerView(AssistantAssignmentRun r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", r.getTriggerType());
        List<Map<String, Object>> list = new ArrayList<>();
        String scheduledFor = null;
        try {
            JsonNode detail = r.getTriggerDetail() == null ? null : JSON.readTree(r.getTriggerDetail());
            if (detail != null) {
                for (JsonNode f : detail.path("files")) {
                    Map<String, Object> file = new LinkedHashMap<>();
                    file.put("id", f.path("id").asLong());
                    file.put("name", f.path("name").asText(""));
                    list.add(file);
                }
                if (detail.hasNonNull("scheduledFor")) scheduledFor = detail.get("scheduledFor").asText();
            }
        } catch (Exception ignored) {
            // 坏的触发记录只影响展示
        }
        m.put("files", list);
        m.put("scheduledFor", scheduledFor);
        return m;
    }

    /** 回报里的那句话：成功是「做了什么」，失败是原因。 */
    public static String entryBody(AssistantAssignmentRun r) {
        if (AssistantAssignmentRun.FAILED.equals(r.getStatus())) {
            return AssignmentTexts.failure(r.getFailureCode(), r.getFailureMessage());
        }
        return r.getDid() == null ? "" : r.getDid();
    }

    AssignmentCost cost() {
        return cost;
    }
}
