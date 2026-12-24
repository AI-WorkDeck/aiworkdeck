# Checkba Desktop (Electron)

## Dev

在一个终端启动前端：

```bash
cd frontend
npm run dev:h5
```

后端：桌面端启动时会自动拉起本机后端（端口 9696）。如需手动调试后端，也可以单独启动。

启动桌面端（会加载 `http://localhost:5173`）：

```bash
cd desktop
npm i
npm run dev
```

## Troubleshooting

- OCR 提示 `No handler registered for 'checkba:ocr-capture-screen'`：
  - 多半是桌面端未重启（主进程没加载新代码）。请先完全退出桌面端再重新 `npm run dev`。
  - 新版本已做 fallback（主进程 handler 缺失时会在 preload 里直接走 desktopCapturer）。

## Packaging（本地打包）

完整安装包由 CI（`.github/workflows/desktop-build.yml`）产出；本地打包需按序执行同样的步骤（以 mac Apple Silicon 为例——mac 仅支持 M 芯片，Intel 已放弃）：

```bash
# 0. 先装 desktop 依赖（electron-builder、Electron 运行时都在这里，干净机器必须先做；需要 Node >=22.12，CI 用 Node 24）
(cd desktop && npm ci)
# 1. 前端构建（含 LibreOffice 编辑器 bundle）
cd frontend && npm run build:h5 && npm run build:zetaoffice
# 2. LOWA 运行时 + CJK 字体离线烘焙
node desktop/scripts/fetch-lowa-assets.js
# 3. 后端 jar + 裁剪 JRE（需 JDK 21）
#    plugin-api 是独立工程，干净机器必须先装一次，否则后端编译报找不到 com.checkba:plugin-api
mvn -B -q -f backend/plugin-api/pom.xml install
mvn -B -q -DskipTests -Djavacpp.platform=macosx-arm64 -f backend/pom.xml package
node desktop/scripts/prepare-backend.js --jar backend/target/backend-0.0.1-SNAPSHOT.jar --out desktop/bundled/mac-arm64
# 4. CPython 运行时（只烙解释器；litviz 与四个 Python 服务的 runtime pack 共用它）
#    0.38.0 起 pptx / mineru / kokoro / asr 的依赖与源码不再进安装包，改由四个
#    native pack（<service 前缀>-runtime）按需下载，见 docs/NATIVE_PACK_DISTRIBUTION.md
node desktop/scripts/prepare-python-service.js --runtime-only 1 --out desktop/bundled/mac-arm64
# 出包（本地不签名）
cd desktop && CSC_IDENTITY_AUTO_DISCOVERY=false npx electron-builder --publish never
```

打包态由 ServiceManager（`main/services/`）统一拉起本地服务：Java 后端固定 9696，pptx / mineru / kokoro / asr 动态端口（`EXTERNAL_PPTX_SERVICE_BASE_URL` 注入后端、`MINERU_LOCAL_URL` 注入 pptx、`EXTERNAL_TTS_LOCAL_BASE_URL` 注入后端、`EXTERNAL_ASR_LOCAL_BASE_URL` 注入后端）。四个服务都先判各自的 runtime pack 在不在场（`~/.aiworkdeck/packs/<service 前缀>-runtime/`，解析见 `main/services/pysvc-runtime.js` 的 `resolveServiceRoot`），没装就不启动；mineru / kokoro 还要再判模型已下载（落 `~/.aiworkdeck/models/{mineru,kokoro}/`），下完自动拉起；**asr 不设模型这道门**——「录音不出本机」开关的就绪探测必须能分清「服务没起」和「模型没下」，不起进程就只剩前一种结论。云端 MinerU 兜底默认关闭（`CHECKBA_MINERU_FORCE_CLOUD=1` 可放开）；kokoro / asr 运行时 `HF_HUB_OFFLINE=1` 零出网。数据落 `~/.aiworkdeck/`，日志落 `~/.aiworkdeck/logs/<service>.log`。

