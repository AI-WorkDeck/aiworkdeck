# licensing-billing / 登录卡、人机验证与兼容验证

从 `.claude/agents/licensing-billing.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 受限网络兼容验证（dev-board#1330，2026-10-17）

国内阿里云/国际 Turnstile 浏览器控件被网络拦截时，桌面登录卡与官网注册/重置表单可手动选「使用兼容验证」。短信本来就由官网服务器发送；兼容入口替换的是人机验证，不是短信供应商。官网 `POST /api/auth/captcha-challenge` 接收 `{phone|email,purpose:login|reset}`，返回 `{id,image,expiresAt}`；图片为服务端栅格化的 PNG data URL，无答案明文。桌面 `/api/account/captcha-challenge` 经机器账户闸代理；插件匿名桥 `/api/auth/account-login/captcha-challenge` 受桥接开关与独立图片签发限频，不能扣短信发送桶，也不信任客户端提供的 IP 字段。

发送仍用既有 `captchaToken`，兼容格式 `local:<id>:<answer>`。官网 SQLite `captcha_challenge` 存哈希、规范联系方式、用途、来源 IP 与有效期；3 分钟失效，BEGIN IMMEDIATE 原子核销，每次尝试（含错误/绑定不符）作废。挑战签发独立限制账号/IP/全局频率，发送沿用短信/邮件冷却、日配额与全局熔断。兼容验证不能借缺 token、SDK失败、主供应商未配置直接放行；不是第三方行为风控的等价替代。Java 图片签发与发送走相同出站路径，官网来源 IP 仍沿用既有可信反代边界，未添加任意 XFF 转发。

错误分层：组件加载失败、`captcha_failed`、账户服务网络失败、短信/邮件发送失败；后者保留上游已脱敏的冷却/日配额具体提示。错误联系方式是 `invalid_phone` / `invalid_email`，不得显示为验证码错误。错误/过期图需换一张；切联系方式、用途或站点清掉旧图。

验证：官网隔离空目录 `scripts/verify-captcha-challenge.mts`（cn/intl，所有外发拦截）；主仓 `frontend/tests/account/compatible-{desktop,website,addin}-ui.mjs`（合成 API + 主动阻断第三方 + 实际 PNG）；`AccountServiceTest`、`AwdkLoginServiceTest`、`AuthControllerHardeningTest`。不代表生产短信、律所网络、正式安装包或真实反代 IP 配置已实测。

## 关键文件地图（节选）

- 前端：`frontend/src/utils/siteLinks.js`（官网链接的唯一出口，替代 7 处硬编码）、
  `pages/unlock/unlock.vue`（解锁页重做，2026-09-23，dev-board#846-848，设计
  `docs/superpowers/specs/2026-09-23-desktop-login-and-dialog-redesign-design.md`）、
  `pages/admin/admin.vue`「账户与用量」的站点子区。**解锁页新结构**：站点分段控件
  （`unlock-site-seg`，`multiSite=false` 整个不渲染，`pinned` 时渲染但不可点，标识符按站点切换
  ——cn 用手机号、intl 用邮箱，两个输入框各自保留互不覆盖）；**登录与注册合一**为一个入口
  （官网验证码端点「不存在即注册」，回包带 `isNewUser`，页面上没有单独的注册页/注册按钮）；
  `onSiteSegTap` 切站**只有本机确实有东西会被清掉才二次确认**（`needsSwitchConfirm`：已连账户
  或用账户 Key 解锁），解锁页常态两样都没有，切站只是换登录目标，不弹确认；首装按界面语言
  自动预选站点（非中文 → 国际站，否则大陆站，且仅在不会清掉本机东西时做）**只做一次**，
  落盘标记 `awd_site_preselected`——与切站时界面语言随动（用户没亲手选过语言时才生效）用的
  `utils/appLanguage.js` 的 `awd_app_language_manual`（用户亲手选过界面语言，程序自动切换
  不打这个标记，`{ auto: true }`）是两个独立的本机存储标记，分别管「站点只自动预选一次」与
  「语言是否被用户亲手定过」。**切站语言随动（dev-board#864）两个方向都跟**：国际站 → 英文、
  大陆站 → 中文，判定是 `utils/siteLanguage.js` 的 `siteLanguageToApply`（护栏 `npm run test:unlock`）；
  解锁页上切语言（随动与底部「中文 · English」）是**就地切**——`setAppLanguage` + `i18n/index.js` 的
  `applyI18nLocale` + 页面响应式 `uiLang`，同一帧整页换语言，不再 600ms 后整页 reload（闪屏、切回大陆
  不回中文都是旧实现的毛病）；本页切过语言时离开走 `goLaunch()` 整页重载进启动分流（模块顶层取过的
  静态文案要按新语言重建），没切过照旧 `reLaunch`。本页新增读语言的地方一律读 `this.uiLang` /
  `$i18n.locale`，别读 `isEnglish()`——它不是响应式的，就地切换后不跟（BrandShowcase 的 `is-en` 踩过）。
  试用码/手工粘 `awdk_` Key 那条路**只在 `trialCodeEnabled`
  时才有**，由卡片底部链接进入（官方发布版关闭，见「必须账户登录」一节），不再是常驻的页签。
  品牌文案（十类工作来源、标语等）唯一来源是 `design/copy/brand-copy.json`，与
  `onboarding.unlock.brand.*` 的 i18n 值逐字对拍（`frontend/scripts/check-brand-copy.mjs`，
  已并入 `npm run check:locales`）——改文案先改 json，别直接改组件里的字符串。
- **国际站人机验证（Cloudflare Turnstile）必须走官网托管页，不能在本页 render**（2026-09-23）：
  Turnstile 按域名放行 sitekey，打包版主窗口是 `file://`，直接 `turnstile.render` 必报 110200
  （真实 sitekey 实测），拿不到 token 官网 `send-code` 就回 `captcha_failed`。`utils/captcha.js` 的
  turnstile 分支改嵌 iframe `{siteBaseUrl}/captcha-embed?lang=zh|en&theme=light|dark`，
  纯逻辑在 `utils/captchaEmbedCore.js`（护栏 `npm run test:captcha`）。契约要点：消息都带
  `source:'awd-captcha'`；页面 → 父 `ready/token/error/size/disabled`，父 → 页面 `reset`、`get-token`；
  父页过滤**两道都要**——`event.source === iframe.contentWindow`（父页 origin 是 `null`，只认这个窗口）
  且 `event.origin === 官网 origin`（框被导航走时窗口对象不变，只有 origin 能识破）；
  父发消息的 targetOrigin 钉官网 origin。取 token 先 `reset` 再 `get-token`，8 秒超时回空串，
  等待中的空串 token 不收口（reset 回调）。阿里云（大陆站）在 `file://` 下本来就好，那条分支没动。
  切站重装配前必须 `teardownCaptcha()`，否则旧 iframe 的 message 监听留在 window 上。
