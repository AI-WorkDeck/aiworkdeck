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
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * 一次抽取运行的一列问题（一列一行：30 列的问题、说明与选项合起来会超过 MySQL TEXT 的 64 KB，
 * 一列最多约 5,000 字，单行放得下）。
 */
@Entity
@Table(name = "extraction_run_column", indexes = {
        @Index(name = "idx_extraction_run_column_run", columnList = "run_id")
})
@Getter
@Setter
public class ExtractionRunColumn {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "run_id", length = 26, nullable = false)
    private String runId;

    @Column(name = "column_id", length = 64, nullable = false)
    private String columnId;

    @Column(nullable = false)
    private int position;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "spec_json", columnDefinition = "TEXT")
    private String specJson;
}
