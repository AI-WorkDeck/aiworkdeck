// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.example.courtlisteneredgar;

import com.checkba.plugin.api.evidence.EvidenceItem;
import com.checkba.plugin.api.evidence.EvidenceProvider;
import com.checkba.plugin.api.evidence.EvidenceQuery;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * CourtListener（Free Law Project）美国判例来源，evidence.retrieve.v1 公开 SPI 实现。
 *
 * 两种问法分流：查询本身像引证（如 "410 U.S. 113"）时走 citation-lookup（引证核验，
 * 天然防 AI 编造引证）；否则走 search API 的判例检索。返回条目的 locator 就是引证本身
 * （或案卷号+法院），点开 sourceUri 即达判例原文页——References/Sources 面板据此跳转。
 *
 * 密钥纪律：CourtListener API 现要求 token 认证。本实现只从环境变量
 * COURTLISTENER_API_TOKEN 读用户自备的免费 token，绝不硬编码；未配置 token 时
 * 按契约降级为空列表（并记日志），不抛异常、不编造结果。
 */
public class CourtListenerProvider implements EvidenceProvider {

    private static final System.Logger LOG = System.getLogger(CourtListenerProvider.class.getName());
    private static final String BASE = "https://www.courtlistener.com/api/rest/v4";
    private static final String SITE = "https://www.courtlistener.com";
    private static final String USER_AGENT = "AIWorkDeck-CourtListenerEvidence/1.0.0 (+https://www.courtlistener.com/help/api/)";
    /** 常见美国引证形态：卷号 + 报告系列 + 页码。命中即走引证核验通道。 */
    private static final Pattern CITATION = Pattern.compile(
            "\\b\\d+\\s+(U\\.S\\.|F\\.2d|F\\.3d|F\\.4th|F\\.\\s?Supp\\.|S\\. Ct\\.|L\\. Ed\\. 2d|B\\.R\\.|A\\.2d|A\\.3d|P\\.2d|P\\.3d|N\\.E\\.2d|N\\.W\\.2d|S\\.E\\.2d|S\\.W\\.2d|So\\. 2d|So\\. 3d)\\s+\\d+\\b");

    private final HttpTransport transport;
    private final Supplier<String> tokenSupplier;
    private final RateLimiter rateLimiter;

    /** 宿主入口：无参构造，token 取自环境变量。 */
    public CourtListenerProvider() {
        this(new HttpTransport.Jdk(), () -> System.getenv("COURTLISTENER_API_TOKEN"), new RateLimiter(12000));
    }

    CourtListenerProvider(HttpTransport transport, Supplier<String> tokenSupplier, RateLimiter rateLimiter) {
        this.transport = transport;
        this.tokenSupplier = tokenSupplier;
        this.rateLimiter = rateLimiter;
    }

    @Override
    public String sourceId() {
        return "courtlistener-edgar-evidence.courtlistener";
    }

    @Override
    public List<EvidenceItem> retrieve(EvidenceQuery query) {
        List<EvidenceItem> out = new ArrayList<>();
        if (query == null || query.query() == null || query.query().isBlank()) {
            return out;
        }
        String token = tokenSupplier.get();
        if (token == null || token.isBlank()) {
            LOG.log(System.Logger.Level.WARNING,
                    "COURTLISTENER_API_TOKEN is not set; CourtListener source degrades to empty results");
            return out;
        }
        int limit = query.limit() > 0 ? query.limit() : 10;
        try {
            rateLimiter.acquire();
            if (CITATION.matcher(query.query()).find()) {
                collectFromCitationLookup(query, token, limit, out);
            } else {
                collectFromSearch(query, token, limit, out);
            }
        } catch (RuntimeException e) {
            // 契约：来源不可用降级为空列表，绝不把异常抛给编排层
            LOG.log(System.Logger.Level.WARNING, "CourtListener retrieve failed, degrading to empty: " + e.getMessage());
            return List.of();
        }
        return out;
    }

