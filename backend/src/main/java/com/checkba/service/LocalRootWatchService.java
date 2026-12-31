// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.entity.Project;
import com.checkba.repository.ProjectRepository;
import com.checkba.version.WorkSessionService;
import io.methvin.watcher.DirectoryWatcher;
import io.methvin.watcher.hashing.FileHasher;
import io.methvin.watchservice.MacOSXListeningWatchService;
import jakarta.annotation.PreDestroy;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 本地文件夹项目的文件系统监听：Finder 里的增删改 → 防抖 → LocalProjectService.reconcileProject。
 *
 * 设计要点：
 * - 只监听 localRoot 非空的项目；托管项目的一切变更都经由应用自身，无需监听。
 * - 对账幂等且**只写数据库、绝不写磁盘**——应用自己的写盘（自动保存/版本退回/切稿）
 *   触发的事件走到对账也只是无事发生，天然没有自写回环。
 * - 版本记录信号不在这里发：createFolder/createOrUpdateFile/delete 服务方法内部自带
 *   signalChange，「Finder 里的动作」因此同样进版本记录。
 * - watcher 起不来（平台不支持/权限被拒）只降级不报错：外部改动退化为
 *   重新打开项目时的全量重扫（openLocalFolder 幂等导入）。
 * - 事件回调与对账都在单线程执行器上跑：同一时刻至多一个对账在进行，天然串行。
 */
