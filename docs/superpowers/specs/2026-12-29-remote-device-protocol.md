# 远程访问的设备核对协议 v1

看板 dev-board#1918。网页（B2）和手机（C1–C3）照本文实现。参考实现 `shared/remote-device.mjs`，电脑一侧 `RemoteDeviceProof.java` / `RemoteDeviceService.java`，固定数据 `shared/remote-device-vectors.json`。

## 1. 保护什么，不保护什么

云端只转交，不能当作可信。登录账户本身不够：每台设备有自己的钥匙，电脑主人在电脑上允许过之后，那台设备签过的请求才会执行。

防得住：拿到账户密码或登录凭证的人；云端替用户编造、改写、重放、转给另一台电脑的请求；新设备核对途中被换掉钥匙。

**防不住，要如实告诉用户**：

- 内容不加密，云端能看到经过它的请求和回答（隐私政策照实写）。
- 电脑的回答没有签名，云端可以伪造回答。它能骗设备看到假内容，不能让电脑多做事。
- 网页本身被攻破时，恶意脚本可以用当前浏览器里的钥匙签名（读不出钥匙，但能用）。
- 设备名称是对方自己报的。认设备只看核对码。

退出登录（含切换站点）时，电脑关掉远程访问并清掉允许过的全部设备，重新登录后要重新打开、重新允许；直接换成另一个账户也清掉上一个账户的。断网、登录临时失效不算退出，名单留着，那段时间请求回 `REMOTE_OFF`。刚换账户、账户编号还没取到时先不清，但上一个账户的设备那时也用不了。

## 2. 基本写法

- 签名算法 Ed25519；哈希 SHA-256。公钥是 32 字节原始值，签名 64 字节。
- 所有二进制值在 JSON 里用标准 base64，带 `=`，只认唯一的标准写法。
- `F(a, b, …)`：每个字段依次写「4 字节大端长度 + 内容」。字符串取 UTF-8，数字先写成十进制字符串，二进制用原始字节。第一个字段恒为 `awd-remote-device/v1`，第二个是用途。
- `deviceId` 是电脑编号（目录接口给的 deviceId），不是手机的。

| 名称 | 算法 |
|---|---|
| 钥匙编号 keyId | hex(SHA-256(F(协议名, `key`, 公钥))) |
| 摘要 commitment | SHA-256(F(协议名, `commit`, deviceId, 公钥, clientNonce, name)) |
| 核对时签的内容 | F(协议名, `pair`, deviceId, pairingId, commitment, desktopNonce) |
| 核对码 | SHA-256(F(协议名, `code`, deviceId, 公钥, clientNonce, name, pairingId, desktopNonce)) 的前 6 字节按大端整数，对 1000000 取余，补足 6 位 |
| 请求时签的内容 | F(协议名, `request`, deviceId, action, SHA-256(body), ts, nonce) |

`name` 由设备一侧在计算之前整理好，之后计算和发送用同一串，电脑一侧不再改动它来算：先去掉残缺字符（不成对的 UTF-16 代理项；各语言转 UTF-8 时处理不同，两端摘要会对不上），再截到最多 64 个 UTF-16 单元，截断处不能切开一个 emoji。超过 64 的，电脑回 `REQUEST_INVALID`。`clientNonce`、`desktopNonce` 32 字节，请求 `nonce` 16 字节，都用安全随机数。

## 3. 云端接口

`POST /api/mobile/workbench/call`，头 `X-Session-Id`，正文 `{deviceId, action, params}`。

- 成功：`{code:0, data:{desktopStatus, desktopOnline, …}}`。先看 `desktopStatus`：`ONLINE` 才有结果；`OFFLINE`、`NO_DESKTOP`、`TIMEOUT` 是没送到或没回；`UPDATE_REQUIRED` 是电脑版本太旧。
- 被拒：`{code:1, kind, message}`。只按 `kind` 分支，`message` 可直接显示。未登录 `code:4010`。

## 4. 允许一台新设备

1. 设备第一次使用时生成钥匙；每个「账户 + 电脑」一把，私钥不可导出。
2. `WB_PAIR_START {commitment}` → `{pairingId, desktopNonce, expiresAt}`。
3. `WB_PAIR_REVEAL {pairingId, publicKey, clientNonce, name, sig}` → `{state, expiresAt}`。
4. 设备自己算出核对码并显示；电脑也自己算，显示在「设置 → 远程访问」。**核对码从不经过云端。** 主人看到两边一样才点「允许」。
5. 设备每 2–3 秒查 `WB_PAIR_STATUS {pairingId}`：`PENDING` / `ALLOWED` / `DENIED`。

