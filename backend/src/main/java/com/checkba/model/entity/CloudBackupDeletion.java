// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Data;
import java.time.LocalDateTime;

/**
 * dev-board#3176: why one persistent cloud backup was removed, written in the transaction that marks or removes it.
 * The second copy follows these records only, so bytes that merely disappear never take their copy with them.
 */
@Entity
@Table(name="cloud_backup_deletion", indexes=@Index(name="idx_cloud_backup_deletion_user", columnList="user_id"))
@Data
public class CloudBackupDeletion {
    public enum Reason {
        FILE_DELETED(true), BACKUP_OFF(true), PROJECT_DELETED(true), HISTORY_DELETED(true), ACCOUNT_CLOSED(true), REPLACED(true),
        BILLING_CLEANUP(true),
        /** An upload that never became a backup. */
        UPLOAD_FAILED(false),
        /** Bytes that failed verification, and bytes that were already missing. */
        QUARANTINED(false), MISSING_REPAIR(false),
        /** Marked before these records existed; gone without any record. */
        LEGACY(false), UNEXPLAINED(false);

        private final boolean byOwner;
        Reason(boolean byOwner) { this.byOwner=byOwner; }
        /** Only what the owner or the billing terms decided may remove the second copy too. */
        public boolean byOwner() { return byOwner; }
    }
    @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id;
    @Column(nullable=false) private Long userId;
    /** Null: everything this account had. */
    @Column(length=1024) private String storagePath;
    /** Text, so that a later reason needs no change to a database constraint. */
    @Column(nullable=false,length=32) private String reason;
    @Column(length=64) private String deviceId;
    @Column(length=64) private String projectKey;
    /** REPLACED: where the new bytes are. BILLING_CLEANUP: the cleanup job. */
    @Column(length=1024) private String evidence;
    /** When the original goes for good. */
    private LocalDateTime purgeAfter;
    /** From when the copy may go; null where the reason does not allow it. */
    private LocalDateTime copyDeleteAfter;
    @Column(nullable=false) private LocalDateTime createdAt;
    private LocalDateTime cancelledAt;
    private LocalDateTime copyDeletedAt;

    public Reason getReason() { return Reason.valueOf(reason); }
    public void setReason(Reason value) { reason=value.name(); }
}
