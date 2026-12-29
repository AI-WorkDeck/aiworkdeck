# licensing-billing / 退出登录与就地登录（4011）

从 `.claude/agents/licensing-billing.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

### 「退出登录」（`frontend/src/utils/signOut.js`，2026-08-18 起；2026-09-29 收成单动作，见本节末）

桌面端此前**全应用没有登出入口**：个人中心那个按钮写着 `v-if="!isDesktop"`，桌面端不渲染；
能找到的两个近亲各只做一半，且都藏在设置页深处——「系统设置 → 账户与用量 → 断开连接」
只摘账户，「个人中心 → 设置 → 授权 → 解除授权」只清授权票据。现在收成一个动作。
**2026-08-27（dev-board#205）「断开连接」按钮已废**：AdminPane 账户卡那颗改成
「退出登录」（`onSignOut` → `signOut()`），入口共三处：**顶栏头像下拉**、
**账户与用量 → 账户卡**、**账户与安全 →「登录」组**（外加应用菜单 `app.logout`）。
用户可见文案里只有「退出登录」一个词；「解除授权」保留为账户与安全里的高级动作
（只清本机解锁票据），配了说明文案。别再新增自拼 disconnect/deactivate 的入口。

## 核心契约（节选）

**登录后置（2026-09-29，dev-board#1046，设计 `docs/superpowers/specs/2026-09-29-defer-login-welcome-tab-design.md` §5.4）
起「退出登录」只剩一个动作**，上面那张「两层分开判」的表作废：

| 本机状态 | 动作 |
|---|---|
| 连着账户（不论 `mode`） | 确认 → `disconnectAccount()` → `broadcastAccountChanged({connected:false})` → **停在当前页面** |
| 没连账户 | 弹一句「没有可退出的登录」，什么都不做 |

**一律不再调 `deactivateLicense()`**：启动不设门了（launch 不读 `unlocked`），授权票据留着无害；
08-18 那条「`mode=trial` 绝不 deactivate」的红线随之自然消失。**也不再 reLaunch 回启动页**——
回去只会原样回到工作台，还把标签页全销毁。「解除授权」仍是账户与安全里的高级动作，行为不变。
界面各处的刷新由 `awd:account-changed` 驱动（见下节），调用方不要自己在 `signOut()` 之后补 reload。

### 就地登录与 4011 account_required（2026-09-29，dev-board#1046）

启动不再要求登录；**需要账户的功能在用到时就地登录，登录成功回到原动作**，绝不踢回启动页。

**前端两个出口**：
- `frontend/src/utils/requireAccount.js` 的 `requireAccount({reason, force?, auto?}) → Promise<boolean>`：
  已连接直接 true（连接状态缓存 30 秒——`GET /api/account/status` 会顺手打一次官网 `/me`，不能每次发送都查）；
  否则在 `<body>` 下单独 `createApp` 挂登录弹层 `components/account/AccountLoginDialog.vue`（`variant="dialog"`），
  打开期间持有全局浮层（`overlayState.js`，让 BrowserView 让开）；成功 true 并广播，取消 false。
  并发调用共用一个弹层。纯逻辑在 `requireAccountCore.js`（零依赖，护栏 `npm run test:account`）。
  **登录层 z-index 9990，压不过 9999 的业务弹窗遮罩**：`requireAccount.js` 导出 `accountLoginOpen`（ref，挂载置真、收尾置假），
  会在自己打开期间调 `requireAccount` 的 9999 弹窗（`CollabDialog`、`InviteMemberDialog`）据此加 `.yield-to-login`（`visibility:hidden`）
  让路、登录完自己回来；不改全局 z-index（AwdDialog 10000 要盖在登录卡上）。新增这类调用方照抄，护栏
  `tests/member-invite/collab-login-layer.test.mjs`（问题 126/127，dev-board#1713）。
  浏览器端（团队服务器）恒 true——那里账户在服务端按人桥接，不是「本机连官网账户」。
- `services/api.js` 的 **4011 分支**：就地弹层（`auto:true`——用户取消后 60 秒内同类自动触发不再追着弹），
  关掉之后**一律 reject**，`err.accountRequired=true`，登录成功时 `err.loggedIn=true`
  （`isAccountLoginRetry(err)` 为真，message 换成「已登录，请再操作一次」），调用方自行决定要不要重试。
  **刻意不 resolve**：4011 意味着那次请求没执行，resolve 一个「成功」形状出去，不认识它的调用方会弹
  「安装成功」这类假成功。后台轮询这类不该打扰人的请求传 `accountPrompt:false`，直接 reject 不弹层。
  **4011 不清会话、不跳页**；4010 桌面恢复现按上方 #1623 契约，浏览器仍回登录页。

**登录成功 / 退出登录的广播只有一个出口** `broadcastAccountChanged(payload)`（`requireAccount.js`）：
发 `awd:account-changed`（payload `{connected, previousAccountDiffers?, aiProviderFallback?}`）、
`awd:market-changed(-from-sidebar)`（广场付费项按钮形态）、`refreshEntitlements(true)` 完了再发
`awd:entitlements-changed`。现有 `awd:account-changed` 订阅方：`requireAccount.js` 自己的缓存、
`AdminPane`（账户分区/钱包/资料）、`TeamPanel`、`MeetingRecordingPanel`；C 卡的 rail 账户入口与顶栏
要订同一个事件（`LicenseController.status` 的 `graceKind`/`daysRemaining` 形状不变）。

**接入点**（缺一项算没做完）：AI 发送（`ChatInterface.ensureAiAccount`，除显式本地 OLLAMA 外均检查）、
广场付费项三处（`MarketPane`/`MarketSidebarPanel`/`MarketDetailPane` 的「需连接账户」→ 登录后按新账户重拉，
已购就直接装）、团队（`TeamPanel` 空态、`CollabDialog`/`InviteMemberDialog` 的「放进官方案件库」）、
手机端同步（设置页「账户与用量」新增的一节，未登录时如实说+登录按钮）、会议转写平台档
（`MeetingRecordingPanel`：档位下的登录按钮、关掉「不出本机」、点转写前）、设置页「账户与用量」
（主按钮「登录」，粘 Key 折成「高级」）、以及 4011 兜底覆盖的平台网关服务（OCR/企查查/法宝/Tushare/搜索）。

**后端形状**（`service/account/AccountRequired.java`，唯一定义）：HTTP 200，
`{code:4011, kind:"NOT_CONNECTED", reason, message}`，`reason ∈ platform_ai | gateway | market | team |
mobile | meeting | dictation`（缺省不带这个键，前端用通用说明）。
- `GlobalExceptionHandler.handleAccountException`：`AccountException(NOT_CONNECTED)` → 4011，其余 kind 维持
  `{code:1, kind, message, reason?}`。**`AccountController` 与 `PlatformAiKeyController` 的本地 handler 优先、
  维持 code=1**——设置页/个人资料读账户接口本来就是「没连就降级显示」，不该因此弹登录层。
- `handleGateway`：`GatewayException(NOT_CONNECTED)` 在原有 `gatewayKind`/`canUseOwnKey` 之上加
  `code:4011` + `kind` + `reason:"gateway"`；其余网关失败形状一字不改。
- 四处统一抛 `AccountRequired.exception(reason, msg)`：广场付费项（`MarketPurchaseGate.bearerFor` /
  `paymentRequired` 未连账户分支，reason=market；`paymentRequired` 返回类型因此改成 `RuntimeException`，
  `PluginMarketService` 解析 bundle 那层 catch 与两个 market 控制器的 `catch (Exception)` 都要先放行
  `AccountException`，否则会被裹成「清单无法解析」/code=1）、官方案件库（`OfficialCloudService.connectOfficial`，
  reason=team）、会议转写平台档（`MeetingTranscriptionService.startTranscription`，reason=meeting）、
  语音听写（`VoiceDictationService`，没有账户 reason=dictation；账户在但取不到密钥仍是通道错误）。
- **听写端点改成 HTTP 200 + JSON 信封**（原来 400/502 + 纯文本）：插件 `taskpane/lib/api.js` 的
  `postDictate` 同步改为判 `data.code !== 0` 抛错，否则失败会被当成「转出来是空串」。
  请求必须带 `projectId`（dev-board#484，见 `ref/utility-tools/recording.md`「送去转写前的判定」）。
- Agent SSE `error` 事件：账户类失败的载荷从裸文案改成 JSON `{message, code, kind, reason?}`
  （`AgentOrchestrator.accountErrorPayload`，NOT_CONNECTED 的 code=4011、reason 缺省 platform_ai，其余 code=1）；
  **其余 error 路径载荷仍是字符串**。插件 chatSession.js 本来就先 `JSON.parse(data).message`，两种都接得住；
  桌面 `useAgentStream.parseAccountErrorPayload` 见 4011 在气泡里追加一句并就地弹层（不自动重发）。
