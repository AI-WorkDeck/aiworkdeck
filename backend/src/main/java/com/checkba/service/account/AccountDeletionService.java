// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.account;

import com.checkba.model.entity.AccountBinding;
import com.checkba.model.entity.MobileMediaInbox;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.repository.DeviceTokenRepository;
import com.checkba.repository.CompletionEntryRepository;
import com.checkba.repository.MobileDeviceStateRepository;
import com.checkba.repository.MobileMediaInboxRepository;
import com.checkba.repository.MobileProjectDirRepository;
import com.checkba.repository.MobileTransferRequestRepository;
import com.checkba.repository.UserRepository;
import com.checkba.repository.UserSessionRepository;
import com.checkba.service.LangText;
import com.checkba.service.mobile.MobileBillingClient;
import com.checkba.service.mobile.MobileBillingFailureException;
import com.checkba.service.mobile.MobileBillingKind;
import com.checkba.service.mobile.MobileRelayBlobStore;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 注销账号：把这个用户在云端的东西一次删干净。
 *
 * <p><b>为什么必须有。</b>App Store 审核指南 5.1.1(v)：支持注册的 App 必须**在 App 内**
 * 提供删除账号。手机端验证码登录即建号，所以这条对我们是硬要求
 * （2026-09-02 两端因 Guideline 2.1 被退回时点名了这一条）。
 *
 * <p><b>删的范围</b>——手机端用户在云端占的全部：
 * <ul>
 *   <li><b>官网侧的统一账户</b>（有 {@code account_binding} 时先传导，见下）</li>
 *   <li>中转区影像：先删 blob 再删行。blob 删不掉只 warn 不中断，剩下的由对象存储
 *       生命周期兜底——为了一个删不掉的文件把整个注销卡住，对用户是更坏的结果。</li>
 *   <li>项目目录镜像、设备心跳、传输请求</li>
 *   <li>工作记录与工具调用记录（{@code user_activity_log}）；其中内容安全审计行不提前删</li>
 *   <li>平台 AI 密钥、云端连接及其项目绑定（应用内注销先去对方服务器作废连接的设备令牌，dev-board#2701）</li>
 *   <li>会话（删完当场失效）、账号绑定、设备令牌</li>
 *   <li>最后删 app_users 行本身</li>
 * </ul>
 *
 * <p><b>注销要传导到官网</b>（dev-board#434）：充值路径会用已验证手机号在官网
 * {@code resolve(create=true)} 建出一行含明文手机号的真账户。只删 Java 侧本地表的话，
 * <b>App 自己建的账号 App 内没有任何路径能删掉</b>，直接撞 App Store 5.1.1(v)
 * 与个人信息保护法的删除权。所以有 {@code account_binding} 时先调官网内部口
 * {@code delete-account}，<b>再</b>删本地：
 * <ul>
 *   <li>官网删成功、或官网本来就查无此账户 → 继续删本地。</li>
 *   <li>官网明确拒绝（余额可退等）→ 抛可读业务错误，<b>本地一行都不删</b>，
 *       把官网给的原因原样告诉用户。</li>
 *   <li>官网不可达 / 5xx / 本机没配 {@code mobile.billing.*} → 同样中止，
 *       让用户稍后再试。<b>宁可让注销失败一次，也不能留下官网侧的孤儿账户</b>——
 *       本地删掉之后就再没有任何东西记得那个 accountId 了。</li>
 * </ul>
 * 没有 {@code account_binding} 的用户（从没碰过充值/余额，也包括整个服务器没配统一账户的
 * 部署）不受影响：一次上游请求都不发，照常删。
 *
 * <p><b>不碰手机本地的影像。</b>这是取证工具，现场不可复现；把用户手机上的原图一并
 * 销毁不是「清理」而是毁证。注销只清云端，本地留在设备上，由用户自己决定删不删
 * （客户端的确认弹窗会写明这一点）。
 *
 * <p>本机这一段在一个事务里；blob 删除是外部副作用，放在事务内先做——失败只 warn，
 * 不会因为它回滚数据库。服务器上每次注销都先登记（{@link AccountClosureRegister}），名下项目从那一刻起不再接受改动。
 */