### Build for another brand

One command builds the whole app on this computer (Apple Silicon Mac, or Windows x64 in Git Bash) and checks that nothing
of the default brand is left. It needs Node.js 22.12, a JDK 21 and Maven; nothing tracked by git changes.

```bash
AWD_BRAND_DIR=/path/to/my-brand desktop/scripts/build-app.sh 0.98.0-mybrand.1
```

On GitHub, one small workflow in your fork calls `.github/workflows/brand-desktop.yml`; the example and the signing secrets
are at the top of that file. `node desktop/scripts/make-update-feed.mjs` turns the results of both platforms into the folder your server offers for
updates and downloads; its first lines show the call and how to make the signing key. It accepts only results that belong
together and says what does not fit: both platforms built from the same commit (a git clone, every change committed), the
same brand folder as now, a version higher than every published one, and no change that installed apps of the same X.Y
would miss. An update carries our backend code (`app.jar`), the web UI and the editor pages; anything else needs a higher X.Y.
To publish for one system only, add `--platforms win-x64` (or `mac-arm64`): users of the other system then get no update and
no download until a release has both again.

**Skills of the brand.** Put them into `skills/<id>/` of the brand folder, each with a `SKILL.md`; the folder
name must be the `name` in it. They are installed with the app next to ours. One with the id of a skill of ours stops the
build. A changed skill needs a new installer, that is a higher X.Y.

**The editor engine.** The build downloads it from our server (`LOWA_BASE_URL` in `.github/workflows/desktop-build.yml`). To
build without our server, keep a copy of both variants, the second one is for Windows:

```bash
for engine in 24.2.8-zh-r16 24.2.8-zh-r16-1g; do   # the version named in desktop-build.yml
  for f in soffice.js soffice.wasm soffice.data soffice.data.js.metadata; do
    curl -f --create-dirs -o "engine/$engine/$f" "https://www.aiworkdeck.com/lowa-engine/$engine/$f"
  done
done
```

Then set `LOWA_BASE_URL` to the folder without `-1g`, for every system: `/absolute/path/engine/24.2.8-zh-r16`, or its address
on your own server (`engine_url` in the workflow). Keep the folder names, they say which engine it is. The build record holds
that name, not the address.
The Windows installer itself speaks Simplified Chinese on a Simplified Chinese system and English everywhere else; its
terms and privacy links open the pages of the brand's default site in that site's main language.
A brand without installer pictures gets them drawn (needs Chrome, and ImageMagick on Windows).

### Clean Enterprise Build（dev-board#1941）

一个开关把第三方 AGPL/GPL 的侧车从这一版里拿掉，供大所法务采购：`AWD_BUILD_PROFILE=clean`。

