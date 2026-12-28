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

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 一次服务端抽取运行（dev-board#2506，PLUGIN_SPEC §8.4 extract.*）。宿主读全文、分窗口问模型、
 * 逐字核验引文、按文件合并；结果写 {@link ExtractionCell}。发起人付费。
 *
 * <p>状态：queued → reading → (awaiting_confirmation) → running → done | partial | cancelled | interrupted | failed。
 * 后端重启时进行中的运行记为 interrupted（不是 failed），只有用户点「继续」才接着跑。
 */
@Entity
@Table(name = "extraction_run", indexes = {
        @Index(name = "idx_extraction_run_table", columnList = "plugin_id,project_id,table_ref"),
        @Index(name = "idx_extraction_run_status", columnList = "status"),
        @Index(name = "idx_extraction_run_user", columnList = "user_id,status")
})
@Getter
@Setter
public class ExtractionRun {

    public static final String QUEUED = "queued";
    public static final String READING = "reading";
    public static final String AWAITING_CONFIRMATION = "awaiting_confirmation";
    public static final String RUNNING = "running";
    public static final String DONE = "done";
    public static final String PARTIAL = "partial";
    public static final String CANCELLED = "cancelled";
    public static final String INTERRUPTED = "interrupted";
    public static final String FAILED = "failed";

    @Id
    @Column(length = 26, nullable = false)
    private String id;

    @Column(name = "plugin_id", length = 64, nullable = false)
    private String pluginId;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    /** 表的文档 id（plugin_doc.id）。 */
    @Column(name = "table_ref", length = 64, nullable = false)
    private String tableRef;

    /** 发起人，也是付费人。 */
    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(length = 24, nullable = false)
    private String status = QUEUED;

    @Column(length = 16)
    private String language;

    /** 可选全表审阅指令（买卖方立场、重要性阈值、截至日期等，dev-board#2574）。 */
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "table_instructions", columnDefinition = "TEXT")
    private String tableInstructions;

    @Column(name = "model_id", length = 128)
    private String modelId;

    /** 列 id 清单（逗号分隔）；每列的问题全文在 extraction_run_column，每份文件要答哪些列在 extraction_file.column_ids。 */
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "columns_json", columnDefinition = "TEXT")
    private String columnsJson;

    /** 范围摘要 {files, columns, skipped}（明细在 extraction_file，免得超过 MySQL TEXT 上限）。 */
    @Column(name = "scope_json", length = 512)
    private String scopeJson;

    @Column(name = "files_total", nullable = false)
    private int filesTotal;
    @Column(name = "files_read", nullable = false)
    private int filesRead;
    @Column(name = "files_partial", nullable = false)
    private int filesPartial;
    @Column(name = "files_failed", nullable = false)
    private int filesFailed;
    @Column(name = "files_done", nullable = false)
    private int filesDone;
    @Column(name = "cells_total", nullable = false)
    private int cellsTotal;
    @Column(name = "cells_done", nullable = false)
    private int cellsDone;
    @Column(nullable = false)
    private int calls;
    @Column(name = "tokens_in", nullable = false)
    private long tokensIn;
    @Column(name = "tokens_out", nullable = false)
    private long tokensOut;

    @Column(name = "model_retries")
    private Integer modelRetries = 0;
    @Column(name = "rate_limit_errors")
    private Integer rateLimitErrors = 0;

    @Column(name = "estimate_calls", nullable = false)
    private int estimateCalls;
    @Column(name = "estimate_windows", nullable = false)
    private int estimateWindows;
    /** 预估费用（钱包币种的最小单位，可带小数），见 ExtractionCostService。 */
    @Column(name = "estimate_cents", precision = 18, scale = 4)
    private BigDecimal estimateCents;
    @Column(name = "settled_cents", precision = 18, scale = 4)
    private BigDecimal settledCents;
    @Column(length = 8)
    private String currency;
    /** platform | byok | own（用户自己的 AI 账户，不报金额） */
    @Column(length = 16)
    private String channel;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
    @Column(name = "confirmed_at")
    private LocalDateTime confirmedAt;
    @Column(name = "finished_at")
    private LocalDateTime finishedAt;
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @Column(length = 500)
    private String error;

    public boolean isActive() {
        return QUEUED.equals(status) || READING.equals(status) || AWAITING_CONFIRMATION.equals(status)
                || RUNNING.equals(status);
    }
}
