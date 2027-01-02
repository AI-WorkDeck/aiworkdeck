---
name: eng-infra
description: 工程基建领域。任务涉及构建、发版、CI workflow、签名公证、测试体系（lowa-e2e/app-e2e/desktop-e2e/mvn test）、本地开发启动、Docker 附属服务时，先读本文档再动代码。
---

# 工程基建 领域地图

## 先读哪份参考文件（索引与各文件的红线）

本文件只留每个任务都用得上的内容：启动零外部请求、CI 工作流、发版硬步骤、测试命令总表、端口、本地启动、部署、隔离实例、通用地雷与验证命令。单个机制的说明在 `.claude/agents/ref/eng-infra/` 下，**动手前先打开对应的那一份**（跨主题就开两三份，不必全读）。

- 别处写「见 eng-infra.md 某一节」或发版链路的某一步而这里没有时，用小节名、步骤编号或卡号搜：`grep -rnE "^6\.5\. |关键词" .claude/agents/ref/eng-infra/`。发版链路的编号沿用原号，留在本文件的是 0、0.2、1-4、4.5-4.8、5；0.1、0.3 → `app-update.md`；4.1-4.3 → `signing.md`；4.3.1、4.3.2 → `build-scripts.md`；4.4、6、6.6 → `mac-dmg.md`；6.5-6.5.2、6.5.4-6.5.8 → `windows-installer.md`；6.5.3 → `frontend-build.md`；6.7 → `installer-slimming.md`；6.8 → `packs-and-models.md`。标「（节选）」的是同一节拆开的一部分。
- **新功能的说明写进对应的参考文件**，不写进本文件；新增一条红线时，在下面那份文件的条目里用一句话点名。
- 参考文件不带 frontmatter（带 `name:` 会被当成 agent 加载）。本文件的大小由 `scripts/check-readme-links.mjs` 限制。
- `brand.md`：桌面壳、安装包美术、更新清单从品牌目录 `brand/` 取值。红线：`package.json` 的 `build` 里数组会整个替换被继承文件的数组；不加顶层 `productName`；用户内容不进 `t()`；别的品牌的更新清单一律拒绝；换标版本号只认 `X.Y.Z-<品牌>.<n>`。

**桌面壳与本地后端**

- `webrtc-ports.md`：启动不在网卡上开端口、macOS 防火墙弹窗、preload 与 WebRTC 策略。红线：两个 preload 在子框架里删完构造器就 `return`，桥只给主框架；两份主世界脚本一字不差；不许为此收紧插件 CSP 或 sandbox。
- `backend-process.md`：启动令牌、绑定就绪、运行期自检与重启，`quickstart.sh` 与预编译后端。红线：预编译后端的提交、校验和或大小对不上就回落本地 Maven 构建，绝不启动未校验的 jar；主进程调本地后端必须带 `X-AWD-Local-Token`；被占用的监听端口绝不复用或关闭；绑定就绪前不做健康探测；端口分配后固定；只有本壳自己的 child 才由监督器恢复；503 或超时不能当健康。
- `on-demand-services.md`：四个 Python 服务用到才启动、空闲 10 分钟停；低内存启动档。红线：后端先登记在用再请桌面端启动；问不到在用数一律按忙；`AWD_BACKEND_MEMORY_MODE` 默认 `standard`，8 GB Windows 验收通过前不许改默认。
- `startup-path.md`：首屏关键路径、启动回调、JPA lazy bootstrap、健康就绪。红线：旧任务恢复与禁用状态先于插件 JAR 执行；`everyRepositoryInitializesUnderTheLazyDesktopBootstrap` 不许删或跳过；不提前置就绪位；不靠改线程池补接线。
- `local-core.md`：默认未启用的轻量启动候选 `desktop.local-core.enabled`。红线：失败不得回 CORE 形成双写；数据准备语义变化必须提升 `BOOTSTRAP_EPOCH`；有 journal 时先恢复再做 legacy DDL；验收未过不切默认；内部 launch 不进 renderer IPC。
- `electron-runtime.md`：Electron 45、最低 macOS、四格式源码验收、安装包云端回归。红线：`test:clipboard-compat` 与云端回归会改系统剪贴板，只在 GitHub 托管 runner 跑；不得用跳过安装脚本掩盖缺少运行时。
- `desktop-shell.md`：关于窗口、主窗口导航白名单、更新准备状态、macOS 菜单栏应用名。红线：`setWindowOpenHandler` 一律 deny；更新包校验后、原生准备成功前只能是 `preparing`；手动下载的回退也要广播最终状态。
- `file-associations.md`：系统文件关联与打开队列。红线：不改成 electron-builder 顶层 `fileAssociations`；卸载只删本应用的值，不清共享的 `OpenWithProgids` 键。

**打包与更新**

- `app-update.md`：补丁 overlay、完整版本退出安装、清单顺序、升级验收。红线：服务上下文必须传 `appVersion`；签名校验不能删；不得声称补丁能升级旧壳；带 `--updated` 的卸载不删更新目录；隔离实例不更新；`quitAndInstall` 后仍要监听安装错误；helper 握手超时先结束它再清理；完整安装器清单 URL 用发布资产名（空格换成点号）。
- `signing.md`：macOS 签名公证、Windows 代码签名、安装器挑签名身份。红线：`APPLE_API_KEY` 是文件路径，三个变量全有或全无，解码必须包在非空判断里；普通 PR 与 fork PR 不签名；签名后必须回读 Valid 且有时间戳；不把 `InvalidConfigurationError` 误判成口令失效而轮换 secrets；ARM64 壳那一步必须在签名环境变量生效之后跑；启动随包 Python 必须带 `PYTHONDONTWRITEBYTECODE=1`，用 `-I` 时另加 `-B`。
- `mac-dmg.md`：DMG 压缩、安装窗口视觉、`dmg-builder` 补丁。红线：换压缩格式后必须挂载逐文件核对并验签名公证；改图标落位要同步改 HTML；升级 electron-builder 后补丁报「结构已变」不许盲目跳过。
- `windows-installer.md`：NSIS 一键安装界面、位图管线、磁盘空间闸、首装门、缺依赖验收。改 `build/win` 或 `installer.nsh` 前必读。红线：位图用 `magick` 出，不用 sips；nsDialogs 回调里不用 `Quit`；自己掌握页序的调用方用原子宏；用例必须复刻 electron-builder 的页序；透明热区带 `WS_EX_TRANSPARENT`；体积不手抄常量；取不到可用空间一律放行；未知模板结构必须失败；软件开着时装或注销都先让后端关库（6.5.8），`session-end` 里只能同步等。
- `installer-slimming.md`：安装包瘦身的各处裁剪。红线：不引回 `javacv-platform` 聚合体；`lzma` 不加 `/SOLID`；`testing/` 与 `dist-info/RECORD` 不能删。
- `build-scripts.md`：`desktop/scripts/` 清单、CDS 归档、JRE 权限、FFmpeg 依赖、Spring Boot 与 BOM 覆盖。红线：app.jar 不得与 lib 有同名类；`org/h2` 两个改过的类写进 lib 的 h2 jar，升级 H2 先重做补丁；依赖变更随完整安装包发布；CVE 在 `backend/pom.xml` 属性里逐项覆盖；新实体不手设 `@GeneratedValue` 的 id；不从数据目录根递归删除或打包；拆 app.jar 要连 jar 根的 `META-INF/` 一起拷，否则国际站用户重启变回国内站。
- `packs-and-models.md`：Python 运行时 pack、native pack 上架、可选组件面板、模型下载与校验。红线：发版先上 pack 再发壳；pptx 与 mineru 是主辅链，`return_middle_json=true` 必须显式传；真服务用例不许改成 mock；读空闲超时按标志判「中断」；安装失败后按任务对象区分占用，不退回按 packId 去重；总进度不许回退。
- `frontend-build.md`：`uni-h5` 补丁、动态插槽兼容、语言包按需加载、业务插件包。红线：补丁锚点必须唯一匹配，对不上就让安装失败；业务代码不静态 import 非中英语言文件；不软链别的 checkout 的依赖；反代不得剥掉插件的 CORP 头；QA 先把 jar 复制到隔离目录再跑；运行时 `@vue/shared` 3.5.44 与编译器私有的 3.4.21 不许合并，升级时两类契约一起审。

