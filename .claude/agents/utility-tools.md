---
name: utility-tools
description: 辅助小工具领域。任务涉及浏览器面板、截图/OCR、剪贴板、收藏夹、搜索、下载、语音 TTS、文件预览/插入时，先读本文档再动代码。
---

# 辅助小工具 领域地图

职责边界：工作台各辅助面板与桌面能力（浏览器/截图/剪贴板/收藏/搜索/语音/预览插入/OCR）。不含编辑器（doc-editor）、不含左栏布局本身（sidebar-shell）。剪贴板与文件缓存区的**免费额度**在本文档里讲执行方式，权益判定、entitlement 命名与账户连接见 `.claude/agents/licensing-billing.md`。

**Electron 45 剪贴板（dev-board#1624）**：`clipboard.read()` / `readText()` 为异步 API，读取内容为 ClipboardItem/Blob；轮询器必须串行等待并在停用时取消旧代结果，首轮读取完成后才能解除 priming，防止迟到读操作在重启监听后发出旧内容。PNG Blob 经 nativeImage 解码，macOS 文件列表读取 `text/uri-list` 并仅接受本地 file URL；保留原有图片优先、去重与 Windows 不捕获文件的边界。单测在 `desktop/tests/clipboard-watch.test.js`；真实系统剪贴板验证 `test:clipboard-compat` 只允许 GitHub 托管临时 runner，不能在用户桌面绕过环境保护。

## 分组清单（前端组件 / desktop 宿主 / 后端 API 三层）

**浏览器**：`frontend/src/components/BrowserPane.vue`；desktop `desktop/main/browser-views.js`（BrowserView 注册表）+ `desktop/main/main.js`（`makeBrowserView` 建 view 并接事件、window.open 拦截转工作区新 tab → 事件 `checkba:browser-open-new-tab`、全屏/黑屏兜底恢复、IPC handlers）；后端 `controller/BrowserProxyController.java`（GET /api/browser/proxy）。
浏览器面板的 view 没有 preload，保留 WebRTC（`webrtc-policy.js` 的 `default_public_interface_only`，不暴露局域网地址）；用户网站真做 ICE 收集时 macOS 防火墙可能弹窗，这是有意的。本应用其它界面拿掉了 RTCPeerConnection，见 eng-infra.md「启动不在网卡上开端口」。

**工具栏设计与输入（dev-board#1217）**：沿用共享颜色/尺寸令牌与 `ICONS`，导航、地址、页面动作分组；按面板容器宽度换行（480px 以下动作另行，360px 以下地址独行），不裁掉按钮。粗指针命中区为48px。工具栏仍参与文档流，加载线留在工具栏；原生 BrowserView 的边界仍取 mount 的真实尺寸。uni-h5 对 `v-model` 更新有100ms节流，快速输入后 `confirm` 先到，不能直接把旧 `inputUrl` 作为导航地址：确认读 `$event.detail.value`，失焦也以完整事件值回填，确保点击打开按钮时地址不截断。验收用隔离 QA 的真实工作台入口与合成代理页；Chrome 键盘 Enter/Space、地址快速输入确认/点击、前进后退刷新及明暗/窄栏通过，触摸模拟用真实 touch 事件而非鼠标 click。此证据不代替 Electron 原生 BrowserView 或用户安装版本验收。

**工具栏收藏与快捷方式抽屉（dev-board#214）**：BrowserPane 工具栏在地址框之后有两个按钮——
「收藏本页」星形（已收藏该 URL 时实心；判定按去尾斜杠的 URL 匹配收藏列表，再点只提示不重复入库，
删除仍去收藏面板坞位）与「收藏夹/快捷方式」抽屉开关。契约：BrowserPane 新增 prop
`projectId`（收藏落库目标，缺席即星形禁用）与事件 `favorite-added {id,url,title}`；
**落库由 BrowserPane 自己 POST**（`createProjectFavorite`，meta 口径与 onWebMark 同：
kind=webmark + sourceHost，content 存页面标题），父级 project-overview 的
`onBrowserFavoriteAdded` 只做可见反馈（打开收藏面板 + `refresh(true)` + `focusFavorite`——
toast 被 BrowserView 遮挡的老规矩）；失败提示走 `host.app.confirm`。页面标题组件自持
`pageTitle`（桌面端来自 title-updated/adoptViewState，导航时清空；H5 代理不回报标题，
收藏/钉住时退回域名）。抽屉 `.browser-shelf` 是**参与文档流的普通元素**（flex 列里
toolbar 与 browser-body 之间，`flex:0 1 240px`），展开即挤压 `.browser-desktop-mount`
高度、由既有 ResizeObserver 触发 syncDesktopBounds 让 BrowserView 让位——
**绝不能改成 absolute 浮层**（原生层恒盖 DOM）。两个分区：快捷方式存 uni 本地存储
`awd_browser_shortcuts`（数组 {url,title}，全局不分项目，每次展开重读——保活池里每个
标签实例各持一份内存态）；「收藏的页面」拉 `getProjectFavorites`（无 projectId 退
`getMyFavorites`），只展示有 sourceUrl 的并按 URL 去重，点击在当前面板 navigate。
新增 i18n 键 `panels.bpAddFavorite/bpFavorited/bpAlreadyFavorited/bpFavoriteFailed/bpShelf/
bpShortcuts/bpPinCurrent/bpAlreadyPinned/bpUnpin/bpShortcutsEmpty/bpShelfFavorites/bpShelfFavEmpty`
（zh-CN/en-US 两份）；图标 `ICONS.bookmark` 新增于 `config/icons.js`。

**红线：不做自动网核抓取**。维护者 2026-08-21 拍板「网核只留接口，不做自动逐站爬取，不碰验证码与合规风险」。别在浏览器面板/截图链路上做「输入公司名自动跑一遍企业信用公示/裁判文书/失信被执行人」这类批量抓取——尽调的网核走离线适配层（用户手工把外部工具导出的 zip 交进来，`service/evidence/webverify/`，见 `.claude/agents/ai-doc-bridge.md`「P3 网核 zip 接入」节）。浏览器面板仍是给律师自己开网页看、随手收藏、随手截图的地方，这条红线不影响它。

**BrowserView 生命周期（改这块之前必读）**：**面板卸载 = detach（保活），标签关闭 = destroy**。
切标签会把 BrowserPane 整个卸载（project-overview 里是 `v-if` + `:key=tab.id`），如果卸载即销毁，
用户翻到的那一页（页内跳转、滚动位置、填了一半的表单、页面里的登录态）就全没了，
切回来只能按渲染层记的旧地址重新加载——默认标签那个地址是 `https://www.baidu.com`，
现象就是「切走再切回来变成默认地址」。销毁的责任因此落在两处，**都不能漏**：
`fileOpenTabs.js` 的 `closeFile`（另一侧还双开着同一标签时不销毁，见下）与 project-overview
`beforeUnmount` 的 `destroyAllBrowserViews()`。
注册表同时记 `wanted`（哪些面板正端着它，**计数**）与 `attached`（此刻真挂在窗口上）：
- 全局隐藏（弹窗/蒙层、离开工作台、截图框选）走 `setAllVisible(false)`；恢复时**只挂回
  wanted 的那些**。无脑挂回全部，后台保活的标签会一起浮到最上层盖住界面。
- 计数而不是布尔，是因为跨窗格拖拽是「在另一侧也打开同一标签」（同 id 双开，见
  `tabDragSplit.moveTabTo`）；关掉一侧不能把另一侧正看的网页摘走。
- `browser-create` 对已存在的 view **不重新 loadURL**，并把 view 此刻的真实状态
  （url/title/canGoBack/canGoForward/mobile）回给渲染层，由 `adoptViewState` 回填工具栏。
**标签地址跟随页内跳转**靠主进程的 `did-navigate`/`did-navigate-in-page` → `checkba:browser-url-updated`；
渲染层不订阅它的话，tab.url 会永远停在打开时那个地址（BrowserPane 此前只消费了
title-updated，把同一条消息里的 url 扔了）。
**前进/后退/刷新走 view 自己的历史**（`checkba:browser-history`）：组件里那份 `history` 数组
只服务 H5 iframe 模式，桌面端从来没驱动过 BrowserView（三个按钮点了没反应），保活之后更没法当历史用。

**Web/H5 的那一半（iframe + 后端代理，改这块之前必读）**：没有 BrowserView 时 BrowserPane
渲染 `<iframe :src=代理地址>`，src 由 `GET /api/browser/proxy?url=…&token=…` 拼出。桌面端那两个病
（切走再切回来丢内容 / 地址不跟随页内跳转）在这条链路上是各自独立的根因，**都要修**：
- **保活**靠组件不卸载：`leftWebTabs`/`rightWebTabs` 是与 `leftLibreFiles` 同形制的池
  （按标签建实例 + `v-show` 藏 + LRU `WEB_KEEPALIVE_MAX=5`）。`v-show` 的 `display:none`
  **不会**丢掉 iframe 文档（滚动位置也在，实测过），换 `src` 才会。
  **这个池只在 Web 开**（`webKeepAliveEnabled = !host.browser`）：桌面端一次挂 5 个
  BrowserPane 就是 5 个 BrowserView 同时挂到窗口上，后台那几个会浮上来盖住界面
  （即下面「无脑挂回全部」那条地雷），而桌面端的保活早由 detach 解决了。
  上限存在的理由：摘下的 BrowserView 会被 Chromium 冻住，藏起来的 iframe **不会**——
  它们跟前台页共用同一个渲染进程，定时器照跑。
- **地址**靠代理注入脚本回报 `postMessage({type:'URL_CHANGED', url})`。iframe 是不透明源
  （`sandbox` 不带 `allow-same-origin`，**绝不能加**：与 `allow-scripts` 同时出现时沙箱失效，
  被访问站点就能读本应用 origin 下的会话凭证），父窗口读不到它的 location，只能等页面自己报。
  postMessage 这条通道在不透明源下照常可用（`event.origin` 是 `"null"`，鉴别靠 token）。
- **`currentUrl` 与 `iframeUrl` 必须分开记**：前者是地址栏/标签显示的地址，跟随页内跳转；
  后者是「iframe 被要求加载的地址」。把跟随来的新地址回写进 src，等于每跳一次就把
  刚打开的那一页重新加载一遍——保活白做。
- **保活之后后台标签也会报事件**（站点自己 302、SPA 换路由），所以
  `onBrowserUrlChange/onBrowserTitleChange` 收 `(pane, tabId, value)`，按 id 找标签；
  按「当前激活的那个」收会把后台标签的地址写到用户正看着的标签上。activityTracker
  只记激活标签。

**工作记录（`utils/activityTracker.js`，dev-board#1713）**：录制开关全局持久化（uni storage `awd_work_log_recording`）；
**默认开启**（dev-board#1890）：键不存在（uni 回 `''`）= 从没选过 → 落盘 true 并置 `awd_work_log_recording_notice=pending`，
工作台 `startActivityTracking` 经 `takeDefaultOnNotice()` 弹一次说明（在哪里关）；关过的存 false，升级后保持关、不弹。
**客户账号不做工作记录**（dev-board#2665）：工作台 `onLoad` 按 `isClientView` 挂起采集，`startActivityTracking` / `toggleRecording` 不再开启，两个键不看也不改。
只上报 OPEN_FILE / OPEN_URL 会话（旧的 WORK 整段计时已删）。空闲：连续 5 分钟无动作算空闲，整段从 duration 扣掉，
metaInfo 追加 `IdleSegments: <开始毫秒>-<结束毫秒>;...`，`PersonalWorkLogPanel` 解析展示并把空闲加回开始时间。
动作信号 = 宿主 DOM 键鼠事件 + 桌面端每 30 秒 `host.app.getPresence()`（IPC `checkba:app-presence`：主窗口
`isFocused()` + `powerMonitor.getSystemIdleTime()`）。**不许再用宿主 window blur**：编辑器 webview / BrowserView
获得焦点就会触发。页面 onHide 只 `flushActiveSession()`，不关录制；`/api/activity/history?from&to` 默认本月，
有范围时上限 5000 并回 `truncated`。回归 `npm run test:work-log`、`UserActivityLogServiceTest`。
带 `projectId` 的上报只收本人能读的项目（不收的照常回成功），`projectName` 只给本人现在能读的项目；桌面端（`security.local-mode`）
不看这两条。收藏同口径：`POST /api/projects/{id}/favorites` 要能读该项目（客户成员可以），`/api/favorites/my` 的 `projectName` 读不到时为 null。
回归 `ProjectScopedRecordsTest`、`DesktopScopedRecordsTest`。
- 跨窗格双开在 Web 下是**两个独立 iframe**（`tabDragSplit.moveTabTo` 跨窗格复制了 tab 对象，
  左右各有自己的 `tab.url`），与桌面端「一个 BrowserView、`wanted` 计数」不是一回事。

**代理要票据（改这块之前必读）**：`/api/browser/proxy` 不带有效 `ticket` 一律 401，在发起任何抓取之前——
服务器部署（cloud/case/prod）里它曾对任何调用方开放。iframe 发不了 `X-Session-Id`、会话 id 又绝不能进 URL，
所以 BrowserPane 先 `POST /api/browser/ticket`（`createBrowserProxyTicket`，走正常鉴权；local-mode 免登照样换得到）
换一张绑定用户的 HMAC 票据（`v1.<userId>.<首次换票ms>.<过期ms>.<sig>`，有效 10 分钟，密钥进程内随机、重启即作废），
`loadInIframe` 把票据与地址**同一拍**写进 `iframeTicket`/`iframeUrl`（单独换票会让 src 变、整页重载）。
代理回 HTML 时注入续签的 `TICKET`，`proxify` 带着它，页内连续浏览不断；续签沿用首次换票时间，整条链封顶 8 小时。
桌面端走 BrowserView，不经这个端点。护栏：`BrowserProxyControllerTest`、`frontend/tests/browser/proxy-ticket.test.mjs`。

**注入脚本的三条硬规则**（`BrowserProxyController.inject`，`BrowserProxyControllerTest` 钉住）：
1. **整段拼成一行，里面绝不能出现 `//` 行注释**——它会把后面全部代码一起注释掉。
   这个 bug 从写下那天一直活到 2026-08：页面上只留一句
   `SyntaxError: Unexpected end of input`，`_blank`/`window.open` 拦截、同标签跳转、
   `OPEN_NEW_TAB` 回传三件事**全部静默失效**（现象是「点了没反应」，极易误判成 CSP 拦截）。
   要写注释只能用 `/* */`，且写成 Java 侧拼接之间的块注释（不进产物）。
2. **`proxify` 必须拼绝对地址**：页面里有我们注入的 `<base href=真站点>`，
   `location.href = '/api/browser/proxy?…'` 会按文档 base 解析到**被访问站点**头上
   （实测跳成 `http://被访站/api/browser/proxy?url=…`，站点回 404）。
   做法是拿当前文档地址换 query（`new URL(location.href)` + `u.search=…`），
   这样不依赖后端知道前端的 origin/子路径。
