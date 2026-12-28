<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# Getting started

> Originally contributed by @AzazelSensei in #730; refreshed 2026-09-29; quickstart added 2026-11.

This is the from-source path for contributors and self-hosters. If you only want to try the product, download a [desktop release](https://github.com/AI-WorkDeck/aiworkdeck/releases/latest) instead; it bundles the backend, a JRE, and a local database, so none of the prerequisites below are needed.

## Run the local demo / 本地一键演示

You need **Docker with Compose v2 running**, **JDK 21**, **Node.js with npm** (22+ recommended), and installed **Chrome or Edge** (Chromium is also supported on Linux). **Maven 3** is only needed when building the backend locally (for example from a GitHub clone, with `AWD_NO_PREBUILT=1`, or if prebuilt download/verification falls back to a local build). No model key or manual sign-in is needed. A missing tool, a JDK other than 21, or a busy port stops the command before startup. An older Node.js only prints a warning and the command continues; it is not checked further. Installing prerequisites is not part of the measured run.

### 中国大陆（推荐：北京 OSS 固定版本源码包 + 默认预构建后端）

> **占位符替换说明**：下方命令中的 `<VERSION_PLACEHOLDER>`、`<SHA12_PLACEHOLDER>` 与 `<SRC_TARBALL_SHA256_PLACEHOLDER>` 为发布前占位符。**合并本改动并由 CI 产出对应提交的产物后，由交付负责人手动上传至北京 OSS 公开桶 `awd-gf-demo-image`（目录 `demo/quickstart/sha-<sha12>/`），再将本节占位符替换为实际版本号、12 位提交号与源码包 SHA256。**

请按固定版本下载源码包并校验 SHA256，无需设置任何环境变量即可默认使用同提交的预构建后端（支持 macOS Apple Silicon / Intel、Linux x86_64 / arm64）：

```bash
# 固定版本：<VERSION_PLACEHOLDER>（提交：<SHA12_PLACEHOLDER>；由交付负责人合并上传后替换）
SRC_URL="https://awd-gf-demo-image.oss-cn-beijing.aliyuncs.com/demo/quickstart/sha-<SHA12_PLACEHOLDER>/aiworkdeck-quickstart-src-<SHA12_PLACEHOLDER>.tar.gz"
SRC_SHA256="<SRC_TARBALL_SHA256_PLACEHOLDER>"

curl -fL "$SRC_URL" -o "aiworkdeck-quickstart-src-<SHA12_PLACEHOLDER>.tar.gz"
# macOS 用 shasum -a 256，Linux 可用 sha256sum
printf '%s  %s\n' "$SRC_SHA256" "aiworkdeck-quickstart-src-<SHA12_PLACEHOLDER>.tar.gz" | shasum -a 256 -c -
tar -xzf "aiworkdeck-quickstart-src-<SHA12_PLACEHOLDER>.tar.gz"
cd "aiworkdeck-quickstart-<SHA12_PLACEHOLDER>"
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

**Timing measurement rule / 计时口径说明**：从敲下指南第一条命令（下载源码包或 `git clone`）起到首屏可用（工作台打开且四份演示文档可见），期间的下载、失败、重试、以及校验或下载失败后退回现场构建的时间**全部计入**。Measured from the moment the first documented command (downloading the source tarball or `git clone`) is invoked until the workbench first screen is usable with all four demo documents visible; all downloads, failures, retries, and any fallback to local Maven build are included.

**What this command shows, and what it cannot do.** It opens the workbench with a demo project and **read-only previews** of its four documents. **You cannot edit documents in it, by hand or with AI**: the quickstart does not install the browser document editor. The file preview says that no web editor was found and that only a preview is available for now. To edit, [download the desktop app](https://github.com/AI-WorkDeck/aiworkdeck/releases/latest). (Historical cold from-source baseline without prebuilt backend: about 6 to 10 minutes on one Apple-silicon Mac mini on a mainland China network with empty caches.)

**这条命令能看到什么、做不了什么。**打开后是工作台、一个演示项目和四份文档的**只读预览**。**这里不能编辑文档，手动和 AI 都不行**：一键演示不安装浏览器文档编辑器，预览页会提示「未找到网页编辑器，现在只能预览」。要编辑请[下载桌面版](https://github.com/AI-WorkDeck/aiworkdeck/releases/latest)。（历史无预构建冷构建基线：一台 Apple 芯片 Mac mini、中国大陆网络、空缓存下约 6 到 10 分钟。）

One command does the rest:

1. starts PostgreSQL (pgvector) in Docker on `127.0.0.1:55432` ([`docker-compose.dev.yml`](../docker-compose.dev.yml));
2. resolves and SHA256-verifies the commit-matched prebuilt backend jar by default (falling back to a local Maven build on mismatch/failure or when no manifest is present), and starts it on `127.0.0.1:9696` with the `dev` profile: authenticated server sessions, **mock AI on**;
3. creates a demo project, 「演示案件：买卖合同纠纷」, with four fictional case documents ([`fixtures/evidence-demo-1076`](../fixtures/evidence-demo-1076));
4. installs frontend dependencies, starts the H5 dev server on `http://localhost:5173`, creates or reuses an isolated account, and signs into the demo automatically in an owned browser profile through a private debugging pipe. Chromium sandbox and web security stay enabled.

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
