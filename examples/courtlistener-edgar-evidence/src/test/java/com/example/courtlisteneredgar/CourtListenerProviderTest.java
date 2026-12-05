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

class CourtListenerProviderTest {

    private CourtListenerProvider provider(FixtureTransport transport) {
        return new CourtListenerProvider(transport, () -> "test-token", new RateLimiter(0));
    }

    private EvidenceQuery query(String text, LocalDate asOf, int limit) {
        return new EvidenceQuery("1", text, asOf, List.of(), Map.of(), limit);
    }

    @Test
    void citationQueryResolvesToAnchoredItem() {
        FixtureTransport transport = new FixtureTransport();
        List<EvidenceItem> items = provider(transport).retrieve(query("410 U.S. 113", null, 5));
        assertEquals(1, items.size());
        EvidenceItem item = items.get(0);
        assertEquals("courtlistener:cluster:111551", item.evidenceId());
        assertEquals("410 U.S. 113", item.locator());
        assertEquals("https://www.courtlistener.com/opinion/111551/roe-v-wade/", item.sourceUri());
        assertEquals(LocalDate.of(1973, 1, 22), item.effectiveDate());
        assertTrue(item.excerpt().startsWith("Roe v. Wade, 410 U.S. 113"));
        assertTrue(transport.lastUrl.contains("citation-lookup"));
        assertEquals("Token test-token", transport.lastHeaders.get("Authorization"));
    }

    @Test
    void searchQueryDropsResultsWithoutLocator() {
        FixtureTransport transport = new FixtureTransport();
        List<EvidenceItem> items = provider(transport).retrieve(query("abortion rights precedent", null, 5));
        // 夹具第二条既无引证也无案卷号：按契约丢弃，不得编造定位符
        assertEquals(1, items.size());
        assertEquals("410 U.S. 113", items.get(0).locator());
        assertTrue(items.get(0).excerpt().contains("class action challenging"));
        assertTrue(!items.get(0).excerpt().contains("<em>"), "摘要应去掉 HTML 高亮标签");
    }

    @Test
    void missingTokenDegradesToEmptyWithoutCallingNetwork() {
        FixtureTransport transport = new FixtureTransport();
        CourtListenerProvider noToken = new CourtListenerProvider(transport, () -> null, new RateLimiter(0));
        assertEquals(List.of(), noToken.retrieve(query("410 U.S. 113", null, 5)));
        assertEquals(0, transport.calls.get());
    }

    @Test
    void httpFailureDegradesToEmpty() {
        FixtureTransport transport = new FixtureTransport(500);
        assertEquals(List.of(), provider(transport).retrieve(query("410 U.S. 113", null, 5)));
    }

    @Test
    void asOfExcludesLaterDecisions() {
        FixtureTransport transport = new FixtureTransport();
        List<EvidenceItem> items = provider(transport)
                .retrieve(query("410 U.S. 113", LocalDate.of(1970, 1, 1), 5));
        assertEquals(List.of(), items);
    }

    @Test
    void replayIsIdempotent() {
        CourtListenerProvider provider = provider(new FixtureTransport());
        List<EvidenceItem> first = provider.retrieve(query("410 U.S. 113", null, 5));
        List<EvidenceItem> second = provider.retrieve(query("410 U.S. 113", null, 5));
        assertEquals(first.stream().map(EvidenceItem::evidenceId).toList(),
                second.stream().map(EvidenceItem::evidenceId).toList());
        assertEquals(first.stream().map(EvidenceItem::contentHash).toList(),
                second.stream().map(EvidenceItem::contentHash).toList());
    }
}
