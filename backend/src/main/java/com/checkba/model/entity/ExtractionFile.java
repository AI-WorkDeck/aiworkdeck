// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDateTime;

/** 一次抽取运行里一份文件的读取与处理情况（覆盖事实：读了多少、几个窗口、为什么失败）。 */
@Entity
@Table(name = "extraction_file", uniqueConstraints = {
        @UniqueConstraint(name = "uk_extraction_file", columnNames = {"run_id", "file_id"})
})
@Getter
@Setter
public class ExtractionFile {

    public static final String QUEUED = "queued";
    public static final String READING = "reading";
    public static final String READ = "read";
    public static final String RUNNING = "running";
    public static final String DONE = "done";
    public static final String FAILED = "failed";
    public static final String CANCELLED = "cancelled";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "run_id", length = 26, nullable = false)
    private String runId;

    @Column(name = "file_id", nullable = false)
    private Long fileId;

    /** 加入运行时的项目内路径（只用于显示与日志）。 */
    @Column(length = 512)
    private String path;

    @Column(length = 16, nullable = false)
    private String status = QUEUED;

    /** 这份文件要答的列 id（逗号分隔；锁定跳过的列不在内）。最多 50 列 × 64 字。 */
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "column_ids", columnDefinition = "TEXT")
    private String columnIds;

    /** 文件组成员 id 清单（逗号分隔，按主合同→补充协议顺序；单文件行为 null）。 */
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "group_file_ids", columnDefinition = "TEXT")
    private String groupFileIds;

    /** 本行启动时携带的律师修订依赖值覆盖 JSON（供暂停/重启后 resume 恢复）。 */
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "dependency_values_json", columnDefinition = "TEXT")
    private String dependencyValuesJson;

    @Column(name = "chars_total", nullable = false)
    private long charsTotal;

    @Column(name = "chars_read", nullable = false)
    private long charsRead;

    @Column(name = "windows_total", nullable = false)
    private int windowsTotal;

    @Column(name = "windows_done", nullable = false)
    private int windowsDone;

    @Column(name = "fully_read", nullable = false)
    private boolean fullyRead;

    @Column(name = "page_count")
    private Integer pageCount;

    /** no_text_layer | ocr_not_allowed | empty | corrupt | encrypted | too_large | unsupported | model_error | timeout | cancelled | no_permission */
    @Column(name = "failure_class", length = 24)
    private String failureClass;

    @Column(name = "failure_detail", length = 200)
    private String failureDetail;

    @Column(name = "file_stamp", length = 64)
    private String fileStamp;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}
