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
 * Cell-level threaded comment on a Tabular Review table cell (dev-board#2558).
 * Strictly internal to project team members; never exposed in external shares.
 */
@Entity
@Table(name = "tabular_cell_comment", indexes = {
        @Index(name = "idx_tabular_cell_comment_cell",
                columnList = "plugin_id,project_id,table_ref,file_id,column_id,created_at"),
        @Index(name = "idx_tabular_cell_comment_table",
                columnList = "plugin_id,project_id,table_ref,created_at")
})
@Getter
@Setter
public class TabularCellComment {

    @Id
    @Column(length = 26)
    private String id;

    @Column(name = "plugin_id", length = 64, nullable = false)
    private String pluginId;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "table_ref", length = 64, nullable = false)
    private String tableRef;

    @Column(name = "file_id", nullable = false)
    private Long fileId;

    @Column(name = "column_id", length = 64, nullable = false)
    private String columnId;

    @Column(name = "parent_id", length = 26)
    private String parentId;

    @Column(name = "author_user_id", nullable = false)
    private Long authorUserId;

    @Column(name = "author_name", length = 128)
    private String authorName;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "body", columnDefinition = "TEXT", nullable = false)
    private String body;

    @Column(nullable = false)
    private boolean resolved;

    @Column(name = "resolved_by")
    private Long resolvedBy;

    @Column(name = "resolved_by_name", length = 128)
    private String resolvedByName;

    @Column(name = "resolved_at")
    private LocalDateTime resolvedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;
}
