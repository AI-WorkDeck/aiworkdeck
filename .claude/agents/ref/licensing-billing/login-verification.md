# licensing-billing / 登录验证：密码、短信、邮箱、认证器与手机号强制

从 `.claude/agents/licensing-billing.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 统一密码登录（dev-board#1299，2026-10-15）

此节取代下文历史条目的「验证码即登录」「桌面无密码入口」。官网是唯一密码权威；桌面
`AccountLoginDialog.vue` 默认手机号（cn）/邮箱（intl）+ 密码，首次使用/存量无密码用户走
验证码→创建并确认密码→密码登录。忘记密码走独立 reset 场景；密码保留首尾空白，8–72 字符。
未设置密码时官网 exchange-key 只返回 `{passwordSetupRequired:true,setupToken,expiresAt,account}`，
Java `PasswordSetupRequired` 将它作为 code=0/data 受限挑战返回，不执行 connect、账户缓存清理、
identitySync、平台Key申请或令牌签发。完成 setup 后再单独 exchange-key/password 登录。

桌面端点：`POST /api/account/password/{setup,reset/send-code,reset}`，受既有机器账户权限闸；
插件/移动匿名桥：`POST /api/auth/account-login/password/{setup,reset/send-code,reset}`，沿用桥接
开关与 IP 限速。它们仅代理官网同名 `/api/auth/password/*`；不在 Java 库保存官网密码。
`AccountLoginExchange` 将 password_login_required/password_setup_required 等业务态保留 reason；
不将它们计为错误密码导致锁定。setup/reset 本身只返回 ok，不能当作登录成功。

桌面与插件切模式/站点清空密码、确认密码、验证码及 setupToken；验证码控件节点保持挂载，
仅首次验证/重置表单显示。两份密码输入都不得 trim。已有 TOTP 与自建服务器 `/api/auth/login`
二次验证链不变。官网重置失效范围不能冒充已撤销所有 Java awdt_；旧设备令牌撤销仍属独立机制。

验证：`AccountServiceTest`、`AccountControllerLoginSyncTest`、`AuthControllerHardeningTest`、
`MobileApiContractTest`；前端 `tests/account/password-{login,desktop}-ui.mjs` 用实际路由及合成API，
截图在显式配置的临时目录。浏览器 UI 不等于正式 Electron、Word/WPS 或生产短信实测。


## 关键文件地图（节选）

**登录二次验证的判定出口（2026-08-07）**
- `backend/src/main/java/com/checkba/service/auth/SecondFactorService.java` — **`required(user)` 是唯一判定出口**，
  返回 `NONE / TOTP / MAIL / SMS`。优先级 **TOTP > 邮箱 > 短信**：TOTP 零成本、无国界、不受运营商报备与
  SIM 交换影响；**邮箱排在短信之前是成本决策**（短信按条计费，邮件几乎免费），短信降为未绑邮箱时的兜底。
  两条密码入口（`/login`、`/device-token`）都只接 `AuthController.secondFactorChallenge()` 这一个私有方法——
  **新增第三条密码入口时必须接它**，漏一条等于没设闸。
- 同文件管认证器绑定：`startSetup`（生成密钥，尚未启用）→ `activate`（验一次码才启用）→
  `disable`（**必须带当前码**，否则被借用的会话能直接摘掉二次验证）→ `resetByAdmin`（认证器丢失的唯一出路）。
- `service/totp/TotpService.java` — RFC 6238 纯算法（HMAC-SHA1，不引依赖），
  护栏是 **RFC 6238 Appendix B 官方测试向量**（`TotpServiceTest`）。测试要造合法码用
  `src/test/.../totp/TotpTestCodes`（放在 totp 包的 test 源码里，刻意不把「凭密钥造码」提升为生产 API）。
- **TOTP 重放拦截**：`User.totpLastUsedStep` 记录已消费的时间片，同一枚码在其 30 秒窗口内只能用一次。
- 端点：`/api/auth/totp/{setup,activate,disable}`（需登录）、`/api/auth/totp/reset/{userId}`（仅 admin）。
- 前端：`userprofile.vue` 设置页「账号安全」的认证器分区（二维码用 `qrcode` 懒加载渲染，
  **otpauth URI 含密钥，只在前端本地转二维码，不走任何图片服务**）；`login.vue` 按 4005 的
  `data.method` 区分 totp/mail/sms 三种步骤（totp 不发码、不显示重发倒计时；**mail 与 sms 的重发要打
  各自的端点**，打错会被判成「未绑定手机号」）。

**登录短信验证（2026-08-06，sms-auth-integration）**
- `backend/src/main/java/com/checkba/service/sms/SmsService.java` — 阿里云 dysmsapi 发送，**刻意不引 SDK**
  （JDK HttpClient 直签 HMAC-SHA1，保补丁通道资格；签名算法有真机对拍向量护栏 `SmsServiceTest`）。
  阿里云原始错误 Message 只进日志不进用户文案。
- `service/auth/VerificationCodeStore.java`（原 `service/sms/SmsCodeStore.java`，2026-08-08 更名）——
  验证码生命周期，**短信与邮件共用一套**：6 位数字、5 分钟 TTL、一次性核销、单码 5 次验错作废、
  60 秒重发冷却、单 target 日上限 10 条；内存只存 SHA-256。发送失败调 `invalidate` 回滚冷却（日配额不回滚）。
  `target` 短信是规范化手机号、邮件是规范化邮箱，两者不会撞键（手机号里没有 `@`）。
- `service/sms/SmsAuthService.java` — 流程编排：scene 隔离（login 码≠bind 码）、号码规范化与校验、
  绑定唯一性（发码与确认两处都查）。`active()` = server 模式 && 任一通道可用；local-mode 恒旁路。
- **通道按号码归属地分流**（`SmsGateway` 接口，2026-08-07）：`SmsService` 收大陆号（阿里云），
  `TwilioSmsGateway` 收境外号（Twilio Messages API，同样不引 SDK）。两条独立开关，只配国内的部署
  遇到境外号会明确回「该号码所在地区暂不支持短信验证」，而不是发出去再失败。
  **存储形态**：大陆号一律 11 位裸号（`+86` 前缀会被剥掉，否则同一个号能因写法不同绕过唯一性绑到两个账号），
  境外号存 E.164。Twilio 侧的各国合规（Sender ID / 10DLC / DLT）在控制台的 Messaging Service 里配，
  代码只认 `messaging-service-sid`——加国家不需要改代码发版。
- `User.phone`（unique 列）+ `UserRepository.findByPhone`。
- AuthController：`/login` 与 `/device-token` 同一道闸——已绑手机号且启用时缺 `smsCode` 回
  **code 4005** + `{smsRequired, phoneMasked}`（与 4001/4003 同族，前端 api.js 据此切验证码步骤）；
  存量未绑定用户不拦。`POST /api/auth/sms/send-code`（scene=login 须带正确用户名密码且与 /login 共用
  失败锁定，**否则就是免锁定的密码试探口**；scene=bind 须已登录）、`POST /api/auth/sms/bind`。
  IP 维度限频在 `AuthAbuseGuard.reserveCodeSend`（20 条/小时，先占一条再发，发出去了 `keep()`、没发成退回，**短信与邮件共用这一把闸**——
  各开一把等于换个通道就能绕过限频）。
- **密码校验共用一把锁**：`/login`、`/device-token`、`/sms/send-code`、`/mail/send-code`（后两条的 scene=login）
  都在 `AuthAbuseGuard.loginLock(ip, 用户名)` 里完成「查锁定 → 比对（前两条含二次验证码）→ 记失败」，共用一个失败计数。
  **锁不包住发送**：两个发码入口走 `AuthController.checkPasswordForCode()`，出锁后才调短信/邮件通道。
  新增密码入口时同样接这把锁。`/sms-login/verify`、`/mail-login/verify` 用同一把锁，计数键是规范化后的
  手机号/邮箱（`phoneKey` / `emailKey`，与核销同一口径）。护栏 `SignInAttemptLimitConcurrencyTest`。
  `/totp/activate` 与 `/totp/disable` 按用户共用一个计数（`TOTP_RATE_KEY`，上限同密码登录），走 `reserveAttempt`。
- **审核账号固定码每日错误次数上限**（`config/ReviewAccountGate`）：设置项 `auth.review-account.max-wrong-codes-per-day`
  （env `AUTH_REVIEW_ACCOUNT_MAX_WRONG_CODES_PER_DAY`）；清零接口 `POST /api/auth/review-account/reset-attempts`（仅管理员）。
  日志原文 `review account: daily wrong-code limit reached (<次数>)`——**线上健康检查按这行字匹配，不要改字面量**。
  护栏 `ReviewAccountGateTest`、`ReviewAccountAttemptResetTest`。
- `/api/auth/me` 多回 `smsAuthEnabled` + `phoneMasked` + `mailAuthEnabled` + `emailMasked`
  （空串=未绑定，Map 不收 null；该 Map 已 12 项，超过 `Map.of` 的 10 对上限，用的是 `Map.ofEntries`）；
  绑定 UI 在 `userprofile.vue` 设置 tab「账号安全」，登录验证码步骤在 `login.vue`。

**登录邮箱验证（2026-08-08，PR#320）**
- `backend/src/main/java/com/checkba/service/mail/MailAuthService.java` — 流程编排，与 `SmsAuthService` 同构。
  三个场景 `mail-bind / mail-login / mail-signin` **互不通用**：绑定码是已登录态下发的，
  若能用于免密登录，等于把低权限操作兑换成完整登录。
- `service/mail/`（`MailGateway` / `SmtpMailGateway` / `DomesticMailGateway` / `GlobalMailGateway` / `MailRouter`）——
  `MailRouter` 按**收件域名**选路，国内主流邮箱走阿里云 DirectMail（`dm.aiworkdeck.com`），
  其余走 Resend（`send.aiworkdeck.com`，兜底通道）。**刻意不用 Spring Boot 的 `spring.mail.*`**——
  那套只装配得出一个 `JavaMailSender`，两条必须并存。`@Order` 钉死顺序，兜底通道排错会把 QQ/163 全吃掉。
- `User.verifiedEmail`（**新增的 unique 列**）+ `UserRepository.findByVerifiedEmail`。
  **不要给资料字段 `User.email` 加唯一约束**：它是历史自由填写的，有重复与空串，
  `ddl-auto: update` 加约束会在脏数据上失败。`verifiedEmail` 只由「收到码并验过」写入。
- 端点：`POST /api/auth/mail/send-code`（scene=login/bind，与短信同构）、`POST /api/auth/mail/bind`、
  `POST /api/auth/mail-login/send-code` + `/verify`（免密登录两步）。
- **免密登录的三条红线**：① 独立开关 `mail.passwordless-login-enabled` 且**默认关**——它是一条新的匿名
  登录入口，邮箱被盗即账号被盗；② 未注册邮箱**不发信但照常返回**，回包对「已注册/未注册」完全一致，
  否则这个端点就是账号枚举器；③ 验码失败**必须计入登录锁定**（锁定键=规范化后的邮箱）——单枚码的
  尝试上限只管那一枚，换一枚重来不受限，不接锁定就是个 6 位码爆破口。
- 配置 `mail.*`（application.yml）：两条通道各自 `enabled/host/port/username/password/from`，
  默认全关。Resend 的 SMTP 用户名是**字面量 `resend`**、密码填 API key；`from` 必须含 `@`
  （回落到 username 会拼出非法发件人，只在发信那一刻才炸，所以 `enabled()` 里就判掉）。
  阿里云那条的密码是控制台「发信地址 → 设置SMTP密码」设的，**不是 AccessKey**。
- 配置 `sms.*`（application.yml）：`SMS_AUTH_ENABLED` 默认 false；AK/SK 走 `SMS_ACCESS_KEY_ID/SECRET`
  环境变量（RAM 子用户仅授 AliyunDysmsFullAccess），签名/模板默认 `京微资易科技`/`SMS_483655011`
  （旧签名 `京微资易` 已在阿里云控制台删除，2026-08-06 重建为新签名）。
  **签名的运营商报备状态是外部前置条件**：2026-08-07 实测联通已通（真机送达），移动/电信报备中，
  未通的运营商发送会 PORT_NOT_REGISTERED；报备状态用 `GetSmsSign` API 可查。
- **备用阿里云账号** `sms.backup.*`（`SMS_BACKUP_ACCESS_KEY_ID/SECRET/SIGN_NAME/TEMPLATE_CODE`，默认空，四项齐才启用，
  不启用时与单账号行为一致；只填了一部分，启动时打一行缺哪几个变量）。首选没受理 → 当场改由备用发，两次合计最多 10 秒；
  号码不合法（`isv.MOBILE_NUMBER_ILLEGAL`）和发送太频繁（`isv.BUSINESS_LIMIT_CONTROL`）除外，照原提示返回。
  受理了 → 后台每 3 秒查一次送达回执（`QuerySendDetails`，首选那把密钥要有这个权限），明确失败、或 15 秒时查得到但还没送达，
  就用**同一个码**补发一次。查询本身出错（没权限、报错、超时、没有流水号）**不补发**，只告警：否则漏配权限时人人收两条。
  备用账号每发一条都先经 `VerificationCodeStore.claimResend`：码已核销、已换新、已过期，或该号码当日 10 条已满就不发；发了占一个名额。
  后台最多 4 个线程、100 条在查，排满的不查也不补发。
  日志字样 `短信两个账号都没有受理`、`短信补发失败`、`短信回执查不到，没有补发`、`短信回执排队已满` 供线上监控匹配，
  **不要改字面量**；日志不写号码和验证码。

**手机号强制登录与补绑期（2026-08-18）**
- 设计 `docs/superpowers/specs/2026-08-17-phone-login-design.md` §5。官网侧同一口径的参照实现是
  官网仓 `aiworkdeck-website` 的 `lib/phone-policy.ts`（`gateForUser()`）+ `app/api/auth/login/route.ts`。
- `config/PhoneLoginGuard.java` 一个类兼两职：**启动期**断言（开了强制但短信网关是暗的 → 拒绝启动，
  不静默降级成谁都进不来）＋**运行期**三态闸 `gateFor(user)` → `OK` / `MUST_BIND` / `BLOCKED`。
  `required = phone-login-required && !local-mode`——local-mode 免登没有登录环节，闸恒不生效。
- 接线在 `AuthController` 的**三条**会签发凭据的路径：`/login`、`/device-token`、`/mail-login/verify`。
  只护住 `/login` 是假闸——换个端点就绕过去了，而 `/device-token` 发的还是**长期**凭据。
  `/awdk-login`（awdk_ 桥）刻意不管，它不走密码也不走手机号；`/sms-login/verify` 天然已绑号。
- **拒登必须落在 `issue()` 之前**：先签发再拒等于已经把一个能用的凭据交出去了。用例
  `AuthControllerPhoneGateTest` 用 `verify(sessions, never()).issue(...)` 钉住这条。
- **拒登码是 4006，绝不能用 4010**：4010 是前端 `api.js:288` 认定的「会话失效」专用码，
  回它会让客户端清掉本地会话并弹回登录页，文案也一起被冲掉，被锁的人就不知道该去发邮件。
- 放行时回包带 `data.mustBindPhone`（`/login`、`/device-token`、`/mail-login/verify` 三处），
  客户端据此弹**不可跳过**的强制补绑，走现成的 `POST /api/auth/sms/bind`。
- 期限默认 `2026-09-30`，**与官网 `DEFAULT_BINDING_DEADLINE` 同值，改一边必须改另一边**，
  否则会出现「官网说还能用到 X 日、后端 X-30 日就把人拒了」。当天仍算期限内；格式配错回落默认值。
- **已知未闭合的边**：`/register` 没接这条闸。`security.registration-mode` 代码默认 `open`
  （cloud profile 显式 `closed`），所以只有「开了强制手机号 + 又开着注册」的部署才踩得到：
  期限后新注册仍会拿到一个能用的会话，直到下次登录才被拒。要不要一并关掉是待定的策略问题。
