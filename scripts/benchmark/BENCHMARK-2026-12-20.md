<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
# Tabular review: real 500-file benchmark, 2026-12-20

**Measured result: 487/490 readable files produced answers (99.39%); all 10 unreadable traps were isolated.** Three readable files ended with retryable provider handshake errors. All 1,000 cells reached a terminal state, comprising 974 answer cells and 26 explicitly unread cells. This is a partial run, not a 100% extraction-success claim. Final per-run billed cost remains unsettled.

## Method and provenance

The run used the real packaged desktop backend, a fresh isolated H2 database and home directory, the authorized `qa-intl-1` international account, and real platform model `deepseek/deepseek-v4-flash`. No mock extraction or AI responses were used. Two columns asked for change-of-control consent and governing law; both columns fit in one provider request per readable file. OCR was not enabled. No owner account, client material, or visible GUI was used.

The deterministic fictional room contains 172 DOCX, 166 text/raster/empty PDF and 162 XLSX files. The 490 readable documents include Chinese and English short commercial agreements and five 58,140-character framework contracts with the decisive terms at the end. The ten traps comprise three raster PDFs, three empty PDFs, two truncated ZIP/DOCX files and two empty XLSX files. The backend classified the six PDFs as `no_text_layer` and the four DOCX/XLSX traps as `corrupt`; none consumed AI calls. All five long contracts were fully read and answered. These are generated fixtures, not a claim about arbitrary real client data rooms.

- Reproduction: `scripts/benchmark/tabular-fixtures.py` and `scripts/benchmark/tabular-live.mjs`; the latter requires explicit real-call authorization and a fresh private output directory.
- Fixture manifest SHA-256: `400d032fefdf99eb1cd7fdaaeb600e67a40a2fb5f2d691f19728d0777d7bf0af`.
- Executed JAR SHA-256: `b6e0b423ddec0df399bb72f3d675b35a9715763b5264bde35cb902fb70039d32`.
- Run ID: `01MA9BEAEAZZ7HC6MXHR5H54SH`; server run creation `2026-12-20T09:10:07.050881Z`.
- The JAR contains the notification, audit and measurement implementation. The catalogue cooldown fix described below was made after this measurement; its performance has not been measured in another paid 500-file run.

## Observations

| Metric | Observed value |
| --- | ---: |
| Terminal files / cells | 500 / 1,000 |
| Readable files / fully answered readable files | 490 / 487 |
| Expected unreadable traps isolated | 10 / 10 |
| Additional provider-failed files | 3 |
| Answer cells (`clause` / `silent`) | 841 / 133 |
| Explicit unread cells | 26 |
| Successful provider responses | 487 |
| Model retries | 6; two retries for each of three failed files |
| Observed HTTP 429 / rate-limit errors | 0 |
| Catalogue-network retries (separate from model retries) | 6 |
| Time to first answered cell | 36.499 seconds |
| Client-observed total wall time | 453.273 seconds |
| Successful-file service latency median / p95 | 2.016 / 5.044 seconds |
| Peak backend process RSS | 2,319 MiB (2.26 GiB) |
| Input / output tokens | 987,087 / 113,233 |
| Persisted AI audit events | 974 |
| Persisted run-completion notification | 1 unread `TABLE_RUN_COMPLETED` |

Latency is measured by polling actual run/file states, not by provider-side request tracing. Successful-file service latency spans the first observed `running` state to its first terminal observation and excludes queue wait. Poll intervals had median 1.011 seconds and maximum 1.080 seconds, so these are sampled latency estimates with about one polling interval of boundary uncertainty. Wall time starts before the extraction-start HTTP request and includes reading, confirmation and status-response overhead. It excludes backend boot/login and the later billing snapshot. Memory is sampled process RSS, not live Java heap; `-Xmx3g` was used. Other authorized builds were running on this shared Mac, so this is not an otherwise-idle-machine benchmark.

The three failed readable files were file IDs 353, 354 and 355. Their cells record `failure.class=model_error`, `retryable=true`; the backend log reports “Remote host terminated the handshake” after bounded retries. The successful-response count plus those three initial failures and six retries implies 496 model attempts. No malformed-JSON reprompt was logged. The other files continued and no failed cell was converted into a fabricated answer. Document-level `done` means terminal processing; use cell basis/failure fields and the run's `filesFailed=13` to distinguish the three model failures.

## Cost: exact observations, limited attribution

| Source | Before | After | Observed difference |
| --- | ---: | ---: | ---: |
| Fresh account cash balance, cents | 5,438 | 5,436 | 2 cents ($0.02 in the international USD account) |
| Platform AI Credits, cents | 5,436 | 5,436 | 0 cents |
| Platform cumulative `usageUsd` | $14.00 | $14.12 | $0.12 at the API's reported precision |
| Platform `limitUsd` | $59.31 | $59.42 | +$0.11 |
| Platform `remainingUsd` | $45.31 | $45.30 | -$0.01 |
| Pre-run estimate | — | 18.27 cents | Estimate only |
| Extraction run `settledCents` | — | null | Still unsettled |

These are real account/API observations, not a substituted price calculation. Cash and Credits snapshots were already two cents apart before the run; platform allocation changed during the measurement, and settlement is asynchronous. Consequently **$0.02 is the observed wallet delta and $0.12 is the observed cumulative usage delta, neither is certified as this run's final exclusive bill**. A later reconciliation is required for exact attributed run cost; it is not claimed complete. The observed and estimated amounts are within the approximately $0.80 authorization. The preceding live fixture-validation pass estimated 18.40 cents; combined estimates were 36.67 cents, not a combined settled invoice.

## Bottleneck and correction

During a directory outage, `PlatformModelCatalog.current()` returned an expired cached catalogue without moving its expiry. The following files immediately attempted the same network refresh again. The measured run logged six catalogue refresh retries in addition to the six model retries, adding repeated network waits to batch execution.

The accompanying fix keeps the same credential-scoped stale catalogue for a 30-second failure cooldown, then permits refresh. It applies to network failures and malformed responses and discards the previous credential's fallback on credential rotation. Regression tests cover 500 subsequent lookups without repeat network traffic, refresh recovery after cooldown, malformed responses and credential scope. This does not weaken TLS, remove model-call retries, or claim to repair the provider handshake incident. Post-fix 500-file wall-clock improvement remains unmeasured.

## Earlier attempts and reproducibility limits

An initial site-configuration attempt failed before extraction with zero model calls. A real fixture-validation pass then completed 494 readable files and six traps: two supposed corrupt DOCX files contained parseable plain text and two empty spreadsheets still yielded a sheet name. That pass used 494 responses, 999,516 input tokens and 115,161 output tokens, observed 318.324 seconds of client wall time, and saw cash balance 5,438 → 5,438 while run settlement remained pending. Its results are preserved as a separate baseline; the four traps were corrected before the formal 500-file run above. Neither pass is mocked or silently discarded.

Raw evidence is retained privately under the task's readiness directory: `final-run/metrics.json`, `results.json`, `summary.json`, `fixtures-manifest.json`, `internal/live-backend.log` and `internal/db-metrics.txt`. The root `metrics.json` retains the earlier live pass. Runtime databases and account state are not committed or attached to the public PR; both benchmark backends were disconnected and stopped. Independent review, CI/CodeQL and final cost reconciliation are release follow-ups, not completed benchmark claims.
