// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault.sync;

import com.checkba.util.LogSafe;
import com.checkba.service.account.AccountService;
import com.checkba.service.vault.VaultEventService;
import com.checkba.service.vault.VaultService;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 团队 vault 的同步调度（A2）。只同步团队 vault（scope {@code team:<id>}，与服务器 vaultId 相同）；
 * 个人 vault 只在本机。
 *
 * <ul>
 *   <li>触发：本地文件变化（防抖 2 秒）、每 30 秒拉一次、用户点「立即同步」。同一时刻只跑一轮。</li>
 *   <li>暂停/恢复记在同步状态里（重启后仍暂停）。</li>
 *   <li>账户断开（退出登录）：停止同步，<b>本地文件原样保留</b>；重新连接同一账户后接着同步。</li>
 *   <li>锁：把「对当前成员只读」的判断交给 {@link VaultService#setLockGuard}，编辑器与本地写接口一并只读。</li>
 * </ul>
 * 唯一的出站目的地是已连接的官网账户地址（与团队记忆同一处），见 legal/PRIVACY.md。
 */
@Service
public class VaultSyncService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(VaultSyncService.class);
    static final long POLL_SECONDS = 30;
    static final long DEBOUNCE_MILLIS = 2000;
    /** 应用运行期间多久核对一次是否还在团队（同步暂停时也核对）。按钟点算，睡眠的时间也计入。 */
    static final long TEAM_CHECK_MILLIS = 6 * 60 * 60 * 1000L;
    private static final int MAX_CONFLICTS_SHOWN = 20;
    /** 账户站点还没有 vault 同步接口（404/405/501）：不当错误，30 分钟后再探一次。 */
    static final long UNAVAILABLE_RETRY_MILLIS = 30 * 60 * 1000L;

    /** 前端显示的同步状态。state：off / signed_out / no_access / unavailable / paused / syncing / idle / offline / error。 */
    public record Status(String state, String vaultId, String role, long lastSyncAt, int pulled, int pushed,
                         List<String> conflicts, List<VaultSyncEngine.Problem> problems, List<VaultSyncApi.Lock> locks,
                         boolean paused, long usedBytes, long quotaBytes) {}

    private final VaultService vault;
    private final VaultEventService events;
    private final ObjectProvider<AccountService> accounts;
    private final boolean localMode;

    /** 只护着引擎的更换与排程，不跨网络请求、不推送：对话取本机总表、换知识库时都要它。 */
    private final Object lock = new Object();
    /** 一次只跑一轮同步；历史、恢复、锁定、暂停也排在这里。网络请求只在这把锁里。 */
    private final java.util.concurrent.locks.ReentrantLock round = new java.util.concurrent.locks.ReentrantLock();
    // 状态字段 volatile：status() 不拿 lock，同步进行中（网络 IO）界面照样能读到状态
    private volatile VaultSyncEngine engine;
    private volatile String engineKey;
    /** 引擎是为哪一次选择准备的。 */
    private volatile VaultService.Selection selection;
    private volatile String state = "off";
    private volatile String role;
    private volatile long lastSyncAt;
    private volatile VaultSyncEngine.Report lastReport;
    private final List<String> recentConflicts = java.util.Collections.synchronizedList(new ArrayList<>());
    private volatile long usedBytes;
    private volatile long quotaBytes;
    private volatile long unavailableUntil;
    private VaultSyncApi apiOverride;

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "vault-sync");
        t.setDaemon(true);
        return t;
    });
    private ScheduledFuture<?> pending;

    public VaultSyncService(VaultService vault, VaultEventService events, ObjectProvider<AccountService> accounts,
                            @Value("${security.local-mode:false}") boolean localMode) {
        this.vault = vault;
        this.events = events;
        this.accounts = accounts;
        this.localMode = localMode;
        if (localMode) {
            events.addListener(paths -> requestSync(paths == null ? 0 : DEBOUNCE_MILLIS));
            scheduler.scheduleWithFixedDelay(() -> requestSync(0), POLL_SECONDS, POLL_SECONDS, TimeUnit.SECONDS);
            vault.setLockGuard(this::lockedFolderForMe);
        }
    }

    /** 测试用：替换服务器实现。 */
    void setApiForTest(VaultSyncApi api) {
        this.apiOverride = api;
    }

    // ---------------------------------------------------------------- 对外

    public Status status() {
        VaultSyncEngine.Report r = lastReport;
        VaultSyncEngine e = engine;
        String key = engineKey;
        boolean paused = e != null && e.state().data().paused;
        List<String> conflicts;
        synchronized (recentConflicts) {
            conflicts = List.copyOf(recentConflicts);
        }
        String shown = paused && "idle".equals(state) ? "paused" : state;
        // 刚退出登录：不等下一轮，立刻显示「未登录（本机文件保留）」
        if (key != null && accountFingerprint() == null) shown = "signed_out";
        return new Status(shown, key == null ? null : vaultIdOf(key),
                role, lastSyncAt, r == null ? 0 : r.pulled(), r == null ? 0 : r.pushed(), conflicts,
                r == null ? List.of() : r.problems(), e == null ? List.of() : List.copyOf(e.locks()), paused, usedBytes, quotaBytes);
    }

    /** 立即同步一轮（同步执行，返回结束后的状态）。 */
    public Status syncNow() {
        runOnce(true);
        return status();
    }

    public Status setPaused(boolean paused) throws IOException {
        long asked = vault.selectionNumber();
        round.lock();
        try {
            requireStillSelected(asked);
            VaultSyncEngine e = prepared();
            requireStillSelected(asked);
            if (e != null) {
                e.state().data().paused = paused;
                e.state().save();
            }
        } finally {
            round.unlock();
        }
        publish();
        if (!paused) requestSync(0);
        return status();
    }

    public VaultSyncApi.HistoryPage history(String path, Long before, int limit) {
        long asked = vault.selectionNumber();
        round.lock();
        try {
            return requireEngine(asked).history(path, before, Math.max(1, Math.min(limit, 200)));
        } finally {
            round.unlock();
        }
    }

    public Status revert(String path, long revisionId) throws IOException {
        long asked = vault.selectionNumber();
        round.lock();
        try {
            record(requireEngine(asked).revert(path, revisionId));
        } catch (VaultSyncEngine.Superseded changed) {
            // 服务器上已经恢复；本机现在是另一个知识库，不动它
        } finally {
            round.unlock();
        }
        publish();
        return status();
    }

    public List<VaultSyncApi.Lock> lockFolder(String folder, boolean lockIt) {
        long asked = vault.selectionNumber();
        round.lock();
        try {
            String id = requireEngine(asked).state().data().vaultId;
            VaultSyncApi api = api();
            return lockIt ? api.lock(id, folder) : api.unlock(id, folder);
        } finally {
            round.unlock();
        }
    }

    /** 本机单人使用（桌面端）；多人服务器上没有本机知识库。 */
    boolean enabled() {
        return localMode || apiOverride != null;
    }

    private void checkTeam() {
        if (enabled() && vault.scope().startsWith("team:") && vault.teamAnswerOlderThan(TEAM_CHECK_MILLIS)) vault.refreshScope();
    }

    /** 团队记忆落在本地的哪个 vault（已完成首次同步才算），供记忆工具使用；没有返回 null。 */
    public LocalVault localVault() {
        VaultSyncEngine e;
        VaultService.Selection chosen;
        synchronized (lock) {
            try {
                if (engine == null) prepare(); // 还没准备过引擎
            } catch (IOException ex) {
                return null;
            }
            e = engine;
            chosen = selection;
        }
        if (e == null || !e.state().data().initialized) return null;
        // 刚离开这个团队，引擎下一轮才换
        return vault.isSelected(chosen.number()) ? new LocalVault(chosen) : null;
    }

    /** 用它读写时经 {@link VaultService#whileSelected}，免得中途换成了另一个知识库。 */
    public record LocalVault(VaultService.Selection selection) {
        String vaultId() {
            return selection.scope();
        }
    }

    public String lockedFolderForMe(String path) {
        VaultSyncEngine e = engine;
        return e != null && e.lockedForMe(path) ? e.lockedFolder(path) : null;
    }

    // ---------------------------------------------------------------- 调度

    private void requestSync(long delayMillis) {
        synchronized (lock) {
            if (pending != null && !pending.isDone()) pending.cancel(false);
            pending = scheduler.schedule(() -> runOnce(false), delayMillis, TimeUnit.MILLISECONDS);
        }
    }

    /** dev-board#3198: rounds nobody asked for wait longer while the server cannot be reached. */
    private final com.checkba.service.BackgroundRetry offlineRetry = new com.checkba.service.BackgroundRetry(60_000, 120_000);

    void runOnce(boolean manual) {
        checkTeam();
        boolean refused = false;
        round.lock();
        try {
            VaultSyncEngine e;
            String before = state;
            boolean quiet = false;
            try {
                e = prepared();
                if (e == null) return;
                if (e.state().data().paused && !manual) return;
                // 站点还没有同步接口：退避期内的定时/改动触发什么也不做，不刷状态、不写日志
                if ("unavailable".equals(state) && !manual && System.currentTimeMillis() < unavailableUntil) {
                    quiet = true;
                    return;
                }
                if (!manual && !offlineRetry.due()) {
                    quiet = true;
                    return;
                }
                if (!"unavailable".equals(state)) state = "syncing";
            } catch (IOException failed) {
                state = "error";
                return;
            } finally {
                if (!quiet) publish();
            }
            try {
                try {
                    e.requireSelected();
                    refreshRole(e);
                } catch (VaultSyncApi.ApiException missing) {
                    int status = missing.status();
                    if (status != 404 && status != 405 && status != 501) throw missing;
                    // 账户站点未部署 vault 同步（旧版官网）：本机知识库照常可用，界面显示「仅存于本机」
                    state = "unavailable";
                    unavailableUntil = System.currentTimeMillis() + UNAVAILABLE_RETRY_MILLIS;
                    if (!"unavailable".equals(before)) log.info("vault sync not available on the account server (HTTP {}); retrying in 30 min", status);
                    return;
                }
                unavailableUntil = 0;
                record(e.sync());
            } catch (VaultSyncEngine.Superseded changed) {
                state = "idle"; // 换库的通知会再排一轮，那一轮重新准备引擎
            } catch (VaultSyncApi.OfflineException offline) {
                state = "offline";
            } catch (VaultSyncApi.ApiException answer) {
                refused = answer.status() == 403;
                state = answer.status() == 401 ? "signed_out" : refused ? "no_access" : "error";
                if (!state.equals(before)) log.info("vault sync stopped: {} {}", answer.status(), LogSafe.token(answer.code()));
            } catch (IOException | RuntimeException failed) {
                state = "error";
                if (!"error".equals(before)) log.warn("vault sync failed", LogSafe.trace(failed));
                else log.debug("vault sync failed again: {}", LogSafe.why(failed));
            } finally {
                offlineRetry.done(!"offline".equals(state));
                publish();
            }
        } finally {
            round.unlock();
        }
        if (refused) vault.refreshScope(); // 官网不认这个账户在团队里：离开了就换掉范围
    }

    private void record(VaultSyncEngine.Report r) {
        lastReport = r;
        lastSyncAt = System.currentTimeMillis();
        state = r.offline() ? "offline" : "idle";
        synchronized (recentConflicts) {
            for (String c : r.conflictCopies()) {
                recentConflicts.remove(c);
                recentConflicts.add(0, c);
            }
            while (recentConflicts.size() > MAX_CONFLICTS_SHOWN) recentConflicts.remove(recentConflicts.size() - 1);
        }
    }

    private void refreshRole(VaultSyncEngine e) {
        for (VaultSyncApi.VaultInfo v : api().vaults()) {
            if (v.id().equals(e.state().data().vaultId)) {
                role = v.role();
                usedBytes = v.usedBytes();
                quotaBytes = v.quotaBytes();
                e.setAdmin(v.admin());
                return;
            }
        }
        throw new VaultSyncApi.ApiException(403, "forbidden", null, null);
    }

    private VaultSyncEngine prepared() throws IOException {
        synchronized (lock) {
            prepare();
            return engine;
        }
    }

    /** 根据当前团队、vault 位置与账户准备（或丢弃）引擎。持 lock 调用。 */
    private void prepare() throws IOException {
        if (!localMode && apiOverride == null) {
            dropEngine("off");
            return;
        }
        VaultService.Selection chosen = vault.teamSelection();
        if (chosen == null) {
            dropEngine("off");
            return;
        }
        String account = accountFingerprint();
        if (account == null) {
            dropEngine("signed_out"); // 本地文件保留
            clearMergeBases(); // 登录过期等不经「断开账户」的退出：明文合并基底同样不留
            return;
        }
        String scope = chosen.scope();
        Path root = chosen.root();
        String key = scope + "|" + root + "|" + account;
        if (engine != null && key.equals(engineKey) && chosen.equals(selection)) return;
        if (!vault.isSelected(chosen.number())) { // 刚又换了：换库的通知会再排一轮
            dropEngine("off");
            return;
        }
        Path dir = syncHome().resolve(VaultSyncEngine.sha256(scope.getBytes()).substring(0, 16));
        VaultSyncState st = VaultSyncState.load(dir, scope, root.toString(), account);
        engine = new VaultSyncEngine(api(), scope, root, st, false, Clock.systemDefaultZone(), () -> vault.isSelected(chosen.number()));
        selection = chosen;
        engineKey = key;
        state = st.data().paused ? "paused" : "idle";
        unavailableUntil = 0;
        offlineRetry.done(true); // another team vault does not wait for the last one
        lastReport = null;
        recentConflicts.clear();
    }

    private static Path syncHome() {
        return com.checkba.brand.BrandConfig.get().dataDir().resolve("vault-sync");
    }

    /**
     * 退出登录 / 换账户：删掉本机所有团队 vault 的合并基底（已同步笔记的明文副本）。
     * vault 文件夹与同步记录保留；下次合并缺基底时按冲突处理（留冲突副本），不丢内容。
     * 不拿同步锁：断开账户不该等一轮网络同步；正在进行的合并读不到基底同样按冲突处理。
     */
    public void clearMergeBases() {
        Path home = syncHome();
        if (!Files.isDirectory(home)) return;
        try (var s = Files.list(home)) {
            s.filter(Files::isDirectory).forEach(VaultSyncState::clearBases);
        } catch (IOException e) {
            log.debug("vault sync: clearing merge bases failed: {}", LogSafe.why(e));
        }
    }

    private void dropEngine(String newState) {
        engine = null;
        engineKey = null;
        selection = null;
        state = newState;
    }

    /** 排队等上一轮的时候知识库换了：这个请求是对着原来那个说的，不能落到现在这个上。 */
    private void requireStillSelected(long asked) {
        if (!vault.isSelected(asked)) throw new VaultSyncApi.ApiException(409, "vault_changed", null, null);
    }

    private VaultSyncEngine requireEngine(long asked) {
        requireStillSelected(asked);
        VaultSyncEngine e;
        try {
            e = prepared();
        } catch (IOException failed) {
            throw new VaultSyncApi.ApiException(500, "error", null, null);
        }
        requireStillSelected(asked); // 准备引擎的时候又换了
        if (e == null) throw new VaultSyncApi.ApiException(409, "sync_unavailable", null, null);
        return e;
    }

    /** 测试用：模拟退出登录。 */
    volatile boolean signedOutForTest;

    private String accountFingerprint() {
        if (apiOverride != null) return signedOutForTest ? null : "test";
        AccountService acc = accounts.getIfAvailable();
        if (acc == null || !acc.isConnected()) return null;
        AccountService.ConnectionSnapshot c = acc.connectionSnapshot();
        return c == null ? null : c.fingerprint();
    }

    private VaultSyncApi api() {
        if (apiOverride != null) return apiOverride;
        return new HttpVaultSyncApi(() -> {
            AccountService acc = accounts.getIfAvailable();
            AccountService.ConnectionSnapshot c = acc == null ? null : acc.connectionSnapshot();
            return c == null ? null : new HttpVaultSyncApi.Connection(c.baseUrl(), c.key());
        });
    }

    private static String vaultIdOf(String key) {
        return key.substring(0, key.indexOf('|'));
    }

    private void publish() {
        try {
            Map<String, Object> s = new LinkedHashMap<>();
            Status st = status();
            s.put("state", st.state());
            s.put("paused", st.paused());
            s.put("lastSyncAt", st.lastSyncAt());
            events.syncStatus(s);
        } catch (RuntimeException ignored) {
            // SSE 推送失败不影响同步
        }
    }

    @PreDestroy
    public void shutdown() {
        scheduler.shutdownNow();
        // 等正在跑的一轮把 state.json 写完再返回，避免退出（和测试清理临时目录）时还在落盘
        try {
            scheduler.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
