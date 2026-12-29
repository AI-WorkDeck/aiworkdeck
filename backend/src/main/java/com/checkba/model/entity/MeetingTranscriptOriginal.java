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
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @Column(name = "project_id", nullable = false, updatable = false) private Long projectId;
    @Column(name = "meeting_id", nullable = false, updatable = false) private Long meetingId;
    @Column(name = "attempt_key", nullable = false, updatable = false, length = 256) private String attemptKey;
    @Column(nullable = false, updatable = false) private String origin;
    @Column(nullable = false, updatable = false) private String contentState;
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(columnDefinition = "TEXT", nullable = false, updatable = false) private String transcriptJson;
    @Column(updatable = false) private Long audioFileId;
    @Column(updatable = false) private String provider;
    @Column(updatable = false) private String gatewayTaskId;
    @Column(updatable = false) private String tingwuTaskId;
    @Column(updatable = false) private String requestedModel;
    @Column(updatable = false) private String audioHash;
    @Column(updatable = false) private Instant generatedAt;
    @Column(nullable = false, updatable = false) private Instant preservedAt;

    protected MeetingTranscriptOriginal() { }

    public static MeetingTranscriptOriginal capture(MeetingRecording meeting, String key, String text) {
        var original = of(meeting, key, text, "standardized_result");
        original.gatewayTaskId = meeting.getGatewayTaskId(); original.tingwuTaskId = meeting.getTingwuTaskId();
        original.provider = meeting.getGatewayTaskId() != null ? "PLATFORM"
                : meeting.getTingwuTaskId() != null ? "BYOK" : "LOCAL";
        return original;
    }

    /** Text found on the recording. ownTask: the recording's task IDs are known to be the ones that produced it. */
    public static MeetingTranscriptOriginal legacy(MeetingRecording meeting, String key, String text, boolean ownTask) {
        var original = of(meeting, key, text, "historical_standardized");
        if (ownTask) { original.gatewayTaskId = meeting.getGatewayTaskId(); original.tingwuTaskId = meeting.getTingwuTaskId(); }
        return original;
    }

    private static MeetingTranscriptOriginal of(MeetingRecording meeting, String key, String text, String origin) {
        var original = new MeetingTranscriptOriginal();
        original.projectId = meeting.getProjectId(); original.meetingId = meeting.getId();
        original.audioFileId = meeting.getAudioFileId(); original.attemptKey = key;
        original.origin = origin;
        original.transcriptJson = text; original.preservedAt = Instant.now();
        original.contentState = contentState(text);
        // No upstream generation time, model or audio digest was retained. Do not invent them.
        return original;
    }

    private static String contentState(String text) {
        try {
            com.fasterxml.jackson.databind.JsonNode segments = JSON.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(text);
            if (segments == null || !segments.isArray()) return "NEEDS_REVIEW";
            if (segments.isEmpty()) return "EMPTY";
            for (var segment : segments) if (!segment.isObject() || !segment.path("text").isTextual()) return "NEEDS_REVIEW";
            return "AVAILABLE";
        } catch (java.io.IOException e) { return "NEEDS_REVIEW"; }
    }
}
