# licensing-billing / server 模式加固、awdk 桥接登录与设备令牌

从 `.claude/agents/licensing-billing.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 关键文件地图（节选）

**server 模式加固（插件云后端，2026-08-06）**
- `backend/src/main/java/com/checkba/service/AuthAbuseGuard.java` — 注册闸（`security.registration-mode: open|closed`，默认 open）+ 登录失败锁定（IP+用户名 5 次失败锁 10 分钟）+ 注册按 IP 限频（10/小时）+ **成员查询限频**（dev-board#444：按发起的项目管理员，10 分钟 30 次；`GET /api/projects/{id}/members/lookup` 与 `POST .../members` **共用这一个计数**——两者是同一个「这个手机号注册过没有」的探测面，分开计等于把额度翻倍，交替调两个端点即可绕开）。进程内内存计数，**多实例部署必须前置 nginx limit_req**；local-mode 全部旁路。**IP 一律取 `util/ClientIp.of(request)`**，不要直接 `getRemoteAddr()`：后端只听回环、同机 nginx 反代时对端恒为 127.0.0.1，`ClientIp` 只在对端为回环时采信 nginx 用 `$remote_addr` 覆盖写入的 `X-Real-IP`（deploy 下每个反代 `/api/` 的 location 都写了），永不看 X-Forwarded-For；case/cloud 另开着 RemoteIpValve，那里对端已是真实地址、原样采用。客户访问码另有全站宽上限（10 分钟 200 次失败，`reserveClientCodeGlobal`）。新增维度记得同步 `purgeIfOversized`（否则伪造维度能把内存撑爆）。
- `backend/src/main/java/com/checkba/service/account/AwdkLoginService.java` — 官网账户 → server 会话桥。核心一段：awdk_ Key 调官网 `/api/account/me` 实时校验 → `account_binding` 映射（键是官网稳定 `accountId`，官网侧已实施并进了权威契约与 contract-check）→ 首登 `UserService.registerExternal` 建无密码用户（`awd_` 前缀）→ `DeviceTokenService.issue` 签发 awdt_ → **顺手为该用户取一把 per-user 平台 AI key**（`PlatformAiKeyService.tryProvision`，失败绝不拖垮桥接）。
  Key 有两种来源，桥接之后完全相同：**账户登录**（`loginWithPhone`/`loginWithPassword`，先调官网 `/api/auth/exchange-key` 换出 Key，用户看不见它；配套 `sendLoginCode`）与**手工粘贴**（`login(key)`，私有部署与团队服务器）。两者共用开关 `security.awdk-login-enabled`（默认 false）——同一条桥的两个入口，**刻意不拆成两个开关**，否则会出现「登录能用但桥是关的」这种自相矛盾的配置。
  端点全在 `AuthController`，全部匿名：`POST /api/auth/awdk-login`、`POST /api/auth/account-login`、`POST /api/auth/account-login/send-code`。
  **`/awdk-login` 的回包是跨端契约**（Office 插件云后端与桌面端的官方案件库直连都吃它）：`{token, userId, username, displayName, tokenId}`，`displayName`/`tokenId` 是 dev-board#439 加的（`BridgeSession` 同步加了两个分量）——桌面端存下 `tokenId` 才撤得掉远端那枚长期设备令牌，否则「退出这个案件库」只做成本地断开、凭据留在服务器上继续有效。**`tokenId` 缺失时整个键不下发**，回落成 0 会让调用方存下一个不存在的令牌行 id。
  没成时另带可选的 `kind`：`invalid`（这份 Key 无效，再试没用）、`locked`（来源暂时锁定，带 `retryAfterSeconds`）；网络不通、官网报错、本服务器忙都不带；官网回 403 也不带（可能来自它前面的防护层），但照样计一次失败。
  `code`、`message` 与 HTTP 200 不变，旧客户端只看 `message`。不存在、停用、过期的回话必须逐字相同，第一次和重复来试也相同，不许再细分。
  **转发官网时带用户地址**：`sms-login/send-code`、`mail-login/send-code`、`password/reset/send-code`、`captcha-challenge`、`exchange-key`、`password/reset` 六条（`password/setup` 不带）由 `RelayClientSigner` 加 `X-AWD-Relay-Client-IP` / `X-AWD-Relay-Sig`（每次现签，官网一个签名只认一次），官网据此按用户计发码次数和输错密码次数。密钥 `AWD_RELAY_SIG_SECRET`，没配或 local-mode 不带，取到内网或本机地址也不带；官网侧变量名是 `AWD_RELAY_SECRET`，值相同且按原样使用。地址只能传 `ClientIp.of` 的结果；签名里的路径、账号必须与实际发出的逐字相同，改 trim 或字段名时两处一起看。新增官网按来源计次的转发要走 `postRelayed`。
  与官网的出站在 `AccountLoginExchange`（桌面 `AccountService` 与云端 `AwdkLoginService` 共用一份 error code 表——`invalid_code`/`invalid_credentials`/`sms_not_supported_on_site`/`phone_binding_required` 等是与官网仓约定的字面量，写两份必漂）。
  签名协议唯一来源是官网 `doc/relay-client-ip.md`；每次请求（含同一毫秒内重发）用新的毫秒时间戳，少于 32 字符的密钥按没配处理。cloud/case 的 RemoteIpValve 仅信回环 nginx 覆盖写入的 `X-Real-IP`，不读 `X-Forwarded-For`。两站都须先发布隐私说明再启用；密钥、签名和用户地址不进日志。护栏：`RelayClientSignerTest`、`ClientIpBehindProxyTest`。
  换 Key 请求随凭据带可选 `deviceName`（2026-08-19，官网 PR#77/桌面 PR#429）：桌面端上报「主机名 (Mac/Windows)」（`AccountService.deviceName()`，截 64 字符），云端桥固定「Office 插件 / Office Add-in（按 baseUrl 分站）」；官网存进 `api_keys.label`，账户页「已连接的设备」按它显示。字段可选，不带时行为不变。
  **云侧不能复用 `/api/account/login`**：那条开头就 `requireUser(sessionId)`，local-mode 会自动解析成本机用户所以桌面端没事，`local-mode=false` 下「登录前得先有会话」是死循环。
- `backend/src/main/java/com/checkba/service/account/MachineAccountGuard.java` — server 模式下 `AccountController` 全部端点与 `GET /api/entitlements` 仅 admin 可用（账户连接/权益缓存是机器级状态，普通租户 disconnect 一下全服平台 AI 通道就断）；local-mode 恒放行一字不动。
- `model/entity/AccountBinding.java` + `repository/AccountBindingRepository.java` — 官网账户 → server 用户映射表；awdk_ 明文**不落库**（每次桥接重验官网）。
- `service/account/SignInChangeService.java`（dev-board#2322，只在 `security.awdk-login-enabled=true` 的服务器上）— 每 15 秒经
  `MobileBillingClient.signInChanges(after)` 读官网登录变更清单（`sign-in-changes`），官网改密码 = 作废该账户此前的全部
  `awdt_` / `session_`、平台 AI 密钥行与日历推送设备；官网移除一台设备 = 只作废那一枚 `awdt_`。进度存 SystemSetting
  `account.sign-in-changes.cursor`，与处理结果同一事务，官网连不上就下轮接着来，重复处理无副作用。
  `device_token.account_key_hash` 记换出令牌的 awdk_ 的 SHA-256：带指纹的令牌只看官网清单（全账户变更列出到那一刻已失效的全部 Key），
  不比两台机器的时钟；该列上线前的旧令牌、`session_` 与 AI 密钥行按时间配对。本机老用户后来才关联官网账户时（`AwdkLoginService` 认领手机号 /
  邮箱用户、`MobileBillingService.saveBinding`），按 SystemSetting `account.sign-in-changes.linked-id`（已补过的关联行 id）为新关联的账户从头补一遍清单，每条关联只补一次。
  处理时经 `AwdkLoginService.exclusively` 与登录互斥，新增签发 `awdt_` 的桥接路径必须带上 Key 指纹并走同一把锁。
  另有每小时一轮的 `pollClosedAccounts()`（dev-board#2970，开关 `account.closed-list-enabled`，**默认关**）：读官网「已注销账户清单」（`closed-accounts`，只有账户号、时间、状态），补上停机太久而错过的注销通知，
  逐个走同一个 `closeAccount`、同一把锁。进度在 `account.closed-accounts.up-to`，一页全部处理完才推进，每次往前多读一天；第一次从头读，会把历史上注销过的账户全过一遍，
  所以开之前先用 `GET /api/admin/closed-accounts/website-list`（`countClosedAccounts()`，只数不动，与开关无关）数清影响。`closeAccount` 的判断改了，这里的数法要一起改。
  发给官网的时间固定带三位毫秒（`Instant.toString()` 整秒时会省掉，官网回 400）；下一页没有往后走就报错停下。开关留空按关闭处理。
  清单里没有 Key，所以只靠 Key 指纹才能认出的旧令牌它作废不了。不要改成按副本存放时长、手机号或邮箱判断谁该删。
  官网注销账户（dev-board#2372）发一条 `deleted=true` 的变更：该账户在本机的全部 `awdt_`、会话、AI 密钥行与推送设备不分先后一律作废，
  然后经 `AccountDeletionService.deleteClosedOnWebsite` 按 App 内注销同一套删本机数据（dev-board#2701）：账号行、账户绑定、
  手机端设备心跳（`mobile_device_state`）与目录镜像（`mobile_project_dir`）、平台 AI 密钥、云端连接及项目绑定、活动记录等；
  内容安全检查记录（`mobile_assistant_content` 行）与跨境同意留痕照旧留满期限。绑定随账号删掉，清单回退重读到同一条通知时什么都不再动。
  **地雷**：`MobileBillingService` 的绑定自愈（余额等请求遇官网 NOT_FOUND 就删绑定）可能抢在注销通知之前，所以自愈删绑定前先在
  `dropped_account_binding` 留一行（官网账户 id → userId）；通知找不到绑定时凭它找人照删，那人已关联新账户的只丢掉留底。
  这张表**只给注销通知用，不许拿来解析身份**，也不许改成按手机号 / 邮箱找人；账号删除时随之删除（复审 P1，护栏 `AccountClosureTest`）。
  App 内注销（`deleteAccount`）在官网传导成功后、删本地前，逐条去对方服务器作废云端连接的设备令牌
  （`CloudSyncService.revokeRemoteTokenReporting`，返回 `RevokeOutcome`）；没作废成的不中止注销，写一行 `cloud_token_revoke_failure`
  （只有 `CloudSyncService.serverIdentifier` 给的 scheme://host[:port]、对方令牌行 id、失败类别、时间）、记 WARN，并在回包 `message`
  与 `data.remoteTokensNotRevoked` 里告诉用户是哪台（文案 `i18n/account-closure.json`，20 种语言）。这条路的日志与记录不许带完整地址、
  对方回包说明或异常文字（复审 P2，护栏 `CloudSyncRevokeRedactionTest`、`AccountClosureRevokeTest`）。
  官网通知这条路没有用户可提示，目前不去对方服务器撤令牌。
  `GET /api/admin/closed-accounts`（`ClosedAccountReport`，管理员只读，用法见 `deploy/cloud/README.md`）列出官网已注销、本机还留着的账号与各表行数，不提供删除。
  每次读清单带 `reader`（`account.sign-in-changes.reader`，cloud 默认 `cloud`，case profile 为 `case`），官网据此确认注销行已处理后删除。
  依赖 `MOBILE_BILLING_BASE_URL/SECRET`；**先发官网再发 server**。
- `service/UserSessionService.java` + `model/entity/UserSession.java` — 浏览器登录会话 DB 落库（2026-08-07，
  替代 AuthController 进程内 SESSION_STORE）：哈希落库、滑动过期、lastUsedAt 写回节流（1 分钟）、
  每日定时清理；重启不掉线。awdt_ 设备令牌与 local-mode 免登不走这条路，行为一字未变。
  滑动过期天数自 2026-08-19 起可配（`security.session-idle-days`）：**代码默认 365 天**（「常驻」语义——
  短信/邮箱验证码登录每条有真实成本，7 天一断线逼用户反复走验证码），
  **官方云后端在 `application-cloud.yml` 显式配 7**，已上线的「7 天滑动过期」契约逐字不变；
  改默认值或动 cloud 配置前先看 `UserSessionServiceTest.cloudProfilePinsSevenDays`。

**设备令牌的本机签发（2026-08-07，Office 插件接入）**
- `AuthController.issueLocalDeviceToken` — `POST /api/auth/device-token/issue-local`（body `{name}` 可空）：
  **仅 local-mode**，身份走会话解析（免登下恒为本机用户），签发 `deviceTokenService.issue`，明文只返回一次。
  为什么另开端点：`/api/auth/device-token` 是密码入口（与 /login 同锁定同二次验证闸），本机免登用户没有密码。
  安全边界不新开口子：LocalModeLoopbackGuard + LocalModeAccessFilter 保证只有本机进程可达；
  非 local-mode 回业务错误（团队服务器仍只有账号密码一条路）。护栏 `AuthControllerLocalDeviceTokenTest`。
- 前端 UI：`userprofile.vue`「插件访问令牌」分组（仅桌面显示）：生成（备注名+明文一次性展示+复制）/列表/撤销；
  api.js `issueLocalDeviceToken/listDeviceTokens/revokeDeviceToken`。

## 已知地雷（节选）

12. **awdk 桥的映射键只认官网稳定 `accountId`**，缺失时 MALFORMED 拒绝，**绝不回落 username**
    （可改名，改名后会凭空生出第二个 server 用户），也**绝不把官网用户名绑到本服务器已有的
    同名账号**（等于账户接管）——首登一律新建 `awd_` 前缀用户。桥接建的是无密码账户：
    口令列存 `UserService.EXTERNAL_ACCOUNT_MARK` 哨兵 + 随机料，`login()` 见前缀直接拒绝；
    动密码兼容逻辑时别把这个分支删了（删了哨兵检查后还有随机料兜底，但两道都在才算安全）。
13. **锁定拒绝不计入失败计数**。AuthController 里锁定检查（`checkLoginAttempt`）与凭据校验
    分属两个 try：锁定期内的轮询若也 `recordLoginFailure` 会把锁无限续期。同理 awdk-login
    只有官网明确 401/403（UNAUTHORIZED）才计失败，网络不可达不消耗尝试次数。
    **转发官网的入口（awdk-login、account-login、密码 setup/reset、wx-phone-login）、客户访问码与认证器绑定/解绑
    走 `AuthAbuseGuard.reserveAttempt`**：先占名额再核对，结果用 `ReservedAttempt` 了结——凭据不对 `keep()`，正确 `succeed()`，
    其余（网络故障、业务拒绝）`close()` 只退自己占的。等官网回包不在任何锁里；名额暂时被正在核对的请求占满时后来者
    等结果（`FailedAttemptLimiter`，最多 12 秒），不当作超限。成功只清同一账号自己的失败数，不清同一地址其他人的；
    认不出账号的入口传 null。新增转发入口照此接。表格分享密码用同一个 `FailedAttemptLimiter`。
    护栏 `AttemptCountTest`、`FailedAttemptLimiterTest`。
    **awdk-login 走 `reserveKeyLogin`**：同一来源的同一份 Key，官网明确答过无效（只认 401）以后，再来直接回「无效」，不问官网、不再计数
    （`RefusedKeys`），所以一台拿着失效 Key 反复试的电脑锁不住同一办公室的人；不同的 Key 照旧每份计一次，到数就锁。
    期限内答过无效的每一份都一直占着一个失败数（`FailedAttemptLimiter.reserve` 的 `alsoFailed`），占名额和判断锁定都算：到期后重新核对、仍然无效的那一份不再加一次（否则几台旧电脑轮流到期就会锁住大家），但失败窗口清零不能把它漏掉。
    只在内存里存「来源 + Key」的 HMAC 摘要，密钥随进程启动随机生成，到期重新核对、重复来试不延长，按来源和总数各有上限；满了或算不出就照原来的办法每次计数。到期的每分钟清一次（`AuthAbuseGuard.forgetExpiredKeys`）。
    记录和锁用同一个不会回拨的计时（`AuthAbuseGuard.neverBack`）：用系统钟点的话，时钟往回拨会让锁先于记录到期，名额一直是满的，正确的 Key 只会等到「忙」。
    超时、限速、官网报错、403 都不记。这条只用在 awdk-login，不许搬到密码和验证码登录上（那里的「同一份」就是在猜）。
    计数与记录都是每个进程各记各的，重启清空；前面放多个后端进程时，同一份 Key 在每个进程各核一次、各计一次。
    剩下的情况：一个办公室有多台电脑各拿不同的失效 Key，仍会锁住大家，要靠桌面端收到 `invalid` 就停。
    锁的是来源地址，不是哪个账号：这一处的锁定文案用 `keyLoginLockedOut`，不说「该账号」，也不带「登录」二字（账户类报错带了会被当成登录失效）；密码和验证码登录的锁定文案不变。
    每次没成都有一行 `awdk-login refused reason=<invalid|repeat|locked|busy|unavailable|closed> source=<来源>`，重复来试的也有，告警按它数；不写 Key 和摘要。
    护栏 `KeyLoginRefusalTest`、`RefusedKeysTest`。
    `account-login` 同款，并且**多排除一类**：`CONFLICT`（`phone_binding_required`，过了补绑硬期限）
    的用户凭据本来就是对的，锁他没有意义。
    这两条匿名端点的限速维度是**整条桥 + IP**（`ACCOUNT_LOGIN_RATE_KEY`），刻意不按手机号/邮箱分桶：
    云后端只是转发器，官网看到的来源 IP 恒为这台机器，按身份分桶等于允许一个 IP 换着号码无限试，
    失败会原样打到官网的按 IP 计数（15 分钟 30 次即锁）上，最后被锁在门外的是本服务器的全体用户。
    `account-login/send-code` 还把「尝试」记在出站之前（与 `/sms/send-code?scene=login` 相反——
    那条身后有用户名口令挡着），否则一串无效手机号就能免费换来等量对官网出站，IP 额度永远耗不尽。
