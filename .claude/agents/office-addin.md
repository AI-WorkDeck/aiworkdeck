---
name: office-addin
description: Microsoft Office 与 WPS 插件领域。任务涉及 Word/Excel/PPT 任务窗格插件（office-addin/）、manifest、Office.js、WPS 加载项（wps/ 壳、wpsExecutor、publish 安装页）、插件与后端的对话/上下文契约、sideload 调试时，先读本文档再动代码。
---

# Office 插件 领域地图


## 先读哪份参考文件（索引与各文件的红线）

本文件只留每个任务都用得上的内容：插件形态与发布要点、与后端的通用契约、云后端必配项、新增工具的步骤、验证命令、安装器与 Mac 真机测试。单个机制的说明在 `.claude/agents/ref/office-addin/` 下，**动手前先打开对应的那一份**（跨主题就开两三份，不必全读）。

- 别处写「见 office-addin.md 某一节」而这里没有时，用小节名或卡号搜：`grep -rn "关键词" .claude/agents/ref/office-addin/`。标「（节选）」的是同一节拆开的一部分。
- **新功能的说明写进对应的参考文件**，不写进本文件；新增一条红线时，在下面那份文件的条目里用一句话点名。
- 参考文件不带 frontmatter（带 `name:` 会被当成 agent 加载）。本文件的大小由 `scripts/check-readme-links.mjs` 限制。
- `brand.md`：产品名、加载项 id、地址、图标来自品牌目录 `brand/`。红线：文案写 `[[brand]]` 等令牌；`manifest.xml` 与 `wps/*.xml` 是模板，只用构建产物；`vite.config.js` 里品牌工具必须运行时载入；改动后用 `acme`、`onesite` 各构建一次并跑 `check-output.mjs`。
- 改一个 `office_*` 原语要同时看：宿主那一份（`word-editing.md` / `excel.md` / `powerpoint.md`）、WPS 那一份（`wps-word.md` / `wps-et-wpp.md`）和 `tool-bridge.md`。

**账户、隐私与界面**

- `login.md`：密码登录、首次设密、验证码、会话签发、人机验证、受限网络。红线：登录后绝不吊销那枚 Key；受限 setup 状态不能写进 localStorage；初始配置到达不能把 password 或 setup 踢回；人机验证 token 一路透传到官网，加载失败不等于免验证；Turnstile 必须显式 `theme: 'light'` 与 `size: 'compact'`；不复用桌面端的 `/api/account/login`。
- `privacy-and-context.md`：会话隐私、正文缓存与任务恢复、文档上下文、`get_text` 分页、附件与视觉降级。红线：缺正文的任务明确中断，不按裸提问继续；`forStorage` 的复制游标与搜索游标分开，且必须幂等；没有来源元数据的历史不猜归属；视觉降级提示自成一个 ref，且必须消费 `defaultModel`。
- `taskpane-ui.md`：任务窗格组件、配色与层级、设置页、许可告示、主体告示词典。红线：许可告示留在 `#app` 之外、用原生 `<details>`、两份页脚逐字相同；人机验证的两个节点留在 v-if 之外；口令登录链接留在所有分支之外；composer 不设 z-index；付费不进任务窗格；`/api/account/*` 是机器级，不换回去；云后端部署注意也写在这一份：国际站服务钉 JRE 21，大 jar 换入前先核 sha256。
- `language-and-cards.md`：界面语言链、文档通称、懒建项目名、ask_user 提问卡。红线：提问卡三处格式一起改；不在模块顶层把 `t()` 的结果存进常量；文档通称绝不进 `documentKey`；懒建项目名只做展示映射、不改库，两端字面量同步；云后端的全局语言值谁也不能改，插件走请求级覆盖；同意卡的两个按钮和新加的卡片按钮都先过 `consentStillValid`，拿到这一次的新清单才放行。
- `appsource.md`：AppSource 提交包与认证政策。红线：提交包用不带 `--china` 的国际站变体，office.js 走微软全球 CDN；登录表单必须有 Sign up 入口与同意句；每条 `bt:String` 都要有 en-US Override。

**会话与通道**

