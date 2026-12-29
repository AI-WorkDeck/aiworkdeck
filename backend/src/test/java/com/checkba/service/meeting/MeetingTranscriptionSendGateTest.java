// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.meeting;

import com.checkba.model.entity.MeetingRecording;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.MeetingRecordingRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import com.checkba.service.platform.ExternalProviderResolver;
import com.checkba.service.platform.ExternalServiceProvider;
import com.checkba.service.platform.PlatformGatewayClient;
import com.checkba.service.platform.PlatformGatewayTransport;
import com.checkba.service.site.SiteProfileService;
import com.checkba.storage.ProjectStorageResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * dev-board#484: whether a recording may go out is asked again right before each thing that sends it. Every question
 * and every request is written into one list, so a request that nobody asked about shows up as such.
 */
class MeetingTranscriptionSendGateTest {
    static final String REASON = "synthetic reason";
    static final long LAWYER = 10001L;

    @TempDir Path dir;
    /** ask, then what left: ticket, put, submit (platform); upload, task, delete (own account); local (this computer). */
    final List<String> log = Collections.synchronizedList(new ArrayList<>());
    final MeetingRecordingRepository meetings = MeetingTranscriptionTestPersistence.repository();
    final ProjectFileAccessService access = mock(ProjectFileAccessService.class);
    final MeetingOssClient oss = mock(MeetingOssClient.class);
    final TingwuClient tingwu = mock(TingwuClient.class);
    final ProjectFile audio = new ProjectFile();
    final MeetingRecording meeting = new MeetingRecording();
    /** The first question that is answered with a refusal; 0 is never. */
    volatile int refusedFrom;

    @BeforeEach void setup() throws Exception {
        when(meetings.save(any())).thenAnswer(i -> i.getArgument(0));
        meeting.setId(7L); meeting.setProjectId(1L); meeting.setTitle("synthetic"); meeting.setAudioFileId(11L);
        meeting.setDurationMs(600_000L); meeting.setCreatedBy(LAWYER); meeting.setStatus(MeetingRecording.STATUS_RECORDED);
        when(meetings.findById(7L)).thenReturn(Optional.of(meeting));
        when(access.sendRefusal(1L, 11L, LAWYER)).thenAnswer(i -> {
            log.add("ask");
            return refusedFrom > 0 && count("ask") >= refusedFrom ? REASON : null;
        });
        when(oss.uploadAndSign(any(), any(), any(), any())).thenAnswer(i -> { log.add("upload"); return "https://oss/signed"; });
        doAnswer(i -> log.add("delete")).when(oss).deleteQuietly(any(), any());
        when(tingwu.submitTask(any(), any())).thenAnswer(i -> { log.add("task"); return "task-1"; });
    }

    long count(String what) { synchronized (log) { return log.stream().filter(what::equals).count(); } }

    MeetingTranscriptionService service(ExternalServiceProvider tier) throws Exception {
        File mp3 = Files.write(dir.resolve("audio.mp3"), new byte[1000]).toFile();
        audio.setId(11L); audio.setFilePath("projects/1/audio.mp3");
        ProjectFileRepository files = mock(ProjectFileRepository.class);
        when(files.findById(11L)).thenReturn(Optional.of(audio));
        ProjectStorageResolver storage = mock(ProjectStorageResolver.class);
        when(storage.resolve(anyString())).thenReturn(mp3.toPath());
        MeetingAudioTranscoder transcoder = mock(MeetingAudioTranscoder.class);
        when(transcoder.toMp3(any(), any())).thenReturn(mp3);
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenReturn("x");
        when(settings.get(eq(MeetingRecordingNotice.KEY_ACKNOWLEDGED_AT), any())).thenReturn("2026-08-17T09:00:00Z");
        when(settings.get(eq(MeetingRecordingNotice.KEY_VERSION), any())).thenReturn(MeetingRecordingNotice.VERSION);
        ExternalProviderResolver resolver = mock(ExternalProviderResolver.class);
        when(resolver.resolve(ExternalServiceProvider.ASR)).thenReturn(tier);

        SiteProfileService site = mock(SiteProfileService.class);
        when(site.baseUrl()).thenReturn("https://gateway.invalid");
        AccountService account = mock(AccountService.class);
        when(account.currentKeyOrNull()).thenReturn("synthetic");
        when(account.connectionSnapshot()).thenReturn(new AccountService.ConnectionSnapshot("https://gateway.invalid", "synthetic", "fixture", 0));
        when(account.isCurrentConnection(any())).thenReturn(true);
        PlatformGatewayTransport transport = (method, url, key, idempotency, body, timeout) -> {
            if (url.contains("/asr/ticket")) {
                log.add("ticket");
                return new PlatformGatewayTransport.Reply(200, "{\"objectKey\":\"k\",\"uploadUrl\":\"https://oss/put\"}");
            }
            if (url.contains("/asr/submit")) {
                log.add("submit");
                return new PlatformGatewayTransport.Reply(200, "{\"taskId\":\"asr_1\"}");
            }
            log.add("query");
            return new PlatformGatewayTransport.Reply(200, "{\"status\":\"running\"}");
        };
        LocalAsrClient local = mock(LocalAsrClient.class);
        when(local.probe()).thenReturn(new LocalAsrClient.ProbeResult(LocalAsrClient.Status.READY, "http://127.0.0.1:8890", "m", false, "", ""));
        when(local.transcribe(any())).thenAnswer(i -> {
            log.add("local");
            return "{\"segments\":[{\"id\":0,\"start\":0.0,\"end\":1.0,\"text\":\"开始\"}]}";
        });
        MeetingTranscriptionService.BinaryUploader uploader = mock(MeetingTranscriptionService.BinaryUploader.class);
        doAnswer(i -> log.add("put")).when(uploader).put(any(), any(), any());
        MeetingTranscriptionService service = new MeetingTranscriptionService(meetings, files, storage, settings, transcoder, tingwu, oss,
                resolver, new PlatformGatewayClient(transport, account, site), local,
                mock(MeetingTranscriptionService.UrlFetcher.class), uploader,
                MeetingTranscriptionService.DEFAULT_TRANSCODE_TIMEOUT, "", "", "", "", "");
        service.fileAccess = access;
        return service;
    }

