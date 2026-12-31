// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.repository.ProjectFileRepository;
import com.checkba.model.entity.ProjectFile;
import com.checkba.storage.StorageServiceFactory;
import org.springframework.util.StringUtils;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.LangText;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.Map;

/** Persistent cloud storage is distinct from disposable relay storage. */
@Service
public class CloudStorageQuotaService {
    @org.springframework.beans.factory.annotation.Autowired private com.checkba.repository.MobileMediaInboxRepository cloudMedia;
    @org.springframework.beans.factory.annotation.Autowired private com.checkba.repository.MobileTransferRequestRepository cloudTransfers;
    @org.springframework.beans.factory.annotation.Autowired private org.springframework.beans.factory.ObjectProvider<com.checkba.version.ProjectRepoService> cloudRepos;
    @org.springframework.beans.factory.annotation.Autowired private org.springframework.beans.factory.ObjectProvider<com.checkba.version.memory.MemoryRepoService> cloudMemory;
    @org.springframework.beans.factory.annotation.Autowired private com.checkba.repository.MemoryDocumentRepository cloudMemoryDocuments;
    @org.springframework.beans.factory.annotation.Autowired private com.checkba.repository.MemoryDocumentSpaceRepository cloudMemorySpaces;
    @org.springframework.beans.factory.annotation.Autowired private com.checkba.repository.MemoryEntryRepository cloudMemoryEntries;
    @org.springframework.beans.factory.annotation.Autowired private org.springframework.beans.factory.ObjectProvider<com.checkba.service.ProjectMemberService> cloudMembers;
    public static final long RELAY_BYTES = 200L * 1024 * 1024;
    public static final long PRO_BYTES = 3L * 1024 * 1024 * 1024;
    @org.springframework.beans.factory.annotation.Autowired
    private com.checkba.repository.MobileFileBackupRepository mobileBackups;
    @org.springframework.beans.factory.annotation.Autowired
    private com.checkba.repository.MobileVersionObjectRepository versionObjects;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<com.checkba.version.objects.LocalVersionObjectStore> localVersionObjects;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.checkba.version.cloud.ProjectObjectPlanService> objectPlans;

    /**
     * C12 (lane W review): storage keys of the server working-copy files that are copies of a completed free
     * object. They would otherwise count the same free 30 MB again through the ProjectFile rows.
     */
    private java.util.Set<String> freeWorkingCopyKeys(Long projectId, java.util.Map<Long, java.util.Set<String>> cache) {
        if (projectId == null) return java.util.Set.of();
        return cache.computeIfAbsent(projectId, id -> {
            var plans = objectPlans == null ? null : objectPlans.getIfAvailable();
            var repo = cloudRepos == null ? null : cloudRepos.getIfAvailable();
            if (plans == null || repo == null) return java.util.Set.of();
            var shas = plans.completedFreeShas(id);
            if (shas.isEmpty()) return java.util.Set.of();
            java.util.Set<String> keys = new java.util.HashSet<>();
            for (String path : repo.headPathsPointingTo(id, shas)) keys.add("projects/" + id + "/" + path);
            return keys;
        });
    }

    private long freeCompletedBytes(Long projectId) {
        var plans = objectPlans == null ? null : objectPlans.getIfAvailable();
        return plans == null || projectId == null ? 0 : plans.completedFreeBytes(projectId);
    }
    @Value("${storage.postpaid.enabled:false}") private boolean postpaidEnabled;
    @Value("${" + com.checkba.config.RestoreIsolation.PROPERTY + ":false}") private boolean isolated;
    @Value("${storage.postpaid.safety-limit-bytes:107374182400}") private long safetyLimitBytes;
    @org.springframework.beans.factory.annotation.Autowired private org.springframework.beans.factory.ObjectProvider<CloudStorageMeterService> meters;
    private final MobileBillingService billing;
    private final ProjectFileRepository files;
    private final ProjectRepository projects;
    private final UserRepository users;
    private final boolean enabled;
    private final StorageServiceFactory storage;
    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager entityManager;

