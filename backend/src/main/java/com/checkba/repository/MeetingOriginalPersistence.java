// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.MeetingRecording;
import com.checkba.model.entity.MeetingTranscriptAttempt;
import com.checkba.model.entity.MeetingTranscriptOriginal;
import java.util.List;

public interface MeetingOriginalPersistence {
    MeetingRecording saveExisting(MeetingRecording meeting);
    /** Save the prepared recording and its new attempt together. The attempt lost if the returned attemptId differs. */
    MeetingRecording beginAttempt(MeetingRecording meeting, MeetingTranscriptAttempt attempt);
    /**
     * Commit "the upstream is about to be asked to create a task" before asking. False means the recording is gone or
     * this attempt is no longer the current one (or has asked already), and the upstream must not be contacted.
     */
    boolean enterSubmission(Long meetingId, String attemptId);
    /** Whether a task may exist upstream. Unknown attempts, such as those of an older version, count as yes. */
    boolean mayHaveSubmitted(String attemptId);
    /** Fail only this attempt, and only while it is still being transcribed. */
    void failAttempt(Long meetingId, String attemptId, String error);
    MeetingRecording updateAutoInterview(MeetingRecording expected, String nextState);
    MeetingRecording recordSubmittedTask(MeetingRecording expected, String taskId, boolean platform);
    MeetingRecording publishTranscript(MeetingRecording attempt, String transcript, String summary, boolean empty);
    void preserveLegacy(Long meetingId);
    void deleteWithOriginals(Long meetingId);
    List<MeetingTranscriptOriginal> readOriginals(Long meetingId);
}
