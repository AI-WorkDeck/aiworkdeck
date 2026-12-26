# utility-tools / 浏览器面板、网页代理与收藏夹

从 `.claude/agents/utility-tools.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 分组清单（前端组件 / desktop 宿主 / 后端 API 三层）（节选）

**浏览器**：`frontend/src/components/BrowserPane.vue`；desktop `desktop/main/browser-views.js`（BrowserView 注册表）+ `desktop/main/main.js`（`makeBrowserView` 建 view 并接事件、window.open 拦截转工作区新 tab → 事件 `checkba:browser-open-new-tab`、全屏/黑屏兜底恢复、IPC handlers）；后端 `controller/BrowserProxyController.java`（GET /api/browser/proxy）。
浏览器面板的 view 没有 preload，保留 WebRTC（`webrtc-policy.js` 的 `default_public_interface_only`，不暴露局域网地址）；用户网站真做 ICE 收集时 macOS 防火墙可能弹窗，这是有意的。本应用其它界面拿掉了 RTCPeerConnection，见 ref/eng-infra/webrtc-ports.md「启动不在网卡上开端口」。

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

**红线：不做自动网核抓取**。维护者 2026-08-21 拍板「网核只留接口，不做自动逐站爬取，不碰验证码与合规风险」。别在浏览器面板/截图链路上做「输入公司名自动跑一遍企业信用公示/裁判文书/失信被执行人」这类批量抓取——尽调的网核走离线适配层（用户手工把外部工具导出的 zip 交进来，`service/evidence/webverify/`，见 `.claude/agents/ref/ai-doc-bridge/evidence-delivery.md`「P3 网核 zip 接入」节）。浏览器面板仍是给律师自己开网页看、随手收藏、随手截图的地方，这条红线不影响它。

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

## 已知地雷（节选）

- **server 模式按用户限频（2026-11-12）**：`/api/browser/proxy` 按票据 userId 计 `browser-proxy-per-minute`（默认 120，超限回纯文本 429 给 iframe）；`/api/ocr/recognize` 与资源管理器「识别文字」`/api/projects/{p}/files/{f}/ocr` 共用 `ocr-per-minute`（默认 20，桶容量 20、之后每 3 秒一个；资源管理器批量识别 `explorerOcr.js` 遇 429 按 `retryAfterSeconds` 等待后重试同一文件，最多 5 次、取消即停；其余调用由 `request()` 显示后端 message）。local-mode 旁路。契约见 ref/eng-infra/server-ops.md「部署与其它」。

- BrowserView 弹窗守卫模式与 window.open 消费者、截图假死根因见 v0.6.1 修复（desktop-interaction-bugfix 记录）；改 BrowserView 生命周期务必测全屏/黑屏恢复路径。
- **摘下窗口的 BrowserView 会被 Chromium 冻住渲染进程**（后台标签的正常待遇，页面状态照留）。
  自动化里往冻着的 target 里 evaluate 会一直挂到 CDP 的 protocolTimeout，最后只落一句
  「Runtime.callFunctionOn timed out」——desktop-e2e 那一段为此自带超时与「等它醒过来」轮询。
- **浏览器面板的注入脚本是一行**：加代码时别顺手写 `//` 注释，整段会当场死掉且只在页面控制台
  留一句 SyntaxError（详见上面「注入脚本的三条硬规则」）。app-e2e 的 J6.7 与
  `BrowserProxyControllerTest` 都能拦住。
- **给网页标签加保活池要分宿主**：Web 走组件池，桌面走 BrowserView detach；两边都开等于
  桌面端把多个 BrowserView 同时挂上窗口。

### 顶栏账户菜单与原生网页（dev-board#1417）

账户菜单也必须参与 `overlayState`：`AccountEntry` 以每实例 holder 持有，关闭、退出登录与卸载释放；工作台原有 watcher 统一执行 BrowserView 隐藏/恢复。不能只调高 CSS z-index，也不能在组件内另开显隐控制器。真实原生合成验证入口 `frontend/tests/project-home/shell-native-ui.mjs`；窗口级截图与 `win.getBrowserViews()` 同时核对，单独 `win.capturePage()` 只含渲染层，不能作为网页遮挡的视觉证据。
