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
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDateTime;

/**
 * 表里一格的最新机器结果（一文件 × 一列）。律师的确认与改写在插件文档里，运行从不写那一层。
 * seq 在一张表内单调递增，插件按 sinceSeq 增量拉取。长文本列都在代码里限长（MySQL TEXT 64 KB）。
 */
@Entity
@Table(name = "extraction_cell", uniqueConstraints = {
        @UniqueConstraint(name = "uk_extraction_cell", columnNames = {"plugin_id", "project_id", "table_ref", "file_id", "column_id"})
}, indexes = {
        @Index(name = "idx_extraction_cell_seq", columnList = "plugin_id,project_id,table_ref,seq")
})
@Getter
@Setter
public class ExtractionCell {

    public static final String DONE = "done";
    public static final String PENDING = "pending";
    public static final String RUNNING = "running";
    public static final String STALE_PROMPT = "stale_prompt";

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
    @Column(name = "column_id", length = 64, nullable = false)
    private String columnId;

    @Column(name = "run_id", length = 26)
    private String runId;
    @Column(nullable = false)
    private long seq;

    /** done | pending | running | stale_prompt（stale_file 在读取时按文件指纹算，不落库） */
    @Column(length = 16, nullable = false)
    private String status = PENDING;

    /** clause | silent | not_read；还没有结果时为空。 */
    @Column(length = 16)
    private String basis;
    @Column(nullable = false)
    private boolean verified;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "value_json", columnDefinition = "TEXT")
    private String valueJson;
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "quotes_json", columnDefinition = "TEXT")
    private String quotesJson;
    @Column(length = 1200)
    private String detail;
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "looked_json", columnDefinition = "TEXT")
    private String lookedJson;
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "conflict_json", columnDefinition = "TEXT")
    private String conflictJson;
    @Column(name = "failure_json", length = 600)
    private String failureJson;

    @Column(name = "prompt_hash", length = 32)
    private String promptHash;
    @Column(name = "playbook_content_hash", length = 64)
    private String playbookContentHash;
    @Column(name = "playbook_file_id")
    private Long playbookFileId;
    @Column(name = "file_stamp", length = 64)
    private String fileStamp;
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}
