// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Remote servers that say they are under maintenance (dev-board#3198). The answer is HTTP 503 with a JSON body whose
 * {@code maintenance} is an object: {@code {"maintenance":{"until":"2027-01-03T01:40:00+08:00" or null}}}. It is never a
 * sign-in problem: callers keep credentials and data and treat it as "the server cannot be reached for now".
 *
 * <p>Kept in memory, one entry per server. The desktop page reads it at /api/desktop/maintenance; those reads are also
 * what triggers the next probe, so an app nobody looks at asks nothing.
 */
public final class ServerMaintenance {

    /** The reason code in this backend's own envelopes; the page shows the maintenance text for it. */
    public static final String REASON = "maintenance";

    /** What a server of ours answers while it turns everyone away without a known end. */
    public static final String BODY = "{\"code\":503,\"maintenance\":{\"until\":null},"
            + "\"message\":\"正在维护，稍后恢复。 / Under maintenance. Please try again later.\"}";
    public static final int RETRY_AFTER_SECONDS = 60;

    private static final Duration TIMEOUT = Duration.ofSeconds(4);
    private static final long CHECK_AGAIN_MS = 30_000;
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private record State(OffsetDateTime until, long nextProbe) {}

    private static final Map<String, State> DOWN = new ConcurrentHashMap<>();
    private static final Map<String, Long> CHECKED = new ConcurrentHashMap<>();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private ServerMaintenance() {}

    /** True when this answer says the server is under maintenance. */
    public static boolean in(int status, String body) {
        return parse(status, body) != null;
    }

    /** Feed one HTTP answer of a remote server. Returns whether it is a maintenance answer. */
    public static boolean note(String url, int status, String body) {
        return note(url, status, body, null);
    }

    private static boolean note(String url, int status, String body, String retryAfter) {
        String origin = origin(url);
        JsonNode maintenance = parse(status, body);
        if (origin == null) return maintenance != null;
        if (maintenance != null) {
            DOWN.put(origin, new State(until(maintenance), System.currentTimeMillis() + delay(retryAfter)));
            return true;
        }
        // 502 and 504 come from the proxy in front: they do not say that the server is back
        if (status > 0 && status != 502 && status != 504) DOWN.remove(origin);
        return false;
    }

    /**
     * For connections that only report "failed" (Git): ask the same server whether it is under maintenance.
     * At most once in 30 seconds per server; a server that does not answer changes nothing.
     */
    public static void check(String serverUrl) {
        String origin = origin(serverUrl);
        if (origin == null || DOWN.containsKey(origin)) return;
        long now = System.currentTimeMillis();
        Long last = CHECKED.get(origin);
        if (last != null && now - last < CHECK_AGAIN_MS) return;
        CHECKED.put(origin, now);
        try {
            HttpResponse<String> reply = HTTP.send(probe(origin), HttpResponse.BodyHandlers.ofString());
            note(origin, reply.statusCode(), reply.body(), retryAfter(reply));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception unreachable) {
            // no answer: the caller already says it is offline
        }
    }

    /** {@code {"until": ISO time or null}} while any server is under maintenance, otherwise null. Never waits for the network. */
    public static Map<String, Object> current() {
        long now = System.currentTimeMillis();
        OffsetDateTime latest = null;
        boolean known = true, any = false;
        for (Map.Entry<String, State> entry : DOWN.entrySet()) {
            State state = entry.getValue();
            any = true;
            if (state.until() == null) known = false;
            else if (latest == null || state.until().isAfter(latest)) latest = state.until();
            if (now >= state.nextProbe()
                    && DOWN.replace(entry.getKey(), state, new State(state.until(), now + delay(null)))) probeAgain(entry.getKey());
        }
        if (!any) return null;
        Map<String, Object> result = new HashMap<>();
        result.put("until", known ? latest.toString() : null);
        return result;
    }

    /** What the page shows as a plain message; the time is added by the page itself. */
    public static String text() {
        return LangText.of("正在维护，稍后恢复。", "Under maintenance. Please try again later.");
    }

    /** An envelope that says "maintenance" also carries the expected time, when there is one. */
    public static void addUntil(Map<String, Object> envelope, String reason) {
        Map<String, Object> down = REASON.equals(reason) ? current() : null;
        if (down != null && down.get("until") != null) envelope.put("maintenanceUntil", down.get("until"));
    }

    private static void probeAgain(String origin) {
        HTTP.sendAsync(probe(origin), HttpResponse.BodyHandlers.ofString())
                .thenAccept(reply -> note(origin, reply.statusCode(), reply.body(), retryAfter(reply)));
    }

    private static HttpRequest probe(String origin) {
        return HttpRequest.newBuilder(URI.create(origin + "/api/health/ready")).timeout(TIMEOUT).GET().build();
    }

    private static String retryAfter(HttpResponse<?> reply) {
        return reply.headers().firstValue("Retry-After").orElse(null);
    }

    /** Retry-After within 30 to 300 seconds, 60 without one, spread by 20% so that not everyone returns at once. */
    private static long delay(String retryAfter) {
        long seconds = RETRY_AFTER_SECONDS;
        if (retryAfter != null && retryAfter.strip().matches("[0-9]{1,6}")) seconds = Long.parseLong(retryAfter.strip());
        seconds = Math.max(30, Math.min(300, seconds));
        return (long) (seconds * 1000 * ThreadLocalRandom.current().nextDouble(0.8, 1.2));
    }

    private static JsonNode parse(int status, String body) {
        if (status != 503 || body == null || !body.contains("\"maintenance\"")) return null;
        try {
            JsonNode maintenance = MAPPER.readTree(body).path("maintenance");
            return maintenance.isObject() ? maintenance : null;
        } catch (Exception notJson) {
            return null;
        }
    }

    private static OffsetDateTime until(JsonNode maintenance) {
        try {
            return maintenance.path("until").isTextual() ? OffsetDateTime.parse(maintenance.path("until").asText()) : null;
        } catch (java.time.format.DateTimeParseException invalid) {
            return null;
        }
    }

    private static String origin(String url) {
        try {
            URI uri = URI.create(url);
            String scheme = uri.getScheme();
            if (uri.getHost() == null || !("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))) return null;
            return (scheme + "://" + uri.getHost()).toLowerCase(java.util.Locale.ROOT) + (uri.getPort() < 0 ? "" : ":" + uri.getPort());
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    /** Tests only. */
    static void reset() {
        DOWN.clear();
        CHECKED.clear();
    }
}
