# courtlistener-edgar-evidence-plugin

中文：[README.md](./README.md)

Sample JAR plugin for the public `evidence.retrieve.v1` provider SPI
([docs/EVIDENCE_CONTRACT.md](../../docs/EVIDENCE_CONTRACT.md), plugin spec v2.8 §13).
It is a sample under `examples/` only: it is not in the marketplace or the official plugin set.

Two evidence sources:

| sourceId | Looks up | Query examples |
|---|---|---|
| `courtlistener-edgar-evidence-plugin.courtlistener` | US case citations via the CourtListener citation-lookup API (`POST /api/rest/v4/citation-lookup/`) | `Obergefell v. Hodges, 576 U.S. 644 (2015)` |
| `courtlistener-edgar-evidence-plugin.sec-edgar` | SEC EDGAR filings via `data.sec.gov/submissions/CIK##########.json` | `CIK 320193 10-K`, `0000320193-23-000106` |

## What each evidence item carries

| Field | CourtListener | SEC EDGAR |
|---|---|---|
| `evidence_id` (stable) | `courtlistener:cluster:<id>` | `sec-edgar:<accession number>` |
| `source_uri` (clickable) | opinion page on courtlistener.com | primary document under `www.sec.gov/Archives/edgar/data/...` |
| `locator` | normalized citation + cluster id | accession / form / primary document |
| `content_hash` | sha256 of the cluster record (name, date filed, URL, parallel citations) | sha256 of the filing record (CIK, accession, form, dates, document) |
| `effective_date` | date filed | filing date |
| `supersedes` / `superseded_at` | - | set when a later `<form>/A` covers the same period |

Drift detection: store `evidence_id` + `content_hash` with the citation in your document. Retrieve
again later: the same id with a different hash means the source record changed (for example a
corrected case name). The hash covers the source's metadata record, not the full opinion or filing
text; hash the document body yourself if you need byte-level drift.

Contract behaviour (§6): ambiguous citations (CourtListener status 300) return every candidate
cluster with its own hash; not-found, unknown-reporter and throttled citations are dropped, never
invented; `as_of` hides decisions and filings dated later; any HTTP error, timeout or bad JSON
degrades to an empty list.

## Settings (no secrets in the code)

| Setting (`manifest.settings`) | Environment fallback | Notes |
|---|---|---|
| `courtlistenerToken` (secret) | `COURTLISTENER_API_TOKEN` | Optional. Sent as `Authorization: Token ...` only when set. Get one from your CourtListener account. |
| `secUserAgent` | `SEC_EDGAR_USER_AGENT` | SEC asks automated clients to declare who they are, e.g. `Example Law LLP it@example.org`. The default is a generic placeholder (`... admin@example.com`); replace it, or SEC may throttle or block requests. |

The plugin declares the `network` permission because it calls these public APIs.

## Build, test, install

```bash
mvn -q -f ../../backend/plugin-api/pom.xml install   # once: the plugin-api SPI
mvn test                                              # 19 offline tests
mvn package
mkdir -p ../../backend/plugins/courtlistener-edgar-evidence-plugin
cp -R manifest.json l10n target/courtlistener-edgar-evidence-plugin-0.1.0.jar \
      ../../backend/plugins/courtlistener-edgar-evidence-plugin/
```

Then rescan in the Plugin Marketplace. The packaged desktop app uses `~/.aiworkdeck/plugins/`.

The tests never touch the network: `Transport` is the only network seam and the tests replay the
hand-written fixtures in `src/test/resources/fixtures/` (shaped like the public API responses;
cluster and company ids other than Obergefell are fictitious). They cover the conformance kit,
link and locator shape, optional token, ambiguous and not-found citations, hash drift, `as_of`,
amendments, User-Agent configuration and degradation on errors.
