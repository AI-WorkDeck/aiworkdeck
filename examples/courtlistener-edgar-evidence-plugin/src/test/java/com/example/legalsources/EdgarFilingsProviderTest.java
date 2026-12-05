// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.example.legalsources;

import com.checkba.plugin.api.evidence.EvidenceItem;
import com.checkba.plugin.api.evidence.EvidenceProviderConformanceKit;
import com.checkba.plugin.api.evidence.EvidenceQuery;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EdgarFilingsProviderTest {

    private static EvidenceQuery q(String text, LocalDate asOf, int limit) {
        return new EvidenceQuery("1", text, asOf, List.of(), Map.of(), limit);
    }

    private static EdgarFilingsProvider provider(Transport t, String userAgent) {
        return new EdgarFilingsProvider(t, name -> EdgarFilingsProvider.UA_ENV.equals(name) ? userAgent : null,
                FixtureTransport.CLOCK);
    }

    @Test
    void conformance() {
        assertEquals(List.of(), EvidenceProviderConformanceKit.run(
                provider(FixtureTransport.of("edgar-submissions.json"), null), q("CIK 999999 10-K", null, 5)));
    }

    @Test
    void cikQueryListsFilingsWithPrimaryDocumentLinks() {
        var t = FixtureTransport.of("edgar-submissions.json");
        List<EvidenceItem> items = provider(t, null).retrieve(q("filings for CIK 0000999999", null, 10));

        assertEquals("https://data.sec.gov/submissions/CIK0000999999.json", t.requests.get(0).uri().toString());
        assertEquals(4, items.size());
        EvidenceItem tenK = items.get(1);
        assertEquals("sec-edgar:0000999999-24-000012", tenK.evidenceId());
        assertEquals("https://www.sec.gov/Archives/edgar/data/999999/000099999924000012/exmp-20231231.htm",
                tenK.sourceUri());
        assertEquals("accession 0000999999-24-000012 / 10-K / exmp-20231231.htm", tenK.locator());
        assertEquals(LocalDate.of(2024, 2, 20), tenK.effectiveDate());
        assertTrue(tenK.contentHash().matches("[0-9a-f]{64}"));
    }

    @Test
    void formFilterAndLimit() {
        var p = provider(FixtureTransport.of("edgar-submissions.json"), null);
        assertEquals(List.of("sec-edgar:0000999999-24-000012", "sec-edgar:0000999999-23-000020"),
                p.retrieve(q("CIK 999999 10-K", null, 10)).stream().map(EvidenceItem::evidenceId).toList());
        assertEquals(1, p.retrieve(q("CIK 999999 10-K", null, 1)).size());
        assertEquals(List.of("sec-edgar:0000999999-24-000031"),
                p.retrieve(q("CIK 999999 10-K/A", null, 10)).stream().map(EvidenceItem::evidenceId).toList());
    }

    @Test
    void amendmentMarksTheOriginalAsSuperseded() {
        List<EvidenceItem> items = provider(FixtureTransport.of("edgar-submissions.json"), null)
                .retrieve(q("CIK 999999", null, 10));
        EvidenceItem amendment = items.get(0);
        EvidenceItem original = items.get(1);
        EvidenceItem unrelated = items.get(3);

        assertEquals("sec-edgar:0000999999-24-000012", amendment.supersedes());
        assertEquals(LocalDate.of(2024, 5, 2).atStartOfDay(), original.supersededAt());
        assertNull(unrelated.supersededAt());
        assertNull(unrelated.supersedes());
    }

    @Test
    void asOfHidesLaterFilingsAndTheirSupersedeSignal() {
        List<EvidenceItem> items = provider(FixtureTransport.of("edgar-submissions.json"), null)
                .retrieve(q("CIK 999999 10-K", LocalDate.of(2024, 3, 1), 10));
        assertEquals("sec-edgar:0000999999-24-000012", items.get(0).evidenceId());
        assertNull(items.get(0).supersededAt());
    }

    @Test
    void accessionNumberSelectsOneFiling() {
        var t = FixtureTransport.of("edgar-submissions.json");
        List<EvidenceItem> items = provider(t, null).retrieve(q("see 0000999999-23-000044", null, 10));
        assertEquals(List.of("sec-edgar:0000999999-23-000044"), items.stream().map(EvidenceItem::evidenceId).toList());
        assertEquals("https://data.sec.gov/submissions/CIK0000999999.json", t.requests.get(0).uri().toString());
    }

    @Test
    void userAgentIsConfigurableWithGenericPlaceholder() {
        var placeholder = FixtureTransport.of("edgar-submissions.json");
        provider(placeholder, null).retrieve(q("CIK 999999", null, 1));
        assertEquals(EdgarFilingsProvider.PLACEHOLDER_UA, placeholder.header("User-Agent"));
        assertTrue(EdgarFilingsProvider.PLACEHOLDER_UA.endsWith("@example.com"));

        var configured = FixtureTransport.of("edgar-submissions.json");
        provider(configured, "Example Law LLP it@example.org").retrieve(q("CIK 999999", null, 1));
        assertEquals("Example Law LLP it@example.org", configured.header("User-Agent"));
    }

    @Test
    void queryWithoutCompanyIdentifierMakesNoRequest() {
        var t = FixtureTransport.of("edgar-submissions.json");
        assertEquals(List.of(), provider(t, null).retrieve(q("latest 10-K of some company", null, 5)));
        assertTrue(t.requests.isEmpty());
    }

    @Test
    void unavailableSourceDegradesToEmptyList() {
        assertEquals(List.of(), provider(FixtureTransport.status(403, "Undeclared Automated Tool"), null)
                .retrieve(q("CIK 999999", null, 5)));
        assertEquals(List.of(), provider(FixtureTransport.failing(), null).retrieve(q("CIK 999999", null, 5)));
    }
}