- `session-and-sse.md`：SSE 连接、预连、断线恢复、插话、标签流解析、零正文兜底。红线：状态分 `generating` 与 `awaitingUser` 两档，等用户时必须解锁输入；解析器改动同时跑单发与逐字节两组用例；一个窗格同时只有一条会话，SSE 绑在它身上；403 且有落库消息时不许悄悄换会话 ID；三条失败文案不含「登录/未授权/请先」；`state_recovery` 必须消费，先清空再整块喂；退避复位不放在建连成功那一刻；零正文终态必须兜底；`sendTextDelta` 用 Jackson 序列化。
- `session-binding.md`：会话键按项目、宿主、文档分。红线：取不到宿主用 `'unknown'`，绝不回落 `'word'`；旧会话键不认领；取不到文档身份当成没变，不拿空值顶掉活会话。
- `cross-doc.md`：跨文件读写、窗格心跳、修订记录与撤销。红线：`conversationId` 的每一处赋值都走 `setConversationId`；跨文档写入留不下痕迹时不许落笔；宿主不支持的定位明确报错，绝不退回全文；`READ_ONLY_COMMANDS` 不能漏；`documentKey()` 在 `Office.onReady` 之后取；不调短过期时间；横幅不说「修订已标记」；登出先告别再注销。
- `project-and-transfer.md`：项目目录、归档绑定、跨设备传输入口、对话与文档镜像。红线：影子容器与完整桌面原件不能混同；传输报价没有币种就没有确认按钮，不从账户菜单借。

**工具与落笔**

- `tool-bridge.md`：执行器、宿主版本门槛、超时分级、锚点定位。红线：一次调用做 N 件事的原语必须进超时表，否则内容会写两遍；写入超时不许直接重试，先读取核对；绝不自造坐标；`revisionIndex` 每次重新读，不缓存。
- `batch-and-pass.md`：`office_replace_batch`、整篇分段过卷（OfficePass）。红线：Office 与 WPS 共用一份入参校验；切的必须是模型看到的那一份字节；120 步是硬上限；清状态只挂在取消路径；Office 靠活 Range，WPS 用裸偏移、整批从右到左，偏移与 Find 不混跑。
- `word-editing.md`：Word 面查找替换、最小编辑、标准格式、编号、表格、页眉页脚。红线：改颗粒度不许动最终文本；标准格式三处数值逐字一致；修改后恢复用户原有的修订开关；没给 text 就不动页眉页脚文字；中文编号只能手写；留不下修订痕迹的写入，落笔前必须过 `requireUntracked`，律师没同意就一字不写；整条消息只有命令才算要求接受 / 拒绝修订；`answerStatus` 那一行不许删；新增只读命令要登记进 `isReadOnlyCommand`；受保护文档里没报错不等于做成；整份只读与最终版不给「只写批注」；窗格不显示英文错误码；选「不要动」时发出前现读剩余修订，且只能说正文；示例合同只插进空白文档。
- `excel.md`：Excel 读取、批量替换、排序、条件格式、保护，含 WPS 表格共用的部分。红线：读取截断发生在过桥之前；删除工作表前先查总数；安全动作不静默降级；条件格式的语义是替换；批量替换必须能回退；插行时非空行的格式不动；不用 Copy + PasteSpecial；散点替换不用 `excel_set_values` 整块回写。
- `powerpoint.md`：PPT 文字、插页、分组与版本门槛。红线：不绕过 `requirePptTextApi`；`ppt_replace_text` 只改命中的那一段；不用 preview-only 的 `AddSlideOptions.index`；1.8 不可用时只收顶层、不报错。
- `native-files.md`：`file_*` 新建、打开、另存与身份边界，Excel 原生验证。红线：文件命令不进 Word 前缀分流；跨窗格一律拒绝 `file_*`；create/open 成功后锁住本轮后续命令；真正的新副本不套首次保存分支；`FileSystem.Exists` 严格为 false 才写；超时不等于没执行，不盲目重放；不把 Office 的通过记录算到 WPS 头上；上传失败时，回执有 `uniquePath:true` 才彻底删掉刚建的空记录。

**WPS**

