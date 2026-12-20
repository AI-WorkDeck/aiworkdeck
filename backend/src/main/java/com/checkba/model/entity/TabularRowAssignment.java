// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * Per-row lawyer assignment on a Tabular Review table (dev-board#2558).
 * Strictly validated against active non-CLIENT project members.
 */
@Entity
@Table(name = "tabular_row_assignment", uniqueConstraints = {
        @UniqueConstraint(name = "uk_tabular_row_assignment",
                columnNames = {"plugin_id", "project_id", "table_ref", "file_id"})
}, indexes = {
        @Index(name = "idx_tabular_row_assignment_table", columnList = "plugin_id,project_id,table_ref"),
        @Index(name = "idx_tabular_row_assignment_assignee", columnList = "plugin_id,project_id,table_ref,assignee_user_id")
})
@Getter
@Setter
public class TabularRowAssignment {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "plugin_id", length = 64, nullable = false)
    private String pluginId;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "table_ref", length = 64, nullable = false)
    private String tableRef;

    @Column(name = "file_id", nullable = false)
    private Long fileId;

    @Column(name = "assignee_user_id", nullable = false)
    private Long assigneeUserId;

    @Column(name = "assigned_by", nullable = false)
    private Long assignedBy;

    @Column(name = "assigned_at", nullable = false)
    private LocalDateTime assignedAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;
}