    public CloudStorageQuotaService(MobileBillingService billing, ProjectFileRepository files,
            ProjectRepository projects, UserRepository users, StorageServiceFactory storage,
            @Value("${storage.subscription-quota.enabled:false}") boolean enabled) {
        this.billing = billing;
        this.files = files;
        this.projects = projects;
        this.users = users;
        this.enabled = enabled;
        this.storage = storage;
    }

    /**
     * About how much one project takes up: its files with the trash, and its version objects. For showing to a person,
     * not for charging. Null when it can't be read just now.
     */
    public Long projectBytes(Long projectId) {
        try {
            long bytes = files.sumStoredSizeByProjectId(projectId);
            var objects = localVersionObjects == null ? null : localVersionObjects.getIfAvailable();
            return objects == null ? bytes : Math.addExact(bytes, Math.max(0, objects.usageBytes(projectId)));
        } catch (java.io.IOException | RuntimeException e) {
            return null;
        }
    }

    public Map<String, Object> usage(Long userId) {
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        try {
            var live = liveAccess(userId);
            result.put("persistentUsedBytes", usedBytes(userId, live != null));
            result.put("persistentQuotaBytes", live != null ? (Boolean.TRUE.equals(live.get("canWrite")) ? safetyLimitBytes : 0) : subscriptionQuota(userId));
        }
        catch (MobileBillingFailureException e) {
            result.put("persistentUsedBytes", usedBytes(userId, false));
            result.put("persistentQuotaBytes", null);
            result.put("persistentQuotaAvailable", false);
        }
        return result;
    }

    public boolean postpaidEnabled() { return postpaidEnabled; }

