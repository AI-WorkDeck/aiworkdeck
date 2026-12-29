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

    private final Object lock = new Object();
    // 状态字段 volatile：status() 不拿 lock，同步进行中（网络 IO）界面照样能读到状态
    private volatile VaultSyncEngine engine;
    private volatile String engineKey;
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
        synchronized (lock) {
            prepare();
            if (engine != null) {
                engine.state().data().paused = paused;
                engine.state().save();
            }
        }
        publish();
        if (!paused) requestSync(0);
        return status();
    }

    public VaultSyncApi.HistoryPage history(String path, Long before, int limit) {
        synchronized (lock) {
            VaultSyncEngine e = requireEngine();
            return e.history(path, before, Math.max(1, Math.min(limit, 200)));
        }
    }

    public Status revert(String path, long revisionId) throws IOException {
        synchronized (lock) {
            VaultSyncEngine e = requireEngine();
            record(e.revert(path, revisionId));
        }
        publish();
        return status();
    }

    public List<VaultSyncApi.Lock> lockFolder(String folder, boolean lockIt) {
        synchronized (lock) {
            requireEngine();
            VaultSyncApi api = api();
            String id = vaultIdOf(engineKey);
            List<VaultSyncApi.Lock> out = lockIt ? api.lock(id, folder) : api.unlock(id, folder);
            return out;
        }
    }

    /** 团队记忆落在本地的哪个 vault（已完成首次同步才算），供记忆工具使用；没有返回 null。 */
    public LocalVault localVault() {
        VaultSyncEngine e = engine;
        String key = engineKey;
        if (e == null) {
            // 还没准备过引擎（此时也不可能有同步在跑，拿锁不会久等）
            synchronized (lock) {
                try {
                    prepare();
                } catch (IOException ex) {
                    return null;
                }
                e = engine;
                key = engineKey;
            }
        }
        if (e == null || key == null || !e.state().data().initialized) return null;
        return new LocalVault(vaultIdOf(key), Path.of(e.state().data().root));
    }

    public record LocalVault(String vaultId, Path root) {}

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

    void runOnce(boolean manual) {
        synchronized (lock) {
            String before = state;
            boolean quiet = false;
            try {
                prepare();
                if (engine == null) return;
                if (engine.state().data().paused && !manual) return;
                // 站点还没有同步接口：退避期内的定时/改动触发什么也不做，不刷状态、不写日志
                if ("unavailable".equals(state) && !manual && System.currentTimeMillis() < unavailableUntil) {
                    quiet = true;
                    return;
                }
                if (!"unavailable".equals(state)) state = "syncing";
            } catch (IOException e) {
                state = "error";
                return;
            } finally {
                if (!quiet) publish();
            }
            try {
                try {
                    refreshRole();
                } catch (VaultSyncApi.ApiException e) {
                    if (e.status() != 404 && e.status() != 405 && e.status() != 501) throw e;
                    // 账户站点未部署 vault 同步（旧版官网）：本机知识库照常可用，界面显示「仅存于本机」
                    state = "unavailable";
                    unavailableUntil = System.currentTimeMillis() + UNAVAILABLE_RETRY_MILLIS;
                    if (!"unavailable".equals(before)) log.info("vault sync not available on the account server (HTTP {}); retrying in 30 min", e.status());
                    return;
                }
                unavailableUntil = 0;
                record(engine.sync());
            } catch (VaultSyncApi.OfflineException e) {
                state = "offline";
            } catch (VaultSyncApi.ApiException e) {
                state = e.status() == 401 || e.status() == 403 ? (e.status() == 401 ? "signed_out" : "no_access") : "error";
                if (!state.equals(before)) log.info("vault sync stopped: {} {}", e.status(), LogSafe.token(e.code()));
            } catch (IOException | RuntimeException e) {
                state = "error";
                if (!"error".equals(before)) log.warn("vault sync failed", LogSafe.trace(e));
                else log.debug("vault sync failed again: {}", LogSafe.why(e));
            } finally {
                publish();
            }
        }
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

    private void refreshRole() {
        for (VaultSyncApi.VaultInfo v : api().vaults()) {
            if (v.id().equals(vaultIdOf(engineKey))) {
                role = v.role();
                usedBytes = v.usedBytes();
                quotaBytes = v.quotaBytes();
                engine.setAdmin(v.admin());
                return;
            }
        }
        throw new VaultSyncApi.ApiException(403, "forbidden", null, null);
    }

    /** 根据当前团队、vault 位置与账户准备（或丢弃）引擎。 */
    private void prepare() throws IOException {
        if (!localMode && apiOverride == null) {
            dropEngine("off");
            return;
        }
        String scope = vault.scope();
        if (scope == null || !scope.startsWith("team:")) {
            dropEngine("off");
            return;
        }
        String account = accountFingerprint();
        if (account == null) {
            dropEngine("signed_out"); // 本地文件保留
            clearMergeBases(); // 登录过期等不经「断开账户」的退出：明文合并基底同样不留
            return;
        }
        Path root = vault.root();
        String key = scope + "|" + root + "|" + account;
        if (key.equals(engineKey) && engine != null) return;
        Path dir = syncHome().resolve(VaultSyncEngine.sha256(scope.getBytes()).substring(0, 16));
        VaultSyncState st = VaultSyncState.load(dir, scope, root.toString(), account);
        engine = new VaultSyncEngine(api(), scope, root, st, false, Clock.systemDefaultZone());
        engineKey = key;
        state = st.data().paused ? "paused" : "idle";
        unavailableUntil = 0;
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
        state = newState;
    }

    private VaultSyncEngine requireEngine() {
        try {
            prepare();
        } catch (IOException e) {
            throw new VaultSyncApi.ApiException(500, "error", null, null);
        }
        if (engine == null) throw new VaultSyncApi.ApiException(409, "sync_unavailable", null, null);
        return engine;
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
