<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# Security, Network Egress, Telemetry & Tamper-Evident Archive Audit

> **Scope note:** This is an engineering transparency document intended for security reviewers, managing partners, general counsel infosec teams, and open-source contributors auditing the AI WorkDeck codebase. For the binding user-facing privacy disclosures, see [`legal/PRIVACY.md`](../legal/PRIVACY.md).

AI WorkDeck is a **local-first legal IDE**: matter documents, Git-backed version history (`~/.aiworkdeck/repos/`), local database (`~/.aiworkdeck/local.mv.db`), and the LibreOffice WASM document editor (LOWA) run on the user's own machine. Every claim in this document maps to concrete code paths and automated CI guards you can inspect and re-verify yourself.

---

## 1. Local-First Execution & Isolation Boundaries

| Boundary | Enforcement Mechanism | Source of Truth |
|---|---|---|
| **Loopback-only local backend** | Spring Boot desktop profile binds exclusively to `127.0.0.1` (`server.address: 127.0.0.1`); `LocalModeLoopbackGuard` refuses startup if `security.local-mode=true` is combined with any non-loopback address. | `backend/src/main/resources/application-desktop.yml`, `desktop/main/services/backend-service.js` |
| **Per-launch 256-bit backend admission token** | Each desktop launch generates a fresh 256-bit `X-AWD-Local-Token` attached only to owned Electron frames and narrowly scoped plugin/PDF routes; occupied ports are never reused or hijacked. | `desktop/main/services/backend-access-token.js`, `docs/local-backend-access.md` |
| **Zero-network local document editing (LOWA)** | LibreOffice WASM (`soffice.wasm` / `soffice.data` + CJK fonts) is bundled into the desktop app and served from a local loopback HTTP server (`127.0.0.1:47613`) with COOP/COEP isolation. Documents are edited and saved directly to disk — never sent to a remote document server. | `desktop/main/zetaoffice-server.js`, `desktop/main/zetaoffice-session.js` |
| **H2 file-lock isolation** | Desktop H2 runs with `AUTO_SERVER=FALSE` (no local TCP port opened); only the owning backend holds the OS file lock. | `backend/src/main/resources/application-desktop.yml` |
| **No automatic AI upload on save/import** | `ai.auto-tagging.enabled: false` in `application-desktop.yml` ensures importing, auto-saving, or pre-redaction saving never sends document text to any LLM behind the scenes. | `backend/src/main/resources/application-desktop.yml` |
| **Zero unsolicited frontend egress (CI-gated)** | `frontend/scripts/no-framework-egress.mjs` strips framework remote URLs at build time; `frontend/scripts/check-dist-egress.mjs` fails CI if built H5 CSS/HTML/JS fetches remote assets or code on startup. | `frontend/scripts/check-dist-egress.mjs`, `.github/workflows/ci.yml` |
| **WebRTC mDNS suppression & browser-panel exception** | App, plugin, and captcha preload worlds strip `RTCPeerConnection` and apply `disable_non_proxied_udp` (with `WebRtcHideLocalIpsWithMdns` disabled) so Chromium does not open wildcard mDNS UDP `:5353` listeners on macOS/Windows. The embedded browser panel session intentionally retains WebRTC under `default_public_interface_only` so users can join online hearings and video meetings. | `desktop/main/webrtc-policy.js`, `desktop/preload/preload.js` |
| **Sandboxed Web plugins & navigation whitelist** | Main window uses `sandbox: true` and `contextIsolation: true`; `navigation-guard.js` restricts top-level navigation and `<webview>` attachment to LOWA and login captcha origins. | `desktop/main/navigation-guard.js` |

---

## 2. Complete Outbound Network Endpoint Inventory

The tables below document every outbound network destination reachable from the desktop shell (`desktop/main/`) and Java backend (`backend/src/main/`), when it triggers, what data leaves the machine, and how to disable or self-host it.

### 2.1 Automatic / Background Application Lookups (No Document Content)

