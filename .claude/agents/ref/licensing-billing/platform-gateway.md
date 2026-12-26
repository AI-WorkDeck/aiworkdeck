# licensing-billing / 平台服务网关

从 `.claude/agents/licensing-billing.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 平台服务网关（2026-08-17 起，分六批 P0-P5）

把「用户自己去 8 家供应商开账号填 23 个字段」收敛成「只填一把官网 `awdk_`」。
设计文档 `docs/superpowers/specs/2026-08-17-unified-credits-service-gateway-design.md`
（含四视角审阅后的修订一，**与实现有出入以代码为准**）。

**通路分三条，不是一条**（改这块前先读设计 §3）：
- **AI/OpenRouter 保持凭证下发 + 桌面直连**，不进网关。那条「所有 OpenRouter 请求从
  用户本机出口发出」的红线不能破——改成从 ECS 代理，第一步就连不上，还会把全体用户的
  模型可用性锁死在我们机房的位置。
- **其余七家走网关代理**（`POST {site}/api/gateway/{service}/{op}`）。它们没有一家支持
  「给终端用户签发带限额的子密钥」，凭证下发等于把公司账号发给所有人。
- **本地模型**（ASR 新增、TTS 的 Kokoro 已有）作隐私档。

**桌面侧文件**
- `service/platform/PlatformGatewayClient.java` — **唯一出站出口**。记账/幂等/错误分类
  三样每接一家都要用，散出去抄到第三家必漏。网络失败**带同一幂等键**重试一次
  （换新键 = 放弃幂等 = 第一次若已扣费就是扣两次）。
  三个入口：`call(service, op, ...)` 通用同步（响应 `{ok,data,billing}`）、
  `postJson(path, ..., idempotent, timeout)` / `getJson(path, timeout)` 给响应形态不同的
  端点用（今天只有语音那条异步链路）、`connected()` 供各服务判 platform 档的「已配置」。
- `service/platform/PlatformGatewayTransport.java` + `HttpPlatformGatewayTransport.java` — 出站缝，
  超时**按服务给**（不沿用 `AccountTransport` 写死的 5 秒，OCR/TTS/听悟建任务超 5 秒是常态）。
- `service/platform/GatewayException.java` — 八档 Kind。**刻意不复用 `AccountException.Kind`**：
  那个把 5xx 一律归 NETWORK、文案「请检查网络后重试」，把我们的故障说成用户的网络问题。
- `service/platform/ExternalServiceProvider.java` — 六家服务的描述表 + 档位枚举。
  语音合成不在其中：云端 ElevenLabs 已整体移除，只剩本机 Kokoro 一条路，没有档可分。
- `service/platform/ExternalProviderResolver.java` — **档位判定的唯一出口**，D5 的闸在这里。
- `service/platform/ExternalProviderBackfill.java` — 存量回填，启动期跑一次。
- `controller/PlatformServiceController.java` — `/api/platform-services{,/{service}/provider,
  /budget,/asr-notice}`，机器级状态，`MachineAccountGuard` 把关。列表响应里的
  `usage`（本月分服务消耗）与 `budget`（两个阈值）也从这里出。
- `service/meeting/MeetingRecordingNotice.java` — 平台档转写的**单独告知**：版本号 + 正文 +
  确认状态，都在这一个文件里（**文本与版本号必须同源**，分开放必然出现「改了文案忘了推版本」，
  那时全体用户的旧确认会覆盖到他们从没看过的新处理方式）。
- `config/GlobalExceptionHandler` 的 `handleGateway` — `GatewayException` → `code=1` +
  `gatewayKind` + `canUseOwnKey`。**不接这条的话网关异常会落到兜底 handler 被压成
  一句「服务器内部错误」**，三类故障的区分（错误码族存在的全部理由）当场作废。
  前端 `api.js` 的 `request()` 也必须把这两个字段挂到 reject 出去的 Error 上，
  否则后端分了类、调用方照样只拿到一句文案。

**其余四家（P4）：分档一律落在各自 service 的一个缝上**
- `service/OcrService.recognizeGeneral` — platform 档走 `ocr/recognize`，完全不碰
  `AliyunOcrClientFactory`；两档产出同一个 `OcrResult(text, raw)`。
- `service/TtsService` — **不分档**：语音合成只有本机 Kokoro 一条路（D7）。
  P4 曾给它接过 `platform | byok | local` 三档，随 ElevenLabs 整体移除一并撤掉。
- `service/QichachaService.fetchEciInfoResult` — 分档的唯一缝，`searchCompany`（DTO）与
  `queryEciInfoJson`（给 AI 的原始 JSON）都从它取数。
- `service/TushareService.callTushare` — 分档的唯一缝（上游本来就只有一个统一入口），
  上面那几个解析函数一行未改。平台档失败**抛出而不是回 null**：null 在上层眼里是
  「这家公司没数据」，会让「未开放/余额不足」伪装成一次查不到。
- `service/ai/tools/LegalTools.callPkulaw` — 法宝的双档分发。platform 档走
  `pkulaw/{工具名}`，**响应正文仍由 `McpResponseParser` 在桌面端解析**（两档共用一个
  解析器，法宝改格式只会改一处）。
- `service/ai/tools/EnterpriseDataTools`（**新**）— `qichacha_query` / `tushare_query`
  两个一等工具，补上 `PythonTools` 停掉的那条路。它们调的是上面两个 service，
  所以**两档都能用**，不是「平台档专用」。
- `service/ai/tools/PythonTools.credentialEnvArgs()` — platform 档下**不注入**
  `TUSHARE_TOKEN` / `QICHACHA_KEY` / `QICHACHA_SECRET`（见地雷 33）。

**配置面（P5，前端）**
- `frontend/src/config/platformServices.js` — 七项服务的**展示元数据**（名字/描述 i18n 键 +
  `LOCAL_TIER_READY`）。权威源仍是后端的 `ExternalServiceProvider.ALL`，本表只补界面叫法；
  后端多出的服务以 key 原样显示，不静默漏掉。`LOCAL_TIER_READY.asr=false` 是**本地 ASR 未随包
  发出**的唯一开关，P3 落地时连同「切换时就地探一次 + 下载模型」一起翻牌。
- `frontend/src/locales/{zh-CN,en-US}/platform.js` — 新命名空间，向导与 admin 面板共用。
- `frontend/src/components/admin/AdminPane.vue` 的 `platform` 面板 — 七行档位（platform / local 两档）。
  **2026-08-21 起前端不露 BYOK**：「使用自己的 Key（高级）」折叠区与 21 个凭证字段已删，
  生效值为 byok 时只在下拉里如实显示。深链 `?nav=platform&service=<key>` 只落到面板本身。
- `frontend/src/pages/wizard/wizard.vue` 步骤 2 — 从三组共 9 个输入框换成「平台服务总览 +
  就地连账户」，默认展开，**不拦提交**（向导只拦步骤 1 的账户/同意那几项）。
  2026-08-21 起步骤 2 不再渲染第二个连接块（步骤 1 的连接块现在恒常在），未连账户时只指一句
  「在上方连接账户」；「使用自己的 Key（高级）」指路文案与 `servicesAdvancedHint` 键一并删除。
- `frontend/src/components/MeetingRecordingPanel.vue` — 录音开始**之前**显示档位与就绪状态，
  「录音不出本机」开关在本地引擎就绪前一律置灰（理由见地雷 33）。
- `frontend/src/services/api.js` 的 `getPlatformServices` / `setPlatformServiceProvider`。

界面侧的三条硬口径（改这几个文件前先看）：
1. **档位一律读接口的 `provider`**，不按凭证是否为空推断——存量机器上这两件事经常对不上。
2. **`platformAvailable=false` 时「平台代采」这个选项整个不出现**（不是置灰的第三项）并给说明，
   D5 的表达在 UI 上必须是「没有这个选择」，不是「有但点不了」。
3. **切档立刻写库，凭证字段仍走「保存配置」**。两者混在一个保存按钮下，用户点完下拉看不到
   任何变化会以为没生效；切档失败**不改本地状态**，重拉一次让界面回到真相。

**官网侧文件**（`aiworkdeckweb`，PR #56 = P0，#57 = P2，#58 = P4）
- `lib/gateway/{errors,config,pricing,idempotency,spend,asr}.ts`
- `lib/gateway/adapters/`（一家一个文件 + `index.ts` 汇总）：`search / ocr / tts /
  qichacha / tushare / pkulaw`。adapter **只做两件事**：参数 → 上游请求、上游响应 →
  `{units, data}`；记账/幂等/定价一律在 route 里统一处理。`asr` 不在注册表里（异步长任务，走自己的三端点）
- `app/api/gateway/[service]/[op]/route.ts`、`app/api/gateway/pricing/route.ts`、
  `app/api/gateway/asr/{ticket,submit,task/[id]}/route.ts`
- 迁移 11：`service_pricing` / `gateway_request` / `gateway_hold` 三张表 + 重建 `wallet_ledger`
  扩 `service_spend` kind；迁移 12：`gateway_hold.meta`（JSON，长任务自己的状态，语音存 objectKey）；
  迁移 13：五家的定价行（`INSERT OR IGNORE`，绝不覆盖线上已调过的价），
  **企查查与法宝的 `enabled` 初值是 0**
- 过期 hold 的回收挂在已有的 `POST /api/admin/ai/reconcile` cron 上，
  **回收前先跑 `sweepExpiredAsrObjects()` 删中转音频**（置 released 之后就查不到对象键了）
- `ali-oss` / `@alicloud/tingwu20230930` / `@alicloud/ocr-api20210707` / `@darabonba/typescript`
  必须进 `next.config.ts` 的 `serverExternalPackages`：
  它们底层用运行时 require 加载可选依赖，打包器静态分析不到，直接把 build 判成失败
- 验证 `scripts/verify-gateway.mts`（63 项，已进 CI）

### 网关的核心契约

| 事项 | 规则 |
|---|---|
| ledger kind | **只加一个 `service_spend`**，服务名进 `meta.service`。加 kind 要同步改三处，而服务会一直加 |
| 计价 | `service_pricing` 是唯一权威。**客户端既不传价格也不传计量**——申报值只用于预扣估算与余额闸，受 `maxUnitsPerCall` 约束 |
| 扣费时机 | 同步调用「预检余额 → 按上游真实计量事后扣」；预扣只用于异步长任务（今天只有 asr） |
| 预扣 | 三行账 `hold` → `hold_release` → `settle`，**②③ 同事务**；`gateway_hold` 落库 + 服务端超时回收 |
| 余额不足 | `409 no_credits`，**绝不 401/403** |
| 幂等 | 会扣费的 POST 必须带 `Idempotency-Key`（8-128 位 `[A-Za-z0-9_-]`），服务端去重回放 |
| 语音 | 唯一的异步长任务，三步：`asr/ticket`（查余额 + 签直传凭证，不扣费不要幂等键）→ 桌面直传 OSS → `asr/submit`（预扣 + 建听悟任务）→ `asr/task/{id}`（轮询 + 结算 + 删对象）。**余额闸在 ticket**，不让用户白传两小时录音才被拒 |
| 用量 | `GET /api/gateway/usage` 回本月分服务消耗（`{month, services:[{service,cents,calls}], totalCents, balanceCents, pendingHoldCents}`）。**与单价表刻意分成两个端点**：单价几乎不动、桌面端挂 10 分钟缓存，用量花一笔就要变，合并会逼两种保鲜要求互相迁就。取不到时桌面端整段给 null，界面显示「—」 |
| 告知 | 平台档转写在**录音开始之前**要过一次单独告知（每机一次，版本变了重来）。落 `system_setting` 的 `meeting.recordingNotice.acknowledgedAt` / `.version`，**服务端没有任何拦截**，见地雷 40 |

同步入口的 service/op 全集（人读版在官网 `doc/desktop-contract.md`，改端点两处同步）：

| service/op | 计量单位与真实来源 |
|---|---|
| `search/web` | `call`，一次调用 = 1 |
| `ocr/recognize` | `page`，一次调用 = 一页（RecognizeAllText 是按图片的接口，返回里没有可计费页数字段；**刻意不拿 `subImageCount` 顶替**，那是区域数会成倍多收） |
| `tts/speech` | `kchar`，取上游 `character-cost` 响应头；缺失时按服务端数出的**实际送出文本**长度（不是另报的数字） |
| `tts/voices` | `call`，定价 0。**必须单列一行**，落到 kchar 通配行上就是「列个音色也按合成价收钱」 |
| `qichacha/eci_info` | `call`，一次调用 = 1 |
| `tushare/query` | `call`，一次调用 = 1 |
| `pkulaw/{search_article,get_article,get_law_list,law_recognition}` | `call`，一次调用 = 1。op 就是法宝的工具名，**MCP 端点写死在服务端** |

### 已知地雷（网关）

24. **平台网关只在 local-mode 开放（D5），不是遗漏**。非 local-mode（团队自建服务器、
    `addin.aiworkdeck.com` 云实例、Office 插件）恒 `byok`，与改造前逐字一致。
    原因：`awdk_` 明文永不落库，server 侧对已桥接用户根本没有可打网关的 Bearer 凭据
    （`PlatformAiUserScope` 给的是 userId 不是凭据）；AI 能做 per-user 是因为 OpenRouter
    支持签发子密钥，而其余七家没有。硬用机器级 Key 顶上 = 全体租户共花公司账户的 Credits，
    一个租户写脚本刷就是刷我们自己的钱。闸在 `ExternalProviderResolver.resolve` 一处，
    不要在调用点各判一遍。

25. **存量档位必须显式回填，不能靠默认值**。`SystemSettingService.get(key, default)` 只在行
    不存在时回落，存量库里没有 `external.<service>.provider` 这一行，升级后一律静默取
    新默认值 `platform`——而用户填过的 23 个字段一个没丢，就在库里躺着却不再被用。
    两类用户同时坏：自带阿里云 OCR/Tushare 订阅的律所**为同一项服务付两遍钱**；
    从未连账户的用户看到「昨天好好的」变成「余额不足」。
    `ExternalProviderBackfill` 在启动期跑一次：已有非空 BYOK 凭证 → byok；都没有 → platform。

26. **曾经还有一步「档位自身的 yml/env 默认值优先」，那一步只为 TTS 存在**
    （打包态注入 `EXTERNAL_TTS_PROVIDER=local`，而 `system_setting` 里没有这一行；
    只按凭证推断会写成 platform，本地引擎当场失效——一次静默的功能回归）。
    语音合成移除云端档后没有服务再需要它，已连同那个注入一起删除。
    **将来若有服务再引入 env 级档位默认值，这一步要连同它一起加回来**，否则会重演那次回归。

27. **平台档失败绝不静默回落 BYOK**（同地雷 8）。回落会去花用户自己的 Key。
    正确做法是给出可读的失败原因 + 「改用自己的 Key」的指路。
    `GatewayException.suggestsByok()` 决定要不要摆这个入口，**除「Key 无效」与我们自己的
    参数 bug 外一律摆**——尤其 `NOT_CONNECTED`：用试用码解锁、根本不打算连账户的用户
    （README 公开试用码是主要获客入口），自备 Key 是他唯一的出路，只提示「去连账户」等于把他堵死。
    AI 工具里的网关调用**不抛异常打断整轮对话**：返回一段说明文本让模型基于已有信息继续，
    与「未配置」那条既有分支同一口径。

28. **网关不可达的文案必须明说「不是你的网络问题」**。账户通道那句
    「无法连接 AI WorkDeck 服务器，请检查网络后重试」会让用户去重启路由器，
    而真实原因往往是我们正在发版。三类故障（未开放 / 上游挂 / 我们挂）在用户眼里长得一样，
    下一步却完全不同，必须分开。护栏 `PlatformGatewayClientTest.unreachableSaysNotYourNetwork`。

33. **企查查与 Tushare 有一条不经过 Java 的出站路径**：`PythonTools` 把
    `TUSHARE_TOKEN` / `QICHACHA_KEY` / `QICHACHA_SECRET` 注入 Python 子进程，
    AI 写的脚本从用户本机直连上游。platform 档下没有可注入的凭证（凭证在官网，
    下发给每台机器等于把公司账号发给所有人），所以 `injectableCredentials()` **一个都不注入**，
    改由 `EnterpriseDataTools` 的 `qichacha_query` / `tushare_query` 代它调。
    不这么做的话，脚本拿到空 token，失败会表现成「查不到数据」而不是「未配置」。
    顺带：脚本那条路是唯一一条 AI 能循环打出几百次上游调用的口子，收进 Java 侧才受任务级上限约束。
    取值与过滤是**两件必须都做的事**，合在 `injectableCredentials()` 一个方法里：
    取值走库优先（`system_setting` 有就用它，#383 修的；只读 yml 的话用户填了 Key 仍拿到空值，
    脚本不报「未配置」只会查不到数据，比报错难查得多），注入按档过滤（platform 档一个不发）。
    改这里务必两条一起看——只保一条就会退回其中一个 bug。

34. **两家上游用响应体而不是 HTTP 状态表达失败**：企查查「查无此企业」回的是
    HTTP 200 + `Status=201`，Tushare 积分不足/限频回的是 HTTP 200 + `code=40203`。
    网关侧只按 `res.ok` 判成功，就会给一次什么都没查到的调用收全价——
    两家都必须看响应体，非成功一律 `upstream_failed` 且**一分不扣**。

35. **新增 AI 工具组件要同步 `RealToolBeans.instantiateAll()`**（测试侧）。
    漏了的话该组件的工具在回放评测里根本不注册，可见性断言写了也是空的；
    护栏是 `EvalToolBeanParityTest`，会直接点名漏掉的类。
41. **`budget_exceeded` 这条链今天是断的，别以为设了阈值就有闸**。
    官网 `lib/gateway/errors.ts` 里有这个码和 409 状态，但**没有任何地方抛它**；
    桌面端也从不给网关传 taskId 或阈值。所以「单次任务花费上限」目前只是一个
    落库的数字 + 桌面端认得这个信封（`GatewayException.Kind.BUDGET_EXCEEDED`），
    真正的累计与判定还没人做。要闭环得先定「一个任务是什么」——设计 §4.9 写的是
    网关按 `meta.taskId` 累计，那就得由桌面端在每次调用上带 taskId 与阈值。
    在那之前，**别在界面上把它说成硬性封顶**（文案已按「什么时候问你一句」写）。

42. **用量取不到给 null，绝不退化成 0**（展示未知用量，不把未知写成零；付费准入另由余额闸判断）。
    `GET /api/platform-services` 的 `usage` 整段为 null = 读不到，界面显示「—」；
    拿到了但某项服务不在表里 = 本月真没花过，那是一个真实的 0。
    两者混成 0 的后果是：刚跑完一场两小时转写的用户看到「本月 0 Credits」，
    他的下一步是来问账是不是没记上。
