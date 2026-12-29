// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.config.GlobalExceptionHandler;
import com.checkba.exception.FeatureNotConfiguredException;
import com.checkba.exception.LocalServiceBusyException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.net.InetSocketAddress;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * dev-board#2248: TTS cold-start model loading takes longer than the legacy 60s timeout.
 * Default read timeout must cover cold start (>=150s), and a read timeout on a reachable
 * local TTS service must surface as code 4091 (local service busy), never 4001 (missing component).
 */
class TtsColdStartTest {

    @Test
    void defaultReadTimeoutCoversColdStart() {
        SystemSettingService settings = mock(SystemSettingService.class);
        TtsService tts = new TtsService(settings);
        assertEquals(150_000, tts.readTimeoutMs());
        assertTrue(TtsService.DEFAULT_READ_TIMEOUT_MS >= 150_000);
    }

    @Test
    void slowLocalTtsThrowsLocalServiceBusyAndMapsTo4091() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/audio/speech", exchange -> {
            try {
                Thread.sleep(600);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            byte[] body = "late".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            SystemSettingService settings = mock(SystemSettingService.class);
            when(settings.get(eq("external.tts.localBaseUrl"), anyString())).thenReturn(baseUrl);
            when(settings.get(eq("external.tts.localBaseUrl"), eq((String) null))).thenReturn(baseUrl);

            TtsService tts = new TtsService(settings, 150);
            RuntimeException thrown = assertThrows(RuntimeException.class,
                    () -> tts.generateAudio("测试语音冷启动", "zf_001", "1.0"));
            assertFalse(thrown instanceof FeatureNotConfiguredException,
                    "Read timeout on a reachable TTS service must not be reported as missing component");
            LocalServiceBusyException ex = assertInstanceOf(LocalServiceBusyException.class, thrown);
            assertEquals("tts", ex.getFeature());
            assertTrue(ex.getMessage().contains("语音模型") || ex.getMessage().contains("voice model"));

            GlobalExceptionHandler handler = new GlobalExceptionHandler();
            ResponseEntity<Map<String, Object>> response = handler.handleLocalServiceBusy(ex);
            assertEquals(200, response.getStatusCode().value());
            Map<String, Object> payload = response.getBody();
            assertEquals(GlobalExceptionHandler.CODE_LOCAL_SERVICE_BUSY, payload.get("code"));
            assertEquals(4091, payload.get("code"));
            assertNotEquals(4001, payload.get("code"));
            assertEquals("tts", payload.get("feature"));
            assertInstanceOf(String.class, payload.get("message"));
        } finally {
            server.stop(0);
        }
    }
}
