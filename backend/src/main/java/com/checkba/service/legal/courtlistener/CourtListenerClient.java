// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.legal.courtlistener;

import com.checkba.service.LangText;
import com.checkba.service.ai.mcp.PluginMcpEndpointPolicy;
import com.checkba.util.ProductIdentity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import okhttp3.FormBody;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Hard-pinned HTTP client for the official CourtListener REST API v4
 * ({@code https://www.courtlistener.com/api/rest/v4/}).
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Production base URL is hard-pinned to {@code https://www.courtlistener.com} (SSRF prevention).</li>
 *   <li>Redirects are disabled so {@code Authorization: Token ...} is never forwarded to another host.</li>
 *   <li>Bounded response size ({@value #MAX_RESPONSE_BYTES} bytes) and strict connect/read/call timeouts.</li>
 *   <li>Tokens are never written to logs, exception messages, or returned payloads.</li>
 * </ul>
 */
@Component
@Slf4j
public class CourtListenerClient {

    public static final String PRODUCTION_BASE_URL = "https://www.courtlistener.com";
    public static final String TOKEN_PAGE_URL = "https://www.courtlistener.com/profile/api/";
    public static final String API_V4_PREFIX = "/api/rest/v4";

    static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
    static final int MAX_CITATION_TEXT_CHARS = 20_000;
    static final int MAX_CITATION_MATCHES = 10;
    static final int DEFAULT_SEARCH_LIMIT = 5;
    static final int MAX_SEARCH_LIMIT = 10;
    static final int DEFAULT_OPINION_MAX_CHARS = 6_000;
    static final int MIN_OPINION_MAX_CHARS = 1;
    static final int MAX_OPINION_MAX_CHARS = 12_000;
    private static final long MAX_RETRY_AFTER_MS = 3_000L;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern OPINION_ID_IN_URL = Pattern.compile("/api/rest/v\\d+/opinions/(\\d+)/?$");
    private static final Pattern CLUSTER_ID_IN_URL = Pattern.compile("/api/rest/v\\d+/clusters/(\\d+)/?$");
    private static final Pattern DOCKET_ID_IN_URL = Pattern.compile("/api/rest/v\\d+/dockets/(\\d+)/?$");
    private static final Pattern ISO_DATE = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    private static final Pattern COURT_FILTER = Pattern.compile("^[A-Za-z0-9_.,\\-\\s]{1,64}$");

    private final String baseUrl;
    private final boolean allowLocalTest;
    private final OkHttpClient http;
    private final long defaultRetryDelayMs;

    public CourtListenerClient() {
        this(PRODUCTION_BASE_URL, false, new OkHttpClient.Builder()
                .dns(new PluginMcpEndpointPolicy())
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .connectTimeout(Duration.ofSeconds(10))
                .writeTimeout(Duration.ofSeconds(10))
                .readTimeout(Duration.ofSeconds(20))
                .callTimeout(Duration.ofSeconds(25))
                .build(), 1_000L);
    }

    /** Package-private constructor strictly for unit/integration tests against a local mock HTTP server. */
    CourtListenerClient(String localTestBaseUrl, long defaultRetryDelayMs) {
        this(localTestBaseUrl, defaultRetryDelayMs, Duration.ofSeconds(15));
    }

    CourtListenerClient(String localTestBaseUrl, long defaultRetryDelayMs, Duration timeout) {
        this(localTestBaseUrl, true, new OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .connectTimeout(Duration.ofSeconds(5))
                .writeTimeout(Duration.ofSeconds(5))
                .readTimeout(Duration.ofSeconds(10))
                .callTimeout(timeout)
                .build(), defaultRetryDelayMs);
    }

    private CourtListenerClient(String baseUrl, boolean allowLocalTest, OkHttpClient http, long defaultRetryDelayMs) {
        this.baseUrl = validateBaseUrl(baseUrl, allowLocalTest);
        this.allowLocalTest = allowLocalTest;
        this.http = http;
        this.defaultRetryDelayMs = Math.max(0L, defaultRetryDelayMs);
    }

    static String validateBaseUrl(String raw, boolean allowLocalTest) {
        if (raw == null || raw.isBlank()) {
            throw new CourtListenerException("invalid_endpoint", 400,
                    LangText.of("CourtListener 服务地址无效。", "Invalid CourtListener endpoint."));
        }
        String trimmed = raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw;
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw new CourtListenerException("invalid_endpoint", 400,
                    LangText.of("CourtListener 服务地址无效。", "Invalid CourtListener endpoint."));
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (uri.getUserInfo() != null || uri.getRawQuery() != null || uri.getFragment() != null) {
            throw new CourtListenerException("invalid_endpoint", 400,
                    LangText.of("CourtListener 服务地址无效。", "Invalid CourtListener endpoint."));
        }
        if (allowLocalTest) {
            if (!"http".equals(scheme) || !("127.0.0.1".equals(host) || "localhost".equals(host))) {
                throw new CourtListenerException("invalid_endpoint", 400,
                        "Local test base URL must be http://127.0.0.1 or http://localhost.");
            }
            return trimmed;
        }
        if (!"https".equals(scheme) || !"www.courtlistener.com".equals(host) || uri.getPort() != -1) {
            throw new CourtListenerException("invalid_endpoint", 400,
                    LangText.of("仅允许连接官方 https://www.courtlistener.com。",
                            "Only the official https://www.courtlistener.com host is permitted."));
        }
        return PRODUCTION_BASE_URL;
    }

    /** Lightweight authenticated probe used by Settings "Test connection". */
    public Map<String, Object> testToken(String token) {
        requireValidToken(token);
        HttpUrl url = apiUrl("/clusters/")
                .addQueryParameter("page_size", "1")
                .build();
        JsonNode root = executeJson(new Request.Builder().url(url).get(), token);
        if (root == null || !root.path("results").isArray()) throw invalidResponse();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        if (root != null && root.has("count") && root.get("count").isNumber()) {
            result.put("clustersAvailable", root.get("count").asLong());
        }
        return result;
    }

    /**
     * Verifies one or more US legal citations via {@code POST /api/rest/v4/citation-lookup/}.
     */
    public Map<String, Object> verifyCitations(String token, String citationsText) {
        requireValidToken(token);
        if (citationsText == null || citationsText.isBlank()) {
            throw new CourtListenerException("invalid_arguments", 400,
                    LangText.of("请提供要核验的美国判例引文。", "Provide one or more US legal citations to verify."));
        }
        String trimmed = citationsText.trim();
        if (trimmed.length() > MAX_CITATION_TEXT_CHARS) {
            throw new CourtListenerException("invalid_arguments", 400,
                    LangText.of("每次最多核验 20000 字符，请缩短后重试。", "Limit each citation request to 20000 characters."));
        }
        HttpUrl url = apiUrl("/citation-lookup/").build();
        FormBody body = new FormBody.Builder(StandardCharsets.UTF_8)
                .add("text", trimmed)
                .build();
        JsonNode root = executeJson(new Request.Builder().url(url).post(body), token);

        List<Map<String, Object>> results = new ArrayList<>();
        if (root == null || !root.isArray()) throw invalidResponse();
        int matches = 0;
        for (JsonNode entry : root) matches += Math.max(1, entry.path("clusters").size());
        if (matches > MAX_CITATION_MATCHES) {
            throw new CourtListenerException("invalid_arguments", 400,
                    LangText.of("匹配项超过 10 个，请分批核验。", "More than 10 matches. Verify a smaller batch."));
        }
        for (JsonNode entry : root) results.add(parseCitationEntry(token, entry));
        if (results.isEmpty()) {
            Map<String, Object> notFound = new LinkedHashMap<>();
            notFound.put("citation", trimmed.length() > 160 ? trimmed.substring(0, 160) : trimmed);
            notFound.put("status", "not_found");

            notFound.put("candidates", List.of());
            results.add(notFound);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("source", "courtlistener");
        out.put("tool", "courtlistener_verify_citation");
        out.put("count", results.size());
        out.put("results", results);
        return out;
    }

    /**
     * Searches US case-law opinions via {@code GET /api/rest/v4/search/?type=o}.
     */
    public Map<String, Object> searchCases(String token, String query, String court,
                                           String filedAfter, String filedBefore, Integer limit) {
        requireValidToken(token);
        if (query == null || query.isBlank() || query.length() > 2000) {
            throw new CourtListenerException("invalid_arguments", 400,
                    LangText.of("请提供检索关键词（query）。", "Provide a search query."));
        }
        int boundedLimit = limit == null ? DEFAULT_SEARCH_LIMIT
                : Math.max(1, Math.min(MAX_SEARCH_LIMIT, limit));

        HttpUrl.Builder url = apiUrl("/search/")
                .addQueryParameter("type", "o")
                .addQueryParameter("q", query.trim())
                .addQueryParameter("page_size", String.valueOf(boundedLimit));

        if (court != null && !court.isBlank()) {
            String cleanCourt = court.trim();
            if (!COURT_FILTER.matcher(cleanCourt).matches()) {
                throw new CourtListenerException("invalid_arguments", 400,
                        LangText.of("法院代码格式无效。", "Invalid court filter format."));
            }
            url.addQueryParameter("court", cleanCourt);
        }
        if (filedAfter != null && !filedAfter.isBlank()) {
            String clean = filedAfter.trim();
            if (!ISO_DATE.matcher(clean).matches()) {
                throw new CourtListenerException("invalid_arguments", 400,
                        LangText.of("起始日期须为 YYYY-MM-DD 格式。", "filedAfter must be in YYYY-MM-DD format."));
            }
            url.addQueryParameter("filed_after", clean);
        }
        if (filedBefore != null && !filedBefore.isBlank()) {
            String clean = filedBefore.trim();
            if (!ISO_DATE.matcher(clean).matches()) {
                throw new CourtListenerException("invalid_arguments", 400,
                        LangText.of("截止日期须为 YYYY-MM-DD 格式。", "filedBefore must be in YYYY-MM-DD format."));
            }
            url.addQueryParameter("filed_before", clean);
        }

        JsonNode root = executeJson(new Request.Builder().url(url.build()).get(), token);
        List<Map<String, Object>> results = new ArrayList<>();
        JsonNode rows = root == null ? null : root.path("results");
        if (rows == null || !rows.isArray()) throw invalidResponse();
        if (rows != null && rows.isArray()) {
            for (JsonNode row : rows) {
                if (results.size() >= boundedLimit) {
                    break;
                }
                results.add(parseSearchRow(row));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("source", "courtlistener");
        out.put("tool", "courtlistener_search_cases");
        out.put("query", query.trim());
        out.put("totalCount", root != null && root.has("count") ? root.get("count").asLong(results.size()) : results.size());
        out.put("returnedCount", results.size());
        out.put("results", results);
        return out;
    }

    /**
     * Fetches bounded, clean excerpt/text of a specific opinion or cluster via
     * {@code /api/rest/v4/clusters/{id}/} and {@code /api/rest/v4/opinions/{id}/}.
     */
    public Map<String, Object> getOpinion(String token, Long clusterId, Long opinionId, Integer maxChars) {
        requireValidToken(token);
        if ((clusterId == null || clusterId <= 0) && (opinionId == null || opinionId <= 0)) {
            throw new CourtListenerException("invalid_arguments", 400,
                    LangText.of("请提供有效的 clusterId 或 opinionId（正整数）。",
                            "Provide a positive clusterId or opinionId."));
        }
        if (clusterId != null && opinionId != null) {
            throw new CourtListenerException("invalid_arguments", 400,
                    LangText.of("请只提供 clusterId 或 opinionId 中的一项。", "Provide either clusterId or opinionId, not both."));
        }
        int limit = maxChars == null ? DEFAULT_OPINION_MAX_CHARS
                : Math.max(MIN_OPINION_MAX_CHARS, Math.min(MAX_OPINION_MAX_CHARS, maxChars));

        JsonNode clusterNode = null;
        Long resolvedClusterId = (clusterId != null && clusterId > 0) ? clusterId : null;
        Long resolvedOpinionId = (opinionId != null && opinionId > 0) ? opinionId : null;

        if (resolvedClusterId != null) {
            HttpUrl clusterUrl = apiUrl("/clusters/" + resolvedClusterId + "/").build();
            clusterNode = executeJson(new Request.Builder().url(clusterUrl).get(), token);
            if (resolvedOpinionId == null && clusterNode != null) {
                resolvedOpinionId = firstOpinionIdFromCluster(clusterNode);
            }
        }

        JsonNode opinionNode = null;
        if (resolvedOpinionId != null) {
            HttpUrl opinionUrl = apiUrl("/opinions/" + resolvedOpinionId + "/")
                    .addQueryParameter("fields",
                            "id,cluster,type,author_str,plain_text,html_with_citations,html,html_lawbox,html_columbia,xml_harvard")
                    .build();
            opinionNode = executeJson(new Request.Builder().url(opinionUrl).get(), token);
            if (clusterNode == null && opinionNode != null) {
                Long linkedCluster = extractIdFromApiUrl(textOf(opinionNode, "cluster"), CLUSTER_ID_IN_URL);
                if (linkedCluster != null) {
                    resolvedClusterId = linkedCluster;
                    HttpUrl clusterUrl = apiUrl("/clusters/" + linkedCluster + "/").build();
                    clusterNode = executeJson(new Request.Builder().url(clusterUrl).get(), token);
                }
            }
        }

        String rawText = extractOpinionText(opinionNode);
        if (rawText.isBlank()) throw invalidResponse();
        int totalChars = rawText.length();
        boolean truncated = totalChars > limit;
        String returnedText = truncated ? rawText.substring(0, limit) : rawText;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("source", "courtlistener");
        out.put("tool", "courtlistener_get_opinion");
        if (resolvedClusterId != null) out.put("clusterId", resolvedClusterId);
        if (resolvedOpinionId != null) out.put("opinionId", resolvedOpinionId);
        if (clusterNode != null) {
            putIfPresent(out, "caseName", firstNonBlank(textOf(clusterNode, "case_name"), textOf(clusterNode, "case_name_short")));
            putIfPresent(out, "citation", primaryCitationFromCluster(clusterNode));
            List<String> citations = allCitationsFromCluster(clusterNode);
            if (!citations.isEmpty()) out.put("citations", citations);
            putIfPresent(out, "court", courtForCluster(token, clusterNode));
            putIfPresent(out, "dateFiled", textOf(clusterNode, "date_filed"));
            putIfPresent(out, "url", normalizeCourtListenerUrl(textOf(clusterNode, "absolute_url")));
        }
        if (opinionNode != null) {
            putIfPresent(out, "opinionType", textOf(opinionNode, "type"));
            putIfPresent(out, "author", textOf(opinionNode, "author_str"));
        }
        out.put("text", returnedText);
        out.put("totalChars", totalChars);
        out.put("returnedChars", returnedText.length());
        out.put("truncated", truncated);
        return out;
    }

    // ---------------------------------------------------------------- parsing

    private Map<String, Object> parseCitationEntry(String token, JsonNode entry) {
        String rawCitation = textOf(entry, "citation");
        int apiStatus = entry.path("status").asInt(-1);
        List<String> normalized = new ArrayList<>();
        JsonNode normNode = entry.path("normalized_citations");
        if (normNode.isArray()) {
            for (JsonNode n : normNode) {
                if (n.isTextual() && !n.asText().isBlank()) normalized.add(n.asText().trim());
            }
        }

        List<Map<String, Object>> candidates = new ArrayList<>();
        JsonNode clusters = entry.path("clusters");
        if (clusters.isArray()) {
            for (JsonNode c : clusters) {
                candidates.add(parseClusterSummary(token, c));
            }
        }

        String verifiedStatus;
        if (apiStatus == 200 && !candidates.isEmpty()) {
            verifiedStatus = candidates.size() == 1 ? "verified" : "ambiguous";
        } else if (apiStatus == 300 || (apiStatus == 200 && candidates.size() > 1)) {
            verifiedStatus = "ambiguous";
        } else if (apiStatus == 429) {
            throw new CourtListenerException("rate_limited", 429,
                    LangText.of("本次引文过多，请分批核验。", "Too many citations. Verify a smaller batch."));
        } else if (apiStatus == 400 || apiStatus == 404) {
            verifiedStatus = "not_found";
        } else {
            throw invalidResponse();
        }

        Map<String, Object> item = new LinkedHashMap<>();
        item.put("citation", rawCitation);
        if (!normalized.isEmpty()) {
            item.put("canonicalCitation", normalized.get(0));
            item.put("normalizedCitations", normalized);
        }
        item.put("status", verifiedStatus);
        item.put("apiStatus", apiStatus);
        if (!candidates.isEmpty()) {
            Map<String, Object> primary = candidates.get(0);
            putIfPresent(item, "caseName", asString(primary.get("caseName")));
            putIfPresent(item, "court", asString(primary.get("court")));
            putIfPresent(item, "dateFiled", asString(primary.get("dateFiled")));
            putIfPresent(item, "url", asString(primary.get("url")));
            if (primary.get("clusterId") != null) item.put("clusterId", primary.get("clusterId"));
            if (primary.get("opinionId") != null) item.put("opinionId", primary.get("opinionId"));
            if (!item.containsKey("canonicalCitation") && primary.get("citation") != null) {
                putIfPresent(item, "canonicalCitation", asString(primary.get("citation")));
            }
        }
        item.put("candidates", candidates);
        return item;
    }

    private Map<String, Object> parseClusterSummary(String token, JsonNode cluster) {
        Map<String, Object> map = new LinkedHashMap<>();
        if (cluster.has("id") && cluster.get("id").canConvertToLong()) {
            map.put("clusterId", cluster.get("id").asLong());
        }
        Long opId = firstOpinionIdFromCluster(cluster);
        if (opId != null) {
            map.put("opinionId", opId);
        }
        putIfPresent(map, "caseName", firstNonBlank(textOf(cluster, "case_name"), textOf(cluster, "case_name_short")));
        putIfPresent(map, "citation", primaryCitationFromCluster(cluster));
        putIfPresent(map, "court", courtForCluster(token, cluster));
        putIfPresent(map, "dateFiled", textOf(cluster, "date_filed"));
        putIfPresent(map, "url", normalizeCourtListenerUrl(textOf(cluster, "absolute_url")));
        return map;
    }

    private Map<String, Object> parseSearchRow(JsonNode row) {
        Map<String, Object> map = new LinkedHashMap<>();
        if (row.has("cluster_id") && row.get("cluster_id").canConvertToLong()) {
            map.put("clusterId", row.get("cluster_id").asLong());
        }
        JsonNode opinions = row.path("opinions");
        String snippet = "";
        if (opinions.isArray() && !opinions.isEmpty()) {
            JsonNode firstOp = opinions.get(0);
            if (firstOp.has("id") && firstOp.get("id").canConvertToLong()) {
                map.put("opinionId", firstOp.get("id").asLong());
            }
            snippet = stripHtmlSafe(textOf(firstOp, "snippet"));
        }
        if (snippet.isBlank()) {
            snippet = stripHtmlSafe(textOf(row, "snippet"));
        }
        putIfPresent(map, "caseName", firstNonBlank(textOf(row, "caseName"), textOf(row, "case_name")));
        List<String> citations = extractCitationList(row.path("citation"));
        if (!citations.isEmpty()) {
            map.put("citation", citations.get(0));
            map.put("citations", citations);
        }
        putIfPresent(map, "court", firstNonBlank(
                textOf(row, "court"), textOf(row, "court_citation_string"), textOf(row, "court_id")));
        putIfPresent(map, "dateFiled", firstNonBlank(textOf(row, "dateFiled"), textOf(row, "date_filed")));
        putIfPresent(map, "docketNumber", textOf(row, "docketNumber"));
        putIfPresent(map, "precedentialStatus", textOf(row, "status"));
        if (row.has("citeCount") && row.get("citeCount").isNumber()) {
            map.put("citeCount", row.get("citeCount").asInt());
        }
        putIfPresent(map, "url", normalizeCourtListenerUrl(textOf(row, "absolute_url")));
        putIfPresent(map, "snippet", truncate(snippet, 500));
        return map;
    }

    private static String primaryCitationFromCluster(JsonNode cluster) {
        List<String> all = allCitationsFromCluster(cluster);
        return all.isEmpty() ? "" : all.get(0);
    }

    private static List<String> allCitationsFromCluster(JsonNode cluster) {
        List<String> out = new ArrayList<>();
        JsonNode citations = cluster.path("citations");
        if (citations.isArray()) {
            for (JsonNode c : citations) {
                if (c.isTextual() && !c.asText().isBlank()) {
                    out.add(c.asText().trim());
                } else if (c.isObject()) {
                    String vol = textOf(c, "volume");
                    String rep = textOf(c, "reporter");
                    String page = textOf(c, "page");
                    String joined = String.join(" ", List.of(vol, rep, page).stream().filter(s -> !s.isBlank()).toList());
                    if (!joined.isBlank()) out.add(joined);
                }
            }
        }
        if (out.isEmpty()) {
            out.addAll(extractCitationList(cluster.path("citation")));
        }
        return out;
    }

    private static List<String> extractCitationList(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node == null || node.isMissingNode() || node.isNull()) return out;
        if (node.isTextual() && !node.asText().isBlank()) {
            out.add(node.asText().trim());
        } else if (node.isArray()) {
            for (JsonNode item : node) {
                if (item.isTextual() && !item.asText().isBlank()) {
                    out.add(item.asText().trim());
                }
            }
        }
        return out;
    }

    private String courtForCluster(String token, JsonNode cluster) {
        String court = extractCourtFromCluster(cluster);
        if (!court.isBlank()) return court;
        Long docketId = extractIdFromApiUrl(textOf(cluster, "docket"), DOCKET_ID_IN_URL);
        if (docketId == null) return "";
        JsonNode docket = executeJson(new Request.Builder().url(apiUrl("/dockets/" + docketId + "/")
                .addQueryParameter("fields", "court_id").build()).get(), token);
        return textOf(docket, "court_id");
    }

    private static String extractCourtFromCluster(JsonNode cluster) {
        String direct = firstNonBlank(
                textOf(cluster, "court_name"),
                textOf(cluster, "court"),
                textOf(cluster, "court_id"));
        if (!direct.isBlank()) return direct;
        JsonNode docket = cluster.path("docket");
        if (docket.isObject()) {
            return firstNonBlank(textOf(docket, "court_name"), textOf(docket, "court"), textOf(docket, "court_id"));
        }
        return "";
    }

    private static Long firstOpinionIdFromCluster(JsonNode cluster) {
        JsonNode subs = cluster.path("sub_opinions");
        if (!subs.isArray()) return null;
        for (JsonNode item : subs) {
            if (item.canConvertToLong()) {
                long id = item.asLong();
                if (id > 0) return id;
            } else if (item.isTextual()) {
                Long id = extractIdFromApiUrl(item.asText(), OPINION_ID_IN_URL);
                if (id != null) return id;
            } else if (item.isObject() && item.has("id") && item.get("id").canConvertToLong()) {
                long id = item.get("id").asLong();
                if (id > 0) return id;
            }
        }
        return null;
    }

    static Long extractIdFromApiUrl(String rawUrl, Pattern pattern) {
        if (rawUrl == null || rawUrl.isBlank()) return null;
        Matcher m = pattern.matcher(rawUrl.trim());
        if (!m.find()) return null;
        try {
            long id = Long.parseLong(m.group(1));
            return id > 0 ? id : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String extractOpinionText(JsonNode opinion) {
        if (opinion == null) return "";
        String cited = textOf(opinion, "html_with_citations");
        if (!cited.isBlank()) return stripHtmlSafe(cited);
        String plain = textOf(opinion, "plain_text");
        if (!plain.isBlank()) return normalizeWhitespace(plain);
        for (String field : List.of("html_with_citations", "html", "html_lawbox", "html_columbia", "xml_harvard")) {
            String html = textOf(opinion, field);
            if (!html.isBlank()) {
                String stripped = stripHtmlSafe(html);
                if (!stripped.isBlank()) return stripped;
            }
        }
        return "";
    }

    /**
     * Linear-time, tag-stripping HTML-to-text converter with no nested regexes.
     * Drops any residual angle brackets so markup cannot survive partial tag inputs.
     */
    static String stripHtmlSafe(String input) {
        if (input == null || input.isEmpty()) return "";
        StringBuilder out = new StringBuilder(input.length());
        boolean inTag = false;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '<') {
                inTag = true;
                out.append(' ');
            } else if (c == '>') {
                inTag = false;
            } else if (!inTag) {
                out.append(c);
            }
        }
        String decoded = decodeBasicEntities(out.toString());
        // Defensive pass to ensure decoded entities cannot reintroduce angle brackets
        decoded = decoded.replace("<", "").replace(">", "");
        return normalizeWhitespace(decoded);
    }

    private static String decodeBasicEntities(String text) {
        return text
                .replace("&nbsp;", " ")
                .replace("&#160;", " ")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&mdash;", "—")
                .replace("&ndash;", "–")
                .replace("&sect;", "§")
                .replace("&amp;", "&");
    }

    private static String normalizeWhitespace(String text) {
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        StringBuilder sb = new StringBuilder(normalized.length());
        int consecutiveNewlines = 0;
        boolean lastWasSpace = false;
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if (c == '\n') {
                if (consecutiveNewlines < 2) {
                    sb.append('\n');
                    consecutiveNewlines++;
                }
                lastWasSpace = false;
            } else if (Character.isWhitespace(c)) {
                if (!lastWasSpace && consecutiveNewlines == 0) {
                    sb.append(' ');
                }
                lastWasSpace = true;
            } else {
                sb.append(c);
                consecutiveNewlines = 0;
                lastWasSpace = false;
            }
        }
        return sb.toString().trim();
    }

    static String normalizeCourtListenerUrl(String raw) {
        if (raw == null || raw.isBlank()) return "";
        try {
            URI uri = URI.create(PRODUCTION_BASE_URL).resolve(raw.trim());
            if ("https".equalsIgnoreCase(uri.getScheme())
                    && "www.courtlistener.com".equalsIgnoreCase(uri.getHost())
                    && uri.getPort() == -1 && uri.getUserInfo() == null
                    && uri.getRawQuery() == null && uri.getFragment() == null
                    && uri.getPath().startsWith("/opinion/")) return uri.toASCIIString();
        } catch (IllegalArgumentException ignored) { }
        return "";
    }

    private static CourtListenerException invalidResponse() {
        return new CourtListenerException("upstream_error", 502,
                LangText.of("CourtListener 未返回有效结果。", "CourtListener returned an invalid response."));
    }

    // ---------------------------------------------------------------- HTTP transport

    private HttpUrl.Builder apiUrl(String path) {
        HttpUrl parsed = HttpUrl.parse(baseUrl + API_V4_PREFIX + path);
        if (parsed == null) {
            throw new CourtListenerException("invalid_endpoint", 400,
                    LangText.of("CourtListener 请求地址无效。", "Invalid CourtListener request URL."));
        }
        if (!allowLocalTest && (!"https".equals(parsed.scheme()) || !"www.courtlistener.com".equalsIgnoreCase(parsed.host()))) {
            throw new CourtListenerException("invalid_endpoint", 400,
                    LangText.of("仅允许连接官方 https://www.courtlistener.com。",
                            "Only https://www.courtlistener.com is permitted."));
        }
        return parsed.newBuilder();
    }

    private JsonNode executeJson(Request.Builder builder, String token) {
        Request request = builder
                .header("Authorization", "Token " + token)
                .header("Accept", "application/json")
                .header("User-Agent", ProductIdentity.userAgent("courtlistener-connector"))
                .build();

        for (int attempt = 0; attempt < 2; attempt++) {
            try (Response response = http.newCall(request).execute()) {
                int code = response.code();
                if (code == 429) {
                    if (attempt == 0) {
                        long waitMs = retryAfterMillis(response.header("Retry-After"));
                        if (waitMs >= 0 && waitMs <= MAX_RETRY_AFTER_MS) {
                            sleepQuietly(waitMs);
                            continue;
                        }
                    }
                    throw new CourtListenerException("rate_limited", 429,
                            LangText.of("CourtListener 请求频率已达上限（429），请稍后再试。",
                                    "CourtListener rate limit reached (429). Please wait a moment and try again."));
                }
                if (code == 401) {
                    throw new CourtListenerException("unauthorized", 401,
                            LangText.of("CourtListener API Token 无效或已失效（401），请在「设置 → 外部工具连接」中核对。",
                                    "Invalid or expired CourtListener API token (401). Check your token in Settings -> External Tool Connections."));
                }
                if (code == 403) {
                    throw new CourtListenerException("forbidden", 403,
                            LangText.of("CourtListener 拒绝了该 API Token 的访问权限（403）。",
                                    "CourtListener rejected access for this API token (403 Forbidden)."));
                }
                if (code == 404) {
                    throw new CourtListenerException("not_found", 404,
                            LangText.of("CourtListener 未找到对应判例或意见记录（404）。",
                                    "CourtListener did not find the requested case or opinion (404)."));
                }
                if (code >= 300 && code < 400) {
                    throw new CourtListenerException("upstream_error", 502,
                            LangText.of("CourtListener 返回了非预期的重定向（" + code + "），出于凭据安全已中止。",
                                    "CourtListener returned an unexpected redirect (" + code + "); aborted to protect credentials."));
                }
                if (code < 200 || code >= 300) {
                    throw new CourtListenerException("upstream_error", code >= 500 ? 502 : code,
                            LangText.of("CourtListener 服务返回错误（HTTP " + code + "），请稍后重试。",
                                    "CourtListener returned an error (HTTP " + code + "). Please retry later."));
                }
                String payload = readBoundedBody(response.body());
                if (payload.isBlank()) {
                    return JSON.createObjectNode();
                }
                return JSON.readTree(payload);
            } catch (CourtListenerException e) {
                throw e;
            } catch (java.io.InterruptedIOException e) {
                log.warn("CourtListener request timed out: path={}", request.url().encodedPath());
                throw new CourtListenerException("network_error", 504,
                        LangText.of("连接 CourtListener 超时，请检查网络或代理设置后重试。",
                                "Connection to CourtListener timed out. Check your network or proxy settings and retry."));
            } catch (IOException e) {
                if (PluginMcpEndpointPolicy.isFakeIpResolutionFailure(e)) {
                    throw new CourtListenerException("network_error", 502, PluginMcpEndpointPolicy.fakeIpFailureMessage());
                }
                log.warn("CourtListener network error: path={} type={}", request.url().encodedPath(), e.getClass().getSimpleName());
                throw new CourtListenerException("network_error", 502,
                        LangText.of("无法连接 CourtListener，请检查网络后重试。",
                                "Could not reach CourtListener. Check your network connection and retry."));
            }
        }
        throw new CourtListenerException("rate_limited", 429,
                LangText.of("CourtListener 请求频率已达上限（429），请稍后再试。",
                        "CourtListener rate limit reached (429). Please wait a moment and try again."));
    }

    private long retryAfterMillis(String header) {
        if (header == null || header.isBlank()) {
            return defaultRetryDelayMs;
        }
        try {
            long seconds = Long.parseLong(header.trim());
            if (seconds < 0) return defaultRetryDelayMs;
            return seconds > 3 ? MAX_RETRY_AFTER_MS + 1 : seconds * 1_000L;
        } catch (NumberFormatException e) {
            return defaultRetryDelayMs;
        }
    }

    private static void sleepQuietly(long millis) {
        if (millis <= 0) return;
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String readBoundedBody(ResponseBody body) throws IOException {
        if (body == null) return "";
        try (InputStream in = body.byteStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int total = 0;
            int read;
            while ((read = in.read(buf)) != -1) {
                total += read;
                if (total > MAX_RESPONSE_BYTES) {
                    throw new CourtListenerException("upstream_error", 502,
                            LangText.of("CourtListener 响应体积超出安全限制。",
                                    "CourtListener response exceeded the maximum allowed size."));
                }
                out.write(buf, 0, read);
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    public static void requireValidToken(String token) {
        if (token == null || token.isBlank()) {
            throw new CourtListenerException("invalid_token", 400,
                    LangText.of("请输入有效的 CourtListener API Token。",
                            "Provide a valid CourtListener API token."));
        }
        String trimmed = token.trim();
        if (trimmed.length() > 512 || trimmed.codePoints().anyMatch(c -> c <= 32 || c >= 127)) {
            throw new CourtListenerException("invalid_token", 400,
                    LangText.of("API Token 格式无效（不能包含空格或控制字符）。",
                            "Invalid API token format (must not contain spaces or control characters)."));
        }
    }

    private static String textOf(JsonNode node, String field) {
        if (node == null || !node.has(field) || node.get(field).isNull()) return "";
        return node.get(field).asText("").trim();
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return "";
    }

    private static String asString(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    private static void putIfPresent(Map<String, Object> target, String key, String value) {
        if (value != null && !value.isBlank()) {
            target.put(key, value);
        }
    }

    private static String truncate(String text, int max) {
        if (text == null || text.length() <= max) return text == null ? "" : text;
        return text.substring(0, max) + "…";
    }
}
