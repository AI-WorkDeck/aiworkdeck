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

`name` 用发送时的原文，不要先清洗；最多 64 个字符。`clientNonce`、`desktopNonce` 32 字节，请求 `nonce` 16 字节，都用安全随机数。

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

有效期 10 分钟。电脑重启或关闭远程访问，等待中的申请清空。同一把钥匙重来，只留最新一条。

**次数上限是安全的一部分。** 摘要在先，只保证每一次的核对码事先猜不准。中转方可以先从浏览器那边得到号码，再对电脑反复发起，直到碰上同一个 6 位数。所以电脑限制 10 分钟 5 次、一天 20 次；一天内碰上的机会约五万分之一，而且主人还要在那一刻点「允许」。代价是：能登录这个账户的人可以把次数用光，使新设备暂时加不进来（已允许的不受影响）；主人关闭再打开远程访问即可清零。次数只记在内存，电脑重启也会清零。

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

`WB_HELLO`（body `{}`）→ `{allowed:true}`，用来判断这台设备是否已允许。

读取用的动作（只读；字段见 `mobile-v1.yaml` 的 `RemoteWorkbenchData`）：

| 动作 | body | 回答 |
|---|---|---|
| `WB_PROJECTS` | `{}` | `projects` |
| `WB_CONVERSATIONS` | `{projectId, cursor?}` | `conversations`、`nextCursor` |
| `WB_HISTORY` | `{projectId, conversationId, before?}` | `messages`、`running`、`nextBefore` |

`projectId` 是整数，其余是字符串。`nextCursor`、`nextBefore` 原样带回去取下一页，为 `null` 就是到头了。项目编号只在那台电脑上有意义，存放时连同电脑编号。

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
| `PAIRING_GONE` / `PAIRING_LIMIT` | 回到申请 / 过一会儿再试 |

撤销从下一个请求起生效。页面空闲时要定期发一个请求（例如 `WB_HELLO`），否则已显示的内容会留到下一次操作。已经在执行的回答由 A4 负责在撤销时停止。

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
