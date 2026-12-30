// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.meeting;

import com.checkba.model.entity.MeetingRecording;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.MeetingRecordingRepository;
import com.checkba.service.SystemSettingService;
import com.checkba.service.messagecenter.MessageCenterService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 「录音自动转写并生成笔录」流水线（dev-board#1888）：开关、手机落盘入口、定时推进、幂等与失败通知。 */
class MeetingAutoInterviewServiceTest {

    MeetingRecordingRepository meetings;
    MeetingRecordingService meetingService;
    MeetingTranscriptionService transcription;
    SystemSettingService settings;
    MessageCenterService center;
    MeetingAutoInterviewService service;
    List<String> drafts;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        meetings = mock(MeetingRecordingRepository.class);
        meetingService = mock(MeetingRecordingService.class);
        transcription = mock(MeetingTranscriptionService.class);
        settings = mock(SystemSettingService.class);
        center = mock(MessageCenterService.class);
        ObjectProvider<MessageCenterService> messages = mock(ObjectProvider.class);
        when(messages.getIfAvailable()).thenReturn(center);
        when(meetings.updateAutoInterview(any(), nullable(String.class))).thenAnswer(i -> {
            MeetingRecording m = i.getArgument(0); m.setAutoInterview(i.getArgument(1)); return m;
        });
        when(meetings.findById(anyLong())).thenReturn(Optional.empty());
        when(meetings.existsById(anyLong())).thenReturn(true);
        when(settings.get(anyString(), anyString())).thenReturn("false");
        when(transcription.isConfigured()).thenReturn(true);
        service = new MeetingAutoInterviewService(meetings, meetingService, transcription, settings, messages,
                mock(ObjectProvider.class), mock(ObjectProvider.class));
        drafts = new ArrayList<>();
        service.drafter = (projectId, userId, system, user) -> { drafts.add(user); return "问：你好\n答：好"; };
    }

    void enable(long projectId) {
        when(settings.get(MeetingAutoInterviewService.SETTING_PREFIX + projectId, "false")).thenReturn("true");
    }

    static MeetingRecording meeting(long id, String status, String auto) {
        MeetingRecording m = new MeetingRecording();
        m.setId(id);
        m.setProjectId(7L);
        m.setCreatedBy(3L);
        m.setTitle("访谈" + id);
        m.setStatus(status);
        m.setAutoInterview(auto);
        return m;
    }

    @Test
    void switchIsPerProjectAndOffByDefault() {
        assertFalse(service.isEnabled(7L));
        assertFalse(service.isEnabled(null));
        service.setEnabled(7L, true);
        verify(settings).set(MeetingAutoInterviewService.SETTING_PREFIX + 7, "true");
        enable(7L);
        assertTrue(service.isEnabled(7L));
        assertFalse(service.isEnabled(8L));
    }

    @Test
    void offMeansPhoneAudioAndPanelRecordingsAreUntouched() {
        service.onAudioLanded(7L, 55L, 3L);
        MeetingRecording panel = meeting(1, MeetingRecording.STATUS_RECORDING, null);
        assertNull(service.markIfEnabled(panel).getAutoInterview());
        verifyNoInteractions(meetingService);
        verify(transcription, never()).startTranscription(any());
    }

    @Test
    void phoneAudioIsRegisteredAndSubmittedOnceEvenWhenLandingIsReplayed() {
        enable(7L);
        MeetingRecording registered = meeting(10, MeetingRecording.STATUS_RECORDED, null);
        when(meetingService.registerExisting(7L, 55L, 3L)).thenReturn(registered);
        service.onAudioLanded(7L, 55L, 3L);
        assertEquals(MeetingRecording.AUTO_PENDING, registered.getAutoInterview());
        verify(transcription, times(1)).startTranscription(10L);
        // 落盘重试 / 下一轮轮询再次进来：同一条记录已有自动状态，不再提交（不重复计费）
        service.onAudioLanded(7L, 55L, 3L);
        verify(transcription, times(1)).startTranscription(10L);
    }

    @Test
    void manuallyTranscribedAudioIsNotPulledIntoTheAutoPipeline() {
        enable(7L);
        when(meetingService.registerExisting(7L, 55L, 3L)).thenReturn(meeting(10, MeetingRecording.STATUS_TRANSCRIBED, null));
        service.onAudioLanded(7L, 55L, 3L);
        verify(transcription, never()).startTranscription(any());
        verify(meetings, never()).save(any());
    }

    @Test
    void notReadyTranscriptionFailsOnceWithANotificationInsteadOfThrowing() {
        enable(7L);
        when(transcription.recordingNoticePending()).thenReturn(true);
        MeetingRecording registered = meeting(10, MeetingRecording.STATUS_RECORDED, null);
        when(meetingService.registerExisting(7L, 55L, 3L)).thenReturn(registered);
        assertDoesNotThrow(() -> service.onAudioLanded(7L, 55L, 3L));
        assertEquals(MeetingRecording.AUTO_FAILED, registered.getAutoInterview());
        verify(transcription, never()).startTranscription(any());
        verify(center).publishAuthorizedBusiness(eq("meeting-auto-interview"), anyString(), eq(3L), eq(List.of(3L)), eq(7L),
                eq("meeting-10-interview-failed"), eq("notification"), anyString(), anyString(), eq("none"), anyMap());
    }

    @Test
    void landingHookSwallowsSubmissionErrors() {
        enable(7L);
        MeetingRecording registered = meeting(10, MeetingRecording.STATUS_RECORDED, null);
        when(meetingService.registerExisting(7L, 55L, 3L)).thenReturn(registered);
        when(transcription.startTranscription(10L)).thenThrow(new IllegalArgumentException("余额不足"));
        assertDoesNotThrow(() -> service.onAudioLanded(7L, 55L, 3L));
        assertEquals(MeetingRecording.AUTO_FAILED, registered.getAutoInterview());
    }

    @Test
    void transcribedRecordingGetsOneInterviewDocxAndADoneNotice() {
        enable(7L);
        MeetingRecording m = meeting(10, MeetingRecording.STATUS_TRANSCRIBED, MeetingRecording.AUTO_PENDING);
        when(meetings.findByAutoInterviewIn(Set.of(MeetingRecording.AUTO_PENDING))).thenReturn(List.of(m));
        when(meetingService.renderTranscriptText(m)).thenReturn("[00:01] 发言人1：你好\n[00:02] 发言人2：好\n");
        ProjectFile file = new ProjectFile();
        file.setName("访谈笔录-访谈10.docx");
        when(meetingService.saveInterviewDocx(eq(m), eq(3L), anyString())).thenReturn(file);
        service.tick();
        assertEquals(MeetingRecording.AUTO_DONE, m.getAutoInterview());
        verify(meetingService, times(1)).saveInterviewDocx(m, 3L, "问：你好\n答：好");
        assertEquals(1, drafts.size());
        verify(center).publishAuthorizedBusiness(anyString(), anyString(), eq(3L), anyList(), eq(7L),
                eq("meeting-10-interview-done"), anyString(), anyString(), contains("访谈笔录-访谈10.docx"), anyString(), anyMap());
    }

    @Test
    void transcribingRecordingIsPolledWithThePanelClosed() {
        enable(7L);
        MeetingRecording m = meeting(10, MeetingRecording.STATUS_TRANSCRIBING, MeetingRecording.AUTO_PENDING);
        when(transcription.refreshIfNeeded(m)).thenReturn(m); // 还没好：等下一轮
        when(meetings.findByAutoInterviewIn(Set.of(MeetingRecording.AUTO_PENDING))).thenReturn(List.of(m));
        service.tick();
        verify(transcription).refreshIfNeeded(m);
        assertEquals(MeetingRecording.AUTO_PENDING, m.getAutoInterview());
        verify(meetingService, never()).saveInterviewDocx(any(), any(), any());
    }

    @Test
    void failedOrEmptyTranscriptionNotifiesAndStops() {
        enable(7L);
        MeetingRecording failed = meeting(10, MeetingRecording.STATUS_FAILED, MeetingRecording.AUTO_PENDING);
        failed.setError("上游超时");
        MeetingRecording empty = meeting(11, MeetingRecording.STATUS_EMPTY, MeetingRecording.AUTO_PENDING);
        service.advance(failed);
        service.advance(empty);
        assertEquals(MeetingRecording.AUTO_FAILED, failed.getAutoInterview());
        assertEquals(MeetingRecording.AUTO_FAILED, empty.getAutoInterview());
        verify(center).publishAuthorizedBusiness(anyString(), anyString(), any(), anyList(), any(),
                eq("meeting-10-interview-failed"), anyString(), anyString(), contains("上游超时"), anyString(), anyMap());
        verify(center).publishAuthorizedBusiness(anyString(), anyString(), any(), anyList(), any(),
                eq("meeting-11-interview-failed"), anyString(), anyString(), anyString(), anyString(), anyMap());
        assertTrue(drafts.isEmpty());
    }

    @Test
    void modelFailureLeavesNoDocumentAndIsNotRetried() {
        enable(7L);
        MeetingRecording m = meeting(10, MeetingRecording.STATUS_TRANSCRIBED, MeetingRecording.AUTO_PENDING);
        when(meetingService.renderTranscriptText(m)).thenReturn("[00:01] 发言人1：你好\n");
        service.drafter = (p, u, s, t) -> { throw new IllegalStateException(com.checkba.util.CapturedLogs.MARK); };
        try (var logs = new com.checkba.util.CapturedLogs("com.checkba")) {
            service.advance(m);
            logs.assertClean("generation failed meeting=10", "IllegalStateException");
        }
        assertEquals(MeetingRecording.AUTO_FAILED, m.getAutoInterview());
        verify(meetingService, never()).saveInterviewDocx(any(), any(), any());
    }

    @Test
    void switchingOffMidwayDetachesTheRecordingWithoutGenerating() {
        MeetingRecording m = meeting(10, MeetingRecording.STATUS_TRANSCRIBED, MeetingRecording.AUTO_PENDING);
        service.advance(m);
        assertNull(m.getAutoInterview());
        assertTrue(drafts.isEmpty());
    }

    @Test
    void generationInterruptedByAppExitIsMarkedFailedNotRerun() {
        MeetingRecording m = meeting(10, MeetingRecording.STATUS_TRANSCRIBED, MeetingRecording.AUTO_GENERATING);
        when(meetings.findByAutoInterviewIn(Set.of(MeetingRecording.AUTO_GENERATING))).thenReturn(List.of(m));
        service.resetInterrupted();
        assertEquals(MeetingRecording.AUTO_FAILED, m.getAutoInterview());
        assertTrue(drafts.isEmpty());
    }

    @Test
    void longTranscriptsAreSplitByLineWithoutDroppingText() {
        String line = "x".repeat(5_000);
        List<String> chunks = MeetingAutoInterviewService.chunks(line + "\n\n" + line + "\n" + line + "\n");
        assertEquals(2, chunks.size());
        assertEquals(3, String.join("", chunks).split("\n").length);
        assertTrue(MeetingAutoInterviewService.chunks("  \n").isEmpty());
    }

    @Test
    void aRecordingKeptFromTheAiIsNotDraftedFrom() {
        enable(7L);
        var access = mock(com.checkba.service.ProjectFileAccessService.class);
        when(access.transcriptRefusal(55L)).thenReturn("这份文件已设为不给 AI 看");
        org.springframework.test.util.ReflectionTestUtils.setField(service, "fileAccess", access);
        MeetingRecording m = meeting(21, MeetingRecording.STATUS_TRANSCRIBED, MeetingRecording.AUTO_PENDING);
        m.setAudioFileId(55L);
        when(meetingService.renderTranscriptText(m)).thenReturn("[00:01] 甲：青禾示例有限公司");
        service.advance(m);
        assertTrue(drafts.isEmpty());
        assertEquals(MeetingRecording.AUTO_FAILED, m.getAutoInterview());
        verify(meetingService, never()).saveInterviewDocx(any(), any(), any());
    }

    /** 生成途中案卷（连同录音那一行）被删：不再把后面的内容发给模型，不存文件，也不通知（dev-board#3032）。 */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {1, 2})
    void aRecordingDeletedHalfWayIsNotDraftedAnyFurther(int deletedDuring) {
        enable(7L);
        MeetingRecording m = meeting(22, MeetingRecording.STATUS_TRANSCRIBED, MeetingRecording.AUTO_PENDING);
        String line = "[00:01] 甲：" + "字".repeat(MeetingAutoInterviewService.CHUNK_CHARS - 100);
        when(meetingService.renderTranscriptText(m)).thenReturn(line + "\n" + line);
        service.drafter = (projectId, userId, system, user) -> {
            drafts.add(user);
            if (drafts.size() == deletedDuring) {
                when(meetings.existsById(22L)).thenReturn(false);
                doReturn(null).when(meetings).updateAutoInterview(any(), nullable(String.class));
            }
            return "问：你好\n答：好";
        };
        service.advance(m);
        assertEquals(deletedDuring, drafts.size());
        verify(meetingService, never()).saveInterviewDocx(any(), any(), any());
        verifyNoInteractions(center);
    }
}
