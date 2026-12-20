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
 * Reusable Tabular Review table template (dev-board#2574, P2-2).
 * Scoped either to a single project ({@code project}) or shared across projects accessible to the team ({@code team}).
 */
@Entity
@Table(name = "tabular_template", indexes = {
        @Index(name = "idx_tabular_template_plugin_project", columnList = "plugin_id,project_id"),
        @Index(name = "idx_tabular_template_plugin_scope", columnList = "plugin_id,scope"),
        @Index(name = "idx_tabular_template_creator", columnList = "created_by")
})
@Getter
@Setter
public class TabularTemplate {

    public static final String SCOPE_PROJECT = "project";
    public static final String SCOPE_TEAM = "team";

    @Id
    @Column(length = 26, nullable = false)
    private String id;

    @Column(name = "plugin_id", length = 64, nullable = false)
    private String pluginId;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    /** {@code project} (current project only) or {@code team} (reusable across team-accessible projects). */
    @Column(length = 16, nullable = false)
    private String scope = SCOPE_TEAM;

    @Column(length = 120, nullable = false)
    private String name;

    @Column(length = 500)
    private String description;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "table_instructions", columnDefinition = "TEXT")
    private String tableInstructions;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "columns_json", columnDefinition = "TEXT", nullable = false)
    private String columnsJson;

    @Column(name = "created_by", nullable = false)
    private Long createdBy;

    @Column(name = "created_by_name", length = 128)
    private String createdByName;

    @Column(name = "updated_by", nullable = false)
    private Long updatedBy;

    @Column(name = "updated_by_name", length = 128)
    private String updatedByName;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;
}
