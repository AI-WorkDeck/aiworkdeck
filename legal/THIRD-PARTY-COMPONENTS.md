# Third-Party Components Bundled with AI WorkDeck

Last reviewed: 2026-12-04

AI WorkDeck's desktop app ships several independently developed components, either inside the installer or as packs downloaded on first use. Each runs as a separate process or a separately loaded module and talks to AI WorkDeck over local HTTP or a documented interface. They are aggregated with AI WorkDeck, not derived from it, and each stays under its own license. AI WorkDeck's own license (AGPL-3.0, see [`LICENSE`](LICENSE)) and its Commercial License (see [`COMMERCIAL-LICENSE.md`](COMMERCIAL-LICENSE.md)) do not change the terms below.

This file is the human-readable inventory. Machine-readable per-file annotations live in the repository root `REUSE.toml`.

## Copyleft summary

Every bundled component whose licence is AGPL, GPL, SSPL or LGPL, found by the licence gate (`scripts/licence-gate/`, see "Licence gate" below) and by reading the vendored directories. Weak file-level licences (MPL-2.0, EPL, CDDL) are not listed here; they are named in the sections below and counted by the gate.

| Component | Licence | Shipped in | Role | Clean build |
|---|---|---|---|---|
| pptx-service (banana-slides, vendored) | AGPL-3.0-only | `pptx-runtime` pack | PPT generation, PDF to Word layout conversion, local OCR entry | Excluded |
| PyMuPDF 1.27.1 (via pdf2docx) | AGPL-3.0 (dual, Artifex commercial) | `pptx-runtime` pack | PDF rendering inside pptx-service | Excluded with pptx-service |
| img2pdf 0.6.3 | LGPL-3.0-or-later | `pptx-runtime` pack | PDF image packing | Excluded with pptx-service |
| phonemizer-fork 3.3.2 | GPL-3.0-or-later | `kokoro-runtime` pack | English phonemization | Excluded with kokoro-service |
| espeak-ng (inside the espeakng-loader wheel) | GPL-3.0-or-later | `kokoro-runtime` pack | English phonemization | Excluded with kokoro-service |
| num2words 0.5.14 | LGPL-2.1 | `kokoro-runtime` pack | Number expansion | Excluded with kokoro-service |
| mqc-litigation-visual-redraw 1.1.0, mqc-timeline-master 2.2.0 (vendored in `litviz/`) | AGPL-3.0-only | `litigation-visual` pack | Litigation visualization engine | Standard build only; left out of the clean build |
| DSH DPIA Workbench 0.3.11-beta.6 (vendored in `official-plugins/dpia-workbench/runtime/upstream/`) | AGPL-3.0-only | Optional plugin, not in the installer | DPIA reports | Standard build only; not installable in the clean build |
| mysql-connector-j 9.7.0 | GPL-2.0 with Universal FOSS Exception | Backend jar (installer) | MySQL driver for the team-server profile; the desktop app uses H2 | Excluded (`-Dawd.clean=true`) |
| FFmpeg shared libraries (org.bytedeco:ffmpeg 6.1.1) | LGPL-3.0-or-later (libavcodec reports "LGPL version 3 or later") | Backend jar (installer) | Audio/video decoding | Kept (LGPL flag) |
| hibernate-core 6.6.53 | LGPL-2.1-only | Backend jar (installer) | ORM | Kept (LGPL flag) |
| openhtmltopdf 1.0.10 (4 artifacts) | LGPL-2.1-or-later | Backend jar (installer) | HTML to PDF export | Kept (LGPL flag) |
| FFmpeg inside Chromium (Electron 45.1.0) | LGPL-2.1-or-later | Installer | Media playback in the shell | Kept (LGPL flag) |

Dual or choice licences resolved in our favour, with the chosen option: logback 1.5.34 (EPL-2.0 or LGPL-2.1, EPL), jna 5.12.1 (LGPL-2.1+ or Apache-2.0, Apache), jhighlight 1.1.0 (CDDL or LGPL, CDDL), juniversalchardet 2.4.0 (MPL-1.1, GPL-3.0 or LGPL-3.0, MPL), jszip (MIT or GPL-3.0+, MIT), and the Jakarta/Glassfish APIs (EPL-2.0 or GPL-2.0 with Classpath Exception). The bundled Java runtime (Temurin 21 via jlink) is GPL-2.0 with Classpath Exception, which does not extend to the application.

