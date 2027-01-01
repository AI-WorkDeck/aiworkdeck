<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# 自托管：最小部署 / Self-hosting: minimal deployment

本页写的是在一台自己的 Linux 服务器上跑起 AI WorkDeck **主栈**（PostgreSQL + Java 后端 + H5 前端 + nginx）的最小做法。
不依赖任何托管平台，只用 Docker（数据库）、JDK 21、Node.js 和 nginx。
This page describes the smallest way to run the AI WorkDeck main stack on your own Linux server: PostgreSQL,
the Java backend, the H5 frontend, and nginx. It needs no hosting platform, only Docker (for the database), JDK 21,
Node.js, and nginx.

> - 完整部署（官网、云后端、案件库、手机中转、Office 加载项、备份、升级）见 [self-hosting.zh-CN.md](self-hosting.zh-CN.md)。
> - 只想本机体验或开发：用 [`scripts/quickstart.sh`](getting-started.md#run-the-local-demo--本地一键演示)，那是 dev profile（独立账号自动登录 + 模拟 AI），**不能**用于服务器。
> - 律师个人评估：用[桌面版](firm-eval-topology-a.md)，不需要服务器。
> - 浏览器里的文档编辑器（LOWA）可在自托管服务器上使用，但必须按下面第 3 步另外构建，并且**必须用 HTTPS 访问**。
> - For local trials or development use `scripts/quickstart.sh`. It runs the `dev` profile (automatic isolated-account sign-in, mock AI) and
>   **must not** run on a server. Individual lawyers evaluating the product should use the desktop app.

## 组成 / What runs

| 组件 Component | 运行方式 How | 监听 Listens on |
|---|---|---|
| PostgreSQL 16 + pgvector | `docker-compose.dev.yml` 或你自己的实例 | `127.0.0.1:55432`（或你的端口） |
| 后端 Backend | `java -jar`，默认 profile（服务器模式，需账号登录） | `127.0.0.1:9696` |
| 前端 Frontend | `npm run build:h5` 的静态文件，加编辑器（`build:zetaoffice` + LOWA 引擎），由 nginx 提供 | nginx `:443` |
| nginx | 反代 `/api/` 到后端，加 TLS 与 COOP/COEP 头 | `:443` |

OCR、PPT、语音等旁路服务不在最小栈里；需要时按 [docker-sidecars.md](docker-sidecars.md) 另起，只发布到回环。
OCR, PPT, and speech sidecars are not part of the minimal stack; see docker-sidecars.md if you need them.

## 步骤 / Steps

```bash
git clone https://github.com/AI-WorkDeck/aiworkdeck.git && cd aiworkdeck
# 服务器只跑发行标签，不跑 master（标签见 GitHub Releases，例如 v0.98.0）
# Run a release tag on a server, never master (tags are listed on GitHub Releases, e.g. v0.98.0)
git checkout v0.98.0

# 1. 数据库：改掉默认口令再起（只发布到 127.0.0.1）
export DB_PASSWORD='换成强口令'
docker compose -f docker-compose.dev.yml up -d --wait

# 2. 后端（JDK 21）
#    plugin-api 是独立工程，后端以普通依赖引用 com.checkba:plugin-api。干净机器的本机 Maven 仓库里没有它，
#    必须先装一次，否则下一条会报 "Could not find artifact com.checkba:plugin-api:1.4.0"。
mvn -B -q -f backend/plugin-api/pom.xml install
mvn -B -DskipTests -f backend/pom.xml package
cd backend
SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:55432/checkba \
DB_PASSWORD="$DB_PASSWORD" \
AI_SKILLS_BUILTIN_DIR="$PWD/skills" \
AI_PLUGINS_BUNDLED_DIR="$PWD/../official-plugins" \
  java -jar target/backend-*.jar
cd ..

# 3. 前端静态文件（同源部署，无需设置 VITE_API_BASE_URL）
cd frontend && npm ci && npm run build:h5 && npm run build:zetaoffice && cd ..
#    文档编辑器要的引擎（LOWA 运行时 + CJK 字体）不在仓库里，另外下载，落到 frontend/dist/zetaoffice/lowa/
node desktop/scripts/fetch-lowa-assets.js
#    站点目录布局：frontend/dist/build/h5/*  ->  nginx root（如 /opt/aiworkdeck/web/）
#                  frontend/dist/zetaoffice/* -> <root>/zetaoffice/
```

第 3 步里编辑器那两条（`build:zetaoffice`、`fetch-lowa-assets.js`）只在 `deploy/web/README.md` 里写过；少了它们，
少了它们编辑器没有可加载的引擎。
The editor needs two extra steps beyond `build:h5`: `npm run build:zetaoffice` and `node desktop/scripts/fetch-lowa-assets.js`
(downloads the LOWA engine and CJK fonts). Without them there is no engine for the editor to load.

**必须用 HTTPS。** 编辑器要求页面是跨源隔离的安全上下文（COOP/COEP 头加 HTTPS，`localhost` 除外）。用普通 HTTP 访问服务器地址时，
编辑器会一直停在加载界面（2026-12-22 实测）。证书部署好之后再验收，不要用 `http://服务器IP` 判断编辑器是否可用。
**HTTPS is required.** The editor needs a cross-origin-isolated secure context. Over plain HTTP (except `localhost`) it
stays on the loading screen (observed 2026-12-22).

4. nginx 配置以 [`deploy/web/nginx.conf.example`](../deploy/web/nginx.conf.example) 为模板，改域名和证书。
   它把 `/api/` 和表格分享页（`/share/tabular/`、`/tabular-share/`）反代到 `127.0.0.1:9696`，并加上编辑器需要的 COOP/COEP 头。
   Use `deploy/web/nginx.conf.example` as the nginx template; it proxies `/api/` and shared tables (`/share/tabular/`, `/tabular-share/`) to the backend and adds COOP/COEP headers.
5. 生产上建议用 systemd 托管后端进程（参考 `deploy/cloud/aiworkdeck-cloud.service` 的写法，按需改路径与环境变量）。
   Run the backend under systemd; `deploy/cloud/aiworkdeck-cloud.service` is a starting point.

后端默认从当前目录读写 `data/`（上传文件）、`skills/`、`plugins/`，所以第 2 步在 `backend/` 目录里启动；
也可以用 `STORAGE_LOCAL_ROOT_PATH`、`AI_PLUGINS_DIR` 指到别处。
The backend reads and writes `data/`, `skills/`, and `plugins/` relative to its working directory, so start it from
`backend/`, or point `STORAGE_LOCAL_ROOT_PATH` / `AI_PLUGINS_DIR` elsewhere.

`AI_PLUGINS_BUNDLED_DIR` 指向随版本发布的内置插件目录（仓库的 `official-plugins/`），后端启动时把其中的内置插件
（含表格化审阅）装进 `plugins/`；不设则浏览器用户看不到这些插件。升级时连同这个目录一起更新。
`AI_PLUGINS_BUNDLED_DIR` points at the bundled plugins shipped with the release (the repo's `official-plugins/`). On start
the backend installs them into `plugins/` (tabular review included); without it, browser users do not get them. Update
this folder together with the backend.

## 换成你的品牌 / Your own brand

产品名、公司、地址、公钥、颜色、图标、邮件都来自一个品牌目录。做法见 [`brand/README.md`](../brand/README.md)；不要改仓库里的其他文件，
这样升级就是一次快进。在上面每一步构建之前设好 `AWD_BRAND_DIR`（绝对路径），后端要用 `clean` 重新构建：
Names, company, addresses, keys, colours, icons and emails come from one brand folder; see `brand/README.md`. Change no other
file in the repo, and an update stays a fast-forward. Set `AWD_BRAND_DIR` (absolute path) before every build step above, and
build the backend with `clean`:

```bash
export AWD_BRAND_DIR=/path/to/your-brand
node brand/tools/validate.mjs --release "$AWD_BRAND_DIR"        # 缺什么、写在哪里，都会列出来 / lists what is missing and where
mvn -B -q -f backend/plugin-api/pom.xml install
mvn -B -DskipTests -f backend/pom.xml clean package
node brand/tools/check-output.mjs --brand "$AWD_BRAND_DIR" backend/target/backend-*.jar   # 必须是 0 / must find 0 values
```

- 品牌在构建时写进 jar，运行时改不了。服务器上原有的环境变量（`SMS_SIGN_NAME`、`MAIL_FROM_NAME`、`AI_ACCOUNT_BASE_URL` 等）仍然优先。
  The brand is fixed in the jar. Environment variables such as `SMS_SIGN_NAME`, `MAIL_FROM_NAME` or `AI_ACCOUNT_BASE_URL` still win.
- 桌面端用 `AI_ACCOUNT_BASE_URL` 指到品牌文件里没写的服务器时，手机同步、案件库、反馈、统计和各目录没单独设地址的都会关闭，不会去连官方服务器。
  A desktop app whose `AI_ACCOUNT_BASE_URL` is a server that your brand does not name turns off mobile sync, the case library, feedback,
  statistics and the catalogues unless you set their addresses too. It never falls back to the official servers.
- 套餐、充值、解锁和付费插件的价格写在品牌目录的 `pricing.json`。没有这个文件就什么都不卖：后端不建单，剪贴板和文件缓存区的免费额度也不执行。
  Plans, top-ups, unlocks and paid plugins are sold only when `pricing.json` of your brand names a price. Without that file the
  backend makes no order, and the free limits of the clipboard and the file stage do not apply.
- 自己设计验证码邮件：把 `sign-in-code.zh-CN.html` 等放进品牌目录的 `templates/email/`，文件名与变量见
  [`brand/templates.md`](../brand/templates.md)。不放就用内置的纯文本邮件。
  To design the code emails yourself, put the files named in `brand/templates.md` into `templates/email/` of your brand folder.
- `AI_PLUGINS_BUNDLED_DIR` 和 `AI_SKILLS_BUILTIN_DIR` 照旧指向仓库目录，后端会把随包插件和技能里的名称换成你的；用户自己写的技能和插件不会被改。
  Keep pointing `AI_PLUGINS_BUNDLED_DIR` and `AI_SKILLS_BUILTIN_DIR` at the repo; the backend fills your names into the plugins and
  skills that come with it. Skills and plugins of your users are never changed.
- 自己签名的插件市场：`official-plugins/*/build.sh` 会按 `AWD_BRAND_DIR` 打出写好名称的 zip。
  没有律所门户（`firmPortals`）的品牌打不出 `aifirm-partner`，会提示要写哪一项。
  For your own marketplace, `official-plugins/*/build.sh` writes your names into the zip. `aifirm-partner` needs a firm portal
  (`firmPortals`); without one the build stops and says so.
- npm 包 `@aiworkdeck/mcp-stdio-bridge` 只属于 AI WorkDeck，不要改名重发；你的桌面端自带一份会读你的名称与端口的桥。
  The npm package `@aiworkdeck/mcp-stdio-bridge` belongs to AI WorkDeck only. Your desktop app brings its own bridge with your
  name and port.

## 首次登录与 AI / First sign-in and AI

- 默认 profile 是服务器模式：首次启动会建一个 `admin` 账号，**随机初始口令只在启动日志里出现一次**，取走后立即改密，
  再给同事开账号（见 [`deploy/web/README.md`](../deploy/web/README.md)）。
  The default profile runs in server mode. On first start it creates an `admin` account and prints a random initial
  password once in the startup log. Change it right away.
- AI 在设置页里配置供应商。自备模型接口（bring-your-own-key）这条路在服务器上**不需要**登录 AI WorkDeck 账户，
  只需要你自己服务器的用户账号。注意：这一点 2026-12-22 的实测只用**模拟模型**验证过（走通了自备接口的调用链），
  没有用真实的模型供应商和真实密钥测过；用平台提供的模型通道、计费或账户额度仍然要登录 AI WorkDeck 账户。
  服务器上不要开 `ai.mock.enabled`：它只允许 dev profile，与 prod/cloud/case/desktop 同开时后端拒绝启动。
  没配任何模型时，AI 只回「没成功，请重试」，不会提示去配置——先到设置页配好供应商。
  Configure the AI provider in Settings. The bring-your-own-key path does **not** require signing in to an AI WorkDeck
  account on your server, only a user account on your own server. Caveat: this was verified on 2026-12-22 with the mock
  model only (it exercises the bring-your-own-key call path), not with a real provider and real key. Platform-provided
  model channels and billing still need an AI WorkDeck account. Do not enable the mock model on a server; it is
  restricted to the `dev` profile. With no model configured the AI only says "it did not succeed, retry", without
  pointing to Settings.

## 升级 / Updating

新版本发布后（尤其是说明里有安全修复时），切到新的发行标签，重新构建并重启后端，再更新前端静态文件和 `official-plugins/`：
When a new version is released (especially one whose notes list a security fix), switch to the new release tag, rebuild
and restart the backend, then update the frontend files and `official-plugins/`:

```bash
git fetch --tags && git checkout v0.98.0   # 换成最新的发行标签 / use the latest release tag
mvn -B -DskipTests -f backend/pom.xml package   # 然后按第 2 步重启后端 / then restart the backend as in step 2
cd frontend && npm ci && npm run build:h5 && cd ..   # 再拷到 nginx 站点目录 / copy to the nginx site folder again
```

数据库结构由后端启动时自动升级，升级前先备份数据库和 `data/`。
The backend upgrades the database schema on start; back up the database and `data/` first.

## 安全底线 / Security baseline

- 后端只监听 `127.0.0.1`（`server.address` 默认值），对外只经 nginx + TLS。
- 数据库、旁路服务端口只发布到回环，不对公网开放。
- 第三方出站（模型供应商、企查查、法宝等）只有在你配置了对应凭据后才会发生，范围见 [`legal/PRIVACY.md`](../legal/PRIVACY.md)。
- The backend listens on `127.0.0.1` only; expose it through nginx with TLS. Keep database and sidecar ports on loopback.
  Third-party calls happen only for services you configure; see `legal/PRIVACY.md`.