- **「未启用」与「装不出来」是两回事，后者绝不盲发码**（dev-board#1056，律所网络拦了 o.alicdn.com 的真机事故）：
  `captcha-config` 拿不到或 `provider` 为空 → 未启用，照常不带 token 发码；`provider` 非空而控件装不出来
  （脚本被拦/超时、`initAliyunCaptcha` 缺失、托管页挂不起）→ `setupCaptcha` 抛 `utils/captchaFailure.js` 的
  `captchaLoadError`（`code='captcha_load_failed'` + `provider` + `reason`），装上后才暴露的失败（阿里云
  `onError`、托管页 `readyTimeoutMs` 内没 ready → controller `state.loadFailed`）走控件的 `loadError()`。
  登录卡 `components/account/AccountLoginDialog.vue`（解锁页薄壳与就地登录弹层共用）记 `captchaFailure`，点「获取验证码」先等在途装配、再自动重试一次装配，仍失败才报
  `onboarding.unlock.captchaLoadFailed{Aliyun,Turnstile}`（点名要放行的地址：o.alicdn.com /
  官网域名 + challenges.cloudflare.com）。脚本加载失败要从 `loading` 缓存里摘掉，否则重试永远拿同一枚 reject。
  `setupCaptcha` 在阿里云脚本到齐之后若发现装配已被取代或挂点已随弹层卸载，回 null——这只在两道 throw 之后判，
  且那时结果已无人消费，不算「装不出来」。
  护栏 `tests/captcha/captcha-failure.test.mjs`。