Checked and clean: asr-service, mineru-service (no AGPL/GPL/LGPL in the lock; MPL-2.0 only in certifi, tqdm, orjson), the frontend npm lock (567 runtime packages) and the office add-in lock (24); the desktop package has no runtime npm dependencies (Electron and electron-builder are build-time). NVIDIA CUDA wheels in the Linux resolution of the mineru and kokoro locks are proprietary, not copyleft, and are not part of the mac-arm64 or win-x64 packs.

Not verified (no tool reads them): the third-party libraries compiled into the LibreOffice WASM artifacts (see `desktop/lowa-build/RECIPE.md`), the contents of the python-build-standalone runtime beyond CPython itself, and the Python requirements of the DPIA plugin runtime (`official-plugins/dpia-workbench/runtime/requirements.txt`).

## Licence gate

`scripts/licence-gate/licence-gate.mjs` reads CycloneDX SBOMs and fails when a strong copyleft package (AGPL, GPL, SSPL) is in the set a build profile ships and is not listed in `legal/licence-policy.json`. LGPL packages are listed separately and do not fail the gate. `scripts/licence-gate/lock-sbom.mjs` produces the Python and npm SBOMs with licences; the backend SBOM comes from the Maven CycloneDX step in `.github/workflows/supply-chain.yml`; `legal/bundled-components.cdx.json` lists what no package manager sees (vendored sources, native libraries, runtimes). The `Licence gate` job in that workflow runs two profiles: `standard` (every copyleft package must be listed) and `clean` (the Clean Enterprise Build set: `pptx-service` and `kokoro-service` are left out; the items marked pending in the policy file are the open owner decisions).

## Sidecar services (Python, bundled with the desktop app)

Packaging: `desktop/scripts/prepare-python-service.js` installs each service's `requirements.lock` in full. Since 0.38.0 the installer carries only the shared Python runtime; each service's libraries and source ship as a native pack (`pptx-runtime`, `mineru-runtime`, `kokoro-runtime`, `asr-runtime`, built by `.github/workflows/pack-release.yml`) that the app downloads on first use. Model weights are not in the installer or the packs; the app downloads them on first use from the sources named below.

### Microsoft Visual C++ v14 runtime (Windows packs only)