@Service
public class AccountDeletionService {

    private static final Logger log = LoggerFactory.getLogger(AccountDeletionService.class);

    private final UserRepository userRepository;
    private final UserSessionRepository sessionRepository;
    private final MobileMediaInboxRepository inboxRepository;
    private final MobileProjectDirRepository dirRepository;
    private final MobileDeviceStateRepository deviceStateRepository;
    private final MobileTransferRequestRepository transferRepository;
    private final AccountBindingRepository bindingRepository;
    private final DeviceTokenRepository deviceTokenRepository;
    private final CompletionEntryRepository completionEntryRepository;
    private final EntityManager entityManager;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.repository.MobileFileBackupRepository mobileBackups;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.service.mobile.MobileVersionObjectService versionObjects;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.mobile.CloudBackupDeletions backupDeletions;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.repository.ChatSuggestionRepository chatSuggestions;
    /** dev-board#3049: which conversation a marked file came from. */
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.service.aigc.AigcLabelLedger aigcLabelLedger;

    void setAigcLabelLedgerForTest(com.checkba.service.aigc.AigcLabelLedger ledger) {
        this.aigcLabelLedger = ledger;
    }
    /** dev-board#2604: the AI-edit ledger's records of this account. */
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.service.ai.EditLedgerFiles editLedgerFiles;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.repository.MobileAssistantConsentRepository assistantConsents;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.repository.UserCrossBorderConsentRepository crossBorderConsents;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.service.ai.CrossBorderConsentRecordService crossBorderRecords;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.repository.MobileProjectSummaryRepository assistantSummaries;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.repository.MobileAssistantTurnRepository assistantTurns;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.repository.MobileCalendarConsentRepository calendarConsents;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.repository.MobileCalendarSnapshotRepository calendarSnapshots;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.repository.MobileCalendarPushDeviceRepository calendarPushDevices;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.repository.MobileCalendarDeliveryRepository calendarDeliveries;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.repository.AddinGitRepoLinkRepository gitRepoLinks;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.repository.MobileMediaMoveRepository mediaMoves;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.repository.MobileCaptureOrganizationRepository captureOrganizations;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.repository.MobileCaptureReceiptRepository captureReceipts;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.repository.MobileCaptureRemovalRepository captureRemovals;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.service.UserActivityLogService activityLogs;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.repository.PlatformAiKeyRepository aiKeys;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.repository.CloudConnectionRepository cloudConnections;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.repository.ProjectRemoteRepository projectRemotes;
    /** 注销时去对方服务器作废云端连接的设备令牌（dev-board#2701）；延迟取，免得与版本服务互相等。 */
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    @org.springframework.context.annotation.Lazy
    private com.checkba.version.CloudSyncService cloudSync;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.repository.CloudTokenRevokeFailureRepository revokeFailures;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.repository.DroppedAccountBindingRepository droppedBindings;
    /** 注销登记（dev-board#2715）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AccountClosureRegister closures;
    /** 数据库之外的注销名单（dev-board#2715）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AccountClosureLedger ledger;
    private final MobileRelayBlobStore blobStore;
    /** 官网统一账户的内部记账口，注销传导用（dev-board#434）。 */
    private final MobileBillingClient billing;

    public AccountDeletionService(UserRepository userRepository,
                                  UserSessionRepository sessionRepository,
                                  MobileMediaInboxRepository inboxRepository,
                                  MobileProjectDirRepository dirRepository,
                                  MobileDeviceStateRepository deviceStateRepository,
                                  MobileTransferRequestRepository transferRepository,
                                  AccountBindingRepository bindingRepository,
                                  DeviceTokenRepository deviceTokenRepository,
                                  CompletionEntryRepository completionEntryRepository,
                                  EntityManager entityManager,
                                  MobileRelayBlobStore blobStore,
                                  MobileBillingClient billing) {
        this.userRepository = userRepository;
        this.sessionRepository = sessionRepository;
        this.inboxRepository = inboxRepository;
        this.dirRepository = dirRepository;
        this.deviceStateRepository = deviceStateRepository;
        this.transferRepository = transferRepository;
        this.bindingRepository = bindingRepository;
        this.deviceTokenRepository = deviceTokenRepository;
        this.completionEntryRepository = completionEntryRepository;
        this.entityManager = entityManager;
        this.blobStore = blobStore;
        this.billing = billing;
    }

