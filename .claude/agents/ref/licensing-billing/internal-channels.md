# licensing-billing / 窄权限内部口：传输记账与同事名录

从 `.claude/agents/licensing-billing.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 跨设备传输的内部记账口（2026-08-28，dev-board#251）

云后端对已桥接用户没有任何 awdk_（明文不落库），官网也否决过「凭 accountId 换 key」的
S2S 主凭据——跨设备文件传输的扣费因此走**窄权限内部记账口**：官网
`POST /api/internal/transfer`（quote/charge/refund，只能按 accountId 对 transfer/relay
一种计价项扣/退 `service_spend`，金额由服务端按 service_pricing 现算），鉴权 =
env `AWD_TRANSFER_BILLING_SECRET` 恒定时间比较（未配恒 404）+ nginx `^~ /api/internal/`
return 404 兜底，云后端从 127.0.0.1 直连 Next。云侧唯一出口
`service/mobile/TransferBillingClient`（DISABLED/UNAVAILABLE/NO_CREDITS 三 Kind，
失败绝不免费放行）。**没有新增 ledger kind**（service_spend + meta.service=transfer）。
细节见 ref/mobile-sync/file-transfer.md「跨设备文件传输」节与官网仓 DEPLOY.md §7.4。

## 窄权限内部口第三条：同事名录（2026-09-10，dev-board#550 #551）

官网内部口现在有**三条**，形状完全一致（同机 127.0.0.1 直连 Next、头 `X-Internal-Secret`、
各自一把专用密钥、未配置或不匹配一律裸 404、公网 nginx `location ^~ /api/internal/ { return 404; }` 兜底），
**三把密钥互不复用**：

| 口 | 官网 env | 本仓出口 | 本仓属性 | 回什么 |
|---|---|---|---|---|
| `POST /api/internal/transfer` | `AWD_TRANSFER_BILLING_SECRET` | `service/mobile/TransferBillingClient` | `mobile.transfer.billing.*` | 跨设备传输的报价/扣费/退费 |
| `POST /api/internal/account` | `AWD_MOBILE_BILLING_SECRET` | `service/mobile/MobileBillingClient` | `mobile.billing.*` | 手机端账户解析/余额/充值/注销；国内站个人助理的内容检查 `content-check`（不带账户，平台付费）与检查失败时退掉一轮费用的 `waive-turn`（dev-board#3046） |
| `POST /api/internal/collab-directory` | `AWD_COLLAB_DIRECTORY_SECRET` | `service/collab/AccountDirectoryClient` | `collab.directory.*` | 加同事时的账户是否存在 + 展示名/手机号 + 双方团队律所归属 |

第三条**同样不违反**「per-user 平台 AI key」那条裁决（docs/dev-notes/desktop-contract.md）：它回的是名录事实，
**不发任何凭据**——拿到它的答复也换不出任何用户的 key、令牌或会话，泄露的上界是「某个手机号在官网注册过、
展示名是什么、和谁同团队」，而这几样正是发起查询的律师本来就要看到的东西。用途单一、密钥单一，
撤销就是把官网那一个 env 拿掉。案件库侧的消费者是 `CollaboratorAdmission`（见 ref/version-control/official-library.md「加同事」）。
