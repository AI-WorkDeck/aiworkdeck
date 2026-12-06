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

/**
 * SEC EDGAR（美国证券交易委员会）备案全文检索来源，evidence.retrieve.v1 公开 SPI 实现。
 *
 * EDGAR 无需密钥，但公平访问政策要求声明 User-Agent 且速率不超过 10 次/秒：
 * User-Agent 可经环境变量 AWD_EVIDENCE_USER_AGENT 覆盖为使用方自己的标识
 * （SEC 建议形如 "公司名 联系邮箱"），限速器以 120ms 最小间隔兜底。
 *
 * 每条命中是一份备案文件：locator = accession number + 文件名（EDGAR 的记录主键），
 * sourceUri 直达 sec.gov Archives 原文，面板可跳转核验。
 */
public class SecEdgarProvider implements EvidenceProvider {

    private static final System.Logger LOG = System.getLogger(SecEdgarProvider.class.getName());
    private static final String SEARCH = "https://efts.sec.gov/LATEST/search-index";
    private static final String DEFAULT_USER_AGENT =
            "AIWorkDeck courtlistener-edgar-evidence/1.0.0 (open-source example; set AWD_EVIDENCE_USER_AGENT)";

    private final HttpTransport transport;
    private final Supplier<String> userAgentSupplier;
    private final RateLimiter rateLimiter;

    /** 宿主入口：无参构造，User-Agent 取自环境变量或默认值。 */
    public SecEdgarProvider() {
        this(new HttpTransport.Jdk(),
                () -> {
                    String ua = System.getenv("AWD_EVIDENCE_USER_AGENT");
                    return ua == null || ua.isBlank() ? DEFAULT_USER_AGENT : ua;
                },
                new RateLimiter(120));
    }

    SecEdgarProvider(HttpTransport transport, Supplier<String> userAgentSupplier, RateLimiter rateLimiter) {
        this.transport = transport;
        this.userAgentSupplier = userAgentSupplier;
        this.rateLimiter = rateLimiter;
    }

    @Override
    public String sourceId() {
        return "courtlistener-edgar-evidence.sec-edgar";
    }

    @Override
    public List<EvidenceItem> retrieve(EvidenceQuery query) {
        List<EvidenceItem> out = new ArrayList<>();
        if (query == null || query.query() == null || query.query().isBlank()) {
            return out;
        }
        int limit = query.limit() > 0 ? query.limit() : 10;
        try {
            rateLimiter.acquire();
            String url = SEARCH + "?q=" + URLEncoder.encode(query.query(), StandardCharsets.UTF_8)
                    + "&dateRange=all";
            HttpTransport.Response res = transport.get(url, Map.of(
                    "User-Agent", userAgentSupplier.get(),
                    "Accept", "application/json"));
            if (res.status() != 200) {
                LOG.log(System.Logger.Level.WARNING, "EDGAR search returned HTTP " + res.status());
                return List.of();
            }
            Map<String, Object> root = MiniJson.obj(MiniJson.parse(res.body()));
            Map<String, Object> hits = MiniJson.obj(root.get("hits"));
            for (Object hitObj : MiniJson.arr(hits.get("hits"))) {
                addItem(out, MiniJson.obj(hitObj), query.asOf());
                if (out.size() >= limit) {
                    break;
                }
            }
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "EDGAR retrieve failed, degrading to empty: " + e.getMessage());
            return List.of();
        }
        return out;
    }

    private void addItem(List<EvidenceItem> out, Map<String, Object> hit, LocalDate asOf) {
        String id = MiniJson.str(hit, "_id");
        Map<String, Object> source = MiniJson.obj(hit.get("_source"));
        String adsh = MiniJson.str(source, "adsh");
        String displayName = MiniJson.firstStr(source, "display_names", "displayNames");
        String cik = MiniJson.firstStr(source, "ciks");
        String form = MiniJson.str(source, "form");
        String fileDate = MiniJson.str(source, "file_date", "fileDate");
        String fileType = MiniJson.str(source, "file_type", "fileType");
        String fileDescription = MiniJson.str(source, "file_description", "fileDescription");

        String fileName = null;
        if (id != null && id.contains(":")) {
            fileName = id.substring(id.indexOf(':') + 1);
        }
        if (adsh == null || fileName == null || cik == null) {
            return; // 缺记录主键/原文路径即丢弃（契约规则）
        }
        LocalDate filed = EvidenceSupport.parseDate(fileDate);
        if (asOf != null && filed != null && filed.isAfter(asOf)) {
            return;
        }
        long cikNumber;
        try {
            cikNumber = Long.parseLong(cik);
        } catch (NumberFormatException e) {
            return;
        }
        String sourceUri = "https://www.sec.gov/Archives/edgar/data/" + cikNumber + "/"
                + adsh.replace("-", "") + "/" + fileName;
        String locator = adsh + " · " + fileName;
        String excerpt = (displayName == null ? "" : displayName)
                + (form != null ? " — Form " + form : "")
                + (fileType != null && !fileType.equals(form) ? " (" + fileType + ")" : "")
                + (fileDate != null ? ", filed " + fileDate : "")
                + (fileDescription != null ? ". " + fileDescription : "");
        out.add(new EvidenceItem(
                "sec-edgar:" + adsh + ":" + fileName,
                sourceUri,
                EvidenceSupport.sha256(displayName, form, fileType, fileDate, adsh, fileName),
                null,
                filed,
                locator,
                excerpt.isBlank() ? null : excerpt,
                "text/html",
                "public",
                List.of("SEC EDGAR full-text search (efts.sec.gov)", sourceUri),
                null, null, null));
    }
}
