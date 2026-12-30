// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.pack;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * dev-board#2226: the desktop app starts pptx-service, mineru-service, kokoro-service and asr-service on first
 * use and stops them after a quiet period. The clients of those services call {@link #ensure} before a request
 * and hold {@link #use} while a request runs, which is what keeps the desktop from stopping a busy service.
 *
 * <p>The desktop side (desktop/main/services/service-ensure.js) owns the process, the health check and the
 * backoff after a failed start; a request made during the backoff comes back at once with the recorded reason.
 * {@link #userAsked} ends that backoff when a person asks again.
 * Without the desktop address (server deployments, development) everything here is a no-op.
 */
@Slf4j
@Component
public class LocalServiceStarter {

    /** No desktop app: services are run by someone else. */
    public static final LocalServiceStarter NONE = new LocalServiceStarter("", "");

    /** A first start loads a Python runtime from disk; on a slow computer that takes minutes, not seconds. */
    private static final Duration START_TIMEOUT = Duration.ofMinutes(30);

    /** A request in progress; closing it never throws. */
    public interface Lease extends AutoCloseable {
        @Override
        void close();
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private final String url;
    private final String token;
    private final Map<String, AtomicInteger> uses = new ConcurrentHashMap<>();
    private final HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER)
            .proxy(ProxySelector.of(null)) // loopback only, never through a system proxy
            .build();

    public LocalServiceStarter(@Value("${AWD_SERVICE_ENSURE_URL:}") String url,
                               @Value("${AWD_SERVICE_ENSURE_TOKEN:}") String token) {
        this.url = url == null ? "" : url.trim();
        this.token = token == null ? "" : token.trim();
    }

    /** The desktop app starts and stops the local services. */
    public boolean enabled() {
        return !url.isEmpty();
    }

    /**
     * Makes sure the services run, waiting for a start in progress.
     *
     * @return null when they run, are not installed, or cannot be managed from here (the caller's own request
     *         then decides); otherwise the sentence for the user saying that a component could not start
     */
    public String ensure(String... services) {
        if (!enabled()) return null;
        try {
            HttpResponse<String> resp = client.send(HttpRequest.newBuilder(URI.create(url))
                    .timeout(START_TIMEOUT)
                    .header("Content-Type", "application/json")
                    .header("X-AWD-Service-Ensure-Token", token)
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("names", services))))
                    .build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                log.warn("Starting local services {} was refused: HTTP {}", services, resp.statusCode());
                return null;
            }
            JsonNode results = JSON.readTree(resp.body()).path("results");
            for (String service : services) {
                JsonNode result = results.path(service);
                String message = result.path("message").asText("");
                if (!result.path("ok").asBoolean() && !result.path("disabled").asBoolean() && !message.isBlank()) {
                    return message;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("Could not ask the desktop app to start local services: {}", e.toString());
        }
        return null;
    }

    /**
     * The user just asked for something that needs these services: an earlier failed start must not answer for this
     * one, so the next {@link #ensure} really starts them. Call it where the click arrives, not in retries,
     * polling or other work that goes on by itself. Best effort, never throws.
     */
    public void userAsked(String... services) {
        if (!enabled()) return;
        try {
            client.send(HttpRequest.newBuilder(URI.create(url).resolve("clicked"))
                    .timeout(Duration.ofSeconds(3))
                    .header("Content-Type", "application/json")
                    .header("X-AWD-Service-Ensure-Token", token)
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("names", services))))
                    .build(), HttpResponse.BodyHandlers.discarding());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("Could not tell the desktop app about a click: {}", e.toString());
        }
    }

    /** Counts a request to the service as work in progress until the lease is closed. Take it before {@link #ensure}. */
    public Lease use(String service) {
        AtomicInteger count = uses.computeIfAbsent(service, k -> new AtomicInteger());
        count.incrementAndGet();
        java.util.concurrent.atomic.AtomicBoolean open = new java.util.concurrent.atomic.AtomicBoolean(true);
        return () -> { if (open.compareAndSet(true, false)) count.decrementAndGet(); };
    }

    public boolean inUse(String service) {
        AtomicInteger count = uses.get(service);
        return count != null && count.get() > 0;
    }
}