- `wps-shell.md`：WPS 加载项的壳、publish 页、在线模式分发、宿主判定、通用规则。改 WPS 任何一面前先读。红线：上层只 import `hostBridge.js`；不依赖 `wps.Enum`；壳文件 no-cache；不用 `Application.Name` 判宿主；`close()` 里先记 `wasReading` 再 abort；颜色是 BGR，必须过转换函数；给用户的话术必须带上重启。
- `wps-word.md`：WPS 文字面的 Find、偏移换算、格式合并、重绘。红线：`pinFindStrictness` 逐项钉死；全部命中先校验再落笔，对不上就当没找到；四条断 run 规则一条不能少；重绘必须在 finally 里恢复；不照搬 Word 的 255 与不跨段口径。
- `wps-et-wpp.md`：WPS 表格与演示面。红线：单格区间不用 SpecialCells；Sort 参数显式传满 12 位；破坏性写入全部校验完再动手；大区域先 `Resize` 再取 `Value2`；`Count` 不写在 for 的条件位。

职责边界：`office-addin/` 目录下的 Office Add-in（任务窗格 UI、Office.js 文档访问、与后端的连接/对话链路、office_command 执行器）。总 spec 见 `docs/superpowers/specs/2026-08-06-office-addin-and-memory-sync.md`（Phase B 脚手架、Phase C 工具桥+会话能力过滤、收尾包 Excel/PPT 宿主+SSE 重连+awdk 直连+部署脚本已落地；Phase D 云后端生产化已于 2026-08-07 部署：官方托管实例 addin.aiworkdeck.com，profile=`application-cloud.yml`，部署材料与实录见 `deploy/cloud/README.md`，配置口径见 licensing-billing.md）。SSE/编排契约本体属 ai-chat 领域；office_* 后端桥（OfficeBridgeService/OfficeEditTools/能力过滤）详见 `.claude/agents/ref/ai-doc-bridge/office-bridge.md`「第二条桥」一节。

## 关键文件

