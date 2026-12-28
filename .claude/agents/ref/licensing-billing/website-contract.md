# licensing-billing / 官网 API 契约摘要

从 `.claude/agents/licensing-billing.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

### 官网 API 契约（摘要）

**权威文档是官网仓 `doc/desktop-contract.md`**（人读版）+ `scripts/contract-check.mts`（机器可执行版），
改端点必须同时改那两处。下面只是桌面侧用到的部分，与权威文档冲突时以权威文档为准。

| 端点 | 鉴权 | 桌面调用点 |
|---|---|---|
| `POST /api/license/verify-key` → `{valid, plan}` | 匿名 | `LicenseService.callVerifyKey` |
| `GET /api/account/me` → `{accountId, username, displayName, balanceCents, plan, createdAt, avatarUpdatedAt, displayNameIsDefault}` | Bearer | `connect()` 校验 Key、`fetchProfile()` 取余额、`profileIdentity()` 取身份视图 |
| `PATCH /api/account/profile` `{displayName?, bio?}` → `{displayName, bio}` | Cookie 或 Bearer | `updateDisplayName()`；400 `invalid_display_name` |
| `POST /api/account/avatar` multipart `file` → `{avatarUpdatedAt}` | Cookie 或 Bearer | `uploadAvatar()`；4xx `too_large`/`invalid_image`/`unsupported_format` |
| `DELETE /api/account/avatar` → `{avatarUpdatedAt:null}` | Cookie 或 Bearer | `deleteAvatar()` |
| `GET /api/avatar/{accountId}?v=` | 匿名 | 头像地址由桌面端按 `accountId` + `avatarUpdatedAt` 拼好下发 |
| `GET /api/account/entitlements` → `{entitlements:[{feature, purchasedAt, orderId}]}` | Bearer | `fetchEntitlements()` |
| `GET /api/account/ledger?limit=50` → `{entries:[...]}` | Bearer | `fetchLedger()`，桌面只挑 `kind=ai_alloc` 显示 |
| `GET /api/account/ai-usage`(*) → `{configured, hasKey, limitUsd, usageUsd, remainingUsd, keyMasked}` | Bearer | `fetchAiUsage()` |
| `POST /api/account/ai-key` → `{openrouterKey, limitUsd}`（幂等） | Bearer | `PlatformAiChannel.fetch()`；409 `no_allocation` = 还没分配额度 |
| `GET /api/registry/{skills,plugins}/{id}/bundle`、`/file` | 付费项要 Bearer 且已购，否则 402 | `SkillMarketService` / `PluginMarketService` |

(*) `ai-usage` 是唯一一条**权威文档也没收录**的端点：官网仓的 `doc/desktop-contract.md` 与
`scripts/contract-check.mts` 里都搜不到它，实现只在官网仓 `app/api/account/ai-usage/route.ts`
（那里还多返回 `exchangeRate` / `marginMultiplier` / `disabled` 三个字段；**2026-09 起桌面端读前两个**——`ModelPriceDisplayService` 用它们把模型选择器的价格折成「实付价」，官网新版还会多给 `currency` / `exchangeRateSource` / `exchangeRateUpdatedAt`，缺 `currency` 时按汇率推断币种、判不出就退回美元标价，绝不编造汇率；口径细节见 ref/ai-chat/models-and-providers.md「模型价格显示口径」）。
上表这一行的字段以该 route 为准；官网仓补齐这条端点 + contract-check 之前，改它两侧不会有任何护栏提醒。

三处与总 Spec §9 字面不同、**以实现与官网契约为准**：`verify-key` 的 `plan` 是 `paid|free`（不是 `trial|paid`）；
`ledger` 返回 `{entries:[...]}`（不是裸数组）；`ai-usage` 这个端点总 Spec 里压根没有。
另外 `POST /api/account/redeem`（兑换码 `AWDG-XXXX-XXXX-XXXX`）**官网已实现但桌面端尚未接入**——
桌面解锁门只认 `AWD-T-` 试用码与 `awdk_` 账户 Key，兑换在官网账户页完成后靠权益同步生效。

`ai-usage` 要按「可能不存在」处理：拿不到只降级额度这一段（`quotaAvailable:false`），
余额与账本照常，前端显示「—」而**不能把 0 当成剩余额度**。
