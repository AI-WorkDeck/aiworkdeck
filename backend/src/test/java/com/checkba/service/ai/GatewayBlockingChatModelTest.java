// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import dev.ai4j.openai4j.OpenAiHttpException;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * dev-board#3172 Item 1: non-streaming website gateway client never silently retries a dropped connection,
 * never reuses a peer-closed idle socket, and sends a fresh X-Request-Id per call.
 */
class GatewayBlockingChatModelTest {

    private static final String OK_JSON = "{\"id\":\"cmpl-1\",\"object\":\"chat.completion\",\"created\":1,"
            + "\"model\":\"test-model\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
            + "\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":2,\"total_tokens\":7}}";

    private static String readHttpRequest(Socket socket, List<String> requestIds, List<String> connections) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        String requestLine = reader.readLine();
        if (requestLine == null) return null;
        int contentLength = 0;
        String reqId = null;
        String conn = null;
        String line;
        while ((line = reader.readLine()) != null && !line.isEmpty()) {
            String lower = line.toLowerCase();
            if (lower.startsWith("content-length:")) {
                contentLength = Integer.parseInt(line.substring("content-length:".length()).trim());
            } else if (lower.startsWith("x-request-id:")) {
                reqId = line.substring("x-request-id:".length()).trim();
            } else if (lower.startsWith("connection:")) {
                conn = line.substring("connection:".length()).trim().toLowerCase();
            }
        }
        char[] body = new char[contentLength];
        int read = 0;
        while (read < contentLength) {
            int n = reader.read(body, read, contentLength - read);
            if (n < 0) break;
            read += n;
        }
        requestIds.add(reqId);
        connections.add(conn);
        return requestLine;
    }

    private static void writeJsonResponse(Socket socket, int code, String reason, String body, boolean sendKeepAliveHeader) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String headers = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: application/json\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + (sendKeepAliveHeader ? "Connection: keep-alive\r\n" : "Connection: close\r\n")
                + "\r\n";
        OutputStream out = socket.getOutputStream();
        out.write(headers.getBytes(StandardCharsets.UTF_8));
        out.write(bytes);
        out.flush();
    }

    @Test
    @DisplayName("dev-board#3172 Item 1：网关收下请求后断开，不静默重发（2 次调用 = 2 次 POST，不是 3 次），每次带独立 X-Request-Id")
    void neverSilentlyRetriesWhenGatewayDropsAfterAccepting() throws Exception {
        AtomicInteger posts = new AtomicInteger();
        List<String> requestIds = Collections.synchronizedList(new ArrayList<>());
        List<String> connections = Collections.synchronizedList(new ArrayList<>());

        try (ServerSocket server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            Thread worker = new Thread(() -> {
                while (!server.isClosed()) {
                    try (Socket s = server.accept()) {
                        s.setSoTimeout(3_000);
                        // Keep reading on the same TCP socket if the client sent keep-alive,
                        // reproducing the exact closeSecond condition (request #2 dropped after accept).
                        while (true) {
                            String line = readHttpRequest(s, requestIds, connections);
                            if (line == null) break;
                            int n = posts.incrementAndGet();
                            if (n == 1) {
                                writeJsonResponse(s, 200, "OK", OK_JSON, true);
                                if ("close".equals(connections.get(connections.size() - 1))) break;
                            } else {
                                // n >= 2: peer accepted the POST and closes the socket without responding
                                break;
                            }
                        }
                    } catch (IOException ignored) {
                        if (server.isClosed()) break;
                    }
                }
            }, "test-gw-drop");
            worker.setDaemon(true);
            worker.start();

            GatewayBlockingChatModel model = new GatewayBlockingChatModel(
                    "awdai_test_key", "http://127.0.0.1:" + server.getLocalPort() + "/v1",
                    "test-model", Duration.ofSeconds(5), 256, Map.of());

            assertTrue(ChatModelFactory.isWebsiteGateway(model));
            assertEquals("ok", model.generate(List.of(UserMessage.from("first"))).content().text());
            assertThrows(RuntimeException.class, () -> model.generate(List.of(UserMessage.from("second"))));

            assertEquals(2, posts.get(), "dropped second call must not trigger OkHttp silent retry");
            assertEquals(2, requestIds.size());
            assertNotNull(requestIds.get(0));
            assertNotNull(requestIds.get(1));
            assertNotEquals(requestIds.get(0), requestIds.get(1), "each call carries a fresh X-Request-Id");
            assertEquals(List.of("close", "close"), connections, "gateway client disables keep-alive reuse");
        }
    }

    @Test
    @DisplayName("dev-board#3172 Item 1：对端关掉前一条连接后，下一次调用新开连接直接成功，不因复用死连接平白报错")
    void peerClosedIdleConnectionNeverCausesSpuriousFailureOnNextCall() throws Exception {
        AtomicInteger socketsAccepted = new AtomicInteger();
        AtomicInteger posts = new AtomicInteger();
        List<String> requestIds = Collections.synchronizedList(new ArrayList<>());
        List<String> connections = Collections.synchronizedList(new ArrayList<>());

        try (ServerSocket server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            Thread worker = new Thread(() -> {
                while (!server.isClosed()) {
                    try (Socket s = server.accept()) {
                        socketsAccepted.incrementAndGet();
                        s.setSoTimeout(3_000);
                        String line = readHttpRequest(s, requestIds, connections);
                        if (line == null) continue;
                        posts.incrementAndGet();
                        // Even if the server replies with keep-alive and then closes the socket immediately,
                        // GatewayBlockingChatModel does not pool idle sockets, so call 2 opens a fresh connection.
                        writeJsonResponse(s, 200, "OK", OK_JSON, true);
                    } catch (IOException ignored) {
                        if (server.isClosed()) break;
                    }
                }
            }, "test-gw-idle");
            worker.setDaemon(true);
            worker.start();

            GatewayBlockingChatModel model = new GatewayBlockingChatModel(
                    "awdai_test_key", "http://127.0.0.1:" + server.getLocalPort() + "/v1",
                    "test-model", Duration.ofSeconds(5), 256, Map.of());

            assertEquals("ok", model.generate(List.of(UserMessage.from("call-1"))).content().text());
            Thread.sleep(50); // Let server finish closing socket #1
            assertEquals("ok", model.generate(List.of(UserMessage.from("call-2"))).content().text());

            assertEquals(2, posts.get());
            assertEquals(2, socketsAccepted.get(), "second call must open a fresh TCP socket instead of reusing a stale one");
        }
    }

    @Test
    @DisplayName("dev-board#3172 Item 1：非 2xx 原样抛出 OpenAiHttpException，只发 1 次")
    void non2xxThrowsOpenAiHttpExceptionOnce() throws Exception {
        AtomicInteger posts = new AtomicInteger();
        List<String> requestIds = Collections.synchronizedList(new ArrayList<>());
        List<String> connections = Collections.synchronizedList(new ArrayList<>());
        String body503 = "{\"error\":\"usage_pending\",\"message\":\"Usage is still being settled\"}";

        try (ServerSocket server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            Thread worker = new Thread(() -> {
                while (!server.isClosed()) {
                    try (Socket s = server.accept()) {
                        s.setSoTimeout(3_000);
                        if (readHttpRequest(s, requestIds, connections) == null) continue;
                        posts.incrementAndGet();
                        writeJsonResponse(s, 503, "Service Unavailable", body503, false);
                    } catch (IOException ignored) {
                        if (server.isClosed()) break;
                    }
                }
            }, "test-gw-503");
            worker.setDaemon(true);
            worker.start();

            GatewayBlockingChatModel model = new GatewayBlockingChatModel(
                    "awdai_test_key", "http://127.0.0.1:" + server.getLocalPort() + "/v1",
                    "test-model", Duration.ofSeconds(5), 256, Map.of());

            OpenAiHttpException ex = assertThrows(OpenAiHttpException.class,
                    () -> model.generate(List.of(UserMessage.from("check-503"))));
            assertEquals(503, ex.code());
            assertEquals(body503, ex.getMessage());
            assertEquals(1, posts.get());
        }
    }
}