    /**
     * 删除结果，仅用于日志与回包里的计数（不回具体内容）。
     * unrevokedServers = 对方服务器上没能作废设备令牌的云端连接地址（dev-board#2701），要告诉用户。
     * registered = 已登记、其余数据还在处理（服务器上都是；桌面端本机账号没有后续，删完就是删完）。
     */
    public record Result(int media, long projects, long devices, long transfers, long sessions,
                         List<String> unrevokedServers, boolean registered) {}

    /** 旧客户端：没有逐个确认过项目，正式项目一律留待核对。 */
    public Result deleteAccount(Long userId) { return deleteAccount(userId, List.of()); }

    /**
     * 应用内注销。先登记、再问官网、再删本机（dev-board#2715）；问官网与撤远端令牌时不持任何行锁。
     *
     * @param confirmedProjects 本人确认过「没有别人参与过，会一起删除」的项目
     */
    public Result deleteAccount(Long userId, java.util.Collection<Long> confirmedProjects) {
        if (userId == null || !userRepository.existsById(userId)) {
            throw new IllegalArgumentException(LangText.of("账号不存在或已注销",
                    "The account does not exist or has already been deleted"));
        }
        String accountId = bindingRepository.findByUserId(userId).map(AccountBinding::getExternalAccountId).orElse(null);
        String job = closures == null ? null : closures.prepare(userId, accountId, confirmedProjects);

        // 官网侧先删（dev-board#434）：失败即中止，本地一行都不动
        try {
            propagateToUnifiedAccount(userId, accountId);
        } catch (MobileBillingFailureException e) {
            // 官网明确拒绝才算作罢；说不清结果的留着，下次重试或官网通知到时接着用同一行
            if (closures != null && e.getKind() == MobileBillingKind.REJECTED) closures.abort(job, e.getKind().name());
            throw e;
        }
        if (closures != null) closures.accept(job);
        return deleteHere(userId, accountId);
    }

    /** 官网已同意（或本来就没有官网账户）之后的本机部分。中途失败整段回滚，由 {@link #finishAcceptedClosures} 补完。 */
    private Result deleteHere(Long userId, String accountId) {
        // 先去对方服务器作废云端连接的设备令牌（dev-board#2701）：本地行删掉后就再没人撤得了
        List<String> unrevoked = revokeCloudConnectionTokens(userId);
        String[] registered = new String[1];
        Result r = inTransaction(() -> {
            // 一个网页请求从头到尾共用一个持久化上下文（OpenEntityManagerInViewConfig）：问官网之前读进来的账号行、登记行
            // 这时都可能已经过期，拿着旧的去锁、去写会报乐观锁冲突。先清空，下面读到的才是库里现在的。
            entityManager.clear();
            // 与 CompletionService.learn 的 scope 父行锁一致：等在途学习完成，再清词库与账号；
            // 此锁释放前新的学习也无法越过父行校验留下 u:<id> 孤儿。
            if (entityManager.find(com.checkba.model.entity.User.class, userId, LockModeType.PESSIMISTIC_WRITE) == null) {
                // 官网注销通知在撤令牌期间抢先删掉了这个人（复审第 4 轮 F4）：本机数据与登记已由那条路完成，
                // 这次注销照样算成功，没撤掉的远端令牌照样告诉用户（失败记录已在独立事务里落库）。
                log.info("账号在撤销远端令牌期间已被官网注销通知删除 userId={}，未作废的远端令牌 {}", userId, unrevoked.size());
                return new Result(0, 0, 0, 0, 0, unrevoked, closures != null);
            }
            if (closures != null) registered[0] = closures.register(userId, accountId, null);
            return deleteLocalData(userId, unrevoked, registered[0] != null, java.time.Instant.now());
        });
        log.info("账号已注销 userId={}：影像 {}、项目目录 {}、设备 {}、传输请求 {}、会话 {}、未作废的远端令牌 {}",
                userId, r.media(), r.projects(), r.devices(), r.transfers(), r.sessions(), unrevoked.size());
        if (registered[0] != null) {
            try {
                closures.settle(registered[0]);
            } catch (RuntimeException e) {
                log.warn("注销已完成，名下项目的归属稍后补判 userId={}: {}", userId, e.getClass().getSimpleName());
            }
        }
        // 账号已经删了，马上写进名单；写不成只记日志，每分钟会再写
        if (ledger != null) ledger.write();
        return r;
    }

