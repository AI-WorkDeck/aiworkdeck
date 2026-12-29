# licensing-billing / 包晴天与 Circle

从 `.claude/agents/licensing-billing.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## Circle 与包晴天扫码（dev-board#1665/#1671）

国际 Circle 账户可取得本站受限网关通道；国内仍要求百炼。缓存同时核账户指纹、站点与网关 base URL。包晴天扫码入口仅在大陆且 captcha-config 的 bqtScanEnabled 严格为 true 时显示；服务端未配置时正常密码登录仍可用。二维码只含公开 qrid，create 回执的 pollToken 仅留当前会话内存；前端请求本机 X-Bqt-Poll-Token，Java 通过专用登录 GET 的 Authorization Bearer 转发官网。不得把 pollToken 放进 URL 或二维码。网站原子消费扫码会话，确认响应丢失需刷新二维码；前端轮询互斥且丢弃已替换会话回执。

验证：frontend/tests/account/bqt-poll.test.mjs 的缺 proof/串行/迟到结果保护；AccountServiceTest 校验 proof 透传、缺值拒绝。真实上游扫码需原位生产凭据和显式启用后另验。

## 包晴天积分通道（billingLine=bqt）

官网是余额与扣点权威。`/api/account/me` 的 `billingLine`（bqt|circle|standard）与 `bqtMember` 由 `BqtBilling.copyBillingFields` 透传到 `/api/account/balance` 与 `/api/account/usage` 的 platform 段；旧官网缺省记 standard/null，非 bqt 线一律不透 bqtMember。有 bqtMember 时设置页会员卡（`AdminPane` 的 `walletBqtMember`）取代旧 `bqtQingtian` 晴天币块；`isBqtBilling` 隐藏充值按钮、兑换码、Pro 订阅/管理按钮，改显示「请在包晴天 App 充值/续费」；`RechargeDialog` 打开时查一次余额，bqt 线只显示说明、不建单（覆盖 requireRecharge 自动弹层与写作宿主入口）。

错误码 `bqt_member_invalid/ai_closed/insufficient_points/outstanding_debt/unavailable/recharge_via_bqt` 是业务态：`AccountService.handle`/ai-key/purchase 转 REJECTED（或 SkuPurchaseException）+ reason；`PlatformGatewayClient` 在状态码分类前识别（否则 403 会被判 UNAUTHORIZED 并标账户失效），带 `reason` 出信封；`AgentOrchestrator` onError 沿异常链认码后直接终态，不重试、不换模型、不转 no_credits。前端 `utils/bqtBilling.js` 与 `api.js`（内联同一规则，因 request() 被测试按源码注入）按 reason 取 `agentStream.bqt*` 20 语种文案。验证：`AccountServiceTest`、`PlatformGatewayClientTest`、`tests/account/bqt-billing.test.mjs`、`tests/project-home/network-unreachable-notice.test.mjs`。
