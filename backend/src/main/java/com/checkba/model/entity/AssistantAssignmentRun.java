// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/** 交办的一次运行，同时也是消息中心里的一条回报（dev-board#2509）。 */
@Entity
@Table(name = "assistant_assignment_run",
        indexes = {
                @Index(name = "idx_assignment_run_status", columnList = "status, queued_at"),
                @Index(name = "idx_assignment_run_user", columnList = "user_id, finished_at")
        },
        uniqueConstraints = @UniqueConstraint(name = "uk_assignment_run_key",
                columnNames = {"assignment_id", "idempotency_key"}))
@Getter @Setter
public class AssistantAssignmentRun {
    public static final String QUEUED = "QUEUED";
    public static final String RUNNING = "RUNNING";
    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String FAILED = "FAILED";
    public static final String PENDING = "PENDING";
    public static final String ACCEPTED = "ACCEPTED";
    public static final String IGNORED = "IGNORED";
    public static final String COST_NONE = "NONE";
    public static final String COST_PENDING = "PENDING";
    public static final String COST_SETTLED = "SETTLED";
    public static final String COST_ESTIMATE = "ESTIMATE";
    /** 这次的用量全部不经 AWD 账户（本机 Ollama 等）：不计入月上限，界面显示「不经 AWD 计费」（dev-board#2509）。 */
    public static final String COST_NOT_BILLED = "NOT_BILLED";
    /**
     * 费用未知的终态（dev-board#2509 复审 2）：交出去了、没有用量记录、网站过了结算窗口（48 小时）仍答不上。
     * 回报写「费用未知」；不再计入月上限，也不再挡住交办。
     */
    public static final String COST_UNKNOWN = "UNKNOWN";

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false) private Long assignmentId;
    @Column(nullable = false) private Long projectId;
    @Column(nullable = false) private Long userId;
    @Column(length = 100, nullable = false) private String idempotencyKey;
    @Column(length = 24, nullable = false) private String triggerType;
    /** JSON：{"files":[{"id":1,"name":"…","uid":"…"}]} 或 {"scheduledFor":"2026-12-18T09:00"} */
    @Column(columnDefinition = "TEXT") private String triggerDetail;
    @Column(length = 16, nullable = false) private String status = QUEUED;
    @Column(length = 32) private String failureCode;
    @Column(columnDefinition = "TEXT") private String failureMessage;
    @Column(length = 64) private String conversationId;
    @Column(length = 64) private String agentRunId;
    /** 这次运行回报块的标签（{@code entry-R-M}），开跑前生成并存下：重启后收尾照样认得（dev-board#2509）。 */
    @Column(length = 40) private String entryTag;
    /** 开跑时因为没有同意而改用的内地模型名；没有换为空。记下来而不是收尾时再算：中途改了同意，说明也要与实际一致（dev-board#2650）。 */
    @Column(length = 128) private String replacedModel;
    @Column(length = 128) private String replacedModelId;
    /** 运行中途换到备用模型时，真正写出结果的模型的显示名；没换过为空。 */
    private String answeredModel;
    /**
     * 这次的费用不再挡住交办（协调方规则，dev-board#2509）：网站 1 小时都没答，或律师在暂停时亲手恢复（接受这次费用未知）。
     * 只管上限闸；结算照常在后台试到 48 小时，算出来就记实数。
     */
    private Boolean costAccepted;
    /** 开跑时这一轮走的是不是平台（AWD 账户）通道（复审 R4 / 协调方规则 5）：是的话，费用永远不会被判成「不经 AWD 计费」。 */
    private Boolean platformDispatch;
    /**
     * 费用不明、已接受时暂记的金额（复审 F1）：第一次计入时按当时上限的五分之一定下来，之后不随上限变——
     * 调高上限才能让暂停的交办恢复。实数到了就不再用它。
     */
    private Long standInMicros;
    @Column(length = 3) private String standInCurrency;
    @Column(length = 1000) private String did;
    @Column(length = 1000) private String needs;
    /** 模型在回报块 {@code <remarks>} 里写给律师看的简短提醒：回报里的「助理说明」，不进文件（可空）。 */
    @Column(columnDefinition = "TEXT") private String remarks;
    /** 这次运行到了单次花费上限，没有读完全部文件（第一级花费闸）；null = 没有。 */
    private Boolean stoppedReadingAtLimit;
    /** 为什么没读完：SPEND（单次花费上限）、ROUNDS（步数上限）、REVIEW（逐份核查到了花费上限）；旧行 null 按 SPEND。 */
    @Column(length = 16) private String stoppedReadingReason;
    @Column(length = 80) private String title;
    private Long outputFileId;
    /** Slice 2（dev-board#2509）：PROPOSE_REVISION 运行落库的 PendingRevision.id（可空；应用或拒绝后行虽删除仍保留关联）。 */
    @Column(name = "pending_revision_id") private Long pendingRevisionId;
    /** Slice 2：PROPOSE_REVISION 运行所针对的现有 Word 文档 ProjectFile.id（可空）。 */
    @Column(name = "target_file_id") private Long targetFileId;
    /** Slice 2：本次运行提出的修订条数（可空；PendingRevision 被接受/拒绝后仍可展示）。 */
    @Column(name = "proposed_edit_count") private Integer proposedEditCount;
    @Column(length = 16, nullable = false) private String decision = PENDING;
    @Column(length = 16, nullable = false) private String costState = COST_NONE;
    /** 花费，单位为 costCurrency 的百万分之一。 */
    private Long costMicros;
    @Column(length = 3) private String costCurrency;
    @Column(nullable = false) private Boolean pausedAssignment = false;
    private LocalDateTime readAt;
    @Column(nullable = false) private LocalDateTime queuedAt;
    private LocalDateTime startedAt;
    private LocalDateTime finishedAt;
}
