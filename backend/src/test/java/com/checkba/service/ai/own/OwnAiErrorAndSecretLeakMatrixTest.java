// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.checkba.service.ai.CancellableStreamingChatModel;
import com.checkba.service.ai.OpenRouterStreamingChatModel;
import com.checkba.service.ai.StreamBackedChatModel;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end error classification, single-attempt (no retry/fallback), and secret non-leakage matrix
 * against a local fake HTTP server across Claude, OpenAI, DeepSeek, OpenRouter, and Custom transports.
 *
 * <p>Covers HTTP 401/402/403/404/429/500/529, HTTP 200 JSON error, SSE error event, closed port,
 * mid-stream cut before/after first token, blocking 401/402, and verifies an arbitrary non-{@code sk-}
 * key never appears in any exception, stack trace, {@code toString()}, or root DEBUG log line.
 */
class OwnAiErrorAndSecretLeakMatrixTest {

    private static final String ARBITRARY_KEY = "QzWeird.key/format=77_not-sk";

    private HttpServer server;
    private String baseUrl;
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final AtomicReference<HandlerAction> action = new AtomicReference<>();
    private ListAppender<ILoggingEvent> logAppender;
    private Level previousRootLevel;

    @FunctionalInterface
    interface HandlerAction {
        void handle(HttpExchange exchange) throws IOException;
    }

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "matrix-fake-http");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            action.get().handle(exchange);
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        previousRootLevel = root.getLevel();
        logAppender = new ListAppender<>();
        logAppender.start();
        root.setLevel(Level.DEBUG);
        root.addAppender(logAppender);
    }

    @AfterEach
    void tearDown() {
        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        root.detachAppender(logAppender);
        root.setLevel(previousRootLevel);
        if (logAppender != null) logAppender.stop();
        if (server != null) server.stop(0);
    }

    private static void send(HttpExchange x, int code, String contentType, String body) throws IOException {
        byte[] data = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().add("Content-Type", contentType);
        x.sendResponseHeaders(code, data.length);
        try (OutputStream out = x.getResponseBody()) {
            out.write(data);
        }
    }

    private static String ev(String event, String json) {
        return "event: " + event + "\ndata: " + json + "\n\n";
    }

    private CancellableStreamingChatModel buildModel(OwnAiProvider provider, String url) {
        return switch (provider) {
            case CLAUDE -> new ClaudeStreamingChatModel(ARBITRARY_KEY, url, "claude-opus-5-6", Duration.ofSeconds(5));
            case OPENAI -> new OpenAiResponsesChatModel(ARBITRARY_KEY, url, OwnAiProvider.OPENAI.defaultModel(), Duration.ofSeconds(5));
            case DEEPSEEK -> new OpenAiFormatChatModel(OwnAiProvider.DEEPSEEK, ARBITRARY_KEY, url, "deepseek-v4-pro", Duration.ofSeconds(5));
            case OPENROUTER -> new OpenAiFormatChatModel(OwnAiProvider.OPENROUTER, ARBITRARY_KEY, url, "deepseek/deepseek-v4-pro", Duration.ofSeconds(5));
            case CUSTOM -> new OpenAiFormatChatModel(OwnAiProvider.CUSTOM, ARBITRARY_KEY, url, "local-model", Duration.ofSeconds(5));
            case CHATGPT_PLAN, CLAUDE_PLAN -> throw new IllegalArgumentException("Plan providers use CLI transport");
        };
    }

    private Object execute(CancellableStreamingChatModel model) throws Exception {
        CompletableFuture<Object> future = new CompletableFuture<>();
        model.generateWithCanceller(List.of(UserMessage.from("t")), null, new StreamingResponseHandler<>() {
            @Override public void onNext(String token) {}
            @Override public void onComplete(Response<AiMessage> response) { future.complete(response); }
            @Override public void onError(Throwable error) { future.complete(error); }
        });
        return future.get(8, TimeUnit.SECONDS);
    }

    @Test
    void everyTransportClassifiesAllFailuresExactlyOnceWithZeroKeyLeaksInExceptionsAndDebugLogs() throws Exception {
        String errBodyFmt = "{\"error\":{\"type\":\"%s\",\"code\":\"" + ARBITRARY_KEY
                + "\",\"message\":\"bad key " + ARBITRARY_KEY + "\",\"param\":\"" + ARBITRARY_KEY
                + "\"},\"request_id\":\"" + ARBITRARY_KEY + "\"}";

        Map<Integer, String> statusToType = new LinkedHashMap<>();
        statusToType.put(401, "authentication_error");
        statusToType.put(402, "billing_error");
        statusToType.put(403, "permission_error");
        statusToType.put(404, "not_found_error");
        statusToType.put(429, "rate_limit_error");
        statusToType.put(500, "api_error");
        statusToType.put(529, "overloaded_error");

        Map<Integer, OwnAiException.Reason> expectedReason = Map.of(
                401, OwnAiException.Reason.INVALID_KEY,
                402, OwnAiException.Reason.NO_BALANCE,
                403, OwnAiException.Reason.NO_ACCESS,
                404, OwnAiException.Reason.MODEL_UNAVAILABLE,
                429, OwnAiException.Reason.RATE_LIMITED,
                500, OwnAiException.Reason.BUSY,
                529, OwnAiException.Reason.BUSY
        );

        int deadPort;
        try (ServerSocket ss = new ServerSocket(0)) {
            deadPort = ss.getLocalPort();
        }
        String deadUrl = "http://127.0.0.1:" + deadPort;

        List<Throwable> allThrowables = new ArrayList<>();

        for (OwnAiProvider provider : OwnAiProvider.values()) {
            if (provider.isPlan()) continue;
            // 1. HTTP 401, 402, 403, 404, 429, 500, 529 (single attempt each)
            for (var entry : statusToType.entrySet()) {
                bodies.clear();
                int status = entry.getKey();
                String payload = errBodyFmt.formatted(entry.getValue());
                action.set(x -> send(x, status, "application/json", payload));

                Object result = execute(buildModel(provider, baseUrl));
                OwnAiException own = assertInstanceOf(OwnAiException.class, result,
                        provider.id() + " HTTP " + status + " -> expected OwnAiException, got " + result);
                assertEquals(provider, own.provider());
                assertEquals(expectedReason.get(status), own.reason(),
                        provider.id() + " HTTP " + status + " reason mismatch");
                assertNull(own.getCause());
                assertEquals(1, bodies.size(), provider.id() + " HTTP " + status + " must only request once");
                allThrowables.add(own);
            }

            // 2. HTTP 200 with application/json error body (single attempt, NOT EmptyResponseException)
            bodies.clear();
            action.set(x -> send(x, 200, "application/json", errBodyFmt.formatted("authentication_error")));
            Object r200Json = execute(buildModel(provider, baseUrl));
            OwnAiException own200 = assertInstanceOf(OwnAiException.class, r200Json,
                    provider.id() + " HTTP 200 JSON error must classify as OwnAiException, got " + r200Json);
            assertEquals(OwnAiException.Reason.INVALID_KEY, own200.reason());
            assertEquals(1, bodies.size());
            allThrowables.add(own200);

            // 3. SSE stream error event
            bodies.clear();
            String sseError = switch (provider) {
                case CLAUDE -> ev("error", "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"x " + ARBITRARY_KEY + "\"}}");
                case OPENAI -> ev("error", "{\"type\":\"error\",\"code\":\"server_error\",\"message\":\"x " + ARBITRARY_KEY + "\"}");
                case DEEPSEEK, OPENROUTER, CUSTOM -> "data: " + errBodyFmt.formatted("overloaded_error") + "\n\n";
                case CHATGPT_PLAN, CLAUDE_PLAN -> throw new IllegalArgumentException("Plan providers use CLI transport");
            };
            action.set(x -> send(x, 200, "text/event-stream", sseError));
            Object rSseErr = execute(buildModel(provider, baseUrl));
            OwnAiException ownSse = assertInstanceOf(OwnAiException.class, rSseErr,
                    provider.id() + " SSE error must classify as OwnAiException, got " + rSseErr);
            assertEquals(OwnAiException.Reason.BUSY, ownSse.reason());
            assertEquals(1, bodies.size());
            allThrowables.add(ownSse);

            // 4. Dead port (unreachable, no retries)
            Object rDead = execute(buildModel(provider, deadUrl));
            OwnAiException ownDead = assertInstanceOf(OwnAiException.class, rDead,
                    provider.id() + " dead port must produce OwnAiException, got " + rDead);
            assertEquals(OwnAiException.Reason.UNREACHABLE, ownDead.reason());
            allThrowables.add(ownDead);

            // 5. Mid-stream cut before first token (single attempt)
            bodies.clear();
            action.set(x -> {
                x.getResponseHeaders().add("Content-Type", "text/event-stream");
                x.sendResponseHeaders(200, 100_000);
                x.getResponseBody().write(": hi\n\n".getBytes(StandardCharsets.UTF_8));
                x.getResponseBody().flush();
                try { x.close(); } catch (Exception ignored) {}
            });
            Object rCutBefore = execute(buildModel(provider, baseUrl));
            assertTrue(rCutBefore instanceof OwnAiException own && own.reason() == OwnAiException.Reason.UNREACHABLE
                            || rCutBefore instanceof OpenRouterStreamingChatModel.EmptyResponseException,
                    provider.id() + " cut before text unexpected result: " + rCutBefore);
            assertEquals(1, bodies.size(), provider.id() + " cut before text must not retry");
            if (rCutBefore instanceof Throwable t) allThrowables.add(t);

            // 6. Mid-stream cut after first token (single attempt, never reports STOP)
            bodies.clear();
            action.set(x -> {
                x.getResponseHeaders().add("Content-Type", "text/event-stream");
                x.sendResponseHeaders(200, 100_000);
                String partial = switch (provider) {
                    case CLAUDE -> ev("message_start", "{\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-opus-5-6\",\"content\":[],\"stop_reason\":null,\"stop_sequence\":null,\"usage\":{\"input_tokens\":1,\"output_tokens\":1}}}")
                            + ev("content_block_start", "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}")
                            + ev("content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"half\"}}");
                    case OPENAI -> ev("response.output_text.delta", "{\"type\":\"response.output_text.delta\",\"delta\":\"half\"}");
                    case DEEPSEEK, OPENROUTER, CUSTOM -> "data: {\"id\":\"1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"half\"}}]}\n\n";
                    case CHATGPT_PLAN, CLAUDE_PLAN -> throw new IllegalArgumentException("Plan providers use CLI transport");
                };
                x.getResponseBody().write(partial.getBytes(StandardCharsets.UTF_8));
                x.getResponseBody().flush();
                try { x.close(); } catch (Exception ignored) {}
            });
            Object rCutAfter = execute(buildModel(provider, baseUrl));
            assertTrue((rCutAfter instanceof OwnAiException own && own.reason() == OwnAiException.Reason.UNREACHABLE)
                            || (rCutAfter instanceof Response<?> resp && resp.finishReason() == FinishReason.LENGTH),
                    provider.id() + " cut after text unexpected result: " + rCutAfter);
            assertEquals(1, bodies.size(), provider.id() + " cut after text must not retry");
            if (rCutAfter instanceof Throwable t) allThrowables.add(t);

            // 7. Blocking StreamBackedChatModel 401 and 402 (single attempt, throws OwnAiException)
            bodies.clear();
            action.set(x -> send(x, 401, "application/json", errBodyFmt.formatted("authentication_error")));
            OwnAiException b401 = assertThrows(OwnAiException.class, () ->
                    new StreamBackedChatModel(buildModel(provider, baseUrl), Duration.ofSeconds(5), null, 1)
                            .generate(List.of(UserMessage.from("t"))));
            assertEquals(OwnAiException.Reason.INVALID_KEY, b401.reason());
            assertEquals(1, bodies.size());
            allThrowables.add(b401);

            bodies.clear();
            action.set(x -> send(x, 402, "application/json", errBodyFmt.formatted("billing_error")));
            OwnAiException b402 = assertThrows(OwnAiException.class, () ->
                    new StreamBackedChatModel(buildModel(provider, baseUrl), Duration.ofSeconds(5), null, 1)
                            .generate(List.of(UserMessage.from("t"))));
            assertEquals(OwnAiException.Reason.NO_BALANCE, b402.reason());
            assertEquals(1, bodies.size());
            allThrowables.add(b402);
        }

        // Verify ZERO occurrences of ARBITRARY_KEY in ALL thrown exceptions, toString(), and stack traces
        assertFalse(allThrowables.isEmpty());
        for (Throwable t : allThrowables) {
            assertFalse(String.valueOf(t.getMessage()).contains(ARBITRARY_KEY), "Key leaked in exception message");
            assertFalse(t.toString().contains(ARBITRARY_KEY), "Key leaked in exception toString");
            StringWriter sw = new StringWriter();
            t.printStackTrace(new PrintWriter(sw));
            assertFalse(sw.toString().contains(ARBITRARY_KEY), "Key leaked in stack trace");
        }

        // Verify ZERO occurrences of ARBITRARY_KEY in root DEBUG logs (excluding JDK sun.net/com.sun internals)
        for (ILoggingEvent event : List.copyOf(logAppender.list)) {
            String loggerName = event.getLoggerName();
            if (loggerName != null && (loggerName.startsWith("sun.net") || loggerName.startsWith("com.sun"))) {
                continue;
            }
            String formatted = event.getFormattedMessage()
                    + (event.getThrowableProxy() == null ? "" : ThrowableProxyUtil.asString(event.getThrowableProxy()));
            assertFalse(formatted.contains(ARBITRARY_KEY),
                    "Key leaked in log [" + event.getLevel() + " " + loggerName + "]");
        }
    }
}
