<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# 5-minute local demo

One command starts the AI WorkDeck workbench in your browser with a fictional case already loaded. No account, no PostgreSQL, no model key. You will: (1) accept and reject an AI redline written as tracked changes in a DOCX, (2) click a citation and land on the source passage, (3) adopt a second version of a contract and see the Git merge.

The case is a synthetic US-Asia equipment supply dispute (Harborview Components Inc. v. Meridian Sensors Pte. Ltd.): all names, companies and amounts are fictional. A Chinese version of the case ([`fixtures/evidence-demo-1076`](../fixtures/evidence-demo-1076)) is selectable with `DEMO_LANG=zh`, for example `DEMO_LANG=zh docker compose -f demo/compose.yml up --build`. The UI follows your browser language.

## Start it

**Fastest path (prebuilt image):**

```bash
docker run --rm -p 127.0.0.1:8080:8080 ghcr.io/ai-workdeck/aiworkdeck-demo:latest
```

For the Chinese demo case, pass `-e DEMO_LANG=zh`.

The prebuilt image is built natively for linux/amd64 and linux/arm64 (Apple silicon), and Docker pulls the one that matches your machine. In mainland China, where ghcr.io is very slow, download the same image from our Beijing mirror instead: see [In mainland China](#in-mainland-china).

**Or build locally from source:**

```bash
git clone https://github.com/AI-WorkDeck/aiworkdeck.git
cd aiworkdeck
docker compose -f demo/compose.yml up --build
```

When the log says `AI WorkDeck demo is ready`, open <http://localhost:8080> and then the project "Demo matter: equipment supply dispute" (the log prints a direct link). The first build downloads Maven and npm dependencies and a ~65 MB editor engine plus its fonts (checksum-verified; tried first from our Beijing mirror, then the pinned host and the intl mirror); later starts take about a minute.

Without Docker: `./demo/run.sh` (JDK 21, Maven, Node 20+; everything stays in `demo/.run/`, never in `~/.aiworkdeck`). `PORT=8081 ./demo/run.sh` changes the port.

Reset to the original state: `docker compose -f demo/compose.yml down -v`.

### In mainland China

**Fastest path: the prebuilt image from our Beijing mirror.** It is the same image as on ghcr.io, saved with `docker save` by the same CI run, about 750 MB. Pick `arm64` for a Mac with Apple silicon, `amd64` for an Intel Mac, Windows or most Linux machines. In a macOS or Linux terminal (on Windows: WSL or Git Bash, with `sha256sum -c`):

```bash
ARCH=arm64   # or amd64
curl -fLO https://awd-demo-image.oss-cn-beijing.aliyuncs.com/demo/image/latest/aiworkdeck-demo-$ARCH.tar.gz
curl -fLO https://awd-demo-image.oss-cn-beijing.aliyuncs.com/demo/image/latest/aiworkdeck-demo-$ARCH.tar.gz.sha256
shasum -a 256 -c aiworkdeck-demo-$ARCH.tar.gz.sha256   # Linux: sha256sum -c
docker load -i aiworkdeck-demo-$ARCH.tar.gz
docker run --rm -p 127.0.0.1:8080:8080 aiworkdeck-demo:local
```

For the Chinese demo case, add `-e DEMO_LANG=zh` before the image name. No Docker Hub, GitHub or registry mirror is involved. `docker load` needs no network.

**Or build locally** (if you change the source, or the mirror is unavailable):

Measured on a mainland home line (December 2026, Apple silicon Mac, empty Docker caches): the first `docker compose -f demo/compose.yml up --build` took **about 17 minutes**; a rebuild with warm caches was ready in 16 seconds. The editor engine and fonts come from our Beijing mirror (5 seconds). The time goes to downloading the base images from Docker Hub (about 8 minutes) and Maven dependencies (about 8 minutes). The prebuilt image on ghcr.io is not a shortcut there: on the same line it downloaded at about 17 KB/s (December 2026), which is hours for the whole image, so use the Beijing mirror above or build locally.

What you need:

- Docker Hub: add a registry mirror. Without one, the base images did not download at all on our line. In Docker Desktop open **Settings › Docker Engine**, add a `registry-mirrors` line to the JSON, then click **Apply & restart**:

  ```json
  "registry-mirrors": ["https://docker.m.daocloud.io"]
  ```

  Any Docker Hub mirror you trust works; the one above is a third-party public mirror, not run by us.
- Maven and npm: build with `DEMO_MIRROR=cn docker compose -f demo/compose.yml up --build` (or `DEMO_MIRROR=cn ./demo/run.sh`). Maven then downloads through the Aliyun public mirror and npm through npmmirror. On our line this cut the first build from about 17 to about 10 minutes (Maven 8 to 4.5 minutes, `npm ci` 82 to 7 seconds); what remains is mostly the base images from Docker Hub.
- Source: the ZIP (**Code › Download ZIP**, ~90 MB) is more reliable than a full `git clone`, which stalled on our line.

On a Mac with Apple silicon, if Docker Desktop stays at "Starting the Docker Engine…" on its first launch, it is waiting to install Rosetta. Either accept the macOS prompt or turn off **Settings › General › Use Rosetta for x86_64/amd64 emulation**. The demo image itself (prebuilt arm64 or built locally) is native arm64 and does not need Rosetta.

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

`.github/workflows/demo.yml` builds the image natively on an amd64 and an arm64 runner, waits for health and runs `demo/smoke/smoke.mjs` on each (headless Playwright, the three steps above, English then Chinese seed). It runs on PRs touching `demo/**`, on master, weekly, and on demand. Each architecture uploads `demo-smoke-<arch>` (screenshots, timings, browser console, container and backend logs) and `demo-image-<arch>` (the `docker load` tarball). On master the two smoke-tested images are published as one multi-arch tag (`latest` and `sha-<commit>`); their tarballs are then copied to the Beijing mirror. If you bump the engine pin in `desktop-build.yml`, regenerate `demo/lowa-engine.sha256.json` (`node demo/tools/fetch-lowa.mjs --print-pins`).
