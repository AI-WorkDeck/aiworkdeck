// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.scheduling.annotation.Scheduled;
import java.io.*;
import java.security.*;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;

@Service
public class MobileBackupService {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(MobileBackupService.class);
    public static final String CONSENT_VERSION = "2026-10-11";
    /** dev-board#3025: a file the desktop reports as deleted may only be missing on that computer. */
    static final int DELETED_FILE_DAYS=30;
    public static String offlineMessage() { return CloudBillingText.get("backupOffline"); }
    private final UserRepository users;
    private final MobileFileBackupRepository backups;
    private final MobileProjectDirRepository directories;
    private final MobileProjectManifestRepository manifests;
    private final CloudStorageQuotaService quota;
    private final MobileRelayBlobStore blobs;
    private final MobileTransferService transfers;
    private final ObjectMapper mapper;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private MobileVersionObjectService versionObjects;
    @jakarta.persistence.PersistenceContext private jakarta.persistence.EntityManager entityManager;
    @org.springframework.beans.factory.annotation.Autowired private org.springframework.transaction.PlatformTransactionManager transactions;
    public MobileBackupService(UserRepository users, MobileFileBackupRepository backups,
            MobileProjectDirRepository directories, MobileProjectManifestRepository manifests,
            CloudStorageQuotaService quota, MobileRelayBlobStore blobs, MobileTransferService transfers, ObjectMapper mapper) {
        this.users=users; this.backups=backups; this.directories=directories; this.manifests=manifests;
        this.quota=quota; this.blobs=blobs; this.transfers=transfers; this.mapper=mapper;
    }
    private User user(Long id) { return users.findById(id).orElseThrow(() -> new IllegalArgumentException(com.checkba.service.LangText.of("用户不存在", "User not found"))); }
    public boolean enabled(Long id) { return user(id).isFileCloudBackupEnabled(); }
    public boolean eligible(Long id) { return enabled(id) && quota.canReadBackups(id); }
    public Map<String,Object> consent(Long id) { return consentState(id,true); }
    /** Desktops released before dev-board#2265 read any cloudAccess as "terms not accepted"; they get the reply they were built for. */
    public Map<String,Object> consentForEarlierDesktop(Long id) { return consentState(id,false); }
    private Map<String,Object> consentState(Long id,boolean backupRead) {
        User u=user(id);
        Map<String,Object> out=new LinkedHashMap<>();
        out.put("enabled",u.isFileCloudBackupEnabled() && !u.isCloudBackupPaused()); out.put("backupPaused",u.isCloudBackupPaused()); out.put("decided",u.getFileCloudBackupDecidedAt()!=null);
        try { out.put("subscriptionActive",quota.subscriptionQuota(id)>0);out.put("subscriptionAvailable",true); }
        catch (MobileBillingFailureException e) { out.put("subscriptionActive",false);out.put("subscriptionAvailable",false); }
        if(backupRead) quota.appendBackupState(id,Boolean.TRUE.equals(out.get("subscriptionActive")),out);
        else quota.appendCloudState(id,out);
        out.put("consentVersion",CONSENT_VERSION);
        out.put("cleanupPending",backups.findByUserId(id).stream().anyMatch(row -> row.isPendingDeletion() && !row.isHeld())
                || (versionObjects!=null && versionObjects.cleanupPending(id)));
        return out;
    }
    @Transactional
    public Map<String,Object> consent(Long id, boolean enabled, String version) {
        if (!CONSENT_VERSION.equals(version)) throw new IllegalArgumentException(com.checkba.service.LangText.of("请阅读并确认当前文件云端备份说明", "Please review and confirm the current cloud backup notice"));
        User u=users.lockStorageOwner(id).orElseThrow(() -> new IllegalArgumentException(com.checkba.service.LangText.of("用户不存在", "User not found")));
        if(enabled && quota.postpaidFor(id)) {
            var state=quota.cloudAccess(id);
            if(Boolean.TRUE.equals(state.get("frozen"))) throw new IllegalArgumentException(CloudBillingText.get("writesPaused"));
        }
        if (enabled && !quota.canWrite(id)) throw new IllegalArgumentException(CloudBillingText.get("backupEnableBilling"));
        u.setFileCloudBackupEnabled(enabled); u.setCloudBackupPaused(false); u.setFileCloudBackupDecidedAt(LocalDateTime.now());
        u.setFileCloudBackupConsentVersion(version); users.save(u);
        if (!enabled) for (MobileFileBackup row:backups.findByUserId(id)) { row.purgeNow(); backups.save(row); }
        if (!enabled && versionObjects!=null) versionObjects.revoke(id);
        return consent(id);
    }
    private void requirePublication(Long id) {
        quota.requireBackupWrite(id);
        if(user(id).isCloudBackupPaused() || !enabled(id)) throw new IllegalArgumentException(CloudBillingText.get("backupEnableBilling"));
    }
    public void requireEligible(Long id) { if (!eligible(id)) throw new IllegalArgumentException(offlineMessage()); }
    private void requireProject(Long id,String device,String key) {
        if (device==null || device.isBlank() || device.length()>64 || key==null || key.isBlank() || key.length()>64
                || directories.findByUserIdOrderByUpdatedAtDesc(id).stream().noneMatch(d -> device.equals(d.getDeviceId()) && key.equals(d.getProjectKey())))
            throw new IllegalArgumentException(com.checkba.service.LangText.of("项目不存在", "Project not found"));
    }
    public List<Map<String,Object>> list(Long id,String device,String key) {
        if (device==null || device.isBlank()) throw new IllegalArgumentException(com.checkba.service.LangText.of("缺少设备编号", "Missing device id"));
        return backups.findByUserId(id).stream().filter(row -> device.equals(row.getDeviceId()) && (key==null || key.equals(row.getProjectKey())))
                .filter(row -> !row.isPendingDeletion()).map(row -> {
                    var out=entry(row);out.put("backedUpAt",row.getUpdatedAt().atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli());return out;
                }).toList();
    }
    @Transactional
    public void manifest(Long id,String device,String key,List<Map<String,Object>> entries,Integer totalCount) {
        manifest(id,device,key,entries,totalCount,null);
    }
    /** @param sourceUpdatedAt when the desktop read the list; one arriving after a newer one is ignored (dev-board#3198) */
    @Transactional
    public void manifest(Long id,String device,String key,List<Map<String,Object>> entries,Integer totalCount,Instant sourceUpdatedAt) {
        users.lockStorageOwner(id).orElseThrow();requirePublication(id);
        requireEligible(id);requireProject(id,device,key);
        List<Map<String,Object>> clean=new ArrayList<>();
        if (entries!=null) for (Map<String,Object> f:entries.stream().limit(2000).toList()) {
            if (f==null) continue;
            Map<String,Object> e=new LinkedHashMap<>();
            for (String field:List.of("id","name","path")) {
                Object value=f.get(field);
                if (!(value instanceof String) || ((String)value).length()>1024) throw new IllegalArgumentException(com.checkba.service.LangText.of("文件清单格式无效", "Invalid file manifest"));
                e.put(field,value);
            }
            String uid=ProjectCatalogService.validUid(String.valueOf(f.get("uid")));if(uid!=null)e.put("uid",uid);
            e.put("parentId",f.get("parentId")==null ? null : String.valueOf(f.get("parentId")));
            e.put("isFolder",Boolean.TRUE.equals(f.get("isFolder")));
            e.put("size",f.get("size") instanceof Number n ? Math.max(0,n.longValue()) : 0L);clean.add(e);
        }
        // From every entry, not only the listed ones: the phone assistant must not read these copies (dev-board#2801)
        List<String> aiBlocked=new ArrayList<>();
        if (entries!=null) for (Map<String,Object> f:entries) if (f!=null && Boolean.TRUE.equals(f.get("aiBlocked"))) {
            String uid=ProjectCatalogService.validUid(String.valueOf(f.get("uid")));if(uid!=null)aiBlocked.add(uid);
        }
        int total=Math.max(totalCount==null?clean.size():totalCount,entries==null?0:entries.size());
        var row=manifests.findByUserIdAndDeviceIdAndProjectKey(id,device,key).orElseGet(MobileProjectManifest::new);
        Long sourceAt=MobileSourceTime.comparable(sourceUpdatedAt);
        if (MobileSourceTime.isOlder(sourceAt,row.getSourceAt())) return;
        row.setSourceAt(sourceAt);
        row.setUserId(id);row.setDeviceId(device);row.setProjectKey(key);row.setUpdatedAt(LocalDateTime.now());
        try { row.setPayloadJson(mapper.writeValueAsString(Map.of("files",clean,"totalCount",total,"truncated",total>clean.size(),"aiBlocked",aiBlocked))); }
        catch (IOException e) { throw new IllegalStateException(e); }manifests.save(row);
    }
    /** Files the lawyer keeps from the AI, as the desktop last reported them. */
    public Set<String> aiBlockedUids(Long id,String device,String key) {
        Set<String> uids=new HashSet<>();
        try { for (String payload:manifests.payloads(id,device,key)) for (var uid:mapper.readTree(payload).path("aiBlocked")) uids.add(uid.asText()); }
        catch (IOException e) { throw new IllegalStateException(com.checkba.service.LangText.of("文件清单格式无效", "Invalid file manifest"),e); }
        return uids;
    }
    public Map<String,Object> entry(MobileFileBackup row) {
        Map<String,Object> out=new LinkedHashMap<>();
        out.put("id",row.getFileId());out.put("uid",row.getUid());out.put("name",row.getName());out.put("path",row.getPath());
        out.put("parentId",row.getParentId());out.put("isFolder",false);out.put("size",row.getSize());out.put("sha256",row.getSha256());
        out.put("source","backup");out.put("deviceId",row.getDeviceId());out.put("projectKey",row.getProjectKey());out.put("online",true);
        return out;
    }
    @Transactional
    public Map<String,Object> put(Long id,String device,String key,String fileId,String uid,String name,String path,
            String parentId,String sha256,InputStream content,long size) throws IOException {
        return put(id,device,key,fileId,uid,name,path,parentId,sha256,content,size,null);
    }
    /**
     * @param sourceUpdatedAt when the desktop read the file. A copy arriving after a newer one, or after the file was
     *     deleted, is not stored: it would remove the newer bytes from the cloud (dev-board#3198). The newer one is returned.
     */
    @Transactional
    public Map<String,Object> put(Long id,String device,String key,String fileId,String uid,String name,String path,
            String parentId,String sha256,InputStream content,long size,Instant sourceUpdatedAt) throws IOException {
        users.lockStorageOwner(id).orElseThrow(() -> new IllegalArgumentException(com.checkba.service.LangText.of("用户不存在", "User not found")));
        requirePublication(id);
        requireEligible(id);requireProject(id,device,key);MobilePreviewPolicy.requireSupported(name);
        if (fileId==null || fileId.isBlank() || fileId.length()>128 || ProjectCatalogService.validUid(uid)==null
                || name.length()>512 || name.contains("/") || name.contains("\\") || path==null || path.isBlank() || path.length()>1024
                || path.startsWith("/") || Arrays.asList(path.split("/")).contains("..") || (parentId!=null && parentId.length()>128)
                || sha256==null || !sha256.matches("[a-fA-F0-9]{64}") || size<0 || size>MobileTransferService.MAX_TRANSFER_BYTES)
            throw new IllegalArgumentException(com.checkba.service.LangText.of("备份文件信息无效", "Invalid backup metadata"));
        MobileFileBackup row=backups.findByUserIdAndDeviceIdAndProjectKeyAndFileId(id,device,key,fileId).orElseGet(MobileFileBackup::new);
        Long sourceAt=MobileSourceTime.comparable(sourceUpdatedAt);
        if (MobileSourceTime.isOlder(sourceAt,row.getSourceAt())) return entry(row);
        if (sourceAt!=null) for (MobileFileBackup other:backups.findByUserIdAndDeviceIdAndProjectKey(id,device,key))
            if (!Objects.equals(other.getId(),row.getId()) && MobileSourceTime.isOlder(sourceAt,other.getSourceAt())
                    && (replaces(uid,path,sha256,other) || inPlace(path,other))) return entry(other);
        quota.requireBackupCapacity(id,size);
        String old=row.getStoragePath();
        MessageDigest digest;
        try { digest=MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
        MobileRelayBlobStore.StoredBlob saved;
        try { saved=blobs.putPersistent(id,UUID.randomUUID().toString(),new DigestInputStream(content,digest),size); }
        catch (MobileRelayBlobStore.PersistentWriteException e) { discardBlob(id,e.partial());throw e; }
        if (saved.size()!=size || !HexFormat.of().formatHex(digest.digest()).equalsIgnoreCase(sha256)) {
            discardBlob(id,saved);throw new IllegalArgumentException(com.checkba.service.LangText.of("备份文件校验失败", "Backup content hash or size mismatch"));
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCompletion(int status) {
                if (status!=STATUS_COMMITTED) discardBlob(id,saved);
            }
        });
        LocalDateTime now=LocalDateTime.now();
        // dev-board#3025: the same file is back, so its held and restored copies are superseded; never keep two. A current copy at the
        // same place is from before the desktop numbered the file again (its drive was away): the desktop no longer
        // deletes that one, so it goes here, at once if it is the same file and otherwise like a deleted one. The same for a
        // restored copy when another file comes to its place: one path is never listed twice.
        for (MobileFileBackup other:backups.findByUserIdAndDeviceIdAndProjectKey(id,device,key)) {
            if (Objects.equals(other.getId(),row.getId())) continue;
            if (replaces(uid,path,sha256,other)) other.purgeNow();
            else if (inPlace(path,other)) other.hold(now.plusDays(DELETED_FILE_DAYS));
            else continue;
            backups.save(other);
        }
        if (old!=null) {
            // Retain failed deletions for the retry worker; persistent objects have no expiration safety net.
            MobileFileBackup obsolete=new MobileFileBackup();
            obsolete.setUserId(id);obsolete.setDeviceId(device);obsolete.setProjectKey(key);
            obsolete.setFileId("deleted-"+UUID.randomUUID());obsolete.setUid(row.getUid());obsolete.setName(row.getName());
            obsolete.setPath(row.getPath());obsolete.setParentId(row.getParentId());obsolete.setSha256(row.getSha256());
            obsolete.setSize(row.getSize());obsolete.setStoragePath(old);obsolete.setUpdatedAt(now);obsolete.setSourceAt(row.getSourceAt());
            obsolete.setPendingDeletion(row.isPendingDeletion());obsolete.setPurgeAfter(row.getPurgeAfter());
            // A rebuilt local index can hand this file id to another file; the held or restored one keeps its time.
            LocalDateTime keep=row.isHeld()?row.getPurgeAfter()
                    :row.getKeepUntil()!=null && path.equals(row.getPath())?now.plusDays(DELETED_FILE_DAYS):row.getKeepUntil();
            if (keep!=null && keep.isAfter(now) && !supersedes(uid,path,sha256,row)) obsolete.hold(keep); else obsolete.purgeNow();
            backups.save(obsolete);
        }
        row.setUserId(id);row.setDeviceId(device);row.setProjectKey(key);row.setFileId(fileId);row.setUid(uid);
        row.setName(name);row.setPath(path);row.setParentId(parentId);row.setSha256(sha256.toLowerCase(Locale.ROOT));
        row.setSize(saved.size());row.setStoragePath(saved.locator());row.setPendingDeletion(false);row.setPurgeAfter(null);row.setKeepUntil(null);row.setUpdatedAt(now);
        row.setSourceAt(sourceAt);
        backups.save(row);return entry(row);
    }
    private static boolean inPlace(String path,MobileFileBackup other) { return !other.isPendingDeletion() && path.equals(other.getPath()); }
    private static boolean replaces(String uid,String path,String sha256,MobileFileBackup other) {
        return (inPlace(path,other) || other.isHeld() || other.getKeepUntil()!=null) && supersedes(uid,path,sha256,other);
    }
    private static boolean supersedes(String uid,String path,String sha256,MobileFileBackup old) {
        return uid.equals(old.getUid()) || path.equals(old.getPath()) && sha256.equalsIgnoreCase(old.getSha256());
    }
    /**
     * The desktop calls this for every backup its local index no longer has. That also happens when the files are only
     * missing on that computer, so the copy is hidden now and removed after {@link #DELETED_FILE_DAYS} days (dev-board#3025).
     */
    @Transactional
    public void delete(Long id,String device,String key,String fileId) { delete(id,device,key,fileId,null); }
    /**
     * @param sourceUpdatedAt when the desktop decided it. One arriving after a newer copy is refused rather than ignored:
     *     nobody waits for a late request, but a desktop whose clock was set back has to ask again (dev-board#3198).
     */
    @Transactional
    public void delete(Long id,String device,String key,String fileId,Instant sourceUpdatedAt) {
        users.lockStorageOwner(id).orElseThrow(() -> new IllegalArgumentException(com.checkba.service.LangText.of("用户不存在", "User not found")));
        quota.storageChanging(id);
        backups.findByUserIdAndDeviceIdAndProjectKeyAndFileId(id,device,key,fileId).ifPresent(row -> {
            LocalDateTime now=LocalDateTime.now();
            if (row.isPendingDeletion() || row.getKeepUntil()!=null && row.getKeepUntil().isAfter(now)) return;
            Long sourceAt=MobileSourceTime.comparable(sourceUpdatedAt);
            if (MobileSourceTime.isOlder(sourceAt,row.getSourceAt()))
                throw new IllegalArgumentException(com.checkba.service.LangText.of("云端已有更新的备份，未删除", "The cloud has a newer backup; nothing was deleted"));
            row.setSourceAt(sourceAt);row.hold(now.plusDays(DELETED_FILE_DAYS));backups.save(row);
        });
    }
    /** Held copies of one account, by computer and project. No file names: support does not need them. */
    public List<Map<String,Object>> heldDeletions(Long id) {
        Map<List<String>,Map<String,Object>> groups=new LinkedHashMap<>();
        for (MobileFileBackup row:recoverable(id,null,null)) groups.merge(List.of(row.getDeviceId(),row.getProjectKey()),
                new LinkedHashMap<>(Map.of("deviceId",row.getDeviceId(),"projectKey",row.getProjectKey(),"files",1,"bytes",row.getSize(),"removedFrom",row.getPurgeAfter())),
                (a,b) -> { a.put("files",(int)a.get("files")+1);a.put("bytes",(long)a.get("bytes")+(long)b.get("bytes"));
                    if (((LocalDateTime)b.get("removedFrom")).isBefore((LocalDateTime)a.get("removedFrom"))) a.put("removedFrom",b.get("removedFrom"));return a; });
        return List.copyOf(groups.values());
    }
    /** Latest deletion first, so that it is the one restored under its own name. */
    private List<MobileFileBackup> recoverable(Long id,String device,String key) {
        LocalDateTime now=LocalDateTime.now();
        return backups.findByUserId(id).stream().filter(row -> row.isHeld() && row.getPurgeAfter().isAfter(now)
                && (device==null || device.equals(row.getDeviceId())) && (key==null || key.equals(row.getProjectKey())))
                .sorted(Comparator.comparing(MobileFileBackup::getPurgeAfter).reversed()).toList();
    }
    private static List<String> place(MobileFileBackup row) { return List.of(row.getDeviceId(),row.getProjectKey(),row.getPath()); }
    static String numbered(String value,int n,int max) {
        int dot=value.lastIndexOf('.');if (dot<=value.lastIndexOf('/')+1) dot=value.length();
        String end=" ("+n+")"+value.substring(dot);
        return value.substring(0,Math.min(dot,max-end.length()))+end;
    }
    /**
     * Support action: make the held copies visible again. The desktop still lacks the files and asks again within a
     * minute, so its delete is ignored for another {@link #DELETED_FILE_DAYS} days. Restored bytes count as usage again.
     * Where a visible file has the same path by now, the restored one gets a number in its name: neither replaces the other.
     */
    @Transactional
    public Map<String,Object> restoreDeleted(Long id,String device,String key) {
        users.lockStorageOwner(id).orElseThrow(() -> new IllegalArgumentException(com.checkba.service.LangText.of("用户不存在", "User not found")));
        quota.storageChanging(id);
        LocalDateTime keep=LocalDateTime.now().plusDays(DELETED_FILE_DAYS);int files=0,missing=0,renamed=0;long bytes=0;
        Set<List<String>> taken=new HashSet<>();
        for (MobileFileBackup row:backups.findByUserId(id)) if (!row.isPendingDeletion()) taken.add(place(row));
        for (MobileFileBackup row:recoverable(id,device,key)) {
            if (!blobs.exists(row.getStoragePath())) { missing++;continue; }
            String name=row.getName(),path=row.getPath();int n=1;
            while (!taken.add(place(row))) { n++;row.setName(numbered(name,n,512));row.setPath(numbered(path,n,1024)); }
            if (n>1) renamed++;
            row.setPendingDeletion(false);row.setPurgeAfter(null);row.setKeepUntil(keep);backups.save(row);files++;bytes+=row.getSize();
        }
        return Map.of("restoredFiles",files,"restoredBytes",bytes,"renamedFiles",renamed,"missingFiles",missing,"keepUntil",keep);
    }
    private void independentTransaction(Runnable action) {
        if (transactions==null) { action.run();return; } // Pure unit tests have no Spring transaction manager.
        var transaction=new org.springframework.transaction.support.TransactionTemplate(transactions);
        transaction.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.executeWithoutResult(status -> action.run());
    }
    private void discardBlob(Long userId,MobileRelayBlobStore.StoredBlob saved) {
        independentTransaction(() -> {
            // Persist the deletion receipt before touching the object; if deletion is unavailable it remains retryable.
            MobileFileBackup obsolete=new MobileFileBackup();
            obsolete.setUserId(userId);obsolete.setDeviceId("deleted");obsolete.setProjectKey("deleted");
            obsolete.setFileId(UUID.randomUUID().toString());obsolete.setUid(UUID.randomUUID().toString());
            obsolete.setName("discarded");obsolete.setPath("discarded");obsolete.setSha256("0".repeat(64));
            obsolete.setSize(saved.size());obsolete.setStoragePath(saved.locator());obsolete.purgeNow();
            obsolete.setUpdatedAt(LocalDateTime.now());backups.save(obsolete);
            if (deleteConfirmed(saved.locator())) backups.delete(obsolete);
        });
    }
    private boolean deleteConfirmed(String locator) {
        try { blobs.deleteQuietly(locator);return !blobs.exists(locator); }
        catch (RuntimeException e) { log.warn("Persistent backup cleanup deferred; deletion receipt retained",e);return false; }
    }
    @Scheduled(fixedDelay=60000)
    public void cleanDeleted() {
        for (MobileFileBackup candidate:backups.findDueForDeletion(LocalDateTime.now())) independentTransaction(() -> {
            users.lockStorageOwner(candidate.getUserId()); // Deleted accounts still need physical deletion retries.
            MobileFileBackup current=backups.findById(candidate.getId()).orElse(null);
            if (current!=null && entityManager!=null) entityManager.refresh(current);
            LocalDateTime now=LocalDateTime.now();
            if (current==null || !current.isPendingDeletion() || current.getPurgeAfter()!=null && current.getPurgeAfter().isAfter(now)) return;
            quota.storageChanging(current.getUserId());
            if (current.getPurgeAfter()==null) {
                if (deletedByDesktop(current)) { current.hold(now.plusDays(DELETED_FILE_DAYS));backups.save(current);return; }
                current.purgeNow();backups.save(current); // Decided once: a retry after a storage failure must not decide again.
            }
            if (deleteConfirmed(current.getStoragePath())) backups.delete(current);
        });
    }
    /**
     * Rows marked before {@code purgeAfter} existed: replaced or failed uploads, closed accounts, switched-off backup and
     * deleted projects go at once. Anything less certain is held, because a wrong deletion cannot be undone.
     */
    private boolean deletedByDesktop(MobileFileBackup row) {
        return !"deleted".equals(row.getDeviceId()) && !row.getFileId().startsWith("deleted-")
                && users.findById(row.getUserId()).filter(User::isFileCloudBackupEnabled).isPresent() && !projectDeleted(row);
    }
    /** Deleting a project removes its directory entry and its file list together; a project that is only unlisted keeps the file list. */
    private boolean projectDeleted(MobileFileBackup row) {
        return directories.findByUserIdAndDeviceId(row.getUserId(),row.getDeviceId()).stream().noneMatch(d -> row.getProjectKey().equals(d.getProjectKey()))
                && manifests.findByUserIdAndDeviceIdAndProjectKey(row.getUserId(),row.getDeviceId(),row.getProjectKey()).isEmpty();
    }
    public ProjectCatalogService.Content content(Long id,String device,String key,String uid) throws IOException {
        requireEligible(id);requireProject(id,device,key);
        MobileFileBackup row=backups.findByUserIdAndDeviceIdAndProjectKey(id,device,key).stream()
                .filter(f -> !f.isPendingDeletion() && uid.equals(f.getUid())).findFirst()
                .orElseThrow(() -> new IllegalArgumentException(offlineMessage()));
        MobilePreviewPolicy.requireSupported(row.getName());
        return new ProjectCatalogService.Content(blobs.open(row.getStoragePath()),row.getSize());
    }
    public MobileTransferRequest pull(Long id,String device,String key,String fileId,String requestId) {
        requireProject(id,device,key);
        var snapshot=manifests.findByUserIdAndDeviceIdAndProjectKey(id,device,key)
                .orElseThrow(() -> new IllegalArgumentException(com.checkba.service.LangText.of("请先刷新桌面文件列表", "Refresh the desktop file list first")));
        try {
            for (var file:mapper.readTree(snapshot.getPayloadJson()).path("files")) {
                if (!fileId.equals(file.path("id").asText())) continue;
                if (file.path("isFolder").asBoolean()) throw new IllegalArgumentException(MobilePreviewPolicy.unsupported());
                String name=file.path("name").asText();MobilePreviewPolicy.requireSupported(name);
                return transfers.pull(id,device,key,fileId,name,file.path("size").asLong(),requestId,true);
            }
        } catch (IOException e) { throw new IllegalStateException(com.checkba.service.LangText.of("文件清单格式无效", "Invalid file manifest"),e); }
        throw new IllegalArgumentException(com.checkba.service.LangText.of("请先刷新桌面文件列表", "Refresh the desktop file list first"));
    }
}
