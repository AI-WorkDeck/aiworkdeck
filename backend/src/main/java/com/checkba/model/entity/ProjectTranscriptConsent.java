// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import java.time.LocalDateTime;

/** User preference only; it is never evidence that a sender or published notice is available. */
@Entity
@Table(name = "project_transcript_consent", uniqueConstraints =
        @UniqueConstraint(name = "uk_transcript_consent_project", columnNames = "project_id"))
@Getter @Setter
public class ProjectTranscriptConsent {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @Column(name = "project_id", nullable = false) private Long projectId;
    @Column(nullable = false) private boolean enabled;
    @Column(length = 100) private String provider;
    @Column(length = 100) private String noticeVersion;
    @Column(length = 100) private String sourceRulesVersion;
    private Long enabledBy;
    private LocalDateTime enabledAt;
    private Long disabledBy;
    private LocalDateTime disabledAt;
    @Version private long version;
}