必须照做的：先交摘要再拿随机数，次序不能换；每次重来都用新的 `clientNonce`；一次 START 只公开一次，收到第二个 `desktopNonce` 不得再公开；格式不对就停。公开的值对不上摘要，这次申请立即作废。

**先在电脑上点「添加设备」。** 点一次开始一轮：10 分钟内最多接受 5 次 START，允许一台这一轮就结束。没点、过了时间、已允许一台，START 一律回 `ADDING_CLOSED`，电脑上不弹任何东西；5 次用完回 `PAIRING_LIMIT`。轮次只记在内存：电脑重启、关闭再打开远程访问、退出登录后都要重新点。本人随时可以再点，重新得到 10 分钟和 5 次，上一轮没允许的申请同时作废。能登录这个账户的人可以把一轮用光，但挡不住本人再点；用光时设置页提醒先改密码、退出其他设备。

申请在这一轮结束时失效，所以有效期最多 10 分钟，可能更短。同一把钥匙重来，只留最新一条。

**设备一侧也要限次数。** 10 分钟内最多发起 5 次，在 START 之前就计数，失败的也算。整个浏览器或 App 共用一个数，不按电脑分开：电脑编号是云端给的，不可信。网页存在和钥匙同一处，跨页签、刷新都算（`startPairing` 已经这样做，到上限回 `{limited: true, retryAt}`，不发请求）；存不进去就不要发起。失败后不自动重试，只能由人点。

**核对码显示到什么时候**：取云端给的 `expiresAt` 和本机发起时间加 10 分钟中较早的一个。到点就收起号码，请人重新开始。

**收到 `ALLOWED` 之后**：核对码继续显示，请人确认和电脑上的一样，点「继续」才离开这一页。`ALLOWED` 是云端转来的，可以伪造；如果中途被人换过钥匙，这是手机一侧最后一次发现的机会。

### 碰上同一个号码的机会

摘要在先，只保证每一次的核对码事先猜不准。中转方可以分别对电脑和手机多次发起，等哪一对号码碰巧相同。每一对相同的机会是百万分之一，所以总机会约为「电脑接受的次数 × 手机发起的次数 ÷ 1000000」：

| 手机发起几次 | 电脑 5 次用满时的机会 |
|---|---|
| 1 次 | 约二十万分之一 |
| 5 次 | 约四万分之一 |
| 10 次（一轮的 10 分钟跨过手机的两个 10 分钟窗口，最坏） | 约两万分之一 |

这是**点一次「添加设备」**的机会；点几轮，大致乘以几。本人在手机上发起得越少，机会越小。只有一台设备在发起时如此；几个浏览器同时发起，次数相加。碰上之后，主人还要在电脑上点「允许」才会放行。

## 5. 每个请求

`params = {keyId, ts, nonce, body, sig}`。`ts` 是毫秒整数；`body` 是**字符串**（通常是 JSON 文本，最多 65536 个字符），签的是这串字本身，任何一方都不得解析后重新生成。

电脑依次核对，任何一步不过就不执行：

1. 远程访问开着，且仍是打开时的那个账户 → `REMOTE_OFF`
2. 格式 → `REQUEST_INVALID`
3. 名单里有这个 keyId，账户、电脑编号都相同，30 天内用过 → `DEVICE_NOT_ALLOWED`
4. 签名 → `REQUEST_INVALID`
5. `ts` 与电脑时间相差不超过 120 秒 → `REQUEST_EXPIRED`
6. `nonce` 没用过 → `REQUEST_REPEATED`

`nonce` 在执行之前写进电脑的数据库，主键冲突就是重复，重启后仍认得；比时间窗口多留 24 小时，防电脑时钟往回拨。

重试要重新取 `ts` 和 `nonce` 并重新签。写操作重试时，`body` 里带业务自己的 `requestId`，由业务认出同一件事。时钟不自动校正：收到 `REQUEST_EXPIRED` 就显示 `message`，请用户校准时间。

除此之外，每条请求从云端收下起只有 30 秒有效。云端把剩余时长（`remainingMs`）交给电脑，电脑取走后睡着、停住或网络耽搁超过这个时长，就不执行。这一项不在签名里：中转方改大也不会超过从电脑取件起的 30 秒，再往前由 `ts` 的 120 秒兜底。各端看到的是 `desktopStatus=TIMEOUT`，写操作要先查结果再决定重发。