    private void collectFromCitationLookup(EvidenceQuery query, String token, int limit, List<EvidenceItem> out) {
        String body = "{\"text\":" + jsonString(query.query()) + "}";
        HttpTransport.Response res = transport.postJson(BASE + "/citation-lookup/",
                body, headers(token));
        if (res.status() != 200) {
            LOG.log(System.Logger.Level.WARNING, "citation-lookup returned HTTP " + res.status());
            return;
        }
        for (Object entryObj : MiniJson.arr(MiniJson.parse(res.body()))) {
            Map<String, Object> entry = MiniJson.obj(entryObj);
            Long status = MiniJson.lng(entry, "status");
            if (status != null && status != 200) {
                continue; // 未查到该引证：如实跳过，绝不编造判例
            }
            String citation = MiniJson.str(entry, "citation");
            for (Object clusterObj : MiniJson.arr(entry.get("clusters"))) {
                addItem(out, MiniJson.obj(clusterObj), citation, query.asOf());
                if (out.size() >= limit) {
                    return;
                }
            }
        }
    }

    private void collectFromSearch(EvidenceQuery query, String token, int limit, List<EvidenceItem> out) {
        String url = BASE + "/search/?type=o&order_by=score%20desc&q="
                + URLEncoder.encode(query.query(), StandardCharsets.UTF_8);
        HttpTransport.Response res = transport.get(url, headers(token));
        if (res.status() != 200) {
            LOG.log(System.Logger.Level.WARNING, "search returned HTTP " + res.status());
            return;
        }
        Map<String, Object> root = MiniJson.obj(MiniJson.parse(res.body()));
        for (Object resultObj : MiniJson.arr(root.get("results"))) {
            addItem(out, MiniJson.obj(resultObj), null, query.asOf());
            if (out.size() >= limit) {
                return;
            }
        }
    }

    private void addItem(List<EvidenceItem> out, Map<String, Object> node, String citationHint, LocalDate asOf) {
        String caseName = MiniJson.str(node, "caseName", "case_name");
        String citation = citationHint != null ? citationHint
                : MiniJson.firstStr(node, "citation", "citations");
        String absoluteUrl = MiniJson.str(node, "absolute_url", "absoluteUrl");
        Long clusterId = MiniJson.lng(node, "cluster_id", "clusterId", "id");
        String dateFiled = MiniJson.str(node, "dateFiled", "date_filed", "dateFiledStr");
        String court = MiniJson.str(node, "court", "court_citation_string");
        String docketNumber = MiniJson.str(node, "docketNumber", "docket_number");

        // 契约定版规则：给不出精确定位符（引证，或案卷号）与原文链接的内容直接丢弃
        String locator = citation != null ? citation
                : (docketNumber != null ? docketNumber + (court != null ? " (" + court + ")" : "") : null);
        if (locator == null || absoluteUrl == null || caseName == null) {
            return;
        }
        LocalDate filed = EvidenceSupport.parseDate(dateFiled);
        if (asOf != null && filed != null && filed.isAfter(asOf)) {
            return; // as_of 时点语义：只返回该日期（含）之前生效的证据
        }
        String sourceUri = absoluteUrl.startsWith("http") ? absoluteUrl : SITE + absoluteUrl;
        String evidenceId = clusterId != null
                ? "courtlistener:cluster:" + clusterId
                : "courtlistener:cite:" + EvidenceSupport.sha256(locator, sourceUri).substring(0, 16);
        String excerpt = caseName
                + (citation != null ? ", " + citation : "")
                + (court != null ? " (" + court + ")" : "")
                + (dateFiled != null ? ", " + dateFiled : "")
                + excerptTail(node);
        out.add(new EvidenceItem(
                evidenceId,
                sourceUri,
                EvidenceSupport.sha256(caseName, locator, dateFiled, court, sourceUri),
                null, // retrievedAt 不入条目：保证幂等重放下整条证据逐字一致
                filed,
                locator,
                excerpt,
                "text/html",
                "public",
                List.of("CourtListener API v4 (Free Law Project)", sourceUri),
                null, null, null));
    }

    private String excerptTail(Map<String, Object> node) {
        String snippet = EvidenceSupport.stripTags(MiniJson.str(node, "snippet", "excerpt"));
        return snippet == null ? "" : ". " + snippet;
    }

    private Map<String, String> headers(String token) {
        return Map.of(
                "Authorization", "Token " + token,
                "Accept", "application/json",
                "User-Agent", USER_AGENT);
    }

    private static String jsonString(String raw) {
        StringBuilder sb = new StringBuilder("\"");
        for (char c : raw.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> sb.append(c);
            }
        }
        return sb.append('"').toString();
    }
}
