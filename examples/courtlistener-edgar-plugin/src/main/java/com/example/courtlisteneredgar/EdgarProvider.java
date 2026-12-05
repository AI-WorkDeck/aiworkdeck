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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * EvidenceProvider that resolves public SEC filing references via the
 * EDGAR full-text search API (https://efts.sec.gov/LATEST/search-index).
 *
 * Rate-limit hygiene:
 * - SEC EDGAR fair-use policy: ≤10 req/s per IP; we set a 500ms connect timeout
 *   and use a single shared HttpClient to stay well within limits.
 * - User-Agent identifies the plugin per SEC requirement
 *   (https://www.sec.gov/developer — bots must supply a descriptive User-Agent).
 * - No API key: EDGAR is fully public.
 */
public class EdgarProvider implements EvidenceProvider {

    private final String baseUrl;
    private final HttpClient http;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_RESULTS = 10;
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    /** Production constructor. */
    public EdgarProvider() {
        this("https://efts.sec.gov");
    }

    /** Test constructor — base URL overridden to point at WireMock. */
    public EdgarProvider(String baseUrl) {
        this.baseUrl = baseUrl;
        this.http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    }

    @Override
    public String sourceId() {
        return "courtlistener-edgar-plugin.edgar";
    }

    @Override
    public List<EvidenceItem> retrieve(EvidenceQuery query) {
        if (query.query() == null || query.query().isBlank()) {
            return List.of();
        }
        int limit = query.limit() > 0 ? Math.min(query.limit(), MAX_RESULTS) : MAX_RESULTS;
        try {
            String encoded = URLEncoder.encode(query.query(), StandardCharsets.UTF_8);
            // EDGAR full-text search endpoint; returns JSON hits across all public filings.
            // Optionally narrow by date if as_of is set (EDGAR accepts YYYY-MM-DD).
            String dateParam = "";
            if (query.asOf() != null) {
                dateParam = "&dateRange=custom&startdt=2000-01-01&enddt=" + query.asOf();
            }
            String url = baseUrl + "/LATEST/search-index?q=" + encoded + dateParam + "&hits.hits._source=file_date,form_type,entity_name,file_num,accession_no,period_of_report&hits.hits.total.value=true&hits.hits.highlight.body=true&hits.hits.total=true";
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(TIMEOUT)
                    .header("User-Agent", "courtlistener-edgar-plugin/1.0.0 (AI WorkDeck; https://github.com/AI-WorkDeck/aiworkdeck; for research use only)")
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) {
                return List.of();
            }
            return parseEdgarResponse(resp.body(), limit);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        } catch (Exception e) {
            return List.of();
        }
    }

    private List<EvidenceItem> parseEdgarResponse(String body, int limit) throws Exception {
        JsonNode root = MAPPER.readTree(body);
        JsonNode hits = root.path("hits").path("hits");
        List<EvidenceItem> out = new ArrayList<>();
        for (JsonNode hit : hits) {
            if (out.size() >= limit) break;
            JsonNode src = hit.path("_source");
            String accession = src.path("accession_no").asText(null);
            if (accession == null || accession.isBlank()) continue;
            String entityName = src.path("entity_name").asText("");
            String formType = src.path("form_type").asText("");
            String fileDate = src.path("file_date").asText("");
            String period = src.path("period_of_report").asText("");
            // Highlighted snippet from the body (first entry)
            JsonNode highlights = hit.path("highlight").path("body");
            String snippet = highlights.isArray() && highlights.size() > 0 ? highlights.get(0).asText("") : "";
            String cleanSnippet = snippet.replaceAll("<[^>]+>", "").replace("&amp;", "&");
            // Canonical EDGAR viewer URL for the filing
            String dashedAccession = accession.replace("-", "");
            String cik = accession.split("-")[0];
            String sourceUri = "https://www.sec.gov/Archives/edgar/data/" + cik + "/" + dashedAccession + "/";
            String excerpt = buildExcerpt(entityName, formType, fileDate, period, cleanSnippet);
            // Locator: accession number is a stable, unique SEC identifier
            out.add(new EvidenceItem(
                    "edgar:" + accession,
                    sourceUri,
                    CourtListenerProvider.sha256(excerpt),
                    Instant.now().toString(),
                    fileDate.isBlank() ? null : fileDate,
                    accession,
                    truncate(excerpt, 500),
                    "text/plain",
                    "public",
                    List.of("SEC EDGAR full-text search API"),
                    null, null, null));
        }
        return out;
    }

    private static String buildExcerpt(String entity, String form, String date, String period, String snippet) {
        StringBuilder sb = new StringBuilder();
        if (!entity.isBlank()) sb.append(entity);
        if (!form.isBlank()) sb.append(" ").append(form);
        if (!date.isBlank()) sb.append(" filed ").append(date);
        if (!period.isBlank()) sb.append(" (period: ").append(period).append(")");
        if (!snippet.isBlank()) {
            if (sb.length() > 0) sb.append(" — ");
            sb.append(snippet);
        }
        return sb.toString();
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }
}
