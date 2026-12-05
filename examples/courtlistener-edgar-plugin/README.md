<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# CourtListener / SEC EDGAR Evidence Provider Plugin

An open-source AI WorkDeck plugin that resolves public US case citations and SEC filing references into clickable, verifiable source anchors.

## 功能概述 (Features)

| Source | API | Coverage |
|---|---|---|
| **CourtListener** | REST API v4 (`/api/rest/v4/search/`) | US federal and state court opinions (1.8M+ documents) |
| **SEC EDGAR** | Full-text search (`efts.sec.gov/LATEST/search-index`) | All public SEC filings: 10-K, 10-Q, 8-K, DEF 14A, etc. |

Both sources are **fully public** — no API key required. The plugin follows each API's rate-limit policy with explicit `User-Agent` identification.

## 安装 (Installation)

Build and install into an AI WorkDeck instance that supports plugin-api 1.4.0+:

```bash
# Build requires the host's plugin-api in the local Maven repo:
mvn -q -f ../../backend/plugin-api/pom.xml install

# Build the shaded plugin JAR:
mvn package -q

# Copy the JAR to your AI WorkDeck plugins directory:
cp target/courtlistener-edgar-plugin-1.0.0.jar ~/.aiworkdeck/plugins/
```

Then restart AI WorkDeck. The two evidence sources appear in **Settings → Evidence Sources**.

## 使用 (Usage)

Once installed, any AI WorkDeck skill that uses `retrieve_evidence` can search:

- **Case law**: query `"Miranda v. Arizona"`, `"Roe v Wade"`, citation `"384 U.S. 436"`, or any free-text search.
- **SEC filings**: query `"Apple Inc 10-K 2024"`, `"Tesla proxy statement"`, or any EDGAR full-text search term.

Each result is returned as an `EvidenceItem` with:
- `evidence_id`: stable `courtlistener:<id>` or `edgar:<accession_no>`
- `source_uri`: canonical URL to the CourtListener opinion page or EDGAR filing index
- `locator`: citation string (CourtListener) or SEC accession number (EDGAR)
- `excerpt`: ≤500 character excerpt from the case name + snippet or filing entity + highlight

## 速率限制 (Rate Limits)

| API | Anonymous limit | With token |
|---|---|---|
| CourtListener | 5,000 req/day, 100/h burst | Higher; set `CL_API_TOKEN` env var |
| SEC EDGAR | ≤10 req/s per IP | N/A (fully public) |

The plugin uses a single `HttpClient` with a 10 s timeout and returns an empty list (never throws) when the API is unavailable or rate-limited.

## 测试 (Tests)

```bash
mvn test
```

All tests use **WireMock** to replay recorded synthetic HTTP fixtures — no live network dependency in CI. The test suite covers:

- Item retrieval with realistic API responses
- Stable `evidence_id` across repeated calls (idempotent replay)
- Graceful degradation on HTTP 429, 503
- Correct `User-Agent` header on every request
- Empty-query short-circuit

## 契约符合性 (Contract Conformance)

This plugin implements `evidence.retrieve.v1` as specified in `docs/EVIDENCE_CONTRACT.md`:

- `evidence_id` and `content_hash` are deterministic (content-derived, no timestamps or random values)
- Items without a `locator` are discarded before returning
- Provider degrades to empty list on network errors, never to an exception
- `sourceId()` matches the `manifest.json` `contributes.evidenceSources[*].sourceId` exactly

## SPDX

All source files carry the SPDX header:
```
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
```