@Service
public class LocalRootWatchService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(LocalRootWatchService.class);

    /** 防抖窗口：合并同一波写入/拷贝事件，同时将拖入新文件后的感知延迟压在 ≤ 1.5s（dev-board#2509 Round-9 P0 #2）。 */
    static final long DEBOUNCE_MILLIS = 250;
    /** 连续事件突发时的最大防抖上限：防止 Finder 连续写扩展属性/元数据不断重置计时器拖慢反馈。 */
    static final long MAX_DEBOUNCE_MILLIS = 500;
    /** macOS FSEvents 回调汇聚延迟（秒）：DirectoryWatcher 默认 0.5s，收紧至 0.1s 显著缩短文件落盘到 UI 提示的时延。 */
    static final double MAC_FSEVENTS_LATENCY_SECONDS = 0.1;

    /**
     * 监听器给每个文件算的"指纹"——**只取 mtime，绝不能用默认的内容哈希**。
     *
     * DirectoryWatcher 用这个指纹去重 MODIFY 事件，默认的 {@code FileHasher.DEFAULT_FILE_HASHER}
     * 是「完整读一遍文件算 murmur3」。它在 watchAsync 建立监听时（PathUtils.initWatcherState）
     * 就会把整棵树的每个文件从头读到尾，而且不受 MAX_IMPORT_ENTRIES 那种上限约束。
     *
     * 在 iCloud「优化 Mac 储存空间」的文件夹上这是灾难：被驱逐的文件在磁盘上是
     * dataless 占位（stat 能秒回真实大小，st_blocks=0），**一旦 read 就触发下载**。
     * 于是"打开一个项目文件夹"等于"把整个文件夹从 iCloud 拉回本地"——本机实测单个
     * 23KB 的已驱逐文件光首次 read 就要 1.28 秒（延迟决定，与大小无关），几百个文件
     * 就是几分钟的后台狂拉，网络和磁盘全被占住。
     *
     * mtime 指纹只 stat，不读内容，因此不会把文件拽下来。代价是"内容变了但 mtime 没变"
     * 的修改不会触发事件——真实编辑不存在这种情况；何况监听回调压根不看事件内容，
     * 只是排一次幂等的全量对账（见 {@link #scheduleReconcile}）。
     */
    static final FileHasher WATCH_FILE_HASHER = FileHasher.LAST_MODIFIED_TIME;

    private final ProjectRepository projectRepository;
    private final LocalProjectService localProjectService;
    private final LocalProjectFileChangeService fileChanges;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WorkSessionService workSessionService;

    private static final class WatchState {
        // 注册可能遍历很大的目录；只串行同一项目，stop/shutdown 不等待这把锁。
        final Object registrationLock = new Object();
        DirectoryWatcher watcher;
        boolean registered;
        boolean deleted;
        long generation;
        long reconcileGeneration;
        long burstStartNanos;
        int followUps;
    }

    private final Map<Long, WatchState> watchers = new ConcurrentHashMap<>();
    private final Map<Long, ScheduledFuture<?>> pending = new ConcurrentHashMap<>();
    /** Projects whose pending reconcile registers files the app itself has just written. */
    private final java.util.Set<Long> owed = ConcurrentHashMap.newKeySet();
    private volatile boolean reconciling;
    /** How many more reconciles one request is followed by while each still finds something to change. */
    private static final int MAX_FOLLOW_UPS = 5;
    private final AtomicBoolean startupScheduled = new AtomicBoolean();
    private volatile Future<?> startupTask;
    private volatile boolean closing;
    /** 对账/防抖专用单线程：同一时刻至多一个对账，天然串行。 */
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "local-root-reconcile");
        t.setDaemon(true);
        return t;
    });
    /** 监听循环与单次启动注册：循环会永久占用线程，注册也可能慢；两者都不能占住
     *  对账单线程，否则已打开项目的实时变动会排在全部存量目录扫描之后。 */
    private final java.util.concurrent.ExecutorService watchExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "local-root-watch");
        t.setDaemon(true);
        return t;
    });

    public LocalRootWatchService(ProjectRepository projectRepository,
                                 LocalProjectService localProjectService,
                                 LocalProjectFileChangeService fileChanges) {
        this.projectRepository = projectRepository;
        this.localProjectService = localProjectService;
        this.fileChanges = fileChanges;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        if (closing || !startupScheduled.compareAndSet(false, true)) return;
        try {
            // watchAsync 只有事件循环是异步的，目录注册仍会阻塞调用线程。
            startupTask = watchExecutor.submit(() -> {
                if (closing) return;
                try {
                    for (Project p : projectRepository.findByLocalRootIsNotNull()) {
                        if (closing) return;
                        if (StringUtils.hasText(p.getLocalRoot())) {
                            ensureWatch(p.getId(), p.getLocalRoot(), true);
                        }
                    }
                } catch (RuntimeException e) {
                    if (!closing) log.warn("恢复项目文件夹监听失败（可在重开项目时重试）: {}", e.toString());
                }
            });
        } catch (RejectedExecutionException e) {
            if (!closing) log.warn("无法安排项目文件夹监听恢复: {}", e.toString());
        }
    }

    @EventListener
    public void onLocalProjectOpened(LocalProjectService.LocalProjectOpened event) {
        ensureWatch(event.projectId(), event.localRoot());
    }

    /** 上一轮对账让开了应用没提交的操作；它结束了，补一轮（dev-board#3044）。 */
    @EventListener
    public void onReconcileDeferred(ProjectFileService.ReconcileDeferred event) {
        scheduleReconcile(event.projectId());
    }

    @EventListener
    public void onProjectDeleted(ProjectService.ProjectDeletedEvent event) {
        WatchState state = watchers.computeIfAbsent(event.projectId(), id -> new WatchState());
        synchronized (state) { state.deleted = true; }
        stopWatch(event.projectId());
    }

    /**
     * 幂等：已在监听则无事发生。失败只降级（见类注释）。
     *
     * @return 是否真的挂上了监听。挂不上不是「慢」而是硬失败，调用方（和测试）需要能区分。
     */
    public boolean ensureWatch(long projectId, String localRoot) {
        return ensureWatch(projectId, localRoot, false);
    }

    private boolean ensureWatch(long projectId, String localRoot, boolean startup) {
        if (closing) return false;
        WatchState state = watchers.computeIfAbsent(projectId, id -> new WatchState());
        synchronized (state.registrationLock) {
            final long generation;
            synchronized (state) {
                // 一次 stop 也取消还没开始的启动恢复；明确重开仍可注册新一代。
                if (closing || state.deleted || (startup && state.generation != 0)) return false;
                if (state.registered) return true;
                generation = state.generation;
            }
            DirectoryWatcher watcher = null;
            try {
                if (startup && !hasCurrentRoot(projectId, localRoot)) return false;
                Path root = Paths.get(localRoot);
                if (!Files.isDirectory(root)) {
                    log.warn("不监听不可达的项目文件夹: project={}", projectId);
                    return false;
                }
                watcher = createWatcher(root, () -> {
                    synchronized (state) {
                        if (!closing && state.generation == generation) {
                            if (workSessionService != null) workSessionService.markSessionChanged(projectId);
                            scheduleReconcile(projectId);
                        }
                    }
                });
                final DirectoryWatcher registeredWatcher = watcher;
                synchronized (state) {
                    if (closing || state.deleted || state.generation != generation) return false;
                    state.watcher = watcher;
                }
                CompletableFuture<Void> watching = watcher.watchAsync(watchExecutor);
                watching.whenComplete((v, err) -> {
                    boolean endedCurrent;
                    boolean wasRegistered;
                    synchronized (state) {
                        endedCurrent = state.watcher == registeredWatcher;
                        wasRegistered = state.registered;
                        if (endedCurrent) {
                            state.watcher = null;
                            state.registered = false;
                            state.generation++;
                        }
                    }
                    if (endedCurrent && !closing) {
                        log.warn("文件夹监听终止（降级为重开项目时重扫）: project={} ({})",
                                projectId, err == null ? "监听循环已退出" : err.toString());
                    }
                    if (endedCurrent && wasRegistered) closeWatcher(registeredWatcher);
                });
                // 启动快照到目录注册之间可能已解绑项目，不能留下迟到的监听。
                boolean current = !startup || (!closing && hasCurrentRoot(projectId, localRoot));
                synchronized (state) {
                    if (closing || state.deleted || !current || state.generation != generation
                            || state.watcher != watcher || watching.isDone()) return false;
                    state.registered = true;
                    // 注册前的文件变动会成为 watcher 的初始基线，不能靠事件补回。
                    // 只为启动恢复安排一次补偿，沿用本代防抖队列与停止护栏。
                    if (startup) scheduleReconcile(projectId);
                }
                log.info("已监听项目文件夹: project={}", projectId);
                return true;
            } catch (Exception e) {
                if (!closing) log.warn("启动文件夹监听失败（降级为重开项目时重扫）: project={} ({})",
                        projectId, e.toString());
                return false;
            } finally {
                boolean retained;
                synchronized (state) {
                    retained = state.watcher == watcher && state.registered;
                    if (!retained && watcher != null && state.watcher == watcher) {
                        state.watcher = null;
                        state.generation++;
                    }
                }
                if (!retained) closeWatcher(watcher);
            }
        }
    }

    private boolean hasCurrentRoot(long projectId, String localRoot) {
        return projectRepository.findById(projectId)
                .filter(project -> localRoot.equals(project.getLocalRoot())).isPresent();
    }

    DirectoryWatcher createWatcher(Path root, Runnable onChange) throws java.io.IOException {
        DirectoryWatcher.Builder builder = DirectoryWatcher.builder()
                    .path(root)
                    .fileHasher(WATCH_FILE_HASHER)   // 见 WATCH_FILE_HASHER：默认值会读穿整个文件夹
                    .listener(event -> {
                        // 噪声条目（.DS_Store/.git/~$ 锁文件等，同 LocalProjectService.isIgnoredEntryName
                        // 一套口径）本来就不会被 importFolder 收录，让它们也能触发一次对账没有意义，
                        // 只是白跑一次全量扫描（dev-board#903 一类现场：系统「选择文件夹」对话框浏览到
                        // 已跟踪的项目目录时，Finder 视图会在目录里落一个 .DS_Store，被监听器当成
                        // 「有改动」排一次对账）。OVERFLOW 不带具体路径，仍然要对账（宁可多扫，不能漏）。
                        // 注意（v0.49.0 BUG-06，partial）：这里只去掉了噪声条目触发的空对账；真机上
                        // 「浏览到项目目录后 .awd/tree.json 被写」的完整因果链未坐实（没在真机上抓到
                        // 是哪一次对账/哪条写路径落的盘），不能据此宣称该现象已根治。
                        Path changed = event.path();
                        if (changed != null && LocalProjectService.isIgnoredWatchPath(root, changed)) {
                            return;
                        }
                        onChange.run();
                    });
        if (isMacOs()) {
            builder.watchService(new MacOSXListeningWatchService(new MacOSXListeningWatchService.Config() {
                @Override
                public double latency() {
                    return MAC_FSEVENTS_LATENCY_SECONDS;
                }

                @Override
                public FileHasher fileHasher() {
                    // 与 DirectoryWatcher.Builder 默认一致：原生监听器内不用内容哈希，顶层仍用 WATCH_FILE_HASHER（mtime）
                    return null;
                }
            }));
        }
        return builder.build();
    }

    private static boolean isMacOs() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("mac");
    }

    /** 该项目当前是否确实在监听中：注册失败或事件循环已死都是 false。 */
    public boolean isWatching(long projectId) {
        WatchState state = watchers.get(projectId);
        if (state == null) return false;
        synchronized (state) { return !closing && !state.deleted && state.registered; }
    }

    public void stopWatch(long projectId) {
        stopWatch(projectId, null);
    }

    private void stopWatch(long projectId, Long expectedGeneration) {
        WatchState state = watchers.computeIfAbsent(projectId, id -> new WatchState());
        DirectoryWatcher watcher;
        synchronized (state) {
            if (expectedGeneration != null && state.generation != expectedGeneration) return;
            state.generation++;
            // macOS register/close 共用原生监听器的 monitor；未完成注册时 close
            // 会反过来阻塞退出。撤代后由 ensureWatch 的 finally 在注册返回时关闭。
            watcher = state.registered ? state.watcher : null;
            state.registered = false;
            state.watcher = null;
            state.burstStartNanos = 0L;
            ScheduledFuture<?> f = pending.remove(projectId);
            if (f != null) f.cancel(false);
        }
        closeWatcher(watcher);
    }

    private void closeWatcher(DirectoryWatcher watcher) {
        if (watcher == null) return;
        try { watcher.close(); } catch (java.io.IOException e) {
            log.warn("关闭文件夹监听失败: {}", e.toString());
        }
    }

    /** Registers what a finished request wrote into a watched folder without waiting for the file events. */
    public void reconcileSoon(long projectId) {
        WatchState state = watchers.get(projectId);
        if (state == null) return;
        synchronized (state) {
            if (closing || state.deleted || !state.registered) return;
            state.followUps = 0;
            scheduleReconcile(projectId);
            owed.add(projectId);
        }
    }

    /**
     * A reconcile that ran beside the request can leave duplicate rows; the next one clears them and registers those
     * files again (dev-board#3144). So the request is done with once a reconcile changes nothing, or after a few tries.
     */
    private void followUp(long projectId, WatchState state) {
        synchronized (state) {
            if (closing || state.deleted || !state.registered || state.followUps >= MAX_FOLLOW_UPS) return;
            state.followUps++;
            scheduleReconcile(projectId);
            owed.add(projectId);
        }
    }

    /**
     * Whether files are being registered, or are about to be after {@link #reconcileSoon}. A reconcile that merely
     * waits after some outside change does not count: a file that keeps changing would then keep this true for good.
     */
    public boolean isRegistering() {
        // In this order: the task raises reconciling before it leaves pending.
        return owed.stream().map(pending::get).anyMatch(f -> f != null && !f.isDone()) || reconciling;
    }

    private void scheduleReconcile(long projectId) {
        WatchState state = watchers.computeIfAbsent(projectId, id -> new WatchState());
        synchronized (state) {
            if (closing || state.deleted) return;
            long generation = state.generation;
            long reconcileGeneration = ++state.reconcileGeneration;
            long nowNanos = System.nanoTime();
            if (state.burstStartNanos == 0L) {
                state.burstStartNanos = nowNanos;
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, nowNanos - state.burstStartNanos));
            long delayMs = Math.max(0L, Math.min(DEBOUNCE_MILLIS, MAX_DEBOUNCE_MILLIS - elapsedMs));
            ScheduledFuture<?> prev = pending.put(projectId, executor.schedule(() -> {
                boolean wasOwed;
                synchronized (state) {
                    if (closing || state.deleted || state.generation != generation
                            || state.reconcileGeneration != reconcileGeneration) return;
                    state.burstStartNanos = 0L;
                    reconciling = true;
                    wasOwed = owed.remove(projectId);
                    pending.remove(projectId);
                }
                try {
                    LocalProjectService.ReconcileResult r;
                    try {
                        r = localProjectService.reconcileProject(projectId);
                        if (wasOwed && r.changed() > 0) followUp(projectId, state);
                    } finally {
                        reconciling = false;
                    }
                    // 独立事务已提交、整轮对账结束后才通知，避免文件树读到搬移的中间态。
                    synchronized (state) {
                        if (closing || state.deleted || state.generation != generation) return;
                    }
                    // 权限查库、SSE 发送与原生 close 均可能阻塞，不持有生命周期锁。
                    if (r.changed() > 0) fileChanges.filesChanged(projectId);
                    if (r.rootMissing()) {
                        // 只停产生这次结果的那一代，不能误停期间已重开的监听。
                        stopWatch(projectId, generation);
                    }
                } catch (Exception e) {
                    log.warn("对账失败: project={} ({})", projectId, e.getMessage());
                }
            }, delayMs, TimeUnit.MILLISECONDS));
            // Cancelled only once replaced, so that isRegistering() never finds the project without a live task.
            if (prev != null) prev.cancel(false);
        }
    }

    @PreDestroy
    public void shutdown() {
        closing = true;
        Future<?> startup = startupTask;
        if (startup != null) startup.cancel(true);
        for (Long id : watchers.keySet()) {
            stopWatch(id);
        }
        executor.shutdownNow();
        watchExecutor.shutdownNow();
    }
}
