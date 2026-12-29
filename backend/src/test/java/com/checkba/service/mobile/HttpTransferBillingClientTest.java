// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 报价解析（dev-board#2637）：精确价可有可无，但没有报价绝不能变成 0。 */
class HttpTransferBillingClientTest {

    @Test
    void quoteWithoutPriceFailsInsteadOfLookingFree() throws Exception {
        AtomicReference<String> reply = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] bytes = reply.get().getBytes(StandardCharsets.UTF_8);
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            HttpTransferBillingClient client = new HttpTransferBillingClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "synthetic", new ObjectMapper());
            reply.set("{\"credits\":1,\"exactCents\":0.0437,\"balanceCents\":500}");
            assertEquals(new TransferBillingClient.QuoteResult(1, 0.0437, 500L), client.quote("a", 4));
            reply.set("{\"credits\":0,\"exactCents\":0}");
            assertEquals(new TransferBillingClient.QuoteResult(0, 0.0, null), client.quote("a", 4));
            reply.set("{\"credits\":1,\"currency\":\"USD\"}");
            assertEquals("USD", client.quote("a", 4).currency());
            reply.set("{\"credits\":1,\"currency\":\"EUR\"}");
            assertEquals(null, client.quote("a", 4).currency());
            reply.set("{\"credits\":1}");
            assertEquals(new TransferBillingClient.QuoteResult(1, null, null), client.quote("a", 4));
            for (String none : new String[]{"{}", "{\"credits\":null}"}) {
                reply.set(none);
                assertThrows(TransferBillingClient.TransferBillingException.class, () -> client.quote("a", 4), none);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void repliesAreLoggedByCodeOnly() throws Exception {
        AtomicReference<String> reply = new AtomicReference<>();
        java.util.concurrent.atomic.AtomicInteger status = new java.util.concurrent.atomic.AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] bytes = reply.get().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(status.get(), bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try (var logs = new com.checkba.util.CapturedLogs("com.checkba")) {
            HttpTransferBillingClient client = new HttpTransferBillingClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "synthetic", new ObjectMapper());
            status.set(200);
            reply.set(com.checkba.util.CapturedLogs.MARK);
            assertThrows(TransferBillingClient.TransferBillingException.class, () -> client.quote("a", 4));
            status.set(500);
            reply.set("{\"error\":\"server_error\",\"message\":\"" + com.checkba.util.CapturedLogs.MARK + "\"}");
            assertThrows(TransferBillingClient.TransferBillingException.class, () -> client.quote("a", 4));
            logs.assertClean("响应解析失败: body=[", "调用失败: HTTP 500 code=server_error");
        } finally {
            server.stop(0);
        }
    }
}