3. **塞进 JS 字面量的值要过 `escapeJsString`**：页面地址是被访问站点能控的（302 到任意 URL），
   带 `</script>` 或单引号就能跳出脚本。反斜杠必须先转，`<` 转 `\x3C`。

**代理回的 HTML 必须带 charset**：以前是「按 UTF-8 解码、回 `text/html` 不带 charset」，
浏览器拿默认编码（windows-1252）去解 UTF-8 字节，**中文页面在面板里整页乱码**。
现在按上游 Content-Type 的 charset 解码、统一以 `text/html;charset=utf-8` 回。
没覆盖的一档：只在 `<meta charset>` 里声明、响应头不带的 GBK 页面。

**SSRF 例外名单（`security.browser-proxy.e2e-allowed-hosts`，默认空）**：`SsrfGuard` 按解析后的
IP 拦回环/内网，而 app-e2e 要用本机起的两页小站验这条链路（断言不能挂在外网可达性上）。
名单默认空、**刻意不写进任何 application*.yml**，只有显式传
`SECURITY_BROWSER_PROXY_E2E_ALLOWED_HOSTS` 的进程才放行，发行版拿不到；精确主机名匹配，
不认通配。别为了省事填成通配——放行的是「服务端替你去抓这个地址」，
local-mode 下本机后端把每个请求都当本机用户，等于把本机管理端口暴露给被访问的网页。

**截图**：入口 `checkbaDesktop.ocr.captureScreen`；desktop main.js 透明覆盖框选窗 ~:389-571（BrowserView 模式仅限其区域内框选 ~:426）、capturePage 抓取 ~:577/:585/:709、IPC：ocr-capture-screen/desktop/window/view + ocr-start-selection。**推荐链路是 ocr-capture-view（当前 BrowserView，免 macOS 录屏权限）**；无独立后端端点，产物统一走 OCR。
  **真实鼠标点不动 ≠ drag 区（tutorial-series#154）**：顶栏截图键与操作条都在 no-drag 里、`@tap` 在 H5 编成 click。真因是 mac 的「第一下点击」：主窗口 `acceptFirstMouse` 默认 false，窗口不是 key 时第一下真实点击只激活窗口、不进网页（CDP/element.click 不受影响，所以自动化里看着正常）；框选窗 `focus()` 抢走 key，关窗后 `done()` 里要 `mainWindow.focus()` 还回来。现主窗口设 `acceptFirstMouse: true`，测试 `desktop/tests/ocr-first-click.test.js`。
  渲染层浮层（project-overview.vue `.ocr-overlay`，样式在 project-overview.scss）的底图是一张冻结帧截图，叠在上面的 `.ocr-selection` / 提示条**必须用半透明字面量**，不能引用 `--awd-*-soft` 这类主题令牌（浅色下是不透明色，PR#657 令牌化曾把选区变成一整块 #EFF6FF，框住的内容全没了，dev-board#474）；提示条贴底居中，别钉左上角压交通灯与项目名。契约测试 `npm run test:ocr-overlay`。

**剪贴板**：`ClipboardPanel.vue`；desktop 主进程 1 秒轮询：定时器与推送在 main.js `startClipboardWatcher`，单次 tick 的判定逻辑在 `desktop/main/clipboard-watch.js`（指纹去重与 main.js `emitClipboard` 共用，首 tick 只记指纹、图文混合优先图）、推送 `checkba:clipboard-copied`；后端 `controller/ClipboardController.java`（/api/clipboard：GET /、POST /text、POST /file、POST /file-local、GET /{id}/file、DELETE /{id}）。**复制文件走按路径存**（dev-board B14）：采集桥 FILE 分支只把本机路径 POST 给 `/file-local`（仅 local-mode，路径校验与 import-local 共用 `ProjectFileService.resolveLocalSourcePath`，单文件上限同 multipart 上限），服务端自己 copy 进 `clipboard/{userId}/{uuid}`；渲染进程不再经 `host.utils.readFile` 把整个文件读进内存。IMAGE 分支照旧解码上传。回归 `ClipboardLocalFileTest`、`tests/clipboard/fileByPath.test.mjs`。
  **重启后采集又停住（2026-09-07，dev-board#455）**：先区分「页面没订阅」与「主窗引用丢失」。
  实机 0.35 已有 IPC 订阅但本会话无事件，既有窗口截图接口却报 `window not ready`：
  macOS `activate` 可抢在异步启动链之前建窗，随后又建第二个；旧窗关闭回调无条件把
  `mainWindow` 清空，仍可操作的另一个窗口便收不到复制事件，原生失败弹窗也无处显示。
  `createMainWindow` 必须幂等、`closed` 必须校验自身身份，启动完成前的激活交给启动链建首窗。
  回归 `desktop/tests/main-window-lifecycle.test.js` 执行真实建窗/监听函数，覆盖首 tick 不回灌、
  复制目标、旧窗迟到关闭与 Dock 重开。不要把「没有新纪录」一律归咎于登录闸门。
  **采集链路的登录态红线（dev-board#455）**：**桌面免登（PR-A 去登录）后 `checkba_user`
  这个本地存储恒空，任何面板都不能拿它当登录态判据**。`getCurrentUser()` 只是
  `uni.getStorageSync('checkba_user')`，全前端只有登录页 `saveSession` 与设置页
  `setSessionUser` 写它，桌面 launch → unlock → 工作台一次都不写。采集桥
  `clipboardBridge.js` 的 `bindClipboardListener()` 开头曾是 `if (!user) return`，
  于是整座桥（桌面 IPC 订阅 + H5 copy/paste/keydown 三路兜底）在第一行就关掉，
  Cmd+C / pbcopy 一条都不入库；而后端在 local-mode 下无视 header 一律解析为本机用户
  （`AuthController`），GET / 照常返回存量，症状伪装成「最新条目停在某一天」。
  现在的闸是 `if (!isDesktopHost() && !getCurrentUser()) return`——浏览器态仍必须挡住，
  否则未登录时每次复制都打一次 4010。**同一条闸也意味着桌面端入库失败不能直弹 toast**：
  主进程是 1 秒轮询系统剪贴板、捕获的是机器级每一次复制，指向团队案件库服务器却没有
  有效凭证时 401 在 `status !== 200` 处就被 reject，照直弹就是每按一次 Cmd+C 弹一个
  toast——所以失败提示按 `window.__checkbaClipSaveFailNotified` 每会话只出一次。
  **删除失败提示走 `host.app.confirm` 原生弹窗**（同收藏面板：toast 在 DOM 层、被原生
  BrowserView 整个盖住），删除确认气泡也**不再 5 秒自动收起**——超时后用户点「确定」
  点到的是卡片本身的 `@tap="copy(it.text)"`，表现正是「卡片仍在、什么也没发生」。
  `ProjectFavoritesPanel.vue` / `VariablePanel.vue` / `userprofile/PersonalFavoritesPanel.vue`
  的同款气泡也已去掉自动收起（BUG-63，`tests/clipboard/deleteConfirmSiblings.test.mjs`）。
  **卡片本体的点击走 `onCardTap`**：确认气泡开着时点偏落到卡片上只收起气泡、不复制；
  已点「确定」、DELETE 与重拉未回的那张卡（`deletingId`）也不复制。
  **实时刷新（BUG-62）**：采集桥入库成功后 `uni.$emit('awd:clipboard-saved')`，面板订阅后
  `refreshSilently()`（不切加载态、失败不弹 toast）——不能只靠 `$refs.clipboardPanel`，
  抢到这次复制的可能是页面栈里另一个实例。**同文本去重在后端 `ClipboardService.saveText`**：
  最近 `DEDUP_WINDOW` 条里有同文本的 TEXT 记录就只把它的 `createdAt` 顶到现在，不新增、不删除。
  回归用例 `frontend/tests/clipboard/`（`npm run test:clipboard`）、`ClipboardDedupTest`。
  **免费额度（PR-C）**：未拥有 `clipboard.unlimited` 时 GET / 只返回「最近 20 条 且 3 天内」，两条同时生效取更严者。**实现是查询侧过滤，绝不删除记录**——超出的行留在库里，解锁后原样可见。GET / 返回体从裸数组改为 `{items, limited, hiddenCount, maxItems, retentionDays}`（`ClipboardListResult`），hiddenCount 只算「因额度看不见」的（= 总数 − min(3天内条数, 20)），不含被分页 limit 挡住的。常量在 `ClipboardService.FREE_MAX_ITEMS/FREE_RETENTION_DAYS`。**额度只在 local-mode（桌面单机版）执行**：`EntitlementService` 是按本机的（无 userId 维度），团队案件库服务器上权益恒为空集，照执行会把每个接入成员截到 20 条且永远无法解锁。

  **全部清空 / 暂停记录（dev-board#1713）**：剪贴板插件面板（`frontend/plugin-app/clipboard/Panel.vue`，改完 `node scripts/build-business-plugins.mjs clipboard` 并升 `official-plugins/clipboard/manifest.json` 版本）经宿主服务 `clipboard.clear` → `DELETE /api/clipboard`（`ClipboardService.deleteAll`，用户主动清空，连额度下看不见的一起删、文件对象一并删）、`clipboard.capture {paused?}` → 宿主动作 `clipboardCapture`（`clipboardBridge.js`）→ preload `clipboard.getPaused/setPaused` → IPC `checkba:clipboard-get-paused/set-paused`。暂停状态落 `~/.aiworkdeck/prefs.json` 的 `clipboardCapturePaused`，`startClipboardWatcher` 首次启动时读；**没存过选择 = 暂停**（dev-board#1979：系统级采集须用户点「开始记录」，按钮暂停时显示 `cpStartCapture`，`legal/PRIVACY.md` 有披露）；暂停时不起轮询、`emitClipboard`（应用内 copy/cut）也不推送。网页端没有系统级采集，`capture` 返回 `supported:false`，面板不显示开关与「会记录你在所有软件里复制的内容」说明。回归 `desktop/tests/clipboard-watch.test.js`、`frontend/tests/plugins/collections-services.test.mjs`、`ClipboardBlobCleanupTest`。

**收藏夹**：`ProjectFavoritesPanel.vue`；网页选中收藏经 `checkba:webmark`（preload ~:26）→ project-overview 订阅入库（~:2003）；网页右键菜单模板在 `desktop/main/browser-context-menu.js`（自定义菜单会整个替换系统菜单：基础项复制 / 全选、可编辑区剪切 / 粘贴自己补齐，没选中文字也弹；有选中时再加「加入网核收藏」，dev-board#1713 问题 68，测试 `desktop/tests/browser-context-menu.test.js`，该文件也守主进程框选窗 `checkba:ocr-start-selection` 的提示条贴底居中）；后端 `controller/WebFavoriteController.java`（/api/favorites/my、/api/projects/{id}/favorites、DELETE、image）。
  **收藏成功的反馈必须是「打开收藏面板 + focusFavorite 高亮新卡片」，不能只弹 toast**：
  用户此刻正在浏览器标签里，toast 在 DOM 层、被原生 BrowserView 整个盖住（实测 toast
  中心恒落在 view 区域内），只弹 toast 的现象就是「点了没反应」。右键收藏与 OCR 摘录收藏
  （`ocrDoFavorite`）现在同用这个模式；失败提示同理走 `host.app.confirm`（原生弹窗，不被遮挡）。
  卡片右下角的来源域名读的是 `meta.sourceHost`（`WebFavoriteListItem.from` 从 meta JSON 提取），
  新增收藏入口时 meta 里不写 sourceHost 就永远空白。删除收藏（收藏面板、设置页全部收藏）成功后
  `uni.$emit('awd:favorites-changed')`，BrowserPane 订阅重拉收藏列表、刷新按钮也会重拉；
  `localFavUrls` 只是「刚收藏、列表未回」的占位，每次列表拉回即以服务端为准（BUG-60，
  `tests/browser/favorite-star-sync.test.mjs`）。面板 `refresh(force)`：新增收藏后的刷新
  要传 `force=true` 绕过 1.2s 节流，否则新卡片可能刷不出来、高亮落空。
  **复制顺序（dev-board#1713）**：插件收藏面板（`pluginCollectionServices` 的 `favorites.copy`）与设置页「全部收藏」统一为
  正文 → 来源网址 → 标题；只有图片、没有正文的收藏（截图收藏）复制图片本身（宿主动作 `copyImage` →
  `ocrActions.copyImageDataUrl`，即 `navigator.clipboard.write` + `ClipboardItem`，没有专门的宿主剪贴板写图 API；
  浏览器只保证 image/png）。截图「加入收藏」的标题：页面标题 → 「主机名 + 时间」→「网页摘录」，meta 带 `sourceHost`。
  「已在收藏夹中 / 已在快捷方式中」走 BrowserPane `notifyAboveView`（桌面端 `host.app.confirm`）。