    /**
     * Live postpaid rules apply only to accounts that accepted the policy. Everyone else keeps exactly the
     * subscription rules they had with the switch off; accepting only adds the postpaid capability.
     * Returns null when the legacy rules apply. An unavailable authority still fails closed.
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> liveAccess(Long userId) {
        if (!postpaidEnabled) return null;
        Map<String, Object> state;
        try { state = cloudState(userId); }
        catch (MobileBillingFailureException e) {
            // No account mapping cannot have accepted the policy: same answer as subscriptionQuota.
            if (e.getKind() == MobileBillingKind.NOT_CONNECTED || e.getKind() == MobileBillingKind.NOT_FOUND
                    || e.getKind() == MobileBillingKind.DISABLED) return null;
            throw e;
        }
        if (!(state.get("billing") instanceof Map<?, ?> money) || !Boolean.TRUE.equals(money.get("accepted"))) return null;
        if (!(state.get("cloudAccess") instanceof Map<?, ?> access)) throw new MobileBillingFailureException(MobileBillingKind.UNAVAILABLE,
                CloudBillingText.get("stateUnavailable"));
        return (Map<String, Object>) access;
    }
    public boolean postpaidFor(Long userId) { return liveAccess(userId) != null; }

    public void resumeCloud(Long userId) { billing.cloudOperation(userId,"resume-cloud",Map.of("policyVersion","2026-11-04")); }
    public Map<String, Object> cloudState(Long userId) { return billing.cloudState(userId); }

    @SuppressWarnings("unchecked")
    public Map<String, Object> cloudAccess(Long userId) {
        Object access = cloudState(userId).get("cloudAccess");
        if (!(access instanceof Map<?, ?>)) throw new MobileBillingFailureException(MobileBillingKind.UNAVAILABLE,
                CloudBillingText.get("stateUnavailable"));
        return (Map<String, Object>) access;
    }
    public void requireCloudWrite(Long userId) {
        var access=liveAccess(userId);
        if(access==null) return;
        if(!Boolean.TRUE.equals(access.get("canWrite"))) throw new IllegalArgumentException(CloudBillingText.get("writesPaused"));
        requireEpoch(access);
    }
    private void requireEpoch(Map<String,Object> access) {
        var attributes=org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        if(attributes instanceof org.springframework.web.context.request.ServletRequestAttributes request) {
            String epoch=request.getRequest().getHeader("X-Cloud-Epoch");
            if(epoch==null || !epoch.equals(String.valueOf(access.get("epoch")))) throw new IllegalArgumentException(CloudBillingText.get("epochChanged"));
        }
    }
    public void storageChanging(Long userId) {
        if(!postpaidEnabled || meters==null) return;
        // dev-board#2715: a server carrying closures out again after a restore can't ask the website. Changes of accounts
        // metered already are noted here and charged for once it can; anyone else gets a first sample then.
        if(isolated ? meters.getObject().isMetered(userId) : postpaidFor(userId)) meters.getObject().changing(userId);
    }
    public boolean canWrite(Long userId) { return can(userId,"canWrite"); }
    public boolean canRead(Long userId) { return can(userId,"canRead"); }
    public boolean canUse(Long userId) { return can(userId,"canUse"); }
    /**
     * dev-board#2265: reading back existing backups never needs a plan; after expiry they stay downloadable
     * (website pricing FAQ). Only an accepted postpaid account can be stopped, by its own frozen state.
     */
    public boolean canReadBackups(Long userId) {
        var access=liveAccess(userId);
        return access==null || Boolean.TRUE.equals(access.get("canRead"));
    }
    /** New backup bytes and metadata do need a plan or accepted postpaid billing, even when they add no bytes. */
    public void requireBackupWrite(Long userId) {
        requireCloudWrite(userId);
        if(!canWrite(userId)) throw new CloudNoSpaceException(CloudBillingText.get("storageLimit"));
    }
    private boolean can(Long userId,String capability) {
        var access=liveAccess(userId);
        return access!=null ? Boolean.TRUE.equals(access.get(capability)) : subscriptionQuota(userId)>0;
    }
    public void appendCloudState(Long userId, Map<String,Object> output) {
        if (postpaidEnabled) try { output.putAll(cloudState(userId)); }
        catch(MobileBillingFailureException unavailable) { output.put("cloudAccess", Map.of(
                "canUse",false,"canWrite",false,"canRead",false,"reason","billing_unavailable")); }
    }
    /** As {@link #appendCloudState}, with cloudAccess.canRead answering for existing backups: every phone app asks it. */
    public void appendBackupState(Long userId, boolean subscribed, Map<String,Object> output) {
        appendCloudState(userId,output);
        boolean known=!postpaidEnabled;
        if(output.get("billing") instanceof Map<?,?> money) {
            if(Boolean.TRUE.equals(money.get("accepted"))) return;
            known=true;
        }
        try { if(!known && !canReadBackups(userId)) return; }
        catch(MobileBillingFailureException unavailable) { return; }
        Map<String,Object> access=new java.util.LinkedHashMap<>(Map.of("canUse",subscribed,"canWrite",subscribed,"reason","subscription"));
        // Not an unavailable authority (that returned above): this account has no cloud billing, so the plan decides.
        if(output.get("cloudAccess") instanceof Map<?,?> current && !"billing_unavailable".equals(current.get("reason"))) current.forEach((key,value)->access.put(String.valueOf(key),value));
        access.put("canRead",true);
        output.put("cloudAccess",access);
    }
    public long persistentQuota(Long userId) {
        var access=liveAccess(userId);
        return access!=null ? (Boolean.TRUE.equals(access.get("canWrite")) ? safetyLimitBytes : 0) : subscriptionQuota(userId);
    }

    public long subscriptionQuota(Long userId) {
        Map<String, Object> subscription;
        try {
            subscription = billing.balance(userId).subscription();
        } catch (MobileBillingFailureException e) {
            if (e.getKind() == MobileBillingKind.NOT_CONNECTED || e.getKind() == MobileBillingKind.NOT_FOUND
                    || e.getKind() == MobileBillingKind.DISABLED) return 0;
            throw e; // An unavailable account service is not evidence of a free account.
        }
        if (subscription == null || !Boolean.TRUE.equals(subscription.get("active"))) return 0;
        try {
            if (!Instant.parse(String.valueOf(subscription.get("expiresAt"))).isAfter(Instant.now())) return 0;
        } catch (RuntimeException e) { return 0; }
        return subscription.get("cloudStorageBytes") instanceof Number n
                ? Math.max(0, Math.min(PRO_BYTES, n.longValue())) : 0;
    }

    public boolean isEnabled() { return enabled; }

