# licensing-billing / Entitlement、本地额度与广场付费项

从 `.claude/agents/licensing-billing.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 关键文件地图（节选）

**Entitlement 框架（PR-B）**
- `backend/src/main/java/com/checkba/service/entitlement/EntitlementService.java` — **`isEnabled(feature)` 是唯一出口**。
  来源并集 = 本地票据（LicenseService 解锁 → `app.unlocked`）∪ 账户同步（缓存 `~/.aiworkdeck/entitlements.json`）。
  地雷：启动刷新挂在 `ApplicationReadyEvent`，**不许改回 `@PostConstruct`**。容器建 bean 期间起的后台线程一旦碰到懒初始化的 bean
  （401 文案经 `LangText` 读系统设置 → LAZY 引导的仓库），会与主线程在 Spring 6.2 单例锁上死锁，登录过期的用户启动卡死（dev-board#2535）。
  其他启动期后台线程同理：要碰 bean 就等 ready。已知例外：`LicenseService.reverifyOnStartup`、`NativePackService.onStartup` 仍在 `@PostConstruct` 起线程，
  目前只用 HTTP/文件/已建好的 bean，改它们时若要碰设置或仓库，先挪到 ready。回归 `EntitlementStartupDeadlockTest`。
- `service/entitlement/FeatureCatalog.java` — 中央功能目录，桌面端唯一的 feature 名字来源。
- `backend/src/main/java/com/checkba/controller/EntitlementController.java` — `GET /api/entitlements`（`?refresh=true` 显式同步刷新），**要求登录**。
- 前端：`frontend/src/composables/useEntitlement.js`（模块级单例 + 在途去重）、`components/UnlockHint.vue`（统一解锁引导）。

**本地 SKU 的额度执行（PR-C，实现细节见 ref/utility-tools/clipboard.md、staging-and-storage.md）**
- `backend/src/main/java/com/checkba/service/ClipboardService.java` — 剪贴板查询侧过滤（`FREE_MAX_ITEMS=20` / `FREE_RETENTION_DAYS=3`）。
- `backend/src/main/java/com/checkba/service/quota/StageQuotaService.java` — 缓存区移入时拦截（`FREE_MAX_FILES=20` / `FREE_MAX_BYTES=500MB`）。
- `backend/src/main/java/com/checkba/exception/StageQuotaExceededException.java` + `GlobalExceptionHandler`（code=4003 + feature + usage）。
- `backend/src/main/java/com/checkba/service/storage/StorageLocationService.java` + `controller/StorageLocationController.java` — 自选存储位置（需 `stage.unlimited`；GET 与 reset 不设权益闸）。

**广场付费项（PR-D，链路见 plugin-marketplace.md）**
- `backend/src/main/java/com/checkba/service/market/MarketPurchaseGate.java` — Skill 与插件两条安装链路共用的付费判定单一出口。
- `service/market/RegistryReply.java` — `httpGet(url, bearer)` 缝的返回值（状态码交调用方判，402 不在缝里抛）。
- 前端 `frontend/src/utils/marketPricing.js` — 价格展示与状态判定的唯一出口。

## 核心契约（节选）

**SKU 解锁的前端刷新契约（dev-board#201，2026-08-27）**：`UnlockHint` 购买成功
（含 already_owned）后除 `awd:wallet-refresh` 外还广播 **`awd:entitlements-changed`**
（payload `{skuId}`）。被额度挡内容的面板必须订它重拉列表——`hiddenCount`/`limited`
都是后端算的，只刷权益单例不重拉列表，横幅会停在购买前的旧值（剪贴板与暂存区
都踩过）。现有订阅方：`ClipboardPanel`（refresh）、project-overview（loadStagingUsage）。

### Entitlement 命名空间

| 形式 | 例 | 谁定义 |
|---|---|---|
| 本地功能键 | `app.unlocked`、`clipboard.unlimited`、`stage.unlimited`、`plan.pro`（预留） | `FeatureCatalog` 常量 |
| 付费 Skill | `skill:<id>` | `MarketPurchaseGate.skillFeature` |
| 付费插件 | `plugin:<id>` | `MarketPurchaseGate.pluginFeature` |

三者在官网 `/api/account/entitlements` 的同一个列表里。**新增 SKU 要改三处**：桌面 `FeatureCatalog`、
前端 `useEntitlement.js` 的 `FEATURES`、官网的权益命名表（官网生成兑换码时按同一张表做白名单校验，对不上就是发出去的码兑不了）。
`skill:` / `plugin:` 只能用 `MarketPurchaseGate` 的两个工厂方法构造，**绝不拿广场条目 id 直接当 feature 查**
（一个 id 叫 `clipboard.unlimited` 的 Skill 就能蹭到本地 SKU 的权益）。

`GET /api/entitlements` 的 `features` 与 `catalog` 是两个不同的问题，不许混：
**`features` 只含已拥有的**（「出现在列表里 = 已拥有」是这个字段名唯一自然的读法，
前端 `useEntitlement` 就是这么用的），`catalog` 才是目录全集带 `enabled` 标志。

账户型权益的失效有两条互不替代的路：**联系不上官网** → 30 天宽限，超期整体回落「未拥有」
（不是「保持拥有」，否则永久离线 = 永久买断）；**官网明确拒绝（401/403 = Key 已吊销）** → 立刻清缓存，
不吃宽限（拿宽限兜吊销等于用户止损后付费功能还能再用一个月）。缓存另外只在账户仍连接时生效——
删掉 `account.json` 权益一起失效，避免「手写一份缓存」变成免费解锁。

## 已知地雷（节选）

6. **权益失效不等于把人锁在外面**。`StorageLocationService.applyOnStartup` 是无条件的：Key 被吊销 /
   断开账户 / 离线超宽限之后，数据仍在自选路径上照常读写。所以 `GET /api/storage/location` 与
   `POST /api/storage/location/reset`（恢复默认，只换指针不搬不删）**不设权益闸**，付费闸只留在
   「改到新的自选位置」这一个动作上。设置页整块也不按权益隐藏，未解锁时显示 `UnlockHint` 与只读路径。
11. **广场付费项的价格必须服务端自查**，不信前端传来的 `priceCents`（等于让客户端决定闸门何时生效）。
    价格没查到时本机有 Key 就照带 Bearer（分不清「真免费」与「付费但价格没查到」，不带的话后者官网必 402，
    真已购用户会被反过来指控没付费）。`normalizePrice` 有 ¥100,000 上限——官网写超 int 范围的值会被截断成
    1215752191，原样展示就是 ¥12,157,521.91 的假价。