**搜索**：`SearchPanel.vue`；后端 `controller/SearchController.java`（POST /api/projects/{id}/search）。
`ContentSearchService` 的全文抽取已改为复用 `DocumentTextService`（PDF 走 PDFBox3 原生
API），不再自建 `new Tika()` 解析 PDF——项目 classpath 锁 PDFBox 3.0.1，Tika 2.9.1 的
PDFParser 调 PDFBox2 已删除的 `PDDocument.load` 会抛 `NoSuchMethodError`（Error，能穿透
`catch(Exception)`），一个 PDF 曾经就能把整个搜索请求打挂；`AutoTaggingService` 的自动打标签
抽取同款同因，一并改掉了。逐文件循环的 catch 也收紧为 `catch(Throwable)` 做防御。
性能（v0.49.0 BUG-12）：抽取结果走 `ProjectFileTextCacheService`（`project_file_text_cache`，
键 fileId、失效判据物理 mtime+size，与 AI 读文件共用），未命中的文件在服务内一个共用的有界线程池
（2-4 线程）里并行抽取+匹配，结果按文件原顺序收集再按匹配数稳定排序。**写缓存判据必须与
`ProjectFileTextExtractor` 一致**：PDF 文字层 `PdfTextLayer.isUsable` 为假（扫描件残渣）不写，
否则 AI 读这份文件会拿残渣顶替 OCR。前端 `SearchPanel` 防抖 300ms，`performSearch` 先撤防抖、
再 `abort()` 上一次在途请求（`searchProjectContent(..., { signal })` → `request()` 的
`options.signal` → `uni.request` 的 `RequestTask.abort()`，以 `AbortError` 拒绝且不打「网络请求失败」
日志），`beforeUnmount` 收尾。守护：`ContentSearchServiceCacheTest`、
`frontend/tests/project-home/search-panel-debounce-abort.test.mjs`。
大项目搜索（dev-board#1468）：先发 `filenameOnly:true`，同步匹配文件名，不读正文、
不进入全文线程池，再发完整查询。两阶段都走同一项目权限和标签/格式过滤；
`ProjectFileAccessService.readFilterForProject` 只在本次请求解析一次项目权限/客户身份，
逐文件仍核对项目、删除状态、所有者和客户可见标记，不能跨请求缓存权限。
名字结果在全文等待、失败或停止等待时仍可打开，必须明确其尚非完整结果；新查询清空旧结果。
全文 HTTP 与插件 SDK 两层均为 300 秒，名字阶段 60 秒；输入法 composition 期间不启动查询，
停止等待还要清除输入防抖。HTTP abort 仅终止等待，当前同步后端扫描不保证立即中断。
正文解析失败不能吞掉已匹配的文件名。搜索插件版本与构建产物一起更新，保证随附安装器升级旧副本。
回归：`ContentSearchServiceAccessSnapshotTest`、`search-panel-progress.test.mjs`，另验实际打包插件桥。
标签筛选区曾默认折叠、按命中频次排序，作为历史数据膨胀的界面兜底：
`/api/files/{id}/upload` 同时是编辑器自动保存的落点，挂在 legacy 分支上的
`AutoTaggingService.autoTagFile` 因此每存一次盘就跑一次 LLM，每轮 5 个措辞不同的新词，
而 `getOrCreateSystemTag` 只按精确字符串去重（实测单个文件积到 338 个标签）。
生成侧的闸在 `AutoTaggingService`（已有系统标签就跳过），存量数据由
`service/maintenance/DuplicateAutoTagCleanup` 一次性修（`ApplicationReadyEvent` +
`maintenance.autoTagDedup.done` 标志）：**按文件保留最早 5 条自动标签关联、删掉后续重复批次，
自动标签不超过 5 个的文件一行不动**（健康安装零变化），再清掉零引用的自动标签；
手工标签一律不碰。改这段前先读它的 javadoc——那是一段会在每台存量机器上自动跑一次的删数据代码。
**标签检索（dev-board#1446）**：`TagFilter.vue` 为搜索与资源管理器共用的筛选控件，
默认展开，名称过滤框常驻，候选列表限高 144px 滚动，避免标签墙挤走结果；已选项在折叠时仍显示。
组内按「已选 → 命中文件数 → 名称」排序，零结果不移除项目里的其他候选标签。多选统一 AND，
界面明确显示「同时包含所选标签」。空关键词允许纯标签搜索，统计只显示文件数。
`pluginBusinessServices` 的 search/query 与组件均不再硬编码格式白名单；后端标签检索支持所有格式，
图片/音视频带关键词时只匹配文件名，显式 fileTypes 仍须生效，文件夹/已删除/无权限文件不进入结果。
`awd:files-changed` 刷新标签与当前查询；请求序号、取消、项目切换和卸载守卫保留。
搜索失败显示持续的重试提示并隐藏旧结果；标签加载失败保留已选条件。
回归：`ContentSearchServiceTagFilterTest`、`search-panel-tag-filter.test.mjs`、
`plugins/business-services.test.mjs`；`plugins/tag-filter-browser.mjs` 以构建后的 opaque iframe
和真实宿主服务桥配合合成 API 验证媒体筛选、键盘、打开结果、刷新及失败重试，不能替代正式客户端验收。
搜索插件清单同步升至 `1.0.1`；`PluginBundledInstaller` 仅在更高版本时替换宿主安装的旧包，
只更新 web 文件会使原 `1.0.0` 用户继续读旧界面。`PluginBundledInstallerTest` 使用实际随包清单和资源验证旧版更新。

**标签类型维度（2026-08-20，dev-board#63）**：`Tag.type` = `NORMAL`/`PARTY`（当事人）/
`ISSUE`（争议焦点），**可空且 null 视同 NORMAL**（存量行零迁移）——前端判断一律走
`utils/tagTypes.js` 的 `normalizeTagType()`，别手写 `tag.type === 'PARTY'`；后端白名单校验在
`TagService.validateType`，`updateTag` 收到 null type 是「不改型」不是清空（前端改型总是显式传值，
含改回 NORMAL）。同名唯一约束不分型：`TagService.getOrCreateTag` 撞同名不同型时**复用不改型**
（改型是用户在标签管理里的决定）。新建默认色按类型（PARTY `#B45309` / ISSUE `#9B1C31` /
NORMAL `#3B82F6`，`tagTypes.js` 与 TagService 两处同值）。分组展示在 TagSelector（可选列表三组）
与 TagFilter（当事人、争议焦点、其他标签三组，共用过滤与排序）。AI 工具 `service/ai/tools/TagTools.java`
三件：`tag_list`（描述里强制先查再打、防同义词膨胀）/ `tag_file`（`ToolFileGuard` 校验归属，
幂等）/ `tag_remove_from_file`（只解关联）；接线同步 `RealToolBeans` 与前端 `toolDisplayNames.js`。
`AutoTaggingService` 刻意不产类型标签（当事人/争点判定不适合挂在每次自动保存的便宜档链路上）。
测试：`TagServiceTest` / `TagToolsTest`。

**下载**：`DownloadList.vue` 是**孤儿组件**（全仓库无引用、未挂载）；文件下载实际走 FileController `GET /api/files/{fileId}/download`。
**插件导出 `files.download`（表格化审阅 film round 1 #14）**：`PluginPane.saveDownload` → `utils/hostDownload.js` 的 `runHostDownload`：
先 `host.fs.setNextDownloadFolder(项目根, 文件名)`（IPC `fs:setNextDownloadFolder`，主进程核实是已存在的绝对目录；每次导出登记一条 `{token, filename, dir}`，will-download 按文件名认领最早一条、两分钟过期，done 回报带 `token`，`watchDownloadDone(fs, name, {token})` 按 token 认领——不要改回单槽位/按文件名认领，并发同名导出和中间插进来的浏览器下载会串，review-2409 #8），
再订阅 `checkba:download-done`、click，**等对话框有结果才回复插件**（取消回 `cancelled`、失败回 `download_failed`；超过 50 秒先回 pending，避开 SDK 60 秒超时）。
存好由宿主弹选项表「已保存到：路径」+「打开 / 在访达中显示」，经 `fs:actOnSavedDownload` 执行——只认 `export-download.js` 记下的 completed 存盘路径，「打开」另限 xlsx/docx/csv/pdf。
网页版无回报，立刻回复且不说「已保存到」。回归 `frontend/tests/plugin-sdk/download-save-flow.test.mjs`、`desktop/tests/plugin-download-folder.test.js`。

**语音 TTS**：`EasyVoicePane.vue`（api：getTtsVoices/generateTtsAudio）；desktop 本地 Kokoro 由 `desktop/main/services/kokoro-service.js` 管理；后端 `controller/TtsController.java`（/api/tts/voices、/generate）+ `service/TtsService.java`。**只有本机一档**：桌面捆绑 Kokoro，OpenAI 兼容 /v1，地址 `external.tts.local-base-url`（打包态由 Electron 注入动态端口），地址为空即「组件未就绪」。云端 ElevenLabs 那一档与 `external.tts.provider` 开关已整体移除。easyvoice Docker 段已停用。

**两条改这块必须知道的事（2026-08-17 排查）**：
1. **本机引擎只吃 `rate` 一个参数**（倍率制字符串，`TtsService.parseSpeed` 认
   `"1.2"`/`"1.2x"`）。面板上曾有语速/语调/音量三个滑杆，**三个都是死的**：前端把
   `'+0%'`/`'+0Hz'` 写死在 payload 里、根本没读滑杆的值，而 `'+0%'` 传给 `parseSpeed`
   解析失败恒回落 1.0。#386 把 `rate` 接上了，本次进一步把滑杆本身改成倍率制
   （50..150 = 0.5x..1.5x，界面直接显示 `1.3x`），并删掉语调与音量——本机引擎不支持，
   留着就是骗人。`generateAudio` 的形参也收窄成 `(text, voiceId, rate)`；
   `TtsController.GenerateRequest` 的 `pitch/volume` setter **保留但不再往下传**
   （删字段会让存量客户端的请求体反序列化炸掉）。`TtsServiceTest` 有一条回归钉死
   「百分比串是无效输入」。
2. **`kokoro-service` 在打包态被 `modelManager.isInstalled('kokoro-models')` 卡着**——
   那是个约 300MB 的下载组件，不随包发出（随包的是代码）。端口分配了但服务没起来是常态，
   表现为 `/api/tts/voices` 返回空数组、下拉框空着。`platformServices.js` 里那条
   `LOCAL_TIER_READY.tts` 已随「TTS 去掉档位」一起删干净，不用再管。
   **面板不止把这件事说在合成之前，还给了就地出路**（形制照搬会议录音的 `.mr-tier-gate`）：
   `.ev-gate` 在音色列表为空时出现，按三种情形分说——模型没下（给「下载语音组件」，
   走 `host.model.download('kokoro-models')` + `onProgress` 订阅）/ 模型下好了但引擎没跑
   （只给「重新检测」）/ 浏览器版根本没有本机引擎（只说明，不给下载入口，`host.model` 缺席）。
   **下完必须显式 `host.services.ensure('kokoro-service')`**：那个 descriptor 的 `enabled`
   门在模型上，不主动拉一把就要等到下次启动应用才会起来，用户会以为下载白做了
   （`service-manager._start` 每次重新求值 `enabled`，此刻求值必然为真）。
3. **组件的 `sizeHint` 不带语言**（写 `'300 MB'` 不写 `'约 300MB'`）：它会被塞进 admin 的
   下载/删除确认文案与语音面板的按钮，那些串是双语的，「约」写在 descriptor 里就会
   原样出现在英文界面上。修饰词归各处的 i18n 串。**注意 `MeetingRecordingPanel` 整个面板
   仍是硬编码中文、没做 i18n**，英文版下那一片本来就是中文——这是既有欠账，不是本条引入的。

**企业洁净版朗读（dev-board#1941 A3 c）**：clean 档位没有 Kokoro（`state.excluded` 含 `kokoro-runtime`），`EasyVoicePane.loadModelState()` 切到 `utils/ttsSystemReader.js`：Web Speech API，`listSystemVoices` 只列 `localService` 音色（不出网），接口与 `createTtsReader` 同形，暂停 = 取消当前段、继续 = 重读该段（Chromium 的 `speechSynthesis.pause()` 不可靠），只播放不导出（导出区隐藏）；没有本机音色时 gate 显示 `components.notIncludedState`，不出下载按钮。切换前发出的 Kokoro 音色请求回来按过期丢弃。测试 `tests/tts/system-reader.test.mjs`。

**长文即时朗读（dev-board#1337/#1338）**：`EasyVoicePane.vue` 的按钮是“开始朗读”，通过 `utils/ttsText.js` 按自然标点/长度上限保留原文分段，`utils/ttsReader.js` 串行调用现有 `/api/tts/generate`，首段返回即播、同时准备后段；不要再次等全部段完成才建播放器。字幕来自朗读时的文本快照，由每段真实 `playing` 事件更新，保留 `highlight-sentence/clear-highlight` 对文档宿主的兼容事件；不按字数占比猜时间。播放中语速直接修改 HTMLAudioElement.playbackRate（保音高），合成固定 rate=1，避免倍率叠乘；下载按钮明确为原速 WAV，仅全部合成成功后可用，`utils/ttsWav.js` 合并PCM数据并重写头部，不能拼接多个RIFF文件。编辑/清空/导入新文本、停止和卸载都使旧任务失效并abort客户端请求，禁止迟到播放；已在Python运行的单段仍可能算完，不声称推理即时中止。`generateTtsAudio` 传 signal、logBody:false，避免记录文书正文。回归 `npm run test:tts`，现有 `test:project-home` 和 `test:optional-components`；真实浏览器/本机模型性能另见本次PR和 `docs/tts-instant-reading-research-2026-10-17.md`，源码合并不等于已发版。

**朗读面板与键盘（dev-board#1339）**：音色使用共享 `AwdSelect` 的可选 `searchable/searchLabel/searchPlaceholder/emptyText`，过滤后仍发出原始 `range` 下标；当前朗读使用启动时的音色快照，更换音色在下次朗读生效。播放速度0.5–2x，方向键每次0.05、PageUp/Down每次0.25、Home/End到边界，恢复原速不重合成。Uni H5 的按钮和滑杆不是原生 HTML 控件，Enter/Space、焦点、禁用态和 slider ARIA 须显式接通；正文通过真实 textarea 的原生 input 监听同步（卸载时解除），避免 Uni 的100ms输入节流截尾，也不要在开始时无条件将DOM值反灌模型（导入后的DOM可能尚未更新）。真正聚焦的 textarea/search input 还须设置可访问名称，不能只标 Uni 外壳。错误提示持久显示，面板遵守 `docs/dev-notes/sidebar-ui-standard.md` 和跨平台设计令牌。真实 Uni 编译的隔离浏览器回归见 `frontend/tests/tts-panel-ui/README.md`，其服务与音频为合成夹具，不等同于已安装 Electron、完整工作台或正式发版验收。


账户失效补充（dev-board#1623）：云转写提交或后台轮询的凭据拒绝会持久化账户 `authExpired`。
`services/api.js:getMeetingRecording` 在 TRANSCRIBING/FAILED 时异步复核账户，内置面板、播放器、
`pluginVoiceServices` 宿主桥共用；不可只在 FAILED 查，因为轮询拒绝可能仍保持 TRANSCRIBING。
该通知不重交付费任务、不改变本地转写与录音文件，细节见 licensing-billing.md #1623。

**录音（ASR 方向）**：会议录音插件的录音单例 `frontend/src/utils/meetingRecorder.js`（getUserMedia+MediaRecorder 配方源自 FeedbackWidget；分片追加上传走 /api/files/{id}/upload 的 X-File-Offset 协议；轨道必须 stop 否则 macOS 录音灯常亮）；转写三档 platform / byok / local，详见 `.claude/agents/licensing-billing.md`「平台服务网关」与 `.claude/agents/plugin-system.md` 会议录音条目。反馈浮窗的 `VoiceTranscriptionService`（OpenAI 兼容接口位）与它无关、各管各的。macOS 麦克风 entitlement 与 NSMicrophoneUsageDescription 已覆盖两个用途（desktop/package.json:103），**权限问题只在签名包暴露，dev 态测不出**。
  **`recorderState.projectId` 必须与 `status='starting'` 同步写入**（`startRecording()`）：不能等 `getUserMedia`+`createMeetingRecording` 两个 await 都过了才赋值——`MeetingRecordingPanel.vue` 的 `recordingHere` 计算属性同时判 `isRecordingActive()` 与 `recState.projectId === this.projectId`，projectId 还是 null 的窗口期会被误判成"别的项目在录音"（新机首次要等系统麦克风授权弹窗，窗口被拉长到必现；e2e 的假麦克风走 `--use-fake-device-for-media-stream` 秒过，覆盖不到这段）。`MeetingRecordingIndicator.vue` 的 `visible()` 也不许手写状态枚举，统一复用 `isRecordingActive()`——之前它漏了 `'starting'`，会出现"面板让你去顶部胶囊停止，胶囊却还没出现"的假象。

