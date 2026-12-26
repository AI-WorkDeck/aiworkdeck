// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.CancellableStreamingChatModel;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** A long task keeps the account it started with; once that account is removed or changed, its old key sends nothing. */
class OwnAiRoutingStaleAccountTest {

    private static final List<ChatMessage> HI = List.of(UserMessage.from("hi"));

    /** Every way to send a request on a model that was built earlier. */
    private static final Map<String, BiConsumer<CancellableStreamingChatModel, StreamingResponseHandler<AiMessage>>> SENDS = Map.of(
            "generate", (m, h) -> m.generate(HI, h),
            "generate with tools", (m, h) -> m.generate(HI, List.of(), h),
            "with canceller", (m, h) -> m.generateWithCanceller(HI, null, h),
            "for blocking", (m, h) -> m.generateForBlocking(HI, null, 512, h),
            "consult round", (m, h) -> m.consultRound(HI, null, null, h),
            "one shot", (m, h) -> m.oneShot().generateWithCanceller(HI, null, h));

    private final AtomicInteger requests = new AtomicInteger();
    private HttpServer server;
    private OwnAiAccounts accounts;
    private OwnAiSelection selection;
    private OwnAiRouting routing;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            requests.incrementAndGet();
            x.getRequestBody().readAllBytes();
            x.sendResponseHeaders(400, -1);
            x.close();
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        SystemSettingService settings = mock(SystemSettingService.class);
        Map<String, String> db = new HashMap<>();
        when(settings.get(anyString(), any())).thenAnswer(inv -> db.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        doAnswer(inv -> { db.put(inv.getArgument(0), inv.getArgument(1)); return null; }).when(settings).set(anyString(), anyString());
        accounts = new OwnAiAccounts();
        accounts.replaceAll(all(url));
        selection = new OwnAiSelection(accounts, settings, true);
        selection.setModels("custom", "local-main", "local-aux");
        routing = new OwnAiRouting(accounts, selection, Map.of(
                OwnAiProvider.DEEPSEEK, url, OwnAiProvider.OPENAI, url, OwnAiProvider.CLAUDE, url, OwnAiProvider.OPENROUTER, url));
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private static Map<String, OwnAiAccounts.Account> all(String url) {
        var out = new HashMap<String, OwnAiAccounts.Account>();
        for (OwnAiProvider p : OwnAiProvider.values()) {
            out.put(p.id(), new OwnAiAccounts.Account("old-synthetic-key", p == OwnAiProvider.CUSTOM ? url : null));
        }
        return out;
    }

    private void change(String provider, OwnAiAccounts.Account next) {
        var out = new HashMap<>(all(accounts.find("custom").orElseThrow().baseUrl()));
        if (next == null) out.remove(provider); else out.put(provider, next);
        accounts.replaceAll(out);
    }

    private static Throwable send(BiConsumer<CancellableStreamingChatModel, StreamingResponseHandler<AiMessage>> how,
                                  CancellableStreamingChatModel model) throws Exception {
        var done = new CompletableFuture<Throwable>();
        how.accept(model, new StreamingResponseHandler<>() {
            @Override public void onNext(String token) { }
            @Override public void onComplete(Response<AiMessage> response) { done.complete(null); }
            @Override public void onError(Throwable error) { done.complete(error); }
        });
        return done.get(10, TimeUnit.SECONDS);
    }

    @ParameterizedTest
    @EnumSource(value = OwnAiProvider.class, mode = EnumSource.Mode.EXCLUDE, names = {"CHATGPT_PLAN", "CLAUDE_PLAN"})
    void aRemovedOrChangedAccountSendsNothingMore(OwnAiProvider provider) throws Exception {
        selection.setActive(provider.id());
        CancellableStreamingChatModel streaming = routing.streaming(null, Duration.ofSeconds(5));
        ChatLanguageModel blocking = routing.blocking(null, Duration.ofSeconds(5), 512);
        String url = accounts.find("custom").orElseThrow().baseUrl();

        var changes = new HashMap<OwnAiException.Reason, OwnAiAccounts.Account>();
        changes.put(OwnAiException.Reason.OTHER,
                new OwnAiAccounts.Account("new-synthetic-key", provider == OwnAiProvider.CUSTOM ? url : null));
        if (provider != OwnAiProvider.CUSTOM) changes.put(OwnAiException.Reason.NO_KEY, null);
        for (var c : changes.entrySet()) {
            change(provider.id(), c.getValue());
            for (var how : SENDS.entrySet()) {
                Throwable error = send(how.getValue(), streaming);
                assertTrue(String.valueOf(error).contains("AI_OWN_ACCOUNT:" + provider.id() + ":" + c.getKey().code()),
                        how.getKey() + ": " + error);
            }
            Throwable error = assertThrows(RuntimeException.class, () -> blocking.generate(HI));
            assertTrue(error.toString().contains("AI_OWN_ACCOUNT:" + provider.id() + ":" + c.getKey().code()), error.toString());
            assertEquals(0, requests.get(), "nothing was sent with the old key");
        }
    }

    @Test
    void aNewAddressOrARemovedCustomServiceSendsNothingMore() throws Exception {
        selection.setActive("custom");
        CancellableStreamingChatModel model = routing.streaming(null, Duration.ofSeconds(5));
        change("custom", new OwnAiAccounts.Account("old-synthetic-key", "http://127.0.0.1:9"));
        for (var how : SENDS.values()) assertInstanceOf(OwnAiException.class, send(how, model));
        accounts.replaceAll(Map.of());
        for (var how : SENDS.values()) {
            assertEquals(OwnAiException.Reason.NO_KEY, assertInstanceOf(OwnAiException.class, send(how, model)).reason());
        }
        assertEquals(0, requests.get());
    }

    @ParameterizedTest
    @EnumSource(value = OwnAiProvider.class, mode = EnumSource.Mode.EXCLUDE, names = {"CHATGPT_PLAN", "CLAUDE_PLAN"})
    void switchingTheCurrentAccountOrSavingAnotherLeavesARunningTaskAlone(OwnAiProvider provider) throws Exception {
        selection.setActive(provider.id());
        CancellableStreamingChatModel model = routing.streaming(null, Duration.ofSeconds(5));
        String other = provider == OwnAiProvider.CLAUDE ? "openai" : "claude";
        change(other, new OwnAiAccounts.Account("another-synthetic-key", null));
        for (String now : new String[]{other, null}) {
            selection.setActive(now);
            for (var how : SENDS.entrySet()) {
                int before = requests.get();
                send(how.getValue(), model);
                assertTrue(requests.get() > before, how.getKey() + " still reaches the account the task started with");
            }
        }
    }
}