    /** Rollback callbacks run after the old lock is released; never delete a replacement's bytes. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public void removeRolledBackFile(Long projectId, String path) {
        var project = projects.findById(projectId);
        if (project.isPresent()) {
            // The owner may have closed their account since; the project row then keeps others out.
            if (users.lockStorageOwner(project.get().getUserId()).isEmpty()) projects.lockForImWrite(projectId);
            if (files.findByProjectId(projectId).stream().anyMatch(file ->
                    path.equals(file.getFilePath()) || path.equals(file.getWpsFileId()))) return;
        }
        storage.getStorageService().delete(path);
    }

    /** Physical bytes outrank editable metadata. Missing live uploads retain their reservation. */
    public long measuredBytes(ProjectFile file) {
        String key = StringUtils.hasText(file.getFilePath()) ? file.getFilePath() : file.getWpsFileId();
        if (StringUtils.hasText(key) && storage.getStorageService().exists(key)) {
            return Math.max(0, storage.getStorageService().getSize(key));
        }
        return Boolean.TRUE.equals(file.getIsDeleted()) ? 0 : Math.max(0, file.getFileSize() == null ? 0 : file.getFileSize());
    }

    public long usedBytes(Long userId) { return usedBytes(userId, postpaidEnabled); }

    /** {@code metered}: the full postpaid occupancy scope; otherwise the subscription-quota scope. */
    public long usedBytes(Long userId, boolean metered) {
        long total = 0;
        java.util.Set<String> seen = new java.util.HashSet<>();
        java.util.Map<Long, java.util.Set<String>> freeCopies = new java.util.HashMap<>();
        for (ProjectFile file : files.findCloudFilesByOwner(userId)) {
            if(metered && !projects.findById(file.getProjectId()).map(p->isBillableProject(p,userId)).orElse(false))continue;
            // A row loaded for authorization before acquiring the lock may still have its old path.
            if (entityManager != null && org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                    && entityManager.contains(file)) entityManager.refresh(file);
            String key = StringUtils.hasText(file.getFilePath()) ? file.getFilePath() : file.getWpsFileId();
            if (StringUtils.hasText(key) && !seen.add(key)) continue;
            if (StringUtils.hasText(key) && freeWorkingCopyKeys(file.getProjectId(), freeCopies).contains(key)) continue; // C12: free
            total = Math.addExact(total, measuredBytes(file));
        }
        if (mobileBackups != null) for (var backup : mobileBackups.findByUserId(userId)) {
            if (backup.isHeld()) continue; // dev-board#3025: kept for recovery only, at our cost
            total = Math.addExact(total, backup.getSize());
        }
        if (versionObjects != null) for (var object : versionObjects.findByUserId(userId)) {
            total = Math.addExact(total, object.getSize());
        }
        if(metered) {
            if(cloudMedia!=null)for(var item:cloudMedia.findByUserId(userId)) if(item.getStoragePath()!=null && seen.add(item.getStoragePath()))
                total=Math.addExact(total,Math.max(0,item.getFileSize()==null?0:item.getFileSize()));
            if(cloudTransfers!=null)for(var item:cloudTransfers.findByUserId(userId)) if(item.getStoragePath()!=null && seen.add(item.getStoragePath()))
                total=Math.addExact(total,Math.max(0,item.getFileSize()==null?0:item.getFileSize()));
        }
        var localObjects = localVersionObjects == null ? null : localVersionObjects.getIfAvailable();
        if (localObjects != null) for (var project : projects.findByUserIdOrderByCreatedAtDesc(userId)) {
            if(metered && !isBillableProject(project,userId))continue;
            try { total = Math.addExact(total, Math.max(0, localObjects.usageBytes(project.getId()) - freeCompletedBytes(project.getId()))); }
            catch (java.io.IOException e) { throw new IllegalStateException("Version object usage unavailable", e); }
        }
        if(metered) {
            var repo=cloudRepos==null?null:cloudRepos.getIfAvailable();var memory=cloudMemory==null?null:cloudMemory.getIfAvailable();
            for(var project:projects.findByUserIdOrderByCreatedAtDesc(userId)) {
                if(!isBillableProject(project,userId))continue;
                if(repo!=null)total=Math.addExact(total,directoryBytes(repo.gitDir(project.getId())));
                if(memory!=null) {
                    String key=com.checkba.version.memory.MemoryRealm.project(project.getId()).repoKey();
                    total=Math.addExact(total,directoryBytes(memory.gitDir(key)));
                }
            }
            if(memory!=null) {
                String key=com.checkba.version.memory.MemoryRealm.user(userId).repoKey();
                total=Math.addExact(total,directoryBytes(memory.gitDir(key)));
            }
        }
        if(metered)total=Math.addExact(total,memoryContentBytes(userId));
        return total;
    }
    private long memoryContentBytes(Long user) {
        if(cloudMemoryDocuments==null || cloudMemorySpaces==null || cloudMemoryEntries==null)return 0;
        long total=0;java.util.Set<String> represented=new java.util.HashSet<>();
        java.util.List<com.checkba.model.entity.MemoryEntry> legacy=new java.util.ArrayList<>(cloudMemoryEntries.findByUserIdAndScopeIn(user,com.checkba.version.memory.MemoryRealm.USER_SCOPES));
        var spaces=new java.util.ArrayList<com.checkba.model.entity.MemoryDocumentSpace>();
        cloudMemorySpaces.findByScopeAndOwnerKey("user",user.toString()).ifPresent(spaces::add);
        for(var project:projects.findByUserIdOrderByCreatedAtDesc(user))if(isBillableProject(project,user)) {
            cloudMemorySpaces.findByScopeAndOwnerKey("project",project.getId().toString()).ifPresent(spaces::add);
            legacy.addAll(cloudMemoryEntries.findByProjectIdOrderByCreatedAtDesc(project.getId()));
        }
        for(var space:spaces)for(var document:cloudMemoryDocuments.findBySpaceIdOrderByPathAsc(space.getId())) {
            total=Math.addExact(total,utf8Bytes(document.getContent()));
            if(document.getSourceMemoryUid()!=null)represented.add(document.getSourceMemoryUid());
        }
        for(var entry:legacy)if(entry.getUid()==null || !represented.contains(entry.getUid()))total=Math.addExact(total,utf8Bytes(entry.getMemoryValue()));
        return total;
    }
    private long utf8Bytes(String content){return content==null?0:content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;}

