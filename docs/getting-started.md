<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# Getting started

> Originally contributed by @AzazelSensei in #730; refreshed 2026-09-29; quickstart added 2026-11.

This is the from-source path for contributors and self-hosters. If you only want to try the product, download a [desktop release](https://github.com/AI-WorkDeck/aiworkdeck/releases/latest) instead; it bundles the backend, a JRE, and a local database, so none of the prerequisites below are needed.

## Run the local demo / 本地一键演示

You need **Docker with Compose v2 running**, **JDK 21**, **Node.js with npm** (22+ recommended), and installed **Chrome or Edge** (Chromium is also supported on Linux). **Maven 3** is only needed when building the backend locally (for example from a GitHub clone, with `AWD_NO_PREBUILT=1`, or if prebuilt download/verification falls back to a local build). No model key or manual sign-in is needed. A missing tool, a JDK other than 21, or a busy port stops the command before startup. An older Node.js only prints a warning and the command continues; it is not checked further. Installing prerequisites is not part of the measured run.

### 中国大陆（推荐：北京 OSS 固定版本源码包 + 默认预构建后端）

> 下面固定的是 `master` 提交 `e1c7e54f4ce3`（0.100.0 开发版，2026-12-29）的源码包，由 CI 在同一提交构建，存放在北京 OSS 公开桶 `awd-gf-demo-image` 的 `demo/quickstart/sha-e1c7e54f4ce3/` 目录。

请按固定版本下载源码包并校验 SHA256，无需设置任何环境变量即可默认使用同提交的预构建后端（支持 macOS Apple Silicon / Intel、Linux x86_64 / arm64）：

```bash
# 固定版本：master e1c7e54f4ce3（0.100.0 开发版）
SRC_URL="https://awd-gf-demo-image.oss-cn-beijing.aliyuncs.com/demo/quickstart/sha-e1c7e54f4ce3/aiworkdeck-quickstart-src-e1c7e54f4ce3.tar.gz"
SRC_SHA256="c910333f97db4466549461db907f5ccd84c24e4ca83de6c89427f3b6b9a31aae"

curl -fL "$SRC_URL" -o "aiworkdeck-quickstart-src-e1c7e54f4ce3.tar.gz"
# macOS 用 shasum -a 256，Linux 可用 sha256sum
printf '%s  %s\n' "$SRC_SHA256" "aiworkdeck-quickstart-src-e1c7e54f4ce3.tar.gz" | shasum -a 256 -c -
tar -xzf "aiworkdeck-quickstart-src-e1c7e54f4ce3.tar.gz"
cd "aiworkdeck-quickstart-e1c7e54f4ce3"
./scripts/quickstart.sh
```

**校验与安全回退机制（信任链）**：

- 上面你在 GitHub 本指南核对的是**源码包整体 SHA256**；源码包内带有 CI 在同一提交生成的 `scripts/quickstart/prebuilt-backend.manifest.json` 与 `scripts/quickstart/source-commit.txt`，其中锁定了当前提交号以及四个平台后端 fat jar 的 SHA256 与字节数。
- `./scripts/quickstart.sh` **默认开启预构建**，脚本不信任 OSS 同桶里的 `.sha256` 文件，而是先核对清单提交号与当前源码提交号完全一致，再下载对应平台的后端 jar 并流式校验 SHA256 与字节数。
- **Fail-closed**：提交号不符、下载失败或校验失败时，脚本**绝不启动下载来的 jar**（当场删除临时文件），并自动退回本地 Maven 现场构建。排错需要强制现场构建时，可设 `AWD_NO_PREBUILT=1`。

### Other regions (GitHub clone) / 其他地区（GitHub 克隆）

```bash
# Pin to a specific release tag rather than moving master (--branch takes a tag or branch name, not a commit SHA)
# <VERSION_PLACEHOLDER> is replaced with the release tag by the delivery lead after merge
git clone --depth 1 --branch <VERSION_PLACEHOLDER> https://github.com/AI-WorkDeck/aiworkdeck.git
cd aiworkdeck
./scripts/quickstart.sh
```

A raw GitHub clone does not include the build-time prebuilt manifest, so `./scripts/quickstart.sh` builds the backend locally with Maven 3. **If the clone fails** (timeout, `502`, or `HTTP2 framing layer`), run the same command again or try `git -c http.version=HTTP/1.1 clone --depth 1 --branch <VERSION_PLACEHOLDER> https://github.com/AI-WorkDeck/aiworkdeck.git`. If `quickstart.sh` itself stops on a download error, run it again as well.

**Timing measurement rule / 计时口径说明**：从敲下指南第一条命令（下载源码包或 `git clone`）起，到**三项核心演示全部完成**——① AI 修订逐条接受与拒绝、② 依据跳到原句、③ 草稿合并——期间的下载、安装、失败、重试以及校验/下载失败后退回现场构建的时间**全部计入**。Measured from the moment the first documented command (downloading the source tarball or `git clone`) is invoked until all three core walkthrough tasks are completed — (1) accepting and rejecting AI tracked changes one by one, (2) jumping from an evidence link to the original quoted sentence, and (3) merging the alternative draft; all downloads, setup, failures, retries, and any fallback to local Maven build are included.

**Browser document editor enabled by default, and degraded preview fallback.** `./scripts/quickstart.sh` installs the browser document editor (LibreOffice WASM / LOWA) by default without setting any environment variables: it builds the `zetaoffice` wrapper page, downloads and SHA256-verifies the pinned engine and open-source fonts strictly against repository manifests (`demo/lowa-engine.sha256.json` and `desktop/scripts/fetch-lowa-assets.js`, never trusting `.sha256` files next to a download; the engine comes from `www.aiworkdeck.com`, then `www.workdeck.ai`, and the fonts from jsDelivr and GitHub, or from your own copy if `LOWA_FONT_BASE` is set), serves `/zetaoffice/` with `COOP/COEP` and Brotli replay on a loopback-only (`127.0.0.1`) dev server, and proxies only `/api` and `/git` same-origin to the local backend (unauthenticated calls still return `401`/`403` and cross-origin requests are denied). If the engine/fonts cannot be fetched, fail SHA256 verification, or the wrapper build fails, the script deletes any unverified engine files and **still starts the demo in read-only preview mode**: both the terminal and the page state **"Editor could not be installed. Preview only for now."** and unverified engine files are never loaded. Set `AWD_NO_EDITOR=1` to disable editor setup for troubleshooting.

**浏览器文档编辑器默认装上，校验失败自动降级为预览。** `./scripts/quickstart.sh` **默认安装浏览器文档编辑器**（无需设置任何环境变量）：自动构建 `zetaoffice` 包装页，按仓库固定清单（`demo/lowa-engine.sha256.json` 与 `desktop/scripts/fetch-lowa-assets.js`，不信任下载源旁边的 `.sha256`）下载并校验引擎（官网 `www.aiworkdeck.com`，取不到时用 `www.workdeck.ai`）与字体（上游 jsDelivr、GitHub；连不上时可用 `LOWA_FONT_BASE` 指定自己的副本），并在仅监听本机（`127.0.0.1`）的前端开发服上托管 `/zetaoffice/`（发 `COOP/COEP` 并按 `.encodings.json` 回放 `br`）且同源代理 `/api`、`/git` 到本机后端（未登录仍返回 `401`/`403`，跨站请求直接拒绝）。若下载失败、SHA256 校验不通过或包装页构建失败，脚本立即清除未校验文件并**照样启动演示**，终端与页面均明确说明「**编辑器没装上，现在只能预览**」，绝不加载未通过校验的引擎文件。排错需要跳过编辑器安装时可设 `AWD_NO_EDITOR=1`。

**Sample data disclosure / 预置示例说明。** The seeded demo project includes six fictional case documents, three pre-built tracked-change proposals signed `"AI WorkDeck"`, three pre-built evidence links on the report, and a diverging alternative Git draft on the contract. **These revisions, evidence links, and diverging draft are pre-built sample data (clearly badged as「示例」/ "Sample" on the page), not generated live by AI.** 演示项目中的 3 条修订建议、3 条依据链接与分叉草稿均为**预置示例**（页面顶部有可见「示例」标注），并非现场由 AI 生成，无需任何模型 Key 即可体验完整审阅、溯源跳转与草稿合并流程。（历史无预构建冷构建基线：一台 Apple 芯片 Mac mini、中国大陆网络、空缓存下约 6 到 10 分钟。）

One command does the rest:

1. starts PostgreSQL (pgvector) in Docker on `127.0.0.1:55432` ([`docker-compose.dev.yml`](../docker-compose.dev.yml));
2. resolves and SHA256-verifies the commit-matched prebuilt backend jar by default (falling back to a local Maven build on mismatch/failure or when no manifest is present), and starts it on `127.0.0.1:9696` with the `dev` profile: authenticated server sessions, **mock AI on**;
3. seeds the authenticated demo project (via `auth.mjs` and `X-Session-Id`) with six fictional sample documents, pre-built sample AI tracked changes, three sample evidence links, and a diverging Git draft branch ([`demo/seed/zh`](../demo/seed/zh));
4. installs frontend dependencies, builds and checksum-verifies the browser document editor by default (degrading to read-only preview on failure without loading unverified bytes), starts the loopback-only H5 dev server on `127.0.0.1:5173` with `/zetaoffice/` (`COOP/COEP` + `br` replay) and same-origin `/api` & `/git` proxy, creates or reuses an isolated account, and signs into the demo automatically in an owned browser profile through a private debugging pipe. Chromium sandbox and web security stay enabled.

**Database image and Docker Hub unreachable (mainland China).** The database image is referenced **by a pinned digest** everywhere: when the command looks for a local copy, when it pulls, and when Compose starts the container. `docker-compose.dev.yml` hard-codes the digest (`${AWD_DB_REPO:-pgvector/pgvector}@sha256:…`): the `AWD_DB_REPO` variable can only change the repository (for example a mirror), never the image content. A local `pgvector/pgvector:pg16` with different content is not used. If no local copy matches and the Docker Hub pull fails, the command says so and pulls the same digest from the `m.daocloud.io` mirror, then starts Compose with that mirror repository. If the mirror cannot provide that exact digest, the command stops. Set `AWD_DB_MIRROR` to another mirror repository, or to an empty value to disable the fallback (then a failed Docker Hub pull stops the command). 数据库镜像从查找、拉取到启动都按固定 digest 引用；国内网络连不上 Docker Hub 时脚本会自动改从镜像站按同一 digest 拉取。To do the same by hand (for example for self-hosting):

```bash
docker pull m.daocloud.io/docker.io/pgvector/pgvector@sha256:e6d8e5e37ceb25639628e11ca011b90ff6f2b7beb9c2698b2575f3b0038a4c30
AWD_DB_REPO=m.daocloud.io/docker.io/pgvector/pgvector docker compose -f docker-compose.dev.yml up -d
```

`m.daocloud.io` is a third-party public mirror (the one used in the 2026-12-22 test run); any mirror that serves the same digest works. The same applies to the database in [self-hosting](self-hosting.md) step 1.

The account and ordinary session live only in protected files under `.quickstart/` (directory mode 0700, credential files 0600). Reruns reuse the account and demo; they never reset an existing password or transfer another user's projects. The browser uses `.quickstart/browser`, never your default profile. Other browsers opening the URL must authenticate normally. Closing the launched browser, pressing Ctrl-C, or any failed step makes the command try to stop this run's processes, including their child processes; see the limits below. The old anonymous Docker demo is retired; existing demo volumes are preserved (authenticated replacement planned for 0.95.1, maintainer backlog dev-board 2447).

Stage timings are elapsed seconds since command start. The first run downloads Maven and npm dependencies, so it takes longer than later runs. A new checkout uses its own named database volume and a random database password; older developer/demo volumes are preserved. When the command exits for any reason (Ctrl-C, a failed step, or the browser closing), it tries to stop the processes it started (whole process groups: TERM, then KILL after at most 5 seconds) and stops, by container ID, the database container it started in this run; the named volume and its data are kept. Cleanup aims to finish in about 25 seconds, but it can take longer, for example close to a minute if Docker answers slowly while the database is still starting. If Docker does not respond, cleanup gives up, says the container may still be running, and prints the command to stop it yourself. Child processes that move themselves out of the process group they were started in are not stopped. Cleanup only checks that a recorded process group number still exists, so if the system has reused that number for an unrelated process group, those processes can be stopped too. If your terminal has `tostop` set (`stty tostop`), Maven writing to the terminal from the background is suspended (SIGTTOU) and the command keeps waiting; run `stty -tostop` first. A database container that was already running before the command started is never changed: if it runs the pinned image it is reused and left running; otherwise the command stops and tells you how to stop that container yourself. If the command cannot read the container state from Docker, it stops without touching any container. Logs, uploaded files, and the backend's isolated home directory are kept in `.quickstart/` (git-ignored), not in your desktop app's `~/.aiworkdeck`.

**Mock AI.** With the `dev` profile the chat uses a deterministic fake model (`MockChatModel`). In Agent mode it calls one read-only tool (`doc_list_project_files`), then answers with an excerpt of the result. In Ask mode it echoes your message. Each reply says it is a mock. This lets you work on the chat UI, tool calls, and SSE stream without a key. The mock only starts with the `dev` profile. If `ai.mock.enabled=true` is combined with `prod`, `cloud`, `case`, or `desktop`, the backend refuses to start. The mock cannot be selected in Settings.

| Variable | Effect |
|---|---|
| `AI_MOCK_ENABLED=false` | Use a real provider instead (configure it in Settings; cloud models require signing in) |
| `AWD_NO_PREBUILT=1` | Disable default prebuilt backend download for troubleshooting and force a local Maven build |
| `AWD_PREBUILT_FALLBACK=0` | Fail immediately instead of falling back to local Maven build if prebuilt verification/download fails |
| `AWD_NO_EDITOR=1` | Disable default browser document editor installation for troubleshooting (starts in read-only preview mode) |
| `AWD_SKIP_BUILD=1` | Reuse the existing backend jar |
| `AWD_NO_OPEN=1` | Developer diagnostics only: skip automatic browser entry (does not satisfy quickstart acceptance) |
| `AWD_HEADLESS=1 AWD_ACCEPTANCE=1` | Run the same authenticated browser flow hidden, verify all four demo documents rendered, then stop the owned processes |
| `AWD_DB_PORT=55432` | Host port for PostgreSQL |
| `AWD_DB_MIRROR` | Mirror repository used when the Docker Hub pull fails; empty disables the fallback |

The quickstart starts only the minimal stack. OCR (MinerU), PPT generation, speech, and other sidecars are not started, and features that depend on them report that the component is unavailable. To run the full contributor stack, use `restart-all.sh` below. For a server deployment, see [self-hosting](self-hosting.md).

## Full stack (sidecars and desktop shell)

> **Root `docker-compose.yml` is not a full stack / 根目录 compose 不是全栈.** It only starts the MinerU and PPTX sidecars; the backend, frontend, and PostgreSQL run on the host via `restart-all.sh`. See [docker-sidecars.md](docker-sidecars.md). Law-firm evaluators should start with [firm-eval-topology-a.md](firm-eval-topology-a.md) (desktop release, no prerequisites).

### Prerequisites

| Requirement | Version |
|---|---|
| Docker Desktop | Latest (MinerU and PPTX sidecars; the rest of the stack starts without it) |
| Java | JDK 21 (what CI builds with; the plugin SPI is compiled for 21). Newer JDKs such as 25 have crashed the Maven build on macOS. |
| Maven | 3.x |
| Node.js | 22+ |
| PostgreSQL | 14+ |
| npm | Use npm, not pnpm |

`restart-all.sh` is a bash script that relies on `lsof`; it is written for macOS and Linux.

### Run the stack

```bash
git clone https://github.com/AI-WorkDeck/aiworkdeck.git
cd aiworkdeck

cp backend/.env.example backend/.env.production
cp pptx-service/.env.example pptx-service/.env

# Create a PostgreSQL database named `checkba`
# (or point the backend env at your own database name)

chmod +x restart-all.sh
./restart-all.sh
```

The script starts the Docker sidecars, builds and starts the backend, starts the H5 dev server, and opens a dev Electron window.

| Service | URL |
|---|---|
| Frontend (H5 dev server) | http://localhost:5173 |
| Backend | http://localhost:9696 |
| PPTX service | http://localhost:5001 |
| MinerU service | http://localhost:8001 |

Running the parts one at a time:

| Part | Command | Notes |
|---|---|---|
| Backend | `cd backend && ./restart-backend.sh` | `mvn package -DskipTests`, then restarts the jar on 9696; log in `backend/app.log` |
| Frontend | `cd frontend && npm run dev:h5` | Port 5173. The end-to-end suites use a separate dev server on 5174 (`npx uni --port 5174`). |
| Desktop | `cd desktop && npm run dev` | Dev Electron window; reuses the backend already running on 9696 |

Text-to-speech is on-device (bundled Kokoro). `restart-all.sh` does not start the legacy EasyVoice container.

OpenRouter, Gemini, Qichacha, Tushare, PKULaw, Aliyun OCR/Tingwu, and object storage are optional. You can inspect the code and run the basic workbench without them.

## What you should see

The app opens straight into the workbench with a **Welcome** tab; there is no sign-in or unlock step at startup. You can create a project and open, edit, and save documents without an account. AI, paid Marketplace content, the team case library, and mobile sync ask you to sign in, in place, the first time you use them.

## Tests

- Backend: `cd backend && mvn -B test` (JDK 21).
- Frontend: `frontend/package.json` lists the suites (`npm run test:commands`, `npm run test:lowa-e2e`, `npm run test:app-e2e`, and others). The end-to-end suites need the backend on 9696 and a dev server on 5174.

## Contributing

1. Fork the repo, branch from `master`.
2. Read [CONTRIBUTING.md](../.github/CONTRIBUTING.md). Code PRs need a [CLA](../legal/CLA.md); the bot asks you to sign on the first PR.
3. Keep changes focused. Substantial API or plugin-SDK changes should start as an [RFC](../rfcs/0000-template.md).
4. New first-party source files carry the two-line SPDX header used across the repo (`SPDX-FileCopyrightText` plus `SPDX-License-Identifier: AGPL-3.0-or-later`); CI checks newly added files.
5. `docs/` is listed in `.gitignore`. To add a document there, use `git add -f`.
6. The app version has a single source: `desktop/package.json`. Do not bump versions in other files.

Useful first patches: setup notes for another OS, `.env` examples, plugin samples, tests around parsing / tool calls / frontend flows, bilingual docs.

See also [architecture](architecture.md) and the [plugin guide](plugin-guide.md).