- `office-addin/manifest.xml` — XML add-in only 清单（不是 unified JSON）。Hosts=Document+Workbook+Presentation（Word/Excel/PPT 三宿主，VersionOverrides 各有 ribbon 按钮）；开发态 URL 全指 `https://localhost:3000`，部署用 build-manifest.mjs 生成替换版。改后跑 `npx office-addin-manifest validate manifest.xml`（Version 必须 >= 1.0，低了直接判非法）。
- `office-addin/scripts/build-manifest.mjs` — 生产部署产物生成器（node 内置模块）：`npm run build:deploy -- --url https://addin.yourfirm.com [--china]` 出 `dist-deploy/`（dist 页面 + 替换 URL 的 manifest）；`--china` 把输出里 taskpane.html 的 office.js CDN 换成世纪互联 `appsforoffice.cdn.partner.office365.cn`（源文件永远指全球版 CDN，dev 流程不变）。
- `office-addin/taskpane.html` — 入口页。**office.js 必须从微软官方 CDN 以 script 标签引入，绝不打包进 bundle**（微软明令禁止自托管/打包）。
**2026-08-25 体验大改（PR#594，dev-board#147-150）**：流式渲染前导空白守卫（与桌面端 useAgentStream 同口径，改解析路径必跑 streamRender.test.js）；bubble_end 标 done+durationMs（界面「已完成 · N 秒」）；发送前 `connection.reconnectNow()` 等 emitter 挂上再 POST（退避窗口丢终态的根治）；office_command 执行/回传全链 try/catch、失败详情落 chip.error 用户可见；历史会话面板（GET /api/ai/conversations + switchConversation 复用回灌语义）；技能面板与模型选择器（skillIds/model 随 postChat 上送，均为后端既有字段）；「附带正文」改文档名 pill，不附带时仍上送 activeContext 壳（id/name/fileType，readDocumentMeta）——壳不上送则后端 office 工具指引整段不注入。officeExecutor：insert_text 锚点跨段自动按插入方向取段降级（pickAnchorFallback）；**replace_text 跨段快速失败**（自动降级会把多段替换文本塞进单段造成重复，有意不做）。**云后端 skill 部署**：两台 addin 主机 /opt/aiworkdeck/cloud/skills-builtin + env AI_SKILLS_BUILTIN_DIR（此前云端零内置 skill）；启停状态在 system_setting 的 ai.skills.disabled/seeded（云上启用 listing-pathway 与 shareholder-meeting-verification，依赖本机服务的 5 个禁用）。
- **发版硬步骤（2026-08-19 维护者定）**：每次桌面端发版都必须重建并上架这对 pkg+exe（自 v0.21.0 之后的发版起强制），流程见 `.claude/agents/eng-infra.md` 发版链路第 4.5 步。
- `office-addin/installer/` — 独立安装器（2026-08-19 起，AppSource 之外的分发路）：`npm run build:installers` 产出 macOS DMG（内含用户态安装器 .app，swiftc 编译，把生产 manifest 拷进三个 Office 容器的 `wef/`；Gatekeeper 测试口径红线见 installer/README.md——合成 quarantine 串不许用 0087 标志位，验收以浏览器真实下载为准）与 Windows NSIS exe（`HKCU\...\WEF\Developer` sideload 键，免管理员）。版本号取 desktop/package.json；产物上传服务器 `/opt/aiworkdeck/cloud/web/office-addin/dl/`（2026-08-24 起国际站 addin.workdeck.ai 同样铺 taskpane 资产——用不带 --china 的 dist-deploy 变体；两台 addin vhost 已开 access_log /www/wwwlogs/addin.*.log）（稳定名 `AI-WorkDeck-Office-Addin.dmg/.exe` 是指向带版本文件的软链）。两个安装器都只带 manifest，功能更新全在服务端，manifest 结构变更才需用户重装。坑：makensis 需要 UTF-8 locale（构建脚本已内置 LC_ALL）。**mac 不许用 pkg**：macOS 26 起容器保护直接拒绝 root 安装脚本写 Office 容器（dev-board#68，v0.21 时代的 pkg 从未真正装成过）；写 wef 只能在用户会话内做，且验证必须走真双击链路而不是 Terminal 手跑。.app 自动走 Developer ID Application 签名（证书在维护者钥匙串，备份 fastlane/certs/devid-app-local.*），给齐 NOTARY_* 三个环境变量则 DMG 自动公证+装订（配方见 installer/README.md）；exe 仍未签名。**2026-08-30 安装器 UI 重设计**：mac 侧 `mac/main.swift` 从纯 NSAlert 改成单窗口 AppKit UI（440x580，`NSAppearance(named:.aqua)` 锁 light 外观，配色对齐 uni.scss 的 awd 令牌）——三宿主 Word/Excel/PowerPoint 各一行状态点，安装改由「开始安装」按钮触发而不是启动即写（TCC 授权弹窗因此有上下文），成功/需授权两种终态在窗口内换文案+按钮而不是弹一串 Alert；**安装机制一行未动**（读内容重写避 quarantine、TCC 拒绝时 reveal DMG 根目录 manifest.xml 兜底）。win 侧 `win/installer.nsi` 重写成 MUI2 品牌向导：中英双语 LangString 按系统语言自动选（`MUI_LANGUAGE "SimpChinese"`/`"English"`），侧栏/页眉 BMP + `installer.ico`（PNG 条目 ico，NSIS 3 直接嵌），`VIProductVersion` 文件属性；**刻意不设目录选择页**（装的只是一份清单文件）；构建期新增 `-DARTDIR=` 由 build-installers.mjs 传入。两端美术源在 `installer/art/`（三个 HTML）+ `installer/render-art.mjs`（headless Chrome 截图 → ImageMagick 转 24 位 BMP3 + sips 出 win 图标/DMG 背景 1x2x PNG；依赖 Chrome/ImageMagick/sips，产物入库，维护者改美术时手动跑，CI 不需要）。build-installers.mjs 的 DMG 打包新增背景排版：stage 里放 `.background/background.tiff`（构建时 tiffutil 从入库 1x/2x PNG 合成 hidpi TIFF）→ hdiutil UDRW → Finder osascript 排版（窗口 660x442，图标位 app(330,200)/manifest.xml(572,316) 与背景图光晕联动）→ **轮询 `.DS_Store` 出现 `icvp` 记录，确认 Finder 异步落盘完成才 detach**（不等就封盘会把空壳 .DS_Store 封进只读 DMG，排版白做且无报错，实测踩过）→ UDZO；Finder 自动化被拒或锁屏时降级为朴素 DMG，不阻断构建；`.DS_Store` 用本机 Finder 写而非 dmgbuild，正是避开桌面端同期发现的 pBBk 兼容性问题（见 ref/eng-infra/mac-dmg.md）的做法。WPS 网页安装页（`publish/`）本轮刻意未动。**2026-08-31 win 侧再升级为搜狗式一键 UI（dev-board#339）**：`win/installer.nsi` 换装与桌面端共享的 `desktop/build/win/awd-oneclick-ui.nsh` 引擎（大卡片一键安装→右上角进度小卡→完成卡提示重开 Office；不开 AWD_UI_DIR_CHOICE 即无目录展开），位图由 `desktop/scripts/render-oneclick-art.mjs --product addin` 构建现场渲染到 `installer/win/generated/`（不入库），build-installers.mjs 传 `-DAWD_UI_ENGINE/-DGENART/-DLEGALBASE`（法务链接随 --url 站点派生）。老的 MUI LangString 欢迎/完成页删除；`installerHeader.bmp` 仅供卸载器页眉；改卡片布局要同步引擎 AWDUI_* 常量与 oneclick-*.html。
- `office-addin/taskpane/lib/wordDoc.js` — 宿主检测 `detectHost()`（word/excel/powerpoint）+ 宿主感知的 `readActiveDocument()`：Word=正文纯文本、Excel=活动表已用区域 TSV（上限 2000 行）、PPT=各页形状文本（上限 100 页，需 PowerPointApi 1.4）。
- `office-addin/assets/` — 16/32/64/80 图标，源自 `desktop/build/icon.png`（sips 缩放），构建时拷入 dist 根（URL 无 /assets 前缀）。
- `office-addin/vite.config.js` — 端口 3000；自动读 `~/.office-addin-dev-certs` 证书启 https；`publicDir: 'assets'`；
  **构建期 `base: './'`（dev 仍是 `/`）**——dist 会被托管在子路径下（官方云是 `/office-addin/`），
  默认的绝对 `/assets/...` 会打到站点根、被 SPA 回退顶成 index.html，任务窗格白屏（2026-08-07 真机踩过）。

