// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.MeetingRecording;
import com.checkba.model.entity.MeetingTranscriptOriginal;
import java.util.List;

public interface MeetingOriginalPersistence {
    MeetingRecording saveExisting(MeetingRecording meeting);
    MeetingRecording updateAutoInterview(MeetingRecording expected, String nextState);
    MeetingRecording recordSubmittedTask(MeetingRecording expected, String taskId, boolean platform);
    MeetingRecording publishTranscript(MeetingRecording attempt, String transcript, String summary, boolean empty);
    void preserveLegacy(Long meetingId);
    void deleteWithOriginals(Long meetingId);
    List<MeetingTranscriptOriginal> readOriginals(Long meetingId);
}