    private long directoryBytes(java.nio.file.Path root) {
        if(!java.nio.file.Files.exists(root,java.nio.file.LinkOption.NOFOLLOW_LINKS))return 0;
        if(java.nio.file.Files.isSymbolicLink(root))throw new IllegalStateException(CloudBillingText.get("unavailable"));
        try(var paths=java.nio.file.Files.walk(root)) {
            long total=0;
            for(var path:paths.toList()) {
                if(java.nio.file.Files.isSymbolicLink(path))throw new IllegalStateException(CloudBillingText.get("unavailable"));
                if(java.nio.file.Files.isRegularFile(path,java.nio.file.LinkOption.NOFOLLOW_LINKS))total=Math.addExact(total,java.nio.file.Files.size(path));
            }
            return total;
        }catch(java.io.IOException failure){throw new IllegalStateException(CloudBillingText.get("unavailable"),failure);}
    }

    /** Must share the caller's write transaction; refresh occurs after the owner lock, not before it. */
    @Transactional
    public void lockProjectForWrite(Long projectId) {
        if (!enabled) return;
        var project = projects.findById(projectId).orElseThrow(() -> new IllegalArgumentException("Project not found"));
        lockWriteSet(project.getUserId());
        storageChanging(project.getUserId());
    }

    /**
     * dev-board#2701 复审第 6 轮：一个写事务若可能同时持有 {owner, actor} 中的多个账号行，必须先在这里整组按 id 升序锁住，
     * 早于任何别的账号行锁、也早于任何可能走到 MobileBillingService.saveBinding 的计费调用；之后才锁案卷、再复核。
     * 尚未关联统一账户的那几位先在锁外问官网（resolveUnboundAccountId），锁住之后才写绑定，持锁期间不为此出网。
     */
    @Transactional
    public void lockWriteSet(Long owner) { lockWriteSet(java.util.List.of(owner)); }

