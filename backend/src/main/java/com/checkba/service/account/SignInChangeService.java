// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.account;

import com.checkba.model.entity.AccountBinding;
import com.checkba.model.entity.DeviceToken;
import com.checkba.model.entity.DroppedAccountBinding;
import com.checkba.model.entity.MobileCalendarPushDevice;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.repository.MobileCalendarDeliveryRepository;
import com.checkba.repository.MobileCalendarPushDeviceRepository;
import com.checkba.repository.PlatformAiKeyRepository;
import com.checkba.repository.UserSessionRepository;
import com.checkba.service.DeviceTokenService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.mobile.MobileBillingClient;
import com.checkba.service.mobile.MobileBillingClient.AccountKeyRef;
import com.checkba.service.mobile.MobileBillingClient.SignInChange;
import com.checkba.service.mobile.MobileBillingClient.SignInChanges;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 让本服务器的登录状态跟上官网账户（dev-board#2322）：官网改密码 → 该账户此前的全部手机 / Word 登录作废；
 * 官网账户页移除一台设备 → 那一次登录作废；官网注销账户 → 按应用内注销同一套删除本机账号（dev-board#2701）。
 *
 * <p>拉模式：按 id 顺序读官网的变更清单，成功处理一条才推进 {@link #CURSOR}。官网连不上、
 * 本机停机或处理失败都只是晚一点，下一轮从原处接着来；同一条重复处理无副作用。
 * 只在开了账户桥接的服务器（cloud / case）上运行。
 */
@Service
@Slf4j
@ConditionalOnProperty(name = "security.awdk-login-enabled", havingValue = "true")
public class SignInChangeService {

    static final String CURSOR = "account.sign-in-changes.cursor";
    /**
     * 已补过清单的账户关联行 id 上限。本机老用户（手机号 / 邮箱注册）后来才关联官网账户时，
     * 清单里早于关联的那些变更当时找不到人、被跳过了，要为这些账户从头补一遍；每条关联只补一次。
     */
    static final String LINKED = "account.sign-in-changes.linked-id";
    /** 官网已注销账户清单读到的时间；每次从它往前一天读起。 */
    static final String CLOSED_UP_TO = "account.closed-accounts.up-to";
    static final Duration CLOSED_OVERLAP = Duration.ofDays(1);
    /** 有值 = 跨境同意留痕上线之前就在官网注销的账户，已经从清单里补过收尾。 */
    static final String CONSENTS_CLOSED = "account.sign-in-changes.consents-closed";
    /**
     * 没有 Key 指纹的旧令牌只能按时间配对：登录流程里换 Key 与签发令牌前后相差数秒，
     * 窗口盖住两次官网请求的超时与两台机器的时钟差。
     */
    static final Duration ISSUE_SKEW = Duration.ofSeconds(5);
    static final Duration ISSUE_WINDOW = Duration.ofMinutes(1);

    private final MobileBillingClient website;
    private final SystemSettingService settings;
    private final AwdkLoginService login;
    private final AccountBindingRepository bindings;
    private final DeviceTokenService deviceTokens;
    private final UserSessionRepository sessions;
    private final PlatformAiKeyRepository aiKeys;
    private final MobileCalendarPushDeviceRepository pushDevices;
    private final MobileCalendarDeliveryRepository deliveries;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ai.CrossBorderConsentRecordService consentRecords;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.repository.AddinGitRepoLinkRepository gitRepoLinks;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.repository.DroppedAccountBindingRepository droppedBindings;
    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager entityManager;
    /** 注销登记（dev-board#2715）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AccountClosureRegister closures;
    /** 数据库之外的注销名单（dev-board#2715）：注销提交后马上写。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AccountClosureLedger ledger;
    /** 默认关：第一次会把官网历史上注销过的账户全过一遍，先用 {@link #countClosedAccounts} 数清楚再开。留空（null）也是关。 */
    @org.springframework.beans.factory.annotation.Value("${account.closed-list-enabled:}")
    private Boolean closedListOn;
    /** 认证时按需核对官网撤销清单的新鲜度窗口（毫秒）：窗口内复用最近一次同步结果；设为 <0 等价于关闭认证侧按需同步。 */
    static final long DEFAULT_RESOLVE_SYNC_INTERVAL_MS = 1_000L;
    /** 官网暂时不可达时的认证侧退避窗口（毫秒）：不阻塞或误伤正常在线登录，过窗或定时轮询自动恢复。 */
    static final long DEFAULT_RESOLVE_FAILURE_BACKOFF_MS = 5_000L;
    /** 认证热路径单次同步锁等待与出站超时上限（毫秒）：远小于 Hikari 30s 连接超时，杜绝长阻塞与连接池耗尽。 */
    static final long DEFAULT_RESOLVE_SYNC_TIMEOUT_MS = 1_500L;
    /** 内部记账口未配置（DISABLED）时的退避窗口（毫秒）。 */
    static final long DISABLED_BACKOFF_MS = 60_000L;
    /** 显式关闭开关：false 时认证热路径绝不在请求线程发起官网出站，仅保留后台 15s poll() 与本地 revoked_at 阻断。 */
    @org.springframework.beans.factory.annotation.Value("${account.sign-in-changes.resolve-sync-enabled:true}")
    private boolean resolveSyncEnabled = true;
    @org.springframework.beans.factory.annotation.Value("${account.sign-in-changes.resolve-sync-interval-ms:1000}")
    private long resolveSyncIntervalMs = DEFAULT_RESOLVE_SYNC_INTERVAL_MS;
    @org.springframework.beans.factory.annotation.Value("${account.sign-in-changes.resolve-failure-backoff-ms:5000}")
    private long resolveFailureBackoffMs = DEFAULT_RESOLVE_FAILURE_BACKOFF_MS;
    @org.springframework.beans.factory.annotation.Value("${account.sign-in-changes.resolve-sync-timeout-ms:1500}")
    private long resolveSyncTimeoutMs = DEFAULT_RESOLVE_SYNC_TIMEOUT_MS;
    private final AccountDeletionService accounts;
    private final TransactionTemplate transaction;
    private final java.util.concurrent.locks.ReentrantLock syncLock = new java.util.concurrent.locks.ReentrantLock();
    private final java.util.concurrent.atomic.AtomicLong appliedGeneration = new java.util.concurrent.atomic.AtomicLong(0);
    private volatile long lastSyncedAtMs = Long.MIN_VALUE;
    private volatile long backoffUntilMs = Long.MIN_VALUE;
    private volatile java.time.Clock clock = java.time.Clock.systemUTC();
    private volatile boolean failing;
    private boolean closedFailing;

    public SignInChangeService(MobileBillingClient website, SystemSettingService settings, AwdkLoginService login,
                               AccountBindingRepository bindings, DeviceTokenService deviceTokens,
                               UserSessionRepository sessions, PlatformAiKeyRepository aiKeys,
                               MobileCalendarPushDeviceRepository pushDevices, MobileCalendarDeliveryRepository deliveries,
                               AccountDeletionService accounts, PlatformTransactionManager transactions) {
        this.website = website;
        this.settings = settings;
        this.login = login;
        this.bindings = bindings;
        this.deviceTokens = deviceTokens;
        this.sessions = sessions;
        this.aiKeys = aiKeys;
        this.pushDevices = pushDevices;
        this.deliveries = deliveries;
        this.accounts = accounts;
        this.transaction = new TransactionTemplate(transactions);
        this.deviceTokens.registerRevocationSync(new DeviceTokenService.RevocationSync() {
            @Override
            public long appliedGeneration() {
                return appliedGeneration.get();
            }

            @Override
            public void syncIfStale() {
                SignInChangeService.this.syncIfStale();
            }
        });
    }

    void setClock(java.time.Clock clock) {
        this.clock = Objects.requireNonNull(clock);
    }

    void setResolveSyncEnabled(boolean enabled) {
        this.resolveSyncEnabled = enabled;
    }

    void setResolveSyncIntervalMs(long ms) {
        this.resolveSyncIntervalMs = ms;
    }

    void setResolveFailureBackoffMs(long ms) {
        this.resolveFailureBackoffMs = ms;
    }

    void setResolveSyncTimeoutMs(long ms) {
        this.resolveSyncTimeoutMs = ms;
    }

    @Scheduled(fixedDelay = 15_000, initialDelay = 5_000)
    public void poll() {
        syncLock.lock();
        try {
            syncOnceLocked(null);
        } finally {
            syncLock.unlock();
        }
    }

    /**
     * 供 {@link DeviceTokenService#resolve} 在触碰 JPA 之前调用：在新鲜度窗口外按需拉取官网撤销清单，
     * 并发请求经 {@link #syncLock} 合并为单次短超时出站；受 {@link #resolveSyncEnabled} 与
     * {@link #resolveSyncIntervalMs}（{@code < 0} 为关）控制，支持无发版分钟级降级。
     */
    void syncIfStale() {
        if (!resolveSyncEnabled || resolveSyncIntervalMs < 0L) return;
        long now = clock.millis();
        if (isFreshOrBackingOff(now)) return;
        long timeoutMs = Math.max(100L, resolveSyncTimeoutMs);
        boolean locked;
        try {
            locked = syncLock.tryLock(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        if (!locked) return;
        try {
            now = clock.millis();
            if (isFreshOrBackingOff(now)) return;
            syncOnceLocked(Duration.ofMillis(timeoutMs));
        } finally {
            syncLock.unlock();
        }
    }

    private boolean isFreshOrBackingOff(long now) {
        long backoff = backoffUntilMs;
        if (backoff != Long.MIN_VALUE && now < backoff) return true;
        long synced = lastSyncedAtMs;
        long interval = resolveSyncIntervalMs;
        return synced != Long.MIN_VALUE && interval > 0L && (now - synced) < interval;
    }

    private void syncOnceLocked(Duration httpTimeout) {
        long syncStartedAtMs = clock.millis();
        try {
            catchUpWithTimeout(httpTimeout);
            lastSyncedAtMs = syncStartedAtMs;
            backoffUntilMs = Long.MIN_VALUE;
            if (failing) log.info("官网登录变更同步已恢复");
            failing = false;
        } catch (RuntimeException e) {
            long backoff = (e instanceof MobileBillingClient.MobileBillingException mbe
                    && mbe.getKind() == com.checkba.service.mobile.MobileBillingKind.DISABLED)
                    ? DISABLED_BACKOFF_MS
                    : Math.max(0L, resolveFailureBackoffMs);
            backoffUntilMs = clock.millis() + backoff;
            // 持续失败只在进入失败状态时记一次，免得每 15 秒一行
            // 只记异常类名：消息里可能带官网回包或标识（复审第 4 轮 F5）
            if (!failing) log.warn("官网登录变更同步失败，将持续重试: {}", e.getClass().getSimpleName());
            failing = true;
        }
    }

    /**
     * 核对官网已注销账户的清单（dev-board#2970）：变更清单漏掉的注销，在这里走同一条删除流程。
     * 已经删过的账户再过一遍什么都不做。一页全部处理完才推进 {@link #CLOSED_UP_TO}。
     */
    @Scheduled(fixedDelay = 3_600_000, initialDelay = 60_000)
    public void pollClosedAccounts() {
        if (!Boolean.TRUE.equals(closedListOn)) return;
        try {
            String read = settings.get(CLOSED_UP_TO, null);
            readClosedList(read == null ? null : Instant.parse(read).minus(CLOSED_OVERLAP), page -> {
                try {
                    for (var closed : page) {
                        var change = new SignInChange(0, closed.accountId(), true, closed.closedAt(), List.of(), true);
                        login.exclusively(() -> transaction.executeWithoutResult(status -> closeAccount(change)));
                    }
                } finally {
                    if (ledger != null) ledger.write();
                }
                settings.set(CLOSED_UP_TO, page.get(page.size() - 1).closedAt().toString());
            });
            if (closedFailing) log.info("官网已注销账户核对已恢复");
            closedFailing = false;
        } catch (RuntimeException e) {
            if (!closedFailing) log.warn("官网已注销账户核对失败，将持续重试: {}", e.getClass().getSimpleName());
            closedFailing = true;
        }
    }

    private void readClosedList(Instant since, java.util.function.Consumer<List<MobileBillingClient.ClosedAccount>> page) {
        String after = null;
        MobileBillingClient.ClosedAccounts read;
        do {
            read = website.closedAccounts(since, after);
            if (read.accounts().isEmpty()) return;
            var last = read.accounts().get(read.accounts().size() - 1);
            // 没有往后走就会读个没完
            if (after != null && (last.closedAt().isBefore(since) || last.closedAt().equals(since) && last.accountId().compareTo(after) <= 0))
                throw new MobileBillingClient.MobileBillingException(com.checkba.service.mobile.MobileBillingKind.UNAVAILABLE, "closed-accounts list did not move forward");
            page.accept(read.accounts());
            since = last.closedAt();
            after = last.accountId();
        } while (read.more());
    }

    /**
     * @param listed 官网清单上的账户数
     * @param accounts 本机会被注销的账号数
     * @param linksOnly 只解除旧关联、账号留下的人数（他还在用别的官网账户）
     * @param projects 会被注销的账号名下的项目数，含下面两项
     * @param firmProjects 其中属于律所的
     * @param hiddenWorkspaces 其中系统自建的个人工作区（临时文件、草稿、助理）
     */
    public record ClosedListCount(int listed, int accounts, int linksOnly, long projects, long firmProjects, long hiddenWorkspaces) {}

    /**
     * 只数不动（dev-board#2970）：从头读一遍官网清单，按 {@link #closeAccount} 的判断数会影响多少，不写任何东西，也不动进度。
     * 与开关无关。中途读不到就抛出，不给半份数字。
     */
    public ClosedListCount countClosedAccounts() {
        Set<String> listed = new java.util.HashSet<>();
        readClosedList(null, page -> page.forEach(closed -> listed.add(closed.accountId())));
        return transaction.execute(status -> {
            Set<Long> deleted = new java.util.HashSet<>(), kept = new java.util.HashSet<>();
            for (String account : listed) {
                Long userId = ownerNow(account, false);
                if (userId == null) continue;
                List<AccountBinding> own = bindings.findByUserIdIn(List.of(userId));
                // 账号已不在、只剩留底：没有可删的人
                if (own.isEmpty() && entityManager.find(com.checkba.model.entity.User.class, userId) == null) continue;
                // 名下几条关联全在清单上才会删到人，还有一条不在就只解除关联
                (own.stream().allMatch(b -> listed.contains(b.getExternalAccountId())) ? deleted : kept).add(userId);
            }
            long projects = 0, firm = 0, hidden = 0;
            for (Long userId : deleted) {
                for (var project : entityManager.createQuery("select p from Project p where p.userId = :user", com.checkba.model.entity.Project.class)
                        .setParameter("user", userId).getResultList()) {
                    projects++;
                    if (project.isHiddenWorkspace()) hidden++;
                    else if (project.getFirmId() != null) firm++;
                }
                entityManager.clear();
            }
            return new ClosedListCount(listed.size(), deleted.size(), kept.size(), projects, firm, hidden);
        });
    }

    void catchUp() {
        catchUpWithTimeout(null);
    }

    private void catchUpWithTimeout(Duration httpTimeout) {
        closeConsentsOfEarlierDeletions(httpTimeout);
        replayForNewLinks(httpTimeout);
        long cursor = Long.parseLong(settings.get(CURSOR, "0"));
        SignInChanges page;
        do {
            page = fetchSignInChanges(cursor, httpTimeout);
            if (page.last() < cursor) {
                // 官网库被恢复到更早的备份，id 会重用：从头再过一遍
                log.warn("官网登录变更清单回退（{} < {}），从头重读", page.last(), cursor);
                cursor = 0;
                settings.set(CURSOR, "0");
                continue;
            }
            if (page.changes().isEmpty()) return;
            for (SignInChange change : page.changes()) {
                login.exclusively(() -> transaction.executeWithoutResult(status -> {
                    apply(change);
                    settings.set(CURSOR, String.valueOf(change.id()));
                }));
                // 每条变更事务提交后立即递增代次，确保后续条或下一页抛异常时，
                // 并发线程仍能感知前序已提交撤销并重查库，不放行已撤销令牌。
                appliedGeneration.incrementAndGet();
                if (change.deleted() && ledger != null) ledger.write();
                cursor = change.id();
            }
        } while (cursor < page.last());
    }

    private SignInChanges fetchSignInChanges(long after, Duration httpTimeout) {
        if (httpTimeout != null) {
            SignInChanges res = website.signInChanges(after, httpTimeout);
            if (res != null) return res;
        }
        return website.signInChanges(after);
    }

    /**
     * 只跑一次：留痕上线前处理过的注销通知不会再来，而那些人的回答之后会被每日任务补记，
     * 不在这里收尾就没有注销时间、永远不删。三年从真正注销那天算。
     */
    private void closeConsentsOfEarlierDeletions(Duration httpTimeout) {
        if (consentRecords == null || settings.get(CONSENTS_CLOSED, null) != null) return;
        long upTo = Long.parseLong(settings.get(CURSOR, "0"));
        long at = 0;
        while (at < upTo) {
            List<SignInChange> changes = fetchSignInChanges(at, httpTimeout).changes();
            if (changes.isEmpty()) break;
            for (SignInChange change : changes) {
                at = change.id();
                if (at > upTo || !change.deleted()) continue;
                login.exclusively(() -> transaction.executeWithoutResult(status -> bindings.findByExternalAccountId(change.accountId())
                        .ifPresent(binding -> close(binding, change))));
            }
        }
        settings.set(CONSENTS_CLOSED, "1");
    }

    private void replayForNewLinks(Duration httpTimeout) {
        String seen = settings.get(LINKED, null);
        if (seen == null) {
            // 第一次运行：游标从 0 开始，已有的关联都会走一遍正常流程
            settings.set(LINKED, String.valueOf(bindings.findAll().stream().mapToLong(AccountBinding::getId).max().orElse(0)));
            return;
        }
        List<AccountBinding> linked = bindings.findByIdGreaterThan(Long.parseLong(seen));
        if (linked.isEmpty()) return;
        Set<String> accounts = linked.stream().map(AccountBinding::getExternalAccountId).collect(Collectors.toSet());
        long upTo = Long.parseLong(settings.get(CURSOR, "0"));
        long at = 0;
        while (at < upTo) {
            List<SignInChange> changes = fetchSignInChanges(at, httpTimeout).changes();
            if (changes.isEmpty()) break;
            for (SignInChange change : changes) {
                if (change.id() > upTo) break;
                if (accounts.contains(change.accountId())) {
                    login.exclusively(() -> transaction.executeWithoutResult(status -> apply(change)));
                    appliedGeneration.incrementAndGet();
                    if (change.deleted() && ledger != null) ledger.write();
                }
                at = change.id();
            }
            if (changes.get(changes.size() - 1).id() > upTo) break;
        }
        settings.set(LINKED, String.valueOf(linked.stream().mapToLong(AccountBinding::getId).max().orElseThrow()));
    }

    private void close(AccountBinding binding, SignInChange change) {
        // 与还在路上的请求排队：它们存东西前也锁这一行，再看 closedAt
        if (entityManager != null)
            entityManager.find(com.checkba.model.entity.User.class, binding.getUserId(), jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        binding.setClosedAt(change.at());
        bindings.save(binding);
        // 跨境同意的留痕从官网注销起算三年；这里的数据没有随之删除，不收尾就会一直留着
        if (consentRecords != null) consentRecords.close(binding.getUserId(), change.at());
    }

    private void apply(SignInChange change) {
        if (change.deleted()) {
            closeAccount(change);
            return;
        }
        bindings.findByExternalAccountId(change.accountId()).ifPresent(binding -> {
            Long userId = binding.getUserId();
            Set<String> hashes = change.keys().stream().map(AccountKeyRef::hash).collect(Collectors.toSet());
            int ended;
            if (change.all()) {
                LocalDateTime at = local(change.at());
                // 带 Key 指纹的登录只看清单（官网列出那一刻已失效的全部 Key），不比两台机器的时钟；
                // 指纹上线前的旧令牌、会话与 AI 密钥行只能按时间。
                ended = deviceTokens.revokeWhere(userId, t -> t.getAccountKeyHash() != null
                        ? hashes.contains(t.getAccountKeyHash())
                        : !t.getCreatedAt().isAfter(at));
                sessions.deleteByUserIdAndCreatedAtLessThanEqual(userId, at);
                aiKeys.deleteByUserIdAndFetchedAtLessThanEqual(userId, at);
                List<MobileCalendarPushDevice> phones = pushDevices.findByUserId(userId).stream()
                        .filter(d -> !d.getRegisteredAt().isAfter(change.at())).toList();
                phones.forEach(d -> deliveries.deleteByInstallationId(d.getInstallationId()));
                pushDevices.deleteAll(phones);
            } else {
                ended = deviceTokens.revokeWhere(userId, t -> t.getAccountKeyHash() != null
                        ? hashes.contains(t.getAccountKeyHash())
                        : change.keys().stream().anyMatch(k -> issuedWith(t, k)));
            }
            log.info("已按官网登录变更作废登录 userId={} 全账户={} 账户已注销={} 令牌 {} 条", userId, change.all(), change.deleted(), ended);
        });
    }

    /** 官网账户已注销：登录不论签发早晚全部作废，然后按应用内注销同一套删除（dev-board#2701）。返回作废的令牌数。 */
    private int deleteClosedAccount(Long userId) {
        int ended = deviceTokens.revokeWhere(userId, t -> true);
        sessions.deleteByUserId(userId);
        List<MobileCalendarPushDevice> phones = pushDevices.findByUserId(userId);
        phones.forEach(d -> deliveries.deleteByInstallationId(d.getInstallationId()));
        pushDevices.deleteAll(phones);
        // 插件关联的 Git 仓库，行里有这个人的访问令牌
        if (gitRepoLinks != null) gitRepoLinks.deleteByUserId(userId);
        // 账号行、账户绑定、手机端目录镜像与设备心跳等
        accounts.deleteClosedOnWebsite(userId);
        return ended;
    }

    /**
     * 官网账户已注销（dev-board#2701）。先从绑定、再从自愈留下的底找出本机账号，锁住账号行之后按<b>库里当前值</b>
     * 重新读这个官网账户归谁（标量查询并锁住绑定行与留底行，复审第 4 轮 F3：已托管的实体看不见别人刚提交的改绑；
     * 账号行已不在时锁它排不住任何人，绑定行才是两边都要改的那一行），再决定删不删。
     * <ul>
     *   <li>绑定还在：作废全部登录，删账号；</li>
     *   <li>绑定还在、这个人另有一条绑定（存量重复数据）：不删人，只清这条绑定与留底，作废这个官网账户签出的登录（F2）；</li>
     *   <li>账号已不在：凭这个 id 签出去的登录照样作废；只剩留底的只清留底，绑定还在的作废后连同孤儿绑定一起清掉；</li>
     *   <li>只剩留底、这个人已关联别的官网账户：他换了账户继续在用，只丢留底，什么都不删；</li>
     *   <li>只剩留底、没有别的绑定：凭留底删干净。</li>
     * </ul>
     * 锁里读到的归属与锁外不是同一个人时抛出，整条通知回滚、游标不动，下一轮重来。不按手机号或邮箱找人。
     */
    private void closeAccount(SignInChange change) {
        String account = change.accountId();
        Long userId = ownerNow(account, false);
        if (userId == null) {
            // 应用内注销已经删完：官网这条通知与那一行登记是同一件事
            if (closures != null) closures.claim(change);
            return;
        }
        boolean alive = entityManager == null || AccountBindingOwnership.lock(entityManager, userId);
        // 先账号行、后绑定行、再留底行：与登录、自愈、改绑同一顺序
        Long bound = ownerNow(account, true);
        Long copied = entityManager == null ? copyOf(account).map(DroppedAccountBinding::getUserId).orElse(null)
                : AccountBindingOwnership.copyOwner(entityManager, account).orElse(null);
        Long owner = bound != null ? bound : copied;
        if (owner == null) {
            if (closures != null) closures.claim(change);
            return;
        }
        if (!owner.equals(userId)) {
            throw new IllegalStateException("account owner changed while waiting for the lock; retry next round");
        }
        Optional<AccountBinding> binding = bound == null ? Optional.empty() : fresh(bindings.findByExternalAccountId(account));
        // 留底按官网账户唯一：绑定还在时它可能是指向别人的旧底，官网账户已注销，一并清掉（与第 3 轮一致）
        Optional<DroppedAccountBinding> copy = copyOf(account);
        if (!alive && binding.isEmpty()) {
            copy.ifPresent(c -> droppedBindings.delete(c));
            if (closures != null) closures.claim(change);
            log.info("官网注销的账户在本机的账号已不在，只清掉遗留的留底 userId={}", userId);
            return;
        }
        if (binding.isPresent() && alive && bindings.hasOtherBinding(userId, account)) {
            // 存量数据里一个人挂着两条绑定：他还在用另一个官网账户，不能删人；也不调单结果的查询，免得整条队列卡死
            Set<String> hashes = change.keys().stream().map(AccountKeyRef::hash).collect(Collectors.toSet());
            int ended = deviceTokens.revokeWhere(userId, t -> t.getAccountKeyHash() != null && hashes.contains(t.getAccountKeyHash()));
            bindings.delete(binding.get());
            copy.ifPresent(c -> droppedBindings.delete(c));
            log.warn("官网注销的账户所属的本机账号另有绑定，只解除这一条、不删账号 userId={} 令牌 {} 条", userId, ended);
            return;
        }
        if (binding.isPresent()) {
            close(binding.get(), change);
        } else {
            if (bindings.existsByUserId(userId)) {
                droppedBindings.delete(copy.get());
                log.info("官网注销的是这个人此前的账户，他已关联新账户，本机不删 userId={}", userId);
                return;
            }
            if (consentRecords != null) consentRecords.close(userId, change.at());
        }
        if (closures != null) {
            if (alive) closures.register(userId, account, change);
            else closures.claim(change);
        }
        int ended = deleteClosedAccount(userId);
        if (!alive) {
            // 账号行早已不在：凭这个 id 签出去的登录照样作废（上面已做），再把指向它的孤儿绑定清掉
            binding.ifPresent(bindings::delete);
        }
        copy.filter(c -> entityManager == null || entityManager.contains(c)).ifPresent(c -> droppedBindings.delete(c));
        log.info("已按官网登录变更作废登录 userId={} 全账户={} 账户已注销=true 令牌 {} 条（凭留底={}）",
                userId, change.all(), ended, binding.isEmpty());
    }

    /** 这个官网账户此刻归谁：先看绑定、再看留底；{@code lock} 时锁住读到的行。 */
    private Long ownerNow(String account, boolean lock) {
        if (entityManager == null) {
            return bindings.findByExternalAccountId(account).map(AccountBinding::getUserId)
                    .orElseGet(() -> copyOf(account).map(DroppedAccountBinding::getUserId).orElse(null));
        }
        return lock ? AccountBindingOwnership.currentOwner(entityManager, account).orElse(null)
                : AccountBindingOwnership.peekOwner(entityManager, account).orElse(null);
    }

    /** 已托管的实体按库里当前值刷新，免得把旧字段写回去。 */
    private <T> Optional<T> fresh(Optional<T> entity) {
        if (entityManager != null) entity.filter(entityManager::contains).ifPresent(entityManager::refresh);
        return entity;
    }

    private Optional<DroppedAccountBinding> copyOf(String account) {
        return droppedBindings == null ? Optional.empty() : droppedBindings.findByExternalAccountId(account);
    }

    private static boolean issuedWith(DeviceToken token, AccountKeyRef key) {
        return token.getCreatedAt() != null
                && !token.getCreatedAt().isBefore(local(key.createdAt().minus(ISSUE_SKEW)))
                && !token.getCreatedAt().isAfter(local(key.createdAt().plus(ISSUE_WINDOW)));
    }

    /** 本表的 LocalDateTime 一律是本机时区（LocalDateTime.now()）。 */
    private static LocalDateTime local(Instant instant) {
        return LocalDateTime.ofInstant(Objects.requireNonNull(instant), ZoneId.systemDefault());
    }
}
