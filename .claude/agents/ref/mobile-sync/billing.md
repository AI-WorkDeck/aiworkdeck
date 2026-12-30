# mobile-sync / 余额、充值与订阅

从 `.claude/agents/mobile-sync.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 统一账户余额与充值（dev-board#425，spec：aiworkdeck_mobile docs/specs/2026-09-04-mobile-recharge-design.md §3.2）

**本期只有服务端通路，没有任何客户端支付界面**（iOS 内购 #426 / 小程序虚拟支付 #427 /
安卓微信支付 #428 是后面几期）。余额权威只在官网仓（credit_lots + wallet_ledger），
云后端一个字都不存。

- `service/mobile/MobileBillingClient` + `HttpMobileBillingClient` — POST 官网
  `/api/internal/account`，头 `X-Internal-Secret`，五个 action：`resolve`（按已验证
  手机号或邮箱换 accountId，二选一恰好一个，**带 `create` 位**）/ `balance` /
  `create-recharge`（可带 `channel="wxvp"` + `productId` + `wxCode`，dev-board#427）/
  `query` / `delete-account`（注销传导，dev-board#434）。
  形状照抄 `HttpTransferBillingClient`：配置 `mobile.billing.base-url/secret`
  （env `MOBILE_BILLING_BASE_URL`/`MOBILE_BILLING_SECRET`，**与 TRANSFER_BILLING_SECRET
  是两把不同的密钥**），任一未配 → DISABLED 短路，不发请求。
- **充值总开关 `mobile.billing.recharge-enabled`（env `MOBILE_BILLING_RECHARGE_ENABLED`），
  默认 false，落在 `MobileBillingService`**（复审 N1）。关时 `createRecharge` / `queryRecharge`
  在做任何别的事情之前抛 `DISABLED`——不校参数、不解析身份、**不会走到 `create=true`**、
  不发上游请求。`GET /balance` 是只读的（`create=false`，永不建号），**不受这个开关影响**。
  Java 侧的注销传导已随 dev-board#434 落地，**打开这个开关前还要确认官网那侧的
  `delete-account` action 已上线**，理由见红线 8。
- `service/mobile/MobileBillingKind` — **失败判别位的唯一来源**，八个值同时是
  `openapi/mobile-v1.yaml` 里 `Envelope.kind` 的取值集合，四端按它分支。
  `service/mobile/MobileBillingFailureException` 带 kind + outTradeNo，
  `GlobalExceptionHandler.handleMobileBilling` 压成 `{code:1, kind, outTradeNo?, message}`。
- `service/mobile/MobileBillingService` — 身份解析与红线，见下。余额带 30 秒 TTL 缓存，
  **键是 userId**；`query` 查到 paid 即作废该用户缓存。
- `controller/MobileBillingController` — `/api/mobile/billing/{balance,recharge,recharge/status}`，
  鉴权与响应风格同 `MobileRelayController`（`X-Session-Id`；成功裸对象，业务错误
  200 + `{code:1,kind,message}`，未登录 4010）。契约写进 `openapi/mobile-v1.yaml`，
  `MobileApiContractTest.billingEndpointsMatchSpec` 守着。
- 安卓大陆个人 Pro 走微信 APP 支付（官网 PR #91）：`GET /subscription/wxpay/quote`（内部口
  `pro-quote`，只读、`create=false`，无统一账户时报新账户可享的首月价，下单时才建账户）与
  `POST /subscription/wxpay/order`（`create-pro`，显式购买可 `create=true`；形状同 `/recharge`
  present=app 再加 `skuId`；查单复用 `/recharge/status`）。都受 `recharge-enabled` 总开关约束。
  `create-pro` 失败翻译在 `HttpMobileBillingClient.remapCreateProFailure`：503 disabled /
  channel_unavailable → DISABLED；409 appstore_subscription_active → REJECTED（已有 Apple 订阅）；
  400 product_mismatch → REJECTED「价格已更新，请重新打开订阅页」（客户端须重新报价，**不是**
  小程序那句）。护栏 `MobileApiContractTest.wxpayProEndpointsMatchSpec`。

### 失败分类：判据是「响应体里有没有 `error` 字段」，不是状态码

官网对**鉴权/配置失败**（`AWD_MOBILE_BILLING_SECRET` 未配、header 不符）刻意回**空体 404**
而不是 401/403（对外部探测者与「路由不存在」不可区分）。它与「accountId 查无此人」曾经是
同一个响应，于是**密钥配错一个字符 → 全量用户被告知「还没关联统一账户」，日志里一条痕迹都没有**。
现在两类分开：

| 上游响应 | kind | 备注 |
|---|---|---|
| 空体 / 非 JSON 的 404 | `UNAVAILABLE` | **必须 `log.warn` 并点名密钥/env**，这是运维唯一的线索 |
| 带 `{error:…}` 的 404 | `NOT_FOUND` | 真业务查无此物；resolve 那条再翻成 `NOT_CONNECTED` |
| 409 `order_already_paid` | `ALREADY_PAID` | **连 `outTradeNo` 一起带走**，客户端据此转去查单 |
| 409 `idempotency_conflict` | `IDEMPOTENCY_CONFLICT` | 同上 |
| 其余 4xx | `REJECTED` | `error` 串只进日志 |
| 5xx / 网络 / 解析失败 | `UNAVAILABLE` | **只有 create-recharge 带同一幂等键重试一次** |

### 红线（护栏 `MobileBillingServiceTest`）

1. **绝不复用 `AccountController`/`AccountService`/`MachineAccountGuard` 那条路**：那是机器级
   单例（`~/.aiworkdeck/account.json`），充的是「这台服务器连的那个账户」，与调用者 userId
   无关，server 模式只对 admin 开放。手机端是多租户，复用等于把 A 的钱记到 B 头上。
2. **accountId 只有两个来源**：`account_binding` 里已有的绑定，或用**服务端 User 实体上
   已验证的** phone/verifiedEmail 向官网 resolve 换来的。**绝不接受请求体传入**——
   否则等于对外开了手机号枚举/任意建号的口子（做法同
   `MobileTransferService.requireAccountId`）。资料字段 `email` 不算，只认 `verifiedEmail`。
3. **User 既无手机号也无已验证邮箱 → 报错，不回落任何机器级账户**（ref/licensing-billing/platform-ai.md
   第 17 条的口径，充值比 AI 额度更不能有回落分支）。
4. **审核账号（`ReviewAccountGate`，`auth.review-account.identity`）不许桥接、不许充值**，
   且判定排在绑定查询**之前**——放它去 resolve 等于按审核员的手机号/邮箱在官网建出一个真
   账户，之后那把写在 ASC 审核备注里给外部人看的 6 位固定码就成了进真账户的钥匙。
5. **resolve 出的 accountId 已绑给别的 userId → 拒绝，绝不改绑**（`account_binding` 对
   external_account_id 有唯一约束）。撞唯一约束的并发首调读回对方已提交的行；`saveBinding`
   刻意不带 `@Transactional`，理由同地雷 6（外层事务会被标 rollback-only）。
6. **`idempotencyKey` 必须客户端传入**（发起前落盘，扛 App 被杀），缺失即报错，
   **服务端不代生成**——代生成等于没有幂等键，弱网重试会在官网留下一串各自绑着独立二维码的
   悬挂 pending 单，而官网**没有**针对充值 pending 单的过期回收任务。桌面端
   `AccountController.recharge` 每次 `UUID.randomUUID()` 现生成的写法**不要照抄**。
7. **上游故障绝不能被吞成「余额 0」或「没有账户」**：八个 kind 各有各的用户可读文案，
   失败不写缓存。空体 404 归 UNAVAILABLE 就是这条的直接落点。
8. **读余额永不建号**（dev-board#425 复审 C1）。`resolve` 的 `create` 位只在
   `createRecharge`（用户显式发起充值）为 true，`balance`/`queryRecharge` 一律 false。
   第一版是无条件建号的，而 iOS 设置页的 `.task` 无条件读一次余额——「新用户打开设置页」
   这个纯读动作就会在官网建出一行含明文手机号的真账户，用户全程无感知、未同意；
   而当时 App 的注销流程（`AccountDeletionService`）只删 Java 侧的 `app_users` 与
   `account_binding`，**从不通知官网**，内部口也没有 delete action，于是 App 自己建的账号
   App 内没有任何路径能删掉——直接撞 App Store 5.1.1(v) 与个人信息保护法的删除权。
   **dev-board#434 已把传导补上**：`AccountDeletionService` 在删本地表**之前**，
   有 `account_binding` 就先调 `MobileBillingClient.deleteAccount(accountId)`——
   官网 `deleted:true` 或带 body 的 404（那边本来就没有）才继续删本地；
   `deleted:false` 用官网给的 message 报 REJECTED，官网不可达/5xx/本机未配 `mobile.billing.*`
   报 UNAVAILABLE，**两种都不删本地**（宁可注销失败一次让用户重试，也不能留下官网侧的孤儿账户
   ——本地那行绑定是「哪个 accountId 属于这个人」的唯一记录）。没有绑定的用户一次上游请求都不发。
   护栏 `AccountDeletionServiceTest`。
   官网账户页注销那条路（`SignInChangeService` 读到 `deleted=true`）自 dev-board#2701 起也删 `mobile_device_state` 与
   `mobile_project_dir`（连同账号行与绑定，与 App 内注销同一套 `AccountDeletionService`，流程见 `../licensing-billing/account-closure.md`）；`mobile_transfer_request` 只清内容，退款账本留着；护栏 `AccountClosureTest`。
   绑定自愈（`MobileBillingService.dropStaleBinding`）删绑定前先写 `dropped_account_binding`，注销通知晚到时凭它照删这四张表；
   这张表不参与身份解析（复审 P1）。

   **二轮复审 N1 补的护栏**：上面这句「本期没有充值界面所以一次号都不会建」**不是护栏**——
   `POST /api/mobile/billing/recharge` 是随本期一起上线的活端点，也是全站唯一的 `create=true`
   调用方，任何持有有效 `X-Session-Id` 的人直接打它就会在官网建出真账户并发注册赠额，
   触发点只是从「打开设置页」搬到了「直接打这个端点」。所以加了服务端开关
   `mobile.billing.recharge-enabled`（默认 **false**）：关时下单与查单在到达 `create=true`
   之前短路成 `DISABLED`，不发任何上游请求。
   **打开的前提是注销传导整条链路通**：Java 侧已就位（上面那段），剩下的是官网内部口的
   `delete-account` action 真的上线、本机 `mobile.billing.base-url/secret` 配好，都齐了才置 true。
   在那之前打开 = 把 App Store 5.1.1(v) 重新放出来。
   护栏：`MobileBillingRechargeDisabledTest`（不配这个键，走 application.yml 的生产默认值）
   与 `MobileBillingServiceTest`（显式 `=true`，测开关开着时行为不变）。
9. **失败一律带机器可读的 `kind`，客户端禁止匹配 message 措辞**。message 经 `LangText`
   在英文部署下会整条变成英文，`code` 又恒为 1——第一版只送 message，于是安卓逐字硬编码
   中文串做分支、小程序判 `code === -1`（云后端业务失败一律 200+code:1，那个分支永远进不去），
   两套都判错。新增失败情形先往 `MobileBillingKind` 加值并同步 yaml 与移动仓
   `contract/fixtures/billing.json`，别在 message 里塞标记。
10. **标识选择要能回退，绑定要能自愈**。同时有手机号与已验证邮箱的用户，手机号被官网按
   站点能力拒（`400 phone_not_supported_on_site`）时改用邮箱再试一次；
   **只在 REJECTED 时回退，NOT_FOUND 绝不回退**——那是官网权威地回答「按这个身份没有账户」，
   回退过去等于把用户悄悄关联到另一个官网账户上。绑定指向的官网账户被注销后，
   `balance`/`createRecharge` 收到 NOT_FOUND 会清掉那行绑定重解析一次
   （`AwdkLoginService.resolveUser` 早有同款自愈分支，方向相反）；`queryRecharge` 不自愈，
   它的 404 分不出是「账户没了」还是「单号不属于你」。

## 2026-11-03 临时项目、转存与订阅接口（dev-board#1655/#1656）（节选）

Apple 订阅桥接：GET `/api/mobile/billing/subscription/appstore/capability`（只读、不建账），POST 同路径 `/prepare` 返回稳定 appAccountToken，POST `/confirm` 将签名交易送账户中心验证。客户端确认 CONFIRMED 后再 finish；已有套餐余额语义不变，开关默认关闭。商品审核、真实沙盒扣费和发版另行完成，不因代码合并视为开通。

## 包晴天律师（2026-11-06，aiworkdeck_website#380 / aiworkdeck#1403）

`GET /api/mobile/billing/balance` 透传官网 `billingLine`（standard|circle|bqt）与 `bqtMember`（schema `BqtMember`，mobile-v1.yaml），经 `MobileBillingClient.BalanceResult.billing` → `BqtBilling.copyBillingFields`，旧官网缺字段按 standard/null。billingLine=bqt 时四端只显示包晴天积分折算额度（balanceCents 已是折算值），隐藏本站充值/Pro/兑换码，提示去包晴天 App 充值续费。网关拒绝码 `bqt_*` 不是登录失效。手机端登录建议：建扫码会话后打开 `bqtlawyer:///pages/scan/result?qrid=&timestamp=&source=`（包晴天 App 现有 scheme 与确认页），回前台继续轮询 status；未装包晴天则显示二维码或手机号登录。回归：`MobileApiContractTest`（bqt 分支覆盖 BqtMember 每个键）。

## Google Play 消耗型内购桥接（2026-11-13，dev-board#665）

`POST /api/mobile/billing/recharge` 放行 `channel=googleplay`（必传 `productId=credits.usd.10|20|50`，响应 `present=native`）；新增 `POST /api/mobile/billing/recharge/confirm-googleplay`（`outTradeNo` 可缺省、`productId` 必传、`purchaseToken` ≤4KB），原样转发官网 `action=confirm-googleplay`，仅在 `paid=true` 时作废余额缓存并由客户端 `consumeAsync` 消耗商品。回归：`MobileBillingServiceTest`、`HttpMobileBillingClientTest`、`MobileBillingRechargeDisabledTest` 与 `MobileApiContractTest`。