    /** 官网已同意、本机那一段没做成的注销，每分钟补一次。 */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    public void finishAcceptedClosures() { finishAcceptedClosures(java.time.Instant.now()); }

    /** 刚发起的不动：那次请求可能还在进行。 */
    public void finishAcceptedClosures(java.time.Instant now) {
        if (closures == null) return;
        for (var job : closures.acceptedBefore(now.minus(java.time.Duration.ofMinutes(5)))) {
            try {
                if (userRepository.existsById(job.getUserId())) deleteHere(job.getUserId(), job.getExternalAccountId());
            } catch (RuntimeException e) {
                log.warn("补完注销失败，稍后再试 userId={}: {}", job.getUserId(), e.getClass().getSimpleName());
            }
        }
    }

    private <T> T inTransaction(java.util.function.Supplier<T> work) {
        if (transactionManager == null) return work.get();
        return new org.springframework.transaction.support.TransactionTemplate(transactionManager).execute(status -> work.get());
    }

    /**
     * 官网注销通知（{@code SignInChangeService}）读到后，按应用内注销同一套删本机数据（dev-board#2701）：
     * 账号行、账户绑定、手机端目录镜像与设备心跳等一并删除。官网那边已经删了，不再传导；
     * 跨境同意留痕与内容安全检查记录照旧留满期限。账号已不在时什么都不做。
     */
    @Transactional
    public void deleteClosedOnWebsite(Long userId) {
        if (entityManager.find(com.checkba.model.entity.User.class, userId, LockModeType.PESSIMISTIC_WRITE) == null) return;
        Result r = deleteLocalData(userId, List.of(), true, java.time.Instant.now());
        log.info("官网已注销，本机账号已删除 userId={}：影像 {}、项目目录 {}、设备 {}、传输请求 {}、会话 {}",
                userId, r.media(), r.projects(), r.devices(), r.transfers(), r.sessions());
    }

    /** 恢复旧备份之后再删一次（{@link AccountRestoreReplay}）：不问官网、不撤远端令牌，各项期限从当初注销时算。调用方已锁住账号行。 */
    void deleteAgain(Long userId, java.time.Instant closedAt) { deleteLocalData(userId, List.of(), true, closedAt); }

