<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# 5-minute local demo

One command starts the AI WorkDeck workbench in your browser with a fictional case already loaded. No account, no PostgreSQL, no model key. You will: (1) accept and reject an AI redline written as tracked changes in a DOCX, (2) click a citation and land on the source passage, (3) adopt a second version of a contract and see the Git merge.

All people, companies and amounts are fictional ([`fixtures/evidence-demo-1076`](../fixtures/evidence-demo-1076)). The case documents are in Chinese; the UI follows your browser language.

## Start it

```bash
git clone https://github.com/AI-WorkDeck/aiworkdeck.git
cd aiworkdeck
docker compose -f demo/compose.yml up --build
```

When the log says `AI WorkDeck demo is ready`, open <http://localhost:8080> and then the project 「演示案件：买卖合同纠纷（AI WorkDeck 5 分钟演示）」 (the log prints a direct link). The first build downloads Maven and npm dependencies and a ~50 MB editor engine; later starts take about a minute.

Without Docker: `./demo/run.sh` (JDK 21, Maven, Node 20+; everything stays in `demo/.run/`, never in `~/.aiworkdeck`). `PORT=8081 ./demo/run.sh` changes the port.

Reset to the original state: `docker compose -f demo/compose.yml down -v`.

## Step 1: AI redline you accept or reject

Open `01-购销合同-AI修订建议.docx`, click **Review** in the editor toolbar.

![Pending AI redlines](images/demo/1-redline-pending.png)

Three tracked changes signed "AI WorkDeck" are pending (conform the delivery date to the supplement, tie payment to the invoice, start the penalty on 2026-04-01). Use **Accept** / **Reject** per change, or **Accept All**.

This proposal is pre-baked, so the offline demo needs no model. With your own key the same panel shows what the live agent writes (see below).

## Step 2: evidence jump

Open `AI-违约风险分析报告.docx`, then **Review > Sources**. Each blue conclusion in the report is linked to the exact quote in the case files.

![Sources tab](images/demo/2-evidence-sources.png)

Click a source, for example `03-签收单.docx`: the file opens beside the report with the quoted sentence selected.

![Landed on the passage](images/demo/3-evidence-landed.png)

## Step 3: Git merge of two versions

The project history holds an alternative draft of the contract that changes the same delivery clause as the main line. Open **Versions** (left rail). If it shows changed files, click **Save Version...** first (a draft can only be adopted with nothing unsaved). Then **Switch to This Draft**, then **Adopt This Draft**.

![Both sides edited the contract](images/demo/4-merge-conflict.png)

**See the Difference** opens a read-only comparison of the clause (4 月 10 日 vs 3 月 31 日):

![Version comparison](images/demo/5-merge-compare.png)

Choose **Keep Both** and **Go with My Choices**: the draft's content is kept as a separate copy and both sides stay in the history. (Place-by-place merging of one DOCX is a desktop-app feature; the browser build chooses a whole version.)

## Your own model key (optional)

Nothing is bundled. By default the chat is a deterministic mock. To use a model, pass your own OpenRouter key; it stays on your machine:

```bash
AI_MOCK_ENABLED=false OPENROUTER_API_KEY=sk-or-... docker compose -f demo/compose.yml up
```

Not verified end to end: the browser build may still require choosing the provider in Settings.

## How it works

`demo/Dockerfile` has three stages (backend jar, browser workbench + editor engine built by `demo/tools/build-web.sh`, JRE + Node runtime). `demo/entrypoint.sh` starts the backend with an H2 file database (`dev` profile, local single-user mode, loopback only), runs `demo/seed.mjs` through the public HTTP API, and serves the app with `demo/serve.mjs` (COOP/COEP headers for the editor engine, `/api` proxy). The pre-baked DOCX files in `demo/seed/` come from `demo/tools/make-seed-docx.py`. This is a demo, not a deployment: no sign-in, so keep the port on localhost.

## CI

`.github/workflows/demo.yml` builds the image, waits for health and runs `demo/smoke/smoke.mjs` (headless Playwright, the three steps above). Screenshots and timings are uploaded as the `demo-smoke` artifact.
