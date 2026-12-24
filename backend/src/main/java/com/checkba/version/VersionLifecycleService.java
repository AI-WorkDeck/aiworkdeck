// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import com.checkba.util.LogSafe;
import com.checkba.model.entity.Project;
import com.checkba.repository.ProjectRemoteRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.UserService;
import com.checkba.service.LangText;
import com.checkba.service.ProjectService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.LinkOption;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Set;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * 版本记录的开关生命周期（dev-board#438）：默认自动开启，律师可以关掉且不会被开回来。
 *
 * <p>「注册一个账号就能直接用版本管理」——版本记录是纯本地 Git 仓库，不需要任何服务器，
 * 唯一挡在律师面前的就是那一下手动开启。所以现在有两个自动触发点：
 * <ul>
 *   <li><b>新建项目之后</b>（{@link ProjectService.ProjectCreatedEvent}）：这时项目是空的，
 *       开起来是一瞬间的事；</li>
 *   <li><b>存量项目收到第一个变更信号时</b>（{@link WorkSessionService.AutoEnableRequest}）：
 *       律师在这个项目里做的第一个动作就把它开起来，不需要额外 hook「打开项目」。</li>
 * </ul>
 *
 * <p>两个触发点都异步执行（{@code taskExecutor}），都受同样三道闸管：开关关掉、
 * 律师自己关过（{@link Project#getVersionOptOut()}）、工作区太大（护栏）。
 * 手动开启（{@code POST /version/enable}）不受护栏管——那是律师自己的决定。
 *
 * <p>为什么监听事件而不是被 {@link WorkSessionService} 直接调用：本服务要调
 * {@code enableVersionRecording}，双向注入就是一圈构造器循环依赖。
 */
@Service
public class VersionLifecycleService {

    private static final Logger log = LoggerFactory.getLogger(VersionLifecycleService.class);

    private final WorkSessionService sessionService;
    private final ProjectRepoService repoService;
    private final ProjectRepository projectRepository;
    private final UserRepository userRepository;
    private final ProjectRemoteRepository remoteRepository;
    private final Executor executor;

    /** 总开关。关掉之后两个触发点都不动作，律师仍可以手动开。 */
    @Value("${version.auto-enable:true}")
    private boolean autoEnable = true;

    /**
     * 大文件夹护栏：IDE 化本地文件夹项目指向的可能是几十 G 的目录，把它整个收进
     * 版本库既慢又不是律师要的。超过任一阈值就不自动开（律师仍可以手动开）。
     */
    @Value("${version.auto-enable-max-bytes:2147483648}")
    private long maxBytes = 2L * 1024 * 1024 * 1024;

    @Value("${version.auto-enable-max-files:20000}")
    private int maxFiles = 20000;

    /**
     * 被护栏拒过的项目：本进程内不再反复遍历几十 G 的目录去得到同一个结论。
     * 进程重启后会重估一次——文件夹可能已经不同了，重估是对的。
     */
    private final Set<Long> refusedTooLarge = ConcurrentHashMap.newKeySet();

    /** 正在开启中的项目：一次文件夹对账会连发几千个变更信号，去重掉后面全部。 */
    private final Set<Long> inFlight = ConcurrentHashMap.newKeySet();

    /**
     * Bounded automatic retries (dev-board#2536 review). A project whose repository could not be completed is retried
     * after 30 s, 1, 2, 4 min, then left alone for this process until its repository changes (re-checked every
     * 30 min) or the lawyer turns recording on by hand. A repository waiting for the first push, one we must not
     * touch, or an opted-out project is re-checked every 30 min instead of on every change signal and status read.
     */
    record Attempt(int failures, long nextAt, String fingerprint, RepoState.Kind kind, boolean repairRunning) {
        Attempt(int failures, long nextAt, String fingerprint, RepoState.Kind kind) {
            this(failures, nextAt, fingerprint, kind, false);
        }
    }

    static final int MAX_AUTOMATIC_ATTEMPTS = 5;
    static final long FIRST_RETRY_MILLIS = 30_000;
    static final long RECHECK_MILLIS = 30 * 60_000;

    private final Map<Long, Attempt> attempts = new ConcurrentHashMap<>();
    private java.util.function.LongSupplier clock = System::currentTimeMillis;

    void setClockForTest(java.util.function.LongSupplier clock) {
        this.clock = clock;
    }

    /** Test view: the automatic-repair bookkeeping for a project. */
    Attempt attemptForTest(long projectId) {
        return attempts.get(projectId);
    }

    /**
     * 提交署名解析（spec 2026-09-14 §2.1）。字段注入：本类的构造器被
     * VersionDisableTest / PrepareRemoteRaceTest / VersionAutoEnableAuthorTest 手工 new。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private VersionAuthorResolver authorResolver;

    /** 单测用：走字段注入，手工 new 出来的实例得有地方补上。 */
    void setAuthorResolverForTest(VersionAuthorResolver resolver) {
        this.authorResolver = resolver;
    }

    public VersionLifecycleService(WorkSessionService sessionService,
                                   ProjectRepoService repoService,
                                   ProjectRepository projectRepository,
                                   UserRepository userRepository,
                                   ProjectRemoteRepository remoteRepository,
                                   @Qualifier("taskExecutor") Executor executor) {
        this.sessionService = sessionService;
        this.repoService = repoService;
        this.projectRepository = projectRepository;
        this.userRepository = userRepository;
        this.remoteRepository = remoteRepository;
        this.executor = executor;
    }

    // ---- 测试钩子（包内可见，口径同 ProjectRepoService.setMaxTrackedFileSizeBytesForTest）----
    void setAutoEnableForTest(boolean enabled) { this.autoEnable = enabled; }
    void setGuardrailForTest(long bytes, int files) { this.maxBytes = bytes; this.maxFiles = files; }

    // ==================== 自动开启 ====================

    /**
     * 新建项目之后。{@code @TransactionalEventListener} 而不是普通监听：
     * {@code createProject} 带事务，事务提交前项目行对别的连接还不可见，
     * 异步线程这时候去解析项目根目录/采集文件树会读到半截状态。
     * {@code fallbackExecution} 保证没有事务时（测试、别的调用路径）照样触发。
     */
    @TransactionalEventListener(fallbackExecution = true)
    public void onProjectCreated(ProjectService.ProjectCreatedEvent event) {
        request(event.projectId(), event.userId(), null, com.checkba.service.AppLanguageScope.current());
    }

    /** 存量项目的第一个变更信号。 */
    @TransactionalEventListener(fallbackExecution = true)
    public void onAutoEnableRequest(WorkSessionService.AutoEnableRequest event) {
        request(event.projectId(), event.userId(), event.userName(), event.language());
    }

    /**
     * 派发一次自动开启。这里只做两次内存集合判断（一次文件夹对账会连发几千个信号，
     * 而 taskExecutor 是有界队列 + AbortPolicy，每个信号都提交一个任务会把它打爆），
     * 真正的判定与开启在 {@link #autoEnableNow} 里、跑在异步线程上。
     */
    private void request(long projectId, Long userId, String userName, String language) {
        request(projectId, userId, userName, language, false);
    }

    /** {@code inspectOnly}: record what is on disk without enabling (status reads while auto-enable is off). */
    private void request(long projectId, Long userId, String userName, String language, boolean inspectOnly) {
        // The 「初始版本」/"Initial version" commit is written on the executor thread: carry the asker's language (dev-board#2198).
        String lang = WorkSessionService.backgroundLanguage(language);
        if (!autoEnable && !inspectOnly) return;
        if (refusedTooLarge.contains(projectId)) return;
        Attempt attempt = attempts.get(projectId);
        if (attempt != null && clock.getAsLong() < attempt.nextAt()) return;   // backoff; cheap, no disk
        if (!inFlight.add(projectId)) return;
        try {
            executor.execute(() -> {
                try {
                    // Queued before an attempt failed (e.g. the folder-open baseline): the backoff it recorded holds.
                    Attempt recorded = attempts.get(projectId);
                    if (recorded != null && clock.getAsLong() < recorded.nextAt()) return;
                    if (inspectOnly) inspectOnly(projectId);
                    else com.checkba.service.AppLanguageScope.run(lang, () -> autoEnableNow(projectId, userId, userName, true));
                } finally {
                    inFlight.remove(projectId);
                }
            });
        } catch (RuntimeException e) {
            inFlight.remove(projectId);
            log.warn("自动开启版本记录派发失败（已忽略）: project={}", projectId, e);
        }
    }

    /**
     * 真正的自动开启：三道闸 → 开。任何异常都吞掉——版本记录是保险，
     * 开不起来也绝不能影响律师手上的事；下一个变更信号会再试一次。
     * 包内可见，供测试直接调（不必绕异步）。
     *
     * <p><b>整段跑在本项目的仓库锁内</b>（{@link WorkSessionService#runLocked}，可重入，
     * 里面的 {@code enableVersionRecording} 再拿一次没关系），连「有没有初始化过」这个
     * 判断也在锁里：团队服务器上 {@code shareToCloud} 建完项目就打 prepare-remote，
     * 那条路与本方法并发建同一个 JGit 仓库、互相踩 refs 目录——三种坏法（prepare-remote
     * 直接报错 / 侥幸成功 / 建成了但工作区残留 .awd/ 让首推被拒）都出现过，
     * 而且只有 e2e 才抓得到：本进程内单跑任一条路径都是绿的。
     */
    void autoEnableNow(long projectId, Long userId, String userName) {
        autoEnableNow(projectId, userId, userName, false);
    }

    private void autoEnableNow(long projectId, Long userId, String userName, boolean respectBackoff) {
        try {
            sessionService.runLocked(projectId, () -> {
                if (repoService.isInitialized(projectId)) {
                    attempts.remove(projectId);
                    return;
                }
                // request() 的判断挡不住「被拒之前就已排队」的任务：打开文件夹时导入的变更信号先派出异步任务，
                // 随后同步建基线才被护栏拒绝。排队的任务不能再重估——既会重复遍历大目录，结论一旦不同
                // 还会在打开返回之后往律师的文件夹写 .awd/（CI run 49933135412 的 @TempDir 清理失败）。
                // A refusal below replaces this project's attempt: a stale one (e.g. "our young staging lock may heal")
                // would keep the versions view saying CHECKING until restart.
                if (refusedTooLarge.contains(projectId)) {
                    attempts.remove(projectId);
                    return;
                }
                long now = clock.getAsLong();
                Attempt previous = attempts.get(projectId);
                // Two attempts can pass the pre-lock check before either fails (e.g. an async AutoEnableRequest
                // queued during openLocalFolder racing with autoEnableAfterLocalImport): re-check backoff under
                // the repository lock so the waiting caller does not immediately run a second attempt.
                if (respectBackoff && previous != null && now < previous.nextAt()) return;
                // dev-board#2536: "initialised" is the main branch. An empty repository left by an interrupted
                // first init falls through and is completed in place; the team server's repository waiting for
                // the first push is never given a commit; one that holds something is left alone (logged once).
                RepoState state = repoService.inspectRepository(projectId);
                String fingerprint = fingerprint(projectId, state);
                if (previous != null && !fingerprint.equals(previous.fingerprint())) previous = null;   // it changed
                if (previous != null && previous.failures() >= MAX_AUTOMATIC_ATTEMPTS) {
                    attempts.put(projectId, new Attempt(previous.failures(), now + RECHECK_MILLIS, fingerprint, state.kind()));
                    return;
                }
                if (state.kind() == RepoState.Kind.AWAITING_FIRST_PUSH) {
                    attempts.put(projectId, new Attempt(0, now + RECHECK_MILLIS, fingerprint, state.kind()));
                    return;
                }
                if (state.kind() == RepoState.Kind.INCOMPLETE_UNSAFE) {
                    recordUnsafe(projectId, state, fingerprint, now);
                    return;
                }
                Project project = projectRepository.findById(projectId).orElse(null);
                if (project == null) return;      // 事务还没提交/项目已删：下一个信号再说
                // Loose files: recorded like an opt-out, so a status read does not queue a new check every time.
                if (project.isLooseFileWorkspace() || Boolean.TRUE.equals(project.getVersionOptOut())) {
                    attempts.put(projectId, new Attempt(0, now + RECHECK_MILLIS, fingerprint, state.kind()));
                    return;
                }
                if (!withinGuardrail(projectId)) {
                    attempts.remove(projectId);
                    return;
                }
                String author = authorName(userId, userName, project);
                try {
                    sessionService.enableVersionRecording(projectId,
                            author, authorEmail(projectId, userId, author));
                } catch (RuntimeException e) {
                    int failures = previous == null ? 1 : previous.failures() + 1;
                    long wait = failures >= MAX_AUTOMATIC_ATTEMPTS ? RECHECK_MILLIS : FIRST_RETRY_MILLIS << (failures - 1);
                    // The repository as this attempt left it (its layout step may have written it): the next attempt
                    // compares against this, so our own write is not taken for "the repository changed".
                    RepoState after = repoService.inspectRepository(projectId);
                    attempts.put(projectId, new Attempt(failures, now + wait, fingerprint(projectId, after), after.kind()));
                    log.warn("自动开启版本记录失败（第 {}/{} 次），{}: project={}", failures, MAX_AUTOMATIC_ATTEMPTS,
                            failures >= MAX_AUTOMATIC_ATTEMPTS ? "本次运行不再自动重试，版本库有变化或手动开启时再试"
                                    : "稍后在下一次改动或打开项目时重试", projectId, e);
                    return;
                }
                attempts.remove(projectId);
                log.info("已自动开启版本记录: project={}", projectId);
            });
        } catch (Exception e) {
            log.warn("自动开启版本记录失败（已忽略）: project={}", projectId, e);
        }
    }

    /**
     * A repository we must not touch is reported (once) and re-checked in 30 min. Our own young staging lock is not:
     * it heals when it reaches {@link RepoState#STALE_LOCK_AGE}, so it is re-checked then and never shown as unsafe.
     */
    private void recordUnsafe(long projectId, RepoState state, String fingerprint, long now) {
        if (state.repairMayBeRunning()) {
            long remaining = RepoState.STALE_LOCK_AGE.toMillis();
            try {
                java.nio.file.Path lock = repoService.gitDir(projectId).resolve(RepoState.REPAIR_INDEX_LOCK);
                long age = System.currentTimeMillis()
                        - java.nio.file.Files.getLastModifiedTime(lock, java.nio.file.LinkOption.NOFOLLOW_LINKS).toMillis();
                remaining = Math.max(0, remaining - age);
            } catch (java.io.IOException ignored) {
                // gone already: re-check soon
                remaining = 0;
            }
            attempts.put(projectId, new Attempt(0, now + remaining + 1_000, fingerprint, state.kind(), true));
            return;
        }
        try { repoService.requireCompletable(projectId); } catch (VersionException ignored) { }
        attempts.put(projectId, new Attempt(0, now + RECHECK_MILLIS, fingerprint, state.kind()));
    }

    /** auto-enable is off: inspect and record (so the versions view can say why), never enable. */
    private void inspectOnly(long projectId) {
        try {
            sessionService.runLocked(projectId, () -> {
                if (repoService.isInitialized(projectId)) {
                    attempts.remove(projectId);
                    return;
                }
                if (refusedTooLarge.contains(projectId)) {
                    attempts.remove(projectId);
                    return;
                }
                long now = clock.getAsLong();
                Attempt previous = attempts.get(projectId);
                if (previous != null && now < previous.nextAt()) return;
                RepoState state = repoService.inspectRepository(projectId);
                String fingerprint = fingerprint(projectId, state);
                if (state.kind() == RepoState.Kind.INCOMPLETE_UNSAFE) recordUnsafe(projectId, state, fingerprint, now);
                else attempts.put(projectId, new Attempt(0, now + RECHECK_MILLIS, fingerprint, state.kind()));
            });
        } catch (Exception e) {
            log.debug("检查版本库状态失败（已忽略）: project={}", projectId, e);
        }
    }

    /** What "the repository changed" means for the retry bound: its state, and its config (e.g. a stamp fixed). */
    private String fingerprint(long projectId, RepoState state) {
        java.nio.file.Path config = repoService.gitDir(projectId).resolve("config");
        long modified = -1, size = -1;
        try {
            modified = java.nio.file.Files.getLastModifiedTime(config, java.nio.file.LinkOption.NOFOLLOW_LINKS).toMillis();
            size = java.nio.file.Files.size(config);
        } catch (java.io.IOException ignored) {
            // absent config: kind and reason say enough
        }
        return state.kind() + ":" + state.reason() + ":" + modified + ":" + size;
    }

    /**
     * Repair on open (dev-board#2536): the version panel's status read asks for the completion of an interrupted
     * first init (asynchronously, through the same gates and backoff as any auto-enable request; never throws), and
     * learns why recording has not started when it cannot: {@code UNSAFE} (the repository holds something we must not
     * touch) or {@code REPAIR_FAILED} (automatic attempts used up); {@code CHECKING} while the first check is still
     * queued or our own young staging lock may heal (the panel asks again, shows no turn-on button). Null otherwise.
     * With auto-enable off the state is still inspected and recorded, never enabled.
     * Cheap on the calling thread: one existence check and map lookups.
     */
    public String requestRepair(long projectId, Long userId) {
        try {
            if (!java.nio.file.Files.exists(repoService.gitDir(projectId), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return null;
            request(projectId, userId, null, com.checkba.service.AppLanguageScope.current(), !autoEnable);
            Attempt attempt = attempts.get(projectId);
            // The check was queued (production's executor is asynchronous): say so, and the panel asks again shortly.
            if (attempt == null) return inFlight.contains(projectId) ? "CHECKING" : null;
            if (attempt.repairRunning()) return "CHECKING";
            if (attempt.kind() == RepoState.Kind.INCOMPLETE_UNSAFE) return "UNSAFE";
            if (attempt.failures() >= MAX_AUTOMATIC_ATTEMPTS) return "REPAIR_FAILED";
            return null;
        } catch (Exception e) {
            log.debug("检查未建完的版本库失败（已忽略）: project={}", projectId, e);
            return null;
        }
    }

    /**
     * 「打开文件夹」导入完成后同步建基线（教程问题 16，dev-board#1713）：律师刚导入的全量
     * 就是「初始版本」，不能让它们在第一次退出时全部显示成待提交。与异步触发点同受
     * 总开关、已关闭、护栏三道闸；被护栏拒绝时不开，版本面板沿用「文件夹太大没有自动开启」的提示。
     * iCloud 占位文件先请求下载并暂缓建基线，不让 JGit 的内核读取阻塞打开项目。
     * 调用方不得持有会与仓库锁反向嵌套的锁。
     */
    public void autoEnableAfterLocalImport(long projectId, Long userId) {
        if (!autoEnable) return;
        if (refusedTooLarge.contains(projectId)) return;
        // An attempt that just failed (e.g. the one queued by this import's change signals) set a backoff: it holds here
        // too, so one open does not attempt twice; the next open after the wait retries (dev-board#2536).
        Attempt recorded = attempts.get(projectId);
        if (recorded != null && clock.getAsLong() < recorded.nextAt()) return;
        autoEnableNow(projectId, userId, null, true);
    }

    record CoreBaselinePolicy(String skipReason, String authorName, String authorEmail) {}

    /** Synchronous policy check under the caller's repository lock. Handoff must see failures. */
    CoreBaselinePolicy coreBaselinePolicy(Project project, long actorId, Map<String, Long> beforeSizes) {
        if (project.isLooseFileWorkspace()) return new CoreBaselinePolicy("LOOSE_FILES", null, null);
        if (Boolean.TRUE.equals(project.getVersionOptOut())) return new CoreBaselinePolicy("OPT_OUT", null, null);
        if (!autoEnable) return new CoreBaselinePolicy("AUTO_ENABLE_DISABLED", null, null);
        if (refusedTooLarge.contains(project.getId())) return new CoreBaselinePolicy("GUARDRAIL", null, null);
        long additionalBytes = 0;
        try {
            Path work = repoService.workTree(project.getId());
            for (var before : beforeSizes.entrySet()) {
                var attributes = Files.readAttributes(work.resolve(before.getKey()), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!attributes.isRegularFile()) throw new IOException("Baseline target is not a regular file");
                additionalBytes = Math.addExact(additionalBytes, Math.max(0L, before.getValue() - attributes.size()));
            }
        } catch (IOException | ArithmeticException error) {
            throw new VersionException("无法核验修改前版本大小", error);
        }
        if (!withinGuardrail(project.getId(), additionalBytes)) return new CoreBaselinePolicy("GUARDRAIL", null, null);
        var actor = userRepository.findById(actorId).orElseThrow(() -> new VersionException("版本作者已不可用"));
        String author = UserService.signatureName(actor);
        if (author == null || author.isBlank()) throw new VersionException("版本作者缺少有效署名");
        return new CoreBaselinePolicy(null, author, authorEmail(project.getId(), actorId, author));
    }

    /**
     * 工作区体积护栏。超过任一阈值即拒，并记进 {@link #refusedTooLarge} —— 本进程不再
     * 反复估算。遍历早停：撞到阈值立刻 TERMINATE，不会把几十 G 的目录整个走完。
     * 跳过 {@code .awd/}（我们自己写的清单，不算律师的材料）。
     */
    private boolean withinGuardrail(long projectId) {
        return withinGuardrail(projectId, 0);
    }

    private boolean withinGuardrail(long projectId, long additionalBytes) {
        if (additionalBytes > maxBytes) {
            refusedTooLarge.add(projectId);
            attempts.remove(projectId);
            return false;
        }
        Path root;
        try {
            root = repoService.workTree(projectId);
        } catch (Exception e) {
            log.warn("估算工作区体积前解析项目目录失败: project={}", projectId, e);
            return false;
        }
        if (!Files.isDirectory(root)) return true;   // 还没有目录 = 空项目，随便开
        Estimate est = estimate(root, maxBytes - additionalBytes, maxFiles);
        if (!est.exceeded()) return true;
        refusedTooLarge.add(projectId);
        attempts.remove(projectId);
        log.info("项目文件夹过大，不自动开启版本记录（律师仍可在版本记录面板手动开启）: "
                + "project={}, 已扫描={}字节/{}个文件, 上限={}字节/{}个文件",
                projectId, est.bytes(), est.files(), maxBytes, maxFiles);
        return false;
    }

    record Estimate(long bytes, int files, boolean exceeded) {}

    /** 早停式体积估算。包内可见供测试直接验证「超阈值就不再往下走」。 */
    static Estimate estimate(Path root, long maxBytes, int maxFiles) {
        long[] bytes = {0L};
        int[] files = {0};
        boolean[] exceeded = {false};
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(root)) return FileVisitResult.CONTINUE;
                    String dirName = String.valueOf(dir.getFileName());
                    return ".awd".equals(dirName) || com.checkba.service.LocalProjectService.isIgnoredDirectoryName(dirName)
                            ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (!attrs.isRegularFile()) return FileVisitResult.CONTINUE;
                    files[0]++;
                    bytes[0] += attrs.size();
                    if (bytes[0] > maxBytes || files[0] > maxFiles) {
                        exceeded[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;   // 读不动的条目跳过，不因为它整体放弃
                }
            });
        } catch (IOException e) {
            // 遍历本身失败（权限/盘拔了）：当作"估不出来"，按超限处理，不冒然开启
            log.warn("估算工作区体积失败: root={}", LogSafe.chars(root), e);
            return new Estimate(bytes[0], files[0], true);
        }
        return new Estimate(bytes[0], files[0], exceeded[0]);
    }

    private String authorName(Long userId, String userName, Project project) {
        if (userName != null && !userName.isBlank()) return userName;
        Long id = userId != null ? userId : project.getUserId();
        if (id == null) return LangText.of("用户", "User");
        return userRepository.findById(id)
                .map(UserService::signatureName)
                .orElse(LangText.of("用户", "User"));
    }

    /** 口径与 VersionController.email 一致——同一个出口 {@link VersionAuthorResolver}。 */
    private String authorEmail(long projectId, Long userId, String authorName) {
        return authorResolver != null
                ? authorResolver.email(projectId, userId, authorName)
                : VersionAuthorResolver.localEmail(authorName);
    }

    // ==================== 关闭与 opt-out ====================

    /**
     * 关闭版本记录并删除全部历史。
     *
     * <p>先落 opt-out 再动手：中途失败要把标记撤回来——「关闭没成功」和
     * 「以后别再自动开」不能凑成一半一半的状态。
     *
     * <p>已经放进团队案件库的案卷本期直接拒绝：那份历史同事那边还在用，
     * 本地单方面删掉之后的云端语义（还能不能取回最新稿、成员那边看到什么）
     * 没有想清楚之前不做。
     */
    public void disableVersionRecording(long projectId) {
        if (remoteRepository.findByProjectId(projectId).isPresent()) {
            throw VersionException.userFacing(LangText.of(
                    "这份案卷已放进团队案件库，本机不能单独关闭版本记录",
                    "This case file is in the Team Case Library, so version history cannot be turned off on this device alone"));
        }
        setOptOut(projectId, true);
        try {
            sessionService.disableVersionRecording(projectId);
        } catch (RuntimeException e) {
            setOptOut(projectId, false);
            throw e;
        }
        refusedTooLarge.remove(projectId);
    }

    /** 手动开启时清掉 opt-out：律师自己又要了，就不能再拿旧标记拦住后续的自动开启。 */
    public void clearOptOut(long projectId) {
        repoService.requireVersionRecordingSupported(projectId);
        attempts.remove(projectId);   // turning it on by hand starts the automatic attempts afresh
        setOptOut(projectId, false);
    }

    private void setOptOut(long projectId, boolean value) {
        projectRepository.findById(projectId).ifPresent(p -> {
            if (Boolean.valueOf(value).equals(p.getVersionOptOut())) return;
            p.setVersionOptOut(value);
            projectRepository.save(p);
        });
    }
}
