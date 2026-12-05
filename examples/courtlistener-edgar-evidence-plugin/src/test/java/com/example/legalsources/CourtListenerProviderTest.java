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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CourtListenerProviderTest {

    private static EvidenceQuery q(String text, LocalDate asOf) {
        return new EvidenceQuery("1", text, asOf, List.of(), Map.of(), 5);
    }

    private static CourtListenerProvider provider(Transport t, String token) {
        return new CourtListenerProvider(t, name -> CourtListenerProvider.TOKEN_ENV.equals(name) ? token : null,
                FixtureTransport.CLOCK);
    }

    @Test
    void conformance() {
        var provider = provider(FixtureTransport.of("courtlistener-single.json"), null);
        assertEquals(List.of(), EvidenceProviderConformanceKit.run(provider,
                q("Obergefell v. Hodges, 576 U.S. 644 (2015)", null)));
    }

    @Test
    void resolvesCitationToClickableOpinionLink() {
        var t = FixtureTransport.of("courtlistener-single.json");
        List<EvidenceItem> items = provider(t, null).retrieve(q("Obergefell v. Hodges (576 U.S. 644)", null));

        assertEquals(1, items.size());
        EvidenceItem item = items.get(0);
        assertEquals("courtlistener:cluster:2812209", item.evidenceId());
        assertEquals("https://www.courtlistener.com/opinion/2812209/obergefell-v-hodges/", item.sourceUri());
        assertEquals("576 U.S. 644 (CourtListener cluster 2812209)", item.locator());
        assertEquals(LocalDate.of(2015, 6, 26), item.effectiveDate());
        assertTrue(item.excerpt().contains("Obergefell v. Hodges"));
        assertTrue(item.excerpt().contains("135 S. Ct. 2584"));
        assertTrue(item.contentHash().matches("[0-9a-f]{64}"));

        assertEquals("POST", t.requests.get(0).method());
        assertEquals(CourtListenerProvider.ENDPOINT, t.requests.get(0).uri().toString());
    }

    @Test
    void tokenIsOptionalAndOnlySentWhenConfigured() {
        var anon = FixtureTransport.of("courtlistener-single.json");
        provider(anon, null).retrieve(q("576 U.S. 644", null));
        assertNull(anon.header("Authorization"));

        var authed = FixtureTransport.of("courtlistener-single.json");
        provider(authed, "test-token-not-real").retrieve(q("576 U.S. 644", null));
        assertEquals("Token test-token-not-real", authed.header("Authorization"));
    }

    @Test
    void ambiguousCitationReturnsEveryCandidateAndDropsNotFound() {
        List<EvidenceItem> items = provider(FixtureTransport.of("courtlistener-mixed.json"), null)
                .retrieve(q("1 H. 150 and 1 U.S. 200", null));

        assertEquals(List.of("courtlistener:cluster:2000001", "courtlistener:cluster:2000002"),
                items.stream().map(EvidenceItem::evidenceId).toList());
        assertNotEquals(items.get(0).contentHash(), items.get(1).contentHash());
    }

    @Test
    void upstreamCorrectionKeepsIdButChangesHash() {
        String original = FixtureTransport.read("courtlistener-single.json");
        String corrected = original.replace("\"case_name\": \"Obergefell v. Hodges\"",
                "\"case_name\": \"Obergefell v. Hodges, Director, Ohio Department of Health\"");
        EvidenceItem before = provider(FixtureTransport.status(200, original), null)
                .retrieve(q("576 U.S. 644", null)).get(0);
        EvidenceItem after = provider(FixtureTransport.status(200, corrected), null)
                .retrieve(q("576 U.S. 644", null)).get(0);

        assertEquals(before.evidenceId(), after.evidenceId());
        assertNotEquals(before.contentHash(), after.contentHash());
    }

    @Test
    void asOfBeforeTheDecisionReturnsNothing() {
        var p = provider(FixtureTransport.of("courtlistener-single.json"), null);
        assertEquals(List.of(), p.retrieve(q("576 U.S. 644", LocalDate.of(2015, 6, 25))));
        assertEquals(1, p.retrieve(q("576 U.S. 644", LocalDate.of(2015, 6, 26))).size());
    }

    @Test
    void unavailableSourceDegradesToEmptyList() {
        assertEquals(List.of(), provider(FixtureTransport.status(401, "{\"detail\":\"x\"}"), null)
                .retrieve(q("576 U.S. 644", null)));
        assertEquals(List.of(), provider(FixtureTransport.status(429, "{\"wait_until\":\"x\"}"), null)
                .retrieve(q("576 U.S. 644", null)));
        assertEquals(List.of(), provider(FixtureTransport.status(200, "not json"), null)
                .retrieve(q("576 U.S. 644", null)));
        assertEquals(List.of(), provider(FixtureTransport.failing(), null).retrieve(q("576 U.S. 644", null)));
    }

    @Test
    void blankQueryMakesNoRequest() {
        var t = FixtureTransport.of("courtlistener-single.json");
        assertEquals(List.of(), provider(t, null).retrieve(q("  ", null)));
        assertTrue(t.requests.isEmpty());
    }
}
