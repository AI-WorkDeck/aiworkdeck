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
}