    /**
     * dev-board#2701 复审第 7 轮：一个外层操作可能为多位 owner 初始化（例如个人空间 + 案卷空间），就把这些 owner
     * 连同当前操作人一次性交进来。集合只在这里取一次、之后不再重算：锁外解析、加锁、写绑定都只针对这同一组 id。
     * 加锁后若请求身份已被撤销或换人，直接拒绝这次写入，不在半途重新解析出另一组。
     */
    @Transactional
    public void lockWriteSet(java.util.Collection<Long> owners) {
        if (!enabled || owners.isEmpty()) return;
        boolean postpaid=postpaidEnabled();
        Long actor=postpaid?currentActor():null;
        var ids=new java.util.TreeSet<Long>(owners);
        if(actor!=null)ids.add(actor);
        var set=java.util.Collections.unmodifiableSortedSet(ids);
        // 同一事务里已整组锁过这些人（外层先锁、内层重入）：不再解析也不再加锁，免得持锁期间为解析失败的人重复出网
        var held=heldWriteUsers();
        if(held!=null && held.containsAll(set))return;
        var resolved=new java.util.LinkedHashMap<Long,String>();
        if(postpaid) for(Long id:set) { String account=billing.resolveUnboundAccountId(id); if(account!=null)resolved.put(id,account); }
        for(Long id:set) {
            var locked=users.lockStorageOwner(id);
            if(locked.isEmpty() && owners.contains(id))throw new IllegalArgumentException("User not found");
        }
        if(postpaid && !java.util.Objects.equals(actor,currentActor()))
            throw new IllegalArgumentException(LangText.of("登录状态已变化，请重新登录后重试","Your sign-in has changed; sign in again and retry"));
        if(held!=null)held.addAll(set);
        resolved.forEach((id,account)->{ if(set.contains(id))billing.bindResolvedAccountId(id,account); });
    }
    /**
     * dev-board#2701 复审第 8 轮 R8-1：本事务已整组锁过一些人时，这组 owner（连同当前操作人）是否超出已锁的集合。
     * 超出就不能在持锁时再补锁（补进来的人 id 可能更小，即逆序），由调用方整笔回滚重来。本事务还没整组锁过任何人时返回 false。
     */
    public boolean extendsHeldWriteSet(java.util.Collection<Long> owners) {
        if (!enabled || owners.isEmpty()) return false;
        if(!org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive())return false;
        @SuppressWarnings("unchecked")
        var held=(java.util.Set<Long>)org.springframework.transaction.support.TransactionSynchronizationManager.getResource(HELD_WRITE_USERS);
        if(held==null || held.isEmpty())return false;
        var ids=new java.util.TreeSet<Long>(owners);
        if(postpaidEnabled()){ Long actor=currentActor(); if(actor!=null)ids.add(actor); }
        return !held.containsAll(ids);
    }
    private static final Object HELD_WRITE_USERS=new Object();
    @SuppressWarnings("unchecked")
    private static java.util.Set<Long> heldWriteUsers() {
        if(!org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive())return null;
        var held=(java.util.Set<Long>)org.springframework.transaction.support.TransactionSynchronizationManager.getResource(HELD_WRITE_USERS);
        if(held!=null)return held;
        var fresh=new java.util.HashSet<Long>();
        org.springframework.transaction.support.TransactionSynchronizationManager.bindResource(HELD_WRITE_USERS,fresh);
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(new org.springframework.transaction.support.TransactionSynchronization() {
            @Override public void suspend() { org.springframework.transaction.support.TransactionSynchronizationManager.unbindResource(HELD_WRITE_USERS); }
            @Override public void resume() { org.springframework.transaction.support.TransactionSynchronizationManager.bindResource(HELD_WRITE_USERS,fresh); }
            @Override public void afterCompletion(int status) { org.springframework.transaction.support.TransactionSynchronizationManager.unbindResourceIfPossible(HELD_WRITE_USERS); }
        });
        return fresh;
    }
    private static Long currentActor() {
        var attributes=org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        if(!(attributes instanceof org.springframework.web.context.request.ServletRequestAttributes request))return null;
        String session=request.getRequest().getHeader("X-Session-Id");
        if(session==null || session.isBlank())session=request.getRequest().getParameter("token");
        return session!=null && !session.isBlank()?com.checkba.controller.AuthController.getUserIdFromSession(session):null;
    }

    @Transactional
    public void lockFileForWrite(ProjectFile file) {
        if (!enabled) return;
        lockProjectForWrite(file.getProjectId());
        if (entityManager != null && entityManager.contains(file)) entityManager.refresh(file);
    }

