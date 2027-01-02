<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# Upstream Provenance

This root `UPSTREAM.md` tracks the upstream projects, branches, commits, licenses, and local adaptation paths integrated into AI WorkDeck, complementing subsystem-specific provenance docs ([`frontend/src/zetaoffice/public/UPSTREAM.md`](frontend/src/zetaoffice/public/UPSTREAM.md) and [`litviz/UPSTREAM.md`](litviz/UPSTREAM.md)) as well as [`REUSE.toml`](REUSE.toml) and [`legal/THIRD-PARTY-COMPONENTS.md`](legal/THIRD-PARTY-COMPONENTS.md).

Build tooling note (dev-board#2924): `frontend/scripts/check-vue-shared.cjs` uses
Acorn 8.15.0 (`https://github.com/acornjs/acorn`, MIT), now an explicit frontend
devDependency (previously transitive), to inspect packaged JavaScript without
executing it. Runtime Vue shared is pinned to 3.5.44 (`https://github.com/vuejs/core`,
MIT); Vue 3.4.21 compilers retain private shared 3.4.21 for `makeMap(str, true)`
compatibility. `frontend/scripts/patch-uni-compiler-shared.mjs` adapts the CJS
shared alias in `@dcloudio/uni-cli-shared` 3.0.0-4080420251103001
(`https://github.com/dcloudio/uni-app`, Apache-2.0) by compiler caller/version,
including its vendored Vue compilers. ESM runtime resolution remains 3.5.44.
The existing uni-h5 slot compatibility patch remains in place. Upstream version
and license comments are retained in the rebuilt business-plugin bundles.

## 1. LibreOffice WASM (LOWA) & ZetaJS

| Field | Value |
|---|---|
| Upstream Project | LibreOffice (`core`) / Allotropia ZetaOffice |
| Upstream Repository | `https://github.com/LibreOffice/core` (`distro/allotropia/zeta-24-2`, rev `dced3bc711d18407a2cc2400eb46e8261b663d95`) |
| Companion Toolchains | `https://github.com/allotropia/emscripten` (`fixed-3.1.65`), `https://github.com/allotropia/qt5` (`5.15.2+wasm`), `https://github.com/allotropia/zetajs` |
| Upstream License | `MPL-2.0` (LibreOffice core / LOWA binary assets), `MIT` (`zeta.js` wrapper) |
| Local Paths | `desktop/lowa-build/`, `frontend/src/zetaoffice/public/` |
| Subsystem Provenance | [`frontend/src/zetaoffice/public/UPSTREAM.md`](frontend/src/zetaoffice/public/UPSTREAM.md) |

The Calc header adaptation in `desktop/lowa-build/patches/apply-source-patches.py` targets
`sc/source/ui/view/hdrcont.cxx` at the LibreOffice commit above; its original
MPL-2.0 notice remains unchanged. The Qt WASM input-clock adaptation in
`desktop/lowa-build/patches/apply-qt-patches.py` targets allotropia
`qt5@3d440b7787f9b5ba15e5f8bcd7aef39b388f94fa`, whose `qtbase` submodule is
`a320678c85ec8029d5394bcd673d4c208af1de3a`. The target
`src/plugins/platforms/wasm/qwasmeventtranslator.cpp` retains its Copyright
(C) 2018 The Qt Company Ltd. notice and GPL version 3 or later license header.
The adaptation uses the existing Qt elapsed-time mouse/wheel overloads; it
does not copy another editor's implementation. Build source revisions are
pinned in `desktop/lowa-build/mega-build.sh`.

The tooltip input adaptation (#1515) in the same patchers targets
`vcl/qt5/QtFrame.cxx` (LibreOffice revision above, original MPL-2.0 header retained)
and `src/plugins/platforms/wasm/qwasmcompositor.cpp` (qtbase revision above,
original Qt Company 2018 GPL-3.0-or-later header retained). On WASM, real VCL
tooltip frames receive `WindowTransparentForInput`, and compositor hit testing
honors that flag. Interactive combo popups also use the `ToolTip` window type;
their branch remains unchanged. Painting, stacking and mouse clocks are unchanged.

The Emscripten proxying deadlock fix (r10) in
`desktop/lowa-build/patches/apply-emscripten-patches.py` backports the upstream
versions of `get_or_add_tasks_for_thread` and `do_proxy` from
emscripten-core/emscripten#28186 ("[Proxying] Do not allocate while holding mutex",
commit `a0d06c7ba525cc53b8c3e499bd3b939d025ec534`, MIT / University of Illinois NCSA,
Copyright 2021 The Emscripten Authors) into the allotropia fork `fixed-3.1.65`
(`949ee1d40467b80e90a9fdc67155d443426fef2d`), whose `proxying.c` predates it. The
fork's upstream license header is unchanged; only those two function bodies change.

### Local Modifications (`desktop/lowa-build/`)

- **`patches/apply-source-patches.py` & `patches/source-patches.diff`**:
  - Unconditional export of `FS`, `callMain`, and `specialHTMLTargets` in `solenv/gbuild/platform/EMSCRIPTEN_INTEL_GCC.mk` for QT5 WASM builds.
  - Native `QToolTip` CJK font registration (`AAA-CJK.ttc`) in `vcl/qt5/QtInstance.cxx`.
  - Track-changes `ShowChangesInMargin` table cell anchor fix (`FindTabFrame()`) in `sw/source/core/text/frmpaint.cxx`.
  - Native Writer review gutter & geometry property interface (`AwdReviewGeometry`, `AwdReviewSidebarWidth`) archived in `desktop/lowa-build/upstream/0003-native-review-geometry-and-gutter.patch`.
- **`patches/fs-image-patch.py` & `patches/ZZZ-aiworkdeck-locale-zh-CN.xcd`**:
  - Packs `zh-CN` UI message catalogs (`.mo`) and registry `.xcd` files into `soffice.data` and sets `ooLocale=zh-CN`.
  - Strips broken WASM Python grammar checker files (`Lightproof.py`, `Lightproof.components`, `dict-en/pythonpath/*`, `dict-en/dialog/*`) and unused non-`zh`/`en` Hunspell dictionary extensions (`dict-*`).

---

## 2. ElyOffice (Curated LibreOffice Kernel Patches & Build Slimming)

| Field | Value |
|---|---|
| Upstream Project | ElyOffice |
| Upstream Repository | `https://git.zacharyzhang.com/ZacharyZhang-NY/ElyOffice` |
| Upstream Version / Commit | `0.1.8` / `0d991e1c715859abd1282981fd46989e7e2319c7` (2026-04-06) |
| Upstream Copyright | Copyright (C) Zachary Zhang and ElyOffice contributors |
| Upstream License | `AGPL-3.0-or-later` (outbound-compatible with AI WorkDeck `AGPL-3.0-or-later`; LibreOffice C++ kernel modifications remain `MPL-2.0` / `AGPL-3.0-or-later` outbound compatible) |
| Local Paths | `desktop/lowa-build/upstream/elyoffice/`, `desktop/lowa-build/ELYOFFICE_PATCH_AUDIT.md`, `desktop/lowa-build/patches/apply-source-patches.py`, `desktop/lowa-build/patches/fs-image-patch.py` |

### Curated Patches & Adaptations

Full 51-patch audit and Tier A / Tier B classification are documented in [`desktop/lowa-build/ELYOFFICE_PATCH_AUDIT.md`](desktop/lowa-build/ELYOFFICE_PATCH_AUDIT.md).

1. **Curated Upstream Patch Archive (`desktop/lowa-build/upstream/elyoffice/`)**:
   - `0002-fix-lok-route-dispatchCommand-to-doc-frame-when-JSDi.patch` — Route `lok::Document::unoCommand` to the document frame instead of an active JSDialog frame.
   - `0005-fix-jsdialog-skip-disposed-weld-widgets-in-remember_.patch` — Guard `JSDialogRegister` against null/disposed weld widgets.
   - `0006-fix-vcl-guard-EmptyFontFallback-against-empty-font-l.patch` — Guard `EmptyFontFallback` / `GetGlyphFallbackFont` when the WASM font list is empty.
   - `0008-feat-lok-intercept-PageDialog-on-WASM-with-async-JSD.patch` — Intercept synchronous `.uno:PageDialog` on WASM (`#ifdef EMSCRIPTEN`).
   - `0009-feat-lok-intercept-FontDialog-ParagraphDialog-Outline.patch` — Intercept `FontDialog`, `ParagraphDialog`, and `OutlineBullet` on WASM.
   - `0010-feat-lok-extend-AttrChanged-payload-with-margins-gut.patch` — Extend LOK `STATE_CHANGED` / `AttrChanged` JSON payload with margins, gutter, orientation, columns, and line numbering.
   - `0011-feat-lok-add-ApplyPageSetup-ApplyColumns-direct-SfxI.patch` — Direct `SfxItemSet` UNO commands (`ApplyPageSetup`, `ApplyColumns`, `ApplyFontDialog`, `ApplyParagraphDialog`) for WASM.
   - `0013-feat-lok-direct-line-numbering-and-drop-caps-apply-v.patch` — Direct `SfxItemSet` application for Line Numbering and Drop Caps on WASM.
   - `0043-fix-sw-support-PageSize-height-width-params-and-Page.patch` — Parse `Height`/`Width`/`Landscape` parameters in `.uno:PageSize` (`SID_ATTR_PAGE_SIZE`).
   - `0045-feat-sw-expose-live-word-and-character-counts-via-.u.patch` — Expose live Writer word/character counts (`SwDocStat`) in `.uno:WordCountDialog` state queries.
   - `0048-feat-lok-expose-current-outline-numbering-config-via.patch` — Expose current chapter/outline numbering configuration as JSON via `.uno:OutlineBullet` state queries.
   - `0049-feat-sw-support-JSON-payload-in-.uno-ChapterNumberin.patch` — Accept JSON payloads in `.uno:ChapterNumberingDialog` to update `SwNumRule` directly without modal dialogs.
   - `0050-feat-sw-support-JSON-payload-in-.uno-FootnoteDialog-.patch` — Expose and accept JSON payloads in `.uno:FootnoteDialog` (`GetFootnoteInfo` / `SetFootnoteInfo`).
   - `0051-feat-sw-support-JSON-payload-in-.uno-LineNumberingDi.patch` — Expose and accept JSON payloads in `.uno:LineNumberingDialog` (`GetLineNumberInfo` / `SetLineNumberInfo`).
2. **Build & Image Slimming (`apply-source-patches.py`, `fs-image-patch.py`)**:
   - Adapted from ElyOffice `scripts/build-libreoffice.sh` (`Step 2b` and `Step 5b`): strips unused non-`zh`/`en` Hunspell dictionaries (`dict-*`) from `RepositoryModule_host.mk` / `CustomTarget_emscripten_fs_image.mk` / `soffice.data` and strips broken `Lightproof.py` grammar checker files while preserving `dict-en` and `zh-CN` UI localization resources.

### Upstream check 2026-11-12

- Latest upstream is v0.1.9 (`5843fb4`, Gitea). The only engine-side delta from our base: 0049 (revised: adds the missing `#include <doc.hxx>`), 0052 (Impress master-view part info; not relevant to us) and 0053 (Calc AutoFilter takes the first row as header under LOK without a dialog; a crash fix and a candidate for the next engine rebuild). The build script is unchanged, and nothing touches load/save performance.
- ElyOffice relicensed its own code to MIT on 2026-10-19 (commit `271468d`); the LibreOffice patches remain MPL-2.0.

---

## 3. LitViz (`@ checks/litviz`)

See [`litviz/UPSTREAM.md`](litviz/UPSTREAM.md) for upstream provenance of the LitViz visualization workspace.

## 4. msoffcrypto-tool (legacy Office decryption port)

| Field | Value |
|---|---|
| Upstream Project | msoffcrypto-tool by nolze |
| Upstream Repository | `https://github.com/nolze/msoffcrypto-tool` (release `6.1.0`) |
| Upstream License | `MIT` |
| Local Paths | `frontend/src/utils/legacyOfficeDecrypt.js` (port), `frontend/tests/lowa-e2e/fixtures/encrypted/legacy/` (test inputs from upstream `tests/inputs/`) |

`legacyOfficeDecrypt.js` is a JavaScript port of the *decryption* parts of
`msoffcrypto/format/doc97.py`, `xls97.py`, `ppt97.py` and `method/rc4.py`,
`rc4_cryptoapi.py`, `xor_obfuscation.py`. The full MIT notice is kept in the file
header (`SPDX-License-Identifier: AGPL-3.0-or-later AND MIT`). Local changes: browser
WebCrypto SHA-1 plus in-file MD5/RC4, the `cfb` package for the compound file, the
decrypted streams patched into the original sectors (version-4 containers are
repacked as version 3, which the engine requires), and decryption of the `Pictures`
stream, which upstream leaves encrypted (segment-wise RC4 reset as in Apache POI's
`HSLFSlideShowEncrypted`, verified on a real Mac PowerPoint deck). Encryption of the
new Agile `.docx/.xlsx/.pptx` copies is our own code (`officeEncryption.js`) and was
checked against msoffcrypto-tool as an independent implementation.

## 5. Microsoft Visual C++ runtime (Windows runtime packs only)

| Field | Value |
|---|---|
| Upstream | Microsoft Visual C++ v14 runtime, from the `VC\Redist\MSVC\<version>\x64\Microsoft.VC14x.CRT` folder of the Visual Studio Build Tools that `pack-release.yml` installs on the Windows runner for each build (pinned fixed-version `vs_BuildTools.exe` from Microsoft, SHA-256 and Microsoft signature checked; not the runner's preinstalled Visual Studio) |
| Files | `msvcp140.dll`, `msvcp140_1.dll`, `msvcp140_2.dll`, `msvcp140_atomic_wait.dll`, `msvcp140_codecvt_ids.dll`, `vcruntime140.dll`, `vcruntime140_1.dll`, `concrt140.dll` |
| License | Visual Studio Community / Build Tools licence terms (use for an open-source project), "Distributable Code" (listed in that Visual Studio version's REDIST list). Microsoft system libraries outside AI WorkDeck's AGPL code; the AGPL does not apply to them |
| Local path | `lib/_awd_msvcrt/` inside the `pptx-runtime`, `mineru-runtime`, `kokoro-runtime` and `asr-runtime` Windows packs; `NOTICE.txt` and `VERSION.txt` there record the Build Tools version used, each file's version and SHA-256 |
| Adaptation | None: unmodified, original file names, Microsoft Authenticode signatures kept and verified at build time, FileVersion ≥ 14.44; refreshed with every pack build (dev-board#2420) |

## 6. Team Vault Starter Contract Templates (EN + ZH, offline bundle)

| Field | Value |
|---|---|
| Upstream Publishers | [Common Paper](https://commonpaper.com/standards/) (pinned GitHub commits per repo under `github.com/CommonPaper`, `CC-BY-4.0`; Mutual NDA uses matched v1.0 Cover Page + v1.0 Standard Terms at `2a3068b6c0ab`); [Bonterms](https://bonterms.com/download-center/) (pinned GitHub commits under `github.com/Bonterms`, `CC-BY-4.0`, unmodified Cover/Setup Pages incorporating separately published Standard Terms); [General Legal](https://github.com/General-Legal/legal-templates) (pinned commit `bac15c1ec456f813e806907bcbcb1d469ddab256`, `docx-originals/`, `CC0-1.0`, unmodified originals; Employee Offer Letter explicitly restricted to California Exempt Employees Only); State Administration for Market Regulation (SAMR) National Model Contract Library ([`htsfwb.samr.gov.cn`](https://htsfwb.samr.gov.cn/National), official unmodified `.docx` downloads `GF-2025-2614`, `GF-2025-1001`, `GF-2025-2615`, `GF-2025-2616`, `GF-2025-2617`, `GF-2000-0101`, `LicenseRef-PRC-Official-Model` under PRC Copyright Law Art. 5(1) & SAMR Library Terms of Use) |
| Local Path | `backend/src/main/resources/vault-starter-templates/` (`manifest.json` + `THIRD-PARTY-NOTICES.md` + 24 `.docx` files, ~1.61 MB total) |
| Integrity & Licensing | Each publisher's license or official publication basis applies independently to its templates, separate from AI WorkDeck's AGPL-3.0-or-later software license. Bonterms, General Legal, and SAMR `.docx` files are bundled byte-identically unmodified; Common Paper `.docx` files are formatted from pinned official CC BY 4.0 Markdown standard terms preserving verbatim provisions and explicit hierarchical clause numbering (`1.`, `1.1`, `2.1`, `a.`). Pinned refs, checksums, hierarchy, version consistency, and licenses are verified by `scripts/verify-vault-starter-templates.mjs` and `VaultStarterTemplatesServiceTest` (dev-board#2563). |

## 7. saxes (DOCX save validation)

| Field | Value |
|---|---|
| Upstream | [lddubeau/saxes](https://github.com/lddubeau/saxes), npm `saxes` 6.0.0 (lockfile pins integrity) |
| License | ISC; dependency source and license remain unmodified |
| Local use | `frontend/src/utils/docxSaveGuard.js`: streaming XML well-formedness checks, no external entity resolution |
| Adaptation | No vendored source or upstream modifications; promoted from an existing test dependency to a direct runtime dependency |

## 8. Orca (encrypted API-key file store & AI accounts UI structure)

| Field | Value |
|---|---|
| Upstream Project | Orca by Lovecast Inc. |
| Upstream Repository | `https://github.com/stablyai/orca` (commit `a976dd5a0f49b003dd15ee8c0f565bb45d609e12`) |
| Upstream License | `MIT` |
| Local Paths | `desktop/main/own-ai/credential-file-io.js`, `desktop/main/own-ai/encrypted-api-key-file-store.js`, `desktop/main/own-ai/plan-programs.js`, `desktop/main/own-ai/plan-sign-in.js`, `frontend/src/utils/ownAiAccounts.js`, `frontend/src/components/admin/OwnAiAccountsSection.vue`, `frontend/src/components/admin/OwnAiAccountRow.vue`, `shared/remote-device.mjs`, `desktop/main/keep-awake.js`, `desktop/main/power/`, `desktop/native/windows-power/` |

JavaScript ports of `src/main/credentials/credential-file-io.ts`,
`encrypted-api-key-file-store.ts`, `src/main/codex-cli/command.ts`,
`src/shared/shell/command-resolution/*`, `src/packages/process-host/src/windows-cmd-shim-{parser,resolution}.ts`,
`src/shared/shell/launch/windows-batch-spawn.ts`, `src/main/codex-accounts/login/codex-{login-session,copy-login,login-auth-url}.ts`,
`src/main/codex/app-server/codex-app-server-{handshake,session}.ts`,
`src/main/claude-accounts/sign-in/claude-{login-session,command-process,login-process-termination}.ts`,
and the small helpers named in each file header, where the full MIT notice is kept
(`SPDX-License-Identifier: AGPL-3.0-or-later AND MIT`).
Local changes: for API-key storage, the plaintext fallback is removed so nothing is written
when system encryption is unavailable, the stat-signature cache is left out, and the Windows
ACL native add-on step is omitted (DPAPI and user-profile permissions protect the file).
For subscription plan CLI discovery and sign-in (`plan-programs.js`, `plan-sign-in.js`), WSL
support, managed CLI downloads, automatic account switching, direct credential-file readers
(`auth.json` / `.credentials.json`), Orca's POSIX supervisor process (监护进程), and Windows
interactive login console windows (`windows-interactive-login-spawn.ts`) are omitted; sign-in
status is queried strictly through the official Codex `app-server` JSON-RPC (`account/read`)
and `claude auth status --json` inside isolated per-app directories. Relative `PATH` entries
are stripped for all lookups (`codex`, `claude`, and `node`).

The Vue settings components (`OwnAiAccountsSection.vue`, `OwnAiAccountRow.vue`) and
pure helper (`ownAiAccounts.js`) rewrite the account directory, provider row, inline key
field, and failure-copy mapping structure from Orca's React files
(`src/renderer/src/components/settings/accounts/{AccountsPane,account-directory,account-provider,account-card}.tsx`,
`usage/DeepSeek{AccountsSection,ApiKeyField,StatusRow}.tsx`, and
`src/shared/agent-session/failures/agent-session-failure-copy.ts`), keeping the MIT
copyright notice (`SPDX-License-Identifier: AGPL-3.0-or-later AND MIT`). Local changes:
reimplemented in Vue 3 with AI WorkDeck's `--awd-*` design tokens and 20-locale i18n;
automatic account switching, credential-file readers, and subscription sign-in flows are
omitted.

Remote device keys (dev-board#1918), from commit `a4bea46f4157784d25643d6ab25132f5b726e325`:
`shared/remote-device.mjs` (browser key kept non-extractable in IndexedDB, create race, support
check, canonical base64) and `backend/src/main/java/com/checkba/service/mobile/RemoteDeviceProof.java`
(canonical base64 and device-name cleaning, rewritten in Java). Each file header names what was
taken and keeps the full MIT notice. The signed messages, the commit-then-reveal check number,
replay protection and the allow list are AI WorkDeck's own; see
`docs/superpowers/specs/2026-12-29-remote-device-protocol.md`.

Keep this computer awake (dev-board#1918), also from commit `a4bea46f4157784d25643d6ab25132f5b726e325`:
JavaScript ports of `src/main/power/{macos-system-sleep-assertion,electron-awake-blocker,windows-power-request}.ts`
in `desktop/main/power/`, the hold/release decision of `agent-awake-service.ts` in
`desktop/main/keep-awake.js`, and the native addon `native/windows-power` (C++ source unchanged) in
`desktop/native/windows-power/`. Each file header keeps the full MIT notice. Local changes: the
decision comes from the AI WorkDeck backend instead of Orca's agent status; the keep-screen-on
option, Linux, WSL and team policy are left out; the addon is built while the Windows package is
made and loaded from the app's resources folder. The addon is compiled with `node-addon-api` (MIT).

Chat voice input (dev-board#3182), from commit `5295be1d143c49f3fa2756b27820b05b69a9fdff`:
`frontend/src/components/chat/DictationButton.vue` follows the microphone button of
`src/renderer/src/components/native-chat/composer/controls/NativeChatDictationButton.tsx` (arcs beside the microphone while
recording, a spinner while the speech is turned into text, `Cmd/Ctrl+E`), rewritten in Vue with
AI WorkDeck's tokens. Recording and recognition are AI WorkDeck's own and use the local engine only.

Plan usage beside the account name (dev-board#3182), from the same commit: the meter size, its grey
fill, the two-unit reset time and the 80% threshold in `frontend/src/components/firm/AiAccountSwitch.vue`
and `frontend/src/utils/planUsage.js` follow `src/renderer/src/components/status-bar/usage/`
(`StatusBarProviderSegment.tsx`, `usage-meter.tsx`, `usage-reset-caption.ts`, `usage-health-tone.ts`).
Only the figures the official Codex program reports are shown; Claude usage is not read.

## 9. H2 Database (two patched storage classes)

| Attribute | Details |
|---|---|
| Upstream Project | H2 Database Engine by H2 Group |
| Upstream Repository | `https://github.com/h2database/h2database` (release `version-2.3.232`) |
| Upstream License | `MPL-2.0 OR EPL-1.0` |
| Local Paths | `backend/src/main/java/org/h2/mvstore/MVStore.java`, `backend/src/main/java/org/h2/mvstore/MVMap.java` |

Why (dev-board#3130): when H2 stores a version it reads the current root of each table and index one after the
other, and writers are not held back in between. The stored version can then hold a table from before a write and
its index from after it. If the process is killed at that point, the next start cannot roll the open transaction
back completely: every read of that row fails with `Row "N" not found in primary index`, however often the file is
reopened, or half of a committed transaction is kept without any error. 2.4.240 and 2.6.260 behave the same.

Local changes, each marked `AI WorkDeck` in the source; the upstream file headers are kept:

- `MVStore`: a read/write lock (`updateLock`). `storeNow` takes it for writing while it raises the version and
  collects the roots (memory only, no file access). `beginUpdate`/`endUpdate` take it for reading.
  `canStartStoreOperation` refuses to store from inside an update, so a thread never waits for itself.
- `MVMap`: `operate`, `clear`, `append` and `trimLast` run between `beginUpdate` and `endUpdate`. `beforeWrite()`,
  which may store, comes before that.

The file format is unchanged; files written with and without the patch open in both. `MVRTreeMap` (spatial
indexes, not used here) is not patched.

How it ships: Maven compiles the two files into the backend jar. The installed app has `lib/*` before `app.jar` on
its class path, so `desktop/scripts/patched-h2.js` (called by `prepare-backend.js`) moves the compiled classes into
`lib/h2-2.3.232.jar`; the desktop build then starts the packaged Java and checks which copy loads.

Upgrading H2: `H2StoredVersionTest` and `patched-h2.js` fail on any other version. Take the two files from the new
release, run `H2StoredVersionTest` with them unchanged; if it still fails, carry the marked changes over, otherwise
delete `org/h2`, the packaging step and this section. Then change the version in both places.
