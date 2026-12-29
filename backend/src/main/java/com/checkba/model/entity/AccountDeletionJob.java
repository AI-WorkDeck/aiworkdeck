// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import java.time.Instant;

/**
 * No cascade to accounts or projects. {@code AccountDeletionExecutor} works through it when switched on.
 * One row per closed local account and instance; there is no per-record child table (12-29 decision 7).
 * One website event can close several local accounts. userId is required because a unique constraint never matches NULLs.
 */
@Entity
@Table(name = "account_deletion_job", uniqueConstraints = @UniqueConstraint(
        name = "uq_deletion_event_instance_user", columnNames = {"site_id", "instance_id", "event_id", "user_id"}))
@Getter @Setter
public class AccountDeletionJob {
    @Id @Column(length = 36) private String id;
    @Version private long version;
    @Column(name = "site_id", nullable = false, length = 64) private String siteId;
    @Column(name = "instance_id", nullable = false, length = 64) private String instanceId;
    @Column(name = "event_id", nullable = false, length = 128) private String eventId;
    @Column(name = "user_id", nullable = false) private Long userId;
    @Column(length = 128) private String externalAccountId;
    @Column(nullable = false) private Instant requestedAt;
    private Instant closedAt;
    /** When every project this person owned had been decided on; null means the next round still has to do it. */
    private Instant ownershipDecidedAt;
    @Column(nullable = false, length = 32) private String policyVersion;
    @Column(nullable = false, length = 32) private String status = "REGISTERED";
    /** Finished phases, exact target locators and items to retry. Never content, credentials or exception text. */
    @Column(columnDefinition = "TEXT") private String checkpointJson;
    private Instant lastCoveredBackupExpiresAt;
    private Instant identityRemovalDueAt;
    @Column(length = 64) private String failureKind;
}
