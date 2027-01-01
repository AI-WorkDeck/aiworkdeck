// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Getter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import java.time.Instant;
import java.util.UUID;

/**
 * One real submission of a recording for transcription. Written before the job is queued or any upstream is contacted;
 * checking an already submitted task again never creates one. Local case data: not in the meeting DTO, project files or
 * cloud manifests. State changes go through MeetingTranscriptAttemptRepository's conditional updates.
 */
@Entity
@Getter
@Table(name = "meeting_transcript_attempt", uniqueConstraints =
        @UniqueConstraint(name = "uk_transcript_attempt", columnNames = "attempt_id"),
        indexes = {@Index(name = "idx_transcript_attempt_meeting", columnList = "meeting_id"),
                @Index(name = "idx_transcript_attempt_project", columnList = "project_id")})
public class MeetingTranscriptAttempt {
    /** No names left this machine for this attempt. */
    public static final String NOT_SENT = "NOT_SENT";
    /** Handed to the provider without an answer yet: the names may have been used. */
    public static final String UNCONFIRMED = "UNCONFIRMED";
    /** The provider accepted the names as a hint. */
    public static final String ACCEPTED = "ACCEPTED";
    /** Why nothing was sent: this version has no way to send names. */
    public static final String REASON_SENDING_UNAVAILABLE = "SENDING_UNAVAILABLE";

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @Column(name = "attempt_id", nullable = false, updatable = false, length = 36) private String attemptId;
    @Column(name = "project_id", nullable = false, updatable = false) private Long projectId;
    @Column(name = "meeting_id", nullable = false, updatable = false) private Long meetingId;
    @Column(nullable = false, updatable = false, length = 32) private String provider;
    @Column(length = 100) private String noticeVersion;
    @Column(length = 100) private String sourceRulesVersion;
    /** Names frozen for this attempt. They count as used only once {@link #delivery} has left NOT_SENT. */
    @JdbcTypeCode(SqlTypes.LONGVARCHAR) @Column(columnDefinition = "TEXT", nullable = false) private String termsJson;
    @Column(nullable = false, length = 32) private String delivery;
    @Column(length = 64) private String unusedReason;
    @Column(nullable = false, updatable = false) private Instant createdAt;
    /** When the names were handed to the provider, whatever its answer. */
    private Instant sentAt;
    /** Committed just before the upstream is asked to create a task; null means it never was. */
    private Instant submittingAt;

    protected MeetingTranscriptAttempt() { }

    public static MeetingTranscriptAttempt start(MeetingRecording meeting, String provider, String unusedReason) {
        var attempt = new MeetingTranscriptAttempt();
        attempt.attemptId = UUID.randomUUID().toString();
        attempt.projectId = meeting.getProjectId(); attempt.meetingId = meeting.getId();
        attempt.provider = provider; attempt.termsJson = "[]"; attempt.delivery = NOT_SENT;
        attempt.unusedReason = unusedReason; attempt.createdAt = Instant.now();
        return attempt;
    }
}
