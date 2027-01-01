// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDateTime;

/**
 * Append-only immutable audit event for Tabular Review cells, rows, and table shares (dev-board#2558).
 * Never updated or deleted via user endpoints; never exposed in external shares.
 * They hold case content, so deleting the case deletes them (dev-board#3020).
 */
@Entity
@Table(name = "tabular_audit_event", indexes = {
        @Index(name = "idx_tabular_audit_cell",
                columnList = "plugin_id,project_id,table_ref,file_id,column_id,created_at"),
        @Index(name = "idx_tabular_audit_table",
                columnList = "plugin_id,project_id,table_ref,created_at"),
        @Index(name = "idx_tabular_audit_cursor", columnList = "plugin_id,project_id,table_ref,id")
})
@Getter
@Setter
public class TabularAuditEvent {

    public static final String ACTOR_USER = "USER";
    public static final String ACTOR_AI = "AI";
    public static final String ACTOR_SYSTEM = "SYSTEM";

    public static final String AI_EXTRACTED = "AI_EXTRACTED";
    public static final String AI_RERUN = "AI_RERUN";
    public static final String LAWYER_CONFIRMED = "LAWYER_CONFIRMED";
    public static final String LAWYER_UNCONFIRMED = "LAWYER_UNCONFIRMED";
    public static final String LAWYER_EDITED = "LAWYER_EDITED";
    public static final String CELL_LOCKED = "CELL_LOCKED";
    public static final String CELL_UNLOCKED = "CELL_UNLOCKED";
    public static final String RISK_FLAG_CHANGED = "RISK_FLAG_CHANGED";
    public static final String ASSIGNEE_CHANGED = "ASSIGNEE_CHANGED";
    public static final String COMMENT_ADDED = "COMMENT_ADDED";
    public static final String COMMENT_RESOLVED = "COMMENT_RESOLVED";
    public static final String COMMENT_REOPENED = "COMMENT_REOPENED";
    public static final String SHARE_CREATED = "SHARE_CREATED";
    public static final String SHARE_REVOKED = "SHARE_REVOKED";

    @Id
    @Column(length = 26, updatable = false)
    private String id;

    @Column(name = "plugin_id", length = 64, nullable = false, updatable = false)
    private String pluginId;

    @Column(name = "project_id", nullable = false, updatable = false)
    private Long projectId;

    @Column(name = "table_ref", length = 64, nullable = false, updatable = false)
    private String tableRef;

    @Column(name = "file_id", updatable = false)
    private Long fileId;

    @Column(name = "column_id", length = 64, updatable = false)
    private String columnId;

    @Column(name = "event_type", length = 32, nullable = false, updatable = false)
    private String eventType;

    @Column(name = "actor_type", length = 16, nullable = false, updatable = false)
    private String actorType;

    @Column(name = "actor_user_id", updatable = false)
    private Long actorUserId;

    @Column(name = "actor_name", length = 128, updatable = false)
    private String actorName;

    @Column(name = "model_name", length = 128, updatable = false)
    private String modelName;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "old_value", columnDefinition = "TEXT", updatable = false)
    private String oldValue;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "new_value", columnDefinition = "TEXT", updatable = false)
    private String newValue;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "detail_json", columnDefinition = "TEXT", updatable = false)
    private String detailJson;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "source_version", length = 128, updatable = false)
    private String sourceVersion;

    @Column(name = "batch_id", length = 64, updatable = false)
    private String batchId;

    @Column(name = "archived_at")
    private LocalDateTime archivedAt;

    @Column(name = "archived_by")
    private Long archivedBy;
}