`WB_HELLO`（body `{}`）→ `{allowed:true, keepAwake:"on|auto|off"}`，用来判断这台设备是否已允许。`keepAwake` 是电脑上「保持电脑唤醒」的档位（开 / 仅 AI 工作时 / 关），手机和网页只显示，不能改。

读取用的动作（只读；字段见 `mobile-v1.yaml` 的 `RemoteWorkbenchData`）：

| 动作 | body | 回答 |
|---|---|---|
| `WB_PROJECTS` | `{}` | `projects` |
| `WB_CONVERSATIONS` | `{projectId, cursor?}` | `conversations`、`nextCursor` |
| `WB_HISTORY` | `{projectId, conversationId, before?}` | `messages`、`running`、`question`、`nextBefore` |

`projectId` 是整数，其余是字符串。`nextCursor`、`nextBefore` 原样带回去取下一页，为 `null` 就是到头了。项目编号只在那台电脑上有意义，存放时连同电脑编号。

**会产生后果的动作（做决定、停止、发消息）**：`body` 必须写明 `projectId`、`conversationId`，并写明所回答（或所停止）的那条提问的编号。电脑端逐项核对，有一项对不上就拒绝，不猜、不改用「当前」的对话或提问。原因：回答没有签名，云端可以把别处的内容拿来给人看，骗人点「同意」；写明编号，这个「同意」就落不到另一件事上。

| 动作 | body | 回答 |
|---|---|---|
| `WB_SEND` | `{projectId, conversationId, questionId: null, newMessage: true, text, requestId}` | `conversationId`、`accepted` |
| `WB_ANSWER` | `{projectId, conversationId, questionId, text, requestId}` | 同上 |
| `WB_STOP` | `{projectId, conversationId}` | `stopped` |

- `WB_SEND` 的 `conversationId` 写 `null` 就是新开一段对话，编号由电脑给。两个编号的键都要写出来，没有就写 `null`，少写会被拒。
- 有提问在等时，`WB_SEND` 被拒（`CONVERSATION_CHANGED`）。先取 `WB_HISTORY`，用里面的 `question.id` 发 `WB_ANSWER`。`question.onComputer` 为 `true` 的只能在电脑上处理，不要显示作答按钮。
- `question.options` 有内容时，单选把选中的那一项原样放进 `text`，多选把几项用「、」连成一句；自己填写的内容也放进 `text`。提问的回答里，换行会变成空格。
- `requestId` 是 8 到 64 位的字母、数字、`-`、`_`，每条消息一个，只在这个项目里认。没收到结果时，用**同一个** `requestId`、同样的内容（回答提问时还要是同一个 `questionId`）重发，电脑回上次的结果，不会多跑一次。新的消息要用新的编号。
- `accepted` 只表示收下了。回答用 `WB_HISTORY` 取，`running` 变成 `false` 就是写完了。
- `stopped: false` 表示当时没有在回答，不算出错。
- 这样发起的回答只能查看：不改动文件，不运行命令，不用插件。识别扫描件、查法规和企业信息，按电脑上已同意的设置。
- 每人每分钟最多 6 条，和手机助理合计。重发不另占；`projectId` 或 `requestId` 读不出来的按新消息算。停止不限次，别的请求在排队时也送得到。

核对和执行时，电脑端拿着同一把锁，和撤销、关闭远程访问、退出登录是同一把。锁里不联网，也不等 AI 回答。发消息要联网查余额，那一段放开锁，之后重新核对开关、设备、项目和对话，有变化就拒绝。

## 6. 各端看到什么 kind 该做什么

| kind | 做什么 |
|---|---|
| `DEVICE_NOT_ALLOWED` | 没允许过、已撤销、太久没用。**立即清空并离开工作台页面**，回到申请 |
| `REMOTE_OFF` / `REMOTE_DISABLED` | 同样立即离开，显示原因 |
| `REQUEST_EXPIRED` | 提示校准时间，不自动重试 |
| `REQUEST_REPEATED` | 当作已送达，去查结果，不重发 |
| `REQUEST_INVALID` | 停下，提示刷新 |
| `PROJECT_GONE` / `CONVERSATION_GONE` | 退回项目列表 / 对话列表并刷新 |
| `CONTENT_WITHHELD` | 只显示项目名称和 `message`，不重试 |
| `AI_BUSY` | 电脑正在回答这段对话。保留输入的文字，等 `running` 变成 `false` 再让人发 |
| `CONVERSATION_CHANGED` | 重新取 `WB_HISTORY`，让人看过新内容再决定；不自动重发 |
| `ANSWER_ON_COMPUTER` / `ACCOUNT_ON_COMPUTER` | 显示 `message`，请人到电脑上处理。AI 没有启动 |
| `COMPUTER_NOT_READY` | 没有收下。请人稍后再发，可用同一个 `requestId` |
| `MESSAGE_ID_REUSED` | 各端的错误：同一编号带了另一段话，或回答的是另一道提问。换新编号，由人重发 |
| `CONVERSATION_READ_ONLY` | 只能看，收起输入框 |
| `RATE_LIMITED` / `RELAY_BUSY` | 显示 `message`，稍后再发 |
| `ADDING_CLOSED` | 请本人在电脑上点「添加设备」，再由人点重试 |
| `PAIRING_LIMIT` | 这一轮 5 次用完了。请本人看电脑上的提示，重新点「添加设备」 |
| `PAIRING_GONE` | 这次申请已失效，收起号码，回到申请 |

