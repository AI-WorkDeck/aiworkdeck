// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.repository.ProjectRepository;
import com.checkba.service.ai.SseEmitterService;
import com.checkba.service.mobile.DesktopStreamService;
import com.checkba.service.vault.VaultEventService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * dev-board#2103: quitting with a project open took ~32.6 s. Tomcat graceful shutdown (desktop:
 * timeout-per-shutdown-phase 30 s) waited for the open SSE streams as "active requests". All four
 * long-lived streams now complete on ContextClosedEvent, before the graceful phase.
 */
class SseShutdownTest {

    @Configuration
    @ImportAutoConfiguration({ServletWebServerFactoryAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class, JacksonAutoConfiguration.class})
    @Import({SseEmitterService.class, VaultEventService.class, DesktopStreamService.class,
            LocalProjectFileChangeService.class, Streams.class})
    static class App {
        // A lawyer with a local project open: the file-change stream stays subscribed.
        @Bean ProjectRepository projectRepository() {
            ProjectRepository repo = mock(ProjectRepository.class);
            com.checkba.model.entity.Project project = new com.checkba.model.entity.Project();
            project.setLocalRoot("/tmp/awd-sse-shutdown-project");
            when(repo.findById(42L)).thenReturn(java.util.Optional.of(project));
            return repo;
        }
        @Bean ProjectMemberService projectMemberService() {
            ProjectMemberService members = mock(ProjectMemberService.class);
            when(members.hasReadPermission(42L, 1L)).thenReturn(true);
            return members;
        }
        @Bean ProjectFileAccessService projectFileAccessService() { return mock(ProjectFileAccessService.class); }
        // No JPA in this context; the mocked member service still gets its persistence context injected.
        @Bean jakarta.persistence.EntityManagerFactory entityManagerFactory() { return mock(jakarta.persistence.EntityManagerFactory.class); }
    }

    @RestController
    static class Streams {
        private final SseEmitterService chat;
        private final VaultEventService vault;
        private final DesktopStreamService doorbell;
        private final LocalProjectFileChangeService files;
        Streams(SseEmitterService chat, VaultEventService vault, DesktopStreamService doorbell, LocalProjectFileChangeService files) {
            this.chat = chat; this.vault = vault; this.doorbell = doorbell; this.files = files;
        }
        @GetMapping("/t/chat") SseEmitter chat() { return chat.createConnection("conv-shutdown"); }
        @GetMapping("/t/vault") SseEmitter vault() { return vault.connect(); }
        @GetMapping("/t/doorbell") SseEmitter doorbell() { return doorbell.connect(1L, "device-1"); }
        @GetMapping("/t/files") SseEmitter files() { return files.connect(42L, 1L); }
    }

    @Test
    void quitWithOpenStreamsDoesNotWaitForTheGracefulTimeout() throws Exception {
        ConfigurableApplicationContext context = new SpringApplicationBuilder(App.class)
                .web(WebApplicationType.SERVLET)
                .properties("server.port=0", "server.address=127.0.0.1", "server.shutdown=graceful",
                        "spring.lifecycle.timeout-per-shutdown-phase=30s", "spring.main.banner-mode=off")
                .run();
        int port = ((WebServerApplicationContext) context).getWebServer().getPort();
        HttpClient client = HttpClient.newHttpClient();
        List<InputStream> open = new ArrayList<>();
        for (String path : List.of("/t/chat", "/t/vault", "/t/doorbell", "/t/files")) {
            HttpResponse<InputStream> response = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                            .header("Accept", "text/event-stream").build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, response.statusCode(), path);
            assertTrue(response.body().read() >= 0, path + " stream is open and sent its first event");
            open.add(response.body());
        }

        long start = System.nanoTime();
        context.close();
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        for (InputStream in : open) in.close();
        assertTrue(ms < 2000, "shutdown with 4 open streams took " + ms + " ms (graceful timeout is 30 s)");
    }
}
