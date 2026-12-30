# office-addin / 登录、注册与人机验证

从 `.claude/agents/office-addin.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 插件后端隐私与正文可靠性（dev-board#1316–1324，2026-10-16）（节选）

**`POST /api/auth/logout` 吊销请求头里的 awdt_**（只吊这一枚，同账号其他设备不受影响；本机模式下
粘贴的桌面签发令牌同样会被吊销，重连要重新生成）。护栏 `AuthControllerLogoutTest`。

## 默认密码登录与首次设密（dev-board#1299，2026-10-15）

此节取代下文历史「验证码是主路径」：`SettingsView` 默认 password，手机号/邮箱共用文本
账号输入，日常无验证码。首次使用/注册在窗格内验证手机号（cn）或邮箱（intl），得到一次性
setupToken 后输入密码与确认密码；成功设密后单独密码登录才保存 awdt_。忘记密码走独立
`/api/auth/account-login/password/reset/send-code` 与 `/reset`，完成后返回密码表单。
验证码场景仍按 `loginTabs.js` 的站点能力选择；初始配置到达不能把 password 或 setup 踢回
验证码模式。密码不 trim，8–72 字符；模式/后端地址切换清空敏感表单与受限票据。

`postAccountLogin` 只在真正登录返回 token 字符串；受限阶段返回 challenge 对象，调用方
必须判断 passwordSetupRequired，不能写入localStorage。`postAccountPasswordOperation`
只允许 setup/reset/send-code/reset 三个固定路径。人机验证挂点仍在分支外保持 DOM，日常
password/setup不展示控件。AppSource注册、条款、隐私入口及高级Key路径仍保留。

官方旧 `/sms-login`、`/mail-login`、`/wx-phone-login` 通过
`security.official-password-login-required=true` 禁止普通账号绕过密码；仅既有精确审核账号
例外保留，自建服务器默认 false。官方桥成功额外返回 sessionId（token同值）和真实user
快照供移动端；旧 token/userId/username/displayName/tokenId 字段兼容保留。
验证：Office/WPS共用Vite双入口构建；`npm test`；`frontend/tests/account/password-login-ui.mjs`
真实任务窗格网页合成API旅程。未在Word/WPS宿主内验收，不能声称已升级已安装插件。


## 核心契约（节选）

- **连接的三条路，换回来的东西完全相同（都是 awdt_ 设备令牌，凭据本身用完即弃不落盘）**：
  1. **账户登录（主路径，v0.18 起；邮箱验证码 dev-board#695 补齐）**：`POST /api/auth/account-login`，body 三选一 `{phone, code}` / `{email, code}` / `{account, password}`（判定顺序就是这个，见 `AuthController.accountLogin`）；配套 `POST /api/auth/account-login/send-code`（body `{phone, captchaToken}` **或** `{email, captchaToken}`，两个都空即参数错误）与
     `GET /api/auth/account-login/captcha-config`（人机验证的公开配置，`{provider:null}` = 未启用）。三条都是**匿名**端点。后端拿凭据调官网 `/api/auth/exchange-key` 换出 awdk_ Key，再走既有桥接，用户从头到尾看不见 Key。换 Key 时带 `bridge:true`：官网每账户最多 10 把 Key，满额时先挤这类 Key，没有可挤的才轮到最旧的桌面端（dev-board#430）。**登录后绝不能吊销这枚 Key**——国内站的 `awdai_` AI 令牌绑定在它上面，吊销后手机和插件里的 AI 立即 401。
     **发码按渠道转发到官网两条路由**：手机号 → `/api/auth/sms-login/send-code`（`AwdkLoginService.sendLoginCode`），邮箱 → `/api/auth/mail-login/send-code`（`sendLoginCodeByEmail`）；两条的 body 形状逐条对应（只差字段名 phone/email），人机验证同样排在发信之前。
     **`{email, code}` 不是可选项**：国际站的邮箱验证码注册建出来的账号 `passwordHash` 是空串（压根没有口令），口令注册已随邮箱验证码上线一起关掉——少了这条，新国际站用户在官网注册完就再也登不进插件。站点不支持某条渠道时官网给 `sms_not_supported_on_site` / `mail_not_supported_on_site`，两个码在 `AccountLoginExchange.errorMessage` 里各有一条「改用另一种」的双语文案（回落成通用的「登录失败，请稍后重试」等于不告诉用户该怎么办）。
  2. **awdk_ 一键连接**：`POST /api/auth/awdk-login`（body `{key}`，匿名）。
  3. **手工粘 awdt_ 设备令牌**：私有部署与团队服务器。
  后两条在设置页降权进「高级设置」折叠区——私有部署与团队服务器还要用（同官网 PR#67 的理由）。
  三条共用同一个开关 `security.awdk-login-enabled`（默认关，官方云后端开）：账户登录与粘 Key 是同一条桥的两个入口，拆两个开关只会造出「登录能用但桥是关的」这种自相矛盾的配置。信封统一 `{code:0, data:{token, userId, username}}`；开关未开/旧后端 404 → 提示改用高级设置里的 Key 或设备令牌。
- **登录页按站点给 tab（`accountIdentity`，dev-board#766）**：官网两个站各只认一种账号本体（大陆站手机号、国际站邮箱，见官网 `lib/phone-policy.ts` / `lib/mail-policy.ts`「两个都为真的站不存在，两个都为假也不存在」）。`GET /api/auth/account-login/captcha-config` 的载荷里多了一个 **`accountIdentity`（`phone` | `email`）**，由 `AwdkLoginService.accountIdentity()` 按`ai.account.base-url` 指向的站点派生，**复用 `OfficialCloudEndpoint.isInternationalSite`那份按主机的判定**（`contains("workdeck.ai")` 会把 `workdeck.ai.evil.com` 算成国际站）。客户端侧的判定与 tab 计算全在 `taskpane/lib/loginTabs.js`（纯函数，组件只负责渲染）。三条口径：
  - **认不出一律当未知**（空串），未知时两个验证码 tab 都给——插件连的是用户自填的服务器地址，很可能是没有这个字段的旧云后端；猜错会把另一种账号的用户直接挡在门外（同 `visionCapability` 的「三态，undefined 不等于 false」）。官网不可达时 `provider` 为空但 `accountIdentity` 照给：站点只取决于本机配置，与这次出站成败无关。
  - **口令那条路不随站点隐藏**：站点只决定验证码走手机号还是邮箱，口令是两站存量账号共用的第三条路。
  - **当前 tab 一旦在新站点下不可用就立刻纠正**（`applyIdentity`），不看用户手动点过没有——那个 tab 马上就要从界面上消失（配置是异步到的，在那一两秒里用户完全可能已经点过一下）。
- **为什么不能复用桌面端的 `/api/account/login`**：那条开头就 `requireUser(sessionId)`。桌面端 local-mode 会把它自动解析成本机用户所以没事，云后端 `local-mode=false` 下「登录前得先有会话」是死循环，那个端点在云上自锁死。云侧的等价物是上面那两个 `/api/auth/account-login*`。

## 已知地雷（节选）

- **账户登录端点的限速维度是「整条桥 + IP」，不是按手机号分桶**（`AuthController.ACCOUNT_LOGIN_RATE_KEY`）。云后端只是转发器，官网看到的来源 IP 恒为这台机器；按手机号分桶等于允许一个 IP 换着号码无限试，失败全部原样打到官网的按 IP 计数（15 分钟 30 次即锁），最后被锁在门外的是本服务器的全体用户。这一档必须比官网那一档紧。
- **人机验证 token 必须一路透传到官网**（dev-board#88）。官网 `/api/auth/sms-login/send-code` 把 `verifyCaptcha` 排在发短信之前，不带 token 恒 403「请先完成安全验证后再试」。这条链有三段，缺任何一段那道闸对插件端就等于把登录堵死：任务窗格渲染控件取 param（`lib/captcha.js`，与桌面端 `frontend/src/utils/captcha.js`、官网 `components/captcha/Captcha.tsx` 同源三份，改一份要看另两份）→ `api.js` 放进请求体 → `AwdkLoginService.sendLoginCode` 原样转发。控件参数只能走**匿名**的 `/api/auth/account-login/captcha-config`；`/api/account/captcha-config` 带 `requireUser`，云后端上是「取参数要会话、要会话先登录、登录先过控件」的死循环，与下一条同一个病根。取不到配置时静默降级成「未启用」，让报错发生在发码那步（有可读文案），而不是把登录整个卡死。
- **发验证码把「尝试」记在出站之前**（与 `/sms/send-code?scene=login` 相反）。那条身后有用户名口令挡着，这条是匿名转发；只记成功的话，拿一串无效手机号刷本服务器就能免费换来等量的对官网出站请求，IP 额度永远耗不尽。
- **Turnstile 必须显式 `theme: 'light'` + `size: 'compact'`**（dev-board#766）。`theme` 缺省是 `auto`，深色系统下控件是一块黑方框贴在浅色表单上（配色红线是外壳恒浅色，真机截图实证）。尺寸：本机实测（容器宽 286/246/200 三档）`normal` 与 `flexible` 的内容宽恒为 300px，窗格里必定横向溢出；只有 `compact` 跟着容器走不溢出，代价是占位高 146px（另两个是 71px）。**容器刻意不画边框/底色**：`appearance:'interaction-only'` 下显不显示由 Cloudflare 决定，框一画上去，它不显示时就是表单里凭空多出的一个空框。

## 受限网络兼容验证（2026-10-17，dev-board#1330）

`SettingsView.vue` 注册及找回密码均有「使用兼容验证」。经匿名
`POST /api/auth/account-login/captcha-challenge` 申请官网生成的 PNG 挑战，
body 为 `{phone|email,purpose:'login'|'reset'}`，返回 `{id,image,expiresAt}`；
答案只放 `captchaToken=local:<id>:<answer>`，由官网按账号/用途/来源 IP 校验并一次核销。
验证码仍走原短信/邮件发送路径和限流，前端加载失败不能视为免验证。
切账号、用途、服务器或卸载清理挑战，迟到响应不恢复旧挑战；第三方脚本15秒超时并允许重载。
只访问自有站点的备用验证入口与第三方组件独立，不等待第三方 SDK 加载成功。
验证：`taskpane/lib/api.test.js` 与主仓 `frontend/tests/account/compatible-addin-ui.mjs`
（实际任务窗格、主动阻断第三方域名、合成账号接口，无真实短信）。