撤销从下一个请求起生效：电脑上的「撤销」完成时，正在执行的那个已经做完，之后的都进不来。页面空闲时要定期发一个请求（例如 `WB_HELLO`），否则已显示的内容会留到下一次操作。

已经在写的回答：关闭远程访问、退出登录、换账户时，电脑停掉所有远程发起的回答，电脑自己发起的不受影响。重新连接账户、一时还不知道是谁时也先停。**只撤销一台设备时不会停**：那一轮只能查看，会在电脑上写完，那台设备看不到结果。

浏览器不支持 Ed25519、不能存钥匙或不是 https：只显示「请更新浏览器」，不得改用只靠登录的办法。

## 7. 手机实现要点

- iOS：CryptoKit `Curve25519.Signing`，私钥放钥匙串，`ThisDeviceOnly`，不同步。
- 安卓：较旧系统的 Keystore 不支持 Ed25519，需要用软件钥匙并以 Keystore 里的密钥加密保存。动手前按最低支持版本核实。
- 小程序：没有不可导出的钥匙，只能用 tweetnacl 之类的库并存在本地；保护弱于另外两种，要在界面和隐私说明里照实写。
- 以上三条来自平台资料，没有在真机上试过。

## 8. 固定数据

`shared/remote-device-vectors.json`：`seedHex` 是测试专用私钥种子，**不得用于任何真实设备**。实现要逐项得出相同的 `keyId`、`commitment`、`messageHex`、`sig`、`code`。Ed25519 的签名是确定的，所以 `sig` 也应逐字节相同。两组核对码：892436、248299（第二组名称含中文）。

## 9. 手机助理和「待你决定」：建议收进同一名单，分步做

现在这两处只认账户登录：拿到登录凭证的人就能发消息、替用户做决定。本次没有改它们的行为。

建议收进来，次序是：

1. C1–C3 有了钥匙之后，手机对助理和「待你决定」的请求也带上第 5 节的参数。电脑收到就核对，没带的照旧。
2. 先对会产生后果的动作要求已允许的设备：发消息、停止、做决定。查看随后。
3. 旧版 App 还在用时，在「设置 → 远程访问」给一个「只接受已允许的设备」的选项，默认关；多数人升级后再默认开。

不建议一次改完：已发布的 App 没有钥匙，直接要求会让现有用户全部用不了。也不建议另建名单：同一部手机要允许两次、撤销两次，容易漏掉一处。做这一步时，电脑没有打开远程访问的用户仍要能用助理，所以名单要能单独于「远程工作台」开关使用。

## 10. 打开总开关之前

`mobile.relay.workbench-enabled` 云端和电脑各有一个，默认都关。按这个次序：

1. **先更新云端，再打开开关。** 新电脑配旧云端时，发消息没有限次。
2. 云端 nginx 先加 `/api/mobile/workbench/` 那一段，关掉请求和响应缓冲。
3. 云端开着、电脑是旧版：各端看到 `UPDATE_REQUIRED`，不会执行任何事。
4. 电脑退回 0.98.1 或更早：没写完和没开始的远程消息留在原处，旧版不会执行；升回来以后，没开始的在那段对话下一次有回答时接着处理，没写完的由电脑问要不要继续。
5. 还没做的：端到端加密、单独撤销设备时停掉它发起的回答。

## 11. 以后

下面三件留到和端到端加密一起做，协议名换成 v2，已允许的设备要重新核对一次：

- 电脑自己的钥匙，连同它的公钥一起算进核对码，设备从此认得是哪一台电脑。
- 电脑的回答带签名，云端不能再伪造内容或「已允许」。
- 账户编号算进核对码，两端对「这是谁的账户」也一起核对。
