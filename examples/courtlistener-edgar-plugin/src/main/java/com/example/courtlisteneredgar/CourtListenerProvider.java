// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.example.courtlisteneredgar;

import com.checkba.plugin.api.evidence.EvidenceItem;
import com.checkba.plugin.api.evidence.EvidenceProvider;
import com.checkba.plugin.api.evidence.EvidenceQuery;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * EvidenceProvider that resolves public US court opinion citations via
 * the CourtListener REST API v4 (https://www.courtlistener.com/help/api/).
 *
 * Rate-limit hygiene:
 * - Anonymous access: 5 000 req/day, burst 100/h (CL docs §2.1).
 * - Explicit User-Agent identifies this plugin; CL asks that bots identify themselves.
 * - Single HttpClient with a 10 s connect/read timeout; no retry storms.
 * - No API key stored here — users who need higher limits set CL_API_TOKEN in their
 *   environment; the plugin reads it without hardcoding any default value.
 */
public class CourtListenerProvider implements EvidenceProvider {

    // Injected by tests to point at a local WireMock server
    private final String baseUrl;
    private final HttpClient http;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_RESULTS = 10;
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    /** Production constructor — reads optional CL_API_TOKEN from the environment. */
    public CourtListenerProvider() {
        this("https://www.courtlistener.com");
    }

    /** Test constructor — base URL is overridden so tests never hit the real network. */
    public CourtListenerProvider(String baseUrl) {
        this.baseUrl = baseUrl;
        this.http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    }

    @Override
    public String sourceId() {
        return "courtlistener-edgar-plugin.courtlistener";
    }

    @Override
    public List<EvidenceItem> retrieve(EvidenceQuery query) {
        if (query.query() == null || query.query().isBlank()) {
            return List.of();
        }
        int limit = query.limit() > 0 ? Math.min(query.limit(), MAX_RESULTS) : MAX_RESULTS;
        try {
            String encoded = URLEncoder.encode(query.query(), StandardCharsets.UTF_8);
            // Opinion search endpoint; type=o restricts to written opinions only.
            String url = baseUrl + "/api/rest/v4/search/?q=" + encoded + "&type=o&page_size=" + limit;
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(TIMEOUT)
                    .header("User-Agent", "courtlistener-edgar-plugin/1.0.0 (AI WorkDeck; https://github.com/AI-WorkDeck/aiworkdeck)")
                    .header("Accept", "application/json")
                    .GET();
            // Optional bearer token for authenticated access (higher rate limits)
            String token = System.getenv("CL_API_TOKEN");
            if (token != null && !token.isBlank()) {
                reqBuilder.header("Authorization", "Token " + token.strip());
            }
            HttpResponse<String> resp = http.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) {
                return List.of(); // Degrade gracefully; caller gets empty list, not an exception
            }
            return parseCourtListenerResponse(resp.body(), limit);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        } catch (Exception e) {
            return List.of();
        }
    }

    private List<EvidenceItem> parseCourtListenerResponse(String body, int limit) throws Exception {
        JsonNode root = MAPPER.readTree(body);
        JsonNode results = root.path("results");
        List<EvidenceItem> out = new ArrayList<>();
        for (JsonNode hit : results) {
            if (out.size() >= limit) break;
            String caseId = hit.path("id").asText(null);
            if (caseId == null || caseId.isBlank()) continue;
            String caseName = hit.path("caseName").asText("");
            String court = hit.path("court").asText("");
            String dateFiled = hit.path("dateFiled").asText("");
            String absoluteUrl = hit.path("absolute_url").asText(null);
            String snippet = hit.path("snippet").asText("");
            // Citation: "483 U.S. 522" style — preferred as locator
            JsonNode cites = hit.path("citation");
            String citation = cites.isArray() && cites.size() > 0 ? cites.get(0).asText("") : "";
            if (citation.isBlank()) citation = caseId;
            String sourceUri = absoluteUrl != null ? "https://www.courtlistener.com" + absoluteUrl
                    : "https://www.courtlistener.com/?q=" + URLEncoder.encode(caseName, StandardCharsets.UTF_8);
            String excerpt = buildExcerpt(caseName, court, dateFiled, snippet);
            out.add(new EvidenceItem(
                    "courtlistener:" + caseId,
                    sourceUri,
                    sha256(excerpt),
                    Instant.now().toString(),
                    dateFiled.isBlank() ? null : dateFiled,
                    citation,
                    truncate(excerpt, 500),
                    "text/plain",
                    "public",
                    List.of("CourtListener REST API v4"),
                    null, null, null));
        }
        return out;
    }

    private static String buildExcerpt(String caseName, String court, String date, String snippet) {
        StringBuilder sb = new StringBuilder();
        if (!caseName.isBlank()) sb.append(caseName);
        if (!court.isBlank()) sb.append(" (").append(court).append(")");
        if (!date.isBlank()) sb.append(" [").append(date).append("]");
        if (!snippet.isBlank()) {
            if (sb.length() > 0) sb.append(" — ");
            // Strip HTML entities that CourtListener sometimes returns in snippets
            sb.append(snippet.replaceAll("<[^>]+>", "").replace("&hellip;", "…").replace("&amp;", "&"));
        }
        return sb.toString();
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }
}
