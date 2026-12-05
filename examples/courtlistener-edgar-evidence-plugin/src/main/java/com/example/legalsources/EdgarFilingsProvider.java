// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.example.legalsources;

import com.checkba.plugin.api.evidence.EvidenceItem;
import com.checkba.plugin.api.evidence.EvidenceProvider;
import com.checkba.plugin.api.evidence.EvidenceQuery;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lists SEC EDGAR filings for a company through data.sec.gov/submissions.
 *
 * <p>The query must name a company by CIK ({@code CIK 320193}) or a filing by accession number
 * ({@code 0000320193-23-000106}); a form type in the query ({@code 10-K}, {@code 8-K}, ...)
 * filters the list. Each filing links to its primary document on www.sec.gov.
 *
 * <p>Amendments: when a later {@code <form>/A} covers the same report date, the original gets
 * {@code supersededAt} and the amendment gets {@code supersedes}, so an older filing never
 * passes for the latest one.
 *
 * <p>SEC asks every automated client for a descriptive User-Agent (organisation and contact).
 * It is read from the {@code secUserAgent} setting or {@code SEC_EDGAR_USER_AGENT}; the default
 * is a generic placeholder that users should replace.
 */
public class EdgarFilingsProvider extends SourceSupport implements EvidenceProvider {

    static final String SOURCE_ID = "courtlistener-edgar-evidence-plugin.sec-edgar";
    static final String UA_SETTING = "secUserAgent";
    static final String UA_ENV = "SEC_EDGAR_USER_AGENT";
    static final String PLACEHOLDER_UA = "AI WorkDeck sample evidence plugin admin@example.com";
    private static final Pattern CIK = Pattern.compile("(?i)\\bCIK[\\s:#]*0*(\\d{1,10})\\b");
    private static final Pattern ACCESSION = Pattern.compile("\\b(\\d{10})-(\\d{2})-(\\d{6})\\b");
    private static final Pattern FORM = Pattern.compile(
            "(?i)(?<![\\w-])(10-K|10-Q|8-K|20-F|40-F|6-K|S-1|S-4|DEF 14A)(/A)?(?![\\w-])");
    private static final int DEFAULT_LIMIT = 5;
    private static final System.Logger LOG = System.getLogger(EdgarFilingsProvider.class.getName());
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Clock clock;

    public EdgarFilingsProvider() {
        this(Transport.jdk(), System::getenv, Clock.systemDefaultZone());
    }

    EdgarFilingsProvider(Transport transport, UnaryOperator<String> env, Clock clock) {
        super(transport, env);
        this.clock = clock;
    }

    @Override
    public String sourceId() {
        return SOURCE_ID;
    }

    private record Filing(String accession, String form, LocalDate filed, String reportDate, String document) {
        String evidenceId() {
            return "sec-edgar:" + accession;
        }
    }

    @Override
    public List<EvidenceItem> retrieve(EvidenceQuery query) {
        String text = query.query() == null ? "" : query.query();
        String accession = null;
        long cik;
        Matcher a = ACCESSION.matcher(text);
        Matcher c = CIK.matcher(text);
        if (a.find()) {
            accession = a.group();
            cik = Long.parseLong(a.group(1));
        } else if (c.find()) {
            cik = Long.parseLong(c.group(1));
        } else {
            return List.of(); // no company identifier: nothing to look up
        }
        if (cik <= 0) {
            return List.of();
        }
        Matcher f = FORM.matcher(text);
        String form = accession == null && f.find() ? f.group().toUpperCase(Locale.ROOT) : null;

        JsonNode recent;
        try {
            HttpRequest req = HttpRequest.newBuilder(
                            URI.create(String.format("https://data.sec.gov/submissions/CIK%010d.json", cik)))
                    .timeout(Duration.ofSeconds(8))
                    .header("User-Agent", config(UA_SETTING, UA_ENV, PLACEHOLDER_UA))
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            Transport.Response r = transport.send(req);
            if (r.status() != 200) {
                LOG.log(System.Logger.Level.WARNING, "SEC EDGAR returned HTTP {0}; no evidence", r.status());
                return List.of();
            }
            recent = JSON.readTree(r.body()).path("filings").path("recent");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        } catch (Exception e) {
            LOG.log(System.Logger.Level.WARNING, "SEC EDGAR unavailable: {0}", e.toString());
            return List.of();
        }

        List<Filing> all = new ArrayList<>();
        JsonNode acc = recent.path("accessionNumber");
        for (int i = 0; i < acc.size(); i++) {
            LocalDate filed = CourtListenerProvider.parseDate(recent.path("filingDate").path(i).asText(""));
            String doc = recent.path("primaryDocument").path(i).asText("");
            String accNo = acc.path(i).asText("");
            if (filed == null || doc.isBlank() || !ACCESSION.matcher(accNo).matches()) {
                continue; // no precise locator
            }
            all.add(new Filing(accNo, recent.path("form").path(i).asText(""), filed,
                    recent.path("reportDate").path(i).asText(""), doc));
        }

        LocalDateTime now = LocalDateTime.now(clock);
        int limit = query.limit() > 0 ? query.limit() : DEFAULT_LIMIT;
        List<EvidenceItem> out = new ArrayList<>();
        for (Filing filing : all) {
            if (accession != null ? !accession.equals(filing.accession())
                    : form != null && !form.equals(filing.form())) {
                continue;
            }
            if (query.asOf() != null && filing.filed().isAfter(query.asOf())) {
                continue;
            }
            out.add(toItem(cik, filing, all, query.asOf(), now));
            if (out.size() >= limit) {
                break;
            }
        }
        return out;
    }

    private static EvidenceItem toItem(long cik, Filing f, List<Filing> all, LocalDate asOf, LocalDateTime now) {
        Filing amendment = null;
        Filing original = null;
        for (Filing o : all) {
            if (o == f || f.reportDate().isBlank() || !f.reportDate().equals(o.reportDate())
                    || (asOf != null && o.filed().isAfter(asOf))) {
                continue;
            }
            if (o.form().equals(f.form() + "/A") && o.filed().isAfter(f.filed())
                    && (amendment == null || o.filed().isAfter(amendment.filed()))) {
                amendment = o;
            }
            if (f.form().equals(o.form() + "/A") && o.filed().isBefore(f.filed())) {
                original = o;
            }
        }
        String folder = f.accession().replace("-", "");
        String uri = "https://www.sec.gov/Archives/edgar/data/" + cik + "/" + folder + "/" + f.document();
        String canonical = String.join("\n", "sec-edgar-filing-v1", Long.toString(cik), f.accession(), f.form(),
                f.filed().toString(), f.reportDate(), f.document());
        return new EvidenceItem(
                f.evidenceId(),
                uri,
                sha256(canonical),
                now,
                f.filed(),
                "accession " + f.accession() + " / " + f.form() + " / " + f.document(),
                f.form() + " filed " + f.filed() + (f.reportDate().isBlank() ? "" : ", period " + f.reportDate()),
                "text/html",
                "public",
                List.of("SEC EDGAR submissions API", "CIK " + cik),
                original == null ? null : original.evidenceId(),
                null,
                amendment == null ? null : amendment.filed().atStartOfDay());
    }
}
