<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# CourtListener / SEC EDGAR Evidence Provider

An `evidence.retrieve.v1` provider plugin (plugin spec v2.8) that resolves public
US legal sources into clickable, verifiable evidence anchors inside AI WorkDeck:

| Source | sourceId | What it resolves | Key required |
|---|---|---|---|
| CourtListener (Free Law Project) | `courtlistener-edgar-evidence.courtlistener` | US case citations and case-law searches | Free API token (see below) |
| SEC EDGAR full-text search | `courtlistener-edgar-evidence.sec-edgar` | Public company filings (10-K, 8-K, exhibits, …) | None |

## How it behaves

- **Citations go through citation lookup.** If the query itself looks like a US
  citation (e.g. `410 U.S. 113`), the provider calls CourtListener's
  citation-lookup API; anything else goes to the opinion search API. A citation
  that is not found returns nothing — the provider never invents a case.
- **Every item is anchored.** `locator` is the citation itself (or the EDGAR
  accession number + file name), and `source_uri` opens the original document,
  so the References / Sources pane can jump straight to the source.
- **Drift detection.** `evidence_id` and `content_hash` are computed from the
  source content only (never from retrieval time), so replaying a query is
  byte-stable; if the source content later changes, the hash changes with it
  and the host can flag anchor drift for the same `evidence_id`.
- **Contract discipline.** Results without a precise locator are dropped, not
  decorated; `as_of` filters out anything effective after the given date;
  source outages degrade to an empty list instead of throwing.
- **Rate-limit hygiene.** Requests carry an explicit `User-Agent`; a built-in
  limiter spaces calls (CourtListener's default quota is 5/min, EDGAR's fair
  access cap is 10/s).

## Configuration

No keys are hardcoded anywhere. Two environment variables, both optional to set
but one required for CourtListener to return data:

| Variable | Purpose |
|---|---|
| `COURTLISTENER_API_TOKEN` | Your own free CourtListener token (profile page on courtlistener.com). Sent as `Authorization: Token …`. Without it the CourtListener source degrades to empty results; EDGAR keeps working. |
| `AWD_EVIDENCE_USER_AGENT` | User-Agent sent to SEC EDGAR. SEC asks for the form `Company Name AdminContact@example.com`; a descriptive default is used when unset. |

## Build & test

```bash
mvn -q -f ../../backend/plugin-api/pom.xml install   # once: the SPI is not on Maven Central
mvn test                                             # offline unit tests + conformance kit
mvn -q package
mkdir -p ../../backend/plugins/courtlistener-edgar-evidence
cp manifest.json target/courtlistener-edgar-evidence-1.0.0.jar ../../backend/plugins/courtlistener-edgar-evidence/
```

All unit tests run offline against recorded/synthetic HTTP fixtures in
`src/test/resources/fixtures/` — no live network in CI. Both providers pass
`EvidenceProviderConformanceKit` (see `ConformanceTest`).
