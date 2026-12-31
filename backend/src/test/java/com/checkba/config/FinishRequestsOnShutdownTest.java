// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.config;

import com.checkba.service.ai.AgentOrchestrator;
import com.checkba.service.ai.AgentRunStateService;
import com.checkba.service.ai.SseEmitterService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.context.LifecycleAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** dev-board#3198: a server finishes what it is answering before it stops, for at most 30 seconds; the desktop does not wait. */
class FinishRequestsOnShutdownTest {

    static final Set<String> ANSWERING = ConcurrentHashMap.newKeySet();

    @Configuration
    @ImportAutoConfiguration({LifecycleAutoConfiguration.class, ServletWebServerFactoryAutoConfiguration.class,
            DispatcherServletAutoConfiguration.class, WebMvcAutoConfiguration.class,
            HttpMessageConvertersAutoConfiguration.class, JacksonAutoConfiguration.class})
    @Import({SseEmitterService.class, FinishRequestsOnShutdown.class, AsyncExecutorConfig.class, Endpoints.class})
    static class App {}

    /** Registered as ready-made objects: as beans Spring would inject the real class's fields into the mock. */
    private static void mocks(ConfigurableApplicationContext context) {
        AgentOrchestrator orchestrator = mock(AgentOrchestrator.class);
        when(orchestrator.hasActiveRun(anyString())).thenAnswer(call -> ANSWERING.contains(call.<String>getArgument(0)));
        when(orchestrator.activeRunCount()).thenAnswer(call -> ANSWERING.size());
        context.getBeanFactory().registerSingleton("orchestrator", orchestrator);
        context.getBeanFactory().registerSingleton("runStates", mock(AgentRunStateService.class));
    }

    @RestController
    static class Endpoints {
        private final SseEmitterService streams;
        Endpoints(SseEmitterService streams) { this.streams = streams; }
        @GetMapping("/t/answering") SseEmitter answering() { return streams.createConnection("answering"); }
        @GetMapping("/t/idle") SseEmitter idle() { return streams.createConnection("idle"); }
        @GetMapping("/t/slow") String slow() throws InterruptedException { Thread.sleep(1500); return "done"; }
    }

    private final HttpClient client = HttpClient.newHttpClient();

    private static List<PropertySource<?>> yaml(String file) throws Exception {
        return new YamlPropertySourceLoader().load(file, new ClassPathResource(file));
    }

    private static Object setting(String file, String key) throws Exception {
        return yaml(file).stream().map(s -> s.getProperty(key)).filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }

    /** Starts with the shutdown settings the given file really ships with. */
    private static ConfigurableApplicationContext start(String file, String... overrides) throws Exception {
        ANSWERING.clear();
        List<String> properties = new ArrayList<>(List.of("server.port=0", "server.address=127.0.0.1", "spring.main.banner-mode=off"));
        for (String key : List.of("server.shutdown", "spring.lifecycle.timeout-per-shutdown-phase",
                "awd.shutdown.finish-requests", "awd.shutdown.answer-within")) {
            Object value = setting(file, key);
            if (value != null) properties.add(key + "=" + value);
        }
        properties.addAll(List.of(overrides));
        return new SpringApplicationBuilder(App.class).web(WebApplicationType.SERVLET)
                .initializers(FinishRequestsOnShutdownTest::mocks)
                .properties(properties.toArray(String[]::new)).run();
    }

