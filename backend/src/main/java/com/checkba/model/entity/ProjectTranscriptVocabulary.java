// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** Local case data, deliberately absent from ProjectFile and cloud manifests. */
@Entity
@Table(name = "project_transcript_vocabulary", uniqueConstraints =
        @UniqueConstraint(name = "uk_transcript_vocabulary_project", columnNames = "project_id"))
@Getter @Setter
public class ProjectTranscriptVocabulary {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @Column(name = "project_id", nullable = false) private Long projectId;
    @JdbcTypeCode(SqlTypes.LONGVARCHAR) @Column(columnDefinition = "TEXT", nullable = false)
    private String termsJson = "[]";
    @Version private long version;
}
