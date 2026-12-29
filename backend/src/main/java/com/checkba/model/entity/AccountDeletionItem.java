// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import java.time.Instant;

/** Minimal retry coordinates; never content, credentials or raw exception text. */
@Entity
@Table(name = "account_deletion_item", indexes = @Index(name = "idx_deletion_item_job", columnList = "job_id"))
@Getter @Setter
public class AccountDeletionItem {
    @Id @Column(length = 36) private String id;
    @Version private long version;
    @Column(name = "job_id", nullable = false, length = 36) private String jobId;
    @Column(nullable = false, length = 96) private String handlerId;
    @Column(nullable = false, length = 255) private String targetRef;
    @Column(nullable = false, length = 32) private String action;
    @Column(nullable = false, length = 32) private String status = "PLANNED";
    @Column(nullable = false, length = 128) private String basisRef;
    private int attempts;
    private Instant reviewAt;
    private Instant completedAt;
    @Column(length = 64) private String failureKind;
}