Before a site (`cn` / `intl`) is selected on first launch, the app makes **zero** outbound connections (verified via forward-proxy + `lsof` + JFR audit in [`docs/dev-notes/clean-build-network.md`](dev-notes/clean-build-network.md)). Once a site is chosen, the following non-content lookups can occur:

| Endpoint / Host | Caller | When It Triggers | Data Sent | How to Disable / Self-Host |
|---|---|---|---|---|
| `GET /api/registry/packs/revoked` (`www.aiworkdeck.com` or `www.workdeck.ai`) | `PluginRevocationService.sync()` | Backend startup + daily | Anonymous GET (no document/matter data) | Override `ai.plugins.packs.revoked-url` or block at firewall; startup fails open safely |
| `GET /api/registry/plugins` & `GET /api/registry/skills` | `PluginMarketService` / `SkillMarketService` | When UI loads marketplace catalog | Anonymous GET when signed out; carries account key when signed in so private/firm listings are shown | Override `ai.plugins.market.registry-url` / `ai.skills.market.registry-url` to a self-hosted registry |
| `GET /update/desktop/manifest.json` (`www.aiworkdeck.com` & `github.com/AI-WorkDeck/aiworkdeck/releases/latest/download/manifest.json`) | `desktop/main/services/update-service.js` | 10s after launch (if site chosen) + every 6h | Anonymous GET; downloads verified by embedded Ed25519 public key + SHA-256 | Set `AWD_DISABLE_UPDATES=1` (or `AWD_HOME` / `--user-data-dir`), or override `CHECKBA_UPDATE_MANIFEST_URL` + `CHECKBA_UPDATE_PUBKEY_FILE`; Clean builds (`awdBuildProfile: clean`) disable updates unless a custom feed is baked in |
| `POST /api/telemetry/rollup` (`www.aiworkdeck.com` or `www.workdeck.ai`) | `TelemetryUploadService` | Startup + every 24h **only if Tier-1 rollup sharing is enabled** | Anonymous daily count rollups (backfilling up to 30 days of pending rollups per sync; enforced by `TelemetryAttrWhitelist`, see §3) | Toggle off in **Settings → Privacy / Telemetry**; **off by default** in Clean Enterprise Builds (`AWD_BUILD_PROFILE=clean`) |
| `POST /api/telemetry/events` (`www.aiworkdeck.com` or `www.workdeck.ai`) | `TelemetryUploadService` | Startup + every 24h **only if opt-in Tier-2 event sharing (`eventsEnabled`) is explicitly turned on** | Allowlisted structured event rows (timestamps, derived `convKey`, and allowlisted attributes, up to 5,000 rows per batch; zero document content) | Off unless explicitly opted in; toggle off in **Settings → Privacy / Telemetry** (`eventsEnabled=false`) |

> **Clean Build Spellcheck Guard:** On Windows/Linux, Chromium can otherwise download Hunspell `.bdic` dictionaries from `redirector.gvt1.com` for non-OS languages. Clean builds (`desktop/main/services/build-profile.js`, `guardSpellcheckDictionaryDownloads`) redirect every session's dictionary URL to dead loopback `http://127.0.0.1:9/` while keeping native OS spellchecking intact.

### 2.2 User-Triggered AI Model & Local Engine Paths

| Mode / Channel | Outbound Endpoint | Data Sent | Local-Only Guarantee / Notes |
|---|---|---|---|
| **Local Ollama** | `http://127.0.0.1:11434/v1` (loopback only) | None leaves the machine | 100% local inference; zero cloud roundtrips |
| **BYOK (Bring Your Own Key)** | User-configured provider base URL (e.g., `https://openrouter.ai/api/v1`, Azure OpenAI, self-hosted vLLM/LiteLLM) | Conversation prompt + selected document context directly to your configured provider | Direct machine-to-provider connection; never routed through AI WorkDeck billing relays |
| **Platform Cloud AI (Optional)** | CN: AI WorkDeck CN gateway → Alibaba Bailian Beijing; Intl: OpenRouter via scoped key issued by `www.workdeck.ai` | Prompt, selected document excerpts, and necessary conversation history | Opt-in; switchable per session or globally to Ollama / BYOK |
| **Optional Local Model Downloads** | `https://www.modelscope.cn` (fallback `https://hf-mirror.com` / HuggingFace CDN) | Model name & filename only (GET) | Triggered only when you click **Download** for optional OCR/TTS/ASR models (`desktop/main/services/model-fetch.py`, `model-manager.js`) |
| **LOWA Asset Fallback** | `https://cdn.zetaoffice.net/zetaoffice_latest/` | Missing asset path only (GET) | Releases bundle all LOWA WASM/font assets locally; Clean builds (`build-profile.isClean()`) block the CDN fallback completely (HTTP 404). In standard builds, `desktop/main/zetaoffice-server.js` falls back to CDN only if a requested asset is absent from the local bundle (not gated by `app.isPackaged`). |

