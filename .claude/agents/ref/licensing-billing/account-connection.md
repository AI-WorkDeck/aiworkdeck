# licensing-billing / 账户连接、失效恢复与换账户

从 `.claude/agents/licensing-billing.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 已确认的账户失效与本机会话恢复（dev-board#1623，2026-10-29）

`account.json` 有 Key 不等于登录仍有效。`AccountService` 当前账户请求及 `PlatformGatewayClient`
收到明确凭据拒绝后持久化 `authExpired:true`，`status/balance/trial` 回 `connected:false`，有效 Key、
账户 ID、展示名、指纹出口均停止使用该身份。网络失败、团队角色不足、候选 Key/错误密码不作失效处理。
请求先取连接代次再读 Key，拒绝时同时比较代次与 Key；成功 connect 清失效标志及旧缓存，旧请求
不能覆盖新登录（含同 Key 重新验证）。原本 `refreshQuietly` 吞异常后仍报告 connected 的路径已修。

桌面前端只凭后端 `authExpired` 判官网账户失效，广播同一 `awd:account-changed`，头像立即改为
持续可见的过期登录入口，首次发现就地弹登录框；取消不恢复头像，后台状态不反复弹框，成功登录才恢复。
启动工作台显式查 `getAccountStatus`，不把授权票据当登录；账户缓存与页面刷新均防旧回包覆盖新登录。
供应商 runtime key 的 `UNAUTHORIZED` 先复核账户，不能直接判官网 Key 已撤销。

`4010` / HTTP 401 是另一层本机会话：仅对当前本机 API、同一会话快照、默认认证头，清掉旧 Session
后重试一次。无会话仍失败则显示可重试/关闭的工作区恢复对话框，关闭后自动提示冷却60秒；不放宽后端
设备令牌优先级，不清官网账户、不跳页，换身份后的旧请求也不能重放。网络错误和一般403不重试。
转写后台提交/轮询拒绝可只落字符串，甚至继续 TRANSCRIBING；因此共用 `getMeetingRecording` 在
TRANSCRIBING/FAILED 时异步复核账户，覆盖内置面板、播放器和 voice 插件宿主桥，不重交付费转写。

验证：`AccountSessionExpiryTest` 与账户/网关/转写7类144项；前端 `tests/account/*.test.mjs`、
`tests/project-home/*.test.mjs`、`tests/messages/*.test.mjs`；`tests/account/session-expiry-ui.mjs`
使用实际工作台、请求拦截器和登录卡及合成API，覆盖旧会话恢复、转写两个状态、取消、错误密码及重登。
源码和合成API验证不等于Mac mini本次故障日志或正式客户端验收；未核实该机器为何收到首次拒绝。

## 设置账户状态（dev-board#1415，2026-10-21）

设置页模型目录（dev-board#1647）：`loadModelCatalog` 保留 `accountPrompt:false`，后台失败只在当前面板内显示提示。切换文档会卸载 `AdminPane`，vue-i18n 的卸载钩子会删除实例 `$t`／`$i18n`；所以 `beforeUnmount` 标记目录请求已失效，迟到的成功与失败均不得更新状态或再取翻译，也不再发起新目录请求。不能仅提前捕获 `$t` 函数，或吞掉全局异常来规避。`tests/account/admin-catalog-lifecycle.test.mjs` 挂真实 Vue／vue-i18n 生命周期并调用原方法，覆盖迟到成功、迟到失败与正常失败后刷新；正式安装包的验证另记。

`AdminPane` 的账户状态区分 loading / ready / error：只有成功取得明确的 `connected:false` 才显示登录入口；请求失败保留已确认身份并给重试，不当作退出登录。并发状态请求按代次接收，旧未连接回包不能盖过登录后的新状态。账户/钱包块必须显式按 connected 显示，不能用紧跟手机同步 `v-if=isDesktop` 的 `v-else`（这会在桌面隐藏整个账户块）。
验证：`tests/account/admin-account-state.test.mjs` 真模板 SSR 与加载方法；`admin-account-ui.mjs` 实际设置路由、合成 API 的初始等待/连接/账户事件失败/重试/退出。用户截图发生时的请求失败原因无法仅凭截图还原；模板错误与失败误判路径各自有回归，不混为一个根因。

## 关键文件地图（节选）

**账户连接（PR-B）**
- `backend/src/main/java/com/checkba/service/account/AccountService.java` — 与官网账户的唯一连接方式是 `awdk_` Key。
  `~/.aiworkdeck/account.json`（0600，字段 `key/username/accountId/displayName/connectedAt/lastSyncAt`）；
  `connect/disconnect/status/fetchProfile/fetchEntitlements/fetchLedger/fetchAiUsage/fetchAiKey/currentKeyOrNull`，
  以及个人档案那一组 `profileIdentity/updateDisplayName/uploadAvatar/deleteAvatar`（见下方「身份展示」一节）。
- `service/account/AccountTransport.java` + `HttpAccountTransport.java` — 出站 HTTP 缝（单测打桩不依赖网络）；固定 HTTP/1.1。
- `POST /api/account/ai-key` 是账户请求里唯一不按 5 秒超时的：`HttpAccountTransport.AI_KEY_TIMEOUT`=15 秒（官网重启后首次拉平台模型目录冷启动约 5.7 秒；5 秒会让新用户首次登录落成「额度尚未就绪」，而桥接登录的 `tryProvision` 只记日志不重试，用户只有这一次机会）。`AccountService.fetchAiKeyWith` 遇网络失败再重试一次（幂等端点，仅一次）。回归：`HttpAccountTransportColdStartTest`、`AccountServiceTest.aiKey*Retr*`。
  `sendMultipart(method,url,bearer,Multipart)` 是头像上传那条路，**默认实现直接抛**——
  给个默认返回值会让「桩根本没接这条路」在测试里表现成一次成功的上传。
- `service/account/AccountEndpoint.java` — 授权服务器地址的协议校验（https，回环 http 例外），`LicenseService` 与 `AccountService` 共用。
- `service/account/AccountException.java` — `Kind`：NETWORK / UNAUTHORIZED / CONFLICT / NOT_CONNECTED / MALFORMED。
- 团队端点（精确 `/api/account/team` 或其子路径）的 HTTP 403 + `forbidden` 是角色权限拒绝，归 REJECTED，保留有效会话；401、invalid_key、key_revoked 与其他账户端点的 forbidden 仍走原凭据失败分类。护栏 `AccountTeamPermissionTest`（dev-board#1252/#1296），不能全局放宽 403。
- `backend/src/main/java/com/checkba/controller/AccountController.java` — `/api/account/{status,connect,disconnect,usage}`
  以及个人档案 `/api/account/profile`（GET/PUT）与 `/api/account/avatar`（POST multipart/DELETE）。
- `service/account/AccountSwitchCleanup.java` — **换账户后作废动作的唯一出口**（`afterConnect` / `afterDisconnect`）：
  权益缓存 + 平台 AI 密钥缓存 + 余额判定 + 用量基线四样一起清；disconnect 在团队服务器上还要
  `demotePlatformProvider()`，单机版不降级（2026-09-29，见地雷 8）。
  连接账户有**三个**入口（设置页粘 Key `AccountController.connect`、登录弹层 `AccountController.login`、
  解锁页粘 `awdk_` 的 `LicenseController.activate`），动作抄多份必然漏（见地雷 22）。新增连接路径时接这里。
  登录后置（2026-09-29，dev-board#1046）又加两件：`afterConnect()` 返回「这次是不是换了一个账户」
  （`SystemSetting` 键 `account.lastAccountId`，见核心契约「换账户提示」），`afterDisconnect()` 调
  `AccountIdentitySync.resetToLocal()` 把本机用户行回退成哨兵名「本机用户」、清头像。
- `service/account/AccountRequired.java` — **「需要账户」4011 信封的唯一定义**（`CODE` / `REASON_*` /
  `exception(reason, msg)` / `envelope(...)`），见核心契约「4011 account_required」。
- **`currentKeyOrNull()` 的消费方现在有三处，不再是「只有广场付费项下载」**（dev-board#439）：广场付费项下载（`Authorization: Bearer awdk_` 直发官网）、`MobileRelayClientService` 的手机中转桥接、`com.checkba.version.OfficialCloudService` 的官方团队案件库桥接。后两者形状完全相同——拿 Key POST `{base}/api/auth/awdk-login` 换一枚 awdt_ 长期设备令牌存在本机，用 `accountFingerprintOrNull()` 判「还是不是同一个账户」，换了人就重桥。新增第四条这类通道时照抄这个形状，别自己发明一套令牌缓存。
- `AccountService.accountFingerprintOrNull()` — 账户指纹（Key 的 SHA-256 前 12 位）的**唯一定义**。
  机器级缓存都是账户级内容，换账号必须作废；指纹单向、可比对可进日志，不受「别把 Key 拿出去传」的限制。
- 前端：`frontend/src/pages/admin/admin.vue` 的「账户与余额」分区（连接/断开、余额、AI 额度、最近用量、
  本机工作区切换；文件缓存区存储位置、版本记录占用与重复占用空间已移至系统组独立「存储空间」分区 `nav=storage`，dev-board#3061）；顶栏 chip 在 `project-overview.vue`（已连接账户优先于试用版标识）。

### 换账户提示与断开回退（2026-09-29，dev-board#1046，设计 §5.5）

- **`previousAccountDiffers:true`**：`/api/account/connect`、`/api/account/login`、`/api/license/activate`（粘
  `awdk_`）的回包在「这台电脑此前连过另一个账户」时带这个键，一次性（记录随即改成新账户，同一账户再登录不再带）；
  没换人时**不带这个键**，回包形状与改造前一致。判据是官网稳定 `accountId`，落 `SystemSetting`
  `account.lastAccountId`（与 `local.identity.selectedUserId` 同库同生死）；**不用 `accountFingerprintOrNull()`**——
  那是 Key 的摘要，每次验证码登录官网都签发新 Key，同一个人重新登录就会被误判成换了人。断开账户时不清这条记录。
  官网没给 accountId 时不猜、不提示、不覆盖。前端（登录弹层、设置页粘 Key）据此弹一次「本机项目属于这台电脑，
  不随账户走」的说明（维护者拍板），不阻塞。
- **断开后本机行回退**：`AccountIdentitySync.resetToLocal()`（由 `AccountSwitchCleanup.afterDisconnect()` 调）把
  本机用户行 `displayName` 写回中文哨兵「本机用户」、清头像；纯本地、不发 `DisplayNameSynced`、非 local-mode 短路。
- **`/api/account/login` 成功后立即 `identitySync.refreshQuietly()`**（与 `/connect` 对齐），不等下一次 status。

### 账户 Key（awdk_）

`awdk_` + 43 字符 base64url。官网只存 SHA-256 哈希，明文只在生成时显示一次，每账户最多 3 把，可随时吊销。
桌面端把它落在 `account.json`，**绝不回给前端**——`AccountService.status()` 只暴露 `keyMasked`
（`awdk_****` + 末 4 位）。需要自行向官网发鉴权请求的服务（当前只有广场付费项下载）走 `currentKeyOrNull()`，
其余一律走 `fetchXxx` 方法。

## 已知地雷（节选）

9. **凭据类 JSON 一律用 `AccountService.stateMapper()`**。Jackson 默认开着 `INCLUDE_SOURCE_IN_LOCATION`，
   解析失败时异常 message 带原文片段，而这些文件里都是明文密钥、解析失败点普遍 `log.warn(..., e.getMessage())`——
   一次半截写入就能把 0600 的密钥复制进 0644 的日志。落盘后统一 `restrictPermissions()` 收敛到 0600（Windows 静默跳过）。
10. **本地起官网联调要走回环 http**。`AccountEndpoint.requireSecure` 强制 https 但放行回环
    （`localhost` / `127.0.0.0/8` / `::1`），主机判据用 IPv4 字面量正则而非前缀——`startsWith("127.")`
    会放行 `127.0.0.1.evil.com`。另外 `HttpAccountTransport` 固定 HTTP/1.1：JDK HttpClient 默认 HTTP_2，
    对明文地址先发 h2c 升级，Next 开发服务器收到后不回字节，上层只看到「无法连接服务器」。

- **官网维护不是登录失效（dev-board#3198）**：官网答维护用的 503 时抛 `AccountException.serverDown`，信封带 `reason:"maintenance"`，保留连接与凭证；只有 401 才按失效处理。规则见 `.claude/agents/ref/eng-infra/server-maintenance.md`。