## 核心契约

- **鉴权**：awdt_ 设备令牌放 `X-Session-Id` 请求头（后端 `getUserIdFromSession` 前缀解析）。连接测试 = `GET /api/projects/my`。桌面端生成 awdt_ 的界面在 userprofile「插件访问令牌」分组（走 `POST /api/auth/device-token/issue-local`，仅 local-mode，见 licensing-billing.md）。
- **对话**：`POST /api/agent/chat` + `GET /api/agent/connect/{cid}` SSE（fetch + ReadableStream）。conversationId 优先服务端签发（`POST /api/agent/conversations`，body `{projectId}`，契约与后端并行分支约定），404/失败静默回退客户端 `conv-<毫秒>`。

## 已知地雷

- **第一次用的示例合同（dev-board#2750）**：`lib/sampleContract.js` + ChatView 空态。仅微软 Word：空白文档给「用一份示例合同试试」，有内容的文档给「看看我打开的这份文件」；发过一次消息后不再出现（本机键 `awd.firstUseDone`）。插入前再判一次空白（正文、图片、表格都没有才算），有内容一律不写；插入时临时关修订，示例正文不算修订，插完恢复原设置。示例文件在 `office-addin/assets/sample-contract-*.docx`，与后端 `resources/samples/` 同源。

- 错误响应不得带 code=4010（PR4-0 起主前端只认 code=4010 判定未登录清会话，已不做「登录/未授权/请先」子串匹配；licensing 领域红线）。插件**自造**的文案统一说「连接未就绪/令牌无效/账户直连失败」，awdk 失败不透传服务端原文。**唯一的例外是账户登录那两条**（`api.js` 的 `postAnonymous`）：「验证码错误或已过期」「账号或密码不正确」是用户唯一能据此改正的信息，换成自造的通用文案等于把界面做成哑巴，所以原样透传。信封侧的 4010 红线不受影响（后端护栏 `AuthControllerHardeningTest.accountLoginNeverEmits4010`）。
- 全局禁 emoji；包管理 npm 不是 pnpm。
- 部署期 CORS：插件正式 Origin 要进 `security.cors.allowed-origins`；local-mode 下 LocalModeAccessFilter 用同一份白名单硬拦非 GET 跨站请求。`security.cors.allow-all` 绝不能开。localhost/127.0.0.1 默认放行，开发态零配置。
- **云后端的必配项清单**（官方实例 addin.aiworkdeck.com 已于 2026-08-07 按此清单上线，配置落在
  `application-cloud.yml`；再起新实例照这张单子过一遍）：
  `security.local-mode=false`（默认）、`security.registration-mode=closed`、`security.awdk-login-enabled=true`、
  `security.conversation-issuance-required=true`、`security.cors.allowed-origins` 填插件正式 Origin，
  以及环境变量 **`AWD_PLATFORM_KEY_SECRET`**（per-user 平台 AI 密钥的落库加密密钥，任意高熵串，
  例如 `openssl rand -base64 32`）。**最后这条是启动强不变式**：`awdk-login-enabled=true` 而它缺失时
  服务直接拒绝启动（`PlatformAiKeyCipher` 构造器，licensing 领域地雷 17），刻意不做明文降级。
  它与官网侧的 `AWD_KEY_ENCRYPTION_SECRET` 是两把互不相干的密钥，别复用同一个值。