**测试与 CI**

- `ci-details.md`：外部 action 钉提交号与 Dependabot、Maven 缓存与 Central 回退、字体来源、时序用例、drawio 跳过、Windows teardown。红线：不许把 `setup-java cache: maven` 或别的 `~/.m2` 保存加回来；不用固定等待或重跑碰绿代替完成信号；Windows 上删临时目录用异步 `fs.rm`；文字契约检查里的已知结果，故障修好时必须移除对应预期；外部 action 只写 40 位提交号，不写 `@v4`。
- `app-e2e.md`：冷启动全配方、J13 资源包、流式等待、陈旧断言。跑全应用测试前必读。红线：自起 dev server 必须同时指向同一个隔离后端；上传端点只用数字 `id`；发版前看 skip 清单有没有新面孔。
- `electron-e2e.md`：桌面 e2e、CDP 输入、meeting-e2e、真机走查的环境地雷。红线：进程树整棵收，CDP 端口不写死；不退回页面内伪造点击；隔离一律用 `AWD_HOME`；断言中文的套件先写语言。
- `backend-tests.md`：`@SpringBootTest`、H2 文件锁、常量内联、`@Table` 列名、`@ConditionalOnMissingBean`。红线：desktop profile 的测试必须覆盖 `spring.datasource.url`，不得指向真实库；H2 绝不退回 `AUTO_SERVER=TRUE`；本机库只在打开之前复制（`DesktopDatabaseBackup`），绝不自动修复、替换或清空；`indexes` / `uniqueConstraints` 写 snake_case 物理列名；改跨类常量后 `mvn clean test`；删「零引用」的 bean 前先查条件装配。要换 `HOME` 跑后端测试时用 `scripts/testing/with-test-home.py`（共用浏览器、跑完自清），不要自己换。
- `worktree-traps.md`：dev vite 变脏、`node_modules` 落后、`dist/zetaoffice` glue 过期。红线：只借兄弟 worktree 的 `lowa/` 与字体，glue 一律本树构建。

**服务器**

- `server-ops.md`：健康与指标端点、按用户限频与上传上限、`publish-lowa-engine.sh`、服务器增量备份 `deploy/backup/`。红线：备份的分片大小与天数写死，不许调；桌面版零暴露、不采指标；换 LOWA 引擎必须走脚本，两台机都同步；限频文案不得含「登录/未授权/请先」；pom 加依赖只能随大版本。

职责边界：构建/发版/CI/测试/本地开发。各领域自己的业务测试内容见对应领域文档。

**启动零外部请求（D7，2026-11-24）**：构建出的前端自己不得向任何外部主机发请求。uni-h5 框架 CSS 的 shadow-preload 会在启动 3 秒后拉 `cdn.dcloud.net.cn` 的阴影图——`frontend/scripts/no-framework-egress.mjs` 在 `generateBundle` 里把这类 url 改成 `none`（user 插件的 `transform` 拿不到，CSS 那时已被 vite:css 收走）。CI 在 Build H5 之后跑 `scripts/check-dist-egress.mjs`（CSS 远程 url() / index.html 远程 script·link 即红）；app-e2e J1 有「首启 5 秒内不向外部主机发请求」一步。


## CI（.github/workflows/）

- **ci.yml**（push master + 所有 PR）：三并行 job——backend（temurin **21**，`mvn -B test`）、frontend（node 20，`check:emits` + `check:locales` + `check:nav:full` + `test:project-home` + `test:commands` + `build:h5`）、desktop（仅 `npm ci`）。不打安装包。
- **brand.yml**（push master + 所有 PR，dev-board#2615）：品牌目录 `brand/` 的检查，零依赖，约 20 秒，改名、改文案前先读 `brand/README.md`。① `validate.mjs` 校验默认品牌与两个测试品牌；② `snapshot.mjs --compare` 对拍默认品牌的文案、配色、标识与安装包配置（只看含品牌值的文案；确属有意的改动跑 `--record` 并在 PR 写明原因）；③ `check-source.mjs` 按文件计数源码里写死的品牌值（产品名、公司、域名、ID、端口、公钥、logo），只许减不许增，单行豁免写 `brand-ok: <原因>`。
- **desktop-build.yml**（发版主 workflow）：触发 = workflow_dispatch / tag `v*` / PR 改动 desktop|backend|frontend|pptx-service 路径（pptx-service 于 2026-09-09 补入，PR#766：它的源码与 requirements.lock 原样进包，re-vendor 类 PR 必须跑打包冒烟）。矩阵：tag 或手动 = mac+win；**普通 PR 只跑 windows**（mac runner 1h+）。每平台步骤顺序（**不可乱**，PR#176）：build:h5 → build:zetaoffice → fetch-lowa-assets（LOWA_BASE_URL=自建 zh-CN 引擎 24.2.8-zhcn-r2）→ desktop npm test → mvn package(-Djavacpp.platform) + prepare-backend(jar+jlink JRE) → CPython 运行时 `prepare-python-service.js --runtime-only 1`（**0.38.0 起四个 Python 服务不再随包**，见下「Python 运行时 pack」） → **(mac)sign-mac-natives.sh → 冒烟（backend /api/admin/wizard 120s；四个 Python 服务的冒烟移到 pack-release.yml 的 runtime 腿）** → electron-builder（mac 签名+公证，先抬 maxfiles/ulimit 524288 防 EMFILE；win 走 Azure Artifact Signing，tag/手动才签，见 4.3）→ 失败时 notarytool history/log 打印 Apple 拒因 → upload-artifact（dmg/exe + windows 腿单独产的 patch/*）。**发布收口在独立的 `release` job**（`needs: [build]`；`always()` 避免 tag 上 PR 专属祖先 job 的跳过传播，再显式检查 `!cancelled()`、`needs.build.result == 'success'` 和 tag，build 任一矩阵腿失败则不发布；`sync-mirror` 同样显式要求 release 成功，dev-board#74/#1399）：下载两平台 artifact 合并后统一跑 softprops/action-gh-release 附 dmg/exe/patch + 双语 body。
  - **洁净版不发布（dev-board#1941）**：`release` job 带 `inputs.build_profile != 'clean'`，洁净版手动构建即使跑在 `v*` tag 上也不会发布（否则同名安装包顶掉公开版）。守卫在 `desktop/tests/workflow-release-gating.test.js`。比本条更早的分支/tag 上的 workflow 仍没有这道闸，别在那些 tag 上起洁净构建。
  - **洁净版打包与更新清单（dev-board#1941）**：安装包按客户单独交付，不上公开镜像和下载页。after-pack 按 `licence-policy.json` 的 `excludePlugins` 删掉 `official-plugins/<id>` 和同名 `skills/<id>`。更新清单走手动工作流 `clean-update-feed.yml`（`desktop/scripts/build-clean-feed.js`，现有发版私钥只在 CI 里用），只说「X.Y.Z 是最新版」、不带组件和安装包，带 `profile:"clean"`；工作流只把它放进草稿 Release（`clean-feed-X.Y.0`，不发布、不进构建产物），上服务器是另一步。
