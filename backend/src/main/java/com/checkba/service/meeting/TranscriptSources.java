// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.meeting;

import com.checkba.model.entity.MeetingRecording;
import com.checkba.model.entity.MeetingTranscriptAttempt;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.MeetingRecordingRepository;
import com.checkba.repository.MeetingTranscriptAttemptRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Which case materials a transcript took names from (dev-board#484). Facts only; who may read what is decided in
 * ProjectFileAccessService.
 */
@Component
@RequiredArgsConstructor
public class TranscriptSources {
    private final MeetingTranscriptAttemptRepository attempts;
    private final MeetingRecordingRepository meetings;
    private final ObjectMapper mapper;

    /** A material and the case it was in when the transcript took a name from it. */
    public record Material(Long projectId, Long fileId) {}

    /**
     * The materials behind these attempts; empty when that cannot be told, which callers must treat as a refusal. With a
     * project, an attempt of another one is refused; null is for a file that may have been copied from another case.
     */
    public Optional<Set<Material>> materials(Long projectId, Collection<String> attemptIds) {
        Set<Material> found = new HashSet<>();
        for (String attemptId : attemptIds) {
            MeetingTranscriptAttempt attempt = attempts.findByAttemptId(attemptId).orElse(null);
            if (attempt == null || projectId != null && !Objects.equals(projectId, attempt.getProjectId())) return Optional.empty();
            // Names that never left are in no transcript; an unconfirmed delivery may have used them
            if (MeetingTranscriptAttempt.NOT_SENT.equals(attempt.getDelivery())) continue;
            List<TranscriptVocabularyService.Term> terms;
            try {
                terms = mapper.readValue(attempt.getTermsJson(), new TypeReference<>() {});
            } catch (Exception unreadable) {
                return Optional.empty();
            }
            if (terms == null) return Optional.empty();
            for (TranscriptVocabularyService.Term term : terms) {
                if (term == null || term.source() == null) return Optional.empty();
                if (term.source() != TranscriptVocabularyService.Source.MATERIAL) continue;
                if (term.fileId() == null) return Optional.empty();
                found.add(new Material(attempt.getProjectId(), term.fileId()));
            }
        }
        return Optional.of(found);
    }

    /**
     * The attempts behind the text shown for a recording file; empty for other files and for text from before attempts.
     * {@code upcoming} adds the one under way, whose text replaces the present one without anyone being asked again.
     */
    public Set<String> attemptsOfMedia(ProjectFile file, boolean upcoming) {
        if (Boolean.TRUE.equals(file.getIsFolder()) || !MeetingRecordingService.isTranscribableMediaName(file.getName())) return Set.of();
        Set<String> ids = new HashSet<>();
        for (MeetingRecording meeting : meetings.findByProjectIdAndAudioFileIdOrderByCreatedAtDesc(file.getProjectId(), file.getId())) {
            if (meeting.getTranscriptAttemptId() != null) ids.add(meeting.getTranscriptAttemptId());
            if (upcoming && meeting.getAttemptId() != null && MeetingRecording.STATUS_TRANSCRIBING.equals(meeting.getStatus())) ids.add(meeting.getAttemptId());
        }
        return ids;
    }
}
