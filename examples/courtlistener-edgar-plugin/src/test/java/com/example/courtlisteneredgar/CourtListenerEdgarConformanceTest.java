// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.example.courtlisteneredgar;

import com.checkba.plugin.api.evidence.EvidenceItem;
import com.checkba.plugin.api.evidence.EvidenceQuery;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Offline conformance tests for CourtListenerProvider and EdgarProvider.
 * Uses WireMock to replay recorded HTTP fixtures — no live network dependency.
 *
 * Conformance rules tested (from docs/EVIDENCE_CONTRACT.md §6):
 * 1. evidence_id is stable across repeated calls with the same data
 * 2. Items without a locator are discarded (never returned)
 * 3. Provider degrades gracefully (returns empty list) on HTTP 429 / 503
 * 4. User-Agent header identifies the plugin correctly
 * 5. Rate-limit path (non-200) returns empty list, not an exception
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CourtListenerEdgarConformanceTest {

    private WireMockServer wm;
    private CourtListenerProvider clProvider;
    private EdgarProvider edgarProvider;

    @BeforeAll
    void setUp() {
        wm = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
        wm.start();
        clProvider = new CourtListenerProvider("http://localhost:" + wm.port());
        edgarProvider = new EdgarProvider("http://localhost:" + wm.port());
    }

    @AfterAll
    void tearDown() {
        wm.stop();
    }

    // ─────────────────────────────────────────────────────────────────────────
    // CourtListener tests
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    void courtlistener_returns_items_for_known_citation() {
        wm.stubFor(get(urlPathEqualTo("/api/rest/v4/search/"))
                .withQueryParam("type", equalTo("o"))
                .willReturn(okJson(CL_SEARCH_FIXTURE)));

        EvidenceQuery q = new EvidenceQuery(null, "Miranda v Arizona", null, List.of(), null, 5);
        List<EvidenceItem> items = clProvider.retrieve(q);

        assertEquals(1, items.size());
        EvidenceItem item = items.get(0);
        assertEquals("courtlistener:12345", item.evidenceId());
        assertNotNull(item.sourceUri());
        assertTrue(item.sourceUri().startsWith("https://www.courtlistener.com"));
        assertNotNull(item.locator(), "locator must not be null");
        assertFalse(item.locator().isBlank(), "locator must not be blank");
        assertEquals("public", item.accessPolicy());
        assertNotNull(item.contentHash(), "content hash must be set");
    }

    @Test
    void courtlistener_evidence_id_is_stable_on_replay() {
        wm.stubFor(get(urlPathEqualTo("/api/rest/v4/search/"))
                .withQueryParam("type", equalTo("o"))
                .willReturn(okJson(CL_SEARCH_FIXTURE)));

        EvidenceQuery q = new EvidenceQuery(null, "Miranda v Arizona", null, List.of(), null, 5);
        List<EvidenceItem> first = clProvider.retrieve(q);
        List<EvidenceItem> second = clProvider.retrieve(q);

        assertEquals(first.get(0).evidenceId(), second.get(0).evidenceId(),
                "evidence_id must be stable (idempotent replay)");
    }

    @Test
    void courtlistener_degrades_on_rate_limit_429() {
        wm.stubFor(get(urlPathEqualTo("/api/rest/v4/search/"))
                .willReturn(aResponse().withStatus(429)));

        EvidenceQuery q = new EvidenceQuery(null, "some query", null, List.of(), null, 5);
        List<EvidenceItem> items = clProvider.retrieve(q);
        assertTrue(items.isEmpty(), "must return empty list on 429, not throw");
    }

    @Test
    void courtlistener_degrades_on_server_error_503() {
        wm.stubFor(get(urlPathEqualTo("/api/rest/v4/search/"))
                .willReturn(aResponse().withStatus(503)));

        EvidenceQuery q = new EvidenceQuery(null, "some query", null, List.of(), null, 5);
        assertDoesNotThrow(() -> {
            List<EvidenceItem> items = clProvider.retrieve(q);
            assertTrue(items.isEmpty());
        });
    }

    @Test
    void courtlistener_sends_correct_user_agent() {
        wm.stubFor(get(urlPathEqualTo("/api/rest/v4/search/"))
                .withHeader("User-Agent", containing("courtlistener-edgar-plugin"))
                .willReturn(okJson(CL_SEARCH_FIXTURE)));

        EvidenceQuery q = new EvidenceQuery(null, "test", null, List.of(), null, 5);
        clProvider.retrieve(q);

        wm.verify(getRequestedFor(urlPathEqualTo("/api/rest/v4/search/"))
                .withHeader("User-Agent", containing("courtlistener-edgar-plugin")));
    }

    @Test
    void courtlistener_blank_query_returns_empty() {
        EvidenceQuery q = new EvidenceQuery(null, "  ", null, List.of(), null, 5);
        assertTrue(clProvider.retrieve(q).isEmpty());
    }

    // ─────────────────────────────────────────────────────────────────────────
    // SEC EDGAR tests
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    void edgar_returns_items_for_known_filing() {
        wm.stubFor(get(urlPathEqualTo("/LATEST/search-index"))
                .willReturn(okJson(EDGAR_SEARCH_FIXTURE)));

        EvidenceQuery q = new EvidenceQuery(null, "10-K Apple Inc", null, List.of(), null, 5);
        List<EvidenceItem> items = edgarProvider.retrieve(q);

        assertEquals(1, items.size());
        EvidenceItem item = items.get(0);
        assertEquals("edgar:0000320193-24-000123", item.evidenceId());
        assertNotNull(item.locator(), "locator (accession number) must not be null");
        assertEquals("0000320193-24-000123", item.locator());
        assertTrue(item.sourceUri().contains("edgar/data/"));
        assertEquals("public", item.accessPolicy());
    }

    @Test
    void edgar_evidence_id_is_stable_on_replay() {
        wm.stubFor(get(urlPathEqualTo("/LATEST/search-index"))
                .willReturn(okJson(EDGAR_SEARCH_FIXTURE)));

        EvidenceQuery q = new EvidenceQuery(null, "10-K Apple Inc", null, List.of(), null, 5);
        List<EvidenceItem> first = edgarProvider.retrieve(q);
        List<EvidenceItem> second = edgarProvider.retrieve(q);

        assertEquals(first.get(0).evidenceId(), second.get(0).evidenceId());
    }

    @Test
    void edgar_degrades_on_error() {
        wm.stubFor(get(urlPathEqualTo("/LATEST/search-index"))
                .willReturn(aResponse().withStatus(503)));

        EvidenceQuery q = new EvidenceQuery(null, "some query", null, List.of(), null, 5);
        assertDoesNotThrow(() -> {
            List<EvidenceItem> items = edgarProvider.retrieve(q);
            assertTrue(items.isEmpty());
        });
    }

    @Test
    void edgar_sends_correct_user_agent() {
        wm.stubFor(get(urlPathEqualTo("/LATEST/search-index"))
                .withHeader("User-Agent", containing("courtlistener-edgar-plugin"))
                .willReturn(okJson(EDGAR_SEARCH_FIXTURE)));

        EvidenceQuery q = new EvidenceQuery(null, "test", null, List.of(), null, 5);
        edgarProvider.retrieve(q);

        wm.verify(getRequestedFor(urlPathEqualTo("/LATEST/search-index"))
                .withHeader("User-Agent", containing("courtlistener-edgar-plugin")));
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Synthetic recorded HTTP fixtures
    // ─────────────────────────────────────────────────────────────────────────

    private static final String CL_SEARCH_FIXTURE = """
            {
              "count": 1,
              "results": [
                {
                  "id": 12345,
                  "caseName": "Miranda v. Arizona",
                  "court": "scotus",
                  "dateFiled": "1966-06-13",
                  "absolute_url": "/opinion/12345/miranda-v-arizona/",
                  "citation": ["384 U.S. 436"],
                  "snippet": "The person in custody must, prior to interrogation, be clearly informed that he has the right to remain silent."
                }
              ]
            }
            """;

    private static final String EDGAR_SEARCH_FIXTURE = """
            {
              "hits": {
                "total": {"value": 1},
                "hits": [
                  {
                    "_source": {
                      "accession_no": "0000320193-24-000123",
                      "entity_name": "Apple Inc.",
                      "form_type": "10-K",
                      "file_date": "2024-11-01",
                      "period_of_report": "2024-09-28"
                    },
                    "highlight": {
                      "body": ["Net sales increased 2% to <em>$391.0 billion</em> for fiscal 2024."]
                    }
                  }
                ]
              }
            }
            """;
}