- Office 只加载 https 任务窗格：dev 证书 `npx office-addin-dev-certs install`，vite 配置自动拾取。
- **新增 office_* 工具有 CI 对拍**（dev-board#806）：`node scripts/check-tool-parity.mjs` 把两族按「同一件事」配对，
  **对两族全覆盖**——新加一个编辑工具而没在 MATRIX 里配对、也没进 `LOWA_ONLY`/`OFFICE_ONLY`（要写理由）就转红，
  逼着加工具的人回答「另一族要不要跟着加」。同一个脚本还查每个 skill 的 `allowed_tools`：一族列了、另一族没列即失败。
- **新增 office_* 工具四件套**：后端 OfficeEditTools 加 @Tool + officeExecutor.js 的 HANDLERS 加实现 + **wpsWordHandlers/wpsEtHandlers/wpsWppHandlers 对应那一面也加实现** + COMMAND_DISPLAY_NAMES 加中文名，**并在 COMMAND_HOSTS 标宿主**。WPS 文字会话的 officeHost 同样是 `word`，所以只在 Office 面实现的 Word 工具会让 WPS 用户拿到 `unsupported command`。没有客户端实现的远端工具 = 30s 超时空转（PptxEditTools 教训）。**「一次调用做 N 件事」的命令还要进 `OfficeBridgeService.ACTION_TIMEOUT_SECONDS`**（`replace_batch` / `apply_standard_format` / `excel_replace`）：平超时的症状不是报错，而是后端先放弃、模型重发一次把同一批改动做两遍。**同一条教训的另一面（dev-board#799）**：无前缀工具里有一批的收尾要桌面 LOWA 前端配合（发 open_file / reload_file / text_reload_file / ppt_config），它们在任务窗格会话里恒可见却是纯空转——`pptx_generate` 还会回一句「已唤起 PPT 生成配置界面…等待用户操作」，而那个界面在插件里根本不存在，模型就此停住、最终告诉用户「请在弹出的界面里选择」。现在这类工具用 `@ToolMeta(requiresHost = LOWA)` 自己声明，任务窗格会话既不下发规格也分发不到；**只读面没动**（`pdf_list_files` / `pdf_inspect` / `pptx_inspect_format` / `pptx_list_files` 照常可见）。清单与绊线在 `ToolDeclarationContractTest`。**工具名前缀决定宿主可见性**：Excel 面必须 office_excel_*、PPT 面必须 office_ppt_*，其余 office_* 归 Word——起错前缀会漏进错误宿主的会话（死路径）。
- 世纪互联 CDN 替换只发生在 build-manifest.mjs 的输出目录——别把源 taskpane.html 的 office.js 地址改掉。