- **CI**：Actions 手动运行 Desktop Build，`build_profile = clean`。后端 jar 带 `-Dawd.clean=true`（不含 MySQL 驱动），`electron-builder.config.cjs` 把档位写进安装包的 `resources/brand.json`。
- **本地**：`mvn -Dawd.clean=true ... package`，出包时设 `AWD_BUILD_PROFILE=clean`；`prepare-python-service.js` 在该变量下拒绝 `pptx-service` / `kokoro-service`。
- **拿掉什么**：`pptx-service`（AGPL，含 PyMuPDF）与 `kokoro-service`（GPL 的 phonemizer-fork、espeak-ng）。清单只有一份事实来源 `legal/licence-policy.json` 的 `profiles.clean.excludeServices`，`main/services/build-profile.js`、`BuildProfile.java` 与许可闸各有一份镜像，测试守着一致。
- **用户看到什么**：这两个组件不出现在「可选组件」里、不下载、不启动；AI 的 PPT 生成、配图素材、PDF 版式转 Word、语音合成不再下发给模型（pptx_* 与图片素材工具整组隐藏），设置 → 组件管理里以「本版本不含」只读卡片说明；本地扫描件 OCR 保留，由后端直连 mineru-service（`EXTERNAL_MINERU_SERVICE_BASE_URL`）。凡是用到这两个组件的入口都说「本版本不含」，不弹下载、不说「稍后重试」：右键「导出 Word（保留版式）」对有文字层的 PDF 直接提示本版本不含（不再悄悄存成纯文字版），`pdf_to_word` 只提供需用户同意的结构级转换（#2217）。朗读面板改用操作系统自带的本机语音（Web Speech API，只列 `localService` 音色，不出网），只能播放、不能导出音频；系统没有本机音色时显示「本版本不含」，不出现下载按钮。
- **更新**：clean 安装包不查标准版的公网更新源（它发的是标准版，装上去会把拿掉的侧车换回来），只认打包时写进 `resources/brand.json` 的自有更新源（CI 默认 `https://www.aiworkdeck.com/update/desktop-clean/manifest.json`，可用仓库变量 `CLEAN_UPDATE_MANIFEST_URL` 改）和可选公钥（仓库变量 `CLEAN_UPDATE_PUBKEY`，Ed25519 SPKI base64）；没有就不更新，一次请求都不发。签名清单必须写 `"profile": "clean"`，标准版清单（无 profile）洁净版不收，反之亦然。排障仍可用 `CHECKBA_UPDATE_MANIFEST_URL` 显式覆盖。
- **许可闸**：`node scripts/licence-gate/licence-gate.mjs --profile clean ...`，见 `legal/THIRD-PARTY-COMPONENTS.md`。

## Notes

### 文档引擎内存复测（dev-board#721）

8 GiB 及以下设备保留第一套引擎预热，但有文档实例后不再补一套空白引擎。
最近两份文档按原保存保护规则保活，分屏中的活动文档和保存失败的文档不强制卸载。
旧壳未提供物理内存时使用同一保守策略；大内存设备沿用现有预热策略。

隔离实验使用合成文档，不读用户项目，也不启动后端或上传报告。先准备本树
`frontend/dist/zetaoffice`（含 LOWA 引擎和字体），再从 `desktop/` 运行：

```bash
npx electron scripts/measure-editor-memory.js
```

也可用环境变量 `AWD_EDITOR_DIR` 指向安装版的 `resources/frontend/dist/zetaoffice`；
`AWD_MEMORY_OUTPUT` 指定 JSON 报告路径（默认系统临时目录）。Windows PowerShell 示例：

```powershell
$env:AWD_EDITOR_DIR = 'C:\\path\\to\\AI WorkDeck\\resources\\frontend\\dist\\zetaoffice'
$env:AWD_MEMORY_OUTPUT = "$env:TEMP\\awd-editor-memory.json"
npx electron scripts/measure-editor-memory.js
```

实验依次记录一套引擎、两套引擎、销毁备用引擎和全部关闭后的进程工作集；随后验证
剩余引擎的插入、DOCX 导出和重开内容。它衡量引擎固定成本，不代表整套应用占用，
也不代替实际 UI 的预热/保活测试。工作集加总含共享页，macOS 压缩内存会影响读数，
不可直接换算成 Windows 任务管理器百分比。Windows 报告另含 Electron 提供的 privateBytes。

引擎瘦身的基线用 `npx electron scripts/bench-lowa.js`（dev-board#1939）：每轮新开内存会话冷启动引擎，
记 `bootMs`（到执行器就绪）、`openMs`（打开 `fixtures/contracts/bench-contract.docx`，三次取中位数）与
引擎渲染进程工作集，输出 JSON（`AWD_BENCH_OUTPUT`），对照 `scripts/lowa-bench-baseline.json`
超过 `warnRatio` 只告警不失败。窗口全程隐藏；CI 由 `.github/workflows/lowa-bench.yml` 每晚或手动跑并存档。

- 开发模式下，Electron 会加载 Vite Dev Server（保留你的前端热更新体验）。
- 生产模式下，会加载 `frontend` 的构建产物。
- 单元测试：`npm test`（node:test，覆盖 ServiceManager）。

