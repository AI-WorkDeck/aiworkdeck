// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.meeting;

import com.checkba.model.entity.MeetingRecording;
import com.checkba.repository.MeetingRecordingRepository;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** State-machine tests mock persistence; real transactions are covered by MeetingOriginal*Test. */
final class MeetingTranscriptionTestPersistence {
    static MeetingRecordingRepository repository() {
        var repo = mock(MeetingRecordingRepository.class);
        when(repo.saveExisting(any())).thenAnswer(inv -> repo.save(inv.getArgument(0)));
        when(repo.beginAttempt(any(), any())).thenAnswer(inv -> {
            MeetingRecording m = inv.getArgument(0);
            m.setAttemptId(((com.checkba.model.entity.MeetingTranscriptAttempt) inv.getArgument(1)).getAttemptId());
            return repo.save(m);
        });
        var submitted = java.util.concurrent.ConcurrentHashMap.<String>newKeySet();
        when(repo.enterSubmission(any(), anyString())).thenAnswer(inv -> repo.findById(inv.getArgument(0))
                .filter(m -> inv.getArgument(1).equals(m.getAttemptId())).isPresent() && submitted.add(inv.getArgument(1)));
        when(repo.mayHaveSubmitted(anyString())).thenAnswer(inv -> submitted.contains(inv.<String>getArgument(0)));
        doAnswer(inv -> {
            MeetingRecording m = repo.findById(inv.getArgument(0)).orElse(null);
            if (m == null || !inv.getArgument(1).equals(m.getAttemptId())
                    || !MeetingRecording.STATUS_TRANSCRIBING.equals(m.getStatus())) return null;
            m.setStatus(MeetingRecording.STATUS_FAILED); m.setError(inv.getArgument(2));
            repo.save(m);
            return null;
        }).when(repo).failAttempt(any(), anyString(), any());
        when(repo.recordSubmittedTask(any(), anyString(), anyBoolean())).thenAnswer(inv -> {
            MeetingRecording m = inv.getArgument(0);
            if ((boolean) inv.getArgument(2)) m.setGatewayTaskId(inv.getArgument(1));
            else m.setTingwuTaskId(inv.getArgument(1));
            m.setLastPolledAt(java.time.LocalDateTime.now());
            return repo.save(m);
        });
        when(repo.publishTranscript(any(), anyString(), nullable(String.class), anyBoolean())).thenAnswer(inv -> {
            MeetingRecording m = inv.getArgument(0);
            m.setTranscriptJson(inv.getArgument(1)); m.setSummaryJson(inv.getArgument(2));
            m.setStatus((boolean) inv.getArgument(3) ? MeetingRecording.STATUS_EMPTY : MeetingRecording.STATUS_TRANSCRIBED);
            m.setError(null);
            return repo.save(m);
        });
        return repo;
    }

    /** The recording may be sent; what a refusal does is in MeetingTranscriptionSendGateTest. */
    static MeetingTranscriptionService sendable(MeetingTranscriptionService service) {
        service.fileAccess = mock(com.checkba.service.ProjectFileAccessService.class);
        return service;
    }
}