### 2026-08-30 三端双边根因修复（dev-board#285/#286/#287/#288）

孙川真机反馈的三个症状（「PPT 文件不在可编辑列表中」/「未找到锚点文本」/空白气泡标「已完成 · 111 秒」），
经北京云后端**生产日志实证**是同一个根因，不是三个 bug（见 ref/office-addin/session-and-sse.md「两个任务窗格共用一个 conversationId」）：

## 验证

- `cd office-addin && npm install && npm run build`；manifest 校验（dev 与 dist-deploy 两份）见上。
- 整篇过卷（dev-board#422）：后端 `mvn -f backend/pom.xml test -Dtest='OfficePass*Test,OfficeEditToolsTest,AgentOrchestratorPassDepthTest,ContextAssemblerServiceTest'`；插件端 `node --test office-addin/taskpane/lib/passProgress.test.js`。
- get_text 分页（dev-board#806）：`node --test office-addin/taskpane/lib/textPaging.test.js office-addin/taskpane/lib/officeGetTextPaging.test.js`（切法 + 两个家族的接线）。
- Word 面补齐的三条命令：`node --test office-addin/taskpane/lib/officeWordFaceGaps.test.js`（Office 面）与 `wpsWordHandlers.test.js` 末尾那组（WPS 面）。
- 两族对拍（含 skill 白名单）：`node scripts/check-tool-parity.mjs`（已进 CI 的 spdx-check job）。
- 批量改写（过桥量与安全不变式）：`node --test office-addin/taskpane/lib/officeReplaceBatch.test.js`（Office 面，带 Word.js mock，会打印逐处 vs 批量的 sync 次数对照）与 `node --test office-addin/taskpane/lib/wpsWordHandlers.test.js`（WPS 文字面）。
- 会话与通道一致性（dev-board#764）：`node --test office-addin/taskpane/lib/chatSessionExcelBridge.test.js`（带 Excel mock 的端到端：签发一条会话、SSE 与 chat 同一条、两条 office_command 落到假工作簿并收尾）。
- 标签流解析：`node --test office-addin/taskpane/lib/sse.test.js`（Node 自带 test runner，无需 npm install）。
- 对话按文档绑定（dev-board#767）：`node --test office-addin/taskpane/lib/docIdentity.test.js office-addin/taskpane/lib/chatSessionDocScope.test.js office-addin/taskpane/lib/settings.test.js`（**需先 `npm ci`**，chatSessionDocScope import 了 chatSession→vue）。三条病灶各有对应用例，改这条链前先把它们各还原一次：旧键继承加回 `loadConversationId` → 「存过盘但没开过插件的文档」转红；`docPersist()` 恒 true → 「新建未保存的文档」两条转红；`sessionIdentityKey` 去掉 docScope → 「窗格里换了文档」「另存为新名」转红。
- 界面语言链（dev-board#713）：插件端 `node --test office-addin/taskpane/lib/appLanguage.test.js`（**需先 `npm ci`**，它 import 了 chatSession→vue）；后端 `mvn -Dtest='AppLanguageScopeTest,AppLanguageRequestFilterTest,AddinRequestLanguageTest' test`。
- `npm run build:deploy -- --url https://addin.example.com --china` 后检查 dist-deploy/manifest.xml 无 localhost URL、taskpane.html 用 partner.office365.cn CDN。
- **双主站各要一份自己的 Office 插件产物与安装器**（2026-08-29 发版后核对补的，此前两站都发国内那份）：托管地址被焙进包内 manifest，装哪个包就决定了任务窗格从哪个站加载、用哪个 office.js CDN——国际用户装国内包会整条链路绕回北京（实测 office.js TTFB 相差约 38 倍）。品牌站地址（SupportUrl / GetStarted.LearnMoreUrl，出现在 Office 加载项信息面板里）由 `build-manifest.mjs` 的 `BRAND_SITE_BY_ADDIN_HOST` 按托管 host 派生，私有部署用 `--brand-url`。安装器两份文件名相同，**必须用 `--dist` 分开输出目录**否则静默覆盖：`node installer/build-installers.mjs --url https://addin.workdeck.ai/office-addin --dist office-addin/installer/dist-intl`。官网侧对应 `siteConfig.addinOrigin` 与 `offersWpsAddin`（国际站不提供 WPS）。
- sideload 手测清单与步骤全在 `office-addin/README.md`（Word 工具桥场景 + Excel/PPT 场景 + 断线重连/awdk 连接场景）。
- 后端单测（JDK 21）：`mvn test -Dtest='ContextAssemblerServiceTest,InlineContentCacheTest,OfficeBridgeServiceTest,OfficeResultControllerTest,ToolRegistryCapabilityFilterTest,OfficeEditToolsTest'`；连接/登录链路是 `mvn test -Dtest='AwdkLoginServiceTest,AuthControllerHardeningTest,AccountServiceTest'`。
- **设置页的连接链路要走完整条 UI**（原语级测试盖不住 Vue 的接线，见 feedback「验证要走完 UI 链路」）：`npm run build` 后用 `python3 -m http.server` 静态托管 `dist/`（`base:'./'` 决定了它在任何路径下都能开），另起一个桩后端实现 `/api/auth/account-login{,/send-code}`、`/api/auth/awdk-login`、`/api/projects/my` 并带 CORS 头，在浏览器里逐条跑「发验证码（含滑块）→ 错码 → 正确码 → 邮箱口令 → 粘 Key」（桩后端要实现 `/api/auth/account-login/captcha-config`——回真实的 `{provider:'aliyun',sceneId,prefix}` 才能验到滑块真的弹出来，回 `{provider:null}` 只能验到降级分支），判据是 `localStorage.awd_addin_token` 与视图是否切走。`main.js` 在没有 Office 全局时直接挂载，所以不需要真宿主。

