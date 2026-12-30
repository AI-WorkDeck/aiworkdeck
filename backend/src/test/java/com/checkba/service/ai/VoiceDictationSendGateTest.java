// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.service.ProjectFileAccessService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** dev-board#484: speech recorded for a project goes out only while that project may use voice input. */
class VoiceDictationSendGateTest {
    static final String REASON = "synthetic reason";
    static final String AUDIO = Base64.getEncoder().encodeToString(new byte[16]);
    final AtomicInteger requests = new AtomicInteger(), asked = new AtomicInteger();
    final ProjectFileAccessService access = mock(ProjectFileAccessService.class);
    HttpServer server;
    VoiceDictationService service;
    volatile int refusedFrom;
    volatile String heard = "nine o'clock";
    volatile boolean priceTooLow;

    @BeforeEach void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            requests.incrementAndGet();
            if (priceTooLow && requests.get() == 1) {
                byte[] refusal = "{\"error\":{\"message\":\"no available model provider\"}}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(503, refusal.length); exchange.getResponseBody().write(refusal); exchange.close();
                return;
            }
            byte[] body = ("{\"choices\":[{\"message\":{\"content\":\"" + heard + "\"}}]}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length); exchange.getResponseBody().write(body); exchange.close();
        });
        server.start();
        PlatformAiChannel channel = mock(PlatformAiChannel.class);
        when(channel.resolveFor(1L)).thenReturn(new PlatformAiKeyService.Resolved("synthetic", "fp", 1.0));
        service = new VoiceDictationService(channel, mock(PlatformCreditsGate.class),
                "http://127.0.0.1:" + server.getAddress().getPort(), "xiaomi/mimo-v2.6-flash");
        service.setFileAccessForTest(access);
        when(access.dictationRefusal(5L, 1L)).thenAnswer(i -> refusedFrom > 0 && asked.incrementAndGet() >= refusedFrom ? REASON : null);
    }

    @AfterEach void stop() { server.stop(0); }

    void refusedAt(int question, int sentBefore) {
        requests.set(0); asked.set(0); refusedFrom = question;
        assertEquals(REASON, assertThrows(IllegalStateException.class, () -> service.transcribe(1L, 5L, AUDIO, "wav", 1000)).getMessage());
        assertEquals(sentBefore, requests.get());
    }

    @Test void speechLeavesOnlyWhileTheProjectAllowsIt() {
        assertEquals("nine o'clock", service.transcribe(1L, 5L, AUDIO, "wav", 1000).text());
        assertEquals(1, requests.get());
        refusedAt(1, 0);
        refusedAt(2, 0); // closed while the balance and the key were being looked up
        heard = "";      // nothing heard: it is sent a second time
        refusedAt(3, 1);
    }

    /** A request turned down over its price is sent once more with another price: that is a second sending. */
    @Test void theSecondSendingAfterAPriceRefusalAsksAgain() {
        OpenRouterStandardPrices prices = mock(OpenRouterStandardPrices.class);
        when(prices.of(any())).thenReturn(new OpenRouterStandardPrices.Price(1, 1));
        service.setStandardPricesForTest(prices);
        service.openRouterEndpointForTest = "http://127.0.0.1:" + server.getAddress().getPort();
        priceTooLow = true;
        assertEquals("nine o'clock", service.transcribe(1L, 5L, AUDIO, "wav", 1000).text());
        assertEquals(2, requests.get());
        refusedAt(3, 1);
    }

    @Test void withoutAnyoneToDecideNothingIsSent() {
        service.setFileAccessForTest(null);
        assertThrows(IllegalStateException.class, () -> service.transcribe(1L, 5L, AUDIO, "wav", 1000));
        assertEquals(0, requests.get());
    }
}