### 2.3 Opt-In Collaboration, Platform Services, Plugins & Diagnostics

None of the endpoints below are contacted unless the user explicitly enables or triggers the corresponding feature:

| Feature | Outbound Endpoint | Trigger & Disable Control |
|---|---|---|
| **Team Case Library (Git sync)** | `https://case.aiworkdeck.com` or self-hosted `CLOUD_COLLAB_BASE_URL` | Triggered only when you explicitly share/sync a matter. Local Git version history never leaves the machine by default. |
| **Team Vault Sync** | Account site `/api/account/vault/*` | Only syncs shared Team Vaults; personal vaults stay 100% local. Pause sync at any time. |
| **Built-in Legal Data Services (Optional / Platform-proxied or BYOK)** | Qichacha (`api.qichacha.com`, `agent.qcc.com`), PKULaw (`apim-gateway.pkulaw.com`), Bocha Search, Tushare, Aliyun OCR / Tingwu | Triggered only on explicit tool/search invocation. Switch each service to **BYOK**, **Local**, or **Disabled** in Settings. |
| **Custom MCP Connections & Third-Party Plugins** | User-configured HTTPS / stdio MCP servers or plugin-declared endpoints | Triggered only after you add/enable the MCP server or plugin. If a system proxy returns synthetic `198.18.0.0/15` DNS IPs, `PluginPublicDns.java` resolves the hostname via DoH (`https://dns.alidns.com/resolve`, hostname only, no credentials/payloads) to enforce SSRF public-IP validation. |
| **Git Repository Reference (Optional)** | `https://api.github.com` / `https://gitee.com/api/v5` | Read-only; only when you link a repository token (`AWD_GIT_GITHUB_API` / `AWD_GIT_GITEE_API`). |
| **Feedback Reporting ("Report an Issue")** | `https://addin.aiworkdeck.com/api/feedback/ingest` or `https://addin.workdeck.ai/api/feedback/ingest` | Only when you explicitly submit feedback. Disable completely for self-hosted/air-gapped deployments via `FEEDBACK_UPLOAD_ENABLED=false`. |
| **Sign-In Captcha** | CN: `o.alicdn.com`; Intl: `challenges.cloudflare.com` | Loaded strictly inside the sign-in window when signing in to an AI WorkDeck account; never loaded at rest. |

---

## 3. Zero Document-Content Telemetry Architecture

Telemetry in AI WorkDeck is structurally incapable of capturing document text, file paths, project names, prompts, AI outputs, or credentials — enforced in code, not just policy:

1. **Strict structural allowlist (`TelemetryAttrWhitelist.java`)**:
   - Located at [`backend/src/main/java/com/checkba/service/telemetry/TelemetryAttrWhitelist.java`](../backend/src/main/java/com/checkba/service/telemetry/TelemetryAttrWhitelist.java).
   - Every event name must be in `ALLOWED` (14 fixed event names such as `app.start`, `ai.turn`, `editor.action`, `version.op`). Unknown event names are dropped wholesale.
   - Every attribute key must be explicitly allowlisted for that event name; values are enforced by type (`Boolean`, `Number`, or `String`) and strings are capped at `MAX_STRING_LEN = 64` characters (a field-name, type, and length allowlist — not an enum-value validator).
   - There are **no** allowlisted fields for document content, filenames, paths, matter names, client names, prompts, replies, or tokens.