    /** What is asked and sent when nothing is refused. */
    static List<String> whole(ExternalServiceProvider tier) {
        return switch (tier) {
            case PLATFORM -> List.of("ask", "ask", "ask", "ticket", "ask", "put", "ask", "submit");
            case BYOK -> List.of("ask", "ask", "ask", "upload", "ask", "task");
            case LOCAL -> List.of("ask", "ask", "ask", "local");
        };
    }

    void await(java.util.function.BooleanSupplier done) throws Exception {
        for (int i = 0; i < 500 && !done.getAsBoolean(); i++) TimeUnit.MILLISECONDS.sleep(10);
        assertTrue(done.getAsBoolean(), "the background work did not end: " + log);
    }

    void run(MeetingTranscriptionService service) throws Exception {
        log.clear();
        meeting.setStatus(MeetingRecording.STATUS_RECORDED); meeting.setError(null);
        meeting.setGatewayTaskId(null); meeting.setTingwuTaskId(null);
        service.startTranscription(7L, LAWYER);
        await(() -> !MeetingRecording.STATUS_TRANSCRIBING.equals(meeting.getStatus())
                || meeting.getGatewayTaskId() != null || meeting.getTingwuTaskId() != null);
    }

    @ParameterizedTest
    @EnumSource(ExternalServiceProvider.class)
    void everythingThatSendsTheRecordingIsAskedAboutJustBefore(ExternalServiceProvider tier) throws Exception {
        MeetingTranscriptionService service = service(tier);
        run(service);
        assertEquals(whole(tier), log, "the control: nothing refused, everything sent once");

        int questions = (int) whole(tier).stream().filter("ask"::equals).count();
        for (refusedFrom = 2; refusedFrom <= questions; refusedFrom++) {
            run(service);
            List<String> expected = new ArrayList<>();
            int asked = 0;
            for (String step : whole(tier)) {
                expected.add(step);
                if ("ask".equals(step) && ++asked == refusedFrom) break;
            }
            if (expected.contains("upload")) expected.add("delete"); // our own copy does not stay in the bucket
            assertEquals(expected, log, "refused at question " + refusedFrom);
            assertEquals(MeetingRecording.STATUS_FAILED, meeting.getStatus());
            assertEquals(REASON, meeting.getError(), "the lawyer reads the reason, nothing added");
        }
    }

    @ParameterizedTest
    @EnumSource(ExternalServiceProvider.class)
    void refusedAtTheStartNothingIsQueuedAndTheRecordingStaysAsItWas(ExternalServiceProvider tier) throws Exception {
        MeetingTranscriptionService service = service(tier);
        refusedFrom = 1;
        assertEquals(REASON, assertThrows(IllegalArgumentException.class, () -> service.startTranscription(7L, LAWYER)).getMessage());
        assertEquals(MeetingRecording.STATUS_RECORDED, meeting.getStatus());
        verify(meetings, never()).beginAttempt(any(), any());

        service.fileAccess = null;
        assertThrows(IllegalArgumentException.class, () -> service.startTranscription(7L, LAWYER), "nobody can decide");
        assertEquals(List.of("ask"), log);
    }

    @Test
    void askingForTheResultOfWhatWasAlreadySentIsNotSending() throws Exception {
        MeetingTranscriptionService service = service(ExternalServiceProvider.PLATFORM);
        run(service);
        log.clear();
        refusedFrom = 1;
        assertEquals(MeetingRecording.STATUS_TRANSCRIBING, service.startTranscription(7L, LAWYER).getStatus());
        meeting.setLastPolledAt(null);
        service.refreshIfNeeded(meeting);
        assertEquals(List.of("query"), log);
    }
}
