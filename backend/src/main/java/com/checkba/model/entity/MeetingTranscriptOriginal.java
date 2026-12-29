// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Getter;
import org.hibernate.annotations.Immutable;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import java.time.Instant;

/** Local database only: never a project file or a field on the shared meeting DTO. */
@Getter
@Entity
@Immutable
@Table(name = "meeting_transcript_original", uniqueConstraints = @UniqueConstraint(columnNames = {"meeting_id", "attempt_key"}),
        indexes = @Index(name = "idx_transcript_original_project", columnList = "project_id"))
public class MeetingTranscriptOriginal {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @Column(name = "project_id", nullable = false, updatable = false) private Long projectId;
    @Column(name = "meeting_id", nullable = false, updatable = false) private Long meetingId;
    @Column(name = "attempt_key", nullable = false, updatable = false, length = 256) private String attemptKey;
    @Column(nullable = false, updatable = false) private String origin;
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(columnDefinition = "TEXT", nullable = false, updatable = false) private String transcriptJson;
    @Column(updatable = false) private Long audioFileId;
    @Column(updatable = false) private String provider;
    @Column(updatable = false) private String requestedModel;
    @Column(updatable = false) private String audioHash;
    @Column(updatable = false) private Instant generatedAt;
    @Column(nullable = false, updatable = false) private Instant preservedAt;

    protected MeetingTranscriptOriginal() { }

    public static MeetingTranscriptOriginal capture(MeetingRecording meeting, String key, String text, boolean legacy) {
        var original = new MeetingTranscriptOriginal();
        original.projectId = meeting.getProjectId(); original.meetingId = meeting.getId();
        original.audioFileId = meeting.getAudioFileId(); original.attemptKey = key;
        original.origin = legacy ? "LEGACY_STANDARDIZED" : "STANDARDIZED_RESULT";
        original.transcriptJson = text; original.preservedAt = Instant.now();
        // No upstream generation time, model or audio digest was retained. Do not invent them.
        if (!legacy) original.provider = meeting.getGatewayTaskId() != null ? "PLATFORM"
                : meeting.getTingwuTaskId() != null ? "BYOK" : "LOCAL";
        return original;
    }
}
