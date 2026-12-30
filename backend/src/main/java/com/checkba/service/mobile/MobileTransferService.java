// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.checkba.model.entity.AccountBinding;
import com.checkba.model.entity.MobileTransferRequest;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.repository.MobileMediaInboxRepository;
import com.checkba.repository.MobileTransferRequestRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LangText;
import com.checkba.service.ProjectFileService;
import com.checkba.storage.StorageService;
import com.checkba.storage.StorageServiceFactory;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 跨设备文件传输（dev-board#251，spec 见
 * docs/superpowers/specs/2026-08-28-cross-device-transfer.md 二）。
 *
 * <p>与影像中转（{@link MobileRelayStoreService}）共用：blob 存储、配额（200MB，两表
 * 未投递 blob 之和）、幂等 requestId 围栏。B 在线判定复用
 * {@link MobileRelayStoreService#isDeviceOnline}（LIST/PULL 要求在线，PUSH 不要求）。
 *
 * <p>计费经 {@link TransferBillingClient}：quote 只读；charge/refund 幂等键
 * {@code xfer-<requestId>} / {@code xferrf-<requestId>}，失败一律翻成用户可读的
 * IllegalArgumentException（HTTP 200 + code:1 信封），绝不免费放行。
 */
@Service
@Slf4j
public class MobileTransferService {
    @org.springframework.beans.factory.annotation.Autowired private org.springframework.transaction.PlatformTransactionManager cloudTransactions;
    @org.springframework.beans.factory.annotation.Autowired private CloudStorageQuotaService postpaidQuota;
    @org.springframework.beans.factory.annotation.Autowired private com.checkba.repository.UserRepository cloudUsers;
    @org.springframework.beans.factory.annotation.Autowired private MobileBillingClient accountBilling;
    private void deleteMeteredBlob(String locator) {
        blobStore.deleteQuietly(locator);
        if(postpaidQuota!=null && postpaidQuota.postpaidEnabled() && blobStore.exists(locator))
            throw new IllegalStateException(CloudBillingText.get("readUnavailable"));
    }
    private void meterStorageChange(Long userId) {
        if(postpaidQuota!=null && postpaidQuota.postpaidEnabled()) {
            cloudUsers.lockStorageOwner(userId).orElseThrow();postpaidQuota.storageChanging(userId);
        }
    }
    private void requireCloudPublication(Long userId) {
        if(postpaidQuota!=null && postpaidQuota.postpaidEnabled()) {
            cloudUsers.lockStorageOwner(userId).orElseThrow(); postpaidQuota.requireCloudWrite(userId); postpaidQuota.storageChanging(userId);
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ProjectCatalogService projectCatalog;

    /** 存进项目的那一行在 metaJson 里记下的请求标识。 */
    private static final String PULL_ID = "mobilePullId";

    static final String KIND_LIST = "LIST";
    static final String KIND_PULL = "PULL";
    static final String KIND_PUSH = "PUSH";

    static final String STATUS_PENDING = "PENDING";
    static final String STATUS_STAGED = "STAGED";
    static final String STATUS_DONE = "DONE";
    static final String STATUS_DELIVERED = "DELIVERED";
    static final String STATUS_FAILED = "FAILED";
    static final String STATUS_EXPIRED = "EXPIRED";

    /** requestId 只收 UUID 形态——它会拼进 blob key，围栏理由同 MobileRelayStoreService.MEDIA_ID。 */
    private static final Pattern REQUEST_ID = Pattern.compile("^[A-Fa-f0-9-]{8,64}$");

    /** 单次传输文件上限：nginx 单请求上限同款。 */
    static final long MAX_TRANSFER_BYTES = 200L * 1024 * 1024;

    /** LIST 应答的 files 数组服务端截断上限。 */
    private static final int MAX_LIST_FILES = 2000;

    /** /commands 的 hot 窗口：5 分钟内有活跃行即让 B 进入短轮询档。 */
    private static final Duration HOT_WINDOW = Duration.ofMinutes(5);

    /** 刚结束的行先让结束它的那次请求自己退款，过了这个时间还没退成的才补退。 */
    private static final Duration REFUND_IN_PROGRESS = Duration.ofMinutes(1);

    /** 同一笔被同时存两次都存不进时，后到的最多等先到的退款这么久；等待时不占账户锁。 */
    private static final Duration REFUND_WAIT = Duration.ofSeconds(10);

    /** save-to-project 落盘根目录名。 */
    private static final String TRANSFER_ROOT_FOLDER = "跨设备文件";

    private final MobileTransferRequestRepository repository;
    private final MobileMediaInboxRepository mediaInboxRepository;
    private final AccountBindingRepository accountBindingRepository;
    private final ProjectRepository projectRepository;
    private final ProjectFileService projectFileService;
    private final StorageServiceFactory storageServiceFactory;
    private final MobileRelayStoreService relayStore;
    private final MobileRelayBlobStore blobStore;
    private final TransferBillingClient billing;
    private final DesktopStreamService desktopStream;
    private final ObjectMapper om;

    public MobileTransferService(MobileTransferRequestRepository repository,
                                  MobileMediaInboxRepository mediaInboxRepository,
                                  AccountBindingRepository accountBindingRepository,
                                  ProjectRepository projectRepository,
                                  ProjectFileService projectFileService,
                                  StorageServiceFactory storageServiceFactory,
                                  MobileRelayStoreService relayStore,
                                  MobileRelayBlobStore blobStore,
                                  TransferBillingClient billing,
                                  DesktopStreamService desktopStream,
                                  ObjectMapper om) {
        this.repository = repository;
        this.mediaInboxRepository = mediaInboxRepository;
        this.accountBindingRepository = accountBindingRepository;
        this.projectRepository = projectRepository;
        this.projectFileService = projectFileService;
        this.storageServiceFactory = storageServiceFactory;
        this.relayStore = relayStore;
        this.blobStore = blobStore;
        this.billing = billing;
        this.desktopStream = desktopStream;
        this.om = om;
    }

    // ==================== 发起端（A） ====================

    public TransferBillingClient.QuoteResult quote(Long userId, long bytes) {
        try {
            // 官网内部记账口拒收 bytes<=0（400），而文件行的 fileSize 可能是 0/null——
            // 出站一律钉下限 1 字节（计价向上取整=最低 1 Credit），别让空文件打出误导性的
            // 「计费服务暂不可用」。charge() 同款。
            String accountId = requireAccountId(userId);
            TransferBillingClient.QuoteResult q = billing.quote(accountId, Math.max(1, bytes));
            return q.currency() != null ? q : new TransferBillingClient.QuoteResult(
                    q.credits(), q.exactCents(), q.balanceCents(), currencyOf(accountId));
        } catch (TransferBillingClient.TransferBillingException e) {
            throw translate(e);
        }
    }

    /** 官网的报价没带币种时，用同一账户的余额回答里的；问不到就是 null，界面不给确认按钮（dev-board#2827）。 */
    private String currencyOf(String accountId) {
        try {
            return accountBilling.currency(accountId);
        } catch (RuntimeException e) {
            log.warn("跨设备传输报价取不到币种: {}", e.getClass().getSimpleName());
            return null;
        }
    }

    /** 要存进云项目的那一笔的报价：先查存不存得进，存不进直接拒绝，不让用户看到报价后去确认。 */
    public TransferBillingClient.QuoteResult quote(Long userId, long bytes, Long saveProjectId) {
        if (saveProjectId != null) requireSavable(userId, saveProjectId, bytes);
        return quote(userId, bytes);
    }

    /**
     * 扣费之前就查明这份文件存不存得进目标云项目，规则与 {@link #saveToProject} 落盘前用的是同一套。
     * 文件清单可能没有大小（0），按至少 1 字节查：没有云空间的账户一个字节也存不进。
     */
    private void requireSavable(Long userId, Long projectId, long size) {
        requireAccountId(userId); // 账户没关联官网时说的是「没关联」，不是「没有空间」
        requireOwnProject(userId, projectId);
        if (postpaidQuota != null) postpaidQuota.requireProjectCapacity(projectId, Math.max(1, size));
    }

    private void requireOwnProject(Long userId, Long projectId) {
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> new IllegalArgumentException(LangText.of("项目不存在", "Project not found")));
        if (!userId.equals(project.getUserId())) {
            throw new IllegalArgumentException(LangText.of("无权访问该项目", "You do not have access to this project"));
        }
    }

    /** 建 LIST 请求：在线检查，不扣费。requestId 撞既有行按幂等返回既有行。 */
    public MobileTransferRequest list(Long userId, String deviceId, String projectKey, String requestId) {
        requireRequestId(requestId);
        Optional<MobileTransferRequest> existing = repository.findByUserIdAndRequestId(userId, requestId);
        if (existing.isPresent()) return existing.get();

        requireDeviceId(deviceId);
        requireProjectKey(projectKey);
        requireOnline(userId, deviceId);
        String key = truncate(projectKey.trim(), 64);

        MobileTransferRequest row = new MobileTransferRequest();
        row.setUserId(userId);
        row.setRequestId(requestId);
        row.setKind(KIND_LIST);
        row.setStatus(STATUS_PENDING);
        row.setDeviceId(deviceId);
        row.setProjectKey(key);
        LocalDateTime now = LocalDateTime.now();
        row.setCreatedAt(now);
        row.setUpdatedAt(now);
        SavedRow saved;
        try {
            // 与案卷删除排队，提交以后才按门铃
            saved = new TransactionTemplate(cloudTransactions).execute(status -> {
                lockAccount(userId);
                Optional<MobileTransferRequest> first = repository.findByUserIdAndRequestId(userId, requestId);
                if (first.isPresent()) return new SavedRow(first.get(), false);
                relayStore.requireDeviceProject(userId, deviceId, key);
                return new SavedRow(repository.save(row), true);
            });
        } catch (DataIntegrityViolationException e) {
            saved = new SavedRow(repository.findByUserIdAndRequestId(userId, requestId).orElseThrow(() -> e), false);
        }
        // 只有真建了新行才按门铃：并发撞约束拿到的既有行，对方那一笔早已按过
        if (saved.created()) nudgeDesktop(userId, deviceId);
        return saved.row();
    }

    /** GET /{id}：属主可读，LIST DONE 带 files。 */
    public Map<String, Object> get(Long userId, Long id) {
        MobileTransferRequest row = owned(userId, id);
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("id", row.getId());
        t.put("kind", row.getKind());
        t.put("status", row.getStatus());
        t.put("fileName", row.getFileName());
        t.put("fileSize", row.getFileSize());
        t.put("credits", row.getChargedCredits());
        t.put("error", row.getErrorMessage());
        if (KIND_LIST.equals(row.getKind()) && STATUS_DONE.equals(row.getStatus()) && row.getPayloadJson() != null) {
            t.putAll(parseListResult(row.getPayloadJson()));
        }
        t.put("createdAt", row.getCreatedAt() != null ? row.getCreatedAt().toString() : null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 0);
        out.put("transfer", t);
        return out;
    }

    /**
     * 建 PULL 请求：在线检查 → 大小上限 →（要存进云项目的）云空间检查 → 扣费（幂等键 xfer-requestId）→ 建行。
     * requestId 撞既有行 = 幂等返回既有行（不重复扣费——既有行早已带着当初扣费的结果）。
     */
    @org.springframework.transaction.annotation.Transactional
    public MobileTransferRequest pull(Long userId, String deviceId, String projectKey, String remoteFileId,
                                       String fileName, long fileSize, String requestId) {
        requireCloudPublication(userId);
        return pull(userId, deviceId, projectKey, remoteFileId, fileName, fileSize, requestId, false);
    }

    @org.springframework.transaction.annotation.Transactional
    public MobileTransferRequest pull(Long userId, String deviceId, String projectKey, String remoteFileId,
            String fileName, long fileSize, String requestId, boolean previewOnly) {
        return createPull(userId, deviceId, projectKey, remoteFileId, fileName, fileSize, requestId, previewOnly, null);
    }

    /**
     * 各端拉取的入口。带 saveProjectId 的（Office/WPS 窗格要存进云项目）存不进就在扣费之前拒绝；手机和桌面端直接取字节
     * （content + ack），不占云空间，不带它；旧窗格也没带。
     * 没拿到答复的会用同一个 requestId 重发，所以先锁账户再查重：两次同时到，后到的等先到的记下来，返回同一笔，不再扣，
     * 也走不到会失败的那几步。
     */
    @Transactional
    public MobileTransferRequest pullIntoProject(Long userId, String deviceId, String projectKey, String remoteFileId,
            String fileName, long fileSize, String requestId, Long saveProjectId) {
        lockAccount(userId);
        return createPull(userId, deviceId, projectKey, remoteFileId, fileName, fileSize, requestId, false, saveProjectId);
    }

    private MobileTransferRequest createPull(Long userId, String deviceId, String projectKey, String remoteFileId,
            String fileName, long fileSize, String requestId, boolean previewOnly, Long saveProjectId) {
        requireCloudPublication(userId);
        requireRequestId(requestId);
        lockAccount(userId); // 与案卷删除排队：不会扣了费才发现案卷已删
        Optional<MobileTransferRequest> existing = repository.findByUserIdAndRequestId(userId, requestId);
        if (existing.isPresent()) {
            MobileTransferRequest row = existing.get();
            if (previewOnly && (!Boolean.TRUE.equals(row.getPreviewOnly())
                    || !java.util.Objects.equals(deviceId, row.getDeviceId()) || !java.util.Objects.equals(projectKey, row.getProjectKey())
                    || !java.util.Objects.equals(remoteFileId, row.getRemoteFileId()))) {
                throw new IllegalArgumentException(LangText.of("预览请求标识冲突", "Preview request identity conflict"));
            }
            return row;
        }

        requireDeviceId(deviceId);
        requireProjectKey(projectKey);
        if (fileName == null || fileName.isBlank()) {
            throw new IllegalArgumentException(LangText.of("缺少文件名", "Missing file name"));
        }
        requireOnline(userId, deviceId);
        relayStore.requireDeviceProject(userId, deviceId, truncate(projectKey.trim(), 64));
        long size = Math.max(0, fileSize);
        requireSizeLimit(size);
        if (saveProjectId != null) requireSavable(userId, saveProjectId, size);

        TransferBillingClient.ChargeResult charge = charge(userId, size, "xfer-" + requestId, requestId);

        MobileTransferRequest row = new MobileTransferRequest();
        row.setUserId(userId);
        row.setRequestId(requestId);
        row.setKind(KIND_PULL);
        row.setPreviewOnly(previewOnly);
        row.setStatus(STATUS_PENDING);
        row.setDeviceId(deviceId);
        row.setProjectKey(truncate(projectKey.trim(), 64));
        row.setRemoteFileId(remoteFileId);
        row.setFileName(sanitizeFileName(fileName));
        row.setFileSize(size);
        row.setChargedCredits(charge.credits());
        row.setChargeLedgerId(charge.ledgerId());
        LocalDateTime now = LocalDateTime.now();
        row.setCreatedAt(now);
        row.setUpdatedAt(now);
        SavedRow saved = saveOrIdempotent(userId, requestId, row);
        // 只有真建了新行才按门铃：并发撞约束拿到的既有行，对方那一笔早已按过
        if (saved.created()) nudgeDesktop(userId, deviceId);
        return saved.row();
    }

    /**
     * PULL STAGED → 存进 A 自己的云项目：字节先写临时文件、无覆盖地移到位，再带着 metaJson.mobilePullId
     * （= requestId）登记，落 跨设备文件/YYYY-MM-DD/原名+requestId前8位。位置被别的内容占着（回收站里的、没登记的、
     * 在用的另一份）就加编号另存，原有的不动。
     * 幂等：已 DELIVERED 再调，按编号查到即返回（早期登记没有编号，按同名查）；STAGED 重试只认内容一致的同名文件。
     * 没有云空间或已满而存不进：这笔当场结束并退款（{@link #closeRefusedSave}），不看窗格是新是旧。
     */
    public Map<String, Object> saveToProject(Long userId, Long id, Long projectId) {
        try {
            return new TransactionTemplate(cloudTransactions).execute(status -> saveStaged(userId, id, projectId));
        } catch (CloudNoSpaceException | CloudQuotaFullException refused) {
            // 上面的事务已经撤回，账户锁也放开了
            closeRefusedSave(userId, id, refused.getMessage());
            throw refused;
        } catch (PullEndedException ended) {
            awaitRefund(id);
            throw ended;
        }
    }

    /** 这一笔已经失败或过期。 */
    private static final class PullEndedException extends IllegalArgumentException {
        PullEndedException() {
            super(LangText.of("这次拉取已经结束，请重新拉取这个文件", "This pull has ended. Pull the file again."));
        }
    }

    /**
     * 这一笔由别的请求结束：等它退完再答复，窗格收到拒绝时余额已经还原。
     * 等不到（官网没应答，由 {@link #retryRecentRefunds} 补退）就只说正在处理，不说已经结束。
     */
    private void awaitRefund(Long id) {
        long deadline = System.nanoTime() + REFUND_WAIT.toNanos();
        while (repository.existsByIdAndStatusInAndChargedCreditsIsNotNullAndRefundedAtIsNull(
                id, List.of(STATUS_FAILED, STATUS_EXPIRED))) {
            boolean stop = System.nanoTime() >= deadline;
            if (!stop) {
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    stop = true;
                }
            }
            if (stop) throw stillProcessing();
        }
    }

    private static IllegalArgumentException stillProcessing() {
        return new IllegalArgumentException(LangText.of(
                "这次拉取还在处理，请过几分钟再试", "This pull is still being processed. Try again in a few minutes."));
    }

    /**
     * 存不进的那一笔当场结清；正常返回就是钱已经退了，调用方可以答复「存不进」。没结清的一律只说还在处理：
     * 退款没成功的由 {@link #retryRecentRefunds} 再退；连「失败」都没能提交的（等账户锁超时等）
     * 在行上记下拒绝原因，由同一个任务结束并退款。
     */
    private void closeRefusedSave(Long userId, Long id, String reason) {
        MobileTransferRequest closed;
        try {
            closed = endRefused(userId, id, reason);
        } catch (RuntimeException e) {
            log.error("跨设备传输：存不进的那一笔没有当场结清，几分钟内由补退任务处理 id={}", id, e);
            try {
                repository.markSaveRefused(id, truncate(reason, 1024), LocalDateTime.now());
            } catch (RuntimeException markFailed) {
                log.error("跨设备传输：拒绝记号也没写进去，等用户再存一次或七天清扫 id={}", id, markFailed);
            }
            throw stillProcessing();
        }
        if (closed == null) awaitRefund(id);
        else if (closed.getChargedCredits() != null && closed.getRefundedAt() == null) throw stillProcessing();
    }

    /**
     * 先提交「失败」，再退款，最后记下已退。提交之后谁也不能再存或再取它，所以不会白拿文件；
     * 在这中间停了机的，由 {@link #retryRecentRefunds} 按同一个幂等键再退。
     * 等锁期间别的窗口已经存成功或已经结束的，不动，返回 null。
     */
    private MobileTransferRequest endRefused(Long userId, Long id, String reason) {
        MobileTransferRequest closed = new TransactionTemplate(cloudTransactions).execute(status -> {
            lockAccount(userId);
            MobileTransferRequest row = owned(userId, id);
            if (!STATUS_STAGED.equals(row.getStatus())) return null;
            row.setStatus(STATUS_FAILED);
            row.setErrorMessage(truncate(reason, 1024));
            row.setUpdatedAt(LocalDateTime.now());
            return repository.save(row);
        });
        if (closed == null) return null;
        releaseOriginal(id);
        refundClosed(closed);
        return closed;
    }

    /**
     * 同一账户的存、取完确认、报失败、过期排队：先到的办完，后到的再读状态，
     * 不会一边存成功一边退款。与 push 用的是同一把锁（dev-board#2902）。
     */
    private void lockAccount(Long userId) {
        cloudUsers.lockStorageOwner(userId);
    }

    private Map<String, Object> saveStaged(Long userId, Long id, Long projectId) {
        requireCloudPublication(userId);
        lockAccount(userId);
        MobileTransferRequest row = owned(userId, id);
        if (!KIND_PULL.equals(row.getKind())) {
            throw new IllegalArgumentException(LangText.of("该请求不是拉取类型", "This request is not a pull"));
        }
        if (projectId == null) {
            throw new IllegalArgumentException(LangText.of("缺少项目标识", "Missing project id"));
        }
        requireOwnProject(userId, projectId);

        String dateStr = row.getCreatedAt().toLocalDate().toString();
        String landedName = landedFileName(row.getFileName(), row.getRequestId());

        if (STATUS_DELIVERED.equals(row.getStatus())) {
            ProjectFile existing = projectFileService.filesIncludingRecycled(projectId).stream()
                    .filter(f -> !Boolean.TRUE.equals(f.getIsDeleted()) && row.getRequestId().equals(pullId(f)))
                    .findFirst().orElseGet(() -> findLandedFile(projectId, dateStr, landedName));
            if (existing != null) {
                return Map.of("fileId", existing.getId(), "name", existing.getName());
            }
            throw new IllegalArgumentException(LangText.of(
                    "该文件已投递，但未能在项目中找到（可能已被移动或删除）",
                    "This file was already delivered but could not be found in the project (it may have been moved or deleted)"));
        }
        if (STATUS_FAILED.equals(row.getStatus()) || STATUS_EXPIRED.equals(row.getStatus())) {
            throw new PullEndedException();
        }
        if (!STATUS_STAGED.equals(row.getStatus())) {
            throw new IllegalArgumentException(LangText.of(
                    "该拉取尚未就绪，无法保存到项目", "This pull is not ready to be saved to a project yet"));
        }

        if(postpaidQuota!=null)postpaidQuota.requireProjectCapacity(projectId,0);
        ProjectFile root = ensureFolder(projectId, null, TRANSFER_ROOT_FOLDER, userId);
        ProjectFile day = ensureFolder(projectId, root.getId(), dateStr, userId);
        if (row.getStoragePath() == null || !blobStore.exists(row.getStoragePath())) {
            throw new IllegalArgumentException(LangText.of(
                    "文件内容不存在，请重新发起拉取", "File content is missing, please start the pull again"));
        }
        if(postpaidQuota!=null)postpaidQuota.requireProjectCapacity(projectId,row.getFileSize()==null?0:row.getFileSize());
        ProjectFile record;
        try (InputStream in = blobStore.open(row.getStoragePath())) {
            record = landPulled(projectId, day.getId(), dateStr, landedName, row, in, userId);
        } catch (IOException e) {
            throw new IllegalStateException(LangText.of("文件保存失败", "Failed to save the file"), e);
        }

        row.setStatus(STATUS_DELIVERED);
        row.setUpdatedAt(LocalDateTime.now());
        repository.save(row);
        // 提交失败时登记和「已送达」都会撤回，只剩中转原件可以重试：等提交成功再删
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { releaseOriginal(id); }
        });

        return Map.of("fileId", record.getId(), "name", record.getName());
    }

    /** 删掉已送达或已失败那一行的中转原件；确实删掉了才清掉位置，没删成的留给 {@link #cleanupExpired} 再删。 */
    private void releaseOriginal(Long id) {
        try {
            var tx = new TransactionTemplate(cloudTransactions);
            // afterCommit 时原事务的资源还绑在线程上，要写库必须另开事务
            tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            tx.executeWithoutResult(status -> {
                MobileTransferRequest row = repository.findById(id).orElse(null);
                if (row == null || row.getStoragePath() == null
                        || !(STATUS_DELIVERED.equals(row.getStatus()) || STATUS_FAILED.equals(row.getStatus()))) return;
                meterStorageChange(row.getUserId());
                blobStore.deleteQuietly(row.getStoragePath());
                if (blobStore.exists(row.getStoragePath())) return;
                row.setStoragePath(null);
                repository.save(row);
            });
        } catch (RuntimeException e) {
            log.warn("跨设备传输：中转原件没有删掉，下次定时清理再删 id={}", id, e);
        }
    }

    /** 把拉取到的内容放进当天的文件夹并登记；放好以后只登记，不再删。 */
    private ProjectFile landPulled(Long projectId, Long dayId, String dateStr, String name, MobileTransferRequest row,
                                   InputStream content, Long userId) throws IOException {
        StorageService store = storageServiceFactory.getStorageService();
        String folder = "projects/" + projectId + "/" + TRANSFER_ROOT_FOLDER + "/" + dateStr + "/";
        String wanted = folder + name;
        String temp = folder + "~$awd-receive-" + UUID.randomUUID() + ".tmp";
        String meta = om.writeValueAsString(Map.of(PULL_ID, row.getRequestId()));
        boolean moved = false;
        try {
            MessageDigest digest = MobileRelayClientService.newSha256();
            store.save(temp, new DigestInputStream(content, digest));
            String received = HexFormat.of().formatHex(digest.digest());
            for (ProjectFile f : projectFileService.getFilesByParent(projectId, dayId)) {
                if (!Boolean.TRUE.equals(f.getIsFolder()) && name.equals(f.getName()) && pullId(f) == null
                        && MobileRelayClientService.holds(store, f.getFilePath(), received)) return f;
            }
            ProjectFileService.NewFilePlace place = projectFileService.availablePlace(projectId, dayId, name);
            // 上次写完盘、没登记成的同一份：直接登记
            if (!name.equals(place.name()) && projectFileService.filesIncludingRecycled(projectId).stream()
                    .noneMatch(f -> MobileRelayClientService.samePath(wanted, f.getFilePath()))
                    && MobileRelayClientService.holds(store, wanted, received)) {
                return projectFileService.registerFile(projectId, dayId, name, extractExtension(name),
                        row.getFileSize(), wanted, meta, userId);
            }
            store.moveNew(temp, place.filePath());
            moved = true;
            try {
                return projectFileService.registerFile(projectId, dayId, place.name(), extractExtension(name),
                        row.getFileSize(), place.filePath(), meta, userId);
            } catch (CloudNoSpaceException | CloudQuotaFullException refused) {
                // 放好以后才没了空间：这笔会结束并退款，不再有重试来登记它。本次刚放的、账户锁还在手里，可以删
                store.delete(place.filePath());
                throw refused;
            }
            // 其他登记失败不删：留下的重试时直接登记
        } finally {
            if (!moved) {
                try {
                    store.delete(temp);
                } catch (RuntimeException e) {
                    log.warn("跨设备传输：临时文件没有删掉（~$ 开头，不进文件列表与版本记录）", e);
                }
            }
        }
    }

    private String pullId(ProjectFile file) {
        String meta = file.getMetaJson();
        if (meta == null || !meta.contains(PULL_ID)) return null;
        try {
            return om.readTree(meta).path(PULL_ID).asText(null);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * 电脑上的案卷删了（dev-board#3063）：没办完的结束并退款，留下的行只剩核对费用要用的列。可以重复调用。
     * 先提交「失败」再退款，理由同 {@link #endRefused}；没退成的由 {@link #retryRecentRefunds} 再退。
     */
    public void endForDeletedProject(Long userId, String deviceId, String projectKey) {
        List<MobileTransferRequest> ended = new TransactionTemplate(cloudTransactions).execute(status -> {
            lockAccount(userId);
            List<MobileTransferRequest> open = new ArrayList<>();
            for (MobileTransferRequest row : repository.lockOfProject(userId, deviceId, projectKey)) {
                if (STATUS_PENDING.equals(row.getStatus()) || STATUS_STAGED.equals(row.getStatus())) {
                    row.setStatus(STATUS_FAILED);
                    row.setUpdatedAt(LocalDateTime.now());
                    open.add(row);
                }
                row.setFileName(null);
                row.setPayloadJson(null);
                row.setRemoteFileId(null);
                // 原来的原因里可能有文件名
                row.setErrorMessage(!STATUS_FAILED.equals(row.getStatus()) ? null : LangText.of(
                        "电脑上已删除这个项目，传输已结束", "This project was deleted on the computer, so the transfer has ended"));
                repository.save(row);
            }
            return open;
        });
        for (MobileTransferRequest row : ended) {
            releaseOriginal(row.getId());
            refundClosed(row);
        }
    }

    /** LIST PENDING 或 PULL PENDING 可取消：FAILED(用户取消) + 退款（如已扣）。 */
    @Transactional
    public void cancel(Long userId, Long id) {
        meterStorageChange(userId);
        MobileTransferRequest row = owned(userId, id);
        boolean cancellable = STATUS_PENDING.equals(row.getStatus())
                && (KIND_LIST.equals(row.getKind()) || KIND_PULL.equals(row.getKind()));
        if (!cancellable) {
            throw new IllegalArgumentException(LangText.of(
                    "该请求当前状态不可取消", "This request cannot be cancelled in its current state"));
        }
        // 条件更新抢占 PENDING→FAILED：与 upload 的 stageIfPending 互斥，输家不会覆盖赢家
        if (repository.failIfPending(row.getId(), LocalDateTime.now()) == 0) {
            throw new IllegalArgumentException(LangText.of(
                    "该请求当前状态不可取消", "This request cannot be cancelled in its current state"));
        }
        row.setErrorMessage(LangText.of("用户取消", "Cancelled by user"));
        row.setStatus(STATUS_FAILED);
        row.setUpdatedAt(LocalDateTime.now());
        tryRefund(row);
        repository.save(row);
    }

    /**
     * 建 PUSH 请求：fileId 必须校验属于本用户项目 → 大小上限 → 扣费 → 配额检查（共池）→
     * 从项目存储复制字节入 blob → PUSH STAGED。requestId 幂等同 pull。
     */
    @org.springframework.transaction.annotation.Transactional
    public MobileTransferRequest push(Long userId, String targetDeviceId, String projectKey,
                                       Long fileId, String requestId) {
        requireCloudPublication(userId);
        requireRequestId(requestId);
        // 同一账户的投送排队：扣费、退款、中转原件的位置都只认 requestId。两次同时往下走，
        // 后到的会覆盖先到的原件，它自己失败时还会退掉先到那笔仍有效的扣费
        cloudUsers.lockStorageOwner(userId);
        Optional<MobileTransferRequest> existing = repository.findByUserIdAndRequestId(userId, requestId);
        if (existing.isPresent()) return existing.get();

        requireDeviceId(targetDeviceId);
        requireProjectKey(projectKey);
        relayStore.requireDeviceProject(userId, targetDeviceId, truncate(projectKey.trim(), 64));
        if (fileId == null) {
            throw new IllegalArgumentException(LangText.of("缺少文件标识", "Missing file id"));
        }
        ProjectFile file = projectFileService.getFile(fileId);
        if (Boolean.TRUE.equals(file.getIsFolder())) {
            throw new IllegalArgumentException(LangText.of("不能投送文件夹", "Folders cannot be sent"));
        }
        Project project = projectRepository.findById(file.getProjectId())
                .orElseThrow(() -> new IllegalArgumentException(LangText.of("项目不存在", "Project not found")));
        if (!userId.equals(project.getUserId())) {
            throw new IllegalArgumentException(LangText.of("无权访问该文件", "You do not have access to this file"));
        }
        long size = file.getFileSize() == null ? 0 : file.getFileSize();
        requireSizeLimit(size);

        TransferBillingClient.ChargeResult charge = charge(userId, size, "xfer-" + requestId, requestId);
        try {
            checkQuota(userId, size);
        } catch (RuntimeException quotaFailure) {
            // spec 顺序是"扣费→配额检查"，但扣了费又不建行、不退款会把 Credits 白扣掉——
            // 这里不改变检查顺序，只是在配额检查失败时把刚扣的这笔立刻退掉，不留给用户投诉。
            refundChargeQuietly(userId, charge.ledgerId(), requestId);
            throw quotaFailure;
        }

        MobileRelayBlobStore.StoredBlob stored;
        try {
            byte[] bytes;
            try {
                bytes = projectFileService.getFileBytes(fileId);
            } catch (IOException e) {
                throw new IllegalStateException(LangText.of("读取文件失败", "Failed to read the file"), e);
            }
            try {
                stored = blobStore.put(userId, requestId,
                        new java.io.ByteArrayInputStream(bytes == null ? new byte[0] : bytes),
                        bytes == null ? 0 : bytes.length);
            } catch (Exception e) {
                throw new IllegalStateException(LangText.of("文件暂存失败", "Failed to stage the file"), e);
            }
        } catch (RuntimeException stageFailure) {
            // 同配额失败：此时尚未建行，TTL 清扫兜不到这笔扣费，读取/暂存失败要立刻退掉
            refundChargeQuietly(userId, charge.ledgerId(), requestId);
            throw stageFailure;
        }

        MobileTransferRequest row = new MobileTransferRequest();
        row.setUserId(userId);
        row.setRequestId(requestId);
        row.setKind(KIND_PUSH);
        row.setStatus(STATUS_STAGED);
        row.setDeviceId(targetDeviceId);
        row.setProjectKey(truncate(projectKey.trim(), 64));
        row.setFileName(sanitizeFileName(file.getName()));
        row.setFileSize(stored.size());
        row.setStoragePath(stored.locator());
        row.setChargedCredits(charge.credits());
        row.setChargeLedgerId(charge.ledgerId());
        LocalDateTime now = LocalDateTime.now();
        row.setCreatedAt(now);
        row.setUpdatedAt(now);
        MobileTransferRequest saved;
        boolean created;
        try {
            saved = repository.save(row);
            created = true;
        } catch (DataIntegrityViolationException e) {
            // 并发撞约束：对方那笔已经提交。locator 由 requestId 决定，对方还没被接收时用的就是同一份，不能删；
            // 查不出对方那一行时也留着
            saved = repository.findByUserIdAndRequestId(userId, requestId).orElseThrow(() -> e);
            if (!stored.locator().equals(saved.getStoragePath())) blobStore.deleteQuietly(stored.locator());
            created = false;
        }
        // 与 list/pull 同口径：只有真建了新行才按门铃
        if (created) nudgeDesktop(userId, targetDeviceId);
        return saved;
    }

    // ==================== 响应端（B） ====================

    public record CommandsResult(List<Map<String, Object>> commands, boolean hot) {}

    /** GET /commands：该 (userId, deviceId) 的 LIST PENDING、PULL PENDING、PUSH STAGED 行。 */
    public CommandsResult commands(Long userId, String deviceId) {
        requireDeviceId(deviceId);
        List<MobileTransferRequest> candidates = repository.findByUserIdAndDeviceIdAndStatusIn(
                userId, deviceId, List.of(STATUS_PENDING, STATUS_STAGED));
        List<MobileTransferRequest> active = new ArrayList<>();
        for (MobileTransferRequest r : candidates) {
            boolean match = (KIND_LIST.equals(r.getKind()) && STATUS_PENDING.equals(r.getStatus()))
                    || (KIND_PULL.equals(r.getKind()) && STATUS_PENDING.equals(r.getStatus()))
                    || (KIND_PUSH.equals(r.getKind()) && STATUS_STAGED.equals(r.getStatus()));
            if (match) active.add(r);
        }
        LocalDateTime now = LocalDateTime.now();
        boolean hot = active.stream().anyMatch(r -> {
            LocalDateTime t = r.getUpdatedAt() != null ? r.getUpdatedAt() : r.getCreatedAt();
            return t != null && Duration.between(t, now).compareTo(HOT_WINDOW) <= 0;
        });
        List<Map<String, Object>> out = new ArrayList<>();
        for (MobileTransferRequest r : active) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.getId());
            m.put("kind", r.getKind());
            m.put("projectKey", r.getProjectKey());
            m.put("remoteFileId", r.getRemoteFileId());
            m.put("fileName", r.getFileName());
            m.put("fileSize", r.getFileSize());
            m.put("previewOnly", Boolean.TRUE.equals(r.getPreviewOnly()));
            out.add(m);
        }
        return new CommandsResult(out, hot);
    }

    /** 兼容旧桌面：没有 totalCount，恰好 2000 条时不能断言清单完整。 */
    @Transactional
    public void submitFiles(Long userId, Long id, List<Map<String, Object>> files) {
        requireCloudPublication(userId);
        submitFiles(userId, id, files, null);
    }

    /** POST /{id}/files：LIST 应答 → DONE，保留总数与截断标记，不静默省略文件。 */
    @Transactional
    public void submitFiles(Long userId, Long id, List<Map<String, Object>> files, Integer totalCount) {
        requireCloudPublication(userId);
        lockAccount(userId); // 案卷删除先到的，这一行已经结束，晚到的清单不收
        MobileTransferRequest row = owned(userId, id);
        if (!KIND_LIST.equals(row.getKind())) {
            throw new IllegalArgumentException(LangText.of("该请求不是清单类型", "This request is not a list"));
        }
        if (STATUS_DONE.equals(row.getStatus())) return; // 幂等：已应答过
        if (!STATUS_PENDING.equals(row.getStatus())) {
            throw new IllegalArgumentException(LangText.of("该请求当前状态不接受应答", "This request cannot accept a reply now"));
        }
        relayStore.requireDeviceProject(userId, row.getDeviceId(), row.getProjectKey()); // 目录已撤、这一行还没来得及结束
        List<Map<String, Object>> src = files == null ? List.of() : files;
        int receivedCount = src.size();
        Integer knownTotal = totalCount;
        if (totalCount != null) knownTotal = Math.max(totalCount, receivedCount);
        else if (receivedCount != MAX_LIST_FILES) knownTotal = receivedCount;
        if (src.size() > MAX_LIST_FILES) {
            src = src.subList(0, MAX_LIST_FILES);
        }
        List<Map<String, Object>> sanitized = new ArrayList<>();
        for (Map<String, Object> f : src) {
            if (f == null) continue;
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("id", truncate(str(f.get("id")), 128));
            String uid = ProjectCatalogService.validUid(str(f.get("uid")));
            if (uid != null) s.put("uid", uid);
            s.put("name", truncate(str(f.get("name")), 512));
            s.put("path", truncate(str(f.get("path")), 1024));
            s.put("isFolder", Boolean.TRUE.equals(f.get("isFolder")));
            s.put("parentId", f.get("parentId") == null ? null : truncate(str(f.get("parentId")), 128));
            Object sizeObj = f.get("size");
            s.put("size", sizeObj instanceof Number ? ((Number) sizeObj).longValue() : 0L);
            sanitized.add(s);
        }
        try {
            row.setPayloadJson(om.writeValueAsString(listResult(sanitized, knownTotal)));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize file list", e);
        }
        if (projectCatalog != null) projectCatalog.rememberFiles(userId, row.getDeviceId(), row.getProjectKey(), row.getPayloadJson());
        row.setStatus(STATUS_DONE);
        row.setUpdatedAt(LocalDateTime.now());
        repository.save(row);
    }

    /** POST /{id}/upload：PULL PENDING → 配额检查（共池）→ blob put → 实际大小覆盖 → STAGED。 */
    @org.springframework.transaction.annotation.Transactional
    public void upload(Long userId, Long id, InputStream content, long declaredSize) {
        requireCloudPublication(userId);
        MobileTransferRequest row = owned(userId, id);
        if (!KIND_PULL.equals(row.getKind())) {
            throw new IllegalArgumentException(LangText.of("该请求不接受上传", "This request does not accept an upload"));
        }
        if (STATUS_STAGED.equals(row.getStatus())) return; // 幂等：已 STAGED 重传直接 ok
        if (!STATUS_PENDING.equals(row.getStatus())) {
            throw new IllegalArgumentException(LangText.of("该请求当前状态不接受上传", "This request does not accept an upload now"));
        }
        requireSizeLimit(declaredSize);
        checkQuota(userId, declaredSize);

        MobileRelayBlobStore.StoredBlob stored;
        try {
            stored = blobStore.put(userId, row.getRequestId(), content, declaredSize);
        } catch (Exception e) {
            throw new IllegalStateException(LangText.of("文件暂存失败", "Failed to stage the file"), e);
        }
        // 写 blob 期间可能被 cancel 抢先提交（已退款置 FAILED）：条件更新只在仍是 PENDING 时落 STAGED
        if (repository.stageIfPending(row.getId(), stored.locator(), stored.size(), LocalDateTime.now()) == 0) {
            MobileTransferRequest current = repository.findById(row.getId()).orElse(null);
            // 并发重传已落好，幂等；locator 由 requestId 决定、与赢家同一个，不能删
            if (current != null && STATUS_STAGED.equals(current.getStatus())) return;
            blobStore.deleteQuietly(stored.locator());
            throw new IllegalArgumentException(LangText.of("该请求当前状态不接受上传", "This request does not accept an upload now"));
        }
    }

    public record ContentBlob(InputStream stream, long length) {}

    /** GET /{id}/content：PUSH STAGED（或 PULL STAGED，留给未来桌面 A 直取）。契约同 /inbox/{id}/content。 */
    public ContentBlob content(Long userId, Long id) {
        MobileTransferRequest row = owned(userId, id);
        boolean available = STATUS_STAGED.equals(row.getStatus())
                && (KIND_PUSH.equals(row.getKind()) || KIND_PULL.equals(row.getKind()));
        if (!available) {
            throw new IllegalArgumentException(LangText.of("该内容当前不可读取", "This content is not available right now"));
        }
        if (row.getStoragePath() == null || !blobStore.exists(row.getStoragePath())) {
            throw new IllegalArgumentException(LangText.of("内容不存在", "Content not found"));
        }
        try {
            return new ContentBlob(blobStore.open(row.getStoragePath()),
                    row.getFileSize() == null ? 0 : row.getFileSize());
        } catch (IOException e) {
            throw new IllegalArgumentException(LangText.of("内容不存在", "Content not found"), e);
        }
    }

    /** POST /{id}/ack：PUSH STAGED → DELIVERED + 删 blob（PULL STAGED 同语义，备用）。 */
    @Transactional
    public void ack(Long userId, Long id) {
        lockAccount(userId);
        meterStorageChange(userId);
        MobileTransferRequest row = owned(userId, id);
        if (STATUS_DELIVERED.equals(row.getStatus())) return; // 幂等
        boolean eligible = STATUS_STAGED.equals(row.getStatus())
                && (KIND_PUSH.equals(row.getKind()) || KIND_PULL.equals(row.getKind()));
        if (!eligible) {
            throw new IllegalArgumentException(LangText.of("该请求当前状态不可确认", "This request cannot be acknowledged now"));
        }
        if (row.getStoragePath() != null) {
            deleteMeteredBlob(row.getStoragePath());
            row.setStoragePath(null);
        }
        row.setStatus(STATUS_DELIVERED);
        row.setUpdatedAt(LocalDateTime.now());
        repository.save(row);
    }

    /**
     * POST /{id}/fail：B 报确定性失败 → FAILED + 退款（如已扣）+ 删 blob（如有）。
     * 瞬态网络错误 B 不该调这个——那种情况留 PENDING 下轮重试，不进这条路径。
     */
    @Transactional
    public void fail(Long userId, Long id, String message) {
        lockAccount(userId);
        meterStorageChange(userId);
        MobileTransferRequest row = owned(userId, id);
        if (isTerminal(row.getStatus())) return; // 幂等：已经是终态
        row.setErrorMessage(truncate(message == null ? "" : message, 1024));
        if (row.getStoragePath() != null) {
            deleteMeteredBlob(row.getStoragePath());
            row.setStoragePath(null);
        }
        row.setStatus(STATUS_FAILED);
        row.setUpdatedAt(LocalDateTime.now());
        tryRefund(row);
        repository.save(row);
    }

    // ==================== TTL 兜底 ====================

    /**
     * 每小时一次：LIST PENDING>10 分钟、PULL PENDING>24 小时、PULL STAGED>7 天、
     * PUSH STAGED>30 天一律 EXPIRED（含删 blob）；随后统一重试一遍已扣未退的行
     * （含刚过期的、以及此前 fail/cancel/存不进时退款失败留下的）。已送达或已失败但中转原件没删掉的，这里再删一次。
     */
    @Scheduled(initialDelay = 10 * 60 * 1000, fixedDelay = 60 * 60 * 1000)
    public void cleanupExpired() {
        LocalDateTime now = LocalDateTime.now();
        int expired = 0;
        expired += expireBatch(repository.findByKindAndStatusAndCreatedAtBefore(
                KIND_LIST, STATUS_PENDING, now.minusMinutes(10)));
        expired += expireBatch(repository.findByKindAndStatusAndCreatedAtBefore(
                KIND_PULL, STATUS_PENDING, now.minusHours(24)));
        expired += expireBatch(repository.findByKindAndStatusAndCreatedAtBefore(
                KIND_PULL, STATUS_STAGED, now.minusDays(7)));
        expired += expireBatch(repository.findByKindAndStatusAndCreatedAtBefore(
                KIND_PUSH, STATUS_STAGED, now.minusDays(30)));
        if (expired > 0) {
            log.info("跨设备传输 TTL 清理 {} 条", expired);
        }
        for (String finished : List.of(STATUS_DELIVERED, STATUS_FAILED)) {
            repository.findByStatusAndStoragePathIsNotNull(finished).forEach(row -> releaseOriginal(row.getId()));
        }
        retryPendingRefunds();
    }

    /**
     * 每两分钟一次：一天以内结束、已扣还没退成的，再退一次（官网没有应答、退款前服务停了）。
     * 更早的留给每小时的 {@link #cleanupExpired}，免得长期退不掉的（账户已解绑）把日志刷满。
     * 先把存不进、当时没能结束的那几笔结束并退款；只认带拒绝记号的，正常等着保存的不碰。
     */
    @Scheduled(initialDelay = 60 * 1000, fixedDelay = 2 * 60 * 1000)
    public void retryRecentRefunds() {
        for (MobileTransferRequest row : repository.findRefusedButOpen()) {
            try {
                endRefused(row.getUserId(), row.getId(), row.getPayloadJson());
            } catch (RuntimeException e) {
                log.error("跨设备传输：存不进的那一笔仍没结清，下一轮再试 id={}", row.getId(), e);
            }
        }
        LocalDateTime now = LocalDateTime.now();
        repository.findByStatusInAndChargedCreditsIsNotNullAndRefundedAtIsNullAndUpdatedAtBetween(
                List.of(STATUS_EXPIRED, STATUS_FAILED), now.minusDays(1), now.minus(REFUND_IN_PROGRESS))
                .forEach(this::refundClosed);
    }

    /** Each expiry holds one owner lock; storage samples and locator retirement commit together. */
    private int expireBatch(List<MobileTransferRequest> rows) {
        int count=0;
        for(var candidate:rows) {
            Runnable expire=()->{
                lockAccount(candidate.getUserId());
                meterStorageChange(candidate.getUserId());
                var row=repository.findById(candidate.getId()).orElse(null);
                if(row==null || !java.util.Objects.equals(row.getStatus(),candidate.getStatus()))return;
                if(row.getStoragePath()!=null) {
                    deleteMeteredBlob(row.getStoragePath());
                    if(postpaidQuota!=null && postpaidQuota.postpaidEnabled() && blobStore.exists(row.getStoragePath()))return;
                    row.setStoragePath(null);
                }
                row.setStatus(STATUS_EXPIRED);row.setUpdatedAt(LocalDateTime.now());repository.save(row);
            };
            if(cloudTransactions!=null)new org.springframework.transaction.support.TransactionTemplate(cloudTransactions).executeWithoutResult(status->expire.run());
            else expire.run();
            count++;
        }
        return count;
    }

    /** 已扣未退的行统一重试一次：覆盖 TTL 刚过期的行，也覆盖 fail/cancel 时退款失败留下的行。 */
    private void retryPendingRefunds() {
        List<MobileTransferRequest> pending = repository.findByStatusInAndChargedCreditsIsNotNullAndRefundedAtIsNull(
                List.of(STATUS_EXPIRED, STATUS_FAILED));
        pending.forEach(this::refundClosed);
    }

    /** 已经提交成终态的行：退款，成功才记下时间。只写这一列，不拿读到的旧行盖掉别处刚写的。 */
    private void refundClosed(MobileTransferRequest row) {
        tryRefund(row);
        if (row.getRefundedAt() != null) repository.markRefunded(row.getId(), row.getRefundedAt());
    }

    // ==================== 内部 ====================

    /**
     * 新命令行建好后按一次门铃（dev-board#719），叫 B 立刻来取，不用干等 60 秒轮询。
     * 按不响（B 离线、旧版桌面端没有门铃流、写失败）一律无害：B 的 60 秒轮询照旧兜底，
     * 所以门铃的任何失败都不许挡住建行——行已经落库、费也已经扣了。
     */
    private void nudgeDesktop(Long userId, String deviceId) {
        if (userId == null || deviceId == null) return;
        try {
            desktopStream.nudge(userId, deviceId, "transfer");
        } catch (RuntimeException e) {
            log.debug("门铃通知失败（不影响建行）：{}", e.getClass().getSimpleName());
        }
    }

    /** 建行结果：{@code created} 为假表示并发撞了唯一约束、拿回的是对方已提交的那一行。 */
    private record SavedRow(MobileTransferRequest row, boolean created) {}

    private SavedRow saveOrIdempotent(Long userId, String requestId, MobileTransferRequest row) {
        try {
            return new SavedRow(repository.save(row), true);
        } catch (DataIntegrityViolationException e) {
            return new SavedRow(repository.findByUserIdAndRequestId(userId, requestId).orElseThrow(() -> e), false);
        }
    }

    private MobileTransferRequest owned(Long userId, Long id) {
        MobileTransferRequest row = repository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException(LangText.of("传输请求不存在", "Transfer request not found")));
        if (!row.getUserId().equals(userId)) {
            throw new IllegalArgumentException(LangText.of("无权访问该传输请求", "You do not have access to this transfer request"));
        }
        return row;
    }

    private void requireOnline(Long userId, String deviceId) {
        if (!relayStore.isDeviceOnline(userId, deviceId)) {
            throw new IllegalArgumentException(LangText.of(
                    "对方设备不在线，待其开机联网后再试", "The other device is offline. Please try again once it is online."));
        }
    }

    private void requireSizeLimit(long size) {
        if (size > MAX_TRANSFER_BYTES) {
            throw new IllegalArgumentException(LangText.of(
                    "单次传输文件不能超过 200MB", "A single transfer cannot exceed 200MB"));
        }
    }

    /** 配额共池：媒体中转 + 跨设备传输两表的未投递 blob 之和，与 MobileRelayStoreService 同一份 200MB。 */
    private void checkQuota(Long userId, long declaredSize) {
        long used = mediaInboxRepository.sumPendingBytes(userId) + repository.sumPendingBytes(userId);
        if (used + Math.max(0, declaredSize) > MobileRelayStoreService.QUOTA_BYTES) {
            throw new IllegalArgumentException(LangText.branded(
                    "云端临时中转空间已满（200MB）：请在桌面端打开 [[brand]] 收取已上传的文件后重试",
                    "Cloud relay storage is full (200MB). Open [[brand]] on your desktop to collect pending items, then retry."));
        }
    }

    private String requireAccountId(Long userId) {
        return accountBindingRepository.findByUserId(userId)
                .map(AccountBinding::getExternalAccountId)
                .orElseThrow(() -> new IllegalArgumentException(LangText.of(
                        "该账户未与官网账户关联，无法计费", "This account is not linked to a website account; billing is unavailable")));
    }

    private TransferBillingClient.ChargeResult charge(Long userId, long bytes, String idempotencyKey, String refId) {
        String accountId = requireAccountId(userId);
        try {
            // bytes 下限 1：理由见 quote()
            return billing.charge(accountId, Math.max(1, bytes), idempotencyKey, refId);
        } catch (TransferBillingClient.TransferBillingException e) {
            throw translate(e);
        }
    }

    /** 退款：已扣未退才退；失败只 log.error，refundedAt 留空，靠 TTL 清扫兜底重试。不抛异常。 */
    private void tryRefund(MobileTransferRequest row) {
        if (row.getChargedCredits() == null || row.getRefundedAt() != null) return;
        Optional<AccountBinding> binding = accountBindingRepository.findByUserId(row.getUserId());
        if (binding.isEmpty()) {
            log.error("跨设备传输退款失败：账户未绑定官网账户，requestId={}", row.getRequestId());
            return;
        }
        try {
            billing.refund(binding.get().getExternalAccountId(), row.getChargeLedgerId(), "xferrf-" + row.getRequestId());
            row.setRefundedAt(LocalDateTime.now());
        } catch (Exception e) {
            log.error("跨设备传输退款失败（下轮清扫兜底重试）: requestId={}, err={}", row.getRequestId(), e.toString());
        }
    }

    /** push() 里配额检查失败后的即时补退——这笔从未落库成行，不走 tryRefund(row) 那条路径。 */
    private void refundChargeQuietly(Long userId, String ledgerId, String requestId) {
        if (ledgerId == null) return;
        Optional<AccountBinding> binding = accountBindingRepository.findByUserId(userId);
        if (binding.isEmpty()) {
            log.error("跨设备传输：配额检查失败后无法回退扣费（账户未绑定）: requestId={}", requestId);
            return;
        }
        try {
            billing.refund(binding.get().getExternalAccountId(), ledgerId, "xferrf-" + requestId);
        } catch (Exception e) {
            log.error("跨设备传输：配额检查失败后回退扣费也失败（需要人工介入）: requestId={}, err={}", requestId, e.toString());
        }
    }

    private IllegalArgumentException translate(TransferBillingClient.TransferBillingException e) {
        return switch (e.getKind()) {
            case DISABLED -> new IllegalArgumentException(e.getMessage());
            case UNAVAILABLE -> new IllegalArgumentException(e.getMessage());
            case NO_CREDITS -> new IllegalArgumentException(com.checkba.service.account.TopUp.text("creditsUsedUp",
                    "账户余额不足，请前往官网充值后重试",
                    "Your balance is insufficient. Top up on the website and try again"));
        };
    }

    private static boolean isTerminal(String status) {
        return STATUS_DONE.equals(status) || STATUS_DELIVERED.equals(status)
                || STATUS_FAILED.equals(status) || STATUS_EXPIRED.equals(status);
    }

    private Map<String, Object> parseListResult(String payloadJson) {
        try {
            JsonNode payload = om.readTree(payloadJson);
            boolean legacy = payload.isArray();
            List<Map<String, Object>> files = om.convertValue(legacy ? payload : payload.get("files"),
                    new TypeReference<List<Map<String, Object>>>() {});
            Integer total = legacy ? (files.size() < MAX_LIST_FILES ? files.size() : null)
                    : (payload.path("totalCount").isNumber() ? payload.path("totalCount").asInt() : null);
            return listResult(files, total);
        } catch (Exception e) {
            log.warn("跨设备传输：LIST payloadJson 解析失败", e);
            return listResult(List.of(), null);
        }
    }

    private Map<String, Object> listResult(List<Map<String, Object>> files, Integer totalCount) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("files", files);
        result.put("count", files.size());
        result.put("totalCount", totalCount);
        result.put("truncated", totalCount == null || totalCount > files.size());
        return result;
    }

    private ProjectFile ensureFolder(Long projectId, Long parentId, String name, Long userId) {
        Optional<ProjectFile> existing = projectFileService.getFilesByParent(projectId, parentId).stream()
                .filter(f -> Boolean.TRUE.equals(f.getIsFolder()) && name.equals(f.getName()))
                .findFirst();
        return existing.orElseGet(() -> projectFileService.createFolder(projectId, parentId, name, userId));
    }

    /** 已 DELIVERED 的幂等回查：只读，不创建文件夹——找不到就是找不到。 */
    private ProjectFile findLandedFile(Long projectId, String dateStr, String landedName) {
        Optional<ProjectFile> root = projectFileService.getFilesByParent(projectId, null).stream()
                .filter(f -> Boolean.TRUE.equals(f.getIsFolder()) && TRANSFER_ROOT_FOLDER.equals(f.getName()))
                .findFirst();
        if (root.isEmpty()) return null;
        Optional<ProjectFile> day = projectFileService.getFilesByParent(projectId, root.get().getId()).stream()
                .filter(f -> Boolean.TRUE.equals(f.getIsFolder()) && dateStr.equals(f.getName()))
                .findFirst();
        if (day.isEmpty()) return null;
        return projectFileService.getFilesByParent(projectId, day.get().getId()).stream()
                .filter(f -> !Boolean.TRUE.equals(f.getIsFolder()) && landedName.equals(f.getName()) && pullId(f) == null)
                .findFirst().orElse(null);
    }

    /** 落盘文件名 = 原名 + requestId 前 8 位：既可读，又是幂等回查的锚点（写法照抄 MobileRelayClientService）。 */
    static String landedFileName(String fileName, String requestId) {
        String n = fileName == null ? "" : fileName.replace('\\', '/');
        n = n.substring(n.lastIndexOf('/') + 1).trim();
        if (n.isEmpty()) n = "file";
        String marker = requestId == null || requestId.length() < 8 ? "00000000" : requestId.substring(0, 8).toLowerCase();
        int dot = n.lastIndexOf('.');
        return dot > 0 ? n.substring(0, dot) + "-" + marker + n.substring(dot) : n + "-" + marker;
    }

    private static String extractExtension(String name) {
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot == name.length() - 1) return null;
        String ext = name.substring(dot + 1).toLowerCase();
        return ext.length() > 32 ? ext.substring(0, 32) : ext;
    }

    private static void requireRequestId(String requestId) {
        if (requestId == null || !REQUEST_ID.matcher(requestId).matches()) {
            throw new IllegalArgumentException(LangText.of("请求标识格式不正确", "Invalid request id format"));
        }
    }

    private static void requireDeviceId(String deviceId) {
        if (deviceId == null || deviceId.isBlank() || deviceId.length() > 64) {
            throw new IllegalArgumentException(LangText.of("缺少设备标识", "Missing device id"));
        }
    }

    private static void requireProjectKey(String projectKey) {
        if (projectKey == null || projectKey.isBlank()) {
            throw new IllegalArgumentException(LangText.of("缺少项目标识", "Missing project key"));
        }
    }

    /** 文件名只留最后一段并去掉路径字符，写法同 MobileRelayStoreService.sanitizeFileName。 */
    private static String sanitizeFileName(String name) {
        String n = name.replace('\\', '/');
        n = n.substring(n.lastIndexOf('/') + 1).trim();
        if (n.isEmpty() || ".".equals(n) || "..".equals(n)) {
            throw new IllegalArgumentException(LangText.of("文件名不合法", "Invalid file name"));
        }
        return truncate(n, 512);
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    private static String truncate(String value, int max) {
        if (value == null) return null;
        return value.length() <= max ? value : value.substring(0, max);
    }
}
