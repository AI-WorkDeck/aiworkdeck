// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.example.courtlisteneredgar;

import com.checkba.plugin.api.evidence.EvidenceItem;
import com.checkba.plugin.api.evidence.EvidenceQuery;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SecEdgarProviderTest {

    private SecEdgarProvider provider(FixtureTransport transport) {
        return new SecEdgarProvider(transport, () -> "Test Research test@example.com", new RateLimiter(0));
    }

    private EvidenceQuery query(String text, LocalDate asOf, int limit) {
        return new EvidenceQuery("1", text, asOf, List.of(), Map.of(), limit);
    }

    @Test
    void hitsMapToAnchoredItems() {
        FixtureTransport transport = new FixtureTransport();
        List<EvidenceItem> items = provider(transport).retrieve(query("revenue recognition", null, 5));
        assertEquals(2, items.size());
        EvidenceItem first = items.get(0);
        assertEquals("sec-edgar:0001437749-19-004926:ex_135788.htm", first.evidenceId());
        assertEquals("0001437749-19-004926 · ex_135788.htm", first.locator());
        assertEquals("https://www.sec.gov/Archives/edgar/data/1389002/000143774919004926/ex_135788.htm",
                first.sourceUri());
        assertEquals(LocalDate.of(2019, 3, 14), first.effectiveDate());
        assertTrue(first.excerpt().contains("MARIN SOFTWARE INC"));
        assertTrue(first.excerpt().contains("Form 10-K"));
        assertEquals("Test Research test@example.com", transport.lastHeaders.get("User-Agent"));
    }

    @Test
    void limitIsRespected() {
        List<EvidenceItem> items = provider(new FixtureTransport()).retrieve(query("revenue", null, 1));
        assertEquals(1, items.size());
    }

    @Test
    void asOfExcludesLaterFilings() {
        List<EvidenceItem> items = provider(new FixtureTransport())
                .retrieve(query("revenue", LocalDate.of(2020, 1, 1), 5));
        assertEquals(1, items.size());
        assertTrue(items.get(0).evidenceId().contains("0001437749"));
    }

    @Test
    void httpFailureDegradesToEmpty() {
        assertEquals(List.of(), provider(new FixtureTransport(503)).retrieve(query("revenue", null, 5)));
    }

    @Test
    void replayIsIdempotent() {
        SecEdgarProvider provider = provider(new FixtureTransport());
        List<EvidenceItem> first = provider.retrieve(query("revenue", null, 5));
        List<EvidenceItem> second = provider.retrieve(query("revenue", null, 5));
        assertEquals(first.stream().map(EvidenceItem::evidenceId).toList(),
                second.stream().map(EvidenceItem::evidenceId).toList());
        assertEquals(first.stream().map(EvidenceItem::contentHash).toList(),
                second.stream().map(EvidenceItem::contentHash).toList());
    }
}