    private HttpRequest get(ConfigurableApplicationContext context, String path) {
        int port = ((WebServerApplicationContext) context).getWebServer().getPort();
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).build();
    }

    private InputStream open(ConfigurableApplicationContext context, String path) throws Exception {
        InputStream body = client.send(get(context, path), HttpResponse.BodyHandlers.ofInputStream()).body();
        assertTrue(body.read() >= 0, path + " is open");
        return body;
    }

    private static CompletableFuture<Long> close(ConfigurableApplicationContext context) {
        return CompletableFuture.supplyAsync(() -> {
            long start = System.nanoTime();
            context.close();
            return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        });
    }

    @Test
    void serverFinishesTheAnswerAndTheRequestBeforeItStops() throws Exception {
        ConfigurableApplicationContext context = start("application-ops.yml");
        SseEmitterService streams = context.getBean(SseEmitterService.class);
        AgentRunStateService runStates = context.getBean(AgentRunStateService.class);
        ThreadPoolTaskExecutor turns = context.getBean("taskExecutor", ThreadPoolTaskExecutor.class);
        ANSWERING.add("answering");
        InputStream answering = open(context, "/t/answering");
        InputStream idle = open(context, "/t/idle");
        CompletableFuture<HttpResponse<String>> slow = client.sendAsync(get(context, "/t/slow"), HttpResponse.BodyHandlers.ofString());
        Thread.sleep(300); // the slow request has reached the server

        long asked = System.nanoTime();
        CompletableFuture<Long> closed = close(context);
        idle.readAllBytes(); // ends: nothing was being answered there
        long idleMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - asked);
        assertTrue(idleMs < 1000, "a connection with nothing being answered closed after " + idleMs + " ms");
        assertTrue(streams.isClosing());
        assertFalse(closed.isDone());

        // The model has answered; the next step of the same turn is submitted to the pool again
        Thread.sleep(1500);
        turns.submit(() -> {
            streams.send("answering", "text_delta", "the last words");
            ANSWERING.remove("answering");
        }).get(5, TimeUnit.SECONDS);

        assertTrue(new String(answering.readAllBytes(), StandardCharsets.UTF_8).contains("the last words"));
        assertEquals("done", slow.get(5, TimeUnit.SECONDS).body());
        long ms = closed.get(40, TimeUnit.SECONDS);
        assertTrue(ms < 8000, "stopped " + ms + " ms after the signal although everything was answered");
        verify(runStates, never()).leaveUnfinishedForRecovery();
    }

    @Test
    void anAnswerThatDoesNotEndIsCutAtTheLimitAndLeftForRecovery() throws Exception {
        ConfigurableApplicationContext context = start("application-ops.yml",
                "awd.shutdown.answer-within=2500ms", "spring.lifecycle.timeout-per-shutdown-phase=500ms");
        AgentRunStateService runStates = context.getBean(AgentRunStateService.class);
        ThreadPoolTaskExecutor turns = context.getBean("taskExecutor", ThreadPoolTaskExecutor.class);
        ANSWERING.add("answering");
        turns.submit(() -> { Thread.sleep(60_000); return null; });
        InputStream answering = open(context, "/t/answering");

        long ms = close(context).get(40, TimeUnit.SECONDS);
        answering.readAllBytes();
        assertTrue(ms >= 1400 && ms < 5000, "stopped after " + ms + " ms with a limit of 2.5 s + 0.5 s");
        verify(runStates).leaveUnfinishedForRecovery();
    }

    @Test
    void theDesktopBackendDoesNotWaitForAnAnswer() throws Exception {
        ConfigurableApplicationContext context = start("application-desktop.yml");
        assertTrue(context.getBeansOfType(FinishRequestsOnShutdown.class).isEmpty());
        ANSWERING.add("answering");
        InputStream answering = open(context, "/t/answering");
        long ms = close(context).get(40, TimeUnit.SECONDS);
        answering.readAllBytes();
        assertTrue(ms < 2000, "quitting while an answer was running took " + ms + " ms");
    }

    @Test
    void onlyServersWaitAndEvenTheWorstStopStaysUnderFortySeconds() throws Exception {
        assertEquals(true, setting("application-ops.yml", "awd.shutdown.finish-requests"));
        long answers = DurationStyle.detectAndParse(setting("application-ops.yml", "awd.shutdown.answer-within").toString()).toSeconds();
        long phase = DurationStyle.detectAndParse(setting("application-ops.yml", "spring.lifecycle.timeout-per-shutdown-phase").toString()).toSeconds();
        // 每个阶段各等各的：先答完请求，再等定时任务一段，最后审计与知识库各自收尾 5 秒
        long worst = answers + phase + 5 + 5;
        assertTrue(worst <= 35, worst + " s");
        for (String file : List.of("application.yml", "application-desktop.yml")) {
            assertNull(setting(file, "awd.shutdown.finish-requests"), file);
        }
        for (String profile : List.of("cloud", "case", "prod")) {
            assertEquals("ops", setting("application.yml", "spring.profiles.group." + profile), profile);
            assertNull(setting("application-" + profile + ".yml", "awd.shutdown.finish-requests"), profile);
        }
    }
}