    /** 两条注销路共用：删本机属于这个人的数据，最后删账号行。调用方已锁住账号行。 */
    private Result deleteLocalData(Long userId, List<String> unrevoked, boolean registered, java.time.Instant closedAt) {
        deleteKeysConnectionsAndActivity(userId);
        var closed = com.checkba.model.entity.CloudBackupDeletion.Reason.ACCOUNT_CLOSED;
        if (mobileBackups != null) {
            var backups = mobileBackups.findByUserId(userId);
            for (var backup : backups) { backup.purgeNow();mobileBackups.save(backup); }
            if (backupDeletions != null) { backupDeletions.files(closed, backups);backupDeletions.account(closed, userId); }
        }
        if (versionObjects != null) versionObjects.revoke(userId, closed);
        if (chatSuggestions != null) chatSuggestions.deleteByUserId(userId);
        if (assistantTurns != null) assistantTurns.deleteByUserId(userId);
        if (editLedgerFiles != null) editLedgerFiles.deleteUser(userId);
        if (aigcLabelLedger != null) aigcLabelLedger.deleteUser(userId);
        if (assistantSummaries != null) assistantSummaries.deleteByUserId(userId);
        if (assistantConsents != null) assistantConsents.deleteById(userId);
        // 每次同意、撤回的留痕是证明：留下，从现在起算三年（dev-board#2650）；只删现状那一行
        if (crossBorderRecords != null) crossBorderRecords.close(userId, closedAt);
        if (crossBorderConsents != null) crossBorderConsents.deleteById(userId);
        if (calendarDeliveries != null) calendarDeliveries.deleteByUserId(userId);
        if (calendarPushDevices != null) calendarPushDevices.deleteByUserId(userId);
        if (calendarSnapshots != null) calendarSnapshots.deleteByUserId(userId);
        if (calendarConsents != null) calendarConsents.deleteById(userId);
        List<MobileMediaInbox> items = inboxRepository.findByUserId(userId);
        for (MobileMediaInbox item : items) {
            if (item.getStoragePath() != null) {
                blobStore.deleteQuietly(item.getStoragePath());
            }
        }
        if (captureRemovals != null) captureRemovals.deleteByAccountScope("cloud:"+userId);
        if (mediaMoves != null) mediaMoves.deleteByUserId(userId);
        if (captureOrganizations != null) captureOrganizations.deleteByUserId(userId);
        if (captureReceipts != null) captureReceipts.deleteByUserId(userId);
        long media = inboxRepository.deleteByUserId(userId);
        long projects = dirRepository.deleteByUserId(userId);
        long devices = deviceStateRepository.deleteByUserId(userId);
        // What each transfer cost is an account record; only its content goes (dev-board#2715)
        for (var transfer : transferRepository.findByUserId(userId))
            if (transfer.getStoragePath() != null) blobStore.deleteQuietly(transfer.getStoragePath());
        long transfers = transferRepository.closeByUserId(userId, java.time.LocalDateTime.now());
        long sessions = sessionRepository.deleteByUserId(userId);
        bindingRepository.deleteByUserId(userId);
        if (droppedBindings != null) droppedBindings.deleteByUserId(userId);
        deviceTokenRepository.deleteByUserId(userId);
        // 插件关联的 GitHub / Gitee 仓库，行里有这个人的访问令牌（加密存放）
        if (gitRepoLinks != null) gitRepoLinks.deleteByUserId(userId);
        completionEntryRepository.deleteByScopeKey("u:" + userId);
        userRepository.deleteById(userId);
        return new Result((int) media, projects, devices, transfers, sessions, unrevoked, registered);
    }

