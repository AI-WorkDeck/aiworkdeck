// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.service.meeting.LocalAsrClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.http.ResponseEntity;

import java.io.File;
import java.nio.file.Files;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 语音输入接口：只走本机识别、录音转完就删、失败的话里不带识别服务的原文。 */
class LocalDictationControllerTest {

    private static final String AUDIO = Base64.getEncoder().encodeToString("声音".getBytes());

    private final LocalAsrClient asr = mock(LocalAsrClient.class);
    private final LocalDictationController controller = new LocalDictationController(asr);
    private MockedStatic<AuthController> auth;

    @BeforeEach
    void signIn() {
        auth = mockStatic(AuthController.class);
        auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(3L);
        auth.when(() -> AuthController.getUserIdFromSession(null)).thenReturn(null);
        status(LocalAsrClient.Status.READY);
    }

    @AfterEach
    void close() {
        auth.close();
    }

    private void status(LocalAsrClient.Status status) {
        LocalAsrClient.ProbeResult probe = mock(LocalAsrClient.ProbeResult.class);
        when(probe.ready()).thenReturn(status == LocalAsrClient.Status.READY);
        when(probe.status()).thenReturn(status);
        when(probe.message()).thenReturn("现在用不了");
        when(asr.probe()).thenReturn(probe);
    }

    private ResponseEntity<?> dictate(String audio, String format) {
        return controller.dictate(new LocalDictationController.DictationRequest(audio, format), "s");
    }

    private void refused(String status, ResponseEntity<?> response) throws Exception {
        Map<?, ?> body = (Map<?, ?>) response.getBody();
        assertEquals(1, body.get("code"));
        assertEquals(status, body.get("status"));
        for (String marker : new String[]{"登录", "未授权", "请先"}) {
            assertFalse(body.get("message").toString().contains(marker), "会被前端当成掉线：" + body.get("message"));
        }
        verify(asr, never()).transcribe(any());
    }

    @Test
    void needsSignIn() throws Exception {
        assertEquals(401, controller.dictate(new LocalDictationController.DictationRequest(AUDIO, "webm"), null)
                .getStatusCode().value());
        verify(asr, never()).transcribe(any());
    }

    @Test
    void transcribesAndDeletesTheRecording() throws Exception {
        AtomicReference<File> seen = new AtomicReference<>();
        when(asr.transcribe(any())).thenAnswer(call -> {
            File file = call.getArgument(0);
            seen.set(file);
            assertEquals("声音", Files.readString(file.toPath()));
            assertTrue(file.getName().endsWith(".webm"));
            return "{\"text\":\" 请看第二条。 \"}";
        });
        assertEquals(Map.of("code", 0, "text", "请看第二条。"), dictate(AUDIO, "WEBM").getBody());
        assertFalse(seen.get().exists());
        verify(asr).userAsked();
    }

    @Test
    void stillTriesWhenTheServiceIsNotRunningYet() throws Exception {
        status(LocalAsrClient.Status.SERVICE_DOWN);
        when(asr.transcribe(any())).thenReturn("{\"text\":\"好\"}");
        assertEquals(Map.of("code", 0, "text", "好"), dictate(AUDIO, "webm").getBody());
    }

    @Test
    void refusesWhenNotInstalledBusyOrUnreadable() throws Exception {
        refused("INVALID", dictate(AUDIO, "../x"));
        refused("INVALID", dictate("不是音频", "webm"));
        refused("INVALID", dictate("", "webm"));
        refused("INVALID", dictate(null, null));
        refused("INVALID", dictate("A".repeat(LocalDictationController.MAX_BYTES / 3 * 4 + 8), "webm"));
        when(asr.busy()).thenReturn(true);
        refused("BUSY", dictate(AUDIO, "webm"));
        status(LocalAsrClient.Status.MODEL_MISSING);
        refused("MODEL_MISSING", dictate(AUDIO, "webm"));
    }

    @Test
    void failureKeepsTheServiceTextOutAndDeletesTheRecording() throws Exception {
        AtomicReference<File> seen = new AtomicReference<>();
        when(asr.transcribe(any())).thenAnswer(call -> {
            seen.set(call.getArgument(0));
            throw new IllegalStateException("当事人张三说的话");
        });
        Map<?, ?> body = (Map<?, ?>) dictate(AUDIO, "webm").getBody();
        assertEquals("FAILED", body.get("status"));
        assertFalse(body.toString().contains("张三"));
        assertFalse(seen.get().exists());
    }
}
