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
import org.hibernate.Length;

import java.time.LocalDateTime;

/**
 * 表格审阅批量操作的撤销快照（dev-board#2557）。
 * 独立落库（不受 PluginDoc 单条目 16 KB 限制），记录每次批量标色 / 归类前受影响 {@code rv:*} 条目的完整前镜像，
 * 支持一键无损撤销。
 */
@Entity
@Table(name = "tabular_batch_snapshot", indexes = {
        @Index(name = "idx_tabular_batch_table", columnList = "plugin_id,project_id,table_id,created_at")
})
@Getter
@Setter
public class TabularBatchSnapshot {

    @Id
    @Column(length = 26, nullable = false)
    private String id;

    @Column(name = "plugin_id", length = 64, nullable = false)
    private String pluginId;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "table_id", length = 64, nullable = false)
    private String tableId;

    @Column(name = "user_id")
    private Long userId;

    /** flag | reclassify */
    @Column(length = 32, nullable = false)
    private String operation;

    @Column(length = 600)
    private String instruction;

    @Column(name = "affected_cells", nullable = false)
    private int affectedCells;

    @Column(name = "affected_rows", nullable = false)
    private int affectedRows;

    @Column(name = "skipped_locked", nullable = false)
    private int skippedLocked;

    @Column(name = "override_locked", nullable = false)
    private boolean overrideLocked;

    /** JSON 对象：entryKey ("rv:<fileId>:<colId>") -> 变更前对象（原先不存在时为 null）。 */
    // No columnDefinition: LONGTEXT does not exist in PostgreSQL, and the table was never created there. By length Hibernate
    // picks text (PostgreSQL), longtext (MySQL) or clob (H2). No @Lob either: PostgreSQL would use an oid.
    @Column(name = "before_json", length = Length.LONG32, nullable = false)
    private String beforeJson;

    @Column(nullable = false)
    private boolean undone;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "undone_at")
    private LocalDateTime undoneAt;
}