**音频进 AI 上下文靠的是转写稿，不是音频（dev-board#814）**：`meeting_recording.audio_file_id`
就是「音频 ↔ 转写稿」那条关联——面板录音建档与资源管理器右键「转写音频」
（`registerExisting`，`ownsAudioFile=false`）两条路径都写这一列，**不要另建关联表或在
project_file 上加列**。AI 侧读文件时经 `MeetingRecordingService.findByAudioFile(projectId, fileId)`
反查：已转写（且转写稿非空）的直接把 `renderTranscriptText` 的结果当正文注入（顶一句
「机器转写、可能有误差、你听不到音频本身」的横幅），否则回一句按状态分档的
「先转写、右键『转写音频』」。判据与落点见 `.claude/agents/ai-chat.md` 的 OCR 路由一节。
两件事别踩：① 音频分支必须排在 `project_file_text_cache` 之前——转写完成时音频字节没变、
mtime+size 指纹没变，缓存里那句「请先转写」会永久生效且不报错；② 扩展名表全仓只有
`MeetingRecordingService.AUDIO_EXTENSIONS`（前端那份在 `frontend/src/utils/audioAttachment.js`，
由 `tests/project-home/audio-attachment.test.mjs` 读 Java 源码对拍），`FileTree` 右键与
`ChatInterface` 的未转写提示条共用它。`meeting_get_transcript` / `meeting_list`（V5 起 `meeting_list_recordings` 只是兼容壳）
是模型**主动**读会议的入口（按 meetingId），与这条「附件自动注入」互不替代。

