// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 交办（dev-board#2509）：律师在项目对话里交给 AI 助手的一件长期任务。
 * 契约见 docs/superpowers/specs/2026-12-18-assistant-assignments-design.md。
 */
@Entity
@Table(name = "assistant_assignment", indexes = {
        @Index(name = "idx_assignment_project_user", columnList = "project_id, user_id"),
        @Index(name = "idx_assignment_state_trigger", columnList = "state, trigger_type"),
        @Index(name = "idx_assignment_assistant", columnList = "assistant_id")
})
@Getter @Setter
public class AssistantAssignment {
    public static final String NEW_FILE = "NEW_FILE";
    public static final String SCHEDULE = "SCHEDULE";
    /** Slice 2（dev-board#2509）：按目标日期提前 N 天触发（显式日期或已有项目日程）。 */
    public static final String DATE_APPROACHING = "DATE_APPROACHING";
    public static final String DAILY = "DAILY";
    public static final String WEEKLY = "WEEKLY";
    public static final String ACTIVE = "ACTIVE";
    public static final String PAUSED = "PAUSED";
    /** 一次性日期临近交办在触发完成（或过期）后的终态，不再重复触发。 */
    public static final String COMPLETED = "COMPLETED";
    public static final String DELETED = "DELETED";
    /** 产出方式：NEW_DRAFT 存为新草稿文件（默认，null 等同）；PROPOSE_REVISION 以待审修订建议呈现。 */
    public static final String OUTPUT_NEW_DRAFT = "NEW_DRAFT";
    public static final String OUTPUT_PROPOSE_REVISION = "PROPOSE_REVISION";

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false) private Long projectId;
    /** 创建人：运行时用他的身份与可见范围，也只有他看得到。 */
    @Column(nullable = false) private Long userId;
    /** 归属的助理 {@link UserAssistant}（dev-board#2588）。旧行为空，由 AssistantService.ensureDefault 归到默认助理。 */
    @Column(name = "assistant_id") private Long assistantId;
    @Column(length = 80, nullable = false) private String title;
    @Column(columnDefinition = "TEXT", nullable = false) private String instruction;
    @Column(length = 24, nullable = false) private String triggerType;
    @Column(length = 16) private String frequency;
    /** 1–7，周一为 1。 */
    private Integer dayOfWeek;
    /** HH:mm，按本机时区。 */
    @Column(length = 5) private String timeOfDay;
    /** DATE_APPROACHING：目标日期（本地墙钟日期）；旧行可空。 */
    @Column(name = "target_date") private LocalDate targetDate;
    /** DATE_APPROACHING：提前几天触发（0–365）；旧行可空。 */
    @Column(name = "lead_days") private Integer leadDays;
    /** DATE_APPROACHING：目标日期简短名称（如“开庭”“举证期限”）；可空。 */
    @Column(name = "target_label", length = 80) private String targetLabel;
    /** DATE_APPROACHING：关联的已有项目日程 ProjectTask.id（可空；有值时同步日期变更）。 */
    @Column(name = "source_task_id") private Long sourceTaskId;
    /** 产出方式：NEW_DRAFT（null 等同）或 PROPOSE_REVISION。 */
    @Column(name = "output_mode", length = 24) private String outputMode;
    private LocalDateTime nextFireAt;

    public boolean isProposeRevision() {
        return OUTPUT_PROPOSE_REVISION.equals(outputMode);
    }
    @Column(length = 16, nullable = false) private String state = ACTIVE;
    /** USER / CAP / COST_UNKNOWN / NO_BALANCE / NOT_SIGNED_IN / NO_ACCESS / NO_OWNER / ACCOUNT_CLOSED / MODEL_GONE */
    @Column(length = 16) private String pausedReason;
    /** 暂停的时刻：CAP 暂停据此判断「已到下个月」自动恢复。 */
    private LocalDateTime pausedAt;
    @Column(nullable = false) private Long capCents;
    @Column(length = 3, nullable = false) private String capCurrency;
    @Column(length = 128) private String modelId;
    @Column(length = 16) private String appLanguage;
    @Column(length = 64) private String sourceConversationId;
    @Column(nullable = false) private LocalDateTime activatedAt;
    /**
     * 新文件水位（dev-board#2509）：设立时项目里最大的文件行 id，之后 id 更大的行才算新文件。
     * 按行号不按时间，系统时钟回拨后进来的文件照样触发。旧行为 null 时退回按 activatedAt 比较。
     */
    private Long fileWatermark;
    /**
     * 引擎这一步（定时入队 / 扫描新文件）连续出错的次数（复审 15 F15-2）；成功一次清空，律师恢复时清空。
     * 存在行上：重启不会悄悄归零。到 {@code AssignmentEngine.STEP_FAILURE_LIMIT} 次就以 ERROR 暂停。
     */
    private Integer failureCount;
    /** 出错后下一次再试的时间（退避）；null = 照常每轮都试。 */
    private LocalDateTime failureRetryAt;
    @Column(nullable = false) private LocalDateTime createdAt;
    @Column(nullable = false) private LocalDateTime updatedAt;
    /** 乐观锁版本号（复审 N3）：每次写加一；ddl-auto 补列时旧行默认 0，查询里也按 coalesce(null, 0)。 */
    @Column(columnDefinition = "bigint default 0") private Long version = 0L;
}