    /** For deleting: also works once the owner's account is gone, when nobody's storage is measured any more. */
    @Transactional
    public void lockFileForCleanup(ProjectFile file) {
        if (!enabled) return;
        Long owner = projects.findById(file.getProjectId()).map(com.checkba.model.entity.Project::getUserId).orElse(null);
        if (owner == null || users.existsById(owner)) {
            lockFileForWrite(file);
            return;
        }
        projects.lockForImWrite(file.getProjectId());
        if (entityManager != null && entityManager.contains(file)) entityManager.refresh(file);
    }

    /** Replacements only require their actual growth; append always requires every incoming byte. */
    @Transactional
    public void requireFileCapacity(ProjectFile file, long incomingBytes, boolean append) {
        if (!enabled) return;
        if (incomingBytes < 0) throw new IllegalArgumentException("Invalid upload size");
        lockFileForWrite(file);
        requireProjectCapacity(file.getProjectId(), append ? incomingBytes : Math.max(0, incomingBytes - measuredBytes(file)));
    }

    /** Explicit persistent publication, also used by the cloud catalogue. */
    @Transactional
    public void requirePersistentCapacity(Long userId, long additionalBytes) {
        if(additionalBytes<=0 && !postpaidEnabled) return;
        users.lockStorageOwner(userId).orElseThrow(() -> new IllegalArgumentException("User not found"));
        requireCloudWrite(userId);
        storageChanging(userId);
        if(additionalBytes<=0) return;
        checkCapacity(userId, additionalBytes);
    }

    /** Desktop backup uploads: as {@link #requirePersistentCapacity}, but a full plan quota says how to free backup space. */
    @Transactional
    public void requireBackupCapacity(Long userId, long additionalBytes) {
        try {
            requirePersistentCapacity(userId, additionalBytes);
        } catch (CloudQuotaFullException full) {
            throw new CloudQuotaFullException(CloudBillingText.get("backupQuotaFull").replace("{gb}", gigabytes(full.getQuotaBytes())),
                    full.getUsedBytes(), full.getQuotaBytes());
        }
    }

    @Transactional
    public void requireCurrentPersistentUsage(Long userId) {
        users.lockStorageOwner(userId).orElseThrow();requireCloudWrite(userId);checkCapacity(userId,0);
    }

    private void checkCapacity(Long userId, long additionalBytes) {
        boolean live = postpaidFor(userId);
        long quota = persistentQuota(userId);
        long used = usedBytes(userId, live);
        if (used > quota || additionalBytes > quota - used) {
            // dev-board#2240: a full plain subscription quota carries its own reason and figures; the wording
            // stays storageLimit here (web, phone and memory writes) and only the backup endpoints swap in the
            // backup advice (requireBackupCapacity). No plan at all has its own type; the postpaid safety limit has no reason.
            if (!live && quota > 0) throw new CloudQuotaFullException(CloudBillingText.get("storageLimit"), used, quota);
            if (!live) throw new CloudNoSpaceException(CloudBillingText.get("storageLimit"));
            throw new IllegalArgumentException(CloudBillingText.get("storageLimit"));
        }
    }

    /** 3 GiB -> "3", 2.5 GiB -> "2.5". */
    static String gigabytes(long bytes) {
        return java.math.BigDecimal.valueOf(bytes).divide(java.math.BigDecimal.valueOf(1L << 30), 1, java.math.RoundingMode.DOWN)
                .stripTrailingZeros().toPlainString();
    }

    private boolean isBillableProject(com.checkba.model.entity.Project project,Long user) {
        return "PERSONAL".equals(project.getCloudOwnership()) && java.util.Objects.equals(user,project.getCloudBillingOwnerId())
                && java.util.Objects.equals(user,project.getUserId()) && (project.getLocalRoot()==null || project.getLocalRoot().isBlank());
    }
    private Long billingOwnerForWrite(com.checkba.model.entity.Project project) {
        if(!postpaidEnabled() || !postpaidFor(project.getUserId()))return project.getUserId();
        if(!"PERSONAL".equals(project.getCloudOwnership()) || project.getCloudBillingOwnerId()==null
                || !java.util.Objects.equals(project.getUserId(),project.getCloudBillingOwnerId())
                || (project.getLocalRoot()!=null && !project.getLocalRoot().isBlank()))
            throw new IllegalArgumentException(CloudBillingText.get("writesPaused"));
        return project.getCloudBillingOwnerId();
    }

