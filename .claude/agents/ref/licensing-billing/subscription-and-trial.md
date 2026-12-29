# licensing-billing / Pro 订阅、充值分账与试用

从 `.claude/agents/licensing-billing.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## Pro 订阅与充值分账（dev-board#1187，2026-10-11）

官网仍是余额与权益权威源，149 元购买一次 30 天，不自动续费。订阅服务额度和充值 Credits 分账；2026-10-11 用户追加要求按 ¥149 对应 745 Credits 同步更新周/月限额，当前采用 745 Credits / 30 天、200 Credits / 7 天（周 200 沿用此前对应方案；尚未部署）。周/月窗口从订阅周期开始时刻计算。官网 `subscription` 快照由账户余额和平台用量接口透传，桌面 AdminPane 展示两层额度、重置时间及充值余额续用开关状态；开关在官网账户页修改。

`EntitlementService` 缓存逐项到期时间与账户指纹，离线宽限不能延长订阅权益，单独购买的永久权益仍保留（`clipboard.unlimited` / `stage.unlimited` 仍会从官网同步下来，但 dev-board#2827 起桌面端不再用它们限制任何功能）。Pro 派生 `plan.pro`、`clipboard.unlimited`、`stage.unlimited`、`cloud.storage.3gb`；旧缓存的 Pro 无到期时间时须刷新。

`CloudStorageQuotaService` 通过当前云用户的 MobileBilling 绑定查询权益，不能借机器管理员账户。官方 cloud profile 开启普通项目写入配额校验；desktop/self-host 默认关闭。Pro 为 3GiB 持久空间，免费账户无持久空间；到期已有文件仍能读、删（含手机备份，读写分别用 `canReadBackups` / `requireBackupWrite`，dev-board#2265）。云写入以所属用户行锁串行计量，复制、编辑、AI 产物和模板都计入；优先核算实际磁盘字节，回收站中仍在磁盘上的文件继续占用。所有账户临时中转池为 200MiB，同时包含手机上传及桌面取件暂存，ACK 后释放，不是每月流量。

验证入口：`EntitlementServiceTest`、`HttpMobileBillingClientTest`、`CloudStorageQuotaServiceTest`、`ProjectFileServiceCloudQuotaTest`、`MobileRelayStoreServiceTest`、`MobileTransferServiceTest`；官网独立空目录脚本 `verify-subscription-allowance.mts`。跨仓细节及经营测算见 `docs/handoffs/2026-10-11-subscription-project-unification.md`。合并不等于部署。

## 试用缓存与回合归属（dev-board#1166，2026-10-10）

`GET /api/trial/balance` 以账户站 `/api/account/trial` 为权威；断网时只展示本机 `trial_balance.account_fingerprint` 与当前账户一致的已确认缓存。无行、旧版无归属行、另一账户行均返回未知，不推定 14 天 / 80 次；官网明确未发放时清掉同账户旧行。归属与完整 `account_snapshot` 两列可空，由既有 Hibernate update 升级；离线保留官网回包，不按本机时间重算状态或剩余天数。前端不把 null 当成 0。

`AgentOrchestrator` 在回合开始时记录账户指纹，`TrialTurnMeter` 收尾及 `AccountService.reportTrialTurn` 发送前校验归属；发送与 connect/disconnect 使用同一锁，队列中的旧账户回合不得用新账户凭据上报。切账户时保守少计，不在本机扣次。查询复用 `MachineAccountGuard`，server 普通租户不可读机器余额；回合上报仅 `security.local-mode=true` 启用，server 未接 per-user 试用契约前不借机器管理员账户计次。官网 `app/api/account/trial/{route.ts,turns/route.ts}` 已实现 GET 与 POST；本仓旧说明中的“待实现”不是部署状态证据。验证为本地桩与单测，不代表生产账户端到端计费已验证。

## Apple subscription review capability (dev-board#1671)

The mobile capability endpoint passes the authenticated user through the existing read-only account resolution to the website. It never accepts a client-supplied account ID or creates an account; an unconnected user gets only the public production capability. This permits account-scoped review availability without changing the production sales flag. Sandbox receipt and ledger isolation remains website-owned; this identity plumbing alone does not validate a purchase.