    /**
     * 逐条去对方服务器作废这个人云端连接的设备令牌。没作废成的（没有远端令牌行 id、对方拒绝、连不上）
     * 不中止注销——对方服务器可能早已下线，不能因此让人删不掉账号——但每条都写一行
     * {@code cloud_token_revoke_failure}、记 WARN，并把地址交回调用方告诉用户。不静默跳过。
     */
    private List<String> revokeCloudConnectionTokens(Long userId) {
        if (cloudConnections == null) return List.of();
        List<String> failed = new java.util.ArrayList<>();
        for (var connection : cloudConnections.findByUserId(userId)) {
            var outcome = cloudSync == null ? com.checkba.version.CloudSyncService.RevokeOutcome.NOT_ATTEMPTED
                    : cloudSync.revokeRemoteTokenReporting(connection.getServerUrl(), connection.getTokenId(), connection.getDeviceToken());
            if (outcome == com.checkba.version.CloudSyncService.RevokeOutcome.REVOKED) continue;
            if (outcome == null) outcome = com.checkba.version.CloudSyncService.RevokeOutcome.NOT_ATTEMPTED;
            // 地址只留 scheme://host[:port]：连接地址里可能有用户名口令、租户路径或查询参数（复审 P2）
            String server = com.checkba.version.CloudSyncService.serverIdentifier(connection.getServerUrl());
            log.warn("注销时未能在对方服务器作废云端连接的设备令牌，已留记录：userId={}, server={}, tokenId={}, kind={}",
                    userId, server, connection.getTokenId(), outcome);
            if (revokeFailures != null) {
                var record = new com.checkba.model.entity.CloudTokenRevokeFailure();
                record.setServer(server);
                record.setTokenId(connection.getTokenId());
                record.setFailureKind(outcome.name());
                record.setCreatedAt(java.time.LocalDateTime.now());
                saveIndependently(record);
            }
            if (!failed.contains(server)) failed.add(server);
        }
        return failed;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    /**
     * 撤销失败的记录与注销本身的成败无关（复审第 4 轮 F4）：远端令牌已经撤不掉了，这件事要留下，
     * 不能因为后面别的原因回滚注销事务就跟着消失。所以在独立事务里提交。测试里没有事务管理器时直接存。
     */
    private void saveIndependently(com.checkba.model.entity.CloudTokenRevokeFailure record) {
        if (transactionManager == null) {
            revokeFailures.save(record);
            return;
        }
        var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.executeWithoutResult(status -> revokeFailures.save(record));
    }

    /**
     * 应用内注销与官网注销通知（{@code SignInChangeService}）共用的一段：平台 AI 密钥、云端连接（内含远端设备令牌）
     * 及其项目绑定、活动记录。不碰账号行与账户绑定。重复调用无副作用。
     */
    @Transactional
    public void deleteKeysConnectionsAndActivity(Long userId) {
        if (aiKeys != null) aiKeys.findByUserId(userId).ifPresent(aiKeys::delete);
        if (cloudConnections != null) for (var connection : cloudConnections.findByUserId(userId)) {
            // 只删本机的行，项目绑定跟着连接走；远端那枚设备令牌不在这一步作废（应用内注销在此之前已去撤，见 revokeCloudConnectionTokens）
            if (projectRemotes != null) projectRemotes.deleteAll(projectRemotes.findByConnectionId(connection.getId()));
            cloudConnections.delete(connection);
        }
        if (activityLogs != null) activityLogs.deleteForClosedAccount(userId);
    }

    /**
     * 把删除传导到官网（dev-board#434）。没有绑定就什么都不做——那种用户在官网侧根本没有账户，
     * 发一次请求只会在没配统一账户的部署上把注销变成必然失败。
     *
     * <p>三条失败路径都<b>不删本地</b>，理由是同一条：本地的 {@code account_binding} 是
     * 「哪个 accountId 属于这个人」的唯一记录，删掉它之后官网那行含明文手机号的账户就再也
     * 没人认领得了。注销失败一次用户还能重试，孤儿账户没人能收拾。
     */
    private void propagateToUnifiedAccount(Long userId, String accountId) {
        if (accountId == null) return;

        MobileBillingClient.DeleteAccountResult result;
        try {
            result = billing.deleteAccount(accountId);
        } catch (MobileBillingClient.MobileBillingException e) {
            // DISABLED（本机没配 mobile.billing.*，但这个人偏偏有绑定）与 UNAVAILABLE 都归这里：
            // 都是「说不清官网那边到底怎么样」，一律不删本地
            log.warn("注销传导到官网失败，已中止本地注销：userId={}, kind={}", userId, e.getKind());
            throw new MobileBillingFailureException(MobileBillingKind.UNAVAILABLE, LangText.of(
                    "账户服务暂不可用，暂时无法注销，请稍后再试",
                    "Account service is temporarily unavailable; please try deleting your account later"));
        }

        if (!result.deleted()) {
            log.warn("官网拒绝删除统一账户，已中止本地注销：userId={}, blocker={}",
                    userId, com.checkba.service.mobile.HttpMobileBillingClient.logCategory(result.blocker()));
            String message = result.message() == null || result.message().isBlank()
                    ? LangText.of("统一账户暂时无法注销，请联系客服",
                            "Your unified account cannot be deleted right now; please contact support")
                    : result.message();
            throw new MobileBillingFailureException(MobileBillingKind.REJECTED, message);
        }
        log.info("统一账户已随注销一并删除：userId={}", userId);
    }
}
