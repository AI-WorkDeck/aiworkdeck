// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.model.entity.lawfirm;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

@Entity
@Table(name = "lawfirm_matter_intake")
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class LawFirmMatterIntake {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(length = 64, unique = true, nullable = false)
    private String intakeNo;

    private Long projectId;

    @Column(length = 64)
    private String projectUid;

    @Column(length = 256, nullable = false)
    private String title;

    @Column(length = 64)
    private String practiceArea;

    private Long applicantUserId;

    @Column(length = 128)
    private String applicantName;

    private Long leadLawyerUserId;

    @Column(length = 128)
    private String leadLawyerName;

    @Column(length = 128)
    private String departmentName;

    @Column(length = 512)
    private String teamMemberNames;

    /** 客户（{@link LawFirmParty} 中 client=true 的行）；旧收案为空，由 LawFirmClientService 按名称/信用代码归集后回填。 */
    private Long clientId;

    @Column(length = 256)
    private String clientName;

    @Column(length = 128)
    private String clientCreditCode;

    @Column(length = 64)
    private String clientRole;

    @Column(length = 256)
    private String counterpartyName;

    @Column(length = 128)
    private String counterpartyCreditCode;

    @Column(columnDefinition = "TEXT")
    private String relatedPartiesJson;

    @Column(length = 64)
    private String feeMode;

    @Builder.Default
    private Long contractAmountCents = 0L;

    @Builder.Default
    private Long disputeTargetCents = 0L;

    @Builder.Default
    private Integer contingencyRateBps = 0;

    @Column(columnDefinition = "TEXT")
    private String feeComplianceWarning;

    @Column(length = 32)
    private String conflictRiskLevel;

    @Column(columnDefinition = "TEXT")
    private String conflictSummary;

    @Column(columnDefinition = "TEXT")
    private String conflictHitsJson;

    @Column(length = 64)
    private String status;

    private Long committeeReviewerId;

    @Column(length = 128)
    private String committeeReviewerName;

    @Column(columnDefinition = "TEXT")
    private String committeeComment;

    @Builder.Default
    private Boolean ethicalWallApplied = false;

    @Builder.Default
    private Boolean clientWaiverUploaded = false;

    @Column(length = 64)
    private String imConversationId;

    /** C19：关联的律所云端利冲记录（LawFirmWorkflow.id）与最近一次取回的云端状态。 */
    @Column(length = 36)
    private String cloudWorkflowId;

    @Column(length = 40)
    private String cloudWorkflowStatus;

    /** 收案时传入的法域（如 CN、US、US-NY），只用于选利冲「法规依据」的口径，不落库（dev-board#2016）。 */
    @Transient
    private String jurisdiction;

    private Instant submittedAt;
    private Instant clearedAt;
    private Instant filedAt;
    private Instant createdAt;
    private Instant updatedAt;
}