### Mac 安装器瞬态失败（dev-board#1639）

`installer/build-installers.mjs` 使用独立临时构建目录；已有同名挂载点时拒绝，不强制卸载。仅 hdiutil create/detach 的 Resource busy 和 stapler staple 的 NSURLError -1001/-1005 最多重试3次（2/5/10秒），保留每次输出及最终失败；公证拒绝、其它错误不重试，装订后仍必须validate。原run41005659222三次失败分别为detach忙、已Accepted后CloudKit断连、create忙；未确认具体占用进程。验证：`node --test office-addin/scripts/installer-transient.test.mjs`；真实签名/公证和双地区安装包另以固定SHA CI产物验收。

## Mac 真机测试（Real-host testing on Mac）

来自 2026-11 真机 QA（`readiness/qa/QO-office`）。Mac 上往往同时装着正式版，测错窗格会直接动用户真实账号。

- **暂存清单要有独立身份。** 给 staging manifest 单独的 `<Id>` 和 DisplayName（含 STG），否则它和 AppSource 版、侧载的正式清单在功能区都叫「打开 AI WorkDeck」，窗格标题也一样。
- **测试期间把正式清单挪出 `wef/`。** Office 会加载 `wef/` 里的每个文件，不看扩展名，`*.bak-*` 备份同样生效（曾有与正式站同 Id 的 cn 备份在线）。备份一律放到 `wef/` 之外。
- **从「加载项 → 开发人员加载项」打开**暂存窗格（该弹层要真实鼠标点击一次；原生 `<select>` 菜单同理）。
- **打字之前先确认窗格标题带 STG**，不是 STG 就关掉，什么都不要发。
- **`AXValue` 不触发 Vue 的 `input` 事件。** 辅助功能赋值能让输入框显示文字，但 `v-model` 收不到；要真实粘贴或按键。
- **不要在用户可能正在用 Mac 时往前台应用打字。** 曾有 "T"/"fa" 漏进文档标题、一次登录被误提交。要么确认用户不在用，要么改用不抢前台的 AXPress 点按钮。
- 副屏在主屏左侧时 `cliclick` 的负坐标要写 `=-802` 形式。
- 合成测试文件（python-docx/pptx 默认模板）带日文主题字体，会产生逐字「字体属性」修订和 `lang="zh-CN"` 的字体差异，不是插件缺陷。
