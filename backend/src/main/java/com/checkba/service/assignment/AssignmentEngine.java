// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.util.LogSafe;
import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.model.entity.AssistantAssignmentSeenFile;
import com.checkba.model.entity.PendingRevision;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.ProjectTask;
import com.checkba.repository.AssistantAssignmentRepository;
import com.checkba.repository.AssistantAssignmentRunRepository;
import com.checkba.repository.AssistantAssignmentSeenFileRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectTaskRepository;
import com.checkba.service.AiAssistantFiles;
import com.checkba.service.ai.LateChargeAmounts;
import com.checkba.service.ai.LegalSourceCheck;
import com.checkba.service.AppLanguageScope;
import com.checkba.service.LangText;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectPresence;
import com.checkba.service.ProjectService;
import com.checkba.service.account.AccountException;
import com.checkba.service.revision.PendingRevisionService;
import com.checkba.storage.StorageServiceFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 交办的运行引擎（dev-board#2509，仅桌面端 security.local-mode=true）。
 *
 * <p>三个定时步都只把活交给自己的单线程执行器，调度线程（全局只有 4 个）立刻返回：
 * 触发（每 5 秒：定时 + 新文件扫描；新文件还要落定 15 秒，见 {@link #QUIET}）、派发与收尾（每 3 秒）。
 * 一次扫描只查库：生效中的新文件交办一条查询，每件交办权限两条、水位之后的行一条；水位越过已了结的行
 * （见 {@link AssignmentService#scanNewFiles}），稳态下这一条取回 0 行、到此为止。有新行时再一条「见过」的 IN 查询、
 * 一条按 id 取运行状态；只有真没见过的新文件才查树骨架、读内容算哈希。真正的一轮对话跑在编排器自己的线程池里，
 * 这里只认领、交出去、回头看结束没有。启动时先处理上次遗留的 RUNNING 行，处理完才开始派发。
 *
 * <p>引擎不写、不删、不改任何已有文件，也不往应用外发任何东西；结果只存成新文件。
 */
@Component
public class AssignmentEngine {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AssignmentEngine.class);

    static final int GLOBAL_RUNNING_CAP = 2;
    static final Set<String> PAUSING_CODES = Set.of(AssignmentTexts.NO_BALANCE, AssignmentTexts.NOT_SIGNED_IN,
            AssignmentTexts.NO_ACCESS, AssignmentTexts.NO_OWNER, AssignmentTexts.MODEL_GONE, AssignmentTexts.CAP, AssignmentTexts.COST_UNKNOWN);
    static final Duration QUIET = Duration.ofSeconds(15);
    static final Duration RUN_TIMEOUT = Duration.ofMinutes(15);
    static final Duration COST_REFRESH_EVERY = Duration.ofMinutes(1);
    static final int MAX_FILES_PER_RUN = 20;
    /** 一份文件内容一直读不到时，最多试这么多轮（每轮 5 秒，约 5 分钟），之后本进程内跳过它。 */
    static final int MAX_HASH_ATTEMPTS = 60;
    /** 还在变 / 读不到的那一份最多让整批等这么久，之后别的文件照常触发、它单独留到落定。 */
    static final Duration BATCH_HOLD = Duration.ofMinutes(1);
    static final int MAX_LISTED_PROJECT_FILES = 60;
    private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final AssistantAssignmentRepository assignments;
    private final AssistantAssignmentRunRepository runs;
    private final AssistantAssignmentSeenFileRepository seen;
    private final ProjectFileRepository files;
    private final AssignmentService service;
    private final AssignmentCost cost;
    private final AssignmentRunner runner;
    private final AssignmentOutputs outputs;
    private final TransactionTemplate tx;
    private final boolean localMode;
    private final Clock clock;
    private final Function<ProjectFile, String> hasher;
    private ProjectTaskRepository projectTasks;
    private PendingRevisionService pendingRevisions;
    private MatterAmounts matterAmounts;

    @Autowired(required = false)
    void setMatterAmounts(MatterAmounts matterAmounts) {
        this.matterAmounts = matterAmounts;
    }

    @Autowired(required = false)
    void setProjectTasks(ProjectTaskRepository projectTasks) {
        this.projectTasks = projectTasks;
    }

    @Autowired(required = false)
    void setPendingRevisions(PendingRevisionService pendingRevisions) {
        this.pendingRevisions = pendingRevisions;
    }

    private ProjectPresence presence;

    @Autowired(required = false)
    void setPresence(ProjectPresence presence) {
        this.presence = presence;
    }

    /** 这个进程交给模型、还没收尾的运行。案卷删掉时行已经结束并清空，停它要靠这里。 */
    private final Map<Long, AssistantAssignmentRun> live = new ConcurrentHashMap<>();

    /** 案卷删除已提交：它在跑的运行停下，不再花费用（dev-board#3032）。提交回调里没有事务也不能久等，放到守护线程上取消。 */
    @EventListener
    public void onProjectDeleted(ProjectService.ProjectDeletedEvent event) {
        List<AssistantAssignmentRun> gone = live.values().stream()
                .filter(r -> Long.valueOf(event.projectId()).equals(r.getProjectId())).toList();
        if (gone.isEmpty()) return;
        Thread cancel = new Thread(() -> gone.forEach(this::discard), "assignment-case-deleted");
        cancel.setDaemon(true);
        cancel.start();
    }

    /** 案卷已删的运行：停下模型，内存里也不留；那一行删除时已经结束，不再写。 */
    private void discard(AssistantAssignmentRun r) {
        try {
            if (r.getConversationId() != null) runner.cancel(r);
        } catch (RuntimeException e) {
            log.debug("[Assignment] cancel for a deleted case failed for run {}: {}", r.getId(), LogSafe.why(e));
        }
        release(r);
    }

    /** 事务开头调用：锁住案卷行；true = 案卷已删，什么都不写。 */
    private boolean caseGone(Long projectId) {
        return presence != null && !presence.lock(projectId);
    }

    /** 案卷已删就不存，返回 null。 */
    private AssistantAssignmentRun saveRun(AssistantAssignmentRun r) {
        return presence == null ? runs.save(r) : presence.write(r.getProjectId(), null, () -> runs.save(r));
    }

    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "assignment-engine");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean fireQueued = new AtomicBoolean();
    private final AtomicBoolean dispatchQueued = new AtomicBoolean();
    private final AtomicBoolean recoverQueued = new AtomicBoolean();
    private volatile boolean closing;
    private volatile boolean recovered;
    private volatile LocalDateTime lastCostRefresh;
    private volatile LocalDateTime lastCostKnownCheck;
    private final Map<Long, CachedHash> hashCache = new ConcurrentHashMap<>();
    private final Map<String, Instant> waitingSince = new ConcurrentHashMap<>();
    private final Map<String, Integer> hashFailures = new ConcurrentHashMap<>();
    private final Map<Long, Observation> observations = new ConcurrentHashMap<>();

    private record Observation(LocalDateTime updatedAt, Long size, Instant since) {}

    private record CachedHash(LocalDateTime updatedAt, Long size, String sha) {}

    @Autowired
    AssignmentEngine(AssistantAssignmentRepository assignments, AssistantAssignmentRunRepository runs,
                     AssistantAssignmentSeenFileRepository seen, ProjectFileRepository files,
                     AssignmentService service, AssignmentCost cost, AssignmentRunner runner, AssignmentOutputs outputs,
                     PlatformTransactionManager transactions, StorageServiceFactory storage,
                     @Value("${security.local-mode:false}") boolean localMode) {
        this(assignments, runs, seen, files, service, cost, runner, outputs,
                transactions == null ? null : new TransactionTemplate(transactions), localMode,
                Clock.systemDefaultZone(), f -> sha256Of(storage, f));
    }

    AssignmentEngine(AssistantAssignmentRepository assignments, AssistantAssignmentRunRepository runs,
                     AssistantAssignmentSeenFileRepository seen, ProjectFileRepository files,
                     AssignmentService service, AssignmentCost cost, AssignmentRunner runner, AssignmentOutputs outputs,
                     TransactionTemplate tx, boolean localMode, Clock clock, Function<ProjectFile, String> hasher) {
        this.assignments = assignments;
        this.runs = runs;
        this.seen = seen;
        this.files = files;
        this.service = service;
        this.cost = cost;
        this.runner = runner;
        this.outputs = outputs;
        this.tx = tx;
        this.localMode = localMode;
        this.clock = clock;
        this.hasher = hasher;
        // 「没能读取」的回报点重试时，先看这份文件现在读不读得到（读不到就不排运行、不调模型）
        if (service != null && hasher != null) service.useReadabilityCheck(f -> hasher.apply(f) != null);
    }

    private LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    // ================================================================ scheduling (thin wrappers)

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (!localMode || closing) return;
        worker.execute(() -> safely("recover", this::recover));
    }

    /**
     * 退出（走查 W2）：退出从不等交办。ContextClosedEvent 在 Web 服务器优雅停机之前发布——此刻起不再接 tick、
     * 不再派发、不再收尾（不在关库途中写文件和运行行），工作线程立刻停。正在跑的那一轮在一条后台守护线程上取消
     * （模型的流式请求挂在 OkHttp 的非守护线程上，不取消它进程就要等这一轮自己跑完），不等它取消完。
     * 运行行保持 RUNNING，下次启动由 {@link #recover()} 记为中断。
     */
    @org.springframework.context.event.EventListener(org.springframework.context.event.ContextClosedEvent.class)
    public void onContextClosed(org.springframework.context.event.ContextClosedEvent event) {
        // 只认根上下文的关闭（复审 S1-B）：子上下文（若有）关闭不是退出
        if (event != null && event.getApplicationContext().getParent() != null) return;
        onContextClosed();
    }

    void onContextClosed() {
        if (!localMode || closing) return;
        closing = true;
        worker.shutdownNow();
        Thread cancel = new Thread(() -> {
            try {
                for (AssistantAssignmentRun r : runs.findByStatus(AssistantAssignmentRun.RUNNING)) {
                    try {
                        runner.cancel(r);
                    } catch (RuntimeException e) {
                        log.debug("[Assignment] cancel on exit failed for run {}: {}", r.getId(), LogSafe.why(e));
                    }
                }
            } catch (RuntimeException e) {
                log.debug("[Assignment] cancel on exit skipped: {}", LogSafe.why(e));
            }
        }, "assignment-exit-cancel");
        cancel.setDaemon(true);
        cancel.start();
    }

    boolean closing() {
        return closing;
    }

    @Scheduled(fixedDelay = 5_000, initialDelay = 20_000)
    public void triggerTick() {
        if (!localMode || closing) return;
        if (!recovered) {
            retryRecover();
            return;
        }
        submit(fireQueued, () -> {
            safely("schedule", this::fireDueSchedules);
            safely("date", this::fireDueDateApproaching);
            safely("sweep", this::sweepNewFiles);
        });
    }

    @Scheduled(fixedDelay = 3_000, initialDelay = 10_000)
    public void dispatchTick() {
        if (!localMode || closing) return;
        if (!recovered) {
            retryRecover();
            return;
        }
        submit(dispatchQueued, () -> safely("dispatch", this::dispatch));
    }

    /** 启动时的恢复没成功（review 8）：每次 tick 再试，成功之前不触发、不派发。 */
    private void retryRecover() {
        submit(recoverQueued, () -> safely("recover", this::recover));
    }

    private void submit(AtomicBoolean queued, Runnable body) {
        if (!queued.compareAndSet(false, true)) return;
        try {
            worker.execute(() -> {
                try { body.run(); } finally { queued.set(false); }
            });
        } catch (RuntimeException e) {
            queued.set(false);
        }
    }

    private static void safely(String step, Runnable body) {
        try {
            body.run();
        } catch (RuntimeException e) {
            log.warn("[Assignment] {} step failed: {}", step, LogSafe.why(e));
        }
    }

    // ================================================================ 1. trigger: schedules

    /** 到点的定时交办入队一次，再把 nextFireAt 推到现在之后；错过几次也只补这一次。返回新入队的条数。 */
    int fireDueSchedules() {
        if (!localMode || closing) return 0;
        LocalDateTime now = now();
        service.resumeCapPausedInNewMonth(now);
        // 「花费算不出」暂停的，每分钟复查一次（结算可能要联网）
        if (lastCostKnownCheck == null || !now.isBefore(lastCostKnownCheck.plus(COST_REFRESH_EVERY))) {
            lastCostKnownCheck = now;
            service.resumeWhenCostKnown(now);
        }
        int queued = 0;
        for (AssistantAssignment a : assignments.findByStateAndTriggerTypeAndNextFireAtLessThanEqual(
                AssistantAssignment.ACTIVE, AssistantAssignment.SCHEDULE, now)) {
            if (!stepDue(a, now)) continue;
            try {
                if (fireDue(a, now)) queued++;
                stepSucceeded(a);
            } catch (RuntimeException e) {
                // 一件交办出错不拦别的（复审 R14-1）；连续出错的退避、到次数暂停（复审 15 F15-2）
                stepFailed(a, "schedule", e, now);
            }
        }
        return queued;
    }

    /** 日期临近交办：先同步关联项目日程的日期变更，再到点单次触发（幂等、关机单次补跑、过目标日自动结束）。 */
    int fireDueDateApproaching() {
        if (!localMode || closing) return 0;
        return fireDueDateApproaching(now());
    }

    private int fireDueDateApproaching(LocalDateTime now) {
        if (projectTasks != null) {
            for (AssistantAssignment a : assignments.findByStateAndTriggerType(
                    AssistantAssignment.ACTIVE, AssistantAssignment.DATE_APPROACHING)) {
                if (a.getSourceTaskId() == null) continue;
                try {
                    ProjectTask task = projectTasks.findById(a.getSourceTaskId()).orElse(null);
                    if (task != null && Objects.equals(a.getProjectId(), task.getProjectId())
                            && task.getDueDate() != null && !task.getDueDate().equals(a.getTargetDate())) {
                        String newLabel = (a.getTargetLabel() == null || a.getTargetLabel().isBlank())
                                ? task.getTitle() : a.getTargetLabel();
                        if (newLabel != null && newLabel.length() > AssignmentDraft.MAX_TARGET_LABEL) {
                            newLabel = newLabel.substring(0, AssignmentDraft.MAX_TARGET_LABEL).strip();
                        }
                        LocalDateTime newFire = AssignmentSchedule.fireAtForDateApproaching(
                                task.getDueDate(), a.getLeadDays(), a.getTimeOfDay());
                        assignments.syncDateTriggerFromTask(a.getId(), a.getTargetDate(), task.getDueDate(), newLabel, newFire, now);
                    }
                } catch (RuntimeException e) {
                    log.warn("[Assignment] sync linked task {} failed for assignment {}: {}",
                            a.getSourceTaskId(), a.getId(), LogSafe.why(e));
                }
            }
        }
        int queued = 0;
        for (AssistantAssignment a : assignments.findByStateAndTriggerTypeAndNextFireAtLessThanEqual(
                AssistantAssignment.ACTIVE, AssistantAssignment.DATE_APPROACHING, now)) {
            if (!stepDue(a, now)) continue;
            try {
                if (fireDueDate(a, now)) queued++;
                stepSucceeded(a);
            } catch (RuntimeException e) {
                stepFailed(a, "date", e, now);
            }
        }
        return queued;
    }

    private boolean fireDueDate(AssistantAssignment a, LocalDateTime now) {
        LocalDateTime due = a.getNextFireAt();
        if (due == null || a.getTargetDate() == null) return false;
        // 关机期间已过目标日期：不再有意义，直接转入 COMPLETED，不烧模型费用
        if (now.toLocalDate().isAfter(a.getTargetDate())) {
            assignments.completeExpiredDateTrigger(a.getId(), due, now);
            return false;
        }
        String baseKey = "date:" + a.getTargetDate();
        List<AssistantAssignmentRun> attempts = runs.findDateTriggerAttempts(a.getId(), baseKey);
        String key = baseKey;
        if (!attempts.isEmpty()) {
            // 任意一次尝试（含 :rN 恢复运行）已经成功：直接转入 COMPLETED，绝不重跑
            if (attempts.stream().anyMatch(r -> AssistantAssignmentRun.SUCCEEDED.equals(r.getStatus()))) {
                assignments.completeExpiredDateTrigger(a.getId(), due, now);
                return false;
            }
            // 只看最近一次尝试：正在排队/运行，或已发过模型请求/非预检暂停型失败（律师可在回报里点重试），绝不再自动触发
            AssistantAssignmentRun latest = attempts.get(0);
            boolean preCheckPaused = AssistantAssignmentRun.FAILED.equals(latest.getStatus())
                    && latest.getConversationId() == null && Boolean.TRUE.equals(latest.getPausedAssignment());
            if (!preCheckPaused) {
                assignments.claimDateTrigger(a.getId(), due, now);
                return false;
            }
            // 仅当最近一次尝试是未调模型的预检暂停（如上限/余额不足），分配下一个恢复键 :r(max+1) 补跑一次
            int maxN = 1;
            String prefix = baseKey + ":r";
            for (AssistantAssignmentRun attempt : attempts) {
                String k = attempt.getIdempotencyKey();
                if (k != null && k.startsWith(prefix)) {
                    try {
                        maxN = Math.max(maxN, Integer.parseInt(k.substring(prefix.length())));
                    } catch (NumberFormatException ignored) {
                        // 非数字后缀忽略
                    }
                }
            }
            key = prefix + (maxN + 1);
        }
        boolean pending = runs.countByAssignmentIdAndStatusInAndIdempotencyKeyStartingWith(a.getId(),
                List.of(AssistantAssignmentRun.QUEUED, AssistantAssignmentRun.RUNNING), "date:") > 0;
        if (assignments.claimDateTrigger(a.getId(), due, now) != 1) return false;
        if (pending) return false;
        ObjectNode detail = JSON.createObjectNode()
                .put("targetDate", a.getTargetDate().toString())
                .put("leadDays", a.getLeadDays() == null ? 0 : a.getLeadDays())
                .put("scheduledFor", due.format(MINUTE));
        if (a.getTargetLabel() != null && !a.getTargetLabel().isBlank()) {
            detail.put("targetLabel", a.getTargetLabel());
        }
        return enqueue(a, key, detail, List.of()) != null;
    }

    private boolean fireDue(AssistantAssignment a, LocalDateTime now) {
        {
            LocalDateTime due = a.getNextFireAt();
            // 已有一条定时运行在排队或在跑（review 7）：只把时间推过去，不再补第二条
            boolean pending = runs.countByAssignmentIdAndStatusInAndIdempotencyKeyStartingWith(a.getId(),
                    List.of(AssistantAssignmentRun.QUEUED, AssistantAssignmentRun.RUNNING), "sched:") > 0;
            // 先定点推进再入队：律师此刻删除或暂停了它，这一步落空，不入队也不写回 ACTIVE
            if (assignments.advanceSchedule(a.getId(), due, AssignmentSchedule.nextAfter(a, now), now) != 1) return false;
            if (pending) return false;
            ObjectNode detail = JSON.createObjectNode().put("scheduledFor", due.format(MINUTE));
            return enqueue(a, "sched:" + due, detail, List.of()) != null;
        }
    }

    // ================================================================ 1. trigger: new files

    /** 扫描新文件。返回新入队的运行条数。 */
    int sweepNewFiles() {
        if (!localMode || closing) return 0;
        LocalDateTime now = now();
        int queued = 0;
        for (AssistantAssignment a : assignments.findByStateAndTriggerType(AssistantAssignment.ACTIVE, AssistantAssignment.NEW_FILE)) {
            if (!stepDue(a, now)) continue;
            try {
                if (sweep(a, now)) queued++;
                stepSucceeded(a);
            } catch (RuntimeException e) {
                stepFailed(a, "sweep", e, now);
            }
        }
        return queued;
    }

    // ================================================================ one instruction failing again and again

    /** 连续出错几次就暂停（复审 15 F15-2）。 */
    static final int STEP_FAILURE_LIMIT = 5;
    /** 第 n 次出错后隔多久再试（前 4 次用到；第 5 次就暂停）。 */
    static final Duration[] STEP_BACKOFF = {Duration.ofSeconds(5), Duration.ofSeconds(15), Duration.ofSeconds(45),
            Duration.ofMinutes(2), Duration.ofMinutes(5)};
    /** 出错暂停那条回报的幂等键前缀（每次暂停一条，键里带暂停的时刻）。 */
    static final String ERROR_KEY = "error:";

    /** 这一轮该不该试这件交办：出错退避期间跳过。 */
    private static boolean stepDue(AssistantAssignment a, LocalDateTime now) {
        return a.getFailureRetryAt() == null || !now.isBefore(a.getFailureRetryAt());
    }

    private void stepSucceeded(AssistantAssignment a) {
        if (a.getFailureCount() == null && a.getFailureRetryAt() == null) return;
        try {
            assignments.clearStepFailures(a.getId());
        } catch (RuntimeException e) {
            log.warn("[Assignment] could not clear failures for assignment {}: {}", a.getId(), LogSafe.why(e));
        }
    }

    /**
     * 这件交办的这一步又出错了：日志记一次（每次尝试一行，技术细节只在日志），次数加一、退避；连续第
     * {@value #STEP_FAILURE_LIMIT} 次就以 ERROR 暂停，并在待处理里留一条回报（不调模型、不计费）。
     * 次数存在交办行上，重启不归零。自己出错也不拦别的交办。
     */
    private void stepFailed(AssistantAssignment a, String step, RuntimeException cause, LocalDateTime now) {
        int failures = (a.getFailureCount() == null ? 0 : a.getFailureCount()) + 1;
        log.warn("[Assignment] {} failed for assignment {} ({} of {} in a row): {}", step, a.getId(), failures,
                STEP_FAILURE_LIMIT, LogSafe.why(cause), LogSafe.trace(cause));
        try {
            if (failures >= STEP_FAILURE_LIMIT) {
                pauseForError(a, now);
            } else {
                assignments.noteStepFailure(a.getId(), now.plus(STEP_BACKOFF[Math.min(failures, STEP_BACKOFF.length) - 1]));
            }
        } catch (RuntimeException e) {
            log.warn("[Assignment] could not record the failure of assignment {}: {}", a.getId(), LogSafe.why(e));
        }
    }

    /**
     * 以 ERROR 暂停，与回报同一个事务：暂停只在仍是 ACTIVE 时生效（与别的引擎暂停同一个条件更新），生效了才写那一条
     * FAILED 回报——每次暂停恰好一条，重启、重复的轮次都不会多出第二条。排队的运行照常撤掉。
     */
    private void pauseForError(AssistantAssignment a, LocalDateTime now) {
        Runnable write = () -> {
            if (caseGone(a.getProjectId())) return;
            if (assignments.pauseIfActive(a.getId(), AssignmentTexts.ERROR, now) != 1) return;
            assignments.clearStepFailures(a.getId());
            AssistantAssignmentRun r = new AssistantAssignmentRun();
            r.setAssignmentId(a.getId());
            r.setProjectId(a.getProjectId());
            r.setUserId(a.getUserId());
            r.setIdempotencyKey(ERROR_KEY + now.format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME));
            r.setTriggerType(a.getTriggerType());
            r.setTriggerDetail(JSON.createObjectNode().put("error", true).toString());
            r.setStatus(AssistantAssignmentRun.FAILED);
            r.setFailureCode(AssignmentTexts.ERROR);
            r.setCostState(AssistantAssignmentRun.COST_NONE);
            r.setPausedAssignment(true);
            r.setQueuedAt(now);
            r.setFinishedAt(now);
            runs.save(r);
        };
        if (tx == null) write.run();
        else tx.executeWithoutResult(status -> write.run());
        service.closeQueued(a.getId());
    }

    private record Candidate(ProjectFile file, String key, String sha) {}

    private boolean sweep(AssistantAssignment a, LocalDateTime now) {
        if (!service.canUse(a.getProjectId(), a.getUserId())) return false;
        // 候选口径与列表上的「有 N 份新文件」共用 AssignmentService.unseenNewFiles（拍摄走查 F1）：
        // 新文件按行号水位找（review 1：系统时钟回拨后进来的行，createdAt 可能早于设立时间，按时间比会永远漏掉）；
        // AI 助手文件夹整棵子树、交办自己的产出、空白新建、脱敏恢复包、空文件都不算；一个文件（uid）对一条交办
        // 最多触发一次，已经见过的 uid 一次查询去掉。只查库：没有新行时到此为止，不读文件、不算哈希、不查树骨架。
        AssignmentService.NewFileScan scan = service.scanNewFiles(a);
        // 见过表里挂着已不存在的运行（暂停撤掉排队运行时，两步删除之间崩溃留下的，复审 R14-1）：那份文件按没见过处理，
        // 先把这些孤儿行清掉再扫一遍，文件照常读一次（安全的方向）
        if (scan.orphans()) {
            seen.deleteOrphaned(a.getId());
            scan = service.scanNewFiles(a);
        }
        // 水位越过已了结的那一段（拍摄走查 F1 复审）：稳态下一次扫描只取比最后一份了结的文件更新的行，通常是 0 行
        if (a.getFileWatermark() != null && scan.settledThrough() != null && scan.settledThrough() > a.getFileWatermark()) {
            try {
                assignments.advanceFileWatermark(a.getId(), a.getFileWatermark(), scan.settledThrough());
            } catch (RuntimeException e) {
                // 水位没推上去只是下一轮多取几行，扫描照常
                log.warn("[Assignment] watermark advance failed for assignment {}: {}", a.getId(), LogSafe.why(e));
            }
        }
        List<ProjectFile> candidates = scan.candidates();
        if (candidates.isEmpty()) return false;
        // 一起进来的几个文件合成一次运行：还在变（或内容还读不到）的那一份，先让整批等它最多 BATCH_HOLD；
        // 过了还不行就把它单独留下、别的照常触发（review 1：一份坏文件 / 一直在写的文件不能堵住别的）。
        // 「还在变」看两次扫描之间 (updatedAt, size) 有没有动、按真实流逝的时间算，不怕系统时钟回拨。
        Instant instant = clock.instant();
        List<ProjectFile> settled = new ArrayList<>();
        for (ProjectFile f : candidates) {
            if (!settled(f, now, instant)) {
                if (waiting(a, f, instant)) return false;
                continue;
            }
            settled.add(f);
        }
        List<Candidate> fresh = new ArrayList<>();
        List<Candidate> duplicates = new ArrayList<>();
        Set<String> inBatch = new java.util.HashSet<>();
        // 内容读不到、这一批不等它了的文件（uid）：记在这次运行上，回报里说「有 N 份没能读取」（拍摄走查：不许悄悄跳过）
        List<String> held = new ArrayList<>();
        for (ProjectFile f : settled) {
            String sha = hashOf(f);
            if (sha == null) {
                // 内容读不到：试满 MAX_HASH_ATTEMPTS 轮（约 5 分钟）就放弃这一份，并在消息中心留一条「没能读取」的回报
                if (hashFailures.merge(holdKey(a, f), 1, Integer::sum) >= MAX_HASH_ATTEMPTS) {
                    try {
                        recordUnreadable(a, f, now);
                    } catch (RuntimeException e) {
                        // 这一条没记上：下一轮再试（hashFailures 已清，约 5 分钟后），别的文件照常
                        log.warn("[Assignment] could not record unreadable file {} for assignment {}: {}", f.getId(), a.getId(), LogSafe.why(e));
                    }
                    held.add(keyOf(f));
                    continue;
                }
                if (waiting(a, f, instant)) return false;
                held.add(keyOf(f));
                continue;
            }
            waitingSince.remove(holdKey(a, f));
            hashFailures.remove(holdKey(a, f));
            String key = keyOf(f);
            if (seen.existsByAssignmentIdAndSha256(a.getId(), sha)) {
                // 同样的内容换了个 uid（复制、另存）：不触发，记下这个 uid，下一轮不用再算一遍哈希
                markSeen(a, key, sha);
                continue;
            }
            if (!inBatch.add(sha)) {
                duplicates.add(new Candidate(f, key, sha));
                continue;
            }
            fresh.add(new Candidate(f, key, sha));
        }
        if (fresh.isEmpty()) return false;
        // 每件交办最多一条排队的运行，一次最多读 MAX_FILES_PER_RUN 份、按进来的先后（P1-2，协调方定的规则）：
        // 已有一条在排队就往里补到上限；装不下的不记为见过，留到下一次运行，回报里写明有几份排在后面。
        // 一次大批导入就这样一条接一条地跑完，月上限与暂停照常能把它停住。
        AssistantAssignmentRun queued = runs.findByAssignmentIdAndStatus(a.getId(), AssistantAssignmentRun.QUEUED).stream()
                .filter(r -> r.getIdempotencyKey() != null && r.getIdempotencyKey().startsWith("files:"))
                .findFirst().orElse(null);
        if (queued != null) {
            mergeInto(a, queued, fresh, duplicates, held);
            return false;
        }
        List<Candidate> read = fresh.size() > MAX_FILES_PER_RUN ? fresh.subList(0, MAX_FILES_PER_RUN) : fresh;
        List<String> keys = read.stream().map(c -> c.key() + "@" + c.sha()).sorted().toList();
        String idem = "files:" + sha256Hex(String.join("\n", keys).getBytes(StandardCharsets.UTF_8));
        // 同一批文件第二次读（上次没开始就因上限等暂停、文件已放回）：键加序号；去重靠同一事务里写的「见过」
        String base = idem;
        for (int n = 2; runs.findByAssignmentIdAndIdempotencyKey(a.getId(), idem).isPresent(); n++) idem = base + ":" + n;
        ObjectNode detail = JSON.createObjectNode();
        ArrayNode list = detail.putArray("files");
        for (Candidate c : read) list.addObject().put("id", c.file().getId()).put("name", c.file().getName()).put("uid", c.key());
        if (fresh.size() > read.size()) detail.put(WAITING, fresh.size() - read.size());
        if (!held.isEmpty()) held.forEach(detail.putArray(HELD)::add);
        return enqueue(a, idem, detail, withCopies(read, duplicates)) != null;
    }

    static final String WAITING = "waiting";
    /** 触发记录里：这一批里内容读不到、没等它的文件 uid。回报按其中已记为「没能读取」的份数补一句。 */
    static final String HELD = "held";
    /** 「没能读取」那条回报的幂等键前缀：一件交办、一个文件（uid）只有一条，重启、重试都不会多出第二条。 */
    static final String UNREADABLE_KEY = "unreadable:";
    /** 见过表里「读不到、已放弃」的内容标记（不是真的哈希，不会撞上任何文件的 sha256）。 */
    static final String UNREADABLE_SHA = "unreadable";

    /**
     * 引擎读不到一份文件、真的放弃了（落定之后又试了约 5 分钟）：留一条「没能读取」的回报（拍摄走查：悄悄跳过一份文件
     * 是这个功能最坏的结果）。一行 FAILED 运行（UNREADABLE、不调模型、不计费）+ 一行见过（挂在这次运行上）：
     * 放弃的状态存进库，重启后不再试、不再多出一条；水位与「在等」都按见过表判断。
     */
    private void recordUnreadable(AssistantAssignment a, ProjectFile f, LocalDateTime now) {
        String key = keyOf(f);
        String idem = UNREADABLE_KEY + key;
        hashFailures.remove(holdKey(a, f));
        waitingSince.remove(holdKey(a, f));
        log.warn("[Assignment] file {} could not be read for assignment {}; recorded as not processed", f.getId(), a.getId());
        if (runs.findByAssignmentIdAndIdempotencyKey(a.getId(), idem).isPresent()) return;
        Runnable write = () -> {
            if (caseGone(a.getProjectId())) return;
            if (!AssistantAssignment.ACTIVE.equals(assignments.stateOf(a.getId()))) return;
            AssistantAssignmentRun r = new AssistantAssignmentRun();
            r.setAssignmentId(a.getId());
            r.setProjectId(a.getProjectId());
            r.setUserId(a.getUserId());
            r.setIdempotencyKey(idem);
            r.setTriggerType(a.getTriggerType());
            ObjectNode detail = JSON.createObjectNode();
            detail.putArray("files").addObject().put("id", f.getId()).put("name", f.getName()).put("uid", key);
            detail.put("unreadable", true);
            r.setTriggerDetail(detail.toString());
            r.setStatus(AssistantAssignmentRun.FAILED);
            r.setFailureCode(AssignmentTexts.UNREADABLE);
            r.setFailureMessage(f.getName());
            r.setCostState(AssistantAssignmentRun.COST_NONE);
            r.setQueuedAt(now);
            r.setFinishedAt(now);
            r = runs.save(r);
            saveSeen(a, key, UNREADABLE_SHA, r.getId());
        };
        try {
            if (tx == null) write.run();
            else tx.executeWithoutResult(status -> write.run());
        } catch (DataIntegrityViolationException race) {
            // 另一处已经记过
        }
    }

    /** 这次要读的，加上与它们内容相同的副本（副本不另读，跟着记为见过）。 */
    private static List<Candidate> withCopies(List<Candidate> read, List<Candidate> duplicates) {
        Set<String> shas = new java.util.HashSet<>();
        read.forEach(c -> shas.add(c.sha()));
        List<Candidate> out = new ArrayList<>(read);
        duplicates.stream().filter(d -> shas.contains(d.sha())).forEach(out::add);
        return out;
    }

    /** 并进已在排队的那条：补到上限为止；装不下的留着不记见过，只在 waiting 里记份数。 */
    private void mergeInto(AssistantAssignment a, AssistantAssignmentRun queued, List<Candidate> fresh, List<Candidate> duplicates,
                           List<String> held) {
        ObjectNode detail;
        try {
            detail = queued.getTriggerDetail() != null && JSON.readTree(queued.getTriggerDetail()) instanceof ObjectNode o
                    ? o : JSON.createObjectNode();
        } catch (Exception e) {
            detail = JSON.createObjectNode();
        }
        ArrayNode list = detail.has("files") && detail.get("files").isArray() ? (ArrayNode) detail.get("files") : detail.putArray("files");
        int room = Math.max(0, MAX_FILES_PER_RUN - list.size());
        List<Candidate> added = fresh.size() > room ? fresh.subList(0, room) : fresh;
        for (Candidate c : added) list.addObject().put("id", c.file().getId()).put("name", c.file().getName()).put("uid", c.key());
        int waiting = fresh.size() - added.size();
        if (waiting > 0) detail.put(WAITING, waiting);
        else detail.remove(WAITING);
        boolean heldAdded = false;
        if (!held.isEmpty()) {
            ArrayNode h = detail.has(HELD) && detail.get(HELD).isArray() ? (ArrayNode) detail.get(HELD) : detail.putArray(HELD);
            Set<String> have = new java.util.HashSet<>();
            h.forEach(n -> have.add(n.asText()));
            for (String uid : held) if (have.add(uid)) { h.add(uid); heldAdded = true; }
        }
        if (added.isEmpty() && !heldAdded && waiting == detailWaiting(queued)) return;   // 没变化
        final ObjectNode merged = detail;
        final List<Candidate> seenNow = withCopies(added, duplicates);
        Runnable write = () -> {
            if (caseGone(a.getProjectId())) return;
            if (!AssistantAssignment.ACTIVE.equals(assignments.stateOf(a.getId()))) return;
            AssistantAssignmentRun current = runs.findById(queued.getId()).orElse(null);
            if (current == null || !AssistantAssignmentRun.QUEUED.equals(current.getStatus())) {
                throw new IllegalStateException("queued run " + queued.getId() + " is no longer queued");
            }
            current.setTriggerDetail(merged.toString());
            runs.save(current);
            for (Candidate c : seenNow) saveSeen(a, c.key(), c.sha(), current.getId());
        };
        if (tx == null) write.run();
        else tx.executeWithoutResult(status -> write.run());
    }

    private static int detailWaiting(AssistantAssignmentRun r) {
        try {
            return r.getTriggerDetail() == null ? 0 : JSON.readTree(r.getTriggerDetail()).path(WAITING).asInt(0);
        } catch (Exception e) {
            return 0;
        }
    }

    /** 落定了：最后一次修改已在 15 秒前；或者连续两次扫描之间没动过、且真实时间已过 15 秒（时钟回拨后的「未来」时间也认）。 */
    private boolean settled(ProjectFile f, LocalDateTime now, Instant instant) {
        LocalDateTime last = lastChange(f);
        Observation seenBefore = observations.get(f.getId());
        if (seenBefore == null || !Objects.equals(seenBefore.updatedAt(), f.getUpdatedAt())
                || !Objects.equals(seenBefore.size(), f.getFileSize())) {
            observations.put(f.getId(), new Observation(f.getUpdatedAt(), f.getFileSize(), instant));
            seenBefore = observations.get(f.getId());
        }
        if (!last.isAfter(now.minus(QUIET)) && !last.isAfter(now)) return true;
        return !seenBefore.since().plus(QUIET).isAfter(instant);
    }

    /** 这一份还没好：等它不超过 BATCH_HOLD（整批一起等，true）；超过了就不等它（false）。 */
    private boolean waiting(AssistantAssignment a, ProjectFile f, Instant instant) {
        Instant since = waitingSince.computeIfAbsent(holdKey(a, f), k -> instant);
        return since.plus(BATCH_HOLD).isAfter(instant);
    }

    static boolean underAssistantFolderByPath(ProjectFile f) {
        String path = f.getFilePath();
        if (path == null || path.isBlank()) return false;
        String p = path.replace('\\', '/');
        String seg = AiAssistantFiles.FOLDER_NAME;
        return p.startsWith(seg + "/") || p.contains("/" + seg + "/");
    }

    static boolean sensitive(ProjectFile f) {
        // 与 FileTools / FileContextLoader 同口径（review 11）：脱敏恢复包与映射表不是案件材料
        return Boolean.TRUE.equals(f.getSensitiveMapping())
                || com.checkba.service.sensitive.SensitiveRecoveryKit.isRecoveryFile(f.getName())
                || com.checkba.service.sensitive.SensitiveRecoveryKit.isRecoveryFile(f.getFilePath());
    }

    private static String holdKey(AssistantAssignment a, ProjectFile f) {
        return a.getId() + ":" + f.getId();
    }

    private static String keyOf(ProjectFile f) {
        return f.getUid() == null || f.getUid().isBlank() ? "id:" + f.getId() : f.getUid();
    }

    private void markSeen(AssistantAssignment a, String key, String sha) {
        try {
            if (presence == null) saveSeen(a, key, sha, null);
            else presence.write(a.getProjectId(), null, () -> {
                saveSeen(a, key, sha, null);
                return null;
            });
        } catch (DataIntegrityViolationException race) {
            // 另一处已经记过
        }
    }

    private void saveSeen(AssistantAssignment a, String key, String sha, Long runId) {
        AssistantAssignmentSeenFile s = new AssistantAssignmentSeenFile();
        s.setAssignmentId(a.getId());
        s.setFileUid(key);
        s.setSha256(sha);
        s.setRunId(runId);
        s.setCreatedAt(now());
        seen.save(s);
    }

    private static LocalDateTime lastChange(ProjectFile f) {
        LocalDateTime c = f.getCreatedAt(), u = f.getUpdatedAt();
        if (c == null) return u == null ? LocalDateTime.MIN : u;
        return u != null && u.isAfter(c) ? u : c;
    }

    static boolean generatedOrBlank(String metaJson) {
        if (metaJson == null || metaJson.isBlank()) return false;
        try {
            String origin = JSON.readTree(metaJson).path("origin").asText("");
            return "blank".equals(origin) || "assignment".equals(origin);
        } catch (Exception e) {
            return false;
        }
    }

    private String hashOf(ProjectFile f) {
        CachedHash cached = hashCache.get(f.getId());
        if (cached != null && Objects.equals(cached.updatedAt(), f.getUpdatedAt()) && Objects.equals(cached.size(), f.getFileSize())) {
            return cached.sha();
        }
        String sha = hasher.apply(f);
        if (sha != null) hashCache.put(f.getId(), new CachedHash(f.getUpdatedAt(), f.getFileSize(), sha));
        return sha;
    }

    /** 同一事务里写 seen_file 与一条 QUEUED 运行；幂等键撞了就什么都不写。 */
    private AssistantAssignmentRun enqueue(AssistantAssignment a, String key, JsonNode detail, List<Candidate> seenFiles) {
        if (runs.findByAssignmentIdAndIdempotencyKey(a.getId(), key).isPresent()) return null;
        Supplier<AssistantAssignmentRun> write = () -> {
            if (caseGone(a.getProjectId())) return null;
            // 同一事务里复核（review 3）：扫描 / 算哈希期间律师暂停或删除了它，就什么都不写
            if (!AssistantAssignment.ACTIVE.equals(assignments.stateOf(a.getId()))) return null;
            AssistantAssignmentRun r = new AssistantAssignmentRun();
            r.setAssignmentId(a.getId());
            r.setProjectId(a.getProjectId());
            r.setUserId(a.getUserId());
            r.setIdempotencyKey(key);
            r.setTriggerType(a.getTriggerType());
            r.setTriggerDetail(detail.toString());
            r.setStatus(AssistantAssignmentRun.QUEUED);
            r.setQueuedAt(now());
            r = runs.save(r);
            for (Candidate c : seenFiles) saveSeen(a, c.key(), c.sha(), r.getId());
            return r;
        };
        try {
            return tx == null ? write.get() : tx.execute(status -> write.get());
        } catch (DataIntegrityViolationException race) {
            return null;
        }
    }

    // ================================================================ 2 + 3. dispatch and harvest

    /** 先收尾在跑的，再按全局 2 个、每件交办 1 个的上限认领排队的。 */
    void dispatch() {
        if (!localMode || closing) return;
        LocalDateTime now = now();
        for (AssistantAssignmentRun r : runs.findByStatus(AssistantAssignmentRun.RUNNING)) {
            try {
                checkRunning(r, now);
            } catch (RuntimeException e) {
                log.warn("[Assignment] harvest failed for run {}: {}", r.getId(), LogSafe.why(e));
            }
        }
        long running = runs.countByStatus(AssistantAssignmentRun.RUNNING);
        for (AssistantAssignmentRun r : runs.findByStatusOrderByQueuedAtAsc(AssistantAssignmentRun.QUEUED)) {
            if (running >= GLOBAL_RUNNING_CAP) break;
            try {
                running += dispatchOne(r, now, running);
            } catch (RuntimeException e) {
                // 一条排队运行出错不拦别的（复审 R14-1）；已认领成 RUNNING 的记为没能开始
                log.warn("[Assignment] dispatch failed for run {}: {}", r.getId(), LogSafe.why(e));
                try {
                    fail(r, AssignmentTexts.START_FAILED, null, now, null);
                } catch (RuntimeException ignored) {
                    log.debug("[Assignment] could not mark run {} failed: {}", r.getId(), ignored.toString());
                }
            }
        }
        if (lastCostRefresh == null || !now.isBefore(lastCostRefresh.plus(COST_REFRESH_EVERY))) {
            lastCostRefresh = now;
            cost.refreshRecentAsync();
        }
    }

    /** 认领并开始一条排队的运行；返回这次多占的在跑名额（0 或 1）。 */
    private int dispatchOne(AssistantAssignmentRun r, LocalDateTime now, long running) {
        {
            AssistantAssignment a = assignments.findById(r.getAssignmentId()).orElse(null);
            if (a == null || AssistantAssignment.DELETED.equals(a.getState())) {
                runs.deleteIfQueued(r.getId());
                return 0;
            }
            // 暂停中的交办只跑律师亲手点的重试；别的排队运行撤掉，不留到恢复后一口气补跑（P1-2）
            if (AssistantAssignment.PAUSED.equals(a.getState()) && !r.getIdempotencyKey().startsWith("retry:")) {
                service.closeQueued(a.getId());
                return 0;
            }
            if (runs.countByAssignmentIdAndStatus(a.getId(), AssistantAssignmentRun.RUNNING) > 0) return 0;
            if (runs.claim(r.getId(), now) != 1) return 0;
            AssistantAssignmentRun claimed = runs.findById(r.getId()).orElse(null);
            if (claimed == null) return 0;
            return startClaimed(claimed, a, now) ? 1 : 0;
        }
    }

    /** 预检 + 交给编排器。没能开始（预检不过）返回 false。 */
    private boolean startClaimed(AssistantAssignmentRun r, AssistantAssignment a, LocalDateTime now) {
        if (presence != null && !presence.exists(r.getProjectId())) return false;   // 案卷已删：不调模型
        return Boolean.TRUE.equals(AppLanguageScope.call(a.getAppLanguage(), () -> {
            if (!service.canUse(a.getProjectId(), a.getUserId())) {
                fail(r, AssignmentTexts.NO_ACCESS, null, now, AssignmentTexts.NO_ACCESS);
                return false;
            }
            if (!service.hasOwner(a.getProjectId())) {
                fail(r, AssignmentTexts.NO_OWNER, null, now, AssignmentTexts.NO_OWNER);
                return false;
            }
            // 负责范围收窄后这件交办仍归原助理：照常运行、归属不变（律师设的交办不因此停掉或换人），记一行日志
            if (!service.coveredByItsAssistant(a)) {
                log.info("[Assignment] {} runs under assistant {} although project {} is no longer in its scope",
                        a.getId(), a.getAssistantId(), a.getProjectId());
            }
            // 上限闸（复审 4）：null = 可以跑；CAP = 到了上限；COST_UNKNOWN = 花费算不出，不能确认没超
            String block = cost.capBlock(a, now);
            if (block != null) {
                // 上限里含有暂记的、还没确认的运行时，回报写清楚（协调方规则 4）；暂停原因仍是 CAP
                int unconfirmed = AssignmentTexts.CAP.equals(block) ? cost.monthSpent(a, now).unconfirmedRuns() : 0;
                if (unconfirmed > 0) fail(r, AssignmentTexts.CAP_UNCONFIRMED, String.valueOf(unconfirmed), now, block);
                else fail(r, block, null, now, block);
                return false;
            }
            try {
                runner.ensurePaidAccess(a.getUserId());
            } catch (AccountException e) {
                String pause = accountPause(e);
                fail(r, pause != null ? pause : "ACCOUNT", pause != null ? null : e.getMessage(), now, pause);
                return false;
            }
            // 先签发会话并落到运行行上，再提交（P2）：提交后应用退出，重启时知道这次可能已经计费，
            // 成本按「结算中」处理、由结算查实，不当成没花钱
            AssignmentRunner.Started started;
            AssistantAssignmentRun saved = r;
            try {
                String conversation = runner.issue(r, a);
                r.setConversationId(conversation);
                r.setCostState(AssistantAssignmentRun.COST_PENDING);
                r.setEntryTag(AssignmentPrompt.newEntryTag());
                var replaced = runner.replacedModel(a);
                r.setReplacedModelId(replaced == null ? null : replaced.id());
                r.setReplacedModel(replaced == null ? null : replaced.name());
                r.setPlatformDispatch(runner.platformChannel());
                saved = saveRun(r);
                if (saved == null) {
                    release(r);
                    return false;
                }
                live.put(saved.getId(), saved);
                started = runner.start(saved, a, prompt(saved, a), conversation);
            } catch (RuntimeException e) {
                log.warn("[Assignment] run {} could not start: {}", r.getId(), LogSafe.why(e));
                // 提交可能已经进了收件箱：先撤掉，免得它之后照样跑起来（这次已记为失败）
                if (saved.getConversationId() != null) {
                    try {
                        runner.cancel(saved);
                    } catch (RuntimeException ignored) {
                        log.debug("[Assignment] cancel after failed start: {}", ignored.toString());
                    }
                }
                fail(saved, AssignmentTexts.START_FAILED, null, now, null);
                return false;
            }
            saved.setAgentRunId(started.agentRunId());
            if (saveRun(saved) == null) {
                discard(saved);
                return false;
            }
            return true;
        }));
    }

    static String accountPause(AccountException e) {
        if ("no_credits".equals(e.getReason())) return AssignmentTexts.NO_BALANCE;
        if (e.getKind() == AccountException.Kind.NOT_CONNECTED || e.getKind() == AccountException.Kind.UNAUTHORIZED) {
            return AssignmentTexts.NOT_SIGNED_IN;
        }
        return null;
    }

    private void checkRunning(AssistantAssignmentRun r, LocalDateTime now) {
        AssignmentRunner.Poll poll = runner.poll(r);
        switch (poll.state()) {
            case RUNNING -> {
                if (r.getStartedAt() != null && elapsedSince(r.getStartedAt()).compareTo(RUN_TIMEOUT) > 0) {
                    runner.cancel(r);
                    fail(r, AssignmentTexts.TIMEOUT, null, now, null);
                }
            }
            case FINISHED -> harvest(r, poll.text(), now);
            case NEEDS_INPUT -> fail(r, AssignmentTexts.NEEDS_INPUT, poll.text(), now, null);
            // 跑到一半额度用完：与预检同样处理，暂停这件交办，免得下一次照样失败
            case FAILED -> fail(r, poll.code(), poll.text(), now, pauseFor(poll.code()));
        }
    }

    /** 这类失败下次照样会失败，暂停这件交办（与预检同样处理）：余额、登录、权限、模型不可用。 */
    static String pauseFor(String code) {
        // 月上限在运行中途到了：暂停原因 CAP_LOW（剩下的不够再跑一次）——不因月花费回到上限以下自动恢复（复审 17 跟进 G1），
        // 只有调高上限、律师亲手恢复或新的月份
        if (AssignmentTexts.CAP_DURING_RUN.equals(code)) return AssignmentTexts.CAP_LOW;
        return code != null && PAUSING_CODES.contains(code) ? code : null;
    }

    /**
     * 从一个本地时间到现在真实过了多久（review 10）：经时区换成瞬时再相减，夏令时拨钟不会把 15 分钟算成 2 分钟或 75 分钟。
     */
    Duration elapsedSince(LocalDateTime local) {
        return Duration.between(local.atZone(clock.getZone()).toInstant(), clock.instant());
    }

    /** 「已看」一行最多列几个文件名，多出来的说「等」。 */
    static final int BASIS_NAMES = 5;

    /**
     * 引擎自己写在标记行下面的那一行（dev-board#2509）：这次运行看了什么、没看什么。依据是读取工具执行时记下的结果
     * （{@link com.checkba.service.ai.FileReadLedger}），不看模型怎么写；只写文件名，不写编号。每一份结果都写；
     * 没有记录（应用重启过）时照实说无法确认。
     *
     * @param matter         本案的文件（{@link AssignmentRunFiles}，不限份数）；只点名、只数其中的。null = 数不出来
     * @param assistantFiles 「AI 助手文件」文件夹里有文件（运行一律不读那里）
     */
    String basisLine(com.checkba.service.ai.FileReadLedger.Reads reads, Set<Long> matter, boolean assistantFiles) {
        String line;
        if (reads == null) {
            line = AssignmentTexts.seenUnknown();
        } else {
            java.util.function.Predicate<Long> inSet = id -> matter == null || matter.contains(id);
            List<String> read = new ArrayList<>();
            int partial = 0;
            for (Long id : reads.read()) {
                String name = inSet.test(id) ? nameOf(id) : null;
                if (name == null) continue;
                // 截断、没读到文末的标「（部分）」（复审 16 R16-3）
                boolean part = reads.partial().contains(id);
                if (part) partial++;
                read.add(part ? AssignmentTexts.partialName(name) : name);
            }
            List<String> failed = names(reads.failed().stream().filter(inSet).collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new)));
            line = AssignmentTexts.seen(reads.schedule(), reads.scheduleRanges(), capped(read), read.size(), partial, matter == null ? -1 : matter.size());
            if (!failed.isEmpty()) line += LangText.of("", " ") + AssignmentTexts.couldNotRead(capped(failed), failed.size());
        }
        return assistantFiles ? line + LangText.of("", " ") + AssignmentTexts.assistantFolderNotRead() : line;
    }

    /** 本案的文件与提示词清单同一口径（不含文件夹、AI 助手文件、脱敏恢复包），不限份数。 */
    private String basisLineFor(AssistantAssignment a, com.checkba.service.ai.FileReadLedger.Reads reads) {
        Set<Long> matter = null;
        boolean assistantFiles = false;
        try {
            Set<Long> aiSubtree = AiAssistantFiles.subtreeIds(a.getProjectId(), files), ids = new java.util.HashSet<>();
            for (ProjectFile f : files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(a.getProjectId())) {
                if (!AssignmentRunFiles.excluded(f, aiSubtree)) ids.add(f.getId());
                else if (aiSubtree.contains(f.getId()) && !Boolean.TRUE.equals(f.getIsFolder())) assistantFiles = true;
            }
            matter = ids;
        } catch (RuntimeException e) {
            log.warn("[Assignment] could not list the matter's files for the basis line: {}", LogSafe.why(e));
        }
        return basisLine(reads, matter, assistantFiles);
    }

    private List<String> names(java.util.Set<Long> ids) {
        List<String> out = new ArrayList<>();
        for (Long id : ids) {
            String n = nameOf(id);
            if (n != null) out.add(n);
        }
        return out;
    }

    private String nameOf(Long id) {
        return files.findById(id).map(ProjectFile::getName).filter(n -> n != null && !n.isBlank())
                .map(AssignmentPrompt::safeFileName).orElse(null);
    }

    private static List<String> capped(List<String> names) {
        return names.size() > BASIS_NAMES ? names.subList(0, BASIS_NAMES) : names;
    }

    /** 换了模型就在结果里说明：没有人在场时不悄悄换（dev-board#2650）。 */
    static String withReplacedModel(String basis, String model) {
        if (model == null) return basis;
        String line = AssignmentTexts.replacedModel(model);
        return basis == null || basis.isBlank() ? line : basis + "\n\n" + line;
    }

    /** 存稿正文说到已发出、送达、提交或付款时，文末由程序加一句以回执或原件为准（{@link AssignmentTexts#receiptReminder}）。 */
    private static AssignmentPrompt.Entry withReceiptReminder(AssignmentPrompt.Entry e) {
        String reminder = AssignmentTexts.receiptReminder(e.body());
        return reminder.isEmpty() ? e : new AssignmentPrompt.Entry(e.title(), e.did(), e.needs(),
                e.body().stripTrailing() + "\n\n" + reminder, e.remarks(), e.basis());
    }

    /**
     * 结果里的违约金、利息金额，给过这次运行的材料和能读到的文件里都没有的，可能是 AI 自己算的（dev-board#2810）：
     * 返回给律师的那一句，放在回报「做了什么」的最前面；没有就是空串。模型写的字一个不改，这句也不进草稿文件。
     * 修订建议的改动也读：律师一接受就进了合同。
     */
    private String lateChargeNotice(AssistantAssignment a, AssistantAssignmentRun run, AssignmentPrompt.Entry e, String answer) {
        boolean revision = a.isProposeRevision();   // 修订运行没有正文，body 是整段回答
        List<LateChargeAmounts.Amount> amounts = new ArrayList<>();
        List<LegalSourceCheck.Item> cited = new ArrayList<>();   // 法条、利率有没有出处（dev-board#2969）：同一处提醒，文件只读一遍
        LegalSourceCheck.Basis sources = runner.legalSources(run);
        for (String part : java.util.Arrays.asList(revision ? null : e.body(), e.title(), e.did(), e.needs(), e.remarks())) {
            amounts.addAll(LateChargeAmounts.find(part));
            cited.addAll(LegalSourceCheck.find(part));
        }
        if (revision) AssignmentPrompt.parseRevisions(answer, run.getEntryTag()).edits().forEach(x -> {
            amounts.addAll(LateChargeAmounts.inEdit(x.find(), x.replace(), x.reason()));
            LegalSourceCheck.Basis quoted = new LegalSourceCheck.Basis(List.of(LegalSourceCheck.collect(x.find(), false)));
            for (String part : java.util.Arrays.asList(x.replace(), x.reason())) LegalSourceCheck.find(part).stream()
                    .filter(c -> !LegalSourceCheck.known(c, quoted, Map.of())).forEach(cited::add);   // 原文里本来就有的不算新写的
        });
        var given = runner.givenAmounts(run);
        amounts.removeIf(x -> LateChargeAmounts.known(x, given));
        boolean unfinished = false;
        if (sources == null || matterAmounts == null) {   // 不知道给过它什么（重启过、账记满了）：不点名，说没核对完
            unfinished = cited.stream().anyMatch(x -> x.article() != null);
            cited.clear();
        }
        cited.removeIf(x -> LegalSourceCheck.known(x, sources, Map.of()));
        if (amounts.isEmpty() && cited.isEmpty() && !unfinished) return "";
        if (matterAmounts != null && !(amounts.isEmpty() && cited.isEmpty())) {
            MatterAmounts.Found found = matterAmounts.of(List.of(a.getProjectId()), java.time.Duration.ofSeconds(20), !amounts.isEmpty(), !cited.isEmpty());
            if (!found.clear()) amounts.clear();
            amounts.removeIf(x -> LateChargeAmounts.known(x, found.numbers()));
            cited.removeIf(x -> LegalSourceCheck.known(x, sources, found.legal()));
            if (!found.legalClear()) {
                unfinished |= cited.stream().anyMatch(x -> x.article() != null);
                cited.clear();
            }
        }
        String text = revision || e.body() == null || e.body().isBlank() ? e.did() : e.body();
        List<String> notes = new ArrayList<>();
        if (!amounts.isEmpty()) notes.add(AssignmentTexts.lateChargeNotice(text, LateChargeAmounts.named(amounts.stream())));
        if (!cited.isEmpty()) notes.add(AssignmentTexts.legalSourceNotice(text, LegalSourceCheck.named(cited), List.of()));
        if (unfinished) notes.add(AssignmentTexts.legalCheckUnfinishedNotice(text));
        return String.join("\n", notes);
    }

    /** 提醒在前、「做了什么」在后；did 那一列最多 1000 字。 */
    private static String noticeFirst(String notice, String did) {
        String all = notice.isEmpty() ? did : did == null || did.isBlank() ? notice : notice + "\n" + did;
        return all == null || all.length() <= 1000 ? all : all.substring(0, 1000);
    }

    private void harvest(AssistantAssignmentRun r, String answer, LocalDateTime now) {
        if (closing) return;   // 退出中不存结果文件、不改运行行：留给下次启动的 recover
        AssistantAssignment a = assignments.findById(r.getAssignmentId()).orElse(null);
        if (a == null) {
            fail(r, AssignmentTexts.SAVE_FAILED, null, now, null);
            return;
        }
        AppLanguageScope.run(a.getAppLanguage(), () -> {
            AssistantAssignmentRun latest = runs.findById(r.getId()).orElse(r);
            if (!AssistantAssignmentRun.RUNNING.equals(latest.getStatus())) return;
            // 按开跑前存下的标签认回报块：重启后进程密钥换了也认得
            AssignmentPrompt.Entry entry = AssignmentPrompt.parse(answer, a.getTitle(), latest.getEntryTag())
                    .withBasis(withReplacedModel(basisLineFor(a, runner.fileReads(latest)), latest.getReplacedModel()));
            String lateCharges = lateChargeNotice(a, latest, entry, answer);
            if (a.isProposeRevision()) {
                harvestRevisionProposal(a, latest, answer, entry, lateCharges, now);
                return;
            }
            ProjectFile file;
            try {
                // 收尾可以重来（P2）：这次运行已经存过结果文件就沿用，重启后再收尾不会多出第二份
                file = latest.getOutputFileId() != null
                        ? files.findById(latest.getOutputFileId()).filter(f -> !Boolean.TRUE.equals(f.getIsDeleted())).orElse(null)
                        : null;
                if (file == null) {
                    if (closing) return;
                    file = outputs.save(a, latest, withReceiptReminder(entry), now);
                    if (file != null) {
                        if (closing) return;
                        latest.setOutputFileId(file.getId());
                        AssistantAssignmentRun stored = saveRun(latest);
                        if (stored == null) {
                            release(latest);
                            return;
                        }
                        latest = stored;
                    }
                }
            } catch (RuntimeException e) {
                log.warn("[Assignment] run {} result could not be saved: {}", r.getId(), LogSafe.why(e));
                fail(r, AssignmentTexts.SAVE_FAILED, null, now, null);
                return;
            }
            if (closing) return;
            AssistantAssignmentRun current = stillRunning(r);
            if (current == null) return;
            current.setStatus(AssistantAssignmentRun.SUCCEEDED);
            current.setTitle(entry.title());
            current.setDid(noticeFirst(lateCharges, entry.did()));
            current.setNeeds(entry.needs());
            current.setRemarks(entry.remarks());
            current.setAnsweredModel(runner.answeredModel(latest));
            String stoppedReading = runner.stoppedReadingReason(latest);
            if (stoppedReading != null) {
                current.setStoppedReadingAtLimit(true);
                current.setStoppedReadingReason(stoppedReading);
            }
            current.setOutputFileId(file == null ? null : file.getId());
            current.setFinishedAt(now);
            if (!AssistantAssignmentRun.COST_PENDING.equals(current.getCostState()) && current.getConversationId() != null) {
                current.setCostState(AssistantAssignmentRun.COST_PENDING);
            }
            if (saveRun(current) != null) completeDateTriggerIfApplicable(a, now);
            release(current);
        });
    }

    /** Slice 2：PROPOSE_REVISION 运行收尾，经 PendingRevisionService 落待审修订，绝不修改原文件。 */
    private void harvestRevisionProposal(AssistantAssignment a, AssistantAssignmentRun latest,
                                         String answer, AssignmentPrompt.Entry entry, String lateCharges, LocalDateTime now) {
        if (pendingRevisions == null) {
            fail(latest, AssignmentTexts.REVISION_PROPOSAL_FAILED, null, now, null);
            return;
        }
        AssignmentPrompt.RevisionProposal proposal = AssignmentPrompt.parseRevisions(answer, latest.getEntryTag());
        if (!proposal.present() || proposal.malformed()) {
            fail(latest, AssignmentTexts.REVISION_PROPOSAL_FAILED, null, now, null);
            return;
        }
        Long targetFileId = proposal.targetFileId();
        if (targetFileId == null) {
            targetFileId = soleTriggeredFileId(latest);
        }
        ProjectFile targetFile = targetFileId == null ? null : files.findById(targetFileId)
                .filter(f -> !Boolean.TRUE.equals(f.getIsDeleted()) && !Boolean.TRUE.equals(f.getIsFolder())
                        && Objects.equals(a.getProjectId(), f.getProjectId()))
                .orElse(null);
        if (targetFile == null || !AssignmentRunFiles.inRunSet(targetFile, files)) {
            fail(latest, AssignmentTexts.REVISION_PROPOSAL_FAILED, null, now, null);
            return;
        }
        if (!PendingRevisionService.isWordDocument(targetFile)) {
            fail(latest, AssignmentTexts.REVISION_UNSUPPORTED_FILE, targetFile.getName(), now, null);
            return;
        }
        Long pendingId = latest.getPendingRevisionId();
        int editCount = proposal.edits().size();
        if (editCount > 0) {
            boolean alreadyQueued = pendingId != null && pendingRevisions.viewOne(a.getUserId(), pendingId) != null;
            if (!alreadyQueued) {
                if (closing) return;
                try {
                    PendingRevision created = pendingRevisions.propose(
                            a.getUserId(),
                            targetFile.getId(),
                            PendingRevisionService.fileVersion(targetFile),
                            proposal.edits(),
                            "assignment:" + a.getId());
                    pendingId = created.getId();
                    latest.setPendingRevisionId(pendingId);
                    latest.setTargetFileId(targetFile.getId());
                    latest.setProposedEditCount(editCount);
                    AssistantAssignmentRun stored = saveRun(latest);
                    if (stored == null) {
                        release(latest);
                        return;
                    }
                    latest = stored;
                } catch (PendingRevisionService.RevisionException e) {
                    log.warn("[Assignment] run {} revision proposal rejected: {}", latest.getId(), LogSafe.why(e));
                    fail(latest, AssignmentTexts.REVISION_PROPOSAL_FAILED, safeRevisionFailureDetail(e), now, null);
                    return;
                }
            }
        } else {
            pendingId = null;
        }
        if (closing) return;
        AssistantAssignmentRun current = stillRunning(latest);
        if (current == null) return;
        current.setStatus(AssistantAssignmentRun.SUCCEEDED);
        current.setTitle(entry.title());
        String did = entry.did();
        if (did == null || did.isBlank() || AssignmentTexts.didFallback().equals(did)) {
            did = AssignmentTexts.didRevisionFallback(editCount);
        }
        current.setDid(noticeFirst(lateCharges, did));
        current.setNeeds(entry.needs());
        current.setRemarks(entry.remarks());
        current.setAnsweredModel(runner.answeredModel(latest));
        String stoppedReading = runner.stoppedReadingReason(latest);
        if (stoppedReading != null) {
            current.setStoppedReadingAtLimit(true);
            current.setStoppedReadingReason(stoppedReading);
        }
        current.setOutputFileId(null);
        current.setPendingRevisionId(pendingId);
        current.setTargetFileId(targetFile.getId());
        current.setProposedEditCount(editCount);
        current.setFinishedAt(now);
        if (!AssistantAssignmentRun.COST_PENDING.equals(current.getCostState()) && current.getConversationId() != null) {
            current.setCostState(AssistantAssignmentRun.COST_PENDING);
        }
        if (saveRun(current) != null) completeDateTriggerIfApplicable(a, now);
        release(current);
    }

    private void completeDateTriggerIfApplicable(AssistantAssignment a, LocalDateTime now) {
        if (a != null && AssistantAssignment.DATE_APPROACHING.equals(a.getTriggerType())) {
            try {
                assignments.completeDateTriggerIfActive(a.getId(), now);
            } catch (RuntimeException e) {
                log.warn("[Assignment] could not mark date-approaching assignment {} completed: {}", a.getId(), LogSafe.why(e));
            }
        }
    }

    /**
     * Slice 2 SF-2：只把安全、面向律师的纯语言原因放进回报，绝不把 PendingRevisionService 面向 MCP 的
     * 工程报错（edits[0] / read_file / baseVersion 等）原样透出到消息中心。返回 null 时走默认文案。
     */
    private static String safeRevisionFailureDetail(PendingRevisionService.RevisionException e) {
        String msg = e == null || e.getMessage() == null ? "" : e.getMessage();
        if (msg.contains("待审提案已达上限") || msg.contains("Too many pending proposals")) {
            return com.checkba.service.LangText.of("该文档待处理的修订建议已达上限，请先在文档中处理后再试。",
                    "This document already has the maximum number of pending revision suggestions. Review them in the document first.");
        }
        if (msg.contains("无写权限") || msg.contains("no write access") || msg.contains("无权操作")) {
            return com.checkba.service.LangText.of("当前没有该文档的编辑权限，无法生成修订建议。",
                    "You do not have edit access to this document, so no revision suggestions were created.");
        }
        return null;
    }

    private static Long soleTriggeredFileId(AssistantAssignmentRun r) {
        try {
            JsonNode filesNode = r.getTriggerDetail() == null ? null : JSON.readTree(r.getTriggerDetail()).path("files");
            if (filesNode != null && filesNode.isArray() && filesNode.size() == 1 && filesNode.get(0).hasNonNull("id")) {
                return filesNode.get(0).get("id").asLong();
            }
        } catch (Exception ignored) {
            // 坏的触发记录
        }
        return null;
    }

    /** 库里仍在 RUNNING 的那一行；没有或已收尾（案卷已删的也是）就放掉内存里的，返回 null。 */
    private AssistantAssignmentRun stillRunning(AssistantAssignmentRun r) {
        AssistantAssignmentRun current = runs.findById(r.getId()).orElse(null);
        if (current != null && AssistantAssignmentRun.RUNNING.equals(current.getStatus())) return current;
        live.remove(r.getId());
        if (current == null || presence != null && !presence.exists(r.getProjectId())) release(r);
        return null;
    }

    /** 记为失败；只改仍在 RUNNING 的行。pauseReason 非空时一并暂停交办。 */
    private void fail(AssistantAssignmentRun r, String code, String message, LocalDateTime now, String pauseReason) {
        AssistantAssignmentRun current = stillRunning(r);
        if (current == null) return;
        current.setStatus(AssistantAssignmentRun.FAILED);
        current.setFailureCode(code);
        current.setFailureMessage(message == null ? null : (message.length() > 2000 ? message.substring(0, 2000) : message));
        current.setFinishedAt(now);
        if (r.getConversationId() != null) current.setConversationId(r.getConversationId());
        // 读取提前收起之后才失败的（走查 guard3）：运行行同样记下没读完、为什么，失败回报照样显示那一句
        if (current.getConversationId() != null) {
            String stoppedReading = stoppedReadingReason(current);
            if (stoppedReading != null) {
                current.setStoppedReadingAtLimit(true);
                current.setStoppedReadingReason(stoppedReading);
            }
        }
        // 一次模型请求都没发出去（模型下架、没登录、开跑就被拒、提交失败）就不可能计费：直接记不计费（走查 B2）。
        // 不知道发没发（重启之后）仍按结算中，由结算查实
        current.setCostState(current.getConversationId() == null || Boolean.FALSE.equals(modelRequestsSent(current))
                ? AssistantAssignmentRun.COST_NONE : AssistantAssignmentRun.COST_PENDING);
        // 先定点暂停（只暂停仍是 ACTIVE 的，律师刚删除 / 暂停的不被写回），再把运行行一次存完（复审 N4）：
        // 不在后面再整行写一遍，免得把这期间的结算、律师的忽略 / 重试盖掉
        boolean paused = pauseReason != null && assignments.pauseIfActive(current.getAssignmentId(), pauseReason, now) == 1;
        if (paused) current.setPausedAssignment(true);
        if (saveRun(current) == null) {
            release(current);
            return;
        }
        // 没开始就停下、并且暂停了交办（上限 / 余额 / 登录 / 权限）：这次的文件一份都没读，放回「没见过」，
        // 恢复后与暂停期间进来的一起读一次（走查 l）；不暂停的失败照旧算已处理，不重复触发。
        // 已经开跑过的（含月上限在运行中途到了）一律不放回（复审 17 跟进 G1）：同一份文件没有律师的动作或新的月份，
        // 引擎不会再开跑第二次；上限中途停下那次的文件由 AssignmentService.releaseHeldFiles 在律师恢复时放回
        if (current.getConversationId() == null && pauseReason != null) {
            seen.deleteByRunId(current.getId());
        }
        if (paused) service.closeQueued(current.getAssignmentId());   // 暂停时撤掉排队的运行（P1-2）
        release(current);
    }

    private String stoppedReadingReason(AssistantAssignmentRun r) {
        try {
            return runner.stoppedReadingReason(r);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Boolean modelRequestsSent(AssistantAssignmentRun r) {
        try {
            return runner.modelRequestsSent(r);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private void release(AssistantAssignmentRun r) {
        live.remove(r.getId());
        try {
            if (r.getConversationId() != null) runner.release(r);
        } catch (RuntimeException ignored) {
            log.debug("[Assignment] release failed for run {}: {}", r.getId(), ignored.toString());
        }
    }

    // ================================================================ restart

    /**
     * 启动时处理上次遗留的 RUNNING：对话里已有最终回答的照常收尾，没有的记为 INTERRUPTED。
     * 不自动重放（请求可能已经计费）；QUEUED 原样继续。
     */
    void recover() {
        if (!localMode) {
            recovered = true;
            return;
        }
        LocalDateTime now = now();
        // 读不到在跑的列表（启动时数据库还没好）就整体抛出，recovered 保持 false，下一次 tick 再试（review 8）
        for (AssistantAssignmentRun r : runs.findByStatus(AssistantAssignmentRun.RUNNING)) {
            try {
                AssignmentRunner.Poll poll = r.getConversationId() == null ? null : runner.poll(r);
                if (poll != null && poll.state() == AssignmentRunner.State.FINISHED) {
                    harvest(r, poll.text(), now);
                } else if (poll != null && poll.state() == AssignmentRunner.State.FAILED) {
                    // 退出前已经失败了：保留真实原因（余额不足等）并照样暂停，不改写成「中断」
                    fail(r, poll.code(), poll.text(), now, pauseFor(poll.code()));
                } else if (poll != null && poll.state() == AssignmentRunner.State.NEEDS_INPUT) {
                    fail(r, AssignmentTexts.NEEDS_INPUT, poll.text(), now, null);
                } else {
                    // 还挂在收件箱里没开跑的那条撤掉：不重放（可能已经计费），成本按结算查实
                    if (r.getConversationId() != null) runner.cancel(r);
                    fail(r, AssignmentTexts.INTERRUPTED, null, now, null);
                }
            } catch (RuntimeException e) {
                log.warn("[Assignment] recovery failed for run {}: {}", r.getId(), LogSafe.why(e));
                fail(r, AssignmentTexts.INTERRUPTED, null, now, null);
            }
        }
        recovered = true;
    }

    boolean recovered() {
        return recovered;
    }

    // ================================================================ prompt

    private String prompt(AssistantAssignmentRun r, AssistantAssignment a) {
        List<AssignmentPrompt.FileRef> triggered = new ArrayList<>();
        String scheduledFor = null;
        try {
            JsonNode detail = r.getTriggerDetail() == null ? JSON.createObjectNode() : JSON.readTree(r.getTriggerDetail());
            for (JsonNode f : detail.path("files")) {
                long id = f.path("id").asLong();
                // marked since the run was queued: its name stays out, the reading tool names the redacted copy
                boolean kept = files.findById(id).filter(ProjectFileAccessService::canAiRead).isEmpty();
                triggered.add(new AssignmentPrompt.FileRef(id,
                        kept ? ProjectFileAccessService.aiBlockedName() : f.path("name").asText(""), null));
            }
            scheduledFor = detail.path("scheduledFor").asText(null);
        } catch (Exception ignored) {
            // 坏的触发记录：按定时处理
        }
        // 新文件运行也附上项目里的其他文件（拍摄走查 C）：这次没有搜索与文件清单工具，要对照别的文件只能按这里的 ID 读
        Set<Long> triggeredIds = new java.util.HashSet<>();
        triggered.forEach(t -> triggeredIds.add(t.id()));
        List<AssignmentPrompt.FileRef> listed = projectFiles(a).stream().filter(f -> !triggeredIds.contains(f.id())).toList();
        return AssignmentPrompt.build(a, triggered, scheduledFor == null ? now().format(MINUTE) : scheduledFor, listed,
                r.getEntryTag());
    }

    /** 定时运行时附上项目文件清单（最近修改在前），不含 AI 助手文件。 */
    private List<AssignmentPrompt.FileRef> projectFiles(AssistantAssignment a) {
        Set<Long> aiSubtree = AiAssistantFiles.subtreeIds(a.getProjectId(), files);
        return files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(a.getProjectId()).stream()
                .filter(f -> !Boolean.TRUE.equals(f.getIsFolder()) && !aiSubtree.contains(f.getId()) && !underAssistantFolderByPath(f))
                .filter(ProjectFileAccessService::canAiRead)
                .filter(f -> !sensitive(f))   // 与新文件扫描同口径（复审 11）：脱敏恢复包与映射表不列
                .sorted(Comparator.comparing(AssignmentEngine::lastChange).reversed())
                .limit(MAX_LISTED_PROJECT_FILES)
                .map(f -> new AssignmentPrompt.FileRef(f.getId(), f.getName(),
                        lastChange(f).equals(LocalDateTime.MIN) ? "" : lastChange(f).format(DAY)))
                .toList();
    }

    // ================================================================ hashing

    static String sha256Of(StorageServiceFactory storage, ProjectFile f) {
        if (storage == null || f.getFilePath() == null || f.getFilePath().isBlank()) return null;
        try (InputStream in = storage.getStorageService().load(f.getFilePath()).getInputStream()) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) digest.update(buf, 0, n);
            return HexFormat.of().formatHex(digest.digest());
        } catch (Exception e) {
            return null;
        }
    }

    static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