2. **Bounded non-blocking writer (`TelemetryService.java`)**:
   - Writes into the local H2 table via a dedicated single-thread daemon executor with a bounded queue (`QUEUE_CAPACITY = 2000`); overflow events are dropped cleanly without blocking the UI or throwing exceptions.
3. **Two-tier upload & Clean Build default off (`TelemetryUploadService.java`)**:
   - **Tier 1 (`POST /api/telemetry/rollup`)**: Sends anonymous daily count rollups (random install UUID, app version, OS platform, feature usage counts), backfilling up to 30 days of pending daily rollups when syncing after offline periods. Can be turned off with one toggle; **off by default** in Clean builds (`AWD_BUILD_PROFILE=clean`).
   - **Tier 2 (`POST /api/telemetry/events`, opt-in)**: Disabled unless `eventsEnabled` is explicitly turned on. When enabled, uploads batches (up to 5,000 events) of allowlisted event rows containing event timestamps, a derived `convKey`, and allowlisted attributes — still subject to `TelemetryAttrWhitelist` with zero document text or filenames.

---

## 4. Reproducible Self-Audit Commands

Any security reviewer can independently verify AI WorkDeck's network behavior from source:

```bash
# 1. Verify built frontend contains zero remote CSS/HTML/JS fetches (CI gate D7/D24)
cd frontend && npm run build:h5 && cd ..
node frontend/scripts/check-dist-egress.mjs frontend/dist/build/h5

# 2. Verify WebRTC non-loopback listener suppression in real Electron
npm --prefix desktop run test:webrtc-no-listen

# 3. Verify telemetry allowlist enforcement via unit tests
mvn -f backend/pom.xml -Dtest=TelemetryServiceTest test

# 4. Run full zero-network startup proxy + lsof + JFR audit (see docs/dev-notes/clean-build-network.md)
# Start with isolated AWD_HOME + AWD_DISABLE_UPDATES=1 + AWD_BUILD_PROFILE=clean behind a logging HTTP proxy
```

For minimal self-hosting (PostgreSQL + Java backend on `127.0.0.1:9696` + H5 + nginx) and air-gapped Ollama setups, see [`docs/self-hosting.md`](self-hosting.md).

---

## 5. Tamper-Evident Matter Archive Specification (`awd-matter-manifest-v1`)

To support managing partner audits, client handover, and litigation/arbitration evidence workflows 100% locally with zero cloud dependency, AI WorkDeck provides **Export tamper-evident archive…** and **Verify archive…** directly from the matter menu and Version History panel.

### 5.1 Archive Layout

Each exported `.zip` archive contains exactly three areas:

```text
<matter-name>-archive-<YYYYMMDD-HHMMSS>.zip
├── files/             # Active matter documents (UTF-8 relative paths; no secrets or internal metadata)
├── manifest.json      # Canonical SHA-256 digests, full version & deletion trail, redacted activity log (without time records of opened files and web pages), optional Ed25519 signature
└── VERIFY.txt         # Plain-language bilingual (EN + ZH) independent verification guide
```

### 5.2 Security & Secret-Exclusion Rules

Implemented in [`SecretPathFilter.java`](../backend/src/main/java/com/checkba/version/archive/SecretPathFilter.java) and [`MatterArchiveExportService.java`](../backend/src/main/java/com/checkba/version/archive/MatterArchiveExportService.java):

