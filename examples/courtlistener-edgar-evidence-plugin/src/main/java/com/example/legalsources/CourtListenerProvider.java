// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.example.legalsources;

import com.checkba.plugin.api.evidence.EvidenceItem;
import com.checkba.plugin.api.evidence.EvidenceProvider;
import com.checkba.plugin.api.evidence.EvidenceQuery;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.UnaryOperator;

/**
 * Resolves US case citations in the query text through the CourtListener citation-lookup API
 * (POST /api/rest/v4/citation-lookup/) into evidence items that link to the opinion page.
 *
 * <ul>
 *   <li>{@code evidenceId} = {@code courtlistener:cluster:<id>}: stable per opinion cluster.</li>
 *   <li>{@code locator} = the normalized citation plus the cluster id.</li>
 *   <li>{@code contentHash} = sha256 of the cluster metadata, so a later correction upstream
 *       (case name, filing date, parallel citations, URL) shows up as drift.</li>
 *   <li>Ambiguous citations (status 300) return every candidate; the claim layer decides.</li>
 *   <li>Not found / bad reporter / throttled citations are dropped, never invented.</li>
 * </ul>
 */
public class CourtListenerProvider extends SourceSupport implements EvidenceProvider {

    static final String SOURCE_ID = "courtlistener-edgar-evidence-plugin.courtlistener";
    static final String BASE = "https://www.courtlistener.com";
    static final String ENDPOINT = BASE + "/api/rest/v4/citation-lookup/";
    static final String TOKEN_SETTING = "courtlistenerToken";
    static final String TOKEN_ENV = "COURTLISTENER_API_TOKEN";
    private static final int MAX_TEXT = 64_000;
    private static final System.Logger LOG = System.getLogger(CourtListenerProvider.class.getName());
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Clock clock;

    public CourtListenerProvider() {
        this(Transport.jdk(), System::getenv, Clock.systemDefaultZone());
    }

    CourtListenerProvider(Transport transport, UnaryOperator<String> env, Clock clock) {
        super(transport, env);
        this.clock = clock;
    }

    @Override
    public String sourceId() {
        return SOURCE_ID;
    }

    @Override
    public List<EvidenceItem> retrieve(EvidenceQuery query) {
        String text = query.query();
        if (text == null || text.isBlank()) {
            return List.of();
        }
        if (text.length() > MAX_TEXT) {
            text = text.substring(0, MAX_TEXT);
        }
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(ENDPOINT))
                .timeout(Duration.ofSeconds(8))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("text=" + URLEncoder.encode(text, StandardCharsets.UTF_8)));
        String token = config(TOKEN_SETTING, TOKEN_ENV, null);
        if (token != null) {
            req.header("Authorization", "Token " + token);
        }
        JsonNode results;
        try {
            Transport.Response r = transport.send(req.build());
            if (r.status() != 200) {
                LOG.log(System.Logger.Level.WARNING, "CourtListener returned HTTP {0}; no evidence", r.status());
                return List.of();
            }
            results = JSON.readTree(r.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        } catch (Exception e) {
            LOG.log(System.Logger.Level.WARNING, "CourtListener unavailable: {0}", e.toString());
            return List.of();
        }
        if (results == null || !results.isArray()) {
            return List.of();
        }

        LocalDateTime now = LocalDateTime.now(clock);
        List<EvidenceItem> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode result : results) {
            int status = result.path("status").asInt();
            if (status != 200 && status != 300) {
                continue; // 404 not found, 400 unknown reporter, 429 over the per-request limit
            }
            String citation = firstText(result.path("normalized_citations"), result.path("citation").asText(""));
            for (JsonNode cluster : result.path("clusters")) {
                EvidenceItem item = toItem(cluster, citation, result, now, query.asOf());
                if (item != null && seen.add(item.evidenceId())) {
                    out.add(item);
                    if (query.limit() > 0 && out.size() >= query.limit()) {
                        return out;
                    }
                }
            }
        }
        return out;
    }

    private static EvidenceItem toItem(JsonNode cluster, String citation, JsonNode result,
                                       LocalDateTime now, LocalDate asOf) {
        long id = cluster.path("id").asLong(0);
        String path = cluster.path("absolute_url").asText("");
        if (id <= 0 || !path.startsWith("/") || citation.isBlank()) {
            return null; // no precise locator: drop rather than invent one
        }
        LocalDate filed = parseDate(cluster.path("date_filed").asText(""));
        if (asOf != null && filed != null && filed.isAfter(asOf)) {
            return null;
        }
        String caseName = cluster.path("case_name").asText("");
        Set<String> parallel = new TreeSet<>();
        for (JsonNode c : cluster.path("citations")) {
            parallel.add(c.path("volume").asText() + " " + c.path("reporter").asText() + " " + c.path("page").asText());
        }
        String canonical = String.join("\n", "courtlistener-cluster-v1", Long.toString(id), caseName,
                cluster.path("date_filed").asText(""), path, String.join("; ", parallel));
        String excerpt = caseName + ", " + citation + (filed == null ? "" : " (filed " + filed + ")")
                + (parallel.isEmpty() ? "" : ". Parallel citations: " + String.join("; ", parallel));
        return new EvidenceItem(
                "courtlistener:cluster:" + id,
                BASE + path,
                sha256(canonical),
                now,
                filed,
                citation + " (CourtListener cluster " + id + ")",
                excerpt,
                "text/html",
                "public",
                List.of("CourtListener citation-lookup v4",
                        "matched \"" + result.path("citation").asText("") + "\" at "
                                + result.path("start_index").asInt() + "-" + result.path("end_index").asInt()),
                null, null, null);
    }

    private static String firstText(JsonNode arr, String fallback) {
        return arr.isArray() && arr.size() == 1 ? arr.get(0).asText(fallback) : fallback;
    }

    static LocalDate parseDate(String s) {
        try {
            return s == null || s.isBlank() ? null : LocalDate.parse(s);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
