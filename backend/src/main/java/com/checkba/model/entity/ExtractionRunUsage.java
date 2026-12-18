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

/** 一次抽取运行记下的每条 token_usage（结算金额从这些行汇总，平台通道异步对账后才有）。 */
@Entity
@Table(name = "extraction_run_usage", indexes = {
        @Index(name = "idx_extraction_run_usage_run", columnList = "run_id")
})
@Getter
@Setter
public class ExtractionRunUsage {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "run_id", length = 26, nullable = false)
    private String runId;

    @Column(name = "token_usage_id", nullable = false)
    private Long tokenUsageId;
}