- **桌面端 Turnstile 3 秒兜底只判「没加载出来」，不判「还在跑」**（dev-board#2492，0.91.0 起的旧问题）：
  `captchaFallback.acquireOrFallback` 的 3 秒预算原先从点「发送」算起，而托管页每次 reset 重跑挑战要 2.7-12 秒
  （2026-12-17 Electron 45 webview 实测），结果几乎每次都被切到图片兼容验证、文案还说「没加载出来」。现在：
  到点时 `widget.isReady()`（托管页已 ready、未 disabled、没报过 error）为真就继续等控制器收口（桌面 webview
  非交互 15 秒、勾选框 60 秒）；没 ready / 报过 error 仍 3 秒切图片验证。`captchaEmbedCore` 把没人在等时控件
  自动产出的 token 留作备用（4 分钟内、没交出过才用），发送时直接交出不 reset；交出后 15 秒再发 `reset` 后台预取，
  推迟是因为 Cloudflare 文档没说 reset 会不会作废已发出、尚未核销的 token。护栏 `tests/captcha/captcha-embed.test.mjs`、
  `tests/account/turnstile-fallback.test.mjs`。
- **桌面壳里托管页挂 `<webview>`，不挂 iframe**（dev-board#863，2026-09-23 真桌面壳实测）：主窗口
  `webPreferences.webSecurity=false`，嵌在这种 WebContents 里的 Turnstile 挑战帧会被 Chromium 以
  `Terminating renderer for bad IPC message, reason 1` 杀掉渲染进程，控件卡死（`[Cloudflare Turnstile]
  Error: 300030`，约 43 秒一轮重试、永远不出 token）——用户看到的是「发送中」转 8 秒后报「请完成人机验证」，
  界面上什么都不出现（interaction-only 本来就隐形）。同一个 file:// 父页只把 webSecurity 改成 true，
  6 秒出 token。**别拿「把主窗口 webSecurity 打开」当修法**（那一位牵连跨域 Cookie 等历史行为）。
  现形态：主进程 `ipcMain.handle('checkba:captcha-embed')` 只回 `{ preload }`，preload 暴露为
  `host.captchaEmbed.getConfig()`；`utils/captcha.js` 有这条能力就建 `<webview>`（preload =
  `desktop/preload/captcha-webview-preload.js`，web security 默认开），否则（Web 版、老壳）退回 iframe。
  托管页在 webview 里是顶层页，`window.parent` 就是它自己，preload 在同一个 window 上截住
  `source===window && origin===location.origin` 的协议消息经 `sendToHost('awd-captcha')` 交宿主，
  宿主 `wv.send('awd-captcha', {reset|get-token})` 由 preload 投回页面（托管页的 `e.source === window.parent`
  在顶层页恰好成立，官网侧一行不用改）；宿主端过滤走 `acceptBridgeMessage`（origin 仍卡官网）。
  频道名两端都是字面量 `awd-captcha`，`test:captcha` 对拍。**排查这条链别挂 CDP**：Cloudflare 会探测
  DevTools（Runtime.enable 序列化带 getter 的对象，控制台刷 `%c%d font-size:0` 就是它），挂着 puppeteer
  取不到 token 是测试自己造成的；用主进程 `executeJavaScript` + `capturePage` 驱动。
  另：托管页判定需要人点勾选框时会发 `size` 且高度 > 0，控制器此时把在等的请求放宽到 60 秒
  （`interactiveTimeoutMs`），否则 8 秒一到回空串、用户点完再按发送又 reset 出新挑战，永远绕不出去。