- **Strict path safety:** Rejects `..` traversal, absolute paths, Windows drive prefixes, control characters, NUL bytes, and symlinks resolving outside the matter root.
- **Automatic secret & internal exclusions:** `.git/`, `.awd/`, `.awd-backend/`, `.mobile-moves/`, `.env` / `.env.*` (except `.env.example`/`.sample`/`.template`), private key/keystore extensions (`.pem`, `.key`, `.p12`, `.pfx`, `.jks`, `.keystore`, `.kdbx`, `.p8`), SSH keys (`id_rsa`, `id_ed25519`, etc.), `credentials.json`, `secrets.json`, Office lock files (`~$*`), and AI WorkDeck's server-registered de-identification mapping/recovery files (`ProjectFile.sensitiveMapping` / `sensitiveRecoveryFileId`) are never packed into `files/`.
- **Private key non-exposure & project scoping:** Generated Ed25519 signing keys are scoped per project under `{globalRoot}/keys/projects/project-{projectId}/matter-archive-ed25519.pkcs8.pem` (written atomically with POSIX `0600` permissions; key creation/rotation requires project `OWNER`/`ADMIN` permission). Administrators may optionally configure a read-only installation override via `AWD_ARCHIVE_SIGNING_KEY_PATH` (which cannot be overwritten from project endpoints). Private keys are **never** returned by APIs, printed in logs, or bundled in archives — archives carry only the SPKI public key and its SHA-256 fingerprint (`keyId` = first 16 lowercase hex chars).
- **Redacted audit trail:** Activity log entries omit IP addresses (`sourceAddress`), ports, and user-agent strings, and scrub accidental credential patterns (`sk-*`, `awdk_*`, `Bearer *`, PKCS#8/algorithm-prefixed/encrypted private key PEM blocks before truncation, JSON secret fields) with UTF-16 surrogate-safe truncation. AI conversation entries record metadata only (`conversationId`, timestamps, message count, redacted title, channel) — never raw prompts or model responses.
- **Activity scope:** Time records of opened files and web pages (`OPEN_FILE`, `OPEN_URL`, `CLOSE_FILE`, `CLOSE_URL`, `PAGE_VIEW`, `WORK`) are not exported; they are filtered out in the database query. Every other activity type is kept, and so are rows without a type. The export takes only activity records within the system retention period (180 days, counted back from the time of export), using the same query, so records that the daily cleanup has not deleted yet are left out too. AI conversation summaries (conversation ID, title, start and end time, message count, channel) are not subject to this time limit. The manifest lists the excluded types in `activityTrail.excludedEventTypes` with a bilingual `eventsScopeNote`, `VERIFY.txt` repeats the note, and `eventsComplete` is always `false`. Archives exported by earlier versions may contain these records and still verify.
- **Aligned safety limits & non-silent completeness:** Export and both verifiers (Java & Node.js) enforce the exact same resource budgets: at most `10,000` ZIP entries (including directories), `2 GiB` aggregate uncompressed bytes, `32 MiB` manifest size cap (enforced before parsing), immediate duplicate-entry rejection (files and directories), rejection of non-empty directory payloads through the bounded byte-budget reader, and declared-vs-actual decompressed size verification. Version history, in-scope activity events, and AI conversation records are exported up to safety caps (10,000 commits, 50,000 events, 10,000 conversations). The manifest records completeness, truncation, `exported*Count`, and `total*Count` for each, so a capped subset is never presented as complete. For activity events, `eventsTruncated` only means the 50,000-event cap was reached, and `totalEventCount` / `summary.totalActivityEventCount` only count events in scope: records within the retention period at the time of export, without the excluded types above.

### 5.3 Preservation of Deletions

To prevent silent omission of removed drafts or evidence:

- **Soft-deleted files (`status: "soft_deleted"`):** Files in the Recycle Bin are preserved in `manifest.json` with their `deletedAt` timestamp (converted from database local timestamps using the persistence timezone to UTC ISO-8601), `digestProvenance`, and SHA-256 digest (from retained trash bytes or an unambiguous Git deletion boundary strictly within that row's lifetime window), without placing them in `files/`. If a path was reused across generations without an unambiguous Git `DELETE` commit boundary attributable to that specific row, the deleted record sets `sha256: null` and `digestProvenance: "ambiguous_repeated_path"` rather than misattributing a replacement or later row's digest.
- **History-deleted files (`status: "deleted_in_history"`):** Files that existed in earlier Git commits and were later removed are preserved in `manifest.json` with their `deletedAt` commit timestamp and full `versions[]` history (including the SHA-256 of every historical blob).

### 5.4 Canonical JSON & Manifest Digest (`awd-canonical-json-v1`)

Implemented identically in [`CanonicalJson.java`](../backend/src/main/java/com/checkba/version/archive/CanonicalJson.java) and [`scripts/verify-matter-export.mjs`](../scripts/verify-matter-export.mjs):

1. Remove the top-level `"digest"` and `"signature"` keys from the parsed `manifest.json` object.
2. Enforce the shared cross-language value domain:
   - Numbers must be exact integers within IEEE-754 safe integer bounds (`[-9007199254740991, +9007199254740991]`); floating-point / fractional numbers and unsafe integers are rejected identically by both Java and Node.js.
   - Lone UTF-16 surrogates in strings are normalized to Unicode replacement character `U+FFFD` (`ef bf bd` in UTF-8); valid surrogate pairs remain intact.
3. Serialize the remaining object deterministically:
   - Object keys sorted lexicographically by UTF-16 code unit order (`String.compareTo` / JS `Object.keys(obj).sort()`).
   - Compact encoding with zero extraneous whitespace.
   - Standard JSON string escapes (`\"`, `\\`, `\b`, `\f`, `\n`, `\r`, `\t`, and lowercase `\u00xx` for control chars `< 0x20`).
4. Compute `SHA-256` over the UTF-8 bytes of the canonical string → lowercase 64-character hex string stored in `digest.value`.

### 5.5 Optional Ed25519 Signature & Domain Separator

When signed with a local Ed25519 private key (`ArchiveSigningKeyService.java`):

- **Signing input:** Exact concatenation of UTF-8 bytes of the domain separator **`awd-matter-manifest-v1\0`** (22 ASCII bytes followed by one `0x00` NUL byte) and the 64 ASCII UTF-8 bytes of lowercase hex `digest.value`.
- **Signature block:** Stored in `manifest.signature` with `algorithm: "Ed25519"`, `domainSeparator: "awd-matter-manifest-v1\\0"`, `keyId`, `publicKeySha256`, `publicKeyPem` (X.509 SPKI PEM), and Base64-encoded 64-byte signature `value`.
- **Unsigned archives:** When no Ed25519 signing key is configured (or signing is toggled off), `manifest.signature` is `null`; every file hash and the canonical manifest digest remain fully verifiable (`status: "unsigned-hashes-ok"`).

### 5.6 Independent Verification

#### Option 1: Standalone Zero-Dependency CLI (Node.js ≥ 18)

```bash
# Verify file hashes, manifest digest, and embedded Ed25519 signature (if present)
node scripts/verify-matter-export.mjs path/to/matter-archive.zip

# Pin a specific firm/counsel Ed25519 public key (fails if unsigned or signed by any other key)
node scripts/verify-matter-export.mjs path/to/matter-archive.zip --pubkey path/to/firm-public-key.pem

# Machine-readable JSON report
node scripts/verify-matter-export.mjs path/to/matter-archive.zip --json
```

Exit codes: `0` for `verified` or `unsigned-hashes-ok`; `1` for `tampered` or `unverifiable-legacy`; `2` for usage/IO errors.

#### Option 2: Built-In Verifier (In-App)

Open the matter switcher menu → **Verify archive…**, select the `.zip` file, and optionally paste a pinned Ed25519 public key PEM. In the desktop app, `POST /api/archive/verify` runs locally against the loopback backend (`127.0.0.1`); in a remote or self-hosted web deployment, the browser uploads the ZIP to that deployment's configured API backend (for zero-upload offline verification in any environment, use Option 1 above). The verifier checks Zip Slip safety, duplicate ZIP entries, resource budgets and declared-vs-actual entry sizes, manifest canonical SHA-256, every file's SHA-256 and byte length, missing/unexpected files, and Ed25519 signature validity (clearly distinguishing pinned-key verification from embedded-key-only verification).

#### Option 3: Standard OS Tools

```bash
unzip -q matter-archive.zip -d verified-archive
shasum -a 256 verified-archive/files/<relative-path>   # macOS / Linux
# Compare against the matching entry's "sha256" field in verified-archive/manifest.json
```
