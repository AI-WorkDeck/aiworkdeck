// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.ProjectTask;
import com.checkba.model.entity.UserAssistant;
import com.checkba.repository.AssistantAssignmentRepository;
import com.checkba.repository.AssistantAssignmentRunRepository;
import com.checkba.repository.AssistantAssignmentSeenFileRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.ProjectTaskRepository;
import com.checkba.service.LangText;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.assistant.AssistantService;
import com.checkba.service.revision.PendingRevisionService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDate;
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
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AssignmentService.class);

    static final Set<String> TERMINAL = Set.of(AssistantAssignmentRun.SUCCEEDED, AssistantAssignmentRun.FAILED);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final AssistantAssignmentRepository assignments;
    private final AssistantAssignmentRunRepository runs;
    private final ProjectMemberService members;
    private final ProjectRepository projects;
    private final ProjectFileRepository files;
    private final AssistantAssignmentSeenFileRepository seen;
    private final AssignmentCost cost;
    private final Clock clock;
    private ProjectTaskRepository projectTasks;
    private PendingRevisionService pendingRevisions;

    @Autowired(required = false)
    public void setProjectTasks(ProjectTaskRepository projectTasks) {
        this.projectTasks = projectTasks;
    }

    @Autowired(required = false)
    public void setPendingRevisions(PendingRevisionService pendingRevisions) {
        this.pendingRevisions = pendingRevisions;
    }

    /** 模型显示名的来源；为空（单测）时显示编号。 */
    private com.checkba.service.ai.ChatModelFactory models;

    @Autowired(required = false)
    public void setModels(com.checkba.service.ai.ChatModelFactory models) {
        this.models = models;
    }

    /** 归属的助理（dev-board#2588）。两个服务互相要用，这一侧惰性注入；为空（单测）时不写归属。 */
    private AssistantService assistants;

    @Autowired(required = false)
    public void setAssistants(@org.springframework.context.annotation.Lazy AssistantService assistants) {
        this.assistants = assistants;
    }

    @Autowired
    public AssignmentService(AssistantAssignmentRepository assignments, AssistantAssignmentRunRepository runs,
                             ProjectMemberService members, ProjectRepository projects, ProjectFileRepository files,
                             AssistantAssignmentSeenFileRepository seen, AssignmentCost cost) {
        this(assignments, runs, members, projects, files, seen, cost, Clock.systemDefaultZone());
    }

    AssignmentService(AssistantAssignmentRepository assignments, AssistantAssignmentRunRepository runs,
                      ProjectMemberService members, ProjectRepository projects, ProjectFileRepository files,
                      AssistantAssignmentSeenFileRepository seen, AssignmentCost cost, Clock clock) {
        this.seen = seen;
        this.assignments = assignments;
        this.runs = runs;
        this.members = members;
        this.projects = projects;
        this.files = files;
        this.cost = cost;
        this.clock = clock;
    }

    /** 截到毫秒：updatedAt 兼作乐观锁的比对值，存进库再读回来要一模一样。 */
    private LocalDateTime now() {
        return LocalDateTime.now(clock).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
    }

    // ---------------------------------------------------------------- access

    public boolean canUse(Long projectId, Long userId) {
        return projectId != null && userId != null && members.hasReadPermission(projectId, userId)
                && !members.isClient(projectId, userId);
    }

    /** 负责人已注销、还没有人接手的项目写不进结果，跑了也是白花钱。 */
    boolean hasOwner(Long projectId) {
        try {
            members.requireActiveOwner(projectId);
            return true;
        } catch (com.checkba.service.ProjectOwnershipGuard.OwnerlessProjectException e) {
            return false;
        }
    }

    public boolean canWrite(Long projectId, Long userId) {
        return members.hasWritePermission(projectId, userId);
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

    /** 查找当前项目中与指定文件对应的待处理交办回报（普通文件返回 empty；Round-5 P1 #4c）。 */
    public java.util.Optional<Map<String, Object>> pendingEntryForFile(Long projectId, Long userId, Long fileId) {
        if (projectId == null || userId == null || fileId == null || !canUse(projectId, userId)) {
            return java.util.Optional.empty();
        }
        return runs.findFirstByProjectIdAndUserIdAndOutputFileIdAndStatusAndDecisionOrderByIdDesc(
                        projectId, userId, fileId, AssistantAssignmentRun.SUCCEEDED, AssistantAssignmentRun.PENDING)
                .map(this::entryView);
    }

    // ---------------------------------------------------------------- create / edit

    /** 工具确认后建交办。appLanguage 是此刻的界面语言，之后每次运行都按它出提示与文件。 */
    public AssistantAssignment create(AssignmentDraft draft, Long projectId, Long userId, String conversationId,
                                      String modelId, String appLanguage) {
        return create(draft, projectId, userId, conversationId, modelId, appLanguage, null);
    }

    /** 同上；assistantId 非空时归这个助理（它须是本人的、并且负责这个案件），为空按案件定归属。 */
    public AssistantAssignment create(AssignmentDraft draft, Long projectId, Long userId, String conversationId,
                                      String modelId, String appLanguage, Long assistantId) {
        requireProject(projectId, userId);
        if (assistantId != null) requireCovering(assistantId, projectId, userId);
        AssignmentDraft d = draft.validate();
        LocalDateTime now = now();
        LocalDate targetDate = d.targetDate();
        String targetLabel = d.targetLabel();
        Long sourceTaskId = d.sourceTaskId();
        if (AssistantAssignment.DATE_APPROACHING.equals(d.triggerType())) {
            if (sourceTaskId != null && projectTasks != null) {
                ProjectTask task = projectTasks.findById(sourceTaskId).orElse(null);
                if (task == null || !Objects.equals(projectId, task.getProjectId())) {
                    throw new IllegalArgumentException(LangText.of("对应的项目日程不存在，无法按它设置交办。",
                            "The referenced matter date was not found in this project."));
                }
                if (task.getDueDate() != null) targetDate = task.getDueDate();
                if ((targetLabel == null || targetLabel.isBlank()) && task.getTitle() != null && !task.getTitle().isBlank()) {
                    targetLabel = task.getTitle().strip();
                    if (targetLabel.length() > AssignmentDraft.MAX_TARGET_LABEL) {
                        targetLabel = targetLabel.substring(0, AssignmentDraft.MAX_TARGET_LABEL).strip();
                    }
                }
            }
            if (targetDate == null) {
                throw new IllegalArgumentException(LangText.of("按日期临近的交办需要说定目标日期。",
                        "A date-approaching standing instruction needs a target date."));
            }
            if (targetDate.isBefore(now.toLocalDate())) {
                throw new IllegalArgumentException(LangText.of("这个日期已经过了，请确认目标日期后再设置。",
                        "That target date has already passed. Please check the date and try again."));
            }
        }
        AssistantAssignment a = new AssistantAssignment();
        a.setProjectId(projectId);
        a.setUserId(userId);
        if (assistantId != null) a.setAssistantId(assistantId);
        else if (assistants != null) a.setAssistantId(assistants.resolveForMatter(userId, projectId).getId());
        a.setTitle(d.title());
        a.setInstruction(d.instruction());
        a.setTriggerType(d.triggerType());
        a.setFrequency(d.frequency());
        a.setDayOfWeek(d.dayOfWeek());
        a.setTimeOfDay(d.timeOfDay());
        a.setTargetDate(targetDate);
        a.setLeadDays(d.leadDays());
        a.setTargetLabel(targetLabel);
        a.setSourceTaskId(sourceTaskId);
        a.setOutputMode(d.outputMode());
        a.setState(AssistantAssignment.ACTIVE);
        String currency = cost.accountCurrency();
        a.setCapCurrency(currency);
        a.setCapCents(cost.defaultCapCents(currency));
        a.setModelId(modelId);
        a.setAppLanguage(appLanguage);
        a.setSourceConversationId(conversationId);
        a.setActivatedAt(now);
        Long watermark = files == null ? null : files.maxIdInProject(projectId);
        a.setFileWatermark(watermark == null ? 0L : watermark);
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
        return update(id, userId, instruction, capCents, state, null, null, null);
    }

    /** 改说明、上限、状态，以及日期临近交办的目标日期 / 提前天数 / 名称。 */
    public AssistantAssignment update(Long id, Long userId, String instruction, Long capCents, String state,
                                      LocalDate targetDate, Integer leadDays, String targetLabel) {
        // 乐观锁重试（review 3）：读到之后后台暂停 / 推进了定时，就重读再改一次，不把后台的变化覆盖掉
        for (int attempt = 0; attempt < 3; attempt++) {
            AssistantAssignment fresh = applyUpdate(id, userId, instruction, capCents, state, targetDate, leadDays, targetLabel);
            if (fresh != null) return fresh;
        }
        throw new IllegalArgumentException(LangText.of("这件交办刚被更新过，请再试一次", "This standing instruction just changed. Please try again."));
    }

    /** 改一次；读到之后被别处改过返回 null。 */
    private AssistantAssignment applyUpdate(Long id, Long userId, String instruction, Long capCents, String state,
                                            LocalDate targetDate, Integer leadDays, String targetLabel) {
        AssistantAssignment a = requireOwn(id, userId);
        long expected = a.getVersion() == null ? 0L : a.getVersion();
        boolean pausedNow = false;
        LocalDateTime now = now();
        if (instruction != null) {
            String i = instruction.strip();
            if (i.isEmpty() || i.length() > AssignmentDraft.MAX_INSTRUCTION) {
                throw new IllegalArgumentException(LangText.of("交办内容不能为空，也不能超过 2000 字",
                        "The instruction can't be empty or longer than 2,000 characters"));
            }
            a.setInstruction(i);
        }
        if (targetDate != null || leadDays != null || targetLabel != null) {
            if (!AssistantAssignment.DATE_APPROACHING.equals(a.getTriggerType())) {
                throw new IllegalArgumentException(LangText.of("只有日期临近交办可以修改目标日期和提前天数",
                        "Only date-approaching standing instructions can update target date or lead days"));
            }
            boolean dateChanged = targetDate != null && !targetDate.equals(a.getTargetDate());
            if (targetDate != null) {
                if (targetDate.isBefore(now.toLocalDate())) {
                    throw new IllegalArgumentException(LangText.of("目标日期不能早于今天",
                            "The target date cannot be in the past"));
                }
                a.setTargetDate(targetDate);
                // 律师手动改了目标日期：解除与原项目日程的被动绑定，避免后台被旧日程覆盖回来
                if (dateChanged) a.setSourceTaskId(null);
            }
            if (leadDays != null) {
                if (leadDays < 0 || leadDays > AssignmentDraft.MAX_LEAD_DAYS) {
                    throw new IllegalArgumentException(LangText.of("提前天数须在 0 到 365 天之间",
                            "Lead days must be between 0 and 365"));
                }
                a.setLeadDays(leadDays);
            }
            if (targetLabel != null) {
                String clean = targetLabel.replaceAll("\\s+", " ").strip();
                if (clean.length() > AssignmentDraft.MAX_TARGET_LABEL) {
                    clean = clean.substring(0, AssignmentDraft.MAX_TARGET_LABEL).strip();
                }
                a.setTargetLabel(clean.isEmpty() ? null : clean);
            }
            if (dateChanged && AssistantAssignment.COMPLETED.equals(a.getState()) && state == null) {
                a.setState(AssistantAssignment.ACTIVE);
                a.setPausedReason(null);
                a.setPausedAt(null);
                a.setNextFireAt(AssignmentSchedule.fireAtForDateApproaching(a.getTargetDate(), a.getLeadDays(), a.getTimeOfDay()));
            } else if (AssistantAssignment.ACTIVE.equals(a.getState()) && (dateChanged || a.getNextFireAt() != null)) {
                a.setNextFireAt(AssignmentSchedule.fireAtForDateApproaching(a.getTargetDate(), a.getLeadDays(), a.getTimeOfDay()));
            }
        }
        if (capCents != null) {
            if (capCents < 100 || capCents > 1_000_000) {
                String sym = "CNY".equals(a.getCapCurrency()) ? "¥" : "$";
                throw new IllegalArgumentException(LangText.of("每月上限须在 " + sym + "1 到 " + sym + "10,000 之间",
                        "The monthly limit must be between " + sym + "1 and " + sym + "10,000"));
            }
            Long previousCap = a.getCapCents();
            a.setCapCents(capCents);
            // 只有调高上限才恢复因上限暂停的交办（复审 18 R18-2）：编辑时上限照常一起发来，只改文字、上限不变或调低，
            // 暂停与留着的文件都原样不动；调高了、而新上限下也不再挡，才恢复
            boolean raised = previousCap == null || capCents > previousCap;
            if (raised && AssistantAssignment.PAUSED.equals(a.getState()) && costPause(a.getPausedReason())
                    && state == null && cost.capBlock(a, now) == null) {
                resume(a, now);
            }
        }
        if (state != null) {
            if (AssistantAssignment.PAUSED.equals(state)) {
                if (!AssistantAssignment.PAUSED.equals(a.getState())) {
                    pause(a, AssignmentTexts.USER, now);
                    pausedNow = true;
                }
            } else if (AssistantAssignment.ACTIVE.equals(state)) {
                if (AssistantAssignment.PAUSED.equals(a.getState())) {
                    String block = costPause(a.getPausedReason()) ? cost.capBlock(a, now) : null;
                    if (AssignmentTexts.CAP.equals(block)) {
                        throw new IllegalArgumentException(LangText.of("本月上限已到。调高上限后再恢复。",
                                "This month's limit is reached. Raise the limit to resume."));
                    }
                    if (AssignmentTexts.CAP_LOW.equals(block)) {
                        throw new IllegalArgumentException(LangText.of("本月剩余额度不够再跑一次。调高上限后再恢复。",
                                "Too little of this month's limit is left for another run. Raise the limit to resume."));
                    }
                    if (AssignmentTexts.COST_UNKNOWN.equals(block)) {
                        // 律师亲手恢复 = 接受这几次费用未知（协调方规则 c）：记在运行行上，立刻不再挡，也不会因同一次再停
                        cost.acceptUnknown(a, now);
                        block = cost.capBlock(a, now);
                        // 接受之后仍挡着就不恢复（复审 R4-3）：绝不设成 ACTIVE、下一次触发又停下
                        if (AssignmentTexts.CAP.equals(block)) {
                            // 真正挡着的是上限：列表上的暂停原因跟着改成 CAP（复审 F3），不再显示「花费算不出」
                            assignments.changePausedReason(a.getId(), AssignmentTexts.COST_UNKNOWN, AssignmentTexts.CAP, now);
                            throw new IllegalArgumentException(LangText.of("本月上限已到（含暂按估算计的运行）。调高上限后再恢复。",
                                    "This month's limit is reached (including runs counted at an estimate). Raise the limit to resume."));
                        }
                        if (block != null) {
                            throw new IllegalArgumentException(LangText.of("本月已花多少还算不出，暂时不能恢复。",
                                    "This month's spending cannot be worked out yet, so it can't resume now."));
                        }
                    }
                    resume(a, now);
                }
            } else {
                throw new IllegalArgumentException(LangText.of("状态无效", "Invalid state"));
            }
        }
        if (assignments.saveIfUnchanged(a, expected, now) != 1) return null;
        if (pausedNow) closeQueued(a.getId());
        return assignments.findById(id).orElse(a);
    }

    /** 转交前的核对：交办是本人的，目标助理也是本人的、并且负责这件交办所在的案件。 */
    public void requireTransferable(Long id, Long userId, Long assistantId) {
        AssistantAssignment a = requireOwn(id, userId);
        requireCovering(assistantId, a.getProjectId(), userId);
    }

    private void requireCovering(Long assistantId, Long projectId, Long userId) {
        UserAssistant target = assistants.requireOwn(userId, assistantId);
        if (!assistants.covers(target, projectId)) {
            throw new IllegalArgumentException(LangText.of("这个助理不负责这个案件，请先把案件加进它负责的范围。",
                    "This assistant doesn't handle this matter. Add the matter to its scope first."));
        }
    }

    /** 交办现在就归这个助理（没有归属、或归属的助理已删除时算默认助理）。 */
    public boolean belongsTo(Long id, Long userId, Long assistantId) {
        return assistants.findForAssignment(requireOwn(id, userId)).filter(a -> a.getId().equals(assistantId)).isPresent();
    }

    /** 交办归属的助理的名字；没有时为 null。 */
    public String assistantNameOf(AssistantAssignment a) {
        return assistants == null ? null : assistants.findForAssignment(a).map(UserAssistant::getName).orElse(null);
    }

    /** 归属的助理此刻还负不负责这件交办的案件（范围收窄后可能不负责了，交办仍留在它名下）。 */
    boolean coveredByItsAssistant(AssistantAssignment a) {
        return assistants == null || assistants.findForAssignment(a).map(x -> assistants.covers(x, a.getProjectId())).orElse(true);
    }

    /** 把交办转给另一个助理（dev-board#2588）；只改归属。 */
    public AssistantAssignment transfer(Long id, Long userId, Long assistantId) {
        requireTransferable(id, userId, assistantId);
        assignments.assignTo(id, assistantId);
        return requireOwn(id, userId);
    }

    /** 删除交办；已有回报保留，还没开始的运行一并撤掉。 */
    public void delete(Long id, Long userId) {
        AssistantAssignment a = requireOwn(id, userId);
        assignments.markDeleted(a.getId(), now());
        // 只删仍在排队的（review 2）：同一刻被派发认领成 RUNNING 的那条保留，花了的钱照样有记录、有回报
        runs.deleteQueued(a.getId());
        if (seen != null) seen.deleteOrphaned(a.getId());
    }

    void pause(AssistantAssignment a, String reason, LocalDateTime now) {
        a.setState(AssistantAssignment.PAUSED);
        a.setPausedReason(reason);
        a.setPausedAt(now);
        a.setUpdatedAt(now);
    }

    /**
     * 恢复：定时从现在起算下一次，暂停期间错过的不补。新文件接着看设立以来还没见过的文件
     * （含暂停期间进来的、以及暂停时撤掉的排队运行放回的），一次运行最多读 20 份，多出来的在回报里写明。
     */
    void resume(AssistantAssignment a, LocalDateTime now) {
        if (AssistantAssignment.DATE_APPROACHING.equals(a.getTriggerType())
                && a.getTargetDate() != null && now.toLocalDate().isAfter(a.getTargetDate())) {
            throw new IllegalArgumentException(LangText.of("目标日期已过，请先修改日期后再恢复。",
                    "The target date has already passed. Edit the date before resuming."));
        }
        // 因模型不可用暂停的：恢复后改用当前默认模型（空 = 编排器按当前账户的默认选）
        if (AssignmentTexts.MODEL_GONE.equals(a.getPausedReason())) a.setModelId(null);
        a.setState(AssistantAssignment.ACTIVE);
        a.setPausedReason(null);
        a.setPausedAt(null);
        // 恢复就从头算连续出错（复审 15 F15-2）
        a.setFailureCount(null);
        a.setFailureRetryAt(null);
        if (hasSucceededDateTrigger(a)) {
            a.setState(AssistantAssignment.COMPLETED);
            a.setNextFireAt(null);
        } else {
            a.setNextFireAt(AssignmentSchedule.nextAfter(a, now));
        }
        a.setUpdatedAt(now);
        // 律师亲手恢复 / 调高上限（只有这两处调 resume）：运行中途因上限停下的那次的文件放回「没见过」，读一次（G1）
        releaseHeldFiles(a.getId());
    }

    /**
     * 运行中途因上限停下（CAP_DURING_RUN）的那次，文件留着「见过」、不自动重读（复审 17 跟进 G1）：
     * 只有律师的动作（恢复、调高上限）或进入新的月份才把它们放回「没见过」。律师已忽略 / 已重试的那条不放回。
     */
    void releaseHeldFiles(Long assignmentId) {
        if (seen == null || assignmentId == null) return;
        try {
            seen.deleteHeldByCapStop(assignmentId);
        } catch (RuntimeException e) {
            log.warn("[Assignment] could not release the files held by a cap stop for {}: {}", assignmentId, e.toString());
        }
    }

    /**
     * 暂停时撤掉还没开始的运行（dev-board#2509 P1-2）：不留着等恢复后一口气跑完、一条条计费。
     * 律师亲手点的重试（retry:）不撤。撤掉的运行占着的文件放回「没见过」。返回撤掉的条数。
     */
    public int closeQueued(Long assignmentId) {
        // 两步删除放进一个事务（复审 R14-1）：撤掉了运行、却没放回它占着的文件，就会留下挂着已不存在运行的见过行。
        // 没有事务管理器时（单测）照旧两步；万一留下了，扫描时按没见过处理并清掉（见 AssignmentEngine.sweep）
        java.util.function.Supplier<Integer> both = () -> {
            int closed = runs.deleteQueuedExceptRetries(assignmentId);
            if (closed > 0 && seen != null) seen.deleteOrphaned(assignmentId);
            return closed;
        };
        org.springframework.transaction.support.TransactionTemplate t = tx;
        Integer closed = t == null ? both.get() : t.execute(status -> both.get());
        return closed == null ? 0 : closed;
    }

    private org.springframework.transaction.support.TransactionTemplate tx;

    @Autowired(required = false)
    void setTransactionManager(org.springframework.transaction.PlatformTransactionManager transactions) {
        this.tx = transactions == null ? null : new org.springframework.transaction.support.TransactionTemplate(transactions);
    }

    static boolean costPause(String reason) {
        return AssignmentTexts.CAP.equals(reason) || AssignmentTexts.COST_UNKNOWN.equals(reason)
                || AssignmentTexts.CAP_LOW.equals(reason);
    }

    private boolean hasSucceededDateTrigger(AssistantAssignment a) {
        if (a == null || !AssistantAssignment.DATE_APPROACHING.equals(a.getTriggerType()) || a.getTargetDate() == null) {
            return false;
        }
        return runs.findDateTriggerAttempts(a.getId(), "date:" + a.getTargetDate()).stream()
                .anyMatch(r -> AssistantAssignmentRun.SUCCEEDED.equals(r.getStatus()));
    }

    private boolean isDateTriggerDoneOrExpired(AssistantAssignment a, LocalDateTime now) {
        if (a == null || !AssistantAssignment.DATE_APPROACHING.equals(a.getTriggerType()) || a.getTargetDate() == null) {
            return false;
        }
        return now.toLocalDate().isAfter(a.getTargetDate()) || hasSucceededDateTrigger(a);
    }

    /** 因「花费算不出」暂停的交办：上限闸放行了（花费已结清且没到上限）就自动恢复。返回恢复的条数。 */
    public int resumeWhenCostKnown(LocalDateTime now) {
        int resumed = 0;
        for (AssistantAssignment a : assignments.findByStateAndPausedReason(AssistantAssignment.PAUSED, AssignmentTexts.COST_UNKNOWN)) {
            if (isDateTriggerDoneOrExpired(a, now)) {
                assignments.completePausedDateTriggerIfFor(a.getId(), AssignmentTexts.COST_UNKNOWN, now);
                continue;
            }
            if (cost.capBlock(a, now) == null) {
                resumed += assignments.resumeIfPausedFor(a.getId(), AssignmentTexts.COST_UNKNOWN,
                        AssignmentSchedule.nextAfter(a, now), now);
            }
        }
        // 因上限暂停、而上限里含暂记的：实数到了、低于暂记，又回到上限之内就自动恢复（协调方规则 4「等费用确认后会自动恢复」）
        for (AssistantAssignment a : assignments.findByStateAndPausedReason(AssistantAssignment.PAUSED, AssignmentTexts.CAP)) {
            if (isDateTriggerDoneOrExpired(a, now)) {
                assignments.completePausedDateTriggerIfFor(a.getId(), AssignmentTexts.CAP, now);
                continue;
            }
            if (cost.capBlock(a, now) == null) {
                resumed += assignments.resumeIfPausedFor(a.getId(), AssignmentTexts.CAP,
                        AssignmentSchedule.nextAfter(a, now), now);
            }
        }
        return resumed;
    }

    /** 因上限（含剩余不够一次，CAP_LOW）暂停、且已经进了新的月份的交办，自动恢复。返回恢复的条数。 */
    public int resumeCapPausedInNewMonth(LocalDateTime now) {
        int resumed = 0;
        for (String reason : List.of(AssignmentTexts.CAP, AssignmentTexts.CAP_LOW)) {
            for (AssistantAssignment a : assignments.findByStateAndPausedReason(AssistantAssignment.PAUSED, reason)) {
                LocalDateTime pausedAt = a.getPausedAt() == null ? a.getUpdatedAt() : a.getPausedAt();
                if (pausedAt != null && YearMonth.from(pausedAt).isBefore(YearMonth.from(now))) {
                    if (isDateTriggerDoneOrExpired(a, now)) {
                        assignments.completePausedDateTriggerIfFor(a.getId(), reason, now);
                        continue;
                    }
                    // 定点更新：律师此刻删除 / 改成手动暂停的不被写回 ACTIVE
                    int one = assignments.resumeIfPausedFor(a.getId(), reason, AssignmentSchedule.nextAfter(a, now), now);
                    if (one == 1) releaseHeldFiles(a.getId());   // 新的月份：上限中途停下那次的文件读一次（G1）
                    resumed += one;
                }
            }
        }
        return resumed;
    }

    // ---------------------------------------------------------------- entries

    public void decide(Long runId, Long userId, String decision) {
        AssistantAssignmentRun r = requireOwnEntry(runId, userId);
        boolean valid = AssistantAssignmentRun.ACCEPTED.equals(decision)
                || AssistantAssignmentRun.IGNORED.equals(decision)
                || AssistantAssignmentRun.PENDING.equals(decision);
        if (!valid) {
            throw new IllegalArgumentException(LangText.of("处理方式无效", "Invalid decision"));
        }
        if (!TERMINAL.contains(r.getStatus())) {
            throw new IllegalArgumentException(LangText.of("这次运行还没结束", "This run hasn't finished yet"));
        }
        // Round-4 Bug #7 + PR #2460 SF-1：ACCEPTED 为终态（重复 ACCEPTED 保持幂等；不允许经由 IGNORED 或 PENDING 改写）
        if (AssistantAssignmentRun.ACCEPTED.equals(r.getDecision())) {
            if (AssistantAssignmentRun.ACCEPTED.equals(decision)) {
                runs.markRead(r.getId(), now());
                return;
            }
            throw new IllegalArgumentException(LangText.of("已接受的条目不能再修改状态", "Accepted entries cannot be changed"));
        }
        // Slice 2 SF-3：待审修订尚未在编辑器套用前，不允许直调接口锁死 ACCEPTED，免得状态与原文件脱节
        if (AssistantAssignmentRun.ACCEPTED.equals(decision) && r.getPendingRevisionId() != null) {
            boolean stillPending = pendingRevisions != null && pendingRevisions.viewOne(userId, r.getPendingRevisionId()) != null;
            if (stillPending) {
                throw new IllegalArgumentException(LangText.of(
                        "请先打开文档并在编辑器中套用修订建议，完成后这里会自动标为已接受。",
                        "Open the document and apply the tracked-change suggestions in the editor first; this entry will be marked accepted automatically."));
            }
        }
        // Slice 2：已废弃待审修订的条目不能恢复为待处理（待审提案已删除）
        if (AssistantAssignmentRun.PENDING.equals(decision) && r.getPendingRevisionId() != null) {
            boolean stillPresent = pendingRevisions != null && pendingRevisions.viewOne(userId, r.getPendingRevisionId()) != null;
            if (!stillPresent) {
                throw new IllegalArgumentException(LangText.of("这条修订建议已放弃，无法恢复为待处理",
                        "This revision proposal was discarded and cannot be reopened"));
            }
        }
        // Nit #4：忽略带待审修订的条目时，先校验写权限并同事务提交状态与删除待审修订，避免权限降级后翻脏 DB 状态
        if (AssistantAssignmentRun.IGNORED.equals(decision) && r.getPendingRevisionId() != null && pendingRevisions != null) {
            pendingRevisions.viewOne(userId, r.getPendingRevisionId());
        }
        Runnable applyDecision = () -> {
            int updated = runs.updateDecision(r.getId(), decision);
            if (updated == 0) {
                AssistantAssignmentRun latest = runs.findById(r.getId()).orElse(null);
                if (latest != null && AssistantAssignmentRun.ACCEPTED.equals(latest.getDecision())) {
                    if (AssistantAssignmentRun.ACCEPTED.equals(decision)) {
                        runs.markRead(r.getId(), now());
                        return;
                    }
                    throw new IllegalArgumentException(LangText.of("已接受的条目不能再修改状态", "Accepted entries cannot be changed"));
                }
                throw new IllegalArgumentException(LangText.of("这次运行还没结束", "This run hasn't finished yet"));
            }
            if (AssistantAssignmentRun.IGNORED.equals(decision) && r.getPendingRevisionId() != null && pendingRevisions != null) {
                pendingRevisions.rejectIfPresent(userId, r.getPendingRevisionId());
            }
            if (!AssistantAssignmentRun.PENDING.equals(decision)) {
                runs.markRead(r.getId(), now());
            }
        };
        org.springframework.transaction.support.TransactionTemplate t = tx;
        if (t != null) t.executeWithoutResult(status -> applyDecision.run());
        else applyDecision.run();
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
        if (old.getFailureCode() != null && NOT_RETRYABLE.contains(old.getFailureCode())) {
            throw new IllegalArgumentException(LangText.of("这一条不能重试，请在交办列表里处理。",
                    "This one can't be retried. Sort it out in the standing instructions list."));
        }
        String key = "retry:" + old.getId();
        var existing = runs.findByAssignmentIdAndIdempotencyKey(a.getId(), key);
        if (existing.isPresent()) return existing.get();
        // 「没能读取」的那条：先读一遍那份文件。还读不到就不排运行、不调模型，这一条原样留着（不多出第二条）
        if (AssignmentTexts.UNREADABLE.equals(old.getFailureCode())) requireReadableAgain(old);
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

    private void requireReadableAgain(AssistantAssignmentRun old) {
        ProjectFile f = null;
        String name = old.getFailureMessage() == null ? "" : old.getFailureMessage();
        try {
            JsonNode first = old.getTriggerDetail() == null ? null : JSON.readTree(old.getTriggerDetail()).path("files").path(0);
            if (first != null && first.hasNonNull("id") && files != null) f = files.findById(first.get("id").asLong()).orElse(null);
        } catch (Exception ignored) {
            // 坏的触发记录：按文件不在处理
        }
        if (f == null || Boolean.TRUE.equals(f.getIsDeleted()) || !Objects.equals(f.getProjectId(), old.getProjectId())) {
            throw new IllegalArgumentException(LangText.of("“" + name + "”已不在这个项目里。", "\"" + name + "\" is no longer in this project."));
        }
        java.util.function.Predicate<ProjectFile> check = readable;
        if (check == null || !check.test(f)) {
            throw new IllegalArgumentException(LangText.of("仍然读不到“" + f.getName() + "”。请确认文件能正常打开后再试。",
                    "\"" + f.getName() + "\" still cannot be read. Check that the file opens, then try again."));
        }
    }

    /**
     * 再试一次也是同一个结果的失败（复审 19 跟进 4）：上限 / 剩余不够、费用未定、额度用完、模型不可用、出错暂停——回报上不给重试
     * （界面 AssignmentEntryDetail 的 LIST_FIRST 与 NO_BALANCE 同一份清单），接口也不收：引擎在暂停时照样跑律师点的重试，
     * 收了就等于绕过了上限暂停。
     */
    static final Set<String> NOT_RETRYABLE = Set.of(AssignmentTexts.CAP, AssignmentTexts.CAP_LOW, AssignmentTexts.CAP_UNCONFIRMED,
            AssignmentTexts.CAP_DURING_RUN, AssignmentTexts.COST_UNKNOWN, AssignmentTexts.NO_BALANCE, AssignmentTexts.MODEL_GONE,
            AssignmentTexts.ERROR);

    public boolean canRetry(AssistantAssignmentRun r, AssistantAssignment a) {
        return AssistantAssignmentRun.FAILED.equals(r.getStatus())
                && (r.getFailureCode() == null || !NOT_RETRYABLE.contains(r.getFailureCode()))
                && !AssistantAssignmentRun.IGNORED.equals(r.getDecision())
                && a != null && !AssistantAssignment.DELETED.equals(a.getState());
    }

    // ---------------------------------------------------------------- views

    public Map<String, Object> assignmentView(AssistantAssignment a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", a.getId());
        m.put("projectId", a.getProjectId());
        UserAssistant assistant = assistants == null ? null : assistants.findForAssignment(a).orElse(null);
        m.put("assistantId", assistant == null ? a.getAssistantId() : assistant.getId());
        m.put("assistantName", assistant == null ? null : assistant.getName());
        m.put("assistantIsDefault", assistant != null && Boolean.TRUE.equals(assistant.getIsDefault()));
        m.put("title", a.getTitle());
        m.put("instruction", a.getInstruction());
        Map<String, Object> trigger = new LinkedHashMap<>();
        trigger.put("type", a.getTriggerType());
        trigger.put("frequency", a.getFrequency());
        trigger.put("dayOfWeek", a.getDayOfWeek());
        trigger.put("timeOfDay", a.getTimeOfDay());
        trigger.put("targetDate", a.getTargetDate() == null ? null : a.getTargetDate().toString());
        trigger.put("leadDays", a.getLeadDays());
        trigger.put("targetLabel", a.getTargetLabel());
        trigger.put("sourceTaskId", a.getSourceTaskId());
        m.put("trigger", trigger);
        m.put("outputMode", a.isProposeRevision() ? AssistantAssignment.OUTPUT_PROPOSE_REVISION : AssistantAssignment.OUTPUT_NEW_DRAFT);
        // 按哪个模型运行（dev-board#2817）；名字为 null = 没有指定具体模型：auto 到点再选，空的用默认模型
        m.put("modelId", a.getModelId());
        m.put("modelName", AssignmentModels.nameOf(a.getModelId(), models));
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
        s.put("unknown", spent.unknown());
        // 月合计里含几次暂按估算计的运行（每次按上限的五分之一），以及这次因上限暂停时合计里是不是还有没结清的估算
        // （暂记的、结算中的、只能估的都算）：列表要说「按估算已到上限」（协调方规则 4）
        s.put("unconfirmedRuns", spent.unconfirmedRuns());
        s.put("capReachedWithUnconfirmed", AssistantAssignment.PAUSED.equals(a.getState())
                && AssignmentTexts.CAP.equals(a.getPausedReason())
                && (spent.unconfirmedRuns() > 0 || spent.pending() || spent.estimate()));
        m.put("spentMonth", s);
        m.put("lastRun", lastRun(a));
        // 新文件已经进来、还在等它落定（约 15 秒不再变化）才开跑：列表与 AI 面板据此先说一句（拍摄走查 F1）
        m.put("waitingFiles", safeWaitingFiles(a));
        m.put("nextFireAt", a.getNextFireAt());
        m.put("createdAt", a.getCreatedAt());
        return m;
    }

    private Map<String, Object> safeWaitingFiles(AssistantAssignment a) {
        try {
            return waitingFilesView(a);
        } catch (RuntimeException e) {
            return null;   // 只是一句提示，读不到不影响列表
        }
    }

    private Map<String, Object> lastRun(AssistantAssignment a) {
        List<AssistantAssignmentRun> running = runs.findByAssignmentIdAndStatus(a.getId(), AssistantAssignmentRun.RUNNING);
        // 已入队、等派发（至多 3 秒）的那条也算在跑：文件落定之后不会有一段「既不在等、也不在跑」的空档
        if (running.isEmpty()) running = runs.findByAssignmentIdAndStatus(a.getId(), AssistantAssignmentRun.QUEUED);
        AssistantAssignmentRun r = !running.isEmpty() ? running.get(0)
                : runs.findFirstByAssignmentIdAndStatusInOrderByFinishedAtDesc(a.getId(), TERMINAL).orElse(null);
        if (r == null) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getId());
        m.put("status", r.getStatus());
        m.put("decision", r.getDecision());
        m.put("queuedAt", r.getQueuedAt());
        m.put("startedAt", r.getStartedAt());
        m.put("finishedAt", r.getFinishedAt());
        m.put("triggerLabel", triggerLabel(r, a));
        // 这次运行在消息中心里的那条回报（拍摄走查 s1 #12c：行上的「上次 …」点开它）；还在排队或在跑时没有回报，为 null
        m.put("entryId", TERMINAL.contains(r.getStatus()) ? r.getId() : null);
        return m;
    }

    public Map<String, Object> entryView(AssistantAssignmentRun r) {
        AssistantAssignment a = assignments.findById(r.getAssignmentId()).orElse(null);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getId());
        m.put("assignmentId", r.getAssignmentId());
        m.put("assignmentTitle", a == null ? null : a.getTitle());
        UserAssistant assistant = a == null || assistants == null ? null : assistants.findForAssignment(a).orElse(null);
        m.put("assistantId", assistant != null ? assistant.getId() : a == null ? null : a.getAssistantId());
        m.put("assistantName", assistant == null ? null : assistant.getName());
        m.put("triggerLabel", triggerLabel(r, a));
        // 这次运行后面还排着几份新文件（每次最多读 20 份，走查 W5），详情页据此写「另有 N 份新文件排在下一次运行」
        m.put("waitingFiles", waiting(r));
        // 这一批里读不到、各有一条「没能读取」回报的文件份数（复审 F14-3，与列表摘要同一个数）
        m.put("unreadableFiles", AssistantAssignmentRun.SUCCEEDED.equals(r.getStatus()) ? unreadableInBatch(r) : 0);
        m.put("assignmentState", a == null ? null : a.getState());
        m.put("assignmentPausedReason", a == null ? null : a.getPausedReason());
        m.put("projectId", r.getProjectId());
        m.put("projectName", projects.findById(r.getProjectId()).map(Project::getName).orElse(null));
        m.put("status", r.getStatus());
        m.put("decision", r.getDecision());
        m.put("did", r.getDid());
        m.put("needs", r.getNeeds());
        m.put("remarks", r.getRemarks());
        // 中途换到备用模型时写出结果的那个模型；没换过为 null
        m.put("answeredModel", r.getAnsweredModel());
        // 这次运行到了单次花费上限，没读完（第一级花费闸）：详情里一行
        m.put("stoppedReadingAtLimit", Boolean.TRUE.equals(r.getStoppedReadingAtLimit()));
        // 为什么没读完（SPEND / ROUNDS / REVIEW），详情按它说一句真话；旧行没有原因按 SPEND
        m.put("stoppedReadingReason", Boolean.TRUE.equals(r.getStoppedReadingAtLimit())
                ? (r.getStoppedReadingReason() == null ? AssignmentTexts.STOPPED_SPEND : r.getStoppedReadingReason()) : null);
        m.put("outputMode", a != null && a.isProposeRevision()
                ? AssistantAssignment.OUTPUT_PROPOSE_REVISION : AssistantAssignment.OUTPUT_NEW_DRAFT);
        m.put("outputFile", outputFile(r));
        m.put("revisionProposal", revisionProposalView(r));
        if (AssistantAssignmentRun.FAILED.equals(r.getStatus())) {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("code", r.getFailureCode());
            f.put("message", AssignmentTexts.failure(r.getFailureCode(), r.getFailureMessage()));
            m.put("failure", f);
        } else {
            m.put("failure", null);
        }
        m.put("pausedAssignment", Boolean.TRUE.equals(r.getPausedAssignment()));
        m.put("cost", AssignmentCost.view(r, now()));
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

    private Map<String, Object> revisionProposalView(AssistantAssignmentRun r) {
        if (r.getPendingRevisionId() == null && r.getTargetFileId() == null) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getPendingRevisionId());
        Long fileId = r.getTargetFileId();
        String fileName = null;
        if (fileId != null && files != null) {
            ProjectFile f = files.findById(fileId).orElse(null);
            if (f != null && !Boolean.TRUE.equals(f.getIsDeleted())) fileName = f.getName();
        }
        Map<String, Object> live = null;
        if (r.getPendingRevisionId() != null && pendingRevisions != null) {
            try {
                live = pendingRevisions.viewOne(r.getUserId(), r.getPendingRevisionId());
            } catch (RuntimeException ignored) {
                live = null;
            }
        }
        if (live != null) {
            if (fileId == null && live.get("fileId") instanceof Number n) fileId = n.longValue();
            if (fileName == null && fileId != null && files != null) {
                ProjectFile f = files.findById(fileId).orElse(null);
                if (f != null && !Boolean.TRUE.equals(f.getIsDeleted())) fileName = f.getName();
            }
            @SuppressWarnings("unchecked")
            List<PendingRevisionService.Edit> edits = live.get("edits") instanceof List<?> list
                    ? (List<PendingRevisionService.Edit>) list : List.of();
            m.put("fileId", fileId);
            m.put("fileName", fileName);
            m.put("status", live.get("status"));
            m.put("appliedCount", live.get("appliedCount"));
            m.put("editCount", edits.size());
            m.put("edits", edits);
        } else {
            int count = r.getProposedEditCount() == null ? 0 : r.getProposedEditCount();
            String status;
            if (r.getPendingRevisionId() == null) {
                status = "NONE";
            } else if (AssistantAssignmentRun.ACCEPTED.equals(r.getDecision())) {
                status = "APPLIED";
            } else if (AssistantAssignmentRun.IGNORED.equals(r.getDecision())) {
                status = "REJECTED";
            } else {
                status = "RESOLVED";
            }
            m.put("fileId", fileId);
            m.put("fileName", fileName);
            m.put("status", status);
            m.put("appliedCount", "APPLIED".equals(status) ? count : 0);
            m.put("editCount", count);
            m.put("edits", List.of());
        }
        return m;
    }

    static Map<String, Object> triggerView(AssistantAssignmentRun r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", r.getTriggerType());
        List<Map<String, Object>> list = new ArrayList<>();
        String scheduledFor = null;
        String targetDate = null;
        Integer leadDays = null;
        String targetLabel = null;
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
                if (detail.hasNonNull("targetDate")) targetDate = detail.get("targetDate").asText();
                if (detail.hasNonNull("leadDays")) leadDays = detail.get("leadDays").asInt();
                if (detail.hasNonNull("targetLabel")) targetLabel = detail.get("targetLabel").asText();
            }
        } catch (Exception ignored) {
            // 坏的触发记录只影响展示
        }
        m.put("files", list);
        m.put("scheduledFor", scheduledFor);
        m.put("targetDate", targetDate);
        m.put("leadDays", leadDays);
        m.put("targetLabel", targetLabel);
        m.put("waiting", waiting(r));
        return m;
    }

    /**
     * 一句话说清这次因为什么运行（dev-board#2509）：触发的文件名（多于一个写「等 N 个文件」）、定时或日期临近说明；
     * 按这件交办的界面语言写。
     */
    static String triggerLabel(AssistantAssignmentRun r, AssistantAssignment a) {
        String lang = a == null ? null : a.getAppLanguage();
        return com.checkba.service.AppLanguageScope.call(lang, () -> {
            List<String> names = new ArrayList<>();
            LocalDate detailTargetDate = null;
            Integer detailLeadDays = null;
            String detailTargetLabel = null;
            try {
                JsonNode detail = r.getTriggerDetail() == null ? null : JSON.readTree(r.getTriggerDetail());
                if (detail != null) {
                    for (JsonNode f : detail.path("files")) names.add(f.path("name").asText(""));
                    if (detail.hasNonNull("targetDate")) detailTargetDate = AssignmentDraft.parseDate(detail.get("targetDate").asText());
                    if (detail.hasNonNull("leadDays")) detailLeadDays = detail.get("leadDays").asInt();
                    if (detail.hasNonNull("targetLabel")) detailTargetLabel = detail.get("targetLabel").asText();
                }
            } catch (Exception ignored) {
                // 坏的触发记录：按定时说
            }
            int total = names.size();
            if (!names.isEmpty()) {
                String first = names.get(0).replaceAll("[\\r\\n]+", " ").strip();
                return total <= 1 ? first : LangText.of(first + " 等 " + total + " 个文件", first + " and " + (total - 1) + " more files");
            }
            if (AssistantAssignment.DATE_APPROACHING.equals(r.getTriggerType())) {
                if (detailTargetDate != null) {
                    return AssignmentTexts.when(AssistantAssignment.DATE_APPROACHING, null, null, null,
                            detailTargetDate, detailLeadDays, detailTargetLabel);
                }
                return a != null ? AssignmentTexts.when(a) : null;
            }
            return a != null && AssistantAssignment.SCHEDULE.equals(a.getTriggerType()) ? AssignmentTexts.when(a) : null;
        });
    }

    /** 一次进来的新文件超过每次上限时，排在下一次运行的份数（dev-board#2509 P1-2）。 */
    static int waiting(AssistantAssignmentRun r) {
        try {
            JsonNode detail = r.getTriggerDetail() == null ? null : JSON.readTree(r.getTriggerDetail());
            return detail == null ? 0 : Math.max(0, detail.path("waiting").asInt(0));
        } catch (Exception e) {
            return 0;
        }
    }

    /** 回报里的那句话：成功是「做了什么」，失败是原因。 */
    public String entryBody(AssistantAssignmentRun r) {
        if (AssistantAssignmentRun.FAILED.equals(r.getStatus())) {
            return AssignmentTexts.failure(r.getFailureCode(), r.getFailureMessage());
        }
        String did = r.getDid() == null ? "" : r.getDid();
        if (!AssistantAssignmentRun.SUCCEEDED.equals(r.getStatus())) return did;
        int later = waiting(r), unread = unreadableInBatch(r);
        StringBuilder out = new StringBuilder(did);
        if (later > 0) appendLine(out, AssignmentTexts.waitingNote(later));
        if (unread > 0) appendLine(out, AssignmentTexts.unreadableNote(unread));
        return out.toString();
    }

    private static void appendLine(StringBuilder out, String line) {
        if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') out.append('\n');
        out.append(line);
    }

    /**
     * 这次运行那一批里读不到、没等它的文件，有几份已记为「没能读取」（各有一条单独的回报，两边的数一致）。
     * 还在试的不算：等它真的放弃了、那条回报出来了，这里才算上。
     */
    int unreadableInBatch(AssistantAssignmentRun r) {
        try {
            JsonNode detail = r.getTriggerDetail() == null ? null : JSON.readTree(r.getTriggerDetail());
            if (detail == null || !detail.path(AssignmentEngine.HELD).isArray()) return 0;
            int n = 0;
            for (JsonNode uid : detail.path(AssignmentEngine.HELD)) {
                if (runs.findByAssignmentIdAndIdempotencyKey(r.getAssignmentId(), AssignmentEngine.UNREADABLE_KEY + uid.asText()).isPresent()) n++;
            }
            return n;
        } catch (Exception e) {
            return 0;
        }
    }

    /** uid 一次最多带这么多个进 IN 查询。 */
    private static final int SEEN_CHUNK = 500;

    /**
     * 新文件交办此刻还没见过的新文件（dev-board#2509 拍摄走查 F1）：与引擎扫描同一个候选口径——行号水位之后的、
     * 不在 AI 助手文件夹、不是交办自己产出 / 空白新建、不是脱敏恢复包、有内容、这件交办还没见过的。按进来的先后排。
     * 只查库，不读文件、不算哈希。
     */
    public List<ProjectFile> unseenNewFiles(AssistantAssignment a) {
        return scanNewFiles(a).candidates();
    }

    /** 一份文件现在读不读得到（引擎装上，按内容算哈希）。没装时按读不到处理。 */
    private volatile java.util.function.Predicate<ProjectFile> readable;

    void useReadabilityCheck(java.util.function.Predicate<ProjectFile> check) {
        this.readable = check;
    }

    /**
     * 一次新文件扫描的结果。candidates：要读的；settledThrough：从水位起连续「已了结」的最后一行 id（没有可推进的为 null），
     * 水位可以推进到这里，之后的扫描不再取这些行。
     */
    record NewFileScan(List<ProjectFile> candidates, Long settledThrough, boolean orphans) {}

    /**
     * 只越过进来超过这么久的行。行号在插入时就分配、提交时才看得见：导入整个文件夹是一个事务，提交前它的行看不见，
     * 期间进来的另一份文件（行号更大）先跑完、先了结。水位若立刻越过它，那批行提交后就再也不会被读到。
     * 等一小时，只有开着超过一小时的导入事务还会漏；稳态下每轮取回的只是最近一小时进来的行（通常 0 到几行）。
     */
    static final java.time.Duration WATERMARK_LAG = java.time.Duration.ofHours(1);

    /**
     * 水位之后的行逐行归类（拍摄走查 F1 复审：水位不前进，一年 5000 份文件后每 5 秒要重取、重查 5000 行）：
     * <ul>
     * <li>已了结、可越过：见过、且挂在已结束的运行上（SUCCEEDED / FAILED）或不挂运行（内容相同的副本）；
     *     永远不算新文件的（AI 助手文件夹、交办自己的产出、空白新建、脱敏恢复包）；读不到、已放弃的也在这里：它见过、挂在一条「没能读取」的 FAILED 运行上。</li>
     * <li>挡住：还没见过的候选（在等落定、在排队前）；见过但挂在排队中 / 在跑的运行上（暂停会撤掉它、放回「没见过」）；
     *     还没有内容的（大小 0 或未知，之后可能写进内容）。</li>
     * </ul>
     * 只越过从水位起连续已了结、且进来超过 {@link #WATERMARK_LAG} 的那一段，挡住的那一行及之后都留着。
     */
    /** 与 {@code AssistantAssignmentSeenFileRepository.deleteHeldByCapStop} 同一口径。 */
    static boolean heldByCapStop(AssistantAssignmentRun r) {
        return AssistantAssignmentRun.FAILED.equals(r.getStatus()) && AssignmentTexts.CAP_DURING_RUN.equals(r.getFailureCode())
                && !AssistantAssignmentRun.IGNORED.equals(r.getDecision());
    }

    NewFileScan scanNewFiles(AssistantAssignment a) {
        if (files == null || a == null || a.getProjectId() == null) return new NewFileScan(List.of(), null, false);
        List<ProjectFile> rows = a.getFileWatermark() != null
                ? files.findByProjectIdAndIsFolderFalseAndIsDeletedFalseAndIdGreaterThan(a.getProjectId(), a.getFileWatermark())
                : files.findByProjectIdAndIsFolderFalseAndIsDeletedFalseAndCreatedAtAfter(a.getProjectId(), a.getActivatedAt());
        if (rows == null || rows.isEmpty()) return new NewFileScan(List.of(), null, false);
        rows = rows.stream().filter(f -> !Boolean.TRUE.equals(f.getIsFolder()) && !Boolean.TRUE.equals(f.getIsDeleted()))
                .sorted(java.util.Comparator.comparing(ProjectFile::getId)).toList();
        // uid → 它挂着的运行（null = 不挂运行）；一次 IN 查询（分批），再一次按 id 取这些运行的状态
        Map<String, List<Long>> seenRuns = new java.util.HashMap<>();
        if (seen != null) {
            List<String> keys = rows.stream().map(AssignmentService::fileKey).distinct().toList();
            for (int i = 0; i < keys.size(); i += SEEN_CHUNK) {
                for (Object[] r : seen.findSeenRuns(a.getId(), keys.subList(i, Math.min(keys.size(), i + SEEN_CHUNK)))) {
                    seenRuns.computeIfAbsent((String) r[0], k -> new ArrayList<>()).add((Long) r[1]);
                }
            }
        }
        Set<Long> runIds = new java.util.HashSet<>();
        seenRuns.values().forEach(list -> list.stream().filter(Objects::nonNull).forEach(runIds::add));
        Map<Long, String> status = new java.util.HashMap<>();
        Set<Long> held = new java.util.HashSet<>();
        if (!runIds.isEmpty()) runs.findAllById(runIds).forEach(r -> {
            status.put(r.getId(), r.getStatus());
            if (heldByCapStop(r)) held.add(r.getId());
        });
        boolean anyUnseen = rows.stream().anyMatch(f -> !seenRuns.containsKey(fileKey(f)));
        Set<Long> aiSubtree = anyUnseen ? com.checkba.service.AiAssistantFiles.subtreeIds(a.getProjectId(), files) : Set.of();
        List<ProjectFile> candidates = new ArrayList<>();
        LocalDateTime passable = now().minus(WATERMARK_LAG);
        Long settledThrough = null;
        boolean blocked = false;
        boolean orphans = false;
        for (ProjectFile f : rows) {
            boolean settled;
            List<Long> attached = seenRuns.get(fileKey(f));
            if (attached != null) {
                // 挂着已不存在的运行（复审 R14-1）：这一行按没见过算；全都是这种就当这份文件没见过
                List<Long> live = attached.stream().filter(id -> id == null || status.containsKey(id)).toList();
                if (live.size() != attached.size()) orphans = true;
                attached = live.isEmpty() ? null : live;
            }
            if (attached != null) {
                // 见过：只有挂着的运行都已结束（或不挂运行）才算了结；排队 / 在跑的还可能被暂停撤回
                // 运行中途因上限停下的那次留着的行（G1）也不越过：律师恢复后要把文件放回「没见过」再读一次
                settled = attached.stream().allMatch(id -> id == null || (TERMINAL.contains(status.get(id)) && !held.contains(id)));
            } else if (aiSubtree.contains(f.getId()) || AssignmentEngine.underAssistantFolderByPath(f)
                    || Objects.equals(f.getUserId(), AssignmentOutputs.AGENT_USER_ID)
                    || AssignmentEngine.generatedOrBlank(f.getMetaJson()) || AssignmentEngine.sensitive(f)) {
                settled = true;   // 永远不算新文件
            } else if (!com.checkba.service.ProjectFileAccessService.canAiRead(f)) {
                settled = false;  // kept from the AI: not read now, and still new if a lawyer switches it back
            } else if (f.getFileSize() == null || f.getFileSize() <= 0) {
                settled = false;  // 还没有内容：之后写进内容就算新文件
            } else {
                candidates.add(f);
                settled = false;
            }
            // 进来不到一小时的不越过（见 WATERMARK_LAG）；时间在未来的（时钟回拨）也不越过
            if (settled && (f.getCreatedAt() == null || f.getCreatedAt().isAfter(passable))) settled = false;
            if (!blocked && settled) settledThrough = f.getId();
            else blocked = true;
        }
        return new NewFileScan(candidates, settledThrough, orphans);
    }

    /** 文件在「见过」表里的键：uid，没有 uid 的老行用 id。 */
    static String fileKey(ProjectFile f) {
        return f.getUid() == null || f.getUid().isBlank() ? "id:" + f.getId() : f.getUid();
    }

    /** 列表上的等待文件：生效中与暂停中的新文件交办都报（暂停期间含停在半路留着的文件），名字给前三个。 */
    private Map<String, Object> waitingFilesView(AssistantAssignment a) {
        if (!AssistantAssignment.NEW_FILE.equals(a.getTriggerType())) return null;
        boolean paused = AssistantAssignment.PAUSED.equals(a.getState());
        if (!AssistantAssignment.ACTIVE.equals(a.getState()) && !paused) return null;
        List<ProjectFile> pending = new ArrayList<>(unseenNewFiles(a));
        // 暂停期间（复审 19 跟进 5）：暂停后进来的（没见过）之外，运行中途因上限停下那次留着的文件也在等恢复
        if (paused && seen != null && files != null) {
            Set<String> held = new java.util.HashSet<>(seen.findHeldByCapStop(a.getId()));
            if (!held.isEmpty()) {
                Set<Long> listed = new java.util.HashSet<>();
                pending.forEach(f -> listed.add(f.getId()));
                for (ProjectFile f : files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(a.getProjectId())) {
                    if (!Boolean.TRUE.equals(f.getIsFolder()) && held.contains(fileKey(f)) && listed.add(f.getId())) pending.add(f);
                }
            }
        }
        if (pending.isEmpty()) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("count", pending.size());
        m.put("names", pending.stream().limit(3).map(ProjectFile::getName).toList());
        // 复审 17 F17-4：每份新文件的标识（uid，没有就用行号），前端据此只报新进来的、并按全部新进来的份数说
        m.put("keys", pending.stream().limit(200).map(f -> f.getUid() == null || f.getUid().isBlank() ? "id:" + f.getId() : f.getUid()).toList());
        return m;
    }

    AssignmentCost cost() {
        return cost;
    }
}