    /** Project charges use the registered owner; ordinary authenticated collaborators fence their own generation. */
    public void requireProjectEpoch(Long projectId) {
        if(!postpaidEnabled())return;
        var before=projects.findById(projectId).orElseThrow(()->new IllegalArgumentException(CloudBillingText.get("writesPaused")));
        lockWriteSet(before.getUserId());
        var project=projects.lockForImWrite(projectId).orElseThrow(()->new IllegalArgumentException(CloudBillingText.get("writesPaused")));
        // A scalar read under the lock: the entity may be the one cached by the unlocked read above.
        if(!java.util.Objects.equals(before.getUserId(),projects.readOwnerId(projectId)))throw new IllegalArgumentException(CloudBillingText.get("writesPaused"));
        if(!postpaidFor(project.getUserId()))return;
        Long owner=billingOwnerForWrite(project), actor=currentActor();
        if(actor!=null && !actor.equals(owner)) {
            if(cloudMembers==null || !cloudMembers.getObject().hasWritePermission(projectId,actor))
                throw new IllegalArgumentException(CloudBillingText.get("writesPaused"));
            requireEpoch(cloudAccess(actor));
        } else requireEpoch(cloudAccess(owner));
    }
    private com.checkba.model.entity.Project lockedWriteProject(Long projectId) {
        var before=projects.findById(projectId).orElseThrow();
        lockWriteSet(before.getUserId());
        Long owner=billingOwnerForWrite(before);
        lockProjectForWrite(projectId);
        var project=postpaidEnabled()?projects.lockForImWrite(projectId).orElseThrow(()->new IllegalArgumentException(CloudBillingText.get("writesPaused"))):before;
        if(postpaidEnabled() && !java.util.Objects.equals(before.getUserId(),projects.readOwnerId(projectId)))throw new IllegalArgumentException(CloudBillingText.get("writesPaused"));
        if(!java.util.Objects.equals(owner,billingOwnerForWrite(project)))throw new IllegalArgumentException(CloudBillingText.get("writesPaused"));
        return project;
    }

    /** Only the official cloud profile applies subscription quotas to ordinary project writes. */
    @Transactional
    public void requireProjectCapacity(Long projectId, long additionalBytes) {
        if (!enabled) return;
        var project=lockedWriteProject(projectId);Long owner=billingOwnerForWrite(project);
        if(postpaidFor(owner)) {if(!canWrite(owner))throw new IllegalArgumentException(CloudBillingText.get("writesPaused"));requireProjectEpoch(projectId);}
        if (additionalBytes <= 0) return;
        checkCapacity(owner, additionalBytes);
    }

    /**
     * 生成耗时文件（如 PPT）前的无锁空间预检：在事务外查余额与已用空间，不占数据库连接与所有者锁；
     * 真正落盘登记时仍走带锁的 {@link #requireProjectCapacity}（dev-board#2706）。
     */
    public void preflightProjectCapacity(Long projectId, long additionalBytes) {
        if (!enabled || projectId == null || additionalBytes <= 0) return;
        var project = projects.findById(projectId).orElse(null);
        if (project == null) return;
        Long owner = billingOwnerForWrite(project);
        if (postpaidFor(owner) && !canWrite(owner)) {
            throw new IllegalArgumentException(CloudBillingText.get("writesPaused"));
        }
        checkCapacity(owner, additionalBytes);
    }

    /** Template materialization has no client-declared size: verify actual bytes before commit. */
    @Transactional
    public void requireCurrentProjectUsage(Long projectId) {
        if (!enabled) return;
        var project=lockedWriteProject(projectId);Long owner=billingOwnerForWrite(project);
        if(postpaidFor(owner)) {if(!canWrite(owner))throw new IllegalArgumentException(CloudBillingText.get("writesPaused"));requireProjectEpoch(projectId);}
        checkCapacity(owner, 0);
    }
}
