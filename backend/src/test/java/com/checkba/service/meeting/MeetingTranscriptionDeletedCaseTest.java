// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.meeting;

import com.checkba.model.entity.MeetingRecording;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.MeetingRecordingRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.ProjectCleanupService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.platform.ExternalProviderResolver;
import com.checkba.service.platform.ExternalServiceProvider;
import com.checkba.service.platform.PlatformGatewayClient;
import com.checkba.storage.ProjectStorageResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** 转写途中案卷（连同录音那一行）被删：停下，不再上传、不再提交，已经传上去的中转录音删掉（dev-board#3032）。 */
class MeetingTranscriptionDeletedCaseTest {
    private static final String KEY = "awd-meetings/1/7.mp3";

    private final MeetingRecordingRepository meetings = MeetingTranscriptionTestPersistence.repository();
    private final MeetingAudioTranscoder transcoder = mock(MeetingAudioTranscoder.class);
    private final TingwuClient tingwu = mock(TingwuClient.class);
    private final MeetingOssClient oss = mock(MeetingOssClient.class);
    private final PlatformGatewayClient gateway = mock(PlatformGatewayClient.class);
    private final LocalAsrClient local = mock(LocalAsrClient.class);
    private final MeetingTranscriptionService.BinaryUploader uploader = mock(MeetingTranscriptionService.BinaryUploader.class);
    private final ProjectCleanupService cleanups = mock(ProjectCleanupService.class);
    private final ExternalProviderResolver resolver = mock(ExternalProviderResolver.class);
    private MeetingTranscriptionService service;
    private Path audio;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp(@TempDir Path dir) throws Exception {
        audio = Files.write(dir.resolve("audio.mp3"), new byte[360_000]);
        ProjectFile file = new ProjectFile();
        file.setId(11L);
        file.setFilePath("projects/1/audio.mp3");
        ProjectFileRepository files = mock(ProjectFileRepository.class);
        when(files.findById(11L)).thenReturn(Optional.of(file));
        ProjectStorageResolver storage = mock(ProjectStorageResolver.class);
        when(storage.resolve(anyString())).thenReturn(audio);
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), anyString())).thenReturn("x");
        when(settings.get(eq(MeetingRecordingNotice.KEY_ACKNOWLEDGED_AT), anyString())).thenReturn("2026-12-01T00:00:00");
        when(settings.get(eq(MeetingRecordingNotice.KEY_VERSION), anyString())).thenReturn(MeetingRecordingNotice.VERSION);
        when(transcoder.toMp3(any(), any())).thenReturn(audio.toFile());
        when(meetings.save(any())).thenAnswer(call -> call.getArgument(0));
        service = new MeetingTranscriptionService(meetings, files, storage, settings, transcoder, tingwu, oss, resolver, gateway, local,
                url -> "{}", uploader, MeetingTranscriptionService.DEFAULT_TRANSCODE_TIMEOUT, "", "", "", "", "");
        service.recheckEvery = Duration.ofMillis(20);
        service.cleanups = mock(ObjectProvider.class);
        when(service.cleanups.getObject()).thenReturn(cleanups);
        when(service.cleanups.getIfAvailable()).thenReturn(cleanups);
        MeetingRecording recording = new MeetingRecording();
        recording.setId(7L);
        recording.setProjectId(1L);
        recording.setTitle("会议");
        recording.setAudioFileId(11L);
        recording.setStatus(MeetingRecording.STATUS_RECORDED);
        recording.setCreatedBy(3L);
        recording.setDurationMs(60_000L);
        when(meetings.findById(7L)).thenReturn(Optional.of(recording));
    }

    private void caseDeleted() { when(meetings.findById(7L)).thenReturn(Optional.empty()); }

    /** 提交转写并等后台那一遍跑完。 */
    private void transcribe(ExternalServiceProvider tier) throws Exception {
        when(resolver.resolve(anyString())).thenReturn(tier);
        when(local.probe()).thenReturn(new LocalAsrClient.ProbeResult(LocalAsrClient.Status.READY, "http://127.0.0.1:1", "m", false, "", ""));
        when(gateway.connected()).thenReturn(true);
        service.startTranscription(7L);
        // 后台只有一个线程：排在它后面的空活跑到了，它就跑完了
        ((java.util.concurrent.ExecutorService) ReflectionTestUtils.getField(service, "executor")).submit(() -> { }).get(10, TimeUnit.SECONDS);
    }

    @Test void onThisComputerItDoesNotStartOnceTheCaseIsGone() throws Exception {
        when(transcoder.toMp3(any(), any())).thenAnswer(call -> { caseDeleted(); return audio.toFile(); });
        transcribe(ExternalServiceProvider.LOCAL);
        verify(transcoder).toMp3(any(), any());
        verify(local, never()).transcribe(any());
    }

    @Test void onThisComputerItStopsWhenTheCaseGoesHalfWay() throws Exception {
        CountDownLatch stopped = new CountDownLatch(1);
        when(local.transcribe(any())).thenAnswer(call -> {
            caseDeleted();
            try {
                Thread.sleep(3_000);
            } catch (InterruptedException e) {
                stopped.countDown();
                throw e;
            }
            return "{}";
        });
        transcribe(ExternalServiceProvider.LOCAL);
        verify(local).transcribe(any());
        assertTrue(stopped.await(1, TimeUnit.SECONDS), "案卷已删，识别还在跑");
    }

    @Test void aFailureOnThisComputerStillSaysWhy() throws Exception {
        MeetingRecording recording = meetings.findById(7L).orElseThrow();
        when(local.transcribe(any())).thenThrow(new IllegalStateException("模型没有下载"));
        transcribe(ExternalServiceProvider.LOCAL);
        assertEquals(MeetingRecording.STATUS_FAILED, recording.getStatus());
        assertEquals("本机转写失败: 模型没有下载", recording.getError());
    }

    @Test void nothingIsUploadedToThePlatformOnceTheCaseIsGone() throws Exception {
        when(gateway.postJson(eq("/api/gateway/asr/ticket"), any(), anyBoolean(), anyInt())).thenAnswer(call -> {
            caseDeleted();
            return new ObjectMapper().readTree("{\"objectKey\":\"k\",\"uploadUrl\":\"u\",\"contentType\":\"audio/mpeg\"}");
        });
        transcribe(ExternalServiceProvider.PLATFORM);
        verify(gateway).postJson(eq("/api/gateway/asr/ticket"), any(), anyBoolean(), anyInt());
        verify(uploader, never()).put(any(), any(), any());
    }

    @Test void theCopySentThroughTheOwnBucketIsRemovedWhenTheCaseGoesDuringTheUpload() throws Exception {
        when(oss.uploadAndSign(any(), anyString(), any(), any())).thenAnswer(call -> { caseDeleted(); return "https://signed"; });
        transcribe(ExternalServiceProvider.BYOK);
        verify(tingwu, never()).submitTask(any(), any());
        verify(oss).delete(any(), eq(List.of(KEY)));
        verify(cleanups, never()).recordingLeft(anyLong(), any());
    }

    /** 上传本身出错也可能已经传上去了一部分。 */
    @Test void soIsItWhenTheUploadOrTheSubmissionFails() throws Exception {
        when(oss.uploadAndSign(any(), anyString(), any(), any())).thenAnswer(call -> { caseDeleted(); throw new java.io.IOException("reset"); });
        transcribe(ExternalServiceProvider.BYOK);
        verify(oss).delete(any(), eq(List.of(KEY)));
    }

    @Test void andWhenTheSubmissionFails() throws Exception {
        when(tingwu.submitTask(any(), any())).thenAnswer(call -> { caseDeleted(); throw new java.io.IOException("reset"); });
        transcribe(ExternalServiceProvider.BYOK);
        verify(oss).delete(any(), eq(List.of(KEY)));
    }

    /** 听悟要等一会儿才来取录音，提交成功后不能马上删。 */
    @Test void itStaysOnceTheTaskIsSubmitted() throws Exception {
        when(tingwu.submitTask(any(), any())).thenReturn("task-1");
        transcribe(ExternalServiceProvider.BYOK);
        assertEquals("task-1", meetings.findById(7L).orElseThrow().getTingwuTaskId());
        verify(oss, never()).delete(any(), any());
        verify(oss, never()).deleteQuietly(any(), any());
    }

    /** 案卷还在时，没收到回应的提交可能已经建了任务，听悟还要来取录音。 */
    @Test void itStaysWhileTheCaseIsThere() throws Exception {
        when(tingwu.submitTask(any(), any())).thenThrow(new java.io.IOException("reset"));
        transcribe(ExternalServiceProvider.BYOK);
        verify(tingwu).submitTask(any(), any());
        verify(oss, never()).delete(any(), any());
        verify(oss, never()).deleteQuietly(any(), any());
    }

    @Test void aCopyThatCannotBeRemovedIsRemembered() throws Exception {
        when(oss.uploadAndSign(any(), anyString(), any(), any())).thenAnswer(call -> { caseDeleted(); return "https://signed"; });
        doThrow(new java.io.IOException("offline")).when(oss).delete(any(), any());
        transcribe(ExternalServiceProvider.BYOK);
        verify(cleanups).recordingLeft(1L, KEY);
    }
}
