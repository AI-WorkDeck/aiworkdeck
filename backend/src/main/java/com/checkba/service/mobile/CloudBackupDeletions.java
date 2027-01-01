// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.model.entity.*;
import com.checkba.model.entity.CloudBackupDeletion.Reason;
import com.checkba.repository.CloudBackupDeletionRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Predicate;

/** Writes {@link CloudBackupDeletion}. Always inside the caller's transaction: a deletion and its reason commit together. */
@Service
@Transactional(propagation=Propagation.MANDATORY)
public class CloudBackupDeletions {
    /** The copy of a deleted file goes this long before its 30 days end, so that both are gone when they do. */
    static final int COPY_HEAD_START_DAYS=2;
    private final CloudBackupDeletionRepository records;
    public CloudBackupDeletions(CloudBackupDeletionRepository records) { this.records=records; }

    public void file(Reason reason,MobileFileBackup row,String evidence) { files(reason,List.of(row),evidence); }
    public void files(Reason reason,Collection<MobileFileBackup> rows) { files(reason,rows,null); }
    private void files(Reason reason,Collection<MobileFileBackup> rows,String evidence) {
        write(reason,rows.stream().map(row -> record(row.getUserId(),row.getStoragePath(),row.getDeviceId(),row.getProjectKey(),evidence,
                reason==Reason.FILE_DELETED?row.getPurgeAfter():LocalDateTime.now())).toList());
    }
    /** Receipts name no bytes and need no record. */
    public void parts(Reason reason,Collection<MobileVersionObject> rows) { parts(reason,rows,null); }
    public void parts(Reason reason,Collection<MobileVersionObject> rows,String evidence) {
        write(reason,rows.stream().filter(row -> row.getStoragePath()!=null)
                .map(row -> record(row.getUserId(),row.getStoragePath(),row.getDeviceId(),row.getProjectKey(),evidence,LocalDateTime.now())).toList());
    }
    /** Everything the account had, also bytes no row names any more. */
    public void account(Reason reason,Long user) {
        write(reason,List.of(record(user,null,null,null,null,LocalDateTime.now())));
        lostEarlier(reason,user,row -> true);
    }
    /** The owner now deletes a whole scope: that also decides about bytes that were lost or damaged in it before. */
    public void lostEarlier(Reason reason,Long user,String device,String project) {
        lostEarlier(reason,user,row -> device.equals(row.getDeviceId()) && project.equals(row.getProjectKey()));
    }
    private void lostEarlier(Reason reason,Long user,Predicate<CloudBackupDeletion> scope) {
        write(reason,records.findByUserIdAndCancelledAtIsNull(user).stream()
                .filter(row -> !row.getReason().byOwner() && row.getStoragePath()!=null && scope.test(row))
                .map(row -> record(user,row.getStoragePath(),row.getDeviceId(),row.getProjectKey(),null,LocalDateTime.now())).toList());
    }
    /** Support made the file visible again. */
    public void restored(MobileFileBackup row) {
        for (var record:records.findByUserIdAndStoragePathAndCancelledAtIsNull(row.getUserId(),row.getStoragePath()))
            if (record.getReason()==Reason.FILE_DELETED || record.getReason()==Reason.LEGACY) { record.setCancelledAt(LocalDateTime.now());records.save(record); }
    }
    /** The bill was paid before the bytes went. */
    public void withdrawn(Long user,String path,String job) {
        for (var record:records.findByUserIdAndStoragePathAndCancelledAtIsNull(user,path))
            if (record.getReason()==Reason.BILLING_CLEANUP && job.equals(record.getEvidence())) { record.setCancelledAt(LocalDateTime.now());records.save(record); }
    }

    private static CloudBackupDeletion record(Long user,String path,String device,String project,String evidence,LocalDateTime purgeAfter) {
        var row=new CloudBackupDeletion();
        row.setUserId(user);row.setStoragePath(path);row.setDeviceId(device);row.setProjectKey(project);row.setEvidence(evidence);
        row.setPurgeAfter(purgeAfter);row.setCreatedAt(LocalDateTime.now());
        return row;
    }
    /** One record per object and reason; asked again, it takes the newer time. */
    private void write(Reason reason,List<CloudBackupDeletion> rows) {
        if (rows.isEmpty()) return;
        Long user=rows.get(0).getUserId();
        Map<String,CloudBackupDeletion> known=new HashMap<>();
        for (var row:rows.size()==1 && rows.get(0).getStoragePath()!=null
                ? records.findByUserIdAndStoragePathAndCancelledAtIsNull(user,rows.get(0).getStoragePath())
                : records.findByUserIdAndCancelledAtIsNull(user))
            if (row.getReason()==reason) known.put(row.getStoragePath(),row);
        for (var row:rows) {
            var target=known.getOrDefault(row.getStoragePath(),row);
            // An account can switch backup off more than once: the latest time covers what came in between.
            if (target!=row && row.getStoragePath()!=null && reason!=Reason.FILE_DELETED && Objects.equals(target.getEvidence(),row.getEvidence())) continue;
            target.setReason(reason);target.setEvidence(row.getEvidence());target.setPurgeAfter(row.getPurgeAfter());target.setCreatedAt(row.getCreatedAt());
            target.setCopyDeletedAt(null);
            target.setCopyDeleteAfter(!reason.byOwner()?null:reason==Reason.FILE_DELETED?row.getPurgeAfter().minusDays(COPY_HEAD_START_DAYS):row.getPurgeAfter());
            records.save(target);
        }
    }
}
