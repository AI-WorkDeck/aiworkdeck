// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Data;

import java.time.Instant;

/**
 * A project's owner asks one colleague to take it over (dev-board#2715). Holds numbers only, no names. The project row's
 * lock keeps it to one open request per project; ended ones are deleted half a year later.
 */
@Entity
@Data
@Table(name = "project_handover_request", indexes = {
        @Index(name = "idx_project_handover_request_project", columnList = "project_id"),
        @Index(name = "idx_project_handover_request_to", columnList = "to_user_id")})
public class ProjectHandoverRequest {
    public static final String PENDING = "PENDING", ACCEPTED = "ACCEPTED", DECLINED = "DECLINED", CANCELLED = "CANCELLED", EXPIRED = "EXPIRED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(name = "project_id", nullable = false)
    private Long projectId;
    /** Tells the project from a later one with the same number. */
    @Column(name = "project_uid", length = 64)
    private String projectUid;
    @Column(name = "from_user_id", nullable = false)
    private Long fromUserId;
    @Column(name = "to_user_id", nullable = false)
    private Long toUserId;
    /** The project's owner revision when it was sent; any other change of owner ends the request. */
    @Column(name = "expected_revision", nullable = false)
    private Long expectedRevision;
    @Column(nullable = false, length = 16)
    private String state;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;
    /** When it was answered or withdrawn; empty for one that ran out. */
    @Column(name = "decided_at")
    private Instant decidedAt;

    public boolean openAt(Instant now) { return PENDING.equals(state) && expiresAt.isAfter(now); }
}
