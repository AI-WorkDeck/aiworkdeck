<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# 5-minute local demo

One command starts the AI WorkDeck workbench in your browser with a fictional case already loaded. No account, no PostgreSQL, no model key. You will: (1) accept and reject an AI redline written as tracked changes in a DOCX, (2) click a citation and land on the source passage, (3) adopt a second version of a contract and see the Git merge.

The case is a synthetic US-Asia equipment supply dispute (Harborview Components Inc. v. Meridian Sensors Pte. Ltd.): all names, companies and amounts are fictional. A Chinese version of the case ([`fixtures/evidence-demo-1076`](../fixtures/evidence-demo-1076)) is selectable with `DEMO_LANG=zh`, for example `DEMO_LANG=zh docker compose -f demo/compose.yml up --build`. The UI follows your browser language.

## Start it

**Fastest path (prebuilt image, ~30 seconds):**

```bash
docker run --rm -p 127.0.0.1:8080:8080 ghcr.io/ai-workdeck/aiworkdeck-demo:latest
```

For the Chinese demo case, pass `-e DEMO_LANG=zh`.

**Or build locally from source:**

```bash
git clone https://github.com/AI-WorkDeck/aiworkdeck.git
cd aiworkdeck
docker compose -f demo/compose.yml up --build
```

When the log says `AI WorkDeck demo is ready`, open <http://localhost:8080> and then the project "Demo matter: equipment supply dispute" (the log prints a direct link). The first build downloads Maven and npm dependencies and a ~50 MB editor engine (checksum-verified, from the pinned host with the intl mirror as fallback); later starts take about a minute.

Without Docker: `./demo/run.sh` (JDK 21, Maven, Node 20+; everything stays in `demo/.run/`, never in `~/.aiworkdeck`). `PORT=8081 ./demo/run.sh` changes the port.

Reset to the original state: `docker compose -f demo/compose.yml down -v`.

### In mainland China

Building from source in mainland China needs reliable access to GitHub and Docker Hub. On our test line (December 2026) it did not finish: a full `git clone` stalled, Docker Hub was unreachable, and the editor fonts (downloaded from GitHub and jsDelivr during the build) stalled often enough to fail the build after 20 to 30 minutes. If you are behind such a line, use a network with stable GitHub access, or wait for the mainland-hosted demo image (tracked in dev-board#2216).

If you do build from source:

- Docker Hub: add a registry mirror. In Docker Desktop open **Settings › Docker Engine**, add a `registry-mirrors` line to the JSON, then click **Apply & restart**:

  ```json
  "registry-mirrors": ["https://docker.m.daocloud.io"]
  ```

  Any Docker Hub mirror you trust works; the one above is a third-party public mirror, not run by us.
- Source: the ZIP (**Code › Download ZIP**, ~90 MB) is more reliable than a full `git clone`; it downloaded at about 60 KB/s on our line.
- Expect the first build to take well over 5 minutes: the ~65 MB editor engine and ~90 MB of fonts are downloaded during the build. Later starts take about a minute.

On a Mac with Apple silicon, if Docker Desktop stays at "Starting the Docker Engine…" on its first launch, it is waiting to install Rosetta. Either accept the macOS prompt or turn off **Settings › General › Use Rosetta for x86_64/amd64 emulation**. The demo images are native arm64 and do not need Rosetta.

## Step 1: AI redline you accept or reject

Open `01-Supply-Agreement-AI-redline.docx`, click **Review** in the editor toolbar.

![Pending AI redlines](images/demo/1-redline-pending.png)

Three tracked changes signed "AI WorkDeck" are pending (conform the delivery date to the amendment, tie payment to the invoice, start the damages on April 1, 2026). Use **Accept** / **Reject** per change, or **Accept All**.

This proposal is pre-baked, so the offline demo needs no model. With your own key the same panel shows what the live agent writes (see below).

## Step 2: evidence jump

Open `AI-Breach-Risk-Report.docx`, then **Review > Sources**. Each blue conclusion in the report is linked to the exact quote in the case files.

![Sources tab](images/demo/2-evidence-sources.png)

Click a source, for example `03-Delivery-Receipt.docx`: the file opens beside the report with the quoted sentence selected.

![Landed on the passage](images/demo/3-evidence-landed.png)

## Step 3: Git merge of two versions

The project history holds an alternative draft of the contract that changes the same delivery clause as the main line. Open **Versions** (left rail). If it shows changed files, click **Save Version...** first (a draft can only be adopted with nothing unsaved). Then **Switch to This Draft**, then **Adopt This Draft**.

![Both sides edited the contract](images/demo/4-merge-conflict.png)

**See the Difference** opens a read-only comparison of the clause (April 10 vs March 31):

![Version comparison](images/demo/5-merge-compare.png)

Choose **Keep Both** and **Go with My Choices**: the draft's content is kept as a separate copy and both sides stay in the history. (Place-by-place merging of one DOCX is a desktop-app feature; the browser build chooses a whole version.)

## Your own model key (optional)

Nothing is bundled. By default the chat is a deterministic mock. To use a model, pass your own OpenRouter key; it stays on your machine:

```bash
AI_MOCK_ENABLED=false OPENROUTER_API_KEY=sk-or-... docker compose -f demo/compose.yml up
```

Not verified end to end: the browser build may still require choosing the provider in Settings.

## How it works

`demo/Dockerfile` has three stages (backend jar, browser workbench + editor engine built by `demo/tools/build-web.sh`, JRE + Node runtime). `demo/entrypoint.sh` starts the backend with an H2 file database (`dev` profile, local single-user mode, loopback only), runs `demo/seed.mjs` through the public HTTP API, and serves the app with `demo/serve.mjs` (COOP/COEP headers for the editor engine, `/api` proxy). The pre-baked DOCX files in `demo/seed/<lang>/` come from `demo/tools/make-seed-docx.py`. This is a demo, not a deployment: no sign-in, so keep the port on localhost.

## CI

`.github/workflows/demo.yml` builds the image, waits for health and runs `demo/smoke/smoke.mjs` (headless Playwright, the three steps above, English then Chinese seed). It runs on PRs touching `demo/**`, weekly, and on demand. Screenshots, timings and the engine download log are uploaded as the `demo-smoke` artifact. If you bump the engine pin in `desktop-build.yml`, regenerate `demo/lowa-engine.sha256.json` (`node demo/tools/fetch-lowa.mjs --print-pins`).
