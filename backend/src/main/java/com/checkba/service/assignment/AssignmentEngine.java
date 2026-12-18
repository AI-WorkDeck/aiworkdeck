// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.model.entity.AssistantAssignmentSeenFile;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.AssistantAssignmentRepository;
import com.checkba.repository.AssistantAssignmentRunRepository;
import com.checkba.repository.AssistantAssignmentSeenFileRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.AiAssistantFiles;
import com.checkba.service.AppLanguageScope;
import com.checkba.service.account.AccountException;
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
 * 触发（每 20 秒：定时 + 新文件扫描）、派发与收尾（每 3 秒）。真正的一轮对话跑在编排器自己的线程池里，
 * 这里只认领、交出去、回头看结束没有。启动时先处理上次遗留的 RUNNING 行，处理完才开始派发。
 *
 * <p>引擎不写、不删、不改任何已有文件，也不往应用外发任何东西；结果只存成新文件。
 */
@Component
public class AssignmentEngine {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AssignmentEngine.class);

    static final int GLOBAL_RUNNING_CAP = 2;
    static final Duration QUIET = Duration.ofSeconds(15);
    static final Duration RUN_TIMEOUT = Duration.ofMinutes(15);
    static final Duration COST_REFRESH_EVERY = Duration.ofMinutes(1);
    static final int MAX_FILES_PER_RUN = 20;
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

    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "assignment-engine");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean fireQueued = new AtomicBoolean();
    private final AtomicBoolean dispatchQueued = new AtomicBoolean();
    private volatile boolean recovered;
    private volatile LocalDateTime lastCostRefresh;
    private final Map<Long, CachedHash> hashCache = new ConcurrentHashMap<>();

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
    }

    private LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    // ================================================================ scheduling (thin wrappers)

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (!localMode) return;
        worker.execute(() -> safely("recover", this::recover));
    }

    @Scheduled(fixedDelay = 20_000, initialDelay = 20_000)
    public void triggerTick() {
        if (!localMode || !recovered) return;
        submit(fireQueued, () -> {
            safely("schedule", this::fireDueSchedules);
            safely("sweep", this::sweepNewFiles);
        });
    }

    @Scheduled(fixedDelay = 3_000, initialDelay = 10_000)
    public void dispatchTick() {
        if (!localMode || !recovered) return;
        submit(dispatchQueued, () -> safely("dispatch", this::dispatch));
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
            log.warn("[Assignment] {} step failed: {}", step, e.toString());
        }
    }

    // ================================================================ 1. trigger: schedules

    /** 到点的定时交办入队一次，再把 nextFireAt 推到现在之后；错过几次也只补这一次。返回新入队的条数。 */
    int fireDueSchedules() {
        if (!localMode) return 0;
        LocalDateTime now = now();
        service.resumeCapPausedInNewMonth(now);
        int queued = 0;
        for (AssistantAssignment a : assignments.findByStateAndTriggerTypeAndNextFireAtLessThanEqual(
                AssistantAssignment.ACTIVE, AssistantAssignment.SCHEDULE, now)) {
            LocalDateTime due = a.getNextFireAt();
            ObjectNode detail = JSON.createObjectNode().put("scheduledFor", due.format(MINUTE));
            if (enqueue(a, "sched:" + due, detail, List.of()) != null) queued++;
            a.setNextFireAt(AssignmentSchedule.nextAfter(a, now));
            a.setUpdatedAt(now);
            assignments.save(a);
        }
        return queued;
    }

    // ================================================================ 1. trigger: new files

    /** 扫描新文件。返回新入队的运行条数。 */
    int sweepNewFiles() {
        if (!localMode) return 0;
        LocalDateTime now = now();
        int queued = 0;
        for (AssistantAssignment a : assignments.findByStateAndTriggerType(AssistantAssignment.ACTIVE, AssistantAssignment.NEW_FILE)) {
            try {
                if (sweep(a, now)) queued++;
            } catch (RuntimeException e) {
                log.warn("[Assignment] sweep failed for assignment {}: {}", a.getId(), e.toString());
            }
        }
        return queued;
    }

    private record Candidate(ProjectFile file, String key, String sha) {}

    private boolean sweep(AssistantAssignment a, LocalDateTime now) {
        if (!service.canUse(a.getProjectId(), a.getUserId())) return false;
        List<ProjectFile> rows = files.findByProjectIdAndIsFolderFalseAndIsDeletedFalseAndCreatedAtAfter(
                a.getProjectId(), a.getActivatedAt());
        if (rows.isEmpty()) return false;
        Set<Long> aiSubtree = AiAssistantFiles.subtreeIds(a.getProjectId(), files);
        List<ProjectFile> candidates = rows.stream()
                .filter(f -> !Boolean.TRUE.equals(f.getIsFolder()) && !Boolean.TRUE.equals(f.getIsDeleted()))
                .filter(f -> !aiSubtree.contains(f.getId()))
                .filter(f -> !Objects.equals(f.getUserId(), AssignmentOutputs.AGENT_USER_ID))
                .filter(f -> !generatedOrBlank(f.getMetaJson()))
                .filter(f -> f.getFileSize() != null && f.getFileSize() > 0)
                .sorted(Comparator.comparing(ProjectFile::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(ProjectFile::getId))
                .toList();
        // 一个文件（uid）对一条交办最多触发一次：已经见过的 uid 先去掉，改它不再触发，也不拖住别的新文件
        candidates = candidates.stream().filter(f -> !seen.existsByAssignmentIdAndFileUid(a.getId(), keyOf(f))).toList();
        if (candidates.isEmpty()) return false;
        // 一起进来的几个文件合成一次运行：任何一个 15 秒内还在变，整批等下一轮
        LocalDateTime quietSince = now.minus(QUIET);
        for (ProjectFile f : candidates) {
            if (lastChange(f).isAfter(quietSince)) return false;
        }
        List<Candidate> fresh = new ArrayList<>();
        List<Candidate> duplicates = new ArrayList<>();
        Set<String> inBatch = new java.util.HashSet<>();
        for (ProjectFile f : candidates) {
            String sha = hashOf(f);
            if (sha == null) return false;   // 内容还没落盘：当作还在变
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
            if (fresh.size() >= MAX_FILES_PER_RUN) break;
        }
        if (fresh.isEmpty()) return false;
        List<String> keys = fresh.stream().map(c -> c.key() + "@" + c.sha()).sorted().toList();
        String idem = "files:" + sha256Hex(String.join("\n", keys).getBytes(StandardCharsets.UTF_8));
        ObjectNode detail = JSON.createObjectNode();
        ArrayNode list = detail.putArray("files");
        for (Candidate c : fresh) list.addObject().put("id", c.file().getId()).put("name", c.file().getName()).put("uid", c.key());
        // 同一批里内容相同的副本只送一份，副本的 uid 跟这次运行一起记为见过（超出上限的留到下一轮，不记）
        List<Candidate> seenNow = new ArrayList<>(fresh);
        Set<String> sent = new java.util.HashSet<>();
        fresh.forEach(c -> sent.add(c.sha()));
        duplicates.stream().filter(d -> sent.contains(d.sha())).forEach(seenNow::add);
        return enqueue(a, idem, detail, seenNow) != null;
    }

    private static String keyOf(ProjectFile f) {
        return f.getUid() == null || f.getUid().isBlank() ? "id:" + f.getId() : f.getUid();
    }

    private void markSeen(AssistantAssignment a, String key, String sha) {
        AssistantAssignmentSeenFile s = new AssistantAssignmentSeenFile();
        s.setAssignmentId(a.getId());
        s.setFileUid(key);
        s.setSha256(sha);
        s.setCreatedAt(now());
        try {
            seen.save(s);
        } catch (DataIntegrityViolationException race) {
            // 另一处已经记过
        }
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
            for (Candidate c : seenFiles) {
                AssistantAssignmentSeenFile s = new AssistantAssignmentSeenFile();
                s.setAssignmentId(a.getId());
                s.setFileUid(c.key());
                s.setSha256(c.sha());
                s.setRunId(r.getId());
                s.setCreatedAt(now());
                seen.save(s);
            }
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
        if (!localMode) return;
        LocalDateTime now = now();
        for (AssistantAssignmentRun r : runs.findByStatus(AssistantAssignmentRun.RUNNING)) {
            try {
                checkRunning(r, now);
            } catch (RuntimeException e) {
                log.warn("[Assignment] harvest failed for run {}: {}", r.getId(), e.toString());
            }
        }
        long running = runs.countByStatus(AssistantAssignmentRun.RUNNING);
        for (AssistantAssignmentRun r : runs.findByStatusOrderByQueuedAtAsc(AssistantAssignmentRun.QUEUED)) {
            if (running >= GLOBAL_RUNNING_CAP) break;
            AssistantAssignment a = assignments.findById(r.getAssignmentId()).orElse(null);
            if (a == null || AssistantAssignment.DELETED.equals(a.getState())) {
                runs.delete(r);
                continue;
            }
            // 暂停中的交办只跑律师亲手点的重试
            if (AssistantAssignment.PAUSED.equals(a.getState()) && !r.getIdempotencyKey().startsWith("retry:")) continue;
            if (runs.countByAssignmentIdAndStatus(a.getId(), AssistantAssignmentRun.RUNNING) > 0) continue;
            if (runs.claim(r.getId(), now) != 1) continue;
            AssistantAssignmentRun claimed = runs.findById(r.getId()).orElse(null);
            if (claimed == null) continue;
            running++;
            if (!startClaimed(claimed, a, now)) running--;
        }
        if (lastCostRefresh == null || !now.isBefore(lastCostRefresh.plus(COST_REFRESH_EVERY))) {
            lastCostRefresh = now;
            cost.refreshRecentAsync();
        }
    }

    /** 预检 + 交给编排器。没能开始（预检不过）返回 false。 */
    private boolean startClaimed(AssistantAssignmentRun r, AssistantAssignment a, LocalDateTime now) {
        return Boolean.TRUE.equals(AppLanguageScope.call(a.getAppLanguage(), () -> {
            if (!service.canUse(a.getProjectId(), a.getUserId())) {
                fail(r, AssignmentTexts.NO_ACCESS, null, now, AssignmentTexts.NO_ACCESS);
                return false;
            }
            if (cost.monthSpent(a, now).cents() >= a.getCapCents()) {
                fail(r, AssignmentTexts.CAP, null, now, AssignmentTexts.CAP);
                return false;
            }
            try {
                runner.ensurePaidAccess(a.getUserId());
            } catch (AccountException e) {
                String pause = accountPause(e);
                fail(r, pause != null ? pause : "ACCOUNT", pause != null ? null : e.getMessage(), now, pause);
                return false;
            }
            AssignmentRunner.Started started;
            try {
                started = runner.start(r, a, prompt(r, a));
            } catch (RuntimeException e) {
                log.warn("[Assignment] run {} could not start: {}", r.getId(), e.toString());
                fail(r, AssignmentTexts.START_FAILED, null, now, null);
                return false;
            }
            r.setConversationId(started.conversationId());
            r.setAgentRunId(started.agentRunId());
            r.setCostState(AssistantAssignmentRun.COST_PENDING);
            runs.save(r);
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
                if (r.getStartedAt() != null && r.getStartedAt().plus(RUN_TIMEOUT).isBefore(now)) {
                    runner.cancel(r);
                    fail(r, AssignmentTexts.TIMEOUT, null, now, null);
                }
            }
            case FINISHED -> harvest(r, poll.text(), now);
            case NEEDS_INPUT -> fail(r, AssignmentTexts.NEEDS_INPUT, poll.text(), now, null);
            // 跑到一半额度用完：与预检同样处理，暂停这件交办，免得下一次照样失败
            case FAILED -> fail(r, poll.code(), poll.text(), now,
                    AssignmentTexts.NO_BALANCE.equals(poll.code()) ? AssignmentTexts.NO_BALANCE : null);
        }
    }

    private void harvest(AssistantAssignmentRun r, String answer, LocalDateTime now) {
        AssistantAssignment a = assignments.findById(r.getAssignmentId()).orElse(null);
        if (a == null) {
            fail(r, AssignmentTexts.SAVE_FAILED, null, now, null);
            return;
        }
        AppLanguageScope.run(a.getAppLanguage(), () -> {
            AssignmentPrompt.Entry entry = AssignmentPrompt.parse(answer, a.getTitle());
            ProjectFile file;
            try {
                file = outputs.save(a, r, entry, now);
            } catch (RuntimeException e) {
                log.warn("[Assignment] run {} result could not be saved: {}", r.getId(), e.toString());
                fail(r, AssignmentTexts.SAVE_FAILED, null, now, null);
                return;
            }
            AssistantAssignmentRun current = runs.findById(r.getId()).orElse(null);
            if (current == null || !AssistantAssignmentRun.RUNNING.equals(current.getStatus())) return;
            current.setStatus(AssistantAssignmentRun.SUCCEEDED);
            current.setTitle(entry.title());
            current.setDid(entry.did());
            current.setNeeds(entry.needs());
            current.setOutputFileId(file == null ? null : file.getId());
            current.setFinishedAt(now);
            if (!AssistantAssignmentRun.COST_PENDING.equals(current.getCostState()) && current.getConversationId() != null) {
                current.setCostState(AssistantAssignmentRun.COST_PENDING);
            }
            runs.save(current);
        });
    }

    /** 记为失败；只改仍在 RUNNING 的行。pauseReason 非空时一并暂停交办。 */
    private void fail(AssistantAssignmentRun r, String code, String message, LocalDateTime now, String pauseReason) {
        AssistantAssignmentRun current = runs.findById(r.getId()).orElse(null);
        if (current == null || !AssistantAssignmentRun.RUNNING.equals(current.getStatus())) return;
        current.setStatus(AssistantAssignmentRun.FAILED);
        current.setFailureCode(code);
        current.setFailureMessage(message == null ? null : (message.length() > 2000 ? message.substring(0, 2000) : message));
        current.setFinishedAt(now);
        if (r.getConversationId() != null) current.setConversationId(r.getConversationId());
        current.setCostState(current.getConversationId() == null ? AssistantAssignmentRun.COST_NONE : AssistantAssignmentRun.COST_PENDING);
        if (pauseReason != null) {
            AssistantAssignment a = assignments.findById(current.getAssignmentId()).orElse(null);
            if (a != null && AssistantAssignment.ACTIVE.equals(a.getState())) {
                service.pause(a, pauseReason, now);
                assignments.save(a);
                current.setPausedAssignment(true);
            }
        }
        runs.save(current);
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
        for (AssistantAssignmentRun r : runs.findByStatus(AssistantAssignmentRun.RUNNING)) {
            try {
                AssignmentRunner.Poll poll = r.getConversationId() == null ? null : runner.poll(r);
                if (poll != null && poll.state() == AssignmentRunner.State.FINISHED) {
                    harvest(r, poll.text(), now);
                } else {
                    fail(r, AssignmentTexts.INTERRUPTED, null, now, null);
                }
            } catch (RuntimeException e) {
                log.warn("[Assignment] recovery failed for run {}: {}", r.getId(), e.toString());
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
                triggered.add(new AssignmentPrompt.FileRef(f.path("id").asLong(), f.path("name").asText(""), null));
            }
            scheduledFor = detail.path("scheduledFor").asText(null);
        } catch (Exception ignored) {
            // 坏的触发记录：按定时处理
        }
        List<AssignmentPrompt.FileRef> listed = triggered.isEmpty() ? projectFiles(a) : List.of();
        return AssignmentPrompt.build(a, triggered, scheduledFor == null ? now().format(MINUTE) : scheduledFor, listed);
    }

    /** 定时运行时附上项目文件清单（最近修改在前），不含 AI 助手文件。 */
    private List<AssignmentPrompt.FileRef> projectFiles(AssistantAssignment a) {
        Set<Long> aiSubtree = AiAssistantFiles.subtreeIds(a.getProjectId(), files);
        return files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(a.getProjectId()).stream()
                .filter(f -> !Boolean.TRUE.equals(f.getIsFolder()) && !aiSubtree.contains(f.getId()))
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