| Item | Detail |
|---|---|
| What | `msvcp140.dll`, `msvcp140_1.dll`, `msvcp140_2.dll`, `msvcp140_atomic_wait.dll`, `msvcp140_codecvt_ids.dll`, `vcruntime140.dll`, `vcruntime140_1.dll`, `concrt140.dll` (x64), copied unmodified from the redistributable folder of the Visual Studio Build Tools installed for each build by `pack-release.yml` (pinned fixed-version `vs_BuildTools.exe` from Microsoft, SHA-256 and Microsoft signature checked; not the runner's preinstalled Visual Studio; `VC\\Redist\\MSVC\\<version>\\x64\\Microsoft.VC14x.CRT`, the files Microsoft's Distributable Code terms name; each checked for a valid Microsoft Authenticode signature and FileVersion ≥ 14.44; `_awd_msvcrt/VERSION.txt` lists name, version and sha256) into `lib/_awd_msvcrt/` of each Windows runtime pack (`pptx-runtime`, `mineru-runtime`, `kokoro-runtime`, `asr-runtime`); `lib/sitecustomize.py` puts that folder on the DLL search path (dev-board#2420). |
| License | Visual Studio Community / Build Tools licence terms (use for an open-source project), "Distributable Code": these files are on that Visual Studio version's REDIST list and may be redistributed app-locally with an application. Microsoft system libraries outside AI WorkDeck's AGPL code; not open source; not modified, not renamed, signatures kept. No Microsoft marks are used beyond the file names. The Build Tools version used for the build is recorded in each pack's `_awd_msvcrt/NOTICE.txt` and `VERSION.txt`. |
| Why | Native modules (onnxruntime, PyMuPDF, torch, ctranslate2, espeak-ng, …) import them; a Windows PC without the VC++ Redistributable does not have them. |
| Clean build | Same as the pack that carries it. |

### pptx-service (PPT generation)

| Item | Detail |
|---|---|
| Upstream | [banana-slides](https://github.com/Anionex/banana-slides) by Anionex and contributors |
| License | AGPL-3.0. Vendored from upstream commit `a9a5c36` (2026-02-17), the commit in which upstream changed its license from CC BY-NC-SA 4.0 to AGPL-3.0. Earlier snapshots of this directory were under CC BY-NC-SA 4.0. |
| Where | `pptx-service/`, full source in this repository. Our modifications are marked `[checkba]` in the code and listed in `pptx-service/UPGRADE_CHECKBA.md`; files we added carry AGPL-3.0-or-later headers. |
| Notable dependencies | PyMuPDF (AGPL-3.0, dual-licensed with Artifex commercial terms; pulled in by pdf2docx), img2pdf (LGPL-3.0-or-later), pikepdf (MPL-2.0), python-pptx (MIT) |
| Source availability | This repository contains the complete corresponding source of the service as shipped. |

### mineru-service (document parsing and OCR)

| Item | Detail |
|---|---|
| Upstream | [MinerU](https://github.com/opendatalab/MinerU) by the MinerU Team (OpenDataLab) |
| License | Apache-2.0 with additional terms (see upstream `LICENSE.md`): a separate commercial license is required only above 100 million monthly active users or USD 20 million monthly revenue, and online services based on MinerU must state that MinerU is used. |
| Attribution | AI WorkDeck uses MinerU for local document parsing and OCR. |
| Where | `mineru-service/` is a thin HTTP wrapper around the official `mineru` package; no upstream source is vendored. |
| Notable dependencies | torch (BSD-3-Clause), onnxruntime (MIT), opencv-python (Apache-2.0), pypdfium2 (Apache-2.0 or BSD-3-Clause). No copyleft packages in the lock file. |
| Models | Downloaded on first use from ModelScope or Hugging Face under the licenses stated on each model card. |

### kokoro-service (speech synthesis)

| Item | Detail |
|---|---|
| Upstream | [kokoro](https://github.com/hexgrad/kokoro) and [misaki](https://github.com/hexgrad/misaki) by hexgrad |
| License | Apache-2.0 (packages and the Kokoro-82M model weights) |
| Where | `kokoro-service/` is a thin OpenAI-compatible HTTP wrapper; no upstream source is vendored. |
| Copyleft dependencies | phonemizer-fork (GPL-3.0-or-later), espeakng-loader (MIT wrapper that ships a compiled espeak-ng shared library; espeak-ng itself is GPL-3.0-or-later), num2words (LGPL-2.1). These are used by the English phonemization path. They are distributed unmodified; source is available from their upstream projects. |

### asr-service (speech recognition)

| Item | Detail |
|---|---|
| Upstream | [faster-whisper](https://github.com/SYSTRAN/faster-whisper) and [CTranslate2](https://github.com/OpenNMT/CTranslate2) by SYSTRAN and OpenNMT |
| License | MIT (packages) and MIT (faster-whisper-medium model weights) |
| Where | `asr-service/` is a thin HTTP wrapper; no upstream source is vendored. |
| Copyleft dependencies | None. |

## Document editor

### LibreOffice WASM (LOWA)

| Item | Detail |
|---|---|
| Upstream | [LibreOffice core](https://github.com/LibreOffice/core), branch `distro/allotropia/zeta-24-2`, by The Document Foundation and contributors |
| License | MPL-2.0 |
| Where | Shipped as compiled artifacts (`soffice.js`, `soffice.wasm`, `soffice.data`). Build recipe and our patches are in `desktop/lowa-build/` (`RECIPE.md`, `patches/`). |
| Source availability | The corresponding source is the upstream branch above plus the patches in `desktop/lowa-build/`. Together they reproduce the shipped artifacts. |
| Related | zeta.js marshalling layer by [allotropia](https://github.com/allotropia/zetajs), MIT, vendored under `frontend/src/zetaoffice/public/` (see `UPSTREAM.md` there). CJK and multilingual fonts (Noto Sans/Serif SC, Noto Sans/Serif KR, LXGW WenKai, Zhuque Fangsong, Noto Sans/Serif Thai, Noto Sans Khmer/Lao/Myanmar/Arabic/Devanagari) under the SIL Open Font License 1.1, downloaded at build time by `desktop/scripts/fetch-lowa-assets.js`. Three Modified Versions of Noto Serif SC 2.002 / Noto Sans SC 2.004 under the same licence, renamed AWD Song Metric, AWD Hei Metric and AWD Sans Metric, shipped as extra faces next to the unmodified source font in `cjk-serif-faces.ttc` and `cjk-sans-faces.ttc`: only the vertical line metrics changed, so Chinese documents keep the line height and page count of SimSun, SimHei and Microsoft YaHei (dev-board#2231). They are derived at build time by `desktop/scripts/cjk-metric-fonts.js`; the copyright and licence records stay in each font, the source fonts declare no Reserved Font Name, and the licence text and modification note ship next to the fonts (`cjk-metric-fonts-OFL.txt`, `cjk-metric-fonts-NOTICE.txt`). |

### Password-protected legacy Office files (msoffcrypto-tool port)

| Item | Detail |
|---|---|
| Upstream | [msoffcrypto-tool](https://github.com/nolze/msoffcrypto-tool) 6.1.0 by nolze |
| License | MIT. The full notice is kept in the ported file's header. |
| Where | `frontend/src/utils/legacyOfficeDecrypt.js` — a JavaScript port of the decryption code for .doc/.xls/.ppt (RC4, RC4 CryptoAPI, Excel XOR obfuscation). Test inputs under `frontend/tests/lowa-e2e/fixtures/encrypted/legacy/` come from the upstream test suite. Provenance in `UPSTREAM.md` §4. |

## Diagram layout (native pack, downloaded on first use)

### Graphviz

| Item | Detail |
|---|---|
| Upstream | [Graphviz](https://graphviz.org/) by AT&T Research and contributors |
| License | EPL-2.0 |
| Where | Only the `dot` binary and the `core`, `dot_layout`, and `neato_layout` plugins are shipped, taken from upstream release builds (`desktop/scripts/prepare-graphviz.js`). No rendering backends are included. It is not inside the installer: it ships in the litigation visualization native pack, which the app downloads on first use (`.github/workflows/pack-release.yml`). |
| Source availability | https://gitlab.com/graphviz/graphviz |

## Vendored third-party code under AGPL (not sidecar services)

### litviz (litigation visualization engine)

| Item | Detail |
|---|---|
| Upstream | [new-litigation-visualization](https://github.com/MiaoQichuan/new-litigation-visualization) by Miao Qichuan |
| License | AGPL-3.0-only (upstream v3.0.0 onward). Merged into this product with the author's consent of 2026-11-11, conditions: attribution and staying open source. |
| Where | `litviz/skills/mqc-litigation-visual-redraw/` (v1.1.0) and `litviz/skills/mqc-timeline-master/` (v2.2.0), unmodified copies; provenance in `litviz/UPSTREAM.md`. Shipped in the `litigation-visual` native pack with draw.io and Graphviz (`desktop/scripts/build-pack.js`), run by the litigation-visual skill. |

### DSH DPIA Workbench (optional plugin)

| Item | Detail |
|---|---|
| Upstream | [dsh-dpia-workbench](https://github.com/The-Data-Galaxy/dsh-dpia-workbench) by 朱玲凤 (The-Data-Galaxy) |
| License | AGPL-3.0-only for the original code; EDPB templates and the unofficial Chinese working translation carry separate notices in the upstream `NOTICE`. |
| Where | `official-plugins/dpia-workbench/runtime/upstream/`, pinned to commit `66c5e11`; provenance in `official-plugins/dpia-workbench/UPSTREAM.md`. The plugin is not in the installer's bundled-plugin list (`desktop/package.json` extraResources); how users obtain it is outside this file. |

## Backend jar and desktop shell (installer)

| Component | Licence | Note |
|---|---|---|
| Java runtime (Temurin 21, jlink) | GPL-2.0 with Classpath Exception | Built by `desktop/scripts/prepare-backend.js`. |
| Electron 45.1.0 (Chromium, Node.js) | MIT, BSD-3-Clause and others; FFmpeg inside Chromium is LGPL-2.1-or-later | Chromium's own third-party notice file ships with Electron. |
| CPython 3.11.12 (python-build-standalone 20250409) | PSF-2.0 | Shared by the four Python services and litviz; `desktop/scripts/prepare-python-service.js`. |
| org.bytedeco javacv/ffmpeg/opencv/tesseract 1.5.10 | Apache-2.0 wrappers; FFmpeg natives LGPL-3.0-or-later | In the backend jar. |
| mysql-connector-j 9.7.0 | GPL-2.0 with Universal FOSS Exception | Only the MySQL team-server profile (`application-prod.yml`) uses it. |
| H2 Database 2.3.232 | MPL-2.0 or EPL-1.0 | Local database of the desktop app. **Modified**: `MVStore`, `MVMap` and `RandomAccessStore`; the changed source is in this repository under `backend/src/main/java/org/h2/mvstore/`, the reason and the changes in `UPSTREAM.md` §9. The rest of the library is the unmodified release. |
| hibernate-core 6.6.53, openhtmltopdf 1.0.10 | LGPL-2.1 | Used unmodified as libraries. |
| com.maxmind.db:maxmind-db 4.2.0 | Apache-2.0 | Reads a country database file on a server. No database is shipped; our own server uses DB-IP "IP to Country Lite" (CC BY 4.0). |
| Playwright driver bundle 1.43.0 | Apache-2.0 (includes Node.js, MIT) | Browser automation. |
| Team Vault starter contract templates (`vault-starter-templates/`) | CC-BY-4.0 (Common Paper, Bonterms), CC0-1.0 (General Legal `docx-originals/`), and `LicenseRef-PRC-Official-Model` (SAMR official model contracts from `htsfwb.samr.gov.cn`, PRC Copyright Law Art. 5(1)) | Offline starter `.docx` templates (~1.61 MB, 24 files, pinned upstream commits / official SAMR IDs) in backend resources; each template remains under its publisher's license or official publication basis (see `UPSTREAM.md` §6 and `backend/src/main/resources/vault-starter-templates/THIRD-PARTY-NOTICES.md`). |

### draw.io

| Item | Detail |
|---|---|
| Upstream | [jgraph/drawio](https://github.com/jgraph/drawio) v31.1.8 |
| License | Apache-2.0 |
| Where | Trimmed `draw.war` fetched at build time by `desktop/scripts/fetch-drawio-assets.js` into `frontend/dist/drawio`; shipped in the `litigation-visual` pack. |

## Clean Enterprise Build

`AWD_BUILD_PROFILE=clean` (Desktop Build workflow, manual run, `build_profile = clean`; see `desktop/README.md`) leaves out the third-party AGPL/GPL sidecars so that a firm's legal review does not meet them: `pptx-service` (with PyMuPDF and img2pdf) and `kokoro-service` (with phonemizer-fork, espeak-ng and num2words), plus the MySQL driver in the backend jar. In that build the two components are not offered, not downloaded and not started, and the features that used them (PPT generation, image-asset generation, PDF layout conversion to Word, speech synthesis) are not offered to the AI and are shown as "not included in this edition" under Settings, Components. Local scanned-document OCR stays: the backend calls mineru-service directly. `mineru-service` and `asr-service` stay. The clean build also leaves out litigation visualization and the optional DPIA plugin (both AGPL-3.0-only): the `litigation-visual` plugin is not bundled, its native pack (litviz, draw.io, Graphviz) is never downloaded, its AI tools are not offered, and the marketplace lists `litigation-visual` and `dpia-workbench` as "not included in this edition" with no install. The lists are `excludePacks` and `excludePlugins` under `profiles.clean` in `legal/licence-policy.json`; the licence gate fails if a component marked `excluded` there is still in the build.

## Components no longer bundled

- easyVoice (upstream `cosin2077/easyVoice`): a copy was kept in this repository from 2026-01-05 to 2026-09-09 and was never wired into a release build. It was removed because the upstream project publishes no license. Speech synthesis uses the bundled Kokoro service.

## Maintenance

- Adding a sidecar, a vendored directory, or a binary to the desktop bundle requires a row here and an annotation in `REUSE.toml` in the same pull request.
- When re-vendoring `pptx-service`, take upstream by commit hash, not by tag: the `v0.4.0` tag predates the AGPL relicense.
- Copyleft dependencies must be listed even when the code path that uses them is optional; the obligation attaches to distribution, not to execution.
- A new AGPL, GPL or SSPL dependency also needs a row in `legal/licence-policy.json` (profile `standard`, and `clean` if the clean build keeps it) or the `Licence gate` CI job fails.