**QTA 转写（dev-board#1310）**：前后端音频判据含 `.qta`（大小写不敏感），可右键转写，
但听悟官方格式清单未列 QTA，**三档均不得将转码失败回退的 QTA 原件上传或送 ASR**。
`MeetingAudioTranscoder` 先探测音轨：单轨须可解码；多轨只接受唯一 AAC 加其余均为 `apac` 的空间辅助轨。
多条 AAC 或其他不明确的多轨可能是分层录音，直接失败并提示在语音备忘录中分离录音层、分别导出 M4A，不能静默只取一层。
转码在本机生成 16kHz 单声道 MP3，原文件不改；损坏/缺少解码器/空音轨都会在出站调用前落失败。
真实 APAC 仍未实测，不承诺全部 Apple QTA 变体。回归 `MeetingAudioTranscoderQtaTest`、
`MeetingQtaTranscriptionTest` 使用合成 QuickTime 多音轨和本机原生库，云端协作者全 mock；
夹具来源与限制在 `backend/src/test/resources/fixtures/media/two-track-audio.md`。
**QTA 预览（dev-board#1378）**：工作台打开判据与 `mediaTypes.js` 均接受 QTA；`MediaPlayer` 通过带会话头的
`GET /api/files/{id}/audio-preview` 获取本机生成的 MP3 blob，不直播 QTA 原件、不走转写云端。
端点先用 `ProjectFileAccessService` 检查读权限；临时原件/MP3 在错误或响应流关闭时清理，下载原件接口不变。
预览复用上述安全选轨，44.1kHz、最多双声道；源文件复制上限512 MB（长度未知也有界），超限提示分段或导出M4A。
多层拒绝、组件缺失、磁盘读写、超时分别显示提示；JavaCV的编解码异常本身也是IOException，须优先区分，native加载失败沿cause链识别LinkageError。
前端请求超时5分钟，转码逐帧检查4分钟期限/线程中断（不是对原生调用阻塞的强制终止）。
压缩包内 QTA 需先解压为项目文件；临时 blob 不走伪造项目ID。回归 `FileControllerQtaPreviewTest`、`tests/media/qtaPreview.test.mjs`。
依据：[Apple QTA/AAC/APAC](https://developer.apple.com/videos/play/wwdc2025/251/)、
[Apple 分层录音](https://support.apple.com/en-ie/guide/ipad/ipadb372d34f/27/ipados/27)、
[听悟功能说明](https://help.aliyun.com/zh/tingwu/features)。

**会议录音实测回归（dev-board#478/#483/#487）**：麦克风面板每次初开优先浏览器
`deviceId='default'`，不再恢复历史 `awd_meeting_mic_device_id`；设备变化按当前选中的
**设备 ID** 保留选择，离线才回默认，重新出现不能抢回来。两个改名输入框走 uni-input 的
`@confirm`，与保存按钮共用方法（中文输入法组合态由 uni-input 处理）。听悟静音结果可能
只有 `TaskId` + `AudioInfo.{Size,Duration,SampleRate}` 而没有 `Transcription.Paragraphs`；
`MeetingTranscriptParser` 只认可这组有效音频元数据的缺段落结果，落既有 `EMPTY`，
错误信封/坏 JSON/错误类型的 Paragraphs 仍是 `FAILED`。解析异常不回显原始 JSON，
面板也遮住旧版本已落库的「转写结果处理失败: …」正文。平台档录前与 EMPTY 页给计费提示，
**不承诺静音免扣**（结算在官网网关）；EMPTY 提示按落库 `gatewayTaskId` 判断，不能按当前
档位推断那次任务是否收费。回归：`node --test frontend/tests/meeting-recorder/*.test.mjs`、
`MeetingTranscriptParserTest` / `MeetingTranscriptionServiceTest`。
**语音插件麦克风过桥（dev-board#1447）**：独立语音面板通过
`plugin-app/voice/meetingRecorder.js` → `pluginVoiceServices.js` 的 `devices` 获取设备。
原生 `MediaDeviceInfo` 的字段是原型 getter，直接交给 `clonePluginData` 会变成空对象，
导致名称全退为「麦克风 N」、设备 ID 丢失并回退默认输入。宿主返回前须显式映射
`{ deviceId, label, kind, groupId }` 普通对象；不要扩大通用克隆器的原型访问范围，
也不要为修名称在后台打开麦克风。回归 `tests/plugins/voice-insight-services.test.mjs`
使用原型 getter 设备对象，覆盖过桥后的名称、所选设备 ID 与未授权空名称。
`node frontend/tests/plugins/voice-devices-browser.mjs` 用 Chromium 假麦克风产生原生设备对象，
经过真实业务桥进入打包语音 iframe，验证名称和所选输入；不使用用户麦克风或真实项目。
**空录音与读不出的结果（BUG-57）**：静音结果的 AudioInfo 也可能嵌在 `Transcription.AudioInfo`
（同层只允许空 `AudioSegments`），同样落 `EMPTY`。平台档网关已 `completed` 但本机读不出结果时，
FAILED 文案按网关回的 `billing.chargedCents`：>0 写「已结算 N Credits、不会自动退还、重试可能再计费」；
**0 或缺字段不许说「没扣费」**——网关对已 settled 的 hold 重复拉取（上次响应没送达本机）照样回
`completed` + `chargedCents=0`，completed 响应里没有区分标记，只能写「以系统管理 - 账户与用量为准」。
唯一的「预扣已退还」信号是 `status:"failed"` 且 `chargedCents=0`（网关回之前已 `releaseHold`）。
**客户端不发起退款请求**（结算与退款在官网网关）。录音引擎在结束时按
`decideAutoTranscribe`（`utils/meetingRecorderStatus.js`：不足 2 秒或整场电平峰值 < 0.02）决定
finish 是否带 `transcribe:false`，跳过时面板/胶囊 toast 说明，会议留在「未转写」可手动提交。

**录音自动转写并生成笔录（dev-board#1888）**：按项目开关（`system_setting` `meeting.auto-interview.project.<id>`，默认关；`PUT /api/meetings/projects/{id}/auto-interview`，当前值随 `GET /api/meetings/projects/{id}` 的 `autoInterview` 返回）。面板 `onToggleAutoInterview` 打开前先过平台档转写告知、再弹一次带勾选的费用说明——这是唯一一次确认：开着时后端建档就给会议打 `autoInterview=PENDING`，`meetingRecorder.stopRecording` 见此跳过逐次付费确认（静音/过短仍不提交）。手机「现场录音」落盘后 `MobileRelayClientService` 调 `MeetingAutoInterviewService.onAudioLanded`（ACK 前、绝不抛异常；`registerExisting` 幂等，只有尚无自动状态且 `RECORDED` 的才提交）。`MeetingAutoInterviewService.tick`（30 s）推进 PENDING：转写中就走 `refreshIfNeeded`（面板关着也收结果），转写成功后先认领 `GENERATING` 再按段调辅助模型（`PlatformAiUserScope` + 记账）整理问答正文，`MeetingRecordingService.saveInterviewDocx` 固定写标题/时间/说话人/签字栏，存「访谈笔录-<标题>.docx」（同名加序号）。状态只单向 null→PENDING→GENERATING→DONE|FAILED，每份录音最多自动转写一次、生成一次；失败/空录音/进程中断（启动时 GENERATING→FAILED）只发一条消息中心通知（来源 `meeting-auto-interview`），不重试。关开关后途中的记录摘掉自动状态。自动笔录走单次辅助模型、不经对话 skill，与手动「生成访谈笔录」（会话 kick-off）格式要求一致但不是同一条链路。回归 `MeetingAutoInterviewServiceTest`、`tests/meeting-recorder/skip-silent-autotranscribe.test.mjs`。

**付费转写的提交前确认（dev-board#968，BUG-72）**：三个会提交转写的入口——资源管理器右键「转写」
（project-overview `onTranscribeAudio`，确认在调 register-file **之前**，因为那个接口会当场提交并预扣）、
面板「开始转写 / 重试转写」（`MeetingRecordingPanel.onTranscribe`）、结束录音的自动转写
（`meetingRecorder.stopRecording`，与收尾上传并行问，取消则 finish 带 `transcribe:false`，
`autoTranscribeSkipped='declined'`）——都经 `utils/paidTranscribeGate.js`（接线）→
`utils/paidTranscribeConfirm.js`（零依赖纯逻辑）弹 AwdDialog。**每次都问，不做「不再提示」**
（Credits 扣费必须显式）。只有确定不花 Credits 的档位才放行不问：`local` / `byok` /
`platformAvailable=false`、会议列表 `configured=false`、这份音频已有记录且状态不在 RECORDED/FAILED/EMPTY（与 register-file 的提交条件逐字对齐）；
档位读不到按可能扣费处理照样问。**档位优先读 `GET /api/meetings/projects/{id}` 的 `tier`**（项目成员可读；
团队服务器的非管理员读不到机器级 `/api/platform-services`），没有才退回后者。框里是计费方式 + 时长（已知时）
+ 预计费用（`/api/platform-services/remote` 的 `asrPrice {unit, creditsPerUnit}`，creditsPerUnit 与
balanceCents 同为「分」，只认 `unit=minute`，精确 op=transcribe 优先于通配 `*`；估算 = ceil(带小数分钟 × 单价)，与网关结算同算法；文案必带「约」）。
**余额数字不上框**（录屏/投屏外泄，dev-board#1713 #119）：余额（顶栏 chip 同端点）只用来判断够不够这次
（时长未知按一分钟单价、无单价按 ≤0），不够才加一句 `meeting.paidConfirmInsufficient`。余额与单价各有 1.5 秒竞速上限，超时就不判断。
AwdDialog 队列非空时持有 `overlayState` 的 `'awd-dialog'`（`utils/dialog.js`），让工作台把 BrowserView 藏起来——
否则网页开着时框被原生层盖住、Esc 进不来，录音收尾会永远卡在等确认。
后端没有取消进行中转写的接口（只有 DELETE 会议），转写中条目因此没有「取消」。
回归 `frontend/tests/meeting-recorder/paid-transcribe-confirm.test.mjs`。

**平台档转写告知只有一处（dev-board#1713 #117/#118）**：告知全文与「我已知悉」勾选只在宿主可信弹窗
`utils/asrNoticeDialog.js`（`AwdDialog` 的 `checkLabel`：不预勾选、勾上才能确认）。插件面板
`MeetingRecordingPanel` 只放提示 +「查看并确认告知」入口，不再自画勾选块；面板「开始录音 / 开始转写」、
资源管理器新建录音在欠告知时**直接拉起这个弹窗、确认后接着做**，不许只闪 toast。插件侧经
`pluginVoiceServices` 的 `acknowledgeNotice` 调同一个函数（取消回 `cancelled`，面板不提示）。
`register-file` 回 `noticePending`，右键转写据此提示 `fileTree.transcribeNoticePending`。
右键转写（`project-overview.onTranscribeAudio`）先 `openPanelInItsDock('voice')` 并发
`recording-focus` 带 `preparing:true`（面板显示「正在准备…」），确认与注册结束后再发一次 `preparing:false`。
`MeetingTranscriptionService.isConfigured` 的本机探测按地址缓存 5 秒（`LOCAL_READY_CACHE_MS`），
面板「重新检测」走 `/api/asr/local/probe` 直探不受影响。回归 `tests/meeting-recorder/asr-notice.test.mjs`、
`MeetingTranscriptionLocalPathTest`、`MeetingRecordingFileAccessTest`。

**转写卡死判定与进度提示（dev-board#532，2026-09-09 维护者拍板）**：会议进入 `TRANSCRIBING`
之后只有上游给终态才会离开，上游永不给终态（听悟任务被清理、网关任务被回收）就永远卡着，
而 `startTranscription` 对 `TRANSCRIBING` 是幂等返回，用户连「重试转写」都点不动。
现在有三条契约：
1. **锚点**：`MeetingRecording.transcribingStartedAt`，与 `setStatus(TRANSCRIBING)` 同一次写入。
   **不许改用 `updatedAt` 或 `createdAt` 顶**——前者被 poll-on-read 每 10 秒的 `lastPolledAt`
   落库刷成「刚刚」，判定形同虚设；后者早于真正开始转写（中间隔着整场录音），会高估已用时。
2. **阈值**：`max(30 分钟, 音频时长 × 3)`（`MeetingTranscriptionService.STUCK_FLOOR` /
   `STUCK_FACTOR`）。超时置 `FAILED` + 可读 error（含分钟数、说明录音完好），
   界面既有的「重试转写」按钮随 `FAILED` 自动出现，不需要新接口。
   音频时长取 `durationMs`；右键转写注册的文件没有这个值，回退按文件字节数 ÷ 转码码率反推
   （偏长的方向是安全的，只会更保守）；都取不到就退到 30 分钟下限。
   **判定必须在 `refreshLock` 锁内、对库里最新那一份做**——放到锁外用旧快照做过一版，
   补盖时间戳的 save 会抹掉并发请求刚写的 `lastPolledAt`，节流失效、上游被问两遍
   （platform 档就是扣两次费），`MeetingTranscriptionServiceTest.concurrentRefreshIsSerializedPerMeeting`
   守着这条。`inFlight` 里的一律跳过：那几步各自已有界超时，判死反而诱导用户重试、二次预扣。
   存量行（`transcribingStartedAt` 为 null）**第一次看见补盖当前时间、不当场判死**，
   代价是最多多等一个阈值，换绝不误杀。
3. **进度字段**：`MeetingRecording.progress`（`@Transient`，`MeetingTranscriptionProgress` 记录，
   由 `attachProgress` 在列表与详情两个端点出接口前挂上，**既有字段一个没动**，
   非 `TRANSCRIBING` 时不出现）。`stage` 三个枚举 `PREPARING`（云端档转码上传）/
   `LOCAL`（本机转写）/ `UPSTREAM`（已有任务号）——**后端只下发枚举不下发中文串**，
   文案在 `MeetingRecordingPanel.progressText` 里按 `meeting.transcribingStage*` 取。
   `estimatedSec` 按音频时长 1 倍估（刻意高估，宁可提前走完也不要钉在 99%），`percent` 封顶 99，
   `estimated` **当前恒 true**：听悟只回 ONGOING/COMPLETED/FAILED、网关只回
   processing/completed/failed、本机是一次性同步调用，**三条路都没有真百分比**，
   界面必须标「(估算)」。`LOCAL` 阶段的文案里绝不能出现「上传」（那一档一个字节都不出网），
   有 `panel-progress.test.mjs` 的断言守着。
  回归：`MeetingTranscriptionTimeoutTest`、`node --test frontend/tests/meeting-recorder/*.test.mjs`。

**本地 ASR（`asr-service/`，P3 起）**：faster-whisper 的 OpenAI 兼容薄包装，形态与 `kokoro-service/` 同构（`app.py` + `requirements.in/lock`，进 pysvc 单包，定位走 `pysvcPath()`）。端点 `GET /health`（带 `modelReady`，不加载模型）+ `POST /v1/audio/transcriptions`。桌面侧 `desktop/main/services/asr-service.js` 分配端口并把 `EXTERNAL_ASR_LOCAL_BASE_URL` 注入后端；模型 `Systran/faster-whisper-medium`（约 1.5GB）走组件管理 `asr-models` 下载，运行时 `HF_HUB_OFFLINE=1`。后端 `service/meeting/LocalAsrClient.java` 探测 + 转写，`controller/LocalAsrProbeController.java` 出 `GET /api/asr/local/probe`（匿名窗口口径与 Ollama 探测共用 `WizardStateService`）。
**Whisper 说普通话时稳定输出繁体**（本机实测两分钟会见录音整篇繁体），社区常用的 `initial_prompt` 偏置一个字都没纠正过来——所以在 `app.py` 里用 OpenCC 做确定性的繁转简后处理（`ASR_OUTPUT_SCRIPT=original` 可关）。

**文件缓存区（左下角「文件暂存区」）**：`FileStagingArea.vue`（纯展示，用量条读 `usage` prop）+ `pages/project-overview/stagingArea.js`（方法组）。`FileStagingArea.onDrop` 第 3 分支（真实 OS 文件 → `drop-files` → 宿主 `onStagingDropFiles` 借 `FileTree.importDroppedLocalFiles` 走 import-local 导入，dev-board#513 起不再有上传通道）读 `dataTransfer` 必须回落到 `window.event`——uni 重建的 `<view>` 事件没有它，详见 sidebar-shell.md「drag 系事件是重灾区」。**物理形态是项目内名为 `__staging_area__` 的文件夹**，「加入缓存区」= `batchMoveFiles` 把已有项目文件移进去，没有独立的缓存区目录。
  **免费额度（PR-C）**：`service/quota/StageQuotaService.java`，未拥有 `stage.unlimited` 时上限 20 个文件 / 500MB。**实现是移入时拦截，已有文件一律不动**——`ProjectFileService.batchMove` 在循环前整体准入检查，超额抛 `StageQuotaExceededException` → GlobalExceptionHandler 转 `code=4003 + feature + usage`，前端 api.js 打 `err.quotaExceeded` 标记。移出方向永不拦截（否则用户无法自救）。跨项目 id 不参与计算（防越权探测文件大小）。**文件夹按它装的全部文件递归计数**（准入与用量同一口径）——文件树允许把整个文件夹拖进缓存区，只算 1 个条目 0 字节的话，套一层目录就能让两条额度同时失效。用量端点 `GET /api/projects/{id}/files/stage/usage?folderId=`，**folderId 是全局 id，必须 `checkFileInProject` 校验归属**（只验路径 projectId 的话能枚举他人项目任意目录的文件数与字节数）。与剪贴板同理，额度只在 local-mode 执行。

**文件存储位置（PR-C）**：`service/storage/StorageLocationService.java` + `GET /api/storage/location`、`POST /api/storage/location`（迁移，需 stage.unlimited）、`POST /api/storage/location/reset`（恢复默认，不需权益）。搬的是**全局存储根**（项目文件与缓存区文件的落盘位置），因为缓存区文件就是项目文件。迁移策略：**复制 → 校验文件数与字节数（含源侧复查）→ 落配置 → 换指针，原目录保留为备份绝不删**；任一步失败清掉本次复制的副本并保持原路径。目标必须是空目录或不存在，且与源不互相嵌套——**嵌套判断在 `toRealPath()` 之后做**，纯词法比较挡不住指向源内部的软链（会把源复制进它自己，在数据根里造出几百个垃圾目录）。**源侧要复查**：只比「复制前的源」与「复制后的目标」，迁移期间自动保存进已复制目录的文件两边数字仍相等，会被静默留在旧根。源目录不可访问时拒绝迁移（否则 copyTree 会把源建出来，「0 个文件迁移成功」）。配置落 `~/.aiworkdeck/storage-location.json`（不落 DB：存储根必须在 JPA 起来之前就确定）。`ProjectStorageResolver.globalRoot` 因此改为 volatile + `relocate()`；能热切是因为 DB 存的是逻辑路径、git 的 gitDir/workTree 每次现算。

**资源管理器 Office 转 PDF（dev-board#1385）**：`ProjectFilePdfService` 的 Office 路径只接受
`LibreOfficePdfConverter` 的完整排版输出；原 POI/PDFBox 抽正文重画/过滤缺字的备用分支已删除。
缺 LO、启动失败、超时、非零退出、无产物或无效 PDF 都阻断且不创建项目文件；图片转 PDF 与已有 PDF 合卷仍用内置 PDFBox。
`FileTree` 单文件错误提供「使用内置引擎导出 PDF」，经 `file-export-pdf` → `fileTreePdfRecovery.js` 打开或激活普通可见标签，等待实际加载就绪后调用既有 `exportPdf({isCurrent})`，不替换或保存已打开的脏内容。保存失败不阻断当前内容导出；加载失败重试时必须等待异步加载完成，不能提前清编辑器的保存闸。
本机没有可用 LibreOffice（NOT_INSTALLED/NOT_EXECUTABLE/START_FAILED）时，`GlobalExceptionHandler.handleLibreOfficeConversion` 给失败信封多带 `reason=libreoffice_unavailable`（dev-board#2608），`FileTree.handleContextConvertToPdf` 对单个 Office 文件据此（`builtInPdfFallbackTarget`）直接发 `file-export-pdf`，不先弹「转 PDF 失败」；LO 已装但转换失败、多文件合并仍走原来的失败弹窗。只有声明了 `built-in-pdf-export` 的宿主（工作台）才自动走；`FilePickerDialog` 里的 `FileTree` 没人接 `file-export-pdf`，照旧弹失败说明。新增 `FileTree` 宿主要接这个事件时一并加这个 prop。
过程条可取消/就地重试，切项目、关标签、换 executor 都作废旧任务；系统另存为由用户选位置，只有 download-done 才表示保存成功。多文件仍先分别导出再合卷，不虚报自动合并。
发现器接受 `external.libreoffice.executable`、`LIBREOFFICE_PATH`、`SOFFICE_PATH`，支持完整执行文件/安装目录/app bundle，
其次 Mac 系统/用户 Applications、Homebrew/常见 bin，Windows ProgramFiles/ProgramW6432/x86/LOCALAPPDATA 和 PATH。
显式覆盖无效时不悄悄切另一套安装。独立 profile、参数数组无 shell、输出丢弃防管道阻塞、默认120秒等待后终止子进程。
组件管理可注入同一 bean 的 `probe()`：只执行最多5秒 `--version`，返回 `Readiness(status, executable, message)`，
状态 AVAILABLE/MISSING/NOT_EXECUTABLE/FAILED/TIMED_OUT。转换成功仅证明生成了有效 PDF，不能据此承诺任意专有字体像素级相同。
桌面后端 spawnEnv 将真实包/开发目录的 `frontend/dist/zetaoffice/cjk-kai.ttf` 注入 `EXTERNAL_PDF_EDIT_CJK_FONT_PATH`，
保留用户已有变量；`PdfEditService` 先验证可嵌入中文，实际替换/页码写入前再验证全部目标字形，失败不改原件。
回归：`ProjectFilePdfFidelityTest`（合成中文/表格/页眉脚/分页，真实native有安装才跑）、`LibreOfficePdfConverterTest`、
`PdfEditFontSafetyTest`（AWD_TEST_CJK_FONT 指向实际随包字体才跑嵌入项）、`backend-pdf-font.test.js`、
`file-tree-pdf-recovery.test.mjs` 和真实H5 `pdf-conversion-recovery-ui.mjs`（只mock服务错误，不联系用户后端）。

**文件预览/插入**：`FilePreview.vue`（docx/pdf/pptx/压缩包分流见 project-overview ~:5110-5157；PDF 走 Chromium 原生引擎渲染，标准 annotation 可见；`previewLoadIdentity` 将文件对象与 `wpsFileId` 合成一个 watch（dev-board#1504），切文件或同一轮更新对象/版本只加载一次；AI 改完 PDF 的 reload_file 仍可通过 Object.assign 原地更新版本触发重拉，不能只监视对象引用。定位符单独更新只跳转，不重新下载；回归 `tests/project-home/preview-load-watch.test.mjs`）、`FilePickerDialog.vue`、`FileStagingArea.vue`（原 `FileLinkDropZone.vue` 已删：文件关联的落点改成编辑器画布本身，见 ai-doc-bridge.md「EvidenceLink 契约 → 前端」）；`FilePreview.vue` 还吃 `locator` prop（EvidenceLink 定位，详见下一条）；图片插入走 `libreofficeExecutorClient.js` insertImage → office_thread.js；desktop `file-service.js` + IPC `checkba:fs-read-file`（含敏感路径拦截+大小上限）；后端 `FileController.java`（download/upload/text/compare）、`ProjectFileController.java`（列表/folder/archive/批量/回收站/tags）、`DocFileLinkController.java`（doc-links）。

**回收站「彻底删除」送系统废纸篓（dev-board#1051）**：桌面壳（`host.fs.trashItems` 存在，`FileTree.vue` 计算属性 `trashesToSystem`）下，单个与批量彻底删除（批量即「清空回收站」，没有单独端点）都走 `FileTree.permDeleteOne`：`GET /api/projects/{pid}/files/{id}/permanent/disk-paths`（仅 `security.local-mode`；物理路径经 `ProjectStorageResolver` 解析，与 `local-path` 同源；落在另一路径之下的子路径已折叠掉）→ 主进程 IPC `fs:trashItems`（`desktop/main/file-service.js` 的 `trashItems`，逐个 `shell.trashItem`，本来就不在算成功；只收已规范化的绝对路径，拒绝文件系统根、主目录及其祖先）→ **全部成功才** `DELETE .../permanent?diskHandled=true`（仅 local-mode 认，只清行不碰磁盘）。送废纸篓有一项失败就不清行，行留在回收站。非桌面壳原路（后端 `Files.delete`）。`ProjectFileService` 里磁盘半边（`collectPhysicalTargets`，缓存区目录与被活着的同名行占着的路径不在其中）与行半边（`purgeRows`）拆开，`diskPathsForPurge` 与后端直删共用同一份判定。护栏：`ProjectFileServiceTrashPurgeTest`、`ProjectFileControllerTrashDiskPathsTest`、`desktop/tests/trash-items.test.js`、`frontend/tests/project-home/file-tree-perm-delete-system-trash.test.mjs`。

**底稿定位（EvidenceLink `locator` prop，尽调 P3，改这块之前必读）**：宿主
`openFile(file, {locator})` → `tab.pendingLocator` → `FilePreview` 的 `locator` prop →
`applyLocator()` 拷成 `appliedLocator` 并 `$emit('locator-consumed')`（不清 prop 的话切回
标签会重复跳转）。**locator 的分型 schema 见 `docs/superpowers/specs/2026-08-21-evidence-link-p0-design.md` §1.4，
不许在前端改口径**；解析、坐标换算全在 `utils/evidenceLocator.js` 的纯函数里
（`parsePdfLocator` / `parseImageRect` / `parseMediaStartSec` / `imageTransform` / `imageRectBox`），
组件里只做渲染与播放器控制。三条硬规矩：

- **缺字段一律退化成「只打开文件」**。坐标常来自 OCR 或外部核查服务，少给一个数是常态，
  纯函数这时返回 null，组件就什么都不画。**绝不补默认值凑一个框出来**——补出来的是假高亮。
- **pdf 不做「叠在原生视图上的高亮」**。PDF 由 Chromium 内置插件在 iframe 里渲染，它是
  不透明的：页面的实际像素位置、滚动量、工具栏高度都读不到，照着 `#page=` + `view=FitH`
  猜出来的坐标会把高亮画到别的行上。所以做法是：跳页走 `pdfSrc` 的 `#page=`，**高亮交给阅读器自己**：
  `pdfSrc` 再拼 URL 文字片段 `&:~:text=开头,结尾`（`pdfQuoteFragment`，dev-board#2513）。Chromium 内置 PDF 阅读器
  （Electron 45 / Chrome 159 实测，同源、跨源 iframe 与 blob URL 都行）按片段高亮并滚到引文，不要求词边界、
  英文跨行能配上；中文在 PDF 换行处没有空格，整句配不上，所以只取开头/结尾各 8 字（英文各 4 词，≤16 字/≤8 词整句）；
  截在词中间的长英文引文（≥100 字、以字母结尾）结尾去掉最后一个词；片段只高亮第一处，`occurrence>1` 不给片段。
  片段与 `pdfViewerPage` 一起在 `applyLocator` 定下（`pdfViewerFragment`，进 iframe key）。不认片段的阅读器只当 hash 多一段。
  `.evidence-locate-card` 是阅读器**上方**的一行（`.preview-pdf` 改 flex 列、卡 `order:-1`，不再绝对定位压在页面上；
  右上、右下都压过正文，dev-board#2506/#2513），默认收起：第几页 + 引文（或查找状态）+ 复制；展开看整段引文。
  有引文时不画 A4「页位图」——只有一道横线的白框看不出东西（走查 #6），高亮交给文字片段；**只有 `rects` 没有引文**时阅读器无字可高亮，条默认展开并画页位图（`pdfMapRectStyle`，review-2409 #7）。
- **只有 `quote`、没有 `rects` 时到后端查（dev-board#2506）**：`applyLocator` → `lookupPdfQuote` →
  `services/pdfLocate.js` → `GET /api/projects/{pid}/files/{fid}/pdf-locate?quote=&page=&occurrence=`
  （`ProjectFilePdfLocateController` + `service/file/PdfQuoteLocator`，PDFBox 文字层、去空白逐字归一匹配）。
  查到就把 `page`/`rects` 补进 `appliedLocator`；阅读器的 `#page=` 与 iframe key 读的是单独的 `pdfViewerPage`，
  页码晚到时只有**卡还开着、指针没进过阅读器**（`markPdfViewerTouched`，iframe `@mouseenter`）才重挂跳页——
  用户已经在翻、或关了卡，就只在卡上写第几页，不把人拽走、不重下流式文件。卡片状态 `pdfLocateStatus`：
  `searching`「正在查找」/ `missing`（服务端 `found:false`）「未在本文件中找到」/ `noText`（`found:false` 且
  `hasText:false`，扫描件）「没有可搜索的文字」/ `failed`（请求失败、无项目 id）「暂时查不到」——**只有 missing 才许说
  未找到**。旋转页只回页码不画框。插件引文、依据窗格、AI 引用都走这条。
  接口开销有上限：文件超 64MB 不查、只扫前 2000 页、10 秒抽字预算（超限回 `truncated:true`），整份文档一个
  stripper 顺序抽一遍、命中即停，流缓存走临时文件；结果按 文件 id+updatedAt+大小+参数 缓存在控制器里（LRU 256）。
  不存在 / 别的项目 / 无权读回同一个 `FileAccessDeniedException`；PDFBox 的运行时异常一律映射成「无法读取」，不透原文。
  匹配前整串 NFKC（分解形重音与合成形对齐）；**阿拉伯语/希伯来语未处理**：Collector 用的是视觉序的 TextPosition，
  不是 PDFBox 方向校正后的串，RTL 多词引文大概率找不到。
  回归：`tests/evidence/pdf-locate-card.test.mjs`、后端 `PdfQuoteLocatorTest` / `ProjectFilePdfLocateControllerTest`。
  文字片段配不上（中文片段跨了换行、扫描件、同一句出现多处）时页内没有高亮，只有定位条上的引文原文；
  再进一步只有两条路：引 pdf.js 自己渲染页面，或后端出「页面 PNG + 引文 rects」。
- **PDF 的页级操作在后端，不在预览层**（dev-board#805）。合卷 / 拆分 / 提页 / 删页 / 转正 /
  编页码与贝茨号是 `PdfTools` 的六个工具（`pdf_merge` / `pdf_split` / `pdf_extract_pages` /
  `pdf_delete_pages` / `pdf_rotate_pages` / `pdf_add_page_numbers`），底层 `PdfEditService`（PDFBox）。
  契约是**产出项目内新 PDF、原件一个字节都不动**，收尾只刷文件树、不发 reload_file，
  所以预览这一侧什么都不用改——用户在文件树里看到的是一份新文件。
  页码范围用 **1 基**（`pdf_inspect` 的 `pageIndex` 仍是 0 基），完整契约与地雷见
  `.claude/agents/ref/ai-chat/file-and-pdf-tools.md` 的「PDF 页级操作」。
  顺带：`PdfEditService.resolveCjkFontFile()` 现在会跳过 CFF 轮廓（sfnt 标签 `OTTO`）的字体——
  仓内那份 `NotoSansSC-Regular.ttf` 就是，PDFBox 嵌不进去，早先带中文的 `pdf_replace_text`
  会因此直接失败。
- **图片画框要跟着缩放/平移/旋转走**。`imageTx/imageTy` 的口径是**旋转后外接框的左上角**，
  `imageTransform` 按角度补一段平移把外接框推回该处，`imageRectBox` 用同一套口径算框——
  三处（居中摆放 `applyImageView`、缩放锚点 `zoomImageTo`、画框）共用一份 tx/ty，别在组件里
  另写一份换算。旋转只走 90° 步进（`imageRotate`），转完重新适应窗口。
  框**常驻**（缩放旋转后还要能核对），3s 后撤掉的只是压暗周边的那圈 `box-shadow`；
  工具栏「定位框」按钮可收起/重新亮出。
- **音视频交给 `components/media/MediaPlayer.vue`（dev-board#1023/#1024/#1025）**。FilePreview 只传
  `:kind :file :project-id :locator-sec`（`mediaLocatorSec`）并按 `mediaKey`（文件 id + wpsFileId）
  重建；取源、控制条、字幕、快捷键、时间标记全在播放器里。契约照旧：元数据就绪后 seek 并
  **`pause()`**、带定位绝不自动播放（`el.autoplay` 恒 false，自动播放只由 `afterMetadata` 决定），
  落地后 emit `locator-consumed` 一次；同一文件同一时刻再次被点中时 FilePreview 调播放器的
  `relocate()`（locatorSec 没变、watch 不触发）。媒体元素**命令式创建**
  （`document.createElement('video')` / `new Audio()`），模板里不许出现 `<video>`/`<audio>`：
  uni 会把它编译成自家组件，事件名与 ref 都不可靠。播放器模板一律原生 `div/span`，不用
  `view/text`——uni 会把 view 上的键盘/鼠标事件重建成普通对象（target 不是真节点、shiftKey 丢），
  快捷键与滑轨拖拽都要真事件。取源走直链 `?token=`（后端 Range，流式），`error` code 2/4
  回退一次 XHR blob（`_mediaReqId` 竞态防护随之搬来），日志里的 URL 一律 `redactToken`。
  CC「生成字幕」与右键转写同走 `confirmPaidTranscription`（dev-board#968，会扣 Credits）。
  平台档欠录音转写告知时，「生成字幕」先过 `utils/asrNoticeGate.ensureAsrNotice`（dev-board#2609）：就地拉起会议录音面板同一个宿主告知框（`confirmAsrNotice`），确认后接着付费确认与提交，取消则不提交；本机/byok 档不涉及告知，读不到档位时放行、由后端拦。回归 `tests/meeting-recorder/caption-notice.test.mjs`。

测试：`frontend/tests/evidence/locatorGeometry.test.mjs`（坐标换算，含四个旋转角与 CSS
transform 的自洽互校）、`previewLocate.test.mjs`（pdf 与图片定位各一个可复现实例，抠组件方法体真跑）、
`previewLocateRender.test.mjs`（用 vue 自带的 compiler-sfc + server-renderer 把模板真渲染成
HTML 再断言——模板里 class 名写错、v-if 挂错分支、i18n 键打错，只跑方法体的那份测试一个都发现不了）。
三份都在 `npm run test:evidence` 里，CI 跑。**模板里的中文注释会原样进 HTML**，
断言标签属性要先剥注释。音视频那一半在 `npm run test:media`：`tests/media/previewLocate.test.mjs`
（定位契约）与 `mediaPlayerRender.test.mjs`（`sfcLoader.mjs` 连 script 一起装载做 SSR 真渲染，
uni 依赖换桩；SSR 合并 class 的顺序不固定，按「含有这个类」断言）。

**反馈浮窗的第二个截图消费者**：`FeedbackWidget.vue` 也走 `host.ocr.startSelection({mode:'window'})`，
自带一份等价的裁剪算法（不复用 project-overview 的实例态方法组）。改截图 IPC 的返回结构
（`{dataUrl, selection, bounds}`）要同时改这两处。见 `.claude/agents/feedback-optimizer.md`。

**OCR**：desktop 框选与抓屏（见截图）；后端 `controller/OcrController.java`（POST /api/ocr/recognize、GET /temp/{fileName}）+ `service/OcrService.java` + `service/ocr/AliyunOcrClient*`——**后端 OCR 实际链路是阿里云**；MinerU 只在 desktop 服务栈（mineru-service.js）与 PPTX 工具链出现，OCR 后端未直接对接 MinerU。
  **AI 读项目文件也走同一个 `OcrService`**：`read_file` / `read_document` / `extract_file_text`
  三个工具都按 `ai.context.ocr-extensions`（jpg/jpeg/png/gif/bmp/webp/pdf）判定，
  图片直接 OCR、PDF 先抽文字层抽不出（扫描件）才 OCR，走的都是
  `FileContentExtractorService.extractTextWithOcr`。
  **扣费点全仓只有一个**：`OcrService.recognizeGeneral`（平台代采档 → `PlatformGatewayClient.call("ocr","recognize")`，
  <b>按次</b>；PDF 每页一次）。所以「这份文件花没花钱」的唯一判据是它被调了几次——
  带文字层的 PDF 自 dev-board#800 起一次都不调（判据 `service/file/PdfTextLayer.isUsable`），
  测试里用 `verify(ocr, never()).recognizeGeneral(...)` 断言的就是这件事。
  **AI 路径同样受「扫描件识别」设置约束（dev-board#1901）**：上传前过 `service/ocr/OcrCloudConsent`，
  非「允许云端识别并计费」即跳过并说明，详见 `.claude/agents/ai-chat.md`「读取类工具的 OCR 路由」。
  页数上限 `ai.context.ocr-max-pdf-pages`（默认 20）**只约束 OCR 路径**，文字层整篇抽取不设限；
  触发时正文末尾会明写「仅识别前 N 页」。抽取结果按 fileId + 物理文件 mtime/size
  落库缓存（`project_file_text_cache`），同一份扫描件跨重启只识别一次。
  **识别文字按行给出（tutorial-series#155）**：阿里云 `content` 把整页拼成一行（空格分隔，0 个换行），
  两档的 `OcrResult.text` 一律由 `OcrResult.lines(raw, content)` 从 `raw.subImages[].blockInfo.blockDetails[]`
  逐行拼出（子图之间空一行），raw 无分块才退回 `content`；`raw` 原样保留。截图摘录、AI 读扫描件、
  右键导出同时受益。不改请求参数、不增调用次数。回归 `OcrLineBreaksTest`。
  阿里云把千分位写成全角「4，200，000」：凡读阿里云文字处（`lines`、`AliyunLayoutReader` 的段落与单元格、
  可搜索 PDF 文字层）一律过 `OcrResult.digitGroups`，只改「数字，三位数字」里的逗号。回归 `OcrDigitGroupingTest`。
  **保留版式的 Word / 可搜索 PDF（tutorial-series#155 第二期）**：右键子菜单后两项，
  `FileOcrService.Output.LAYOUT_DOCX / SEARCHABLE_PDF` → `OcrExportService`。云端走同一扣费点
  `recognizeGeneral(base64, layout=true)`：两档同一白名单（`AliyunOcrClient.buildRequest` 与官网
  `buildOcrRequest`）只开 `OutputCoordinate=points`、`OutputStamp`、`AdvancedConfig.OutputTable/OutputParagraph`，
  仍是一页一次；不传 layout 时请求与旧版逐字节一致。**默认 RecognizeAllText 不返回任何坐标**，
  旧网关会忽略 layout，于是第 1 页识别后立即检查坐标、缺失即 `layout_unsupported` 停整批（只扣这一页）。
  版面重建 `AliyunLayoutReader`：阿里云自带的 paragraphInfo 在双栏页会把左右两栏同一行拼成一段，
  块顺序也是左右交错——阅读顺序只能按坐标自己做（找栏间空隙需≥3 对并排行；跨栏行/表格/单侧孤立行切带，
  带内先左栏后右栏）。印章：剔除落在章内且与章识别文字吻合的块；章图只留红色像素（否则章下印刷字重影），
  锚定到它压着的段落（positionV relativeFrom=paragraph），重排后跟着签名走。`LayoutDocxWriter`
  **刻意不跑 `DocxStyleHelper.applyProfile`**（会重置纸张、给标题自动编号、重排表格）。本地档
  `MineruLayoutReader` 把 MinerU markdown（含 HTML 表格的 rowspan/colspan）映射到同一 `OcrLayout`。
  可搜索 PDF `SearchablePdfWriter`：渲染模式 3 隐形字、按行宽水平缩放、支持 0/90/180/270 旋转页。
  **字体雷**：PDFBox 写 ToUnicode 时取字形的第一个码位，STHeiti 等字体里「方人日月…」与康熙部首共用字形，
  抽出来变成 U+2F45 之类，搜「甲方」零命中；`SearchablePdfWriter.aliasedCharacters` 检出即拒绝生成。
  打包版自带 `cjk-kai.ttf` 无此问题。带文字层的 PDF：可搜索→`already_searchable` 不上传；版式 Word→本机
  pdf2docx（无组件退回文字版 Word）。**选路**：本机 MinerU 就绪且偏好非「云端」即走本地（不弹上传告知、不计费），
  本地失败返回 `local_failed`，前端以同一勾选式告知询问是否本批改用云端（请求带 `route:"cloud"`，仍需同意版本）。
  **右键路径要自己拉起本地服务（0.79.0 真机复测）**：后端只判组件已装就选本地，但工作台里只有
  AI 工具/组件面板会 `host.services.ensure`；宿主 mixin 在批处理开始前尽力 ensure `pptx-service` 与
  `mineru-service`（未装立即 disabled、不下载），否则每份都 `local_failed` 并劝用户改云端。
  发布版 MinerU 会输出跨空行的 `<details><summary>seal</summary>…</details>`（章面 OCR 乱码），
  `MineruLayoutReader` 整块丢弃、保留章图；以标签开头的其它块只取文本（夹具 `mineru-packaged.md`）。
  识别结果按文件内容 SHA-256 缓存在 `storage.local.root-path/.ocr-cache`（`OcrResultCache`，300 条），
  两种导出只识别、只计费一次；无坐标的结果不入缓存。回归：`AliyunLayoutReaderTest`（真实返回夹具
  `src/test/resources/ocr/`）、`LayoutDocxWriterTest`、`SearchablePdfWriterTest`、`MineruLayoutReaderTest`、
  `OcrExportServiceTest`、`FileOcrServiceExportTest`、`OcrLayoutRequestTest`、`OcrResultCacheTest`；
  前端 `npm run test:explorer-ocr`；pptx-service `backend/tests/unit/test_ocr_layout.py`。
  **改 OcrService 的失败语义要同时看 AI 这一侧**：
  那边把 `[System: ...]` 形态的失败翻译成 `Error:` 并把原因原样透给模型
  （Credits 不足 / OCR 未开通要如实报给用户，不能让模型自己推断）。契约与病灶见
  `.claude/agents/ai-chat.md` 的「读取类工具的 OCR 路由」。

**资源管理器右键「识别文字（OCR）」（tutorial-series#155，0.79）**：FileTree 对 PDF 与图片
（`utils/explorerOcr.js` 的 `OCR_EXTENSIONS`，**须与后端 `ai.context.ocr-extensions` 同表**：pdf/jpg/jpeg/png/gif/bmp/webp；
heic/tif 不在现有识别链路内）单选或多选右键，就地展开三项子菜单：复制文字 / 导出 TXT / 导出 Word。
混选里有一份不支持就整项不显示；回收站视图不显示。FileTree 只 `$emit('ocr-files', {action, items})`（整组一次），
其余全在宿主 mixin `pages/project-overview/explorerOcr.js`：
- **一份文件一个请求**：`POST /api/projects/{pid}/files/{fid}/ocr {jobId, output: text|txt|docx, name, consentVersion}`
  （`FileOcrController` → `service/ocr/FileOcrService`）；批量队列、进度卡（页面左下 `.explorer-ocr-progress`，可取消）、
  单份失败不影响其余、最后汇总都在前端（纯逻辑 `runOcrBatch`/`summarizeOcrBatch`）。
- **不新增出站请求或服务商**：图片直接走 `OcrService.recognizeGeneral`（仍是全仓唯一计费点）；扫描 PDF 走
  `PdfCloudOcrService.recognizePages`（逐页 150DPI 渲染 → 同一入口，**不设页数上限**、任一页失败整份失败不产残缺文件，纯白页不上传不计费）；
  带可用文字层的 PDF（`PdfTextLayer.isUsable`）直接返回，不上传、不计费、不问。
- **告知/计费确认沿用扫描件识别那一套**：`OcrRoutingService.preference` 为 cloud 直接走；ask 时接口回
  `status=consent_required` + 告知全文与 `VERSION`，前端用 `showDialog({checkLabel})`（勾选才能确认、不预勾选，与 ASR 告知同形）
  问**一次**，确认后本批后续文件带同一 `consentVersion`；拒绝则本批需上传的文件记为「未处理」，文字层 PDF 照常完成；
  local 一律不上传（回 `local_only`，本期资源管理器识别不接本地 MinerU）。偏好不在这里改，仍在「设置 → 账户与用量 → 扫描件识别」。
- **取消**：一批共用一个 `jobId`；`POST /files/ocr/cancel {jobId}` 按「用户+jobId」登记，`FileOcrService` 在每页上传前与落盘前复查，
  取消后不产迟到文件；已发出的那一页请求撤不回、可能已计费。未开始的文件前端直接跳过。
- **产物**：TXT 为 UTF-8，同目录 `<原名去扩展名>{fileTree.ocrOutputSuffix}.txt`（zh-CN「-识别文字」），重名由服务端 `ConflictPolicy.RENAME`
  加「 (n)」，汇总展示服务端实际名字；前端拟的名字不安全或扩展名不符时服务端回落默认名。Word 复用 `AiDocxExportService.exportMarkdownToDocx`
  （write_docx 同一渲染器与样式画像），正文经 `FileOcrService.toMarkdown`：全部 Markdown 字符转义、单换行转硬换行（`<w:br/>`）、空行分段——
  **文字为主，不还原版式**。只读成员可「复制文字」，导出要写权限；客户角色一律拒绝。
- **复制**走 `insertClipboardAndCopy(text, {saveToHistory:true})`（进剪贴板历史）；多份时按「【文件名】」分段。
- **并排校对**：导出 Word 后 `openOcrSideBySide` 开分屏，左原文件（PDF/图片预览）右 docx；原文件已在右侧时先 `moveTabTo` 到左侧，
  避免 `openFile` 去重把它在右侧重新激活。批量只并排第一份，其余在汇总里列出。
- 识别结果**不写** `project_file_text_cache`（缓存里可能躺着 AI 路径带「[System: …]」与 20 页截断的旧结果，也不读它）。
回归：后端 `FileOcrServiceTest`、`FileOcrControllerTest`、`PdfCloudOcrServiceTest`；前端 `npm run test:explorer-ocr`
（`explorerOcr.test.mjs` 纯逻辑 + `explorerOcrHost.test.mjs` 宿主 mixin 与 FileTree 接线）。未做真机：真实阿里云返回的换行粒度、长扫描件耗时与分屏观感。

## preload IPC 通道（desktop/preload/preload.js，window.checkbaDesktop）

- app：`checkba:app-open-internal`（订阅）、`checkba:ui-confirm`（应用内确认弹窗，不被 BrowserView 遮挡）
- browser：invoke create/navigate/set-active/set-bounds/set-views-visible/destroy/get-bounds/wait-ready/get-snapshot/set-ua；订阅 open-new-tab/webmark/title-updated
- ocr：invoke start-selection/capture-window/desktop/view/screen；订阅 selection-result/selection-error
- clipboard：订阅 `checkba:clipboard-copied`
- backend：invoke restart；订阅 status
- model：invoke status/download/cancel/remove；订阅 progress
- services：invoke `checkba:service-ensure`
- utils：invoke `checkba:fs-read-file`（唯一保留的文件读取；旧任意路径 readFile/writeFile 已移除缩小攻击面）
- fs：invoke `fs:showOpenDialog`
- zetaoffice：invoke `checkba:zetaoffice-editor`

## IPC 订阅的正确模式（PR#148/#151 权威范例）

navigateTo 页面栈会存活多个 project-overview 实例，各自绑定全局监听 → 一次事件 N 份副作用。这是**全页面级地雷**。正确模式（都在 project-overview.vue）：
- 活跃实例指针 `window.__checkbaActiveOverviewVm`（mounted ~:1992 置 this，beforeDestroy ~:1783 置空）；守卫 `isActiveOverviewInstance()`（~:2960），全局事件处理先判 `if (!this.isActiveOverviewInstance()) return`（范例 ~:2006/:2046/:2084/:2228）。
- 剪贴板订阅（~:3274-3290）：`_desktopClipboardUnsub` 保存反订阅函数防重复订阅；去重状态挂 window 而非组件实例（`window.__checkbaClipLastText` ~:3258）。
- 编辑器同款模式：非响应式注册表 `_libreExecMap`/`_libreRefs` + `syncLibreExecutor()` 活跃指针（~:5855-5904，注释标明"同 PR#151 模式"）。
**新增任何全局 IPC/事件订阅必须套用此模式。**

## 面板在 project-overview.vue 的挂载点

FilePickerDialog :298 / EasyVoicePane :537 / DesensitizePane :543 / SearchPanel :550 / PluginPane(左栏) :555 / FileStagingArea :578 / BrowserPane 左:719 右:786 / FilePreview 左:749 右:816 / ProjectFavoritesPanel :892 / ClipboardPanel :900。import 区 :1217-1233，components 注册 :1293-1312。

## 已知地雷

- **server 模式按用户限频（2026-11-12）**：`/api/browser/proxy` 按票据 userId 计 `browser-proxy-per-minute`（默认 120，超限回纯文本 429 给 iframe）；`/api/ocr/recognize` 与资源管理器「识别文字」`/api/projects/{p}/files/{f}/ocr` 共用 `ocr-per-minute`（默认 20，桶容量 20、之后每 3 秒一个；资源管理器批量识别 `explorerOcr.js` 遇 429 按 `retryAfterSeconds` 等待后重试同一文件，最多 5 次、取消即停；其余调用由 `request()` 显示后端 message）。local-mode 旁路。契约见 eng-infra.md「部署与其它」。

- **commons-compress 1.26+ 依赖 commons-lang3 ≥3.14（ArrayFill）**：Spring Boot 3.2 BOM 曾钉 3.13，
  PR#435 起 pom 属性覆盖；升 Boot 3.5.16 后覆盖为 `<commons-lang3.version>3.18.0</commons-lang3.version>`
  （BOM 的 3.17.0 有 CVE-2025-48924），别删、别降到 3.14 以下。缺了它，
  压缩包预览/解压遇到老 PKZIP imploded 条目（`BinaryTree` 解码）与 tar 写路径会
  `NoClassDefFoundError`——且是 Error，`walkArchive` 外层 `catch (Exception)` 兜不住，直接 500。
  回归用例 `extractZipWithImplodedEntryDecodesContent`（fixture `imploding-8Kdict-3trees.zip`）。
  升级 Boot 或 commons-compress 时重新核对这对版本。
- BrowserView 弹窗守卫模式与 window.open 消费者、截图假死根因见 v0.6.1 修复（desktop-interaction-bugfix 记录）；改 BrowserView 生命周期务必测全屏/黑屏恢复路径。
- **摘下窗口的 BrowserView 会被 Chromium 冻住渲染进程**（后台标签的正常待遇，页面状态照留）。
  自动化里往冻着的 target 里 evaluate 会一直挂到 CDP 的 protocolTimeout，最后只落一句
  「Runtime.callFunctionOn timed out」——desktop-e2e 那一段为此自带超时与「等它醒过来」轮询。
- **图片预览的滚轮/双击不许写回模板 `@wheel`/`@dblclick`（dev-board#1014）**：`.preview-image` 是 uni `<view>`，
  uni-h5 的 `createNativeEvent` 只给 click / mouse* / touch / 键盘补字段，`wheel` 丢 deltaY 与 clientX/Y、
  `dblclick` 丢 clientX/Y——症状是「滚轮只能缩小不能放大、缩放时图跳到左上角」。现在由
  `FilePreview.syncImageViewportListeners`（mounted + updated，跟随 v-if 重建换元素）原生挂载，
  取值口径在 `utils/imageWheelZoom.js`（取不到 delta 不动、取不到坐标退视口中心）。`@mousedown` 在补字段分支里，
  不受影响。回归 `tests/project-home/image-preview-wheel-zoom.test.mjs`。
- **浏览器面板的注入脚本是一行**：加代码时别顺手写 `//` 注释，整段会当场死掉且只在页面控制台
  留一句 SyntaxError（详见上面「注入脚本的三条硬规则」）。app-e2e 的 J6.7 与
  `BrowserProxyControllerTest` 都能拦住。
- **给网页标签加保活池要分宿主**：Web 走组件池，桌面走 BrowserView detach；两边都开等于
  桌面端把多个 BrowserView 同时挂上窗口。
- 剪贴板去重靠指纹+window 级状态，改动监听逻辑先读 PR#148/#151 教训。
- **剪贴板轮询不许每 tick 整图解码（dev-board#869）**：`readImage()` 在 macOS 上是「TIFF 解码 → PNG 编码 → PNG 解码」整一趟
  （2010x1466 实测 71ms/次），图躺在剪贴板里时旧轮询让主进程空闲 CPU 常驻 7–11%。现在 macOS 由常驻
  `/usr/bin/osascript`（JXA，`clipboard-watch.js` 的 `startChangeCounter`）每 0.5 秒读 `NSPasteboard.changeCount`，
  序号没变就不读图；Windows/Linux 或 helper 退出时 `getChangeCount()` 为 null，走兜底：`availableFormats()` 与上一 tick 相同则整图
  每 `IMAGE_RECHECK_TICKS`（5）个 tick 才重读一次，格式集一变当 tick 重读——代价是「图换图且格式集不变」最多晚 5 秒被发现。
  helper 父进程没了会自己退；`stopClipboardWatcher` 负责杀它。回归 `desktop/tests/clipboard-watch.test.js`。
- **`checkba_user` 在桌面免登下恒空，不是登录态判据**：拿它当闸门会静默关掉整个功能，
  而后端在 local-mode 无视 header 一律解析本机用户，读接口照常有数据，症状伪装成
  「数据停在某一天」而不是「未登录」。剪贴板采集就这么断了半个月（dev-board#455），
  详见上面剪贴板段的「采集链路的登录态红线」。
- `checkba:fs-read-file` 有敏感路径拦截，别为新功能开任意路径读写。
- Kokoro 大陆网络 401 = hf_xet 绕镜像问题，禁 xet 修（PR#142）。asr-models 的下载走同一条路，同样禁 xet。
- **Kokoro 英文音色的运行时出网（dev-board#591）**：misaki 的 `en.G2P` 缺 `en_core_web_sm` 时会 `spacy.cli.download`（先 GET raw.githubusercontent.com 的 compatibility.json，再 `pip install` 进 `sys.executable` 的 site-packages，也就是 App 包内），`HF_HUB_OFFLINE=1` 管不到。kokoro-runtime 1.0.0 的 lib 就缺它（实测离线时 af_/bf_ 合成 500，中文不受影响）。现在三道闸：lock 钉死模型 wheel、`app.py` 的 `_require_en_spacy_model()` 缺模型直接拒绝、pack-release 冒烟在死端口代理下真跑 `en.G2P()`（契约测试 `desktop/tests/kokoro-offline-english.test.js`）。**lock 改动要走 pack 发版才到用户手里**。中文 pipeline 的 `ZHG2P` 没传 `en_callable`，不碰 spaCy。
- **asr-service 不像 kokoro 那样把服务门在模型上**：kokoro 的 descriptor 有 `enabled`（没模型不起进程），asr-service **没有**。就绪探测必须能分开「服务没起」（重启应用）与「模型没下」（下 1.5GB），不起进程就只剩前一种结论，用户照提示重启一万次也不会有模型。
- **`POST /api/files/{id}/upload` 同时是编辑器自动保存的落点**（`LibreOfficeEditor.uploadBytes`
  不带 `X-File-Total-Size` 头，命中 `FileController` 的 legacy 分支）。挂在那条分支上的
  「上传完成」副作用因此在一份正在编辑的文档上**每存一次盘就跑一次**。
  已踩过一次：`AutoTaggingService` 每次都调一遍 LLM 拿 5 个新词，而
  `getOrCreateSystemTag` 只按精确字符串去重，标签无上限累积（实测单文件 338 个），
  每次自动保存还白烧一次辅助模型的钱。修法是**在 AutoTaggingService 里加幂等闸**
  （文件已有系统标签就跳过，`AutoTaggingServiceTest` 钉住），不是在 FileController
  里按调用方分类——那要靠猜谁是自动保存。
  **同一条分支上的 `refreshProjectKnowledgeIncremental` 不要跟着砍**：它只做
  `retrieverCache.remove(projectId)`，几乎零成本，而且内容变了让缓存失效正是对的，
  砍掉会让 AI 读到旧内容。往这条分支上加新副作用前，先问「一份文档存 60 次盘，
  这件事跑 60 次可以吗」。
- **免费额度的红线**：剪贴板是「隐藏超出部分」、缓存区是「拒绝新增」，两者都**绝不删除或清理用户已有数据**。任何"顺手清理超额记录"的改动都是回归——用户付费后必须能看到之前被隐藏的全部内容。
- **解锁后的即时刷新（dev-board#201）**：`limited/hiddenCount` 都是后端算的，购买成功后组件不重拉就会停在旧值。`UnlockHint` 购买成功广播 `awd:entitlements-changed`，`ClipboardPanel` 与 project-overview（暂存区用量）都订着它重拉——新加带额度横幅的面板必须同样订阅，别只依赖组件重建。
- **权益失效不等于把人锁在外面**：`applyOnStartup` 无条件应用自选存储根（权益失效后数据照常读写），因此 `GET /api/storage/location` 与「恢复默认位置」都**不设权益闸**——否则 Key 被吊销 + 外置盘拔掉的用户既看不到自己数据在哪，也换不回默认位置。付费闸只加在「改到新的自选位置」这个动作上。
- `StorageException` 默认落到通用异常处理器会被替换成「服务器内部错误」（防路径回显）。存储位置那几条用户语言文案是在 `StorageLocationController` 里转成 `IllegalArgumentException` 才送出去的，新增可回显文案要走同一条路且确保不含路径。

## 变量库（2026-08-27 已前端隐藏，dev-board#216）

维护者裁决「不稳定、不好理解，干掉」，执行口径是**前端隐藏、深层保留休眠**（拆除
牵连 LOWA 变量书签胶水，风险大于收益）。隐藏的唯一开关是
`config/panelRegistry.js` 摘掉 `'variables'` 条目 + `config/commands/view.js` 摘掉
`view.toolVariables` 菜单项（`menuCommands.js` 的 `toolVariables` 状态键同删）——
底栏 tab、三档停靠、菜单、状态条入口全部随之消失，存量 `awd_panel_docks` override
由 `sanitizeDockOverrides` 自动清掉。

**仍然活着、动别的功能时别误伤的休眠件**：
- `project-overview.vue` 三处 `VariablePanel` 宿主是**不可达死分支**（left/bottom/right
  host 的 `=== 'variables'` 判断永远不命中），import 与 `getLibreVariableBridge` /
  `handleOpenCreateVariable` / `handleSyncVariable` 三个方法都还在；
- `/pages/variable-library` 独立页仍可直链打开（app-e2e J7 钉着它能渲染）；
- 后端 `/api/variables*`、`/api/file-variables` 端点与数据表原样保留（用户数据不动）；
- LOWA 变量书签胶水（`libreofficeExecutorClient.js` / `office_thread.js` 里的
  variable 函数）一行没动——引擎胶水是高危区。

恢复 = 把注册表条目与菜单项加回来；彻底拆除 = 以上清单倒着清，并同步
`tests/panel-dock/dock-resolve.test.mjs`（已按隐藏后的成员改写）与 e2e J7。

## 验证

- desktop 服务栈：`cd desktop && npm test`（service-manager/model-manager/pysvc-runtime/**browser-views**/**clipboard-watch**）。
  `browser-views.test.js` 钉住的就是上面那套记账：复用不重载、detach 不销毁、隐藏恢复只挂回前台、双开计数。
- 后端相关单测：TtsServiceTest、FileControllerChunkedUploadTest、ProjectFileService*Test、
  **BrowserProxyControllerTest**（SSRF 例外名单默认关、注入脚本能解析、proxify 绝对地址 +
  URL_CHANGED、JS 字面量转义、HTML 带 charset）等；收藏/搜索/OCR 暂无专属测试。
- 剪贴板：`cd frontend && npm run test:clipboard`（`tests/clipboard/`，node:test）——采集桥的
  登录态闸门（桌面免登下必须订阅、浏览器未登录仍不采集）、桌面失败提示每会话至多一次、
  面板删除链路（DELETE → 重拉 → 列表不含该 id）、确认态不自动收起、失败走原生弹窗。
- UI 链路：`cd frontend && npm run test:app-e2e`。其中 **J6.7 浏览器面板**覆盖 Web/H5 这条链路
  （harness 自起两页小站 → 开两个网页标签 → 页内点链接跳第二页 → 切走再切回来断言仍是同一个
  文档实例 + 地址正确）。跑它要给后端加
  `SECURITY_BROWSER_PROXY_E2E_ALLOWED_HOSTS=127.0.0.1`，否则这一段会显式 skip（不假绿）。
  桌面端（BrowserView）那一半在 `npm run test:desktop-e2e`。

## 转写超时与重取结果（2026-09-15，dev-board#650）

云转写等待阈值为max(3小时,音频时长×3)，先查询上游结果再判断本地等待超时。结果下载失败保留原taskId；本地超时后重试查询原任务，不重新提交计费。兼容旧“转写超时”记录，EMPTY终态幂等，锁内用最新快照判断任务与终态。外部真正FAILED仍走原重试流程。本地请求取消不保证上游停止计费，详见 `docs/dev-notes/ai-timeout-cost-audit.md`。


## 压缩包内文件预览与拖出（dev-board#1357/#1358，2026-10-19）

`isEditorOpenableFile` 必须在 wpsFileId 兜底前排除 zip/rar/7z，否则实际工作台把压缩包送进 LOWA。`FilePreview` 保留整包列表与解压入口，`ArchiveEntriesPane.vue` 提供列表/右侧只读预览。
单条目 GET `.../archive/entry?path=...` 只读、128MiB 流式限额；本机 ZIP 直接 seek，按住方向键合并连续选择，避免每次载入整个包。POST `.../archive/import-entry`
收 `{path,parentId}`，同项目写权限、临时文件完整写入后经 `moveNew` 无覆盖发布，事务失败清理；不经 `createFile` 的空模板路径，磁盘尚未索引的同名文件也拒绝覆盖。文件夹及嵌套包需先解压，RAR5/加密限制沿用。
子预览走 `FilePreview.sourceUrl` 的已准备 blob，不伪造项目文件 ID；音视频通过 `MediaPlayer.sourceUrl`，
不出现转写写入入口。选择切换中止旧请求、释放 blob；FilePreview 卸载或换文件也中止旧图片 XHR 并作废代次。

原生拖出先经受限 `host.fs.cacheArchiveEntry({name,bytes})` 生成真实临时文件，主frame限定、128MiB单项/
1GiB总预算，相同文件名+内容复用；临时文件保留到进程退出，不能在 dragend 删除，接收软件可能迟读。
未准备完时内部复制仍可用，向外拖出提示先等待预览准备；缓存失败有重试反馈。
包内拖拽只用 `archiveEntryDrag.js` 专属 MIME/全局兜底及 `archive-drag-end`，**不发普通
`file-drag-start`，不写 `__checkbaDraggedFile`**，否则 LOWA 会为不存在的项目文件挂证据接收层。
FileTree 的节点/根/空白落点先认包内载荷，先同步快照与 claim 再 await 导入；清理复用
`installExternalDragCleanup`，仅安装一套，不再叠 `startExternalFileDrag` 的第二套。
包内条目与普通文件一样，拿到真实同步 dragstart 事件后、原生临时路径准备好时先
`preventDefault()` 再启动 Electron 拖拽，避免两套拖拽竞争宿主输入。原生启动成功不等于结束；
启动失败必须结束本次包内身份并提示，旧请求迟到失败不得清理或提示覆盖新手势。
回归：`archive-entry-preview`、`archive-media-lifecycle`、`file-tree-archive-drop`、desktop `file-drag`。

### 扫描 PDF 转 Word 的依赖与数据去向（dev-board#1387）

本地路径按 `pptx-runtime` → `mineru-runtime` + `mineru-models` 准备，复用 `component_required` 停轮/装好后续跑。专用 `/api/pdf/ocr-markdown-local` 强制 local_only，旧资源包404不回退旧端点。Python一般解析默认本地、失败不暗转云；明确配置的其它云解析入口保留。

本地不可用或失败时，`OcrRoutingService` 按当前用户的明确偏好继续：默认ask；已保存cloud允许调用既有 `OcrService` 的阿里云/计费通道；local进入既有组件准备卡。没有同意时发 `ocr_route_required`（复用同一component等待终态，编排器显示选择方式而非误说下载）。用户点击 `/api/ocr/routing/choice` 后前端自动续原会话；服务端随机decision绑定用户、会话、项目、文件及文件指纹，30分钟有效，严格重检会话归属与文件权限。用户可只选本次或记住；设置「账户与用量→扫描件识别」可更改。provider默认值、密钥、AI跨境同意、模型工具参数都不算此选择。云失败重新展示重试/本地选择，不自动无限重试；逐页全部完成才生成Word，单页失败/空白结果不产残缺文件，重试可能重复消耗已识别页的费用。OCR产物明确为内容转换而非保真布局。

取消选择调用 `/api/ocr/routing/cancel` 撤回本任务 decision，保留到期前的取消记录，迟到 choice 不得重新授权；取消不修改用户此前记住的偏好。原 run 和已续跑 run 被取消后不能借保存的 cloud 偏好继续，新任务须重新选择。前端成功交接只清 UI，不误撤权；取消失败显示重试，并保留原账户/服务端请求范围。逐页渲染前、上传前和结果导出前重检取消及权限，最后一页请求期间取消也不生成迟到 Word；已发出的 HTTP 无法撤回，已识别页面可能已计费。纯白页不上传、不计费，但仍执行取消检查。

验证：`PdfOcrDependenciesTest`、`OcrRoutingServiceTest`、`PdfCloudOcrServiceTest`、`AgentOrchestratorEditorBootingAndComponentStopTest`；前端 `tests/optional-components/ocr-routing.test.mjs` 与真实ChatInterface/SSE浏览器 `tests/chat-presentation-ui/ocr-routing.mjs`。合成输入/传输替身不等于真实付费调用、模型推理或安装包更新。专用local端点自 pptx-runtime 1.0.2 起已发布（2026-11-05 核对镜像为 1.0.5）；`layout:true`（逐行 bbox 与图片，供可搜索 PDF 与印章图）需 1.0.6 起，旧包忽略该参数、只回 markdown。


### 顶栏账户菜单与原生网页（dev-board#1417）

账户菜单也必须参与 `overlayState`：`AccountEntry` 以每实例 holder 持有，关闭、退出登录与卸载释放；工作台原有 watcher 统一执行 BrowserView 隐藏/恢复。不能只调高 CSS z-index，也不能在组件内另开显隐控制器。真实原生合成验证入口 `frontend/tests/project-home/shell-native-ui.mjs`；窗口级截图与 `win.getBrowserViews()` 同时核对，单独 `win.capturePage()` 只含渲染层，不能作为网页遮挡的视觉证据。


## 可选本地软件检测与安装引导（dev-board#1416，2026-10-21）

`ExternalDependenciesPanel` 明确软件均可选，按用途显示；AVAILABLE 是已安装且探测成功，Docker 的 DAEMON_UNAVAILABLE 是已找到 CLI 但服务未就绪，不要求重装。MISSING 只说未找到可用程序，不断言磁盘上未安装。腾讯会议桌面 App 不等于 CLI。`TmeetCliService.probeCliStatus` 区分 AVAILABLE/MISSING/RUNTIME_MISSING/FAILED/TIMED_OUT，探测仅 `--version`，不读授权。

`TmeetCliLocator` 在 Unix 检查 Node shebang，解析配置、脚本同目录、PATH、用户 `.local/bin`、Homebrew 的 Node 绝对路径；运行、授权与检测共用前缀，不加载 shell 配置。本机 `env PATH=/usr/bin:/bin ~/.local/bin/tmeet --version` 确认原有 npm 入口因找不到 Node 返回127；修复夹具验证脚本旁 Node 在精简 PATH 下被使用；另用编译后的生产定位器在同一精简 PATH 执行本机 `--version` 返回0，未读取授权或安装软件。Windows 仍保留参数数组与 shim/包路径校验。

安装指引核验来源（2026-10-21）：腾讯官方 https://github.com/TencentCloud/tencentmeeting-cli#安装 的 `npm install -g @tencentcloud/tmeet`，前置 Node.js LTS；LibreOffice https://www.libreoffice.org/download/ 保留官方选择系统/架构的下载页；Docker https://docs.docker.com/desktop/setup/install/mac-install/ 与 https://docs.docker.com/desktop/setup/install/windows-install/ 的 main/{arm64,amd64} 官方安装包链接（Windows ARM 按官方标明抢先体验）。打开页面/复制命令不表示安装完成，回到页面重新检测。所有按钮只响应用户点击，不后台下载或安装。

回归：`TmeetCliLocatorTest`、`TmeetCliServiceTest`、`ExternalDependenciesControllerTest`、`PythonToolsDockerProbeTest`、`LibreOfficePdfConverterTest`；`tests/external-dependencies/preparation.test.mjs` 与 `preparation-ui.mjs`。UI/API 与剪贴板均用替身；不代表 Windows 真安装、Docker 服务启动或腾讯账户授权已实测。

## PDF 加载与保活（dev-board#1504/#1514）

`PdfPreviewPane.vue` 为工作台 PDF 提供每窗格最多2个已访问查看器，隐藏用 visibility，保留页码/缩放，不对所有 FilePreview 无界保活。关闭、项目/账户/实际权限变化清理池，后台版本变化逐出。成员轮询按当前用户的身份、全局角色和项目有效角色判断；所有者不依赖成员清单，其他成员变化或同内容新数组不销毁查看器。权限重建后仍把当前 PDF 记入池。`FilePreview.reloadFromBackend()` 强制刷新，即使 wpsFileId 未改变；取消旧请求并以请求世代隔离迟到结果。

H5 的项目 PDF 先用鉴权 HEAD 校验，再让内置查看器直连 `/api/files/{id}/download?inline=true`，复用媒体 URL 的 session 鉴权，不打印带 token 的 URL。Spring 与轻量 LocalCore 同时支持 PDF-only inline，原下载仍 attachment，Range 和每次权限校验不变。旧服务未支持 inline、查看器加载失败时回退鉴权 Blob；sourceUrl 与非 H5 保留 Blob 路径。iframe load 仅为导航接收确认，首屏性能必须另看正文像素。

版本恢复按 affectedFileIds 处理 PDF，包括受保护的项目版本流程；AI 后端更新有新版本号时等待 watcher 的既有加载，无新版本号则显式重载，两者都须等待查看器接收结果，失败不得报更新成功；文件树同步同时更新 PDF 版本及大小。覆盖测试：`tests/project-home/pdf-version-restore.test.mjs`；后端 `FileControllerRangeTest`、`LocalCoreHttpReadsTest`。PDF 按真实阅读/AI修改/版本能力验收，不把 Word 的输入和保存结论外推。

**录音文件页后处理（dev-board#1670）**：`media/MediaPlayer.vue` 仅在工作台两栏显式开启 recordingActionsEnabled 且音频转写 ready 时挂 `RecordingActions.vue`，通过 `FilePreview` 的 `ai-prompt` 事件接工作台两栏的 `handleMeetingMinutesStart`。纪要复用 minutes-prompt，待办使用 todos-prompt（writer + 源录音可读 + TRANSCRIBED 校验；真实 task_list/task_create，不是 todo_write；负责人沿用日历 @ 成员关联语义，不新增对外通知），导出复用会议 export 接口保存 DOCX 并发 files-changed→extracted 刷新资源树。请求期间互斥，切文件/卸载使迟到结果失效。音频播放与转写的计费流程未改变；视频、Word/PPT/Excel/PDF预览不挂此入口。回归：`node --test frontend/tests/media/*.test.mjs`。

**访谈笔录（问题 31，dev-board#1713）**：会议录音面板「生成会议纪要」旁与 `RecordingActions` 各有「生成访谈笔录」，走同一个 `POST /api/meetings/{id}/minutes-prompt`，加 query `format=interview` 时改调 `MeetingRecordingService.buildInterviewKickoffPrompt`（缺省仍是纪要）。kick-off 以「访谈笔录生成任务」/ "Interview record generation task." 开头，对应 `backend/skills/meeting-recorder/skill.yml` 的 `访谈笔录` / `interview record` 触发词；问答体格式在 `prompt.md` / `prompt.en.md` 末节，产物由 AI 用 write_docx 存为「访谈笔录-<原标题>.docx」（英文 "Interview Record-<title>.docx"）。改开头要同步触发词，`MeetingRecordingServiceTest`、`BuiltinSkillsTest`、`MeetingRecordingFileAccessTest.interviewFormatUsesInterviewPrompt` 两端锁着。