- **model-matrix.yml**（仅 workflow_dispatch，产生真实模型费用）：在 GitHub 美国 runner 上跑 `scripts/eval/model-matrix.mjs`（本机访问不到 intl 档的 Google/Anthropic/OpenAI 模型）；用法、密钥与产物见 `scripts/eval/README.md`。
- **star-history.yml**（周一 cron）：重画 star SVG 强推 star-history 分支。
- **Every test file must run in CI (dev-board#1840).** `desktop/tests/test-reachability.test.js` (part of desktop `npm test`) follows every workflow run-step through npm scripts to the test files; any `*.test|spec.{mjs,cjs,js,ts}` no workflow reaches fails it. New tests go into an existing npm script or CI step: frontend files without their own suite run in `frontend` `test:standalone` by default (every `tests/**/*.test.mjs` minus its `EXCLUDE` list; the log starts with the list of files); add-in tests run via `office-addin` `npm test`; the pptx editor's vitest specs run in the PPT job. Only tests that genuinely cannot run on Linux CI go in `scripts/ci/test-reachability-exclusions.json`, each with a reason; an exclusion that matches nothing or already-run files fails too. Report: `node scripts/ci/test-reachability.mjs`.

## 发版链路

- 0.72.0 发布准备（dev-board#1516）：LOWA `24.2.8-zhcn-r7` 使用 #1515 的最终 r7b 候选，发布前已在北京、新加坡逐文件解码哈希和 metadata 大小校验。官方插件改资源后必须递增 manifest 版本，避免同版本保留策略让旧用户漏更；JAR 插件同时同步 pom 与 backendJars。独立插件 ZIP 与桌面 extraResources 都须包含 `l10n/`，构建后检查真实包内语言文件。

0. **版本规则 0.X.Y**（docs/INCREMENTAL_UPDATE_DESIGN.md）：X=大版本全量安装包；Y=小版本应用内补丁（overlay 机制，组件=backend-app/frontend-h5/zetaoffice-wrapper）。小版本 tag 触发 CI `patch-gate` job（desktop/scripts/patch-gate.sh）：改壳（desktop/）、pom、LOWA 引擎、requirements.lock、`backend/skills/` 都会被拒；内置 skill 需全量版本，requirements.lock 改动走独立 pack 发版。补丁产物+**未签名** manifest 由 build-patch-assets.js 在 windows job 生成，签名只在 release job 的 `finalize-update-manifest.js`，签好的清单只进草稿 Release，不进构建产物。上一版清单用仓库里固定的 `desktop/scripts/prev-manifest/`，**每一版公开后、下一版打 tag 前换成刚公开那份**（`manifest.json`、`.sig`、`SHA256SUMS` 三个文件，取官网那份，即 Release 里的 `manifest-cn.json`），`patch-gate` job 拿它和官网、GitHub 最新公开版各比一次，不一样或取不到都停；新版本号必须高于它里面所有通道的版本（所以新的 0.X 公开后，不能再发旧 0.X 的补丁版，例如 0.100.0 公开后不再发 0.99.x）；两步都先核哈希、再验签名，签名前核对每个补丁的来历，三个组件各一个（私钥=secret UPDATE_SIGNING_KEY，备份 ~/.ssh/aiworkdeck_update_signing.pem；公钥内置 update-service.js，换钥须发大版本）；镜像同步 deploy/update-mirror-sync.sh 在官网 ECS 跑。
0.1. **更新签名的备用公钥**：默认品牌的 `update.nextPublicKey` 是备用的，客户端对两把公钥一视同仁：先验 `.sig`，缺失（404）或都验不过才读 `.sig2`。平时只用 `UPDATE_SIGNING_KEY` 签；仓库 secret `UPDATE_SIGNING_KEY_NEXT` 不设值，设了才多出 `.sig2`。启用新钥匙那天要一起改 `build-clean-feed.js` 与 `clean-update-feed.yml`（它们只认 `update.publicKey`），并先更新下载镜像上的 `update-mirror-sync.sh`（服务器上是独立副本）。
0.2. **桌面端默认关闭自动 AI 标签（dev-board#590，0.39.0）**：上传、本地导入及编辑器保存共用 AutoTaggingService；脱敏前 flushSave 也会经过此链路。`application-desktop.yml` 设置 `ai.auto-tagging.enabled: false`，在读取正文和调用模型之前返回，避免原文先被自动发送。云端默认行为及手动标签不变。DesktopAutoTaggingPrivacyTest 加载真实 desktop 配置，验证入口不读正文、不调用模型。0.38.4 仅供合成样例测试，真实敏感材料需完整 0.39.0；普通 AI 会话仍须由用户核查项目和历史上下文。
1. 版本号**单一来源 `desktop/package.json` version**（backend 拆为 backend/app.jar + backend/lib/，启动 `java -cp "app.jar:lib/*" com.checkba.CheckbaApplication`，见 backend-service.js javaLaunchArgs；frontend version 不参与）。
2. `git tag v<ver> && git push origin v<ver>` → 触发 desktop-build 双平台。auto 模式下 tag 推送不被分支保护拦；可用 Monitor 等 PR 合并后自动打 tag（v0.8.0 配方）。
3. 产物：mac 仅 dmg（**arm64 only**，已放弃 Intel）；win 仅 nsis exe——**单包双架构**（dev-board#341）：主体 x64 全量 + 纯 arm64 Electron 壳（desktop-build.yml 在打包前 `electron-builder --dir --arm64` 产出、剪掉 resources/ 后由 installer.nsh 的 customInstall 在 ARM64 机器上覆盖进安装目录；壳约 260MB 未压缩、装器 +约 106MB）。ARM64 上渲染与 LOWA WASM 原生、JVM/Python 走转译层（javacv/torch 无 windows-arm64 natives，这是为什么不出纯 arm64 包）；x64 机器行为不变；本地构建无壳目录自动降级纯 x64。electron-builder 配置在 desktop/package.json "build" 字段（appId com.aiworkdeck.desktop、extraResources 打入 frontend/dist、backend.jar、jre、python、pysvc.tar.gz+meta、**graphviz、skills（随包内置 skill，v0.11.1 以前漏打）、litviz（诉讼可视化引擎）**；`notarize: true`（**不能写 teamId**：公证走 ASC API Key，@electron/notarize 把 teamId 归为密码凭据、与 API Key 并存即报 "Cannot use password credentials, API key credentials ... at once"，v0.34.0 首次 tag 构建踩过；团队由 issuer 决定=境内主体 8WKHZVR2W8，2026-09-05 起，此前香港主体 X9B97KVA84，dev-board#447）；entitlements desktop/build/entitlements.mac.plist）。**win 侧 `nsis` 字段（2026-08-31 起搜狗式一键 UI，dev-board#339）**：`oneClick:false` 但页面全部换装 `build/win/awd-oneclick-ui.nsh` 引擎——无边框大卡片（立即安装大按钮/协议链接/「自定义安装」展开路径行），点击后主窗收起为桌面右上角小进度卡，完成卡「立即体验」；`allowToChangeInstallationDirectory:false`（目录选择收进卡片，engine 强制追加 `AI WorkDeck` 子目录）；`include: build/installer.nsh` 只做桌面端接线（customWelcomePage/customInstallMode/customFinishPage 三钩子）。引擎设 `ManifestDPIAware`（根治高分屏点阵字）+ `CRCCheck off`（去掉大包启动前 verifying 长进度）；**卸载器仍走 MUI 经典页**，`installerSidebar`/`installerHeader` BMP 只为它保留；**静默安装（/S，自动更新路径）不进 GUI 代码**。改卡片布局必须同步改引擎 AWDUI_* 常量与 `build/win/oneclick-*.html` 的绝对定位（两边同一 96dpi 基准）。
4. 签名抖动：Apple 时间戳抖动 = rerun 即可（连挂两次也 rerun）；公证轮询抖动排查见 ci-macos 记录。
4.5. **Office 插件安装器是发版硬步骤（2026-08-19 维护者定，自 v0.21.0 之后的发版起强制）**：
   每次发版都要重建并上架插件的 dmg+exe——在维护者 Mac 上
   `cd office-addin/installer && npm run build:installers`（版本自动取
   desktop/package.json；mac .app 走本机钥匙串 Developer ID Application 签名，给齐
   NOTARY_* 三变量 DMG 自动公证装订，配方见 installer/README.md），产物上传
   addin 服务器 `/opt/aiworkdeck/cloud/web/office-addin/dl/` 并切稳定名软链
   （`AI-WorkDeck-Office-Addin.dmg/.exe`）。安装器只带 manifest，但版本号要与
   桌面端同步，用户侧才对得上号。不做这步 = 发版没发插件端，维护者原话
   「不然用户不会弄」。
   **WPS 加载项（2026-08-28 起）随同一步发**：`cd office-addin && npm run build &&
   npm run build:wps`，把 dist-wps/ 覆盖上传**北京**一台的
   `/opt/aiworkdeck/cloud/web/wps-addin/`（在线模式无安装器概念，覆盖静态目录即
   全量用户生效；壳文件 no-cache 的 nginx 口径见 office-addin/README.md「WPS 加载项」章）。
   **新加坡刻意不铺 WPS 壳**（2026-08-29 实地核对：SG 只有 office-addin/，没有
   wps-addin/）——WPS 是国内市场的产品，国际站不提供；别照 Office 插件那样"两台对齐"。
4.6. **插件云后端 jar 随发版同步部署（`backend/` 在发版区间有任何改动就必须做；
   2026-08-31 v0.29.0 漏发实锤后定为硬步骤）**：addin.aiworkdeck.com 与
   addin.workdeck.ai 两台跑的就是**主仓 backend jar 本体**（application-cloud.yml
   profile），不是 deploy/cloud/ 里另有一套代码——deploy/cloud/ 只是 nginx/systemd/
   env 模板。**判据是 `git diff v<上一版>..v<本版> -- backend/` 非空**，别再只看
   deploy/cloud/ 没变就跳过（v0.29.0 就是这么漏的：插件端换了新版、后端 jar 还是
   旧的，PR#671 的 `POST /api/projects/ensure-addin-link` 端点不存在，插件弹
   「需升级云后端」降级提示）。配方（memory cloud-backend-deployed 同源）：
   `cd backend && rm -f target/backend-*.jar && JAVA_HOME=<jdk21> mvn -B -DskipTests
   -Djavacpp.platform=linux-x86_64 clean package`（瘦包 ~424M，先删旧产物防脏包坑）
   → rsync --partial **串行**传两台 `/opt/aiworkdeck/cloud/backend.jar.new` →
   sha256 对账 → 保留旧 JAR 与静态文件备份 → `systemctl stop aiworkdeck-cloud`
   → 确认 `MainPID=0` 且 `ActiveState=inactive` → 同一文件系统内原子 `mv` 换入
   → `systemctl start aiworkdeck-cloud` → 核验健康接口、新进程启动日志和文件哈希后再切静态文件/稳定链接。
   **不能先换运行中的 JAR 再 restart；回退也先停稳，再原子换回旧件并 start。**
   2026-10-10 v0.57.0 部署（dev-board#1183）实见先换件后旧 PID 停止时报 Spring
   `NoClassDefFoundError`，新 PID 随后正常启动；旧 JVM 延迟读取嵌套 JAR 是推断，未做内部加载追踪。
   该旧停止异常须单独保留，不能混入新启动 ERROR 门禁，也不能从部署记录中抹掉。
   **现有 unit 的 143 特例**：未声明 `SuccessExitStatus`，Java 对请求的 SIGTERM 退出为 143，
   systemd 可能记为 failed。仅在本次 `stop` 命令成功、`MainPID=0`、`ActiveState=failed`、
   `ExecMainStatus=143`、`Result=exit-code` 同时成立时，才 `reset-failed` 并重新确认 inactive；
   其他退出码、结果、非零 PID 或 stop 失败均拒绝换件，不为本次发版泛化修改 unit。
   发布与回退复用同一停稳判据。
   **日志按本次进程分界**：保存新 `InvocationID`、`MainPID` 与启动时间，优先按
   `_SYSTEMD_INVOCATION_ID` 查询；若字段缺失或无法匹配本轮成功启动行，保留原查询结果，
   显式退到 `_PID=<新 MainPID>` 加本轮起始时间。必须取得非空日志且含该 PID 的
   `Started CheckbaApplication`，再断言 ERROR 为零；空日志不能判成功。失败 attempt 与最初回退件分别保留。
   新加坡实例 env 另有 `AI_ACCOUNT_BASE_URL=https://www.workdeck.ai`（代码默认值是国内站，
   漏了国际站账号登录整条断，2026-09-16 实测），换 env 文件或重建机器时别丢
   **国际云必须同时设置 `AI_ACCOUNT_RESOLVED_SITE=intl`**（中国区对应 `cn`）。仅设置
   `AI_ACCOUNT_BASE_URL` 不会改变非本地模式的站点默认值；#1674 实测新加坡账户地址为国际站，
   但 `/api/site` 仍返回 `cn`。2026-11-03 已备份后修正并核新进程环境、公开 `/api/site`
   的 `current=intl` / `pinned=true` 及 `sites[].baseUrl=https://www.workdeck.ai`。后续部署
   要一起核对站点标识与账户地址；不能只凭国际域名或登录成功判断区域配置正确。
   不再与「不存在的端点」相同（后者现为 HTTP 404 `{"code":1,"message":"接口不存在"}`，方法不对为 405，
   路径参数类型不对为 400，均不打 ERROR；此前恒为 200 + 「服务器内部错误」。判「接口没上」看 404）。表结构靠 `ddl-auto: update` 自动建，无手动迁移。
4.7. **独立发布件逐项查、有更新随发版一起发（2026-09-11 维护者定，dev-board#592）**：
   五个 native pack（`pptx/mineru/kokoro/asr-runtime` + `litigation-visual`）、广场官方插件
   （`due-diligence` 在私有仓 `zeweihan/aiworkdeck-dd-plugin`、`hr-template-pack`）、LOWA 引擎
   **都不随 `v*` tag 自动发**，`<svc>-service/` 与 `litviz/` 的改动合进 master 后用户手里不会变。
   pack 判据：`git log $(git tag -l 'pack-<id>-v*' --sort=-v:refname | head -1)..origin/master --
   <源目录> desktop/scripts/build-pack.js`（runtime 再加 `prepare-python-service.js`；litviz 再加
   `prepare-graphviz.js`、`fetch-drawio-assets.js`）只作初筛，**以内容为准复核**：`git archive origin/master
   <源目录>` 与已发布版（本机 `~/.aiworkdeck/packs/<id>/<current>/` 或 Release 组件）`diff -r`，
   只差 SPDX 头/tests 算无更新——pack-release 从 master 当时 HEAD 出包，tag 可能落后于实际出包提交
   （litigation-visual 1.1.1 实测）。确有差异 → `pack-release.yml`
   出新版本 + `deploy/publish-pack.sh`，**先于打 tag** verify 通过；已装用户靠 `PackUpdater` 24h 内自动追新。
   官方插件判据：源 `manifest.json` 版本高于 `/api/registry/plugins` → 北京 `publish-plugin.mjs` 上架 +
   国际站同步；声明了更高 `minHostVersion` 的要等桌面正式版发出后再上。LOWA：`desktop-build.yml`
   的 `LOWA_BASE_URL` 变了 → `publish-lowa-engine.sh publish/verify` 先于打 tag，自动检查用的 GitHub 副本先于改指针（`desktop/lowa-build/README.md`「换引擎版本的顺序」）。发布说明的起点由 `desktop/scripts/previous-release-tag.js` 指定为上一个正式 `v*` 版本，不交给 GitHub 选（它可能选中引擎预发布，或跳过上一个补丁版）。
   内置 skill（`backend/skills/*`，脱敏等）只随完整安装包走，不在此列。它们由 extraResources 放到 `Resources/skills`，SkillRegistry 从该物理目录加载；`backend-app` 补丁只有 `app.jar`，没有 skill 资源或 classpath 补偿。`patch-gate.sh` 拒绝内置 skill 变更的小版本（dev-board#1114），必须升 `0.(X+1).0`；临时 Git 仓回归见 `desktop/tests/patch-gate.test.js`。
4.8. **官网版本记录是发版硬步骤（2026-09-23 维护者定，dev-board#862）**：
   每发一个 0.X 大版本，就在官网仓 `AI-WorkDeck/aiworkdeck-website`（2026-11-11 起公开新仓；旧 `aiworkdeck_website` 已归档只读；本机 `1-1 aiworkdeckweb` 的 origin 已指向新仓）的
   `content/releases.ts` 数组头部加一条：`version`（0.X.0）、`date`（tag 日期）、`headline` 一句、
   `items` 三到五条，中英双语。**补丁版 0.X.Y 并入所在大版本那条**，不单独立卡。写给律师看——
   「这一版你能多做什么 / 什么不再烦你」，不写内部重构、测试、CI、文档、营销件；口吻照该文件
   既有条目，不用营销腔。官网部署以最新已审阅主线为准：先确认同一 `source_sha` 的 CI Web build 成功，再从 `master` 触发 `next-build-artifact.yml`，传入该 SHA、`web_run_id` 及国内/国际两站经核对的公开配置；成功后分别触发 `promote-next-artifact.yml`（`site=cn` / `intl`、`artifact_run_id`、同一 `source_sha`），遵守生产 Environment 审批与产物 provenance 校验。具体命令与配置以官网 `DEPLOY.md` 为准；旧 `ci.yml -f target=both` 已不是部署入口。两站 `/zh/updates` 与 `/en/updates` 顶部出现本次版本号才算完。
   **判据：`https://www.aiworkdeck.com/zh/updates` 顶部版本号 ≠ 本次 tag → 这步没做。**
   断更实锤：0.16.0（08-15）到 0.46.3（09-23）三十个大版本官网一条没写，维护者原话
   「发版每次要写啊」（dev-board#861 一次性补齐）。
5. **EN 走查（打 tag 前必过）**：① 以英文语言设置跑 app-e2e 全量（含 J12 英文旅程：切 en-US 断言工作台四列英文锚点 + AI 过程卡工具名无中文，语言键 `awd_app_language`，切语言必须整页 reload）；② 编辑器 boot 用 `?uilang=en-US` 并以 office_thread.js 的 ooLocale 诊断确认 en-US 生效（issue #66 的诊断口径）；③ 人工过一遍英文主界面截图（工作台/设置/AI 面板）。
   **两份变体必须分别上架到两台机**（地址见私有运维手册 `EXTERNAL_SERVICES.md`，不入库）：北京与新加坡各有一份
   `/opt/aiworkdeck/cloud/web/office-addin/dl/`，托管地址焙进包内 manifest，不是通用包；
   0.30.0 那次两台挂的是同一份（字节数一模一样），国际用户装到的包指向 addin.aiworkdeck.com，
   已在 0.31.0 纠正。**核对法：两站 `curl -L .../AI-WorkDeck-Office-Addin.exe` 的字节数应当不同**
   （URL 长度差压缩后约 2 字节），一样就是挂错了。

## 测试命令总表

| 命令 | 目录 | 覆盖 |
|---|---|---|
| `mvn -B test` | backend/ | 51 个 *Test.java：IDOR/鉴权/分片上传/编排/记忆/证据/市场/脱敏 + **回放评测 OrchestratorReplayEvalTest**（resources/ai-eval/cases/ 10 组）+ DesktopContextSmokeTest。**必须 JDK 21**（本机默认 25 SIGBUS）。surefire 堆在 pom 里显式 `-Xmx7g`。同时留着的 Spring 测试上下文上限是 8 个（`src/test/resources/spring.properties`，Spring 默认 32），被淘汰的由 `ClosedContextReleaseListener` 停掉残留线程池、清掉 inline mock 与 `VersionObjectFilters` 静态表里的登记后才真能回收。堆再吃紧时先查谁还抓着已关闭的上下文（堆转储里数 `SessionFactoryImpl`），不要直接加堆 |
| `OPENROUTER_API_KEY=… mvn test -Dtest=RealLlmSmokeTest` | backend/ | 真实 LLM 冒烟（默认跳过） |
| `mvn test -Dtest=PluginDocServiceTest,PluginDocControllerTest,DocumentReadServiceTest,QuoteVerifierTest,ExtractionRunServiceTest,PluginHostQuotaTest` | backend/ | 第三方插件文档库与逐份提取（dev-board#2506 PR-B）：`PluginDocServiceTest`（限额、版本冲突、键规则）、`PluginDocControllerTest`（同时覆盖 doc 与 extraction 两个控制器的闸序：会话/插件启停/权限/CLIENT/文件可读）、`DocumentReadServiceTest`（与 `review_files` 共用的读文件）、`QuoteVerifierTest`（引文逐字核验）、`ExtractionRunServiceTest`（生命周期、取消/中断/续跑、费用确认、记账关联）、`PluginHostQuotaTest`（新增文档 300 次/分钟与提取 120 次/分钟两个窗口）。需 JDK 21 |
| `node --test tests/plugin-sdk/docs-extract-bridge.test.mjs` | frontend/ | 宿主桥 `docs.*`/`extract.*`/`ai.*` 的分派、权限、费用确认框不可绕过、`run_in_progress` 形状（`utils/pluginDocsBridge.js`） |
| `node backend/src/test/extraction-harness/harness.mjs --api <本机后端> --dir <夹具目录> --name <项目名> --columns <columns.json> --set <键> --lang zh-CN --out <目录>` | 仓库根 | **不随产品发布**的真模型召回台架：驱动一个正在跑的 local-mode 后端，经 REST 建项目、传夹具、起一次提取运行（自己点掉费用确认），等跑完后把单元格写成 Phase 1 的 `score.py` 读的扁平 JSON。耗真实模型费用，不进 CI |
| `npm test` | desktop/ | service-manager / model-manager / pysvc-runtime / overlay（补丁覆盖层）/ update-service（验签/下载/激活/回滚，本地 HTTP 伪造更新服务器） |
| `npm run check:emits` | frontend/ | @event 绑定 vs $emit 声明静态护栏（scripts/check-emit-bindings.mjs） |
| `npm run test:commands` | frontend/ | 命令注册表守卫（tests/commands/，17 条）：加速键查重、编辑器保留键黑名单、Esc/Enter/Tab、macOS 系统截图键、客户视图过滤、菜单树可序列化。**已进 CI**，改 config/commands/ 会被它拦 |
| `npm run test:lowa-e2e` | frontend/ | LOWA 真引擎+键盘链路（tests/lowa-e2e/run.mjs，puppeteer-core 无头，基线 19 组 169 断言；不经应用页面，天然无登录前置） |
| `npm run test:lowa-big` | frontend/ | LOWA 大文档基线组（tests/lowa-e2e/big-doc.mjs：150 页/30 表/20 图夹具由 fixtures/gen-big-doc.py 生成到 $TMPDIR，需 python-docx+pillow；六项硬阈三次中位数，约 6 分钟；与 run.mjs 共用 _boot.mjs）。改 office_thread.js 全文路径（枚举/修订/格式化/导出）后必跑 |
| `npm run test:app-e2e` | frontend/ | 全应用真人模拟（tests/app-e2e/run.mjs；dev-board#1027 登录后置后 J1=免登欢迎页，其余旅程 local-mode 免登直达，不再注册 qa_bot_*；需 dev:h5 **5174** + local-mode 后端（默认 9696，冷启动可用新 jar 9797 顶班 + 隔离 user.home/H2/cwd，APP_E2E_JAR 供 J11，**J11/J13 还要 JAVA_HOME**）。**裸 jar 顶班必须补内置资源**：`AI_SKILLS_BUILTIN_DIR=<repo>/backend/skills`、`AI_PLUGINS_BUNDLED_DIR=<repo>/official-plugins`、`AWD_APP_VERSION=<desktop/package.json version>`。预检 skills 和 plugins 两组列表，search/voice/desensitize/clipboard 应存在且兼容；缺资源或版本可能让入口消失，**症状长得像 UI 回归**（dev-board#1641；`backend/plugins` 已不存在，不要再拷）。**发版前必跑**（含 J12 英文旅程）。**两条判读红线（2026-09-21 v0.46.1 发版门实测）**：① 隔离后端没配 `OPENROUTER_API_KEY` 时 AI 路径是**空覆盖**——J6.5 的 `waitText('测试通过')` 匹配的是用户自己的提问文字，模型没回也绿，J12 过程卡断言随之恒 skip；发版门只证明 UI 链路，AI 改动要另有真后端实测证据。② 冷 worktree 首跑 vite 会 re-optimize 依赖并整页 reload（devserver.log 里 `optimized dependencies changed. reloading`），随机打断一两个用例且每次不同（J6.6/J6.7/J2 各挂过一次）；**以第二遍安静运行为准**，失败集与 vite 事件时间重合即环境不是回归。 |
| `node tests/journeys/first-run-locales.mjs` | frontend/ | First-user journeys in en-US / zh-CN / zh-TW (QA lane): welcome → every settings section → plugin marketplace → login page → first question must open the sign-in sheet and keep the text. Asserts anchors, no uncaught page errors, and the right script per locale (en-US no CJK; zh-TW no Simplified-only characters; zh-CN no Traditional-only). Filed defects sit in `KNOWN` with their readiness POLISH ID; a fixed defect makes the run fail until its entry is deleted. Same prereqs as app-e2e (`JOURNEY_BASE` / `JOURNEY_BACKEND` / `PUPPETEER_EXECUTABLE_PATH`). CI: `.github/workflows/journeys.yml` runs it plus app-e2e on PRs touching frontend/backend/official-plugins, on master pushes and nightly, after `tests/journeys/warm-dev-server.mjs` has warmed vite (red line ② below). |
| `node tests/journeys/signed-in.mjs` | frontend/ | Signed-in first-user journeys against a staging stack (QA lane; Mac mini staging, readiness `staging/MACMINI.md`): per locale, the first question opens the sign-in sheet, signing in there sends it and a real AI reply lands in the UI language; AI Settings then lists models; the website account page signs in with the same credentials. Needs a desktop backend started with `AI_ACCOUNT_BASE_URL=<staging site>` and a seeded account (`SIGNED_IN_SITE` / `SIGNED_IN_LOGIN` / `SIGNED_IN_PASSWORD`, env only). One short AI turn per locale; signs the backend out before and after. Not in GitHub CI (no staging reachable from runners). |
| `npm run test:feedback-e2e` | frontend/ | 反馈浮窗全链路（dev Electron + CDP：真走主进程框选截图、Chromium 假麦克风录音、提交后从 API 回读附件字节）。需 dev:h5 + local-mode 后端，同 desktop-e2e 的端口约定 |
| `npm run test:desktop-e2e` | frontend/ | 桌面保存链路（弹 dev Electron 窗口，webview 真 LOWA 插文本→保存→API 下载验内容；PR-A 后免登直达，provision 会自动用试用码解锁+置向导）。`APP_E2E_BACKEND` 的端口会经 `CHECKBA_BACKEND_PORT` 传给 Electron 壳——渲染层的基址是壳注入的，只改 `VITE_API_BASE_URL` 对它无效 |

每日全量 QA：`scripts/qa-nightly.sh`（crontab，跑在 ~/aiworkdeck-qa/repo 专用克隆，报告 ~/aiworkdeck-qa/reports/，结果写进一条滚动 issue「每日 QA 滚动报告 / nightly QA (rolling)」，标签 bug）。lowa-e2e 与 app-e2e 都是必需检查，逐项记录 `passed / failed / not_run`；只有两项都 passed 才留言并关闭滚动 issue，未运行也按未通过处理。引擎与后端取自已安装 app，后端使用独立 user.home 和端口 19685，不回退个人默认 9696。

## 端口体系（2026-08 起）

- **打包态桌面后端：5269 → 5369 → 5169 → 随机**（`desktop/main/services/backend-service.js` allocateBackendPort）：占用的监听端口一律跳过，不向它发启动令牌，也不复用或关闭它。每次壳启动生成独立的256位令牌，仅通过子进程环境传递；后端本地模式的读写均校验凭据。旧后端、同版本或不同用户的后端都不能凭 wizard/build 指纹被接管。实际端口经 BrowserWindow additionalArguments → preload → `window.checkbaDesktop.apiBaseUrl` 注入渲染层，令牌不进渲染状态。
- **dev 态后端仍 9696**：restart-backend.sh / e2e / CI 全部不变；`CHECKBA_BACKEND_PORT` 可显式覆盖两种模式。注入优先级高于 `VITE_API_BASE_URL`，所以**凡是走 Electron 壳的测试/脚本，要换后端必须改 `CHECKBA_BACKEND_PORT`**，只指 dev server 的环境变量不管用（desktop-e2e 曾因此整条链失败）。
- pptx/mineru/kokoro/asr 打包态是动态回环端口（由后端内部转发，前端不可见）；编辑器静态服务器 47613 因 COOP/COEP 跨源隔离必须独立源，勿并入。
- 编辑器静态服务 zetaoffice 47613 / draw.io 47614 是**首选**端口：被占（另一个实例、dev 与打包版并存）就 `listen(0)` 换空闲端口，渲染层、`<webview>`、`?lowa=` 同源代理地址全部取 IPC（`checkba:zetaoffice-editor` / `checkba:drawio-editor`）回的实际 origin；壳与前端源码不许写死这两个端口（`desktop/tests/editor-port-fallback.test.js` 守着，问题 23）。多实例同时跑真正要隔离的是后端与数据目录，用 `AWD_HOME`。

## 本地开发启动

- 最小栈（贡献者首跑，不需要 AI Key）：`./scripts/quickstart.sh`——`docker-compose.dev.yml` 起 Postgres（pgvector，127.0.0.1:55432）→ mvn package → 后端 `dev` profile（普通服务端登录，关闭 all-users-admin，保留模拟 AI）→ `scripts/quickstart/seed-demo.mjs` 经 HTTP 灌演示项目（fixtures/evidence-demo-1076，同名跳过；新项目首个上传会回 `VERSION_BUSY`，脚本重试）→ `npx uni --port 5173` → 通过私有调试管道在独立 Chrome/Edge profile 自动建立普通 H5 会话并打开演示（1440×1000 视口，保留 sandbox/webSecurity，实际等待四份演示文件渲染）。账号、数据库及管理员凭据随机生成，0700目录/0600文件保存，重跑保留；不通过URL、参数或日志传递。user.home / 存储 / 已装插件目录都隔离到仓库内 `.quickstart/`（裸 jar 在 backend/ 下起时 `ai.plugins.dir: plugins` 会把内置插件解到 `backend/plugins/`，别提交）。端口 9696/5173 被占直接报错不杀进程。模拟 AI 契约见 `ref/ai-chat/models-and-providers.md`「模拟模型」。 首跑口径（dev-board#1940/#2449，getting-started 写的是一台 Mac mini、一条大陆网络、空缓存下实测约 6 到 10 分钟）：数据库镜像从查找本地、拉取到 compose 启动一律按固定 digest 引用（`docker-compose.dev.yml` 的 `image: ${AWD_DB_REPO:-pgvector/pgvector}@sha256:…`，digest 写死、变量只能换仓库，本地同 tag 不同内容的镜像不用），Docker Hub 拉不到时从 `AWD_DB_MIRROR` 拉同一 digest 并经 `AWD_DB_REPO` 把镜像站仓库名交给 compose；换 pg16 版本时同步改 `quickstart.sh` 的 `DB_DIGEST`、`docker-compose.dev.yml` 里写死的 digest 与 getting-started；Node 低于 22 只警告、照常继续；后台作业一律经 `spawn` 起（临时 `set -m`，每个作业独占新进程组，组号记进 `PGIDS` 永不删除，根进程先退出留下的子孙也停得到）；退出（失败、Ctrl-C/TERM、正常结束）时 `cleanup` 目标约 25 秒（不是硬时限，见下面已知限制）：向本次创建且仍有成员的组 TERM，最多等 5 秒再 KILL（不碰脚本自己和调用方的组），再按容器 ID `docker stop` 本次启动的数据库容器（保留数据卷，不再 `compose down`），Docker 无响应时如实提示可能仍在跑并给出停止命令；INT/TERM 处理器清理后以 130/143 退出；运行前已在跑的数据库容器镜像 ID 与固定 digest 一致就复用（不 `compose up`，免得 compose 重建它），不一致就停下并告诉用户自己 `docker stop`，读不出 Docker 状态就停下、不动任何容器；Docker 查询（`docker info`、`image inspect`、`compose ps`、`inspect`）都经 `run_limited` 限时并可被 INT/TERM 打断；quickstart 不带编辑器引擎，浏览器里打开文档只有只读预览（页面显示「未找到网页编辑器，现在只能预览」，探测分不清没装与登录页/维护页/临时 404，所以不断言「未安装」）；已知限制（不修，dev-board#1940 第三轮复核 F1/F2/F5）：cleanup 可能超过 25 秒（Docker 查询各自拿整段余量，`run_limited` 到期后还有终止宽限）；`PGIDS` 只看组号此刻存在，组号被系统复用时可能停到别人的进程；终端开了 TOSTOP 时后台组里的 Maven 写终端会被 SIGTTOU 停住、脚本一直等；`npm ci` 失败在 Maven 构建与后端就绪轮询中即停，灌演示数据前先等 npm 装完并确认成功，等的时候也盯后端、后端退出当场失败（`check_npm`/`run_mvn`/`backend_alive`，桩测试 `scripts/quickstart/npm-failure.test.mjs`，含 digest、进程树、信号与容器清理）；`npm ci` 与 mvn 并行，是否装好以 `node_modules/.package-lock.json` 判断；mvn 带 `-Djavacpp.platform=<本机>` 只下本机 ffmpeg。
- 一键：`./restart-all.sh`（Docker 服务 + 后端 + 前端 + 桌面）。
- 后端：`cd backend && ./restart-backend.sh`（mvn package -DskipTests → kill 9696 → nohup java -jar，prod 配置，日志 backend/app.log）。
- 前端：`cd frontend && npm run dev:h5`（5173；e2e 用 `npx uni --port 5174`）。**npm 不是 pnpm**。
- 桌面：`cd desktop && npm run dev`（AIWORKDECK_DESKTOP_DEV=1 electron .；dev Electron 复用已跑的 9696 后端不另起 java）。`npm run clean` 清用户数据目录。predev 钩子会跑 `scripts/brand-dev-electron.js` 把 node_modules 里的 Electron.app 改名（见 ref/eng-infra/desktop-shell.md）。
- Docker 附属：`docker compose up`（mineru 8001、pptx 5001；easyvoice 已于 2026-09-09 删除（上游无许可声明），语音合成走桌面捆绑的 Kokoro）。

## 部署与其它

- `deploy/web/` — Web 服务器版（瘦客户端 Phase A2/鸿蒙路线）：nginx.conf.example、能力探针 probe/、后端 prod 只听 127.0.0.1。
- `deploy/self-host/` — 外部团队自建整套系统的脚本 `awd-host.sh`（init / build / install / seed / check / backup / restore / upgrade / rollback）与 nginx 模板，
  手册 `docs/self-hosting.zh-CN.md`；目标 Ubuntu 24.04 x86_64 单机。新增一个默认指向我们域名的后端配置项时，要同时在 `write_shared_config` 里改到自建域名；
  新增两端共用的密钥时，加进 `cmd_init` 的密钥表与两侧的 env。演练模式用 `rehearsal-services.py` 代替短信和模型。
- `deploy/cloud/` — 官方托管的插件云后端（addin.aiworkdeck.com）：nginx server 块、systemd unit、env 模板、部署实录。
- `deploy/update-mirror-sync.sh` — 官网 ECS 上每小时一跑的镜像同步（补丁产物 + 安装包 + installers/latest.json）。
  **安装包留最新两版，别改回「只留最新一版」**：官网 /start 的下载按钮是服务端渲染的，
  数据源（官网仓 lib/latest-release.ts）对 latest.json 用了 `revalidate: 300`。旧包一删、
  而页面缓存里还是旧文件名，用户点下载就是 404（2026-08-18 发 v0.18.0 实测到）；
  留一版也给「已经点了下载、1.4GB 正在传」的用户留余地。改动这段先跑
  `bash deploy/update-mirror-sync_prune_test.sh`（纯本地，不碰网络与真镜像目录）。
  **服务器上跑的是一份副本**（`/www/wwwroot/update/desktop/update-mirror-sync.sh`，cron 每小时 :17），
  合并 PR 不会让它生效，要 scp 覆盖过去。
  **选版不用 `releases/latest`**：那是仓库级「最新」，正式 pack release 也算数
  （2026-08-19 实测顶掉应用版 2.5 小时，脚本连挂三轮、镜像停更）。脚本从
  `/releases` 列表挑 tag 形如 `v<数字>` 的正式版；pack-release.yml 那边同时标
  `prerelease: true` 双保险。latest.json 落地后会回调官网 `/api/revalidate-release`
  （配置在服务器 `/etc/aiworkdeck/mirror-sync.env`，token 与官网 env 同值），
  让 /start 下载链立即刷新；没配置/回调失败靠页面 `revalidate: 300` 兜底。
  **传下载桶只传有变化的文件**：每个文件传完后的修改时间、大小、ETag 与 SHA-256 记在服务器的
  `/var/lib/awd-mirror-sync/state.json`，规则写在脚本「OSS 直传」那段注释里。上传前先验 `manifest.json` 的签名并按它核
  安装包与 latest.json，对不上就不传，走拨测脚本 `/usr/local/sbin/site-probe.py` 的邮件和短信告警。
  清理旧包是逐个删：服务器上缺了 latest.json 列出的安装包，就一个都不删并告警。
  新清单先验签再换，没通过就保留官网原来那份；取到清单却没有 `.sig`，同样保留原来那份、告警，这一轮什么都不传；只靠 `.sig2` 通过的照常用，但会告警。
  人手动跑（`FORCE=1` 或退版本）撞上另一次在跑，会说明没有执行并返回非 0。
  所以：给 latest.json 加字段要同时改 `check_latest`；更新公钥增减要同时改脚本里的 `UPDATE_PUBKEYS`；
  版本往回退（含撤回最新 Release、给旧版本线发补丁）要在服务器上跑一次
  `ALLOW_DOWNGRADE_TO=<版本> FORCE=1 bash update-mirror-sync.sh`（记录丢了又要退版本，做法见脚本注释）；换回旧脚本再装回来之前，先把 state.json 改名移开。
  服务器要有 OpenSSL 3 和 ossutil 1.7。改动后跑 `bash deploy/update-mirror-sync_oss_test.sh`（ossutil 是假的，不碰网络和真桶）。
- 官网部署在独立仓库（website/，gitignore 掉）。服务器地址与登录方式见私有运维手册 `EXTERNAL_SERVICES.md`，不入库。

## 隔离实例：AWD_HOME（dev-board#1713，问题 20）

同一台机器上跑演示 / 测试 / 复测实例的正式办法：`AWD_HOME=<目录>`。它就是这个实例的「家」：

- 数据目录（原 `~/.aiworkdeck`：prefs.json、overlay、logs、packs、models、H2 库、license/account…）→ `<AWD_HOME>/.aiworkdeck`；
- Electron userData → `<AWD_HOME>/userdata`（命令行显式给了 `--user-data-dir` 时以命令行为准）；在 `requestSingleInstanceLock` 之前设，所以和默认实例互不顶替；
- 后端 JVM 加 `-Duser.home=<AWD_HOME>`（后端所有 `${user.home}/.aiworkdeck` 跟过来，包括 H2 URL 与 `security.license.dir` 默认值）；四个 Python 服务、模型下载、pptx alembic 子进程的 `HOME`/`USERPROFILE` 指到 `<AWD_HOME>`；
- 后端复用按 home 区分：设了 AWD_HOME 时 build 指纹带 `@home-<sha256 前 12 位>` 后缀，`decideReuse` 见到不同 home 的后端一律 `skip`（两个方向都是），不会连到别的实例的后端读到别人的数据；
- 应用内更新关闭（`updatesDisabledReason` 返回 `AWD_HOME`，同问题 90）。

overlay 自愈回滚计数也按实例区分（问题 21）：`overlay/<major>/current.json` 的 `bootFailures` 旁边记 `bootFailureInstance`
（= 记账实例的 userData 路径，经 service ctx `instanceId` → `bootOverlay.context` 传入），上一次失败来自别的实例就从 1 重新数，
只有同一实例连续两次启动失败才回滚；实例自己在退出中（`services.closing`，SIGTERM/⌘Q 打断启动）造成的启动失败不记账。

不设时行为完全不变。用法（macOS）：`AWD_HOME=/tmp/awd-demo "/Applications/AI WorkDeck.app/Contents/MacOS/AI WorkDeck"`，
或 `open -n --env AWD_HOME=/tmp/awd-demo -a "AI WorkDeck"`（`-n` 才会再开一个实例；`open` 不传当前 shell 的 env，必须用 `--env`）。
Windows：`set AWD_HOME=D:\awd-demo && "%LOCALAPPDATA%\Programs\AI WorkDeck\AI WorkDeck.exe"`。

**地雷**：主进程所有数据路径都必须走 `desktop/main/awd-home.js` 的 `dataDir()`；`tests/awd-home.test.js` 有扫描契约，
`main/` 里出现 `getPath('home')` 或 `'.aiworkdeck'` 字面量就红。主进程自己的 `os.homedir()` 刻意不改——废纸篓保护（file-service）、
完全磁盘访问探测（permissions-service）、用户字体目录（system-fonts）说的都是真实主目录。
未覆盖：dev 态后端固定 9696 且不验指纹（restart-backend.sh 那套），AWD_HOME 只对打包态后端隔离；macOS 的 ShipIt 缓存
`~/Library/Caches/com.aiworkdeck.desktop.ShipIt` 不随 AWD_HOME（更新已关，不会写）。

## 已知地雷

- CI 签名→冒烟→打包顺序不可乱（PR#176）。
- 发版有个跨仓的时间差：镜像脚本删旧包 vs 官网页面 ISR 缓存。两边任何一边改保留策略/缓存时长前，先看 `deploy/update-mirror-sync.sh` 里 prune_old_installers 的注释。
- macOS CI 红要当真查（Apple 协议过期事件后恢复）；`--admin` 合并与 worktree 删分支技巧见 ci-macos 记录。
- iCloud 驱逐会掏空本地文件（打包/测试环境两次踩）；EMFILE 用抬 ulimit 解。
- **iCloud 上「读一下」不是免费的**：被驱逐的文件是 dataless 占位，`stat` 秒回真实大小但
  `st_blocks=0`，**一 read 就同步触发下载**（本机实测 23KB 文件首次 read 耗 1.28 秒，延迟
  决定、与大小无关）。所以凡是「扫用户文件夹」的代码只许 stat，绝不许顺手读内容——
  `LocalRootWatchService.WATCH_FILE_HASHER` 就是为此把 DirectoryWatcher 的默认内容哈希
  换成了 mtime 哈希（默认值会在建立监听时把整棵树逐字节读一遍，等于打开项目就把整个
  文件夹从 iCloud 拉回来）。回归用例 `LocalRootWatchServiceTest`，拿命名管道当"未下载文件"。
  已知仍会读穿全树的是版本记录的 `git add .`（JGit 必须读内容才能存 blob），但它被
  `repoService.isInitialized` 挡着，只有开了版本记录的项目才走到。
- worktree 冷启动跑双 e2e 完整配方见 v0.7.7 发版实录；worktree merge 报 stash failed 用 cherry-pick 绕。
- 坏 pnpm node_modules 遇到过——本项目一律 npm。
- 分支保护拦 gh pr merge 时权宜 = 用户网页点 Bypass rules and merge（白名单未配成）。
- `docs/` 在 .gitignore，入库要 `git add -f`。
- **Electron 主进程禁用 `spawnSync`/任何同步阻塞调用**：v0.21.0 新机首启 10-30 秒无窗口、
  Dock 弹强制退出的根因是 `pptx-service.js` 的 `prepare()` 用 `spawnSync` 跑 alembic 迁移——
  这一步冻住的是**主进程**，Node 事件循环停摆等于整个 app 失去响应，系统据此判定"无响应"。
  改成 `spawn` + Promise 等 `exit`（模式抄 `pysvc-runtime.js` 的 `extractTarOnce`），语义不变
  （非零退出码报错、stderr 截断）。同理，首启解压进度窗（`main.js` 的 `ensurePysvcReady`）
  不能在解压完就销毁——后面 `createServices→allocatePorts→startEager` 还要拉起 Java 后端等
  本机服务，这段同样耗时且此前完全没有 UI；真正销毁要挪到 `createMainWindow()` 之后
  （挂在主窗口 `ready-to-show`，避免双窗口叠加闪烁），窗口本身在这期间只切文案不重开。
  `startEager` 逐个 `await` 也一样是白等：各服务端口已在 `allocatePorts` 统一分配好，
  互相没有启动时序依赖，串行只是把首启时间累加，已改 `Promise.all` 且保留单服务失败互不影响。

## 验证（改本领域自身时）

- 写作辅助（dev-board#538）：CI 跑 `frontend npm run test:completion`（本地提取/排序、资料转换、宿主范围与客体交互）；`test:lowa-completion` 与 `test:writing-ui` 需真实 LOWA 载荷，覆盖位置令牌、中文输入、明确查询预览、资料插入与撤销。第三方响应使用测试资料，不在回归中自动消费查询额度。
- 正式桌面首启验收须隔离 Electron profile、Electron 数据目录、JVM `user.home` 与后端端口，避免覆盖已安装应用或读写真实用户数据；确认无旧 pysvc 解压窗口、可选组件提示正常。写作辅助首启回归不安装可选组件或调用付费 AI；组件功能另有原生运行时冒烟检查。具体启动手段可随发布环境调整，验收结果须来自正式产物。

- 服务生命周期测试必须注册失败路径的清理（`t.after` / `stopAll`）；就绪断言应在有界时间内验证真实响应，不能让一次 250ms 端口探测失败后遗留假服务拖满 CI 超时。v0.38.0 首轮 Mac 构建曾因此超时，回归与修复记录见 dev-board#546。
- 改 workflow：推 PR 触发 windows 矩阵先验；mac 变更合并后用手动 workflow_dispatch 验证。
- 改构建脚本：本地跑对应脚本 + desktop `npm test`（pysvc-runtime 有覆盖）。

- 2026-09-07 桌面剪贴板回归：`test:desktop-e2e` 覆盖系统复制→IPC采集→卡片→确认删除→数据库消失，原剪贴板仅暂存内存并条件恢复。macOS CDP键盘模拟要在KeyA/KeyC附带`commands: [selectAll]/[copy]`，否则修饰键发送成功但原生编辑动作不执行（选区仍0），会伪报采集失败。
- 全应用J2/J11按已恢复的团队案件库取回入口走真实鼠标；不再以旧SHOW_CLOUD_ACCEPT=false口径断言或强开组件状态。

- 即时审校（dev-board#547）：CI `test:inline-review` 覆盖宿主版本围栏、手动 AI 与 guest 中英文交互；`test:lowa-inline-review` 使用原生浏览器计时器并验证真实定位/修订/撤销，桌面 `tests/desktop-e2e/writing.mjs` 验证中文输入后本地规则自动启动。

- 写作交互复测（dev-board#538/#541/#547/#549）：CI 增加 `test:insight` 覆盖链接预览、来源失效、目标已在后台时的分屏路由。`test:writing-caret` 可配 `LOWA_E2E_DPR=2` 在引擎启动前模拟 Retina，验证正文提取→光标菜单→Tab→撤销；`test:lowa-link-preview` 使用真实 Ctrl/Cmd 鼠标点击覆盖外链、书签和 REF。完整桌面用例要求 `WRITING_E2E_ROOT` 指向独立后端 cwd/user.home，复制壳并在 main 前隔离 Electron home/profile，避免接触用户资料。
