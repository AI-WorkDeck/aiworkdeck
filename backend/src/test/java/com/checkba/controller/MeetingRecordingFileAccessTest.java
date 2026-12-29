// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.model.entity.MeetingRecording;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.User;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.meeting.MeetingRecordingService;
import com.checkba.service.meeting.MeetingTranscriptionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.util.List;
import java.util.Optional;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class MeetingRecordingFileAccessTest {
    MeetingRecordingService meetings = mock(MeetingRecordingService.class);
    MeetingTranscriptionService transcription = mock(MeetingTranscriptionService.class);
    ProjectMemberService members = mock(ProjectMemberService.class);
    ProjectFileRepository files = mock(ProjectFileRepository.class);
    UserRepository users = mock(UserRepository.class);
    ProjectFileAccessService access = new ProjectFileAccessService(members, users, files);
    MockMvc mvc;
    ProjectFile audio;
    MeetingRecording meeting;
    @BeforeEach void setup() {
        audio = new ProjectFile(); audio.setId(1L); audio.setProjectId(10L); audio.setUserId(2L);
        meeting = new MeetingRecording(); meeting.setId(20L); meeting.setProjectId(10L); meeting.setAudioFileId(1L);
        meeting.setTranscriptJson("private transcript"); meeting.setSummaryJson("private summary");
        meeting.setStatus(MeetingRecording.STATUS_TRANSCRIBED);
        when(files.findById(1L)).thenReturn(Optional.of(audio));
        when(members.hasReadPermission(10L, 7L)).thenReturn(true); role("CLIENT");
        when(meetings.get(20L)).thenReturn(meeting); when(meetings.getProjectId(20L)).thenReturn(10L);
        when(meetings.findByAudioFile(10L, 1L)).thenReturn(Optional.of(meeting));
        when(meetings.list(10L)).thenReturn(List.of(meeting));
        when(transcription.refreshIfNeeded(meeting)).thenReturn(meeting);
        when(transcription.attachProgress(meeting)).thenReturn(meeting);
        mvc = MockMvcBuilders.standaloneSetup(new MeetingRecordingController(meetings, transcription, members, files, access)).build();
    }
    @Test void originalsFollowAudioAclAndHaveNoEditRoute() throws Exception {
        when(meetings.originals(20L)).thenReturn(List.of());
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            mvc.perform(get("/api/meetings/20/originals").header("X-Session-Id", "s")).andExpect(status().isForbidden());
            verify(meetings, never()).originals(any());
            audio.setClientVisible(true);
            mvc.perform(get("/api/meetings/20/originals").header("X-Session-Id", "s")).andExpect(status().isOk());
            audio.setClientVisible(false);
            mvc.perform(get("/api/meetings/20/originals").header("X-Session-Id", "s")).andExpect(status().isForbidden());
            mvc.perform(patch("/api/meetings/20/originals").header("X-Session-Id", "s")).andExpect(status().isMethodNotAllowed());
        }
    }

    @Test void historicalOriginalIsLabelledAndMalformedTextIsNotDiscarded() throws Exception {
        role("USER");
        var original = com.checkba.model.entity.MeetingTranscriptOriginal.legacy(meeting, "legacy", "[broken", true);
        when(meetings.originals(20L)).thenReturn(List.of(original));
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            mvc.perform(get("/api/meetings/20/originals").header("X-Session-Id", "s"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[0].label").value("历史标准化原稿"))
                    .andExpect(jsonPath("$[0].original.origin").value("historical_standardized"))
                    .andExpect(jsonPath("$[0].original.contentState").value("NEEDS_REVIEW"))
                    .andExpect(jsonPath("$[0].original.transcriptJson").value("[broken"));
        }
    }

    void role(String role) { User user = new User(); user.setRole(role); when(users.findById(7L)).thenReturn(Optional.of(user)); }
    @Test void privateAudioTranscriptHiddenAtEveryReadEndpoint() throws Exception {
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            for (String path : List.of("/api/meetings/20", "/api/meetings/projects/10/by-file/1")) {
                mvc.perform(get(path).header("X-Session-Id", "s")).andExpect(status().isForbidden())
                        .andExpect(jsonPath("$.message").value(ProjectFileAccessService.UNAVAILABLE_MESSAGE));
            }
            mvc.perform(post("/api/meetings/20/minutes-prompt").header("X-Session-Id", "s")).andExpect(status().isForbidden());
            mvc.perform(get("/api/meetings/projects/10").header("X-Session-Id", "s"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.meetings").isEmpty());
            verify(transcription, never()).refreshIfNeeded(any());
            verify(meetings, never()).buildMinutesKickoffPrompt(any());
        }
    }
    @Test void ownAndExplicitlyGrantedAudioRemainReadableToClients() throws Exception {
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            audio.setUserId(7L); assertReadable();
            audio.setUserId(2L); audio.setClientVisible(true); assertReadable();
        }
    }
    void assertReadable() throws Exception {
        mvc.perform(get("/api/meetings/20").header("X-Session-Id", "s"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.transcriptJson").value("private transcript"));
        mvc.perform(get("/api/meetings/projects/10/by-file/1").header("X-Session-Id", "s"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.meeting.summaryJson").value("private summary"));
        mvc.perform(get("/api/meetings/projects/10").header("X-Session-Id", "s"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.meetings[0].id").value(20));
    }
    /** dev-board#484: the recording is shared, but its text took names from a material this client cannot see. */
    @Test void transcriptFollowsTheMaterialsItsNamesCameFrom() throws Exception {
        var sources = mock(com.checkba.service.meeting.TranscriptSources.class);
        org.springframework.test.util.ReflectionTestUtils.setField(access, "transcripts", sources);
        when(sources.materials(eq(10L), any())).thenReturn(Optional.of(java.util.Set.of()));
        when(sources.materials(10L, java.util.Set.of("a1"))).thenReturn(Optional.of(java.util.Set.of(new com.checkba.service.meeting.TranscriptSources.Material(10L, 3L))));
        ProjectFile material = new ProjectFile(); material.setId(3L); material.setProjectId(10L); material.setUserId(2L);
        when(files.findById(3L)).thenReturn(Optional.of(material));
        audio.setClientVisible(true); meeting.setTranscriptAttemptId("a1");
        var used = com.checkba.model.entity.MeetingTranscriptOriginal.capture(meeting, "attempt:a1", "[]");
        var unused = com.checkba.model.entity.MeetingTranscriptOriginal.capture(meeting, "attempt:a2", "[]");
        var old = com.checkba.model.entity.MeetingTranscriptOriginal.legacy(meeting, "legacy", "[]", false);
        when(meetings.originals(20L)).thenReturn(List.of(used, unused, old));
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            for (String path : List.of("/api/meetings/20", "/api/meetings/20/originals"))
                mvc.perform(get(path).header("X-Session-Id", "s")).andExpect(status().isForbidden());
            mvc.perform(post("/api/meetings/20/minutes-prompt").header("X-Session-Id", "s")).andExpect(status().isForbidden());
            mvc.perform(get("/api/meetings/projects/10/by-file/1").header("X-Session-Id", "s"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.meeting").isEmpty());
            mvc.perform(get("/api/meetings/projects/10").header("X-Session-Id", "s")).andExpect(jsonPath("$.meetings").isEmpty());
            // The text shown is from another attempt: only the original with the hidden names stays out
            meeting.setTranscriptAttemptId("a2"); assertReadable();
            mvc.perform(get("/api/meetings/20/originals").header("X-Session-Id", "s")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.length()").value(2))
                    .andExpect(jsonPath("$[0].original.attemptKey").value("attempt:a2"));
            // A refresh publishes the attempt with the hidden names while the request is running
            when(transcription.refreshIfNeeded(meeting)).thenAnswer(i -> { meeting.setTranscriptAttemptId("a1"); return meeting; });
            mvc.perform(get("/api/meetings/20").header("X-Session-Id", "s")).andExpect(status().isForbidden());
            role("USER");
            mvc.perform(get("/api/meetings/20/originals").header("X-Session-Id", "s")).andExpect(jsonPath("$.length()").value(3));
            role("CLIENT"); material.setClientVisible(true); assertReadable();
        }
    }
    @Test void interviewFormatUsesInterviewPrompt() throws Exception {
        audio.setUserId(7L);
        when(meetings.buildInterviewKickoffPrompt(meeting)).thenReturn("访谈笔录生成任务。");
        when(meetings.buildMinutesKickoffPrompt(meeting)).thenReturn("会议纪要生成任务。");
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            mvc.perform(post("/api/meetings/20/minutes-prompt").param("format", "interview").header("X-Session-Id", "s"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.prompt").value("访谈笔录生成任务。"));
            mvc.perform(post("/api/meetings/20/minutes-prompt").header("X-Session-Id", "s"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.prompt").value("会议纪要生成任务。"));
        }
    }
    @Test void legacyRecordWithoutSourceIsOnlyReadableInternally() throws Exception {
        meeting.setAudioFileId(null);
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            mvc.perform(get("/api/meetings/20").header("X-Session-Id", "s")).andExpect(status().isForbidden());
            mvc.perform(get("/api/meetings/projects/10").header("X-Session-Id", "s"))
                    .andExpect(jsonPath("$.meetings").isEmpty());
            role("USER");
            mvc.perform(get("/api/meetings/20").header("X-Session-Id", "s"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.transcriptJson").value("private transcript"));
        }
    }
    @Test void removedSourceAlsoDoesNotExposeTranscriptToClient() throws Exception {
        when(files.findById(1L)).thenReturn(Optional.empty());
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            mvc.perform(get("/api/meetings/20").header("X-Session-Id", "s")).andExpect(status().isForbidden());
        }
    }
    @Test void clientAndReadOnlyStaffCannotMutateEvenWhenAudioVisible() throws Exception {
        audio.setClientVisible(true);
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(members.hasWritePermission(10L, 7L)).thenReturn(true); assertWritesDenied();
            role("USER"); when(members.hasWritePermission(10L, 7L)).thenReturn(false); assertWritesDenied();
            verify(meetings, never()).create(any(), any()); verify(meetings, never()).finish(any(), any());
            verify(meetings, never()).delete(any(), any()); verify(transcription, never()).startTranscription(any(), any());
        }
    }
    void assertWritesDenied() throws Exception {
        for (String path : List.of("/api/meetings/projects/10", "/api/meetings/20/finish", "/api/meetings/20/transcribe", "/api/meetings/20/export"))
            mvc.perform(post(path).header("X-Session-Id", "s")).andExpect(status().isForbidden());
        mvc.perform(post("/api/meetings/projects/10/register-file").header("X-Session-Id", "s")
                .contentType("application/json").content("{\"fileId\":1}")).andExpect(status().isForbidden());
        mvc.perform(patch("/api/meetings/20").header("X-Session-Id", "s")
                .contentType("application/json").content("{\"title\":\"changed\"}")).andExpect(status().isForbidden());
        mvc.perform(delete("/api/meetings/20").header("X-Session-Id", "s")).andExpect(status().isForbidden());
    }
    @Test void registerFileReportsPendingNoticeInsteadOfMisleadingNotConfigured() throws Exception {
        // dev-board#1713 #117/#118：告知没确认时右键转写不提交，要告诉前端是「欠告知」而不是「没配置」
        role("USER"); when(members.hasWritePermission(10L, 7L)).thenReturn(true);
        meeting.setStatus(MeetingRecording.STATUS_RECORDED);
        when(meetings.registerExisting(10L, 1L, 7L)).thenReturn(meeting);
        when(transcription.isConfigured()).thenReturn(true);
        when(transcription.recordingNoticePending()).thenReturn(true);
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            mvc.perform(post("/api/meetings/projects/10/register-file").header("X-Session-Id", "s")
                    .contentType("application/json").content("{\"fileId\":1}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.submitted").value(false))
                    .andExpect(jsonPath("$.configured").value(true)).andExpect(jsonPath("$.noticePending").value(true));
            verify(transcription, never()).startTranscription(any(), any());
            when(transcription.recordingNoticePending()).thenReturn(false);
            when(transcription.startTranscription(20L, 7L)).thenReturn(meeting);
            mvc.perform(post("/api/meetings/projects/10/register-file").header("X-Session-Id", "s")
                    .contentType("application/json").content("{\"fileId\":1}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.submitted").value(true))
                    .andExpect(jsonPath("$.noticePending").value(false));
        }
    }

    /** dev-board#484: a recording that may not be sent is still finished and kept; the lawyer is told why. */
    @Test void aRecordingThatMayNotBeSentIsKeptAndNotSubmitted() throws Exception {
        role("USER"); when(members.hasWritePermission(10L, 7L)).thenReturn(true);
        meeting.setStatus(MeetingRecording.STATUS_RECORDED);
        when(meetings.finish(eq(20L), any())).thenReturn(meeting);
        when(meetings.registerExisting(10L, 1L, 7L)).thenReturn(meeting);
        when(transcription.isConfigured()).thenReturn(true);
        when(transcription.startTranscription(20L, 7L)).thenReturn(meeting);
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(transcription.sendRefusal(meeting, 7L)).thenReturn("synthetic reason");
            mvc.perform(post("/api/meetings/20/finish").header("X-Session-Id", "s"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.sendRefusal").value("synthetic reason"));
            mvc.perform(post("/api/meetings/projects/10/register-file").header("X-Session-Id", "s")
                            .contentType("application/json").content("{\"fileId\":1}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.submitted").value(false))
                    .andExpect(jsonPath("$.refusal").value("synthetic reason"));
            verify(transcription, never()).startTranscription(any(), any());

            meeting.setSendRefusal(null);
            when(transcription.sendRefusal(meeting, 7L)).thenReturn(null);
            mvc.perform(post("/api/meetings/20/finish").header("X-Session-Id", "s"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.sendRefusal").doesNotExist());
            mvc.perform(post("/api/meetings/projects/10/register-file").header("X-Session-Id", "s")
                            .contentType("application/json").content("{\"fileId\":1}"))
                    .andExpect(jsonPath("$.submitted").value(true)).andExpect(jsonPath("$.refusal").doesNotExist());
            verify(transcription, times(2)).startTranscription(20L, 7L);
        }
    }
}
