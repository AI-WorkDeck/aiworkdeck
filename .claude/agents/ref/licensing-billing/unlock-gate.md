# licensing-billing / 解锁门、试用码与必须账户登录

从 `.claude/agents/licensing-billing.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 关键文件地图

**解锁门（PR-A）**
- `backend/src/main/java/com/checkba/service/LicenseService.java` — 授权状态机与落盘。两条解锁路
  （试用码离线验签 / 账户 Key 在线校验）、`~/.aiworkdeck/license.json`（0600）、30 天离线宽限、
  启动期机会性复验（`reverifyOnStartup`，后台线程，失败静默）。
  **2026-08-18 起官方版关掉试用码那条路**（`security.license.trial-code.enabled`），
  只剩账户凭据；存量票据有过渡期。见下方「必须账户登录」一节。
- `backend/src/main/java/com/checkba/service/TrialCodeVerifier.java` — 试用码纯函数验签（无 Spring 依赖）。
- `backend/src/main/resources/license/trial-public-key.pem` — 内置 Ed25519 公钥
  （**与插件 registry 签名是两套独立密钥对**，别混用）。
- `backend/src/main/java/com/checkba/controller/LicenseController.java` — `/api/license/{status,activate,deactivate}`，
  **匿名端点**（解锁前没有身份可言）。activate 里粘 `awdk_` 会顺带 `AccountService.connect()` 一步到位；
  连接失败不回滚解锁但**必须可见**：响应附 `accountConnected` / `accountNotice`，unlock 页弹提示（2026-08）。
  `status` 除 LicenseService 的 `{unlocked,mode,plan}` 外另附**展示口径** `accountConnected` + `edition`（paid|trial|none，
  `resolveEdition`：账户已连或 mode=account → paid）——授权票据与账户连接是两条独立状态，先试用码解锁、后连账户的用户
  mode 永远停在 trial，界面判「试用版/正式版」**一律读 edition 不读 mode**（userprofile 授权行、顶栏 chip 已改）。
  组合是只读的，**绝不回写 license.json**（改写会抹掉试用码票据，断开账户即掉回未解锁）；
  非 local-mode 不查 AccountService（机器级状态 + 本端点匿名，照查等于泄露给匿名请求），edition 恒 paid。
- 前端：`frontend/src/pages/launch/launch.vue`（启动分流页）、`pages/unlock/unlock.vue`（解锁页，
  左栏品牌展示复用 `components/BrandShowcase.vue`）、`pages/identity/identity.vue`（本机工作区选择页）。
  **2026-09-29 起登录卡抽成 `components/account/AccountLoginDialog.vue`**（`variant="dialog"` 是就地登录弹层，
  `variant="page"` 是 unlock.vue 这个薄壳页的卡片）；组件挂在页面树之外时 uni 的 button/input/image 不存在，
  所以一律 div/span/img + `<component :is="'input'">`，输入框 `:value`+`@input`（v-model 在 `<component :is>` 上
  会编译成组件 v-model）。组件本身不跳页，成功 emit('success')，薄壳页自己回 launch。

### 试用码格式与验签

`AWD-T-` + RFC4648 大写 base32（无 padding；连字符只作分组，解析时连同空白一起剥掉，大小写不敏感）。
解码后**恰为 70 字节** = `payload(6B)` + `Ed25519 签名(64B，对 payload 签)`；
`payload = [0x01 版本, 0x01 类型 trial, iat_u32_BE 签发秒级时间戳]`。
公钥内置于 backend resources，**离线验签，解锁全程不联网**。
验签只校验签名与结构，**不校验 iat 过期**——码本身永久有效。

**2026-08-18 起官方发布版不再受理试用码**（见下节「必须账户登录」）：README 里那枚公开码已撤下，
解锁页的「获取试用码」外链随 `trialCodeEnabled=false` 一并隐藏（原先指向 README 锚点，
撤码等于弄坏那个按钮，两件事必须同一个 PR 做完）。
验签实现（`TrialCodeVerifier`）与签发脚本（官网仓 PR-W4）都原样保留，改格式仍要两仓同步。

### 解锁状态与宽限

| 模式 | 判定 | 宽限 |
|---|---|---|
| `trial`（`trialCodeEnabled=true`） | 离线验签通过即解锁，无到期 | 不需要（本就离线） |
| `trial`（`trialCodeEnabled=false`） | **存量票据**：`legacy-grace-until` 未到即解锁 | 到期整体回落 `unlocked:false`；期内带 `graceKind=legacyTrial` + `daysRemaining` |
| `account` | `POST {base}/api/license/verify-key` 回 `valid:true` 即解锁 | 30 天未联网复验则 `unlocked:false`，提示联网重验；剩 ≤7 天带 `graceKind=offlineReverify` + `daysRemaining` |
| 非 local-mode | 团队服务器部署**不设解锁门** | `status()` 恒 `{unlocked:true, mode:"account", plan:"paid"}`，不带上面三个字段 |

### 必须账户登录（2026-08-18；2026-09-29 起启动不设门，见规则 1）

官方发布的桌面版把试用码这条解锁路关掉，解锁门只接受账户凭据（手机号/邮箱登录，或手工粘 `awdk_` Key）。
**2026-09-29 登录后置之后「解锁门」不再拦启动**（launch 分流不读 `unlocked`），本节的票据与宽限规则仍决定
`/api/license/status` 的形状与账户入口的提醒行，但不再决定用户能不能进工作台。
配置项在 `application-desktop.yml`：

```yaml
security.license.trial-code.enabled: false            # 代码里的默认值仍是 true
security.license.trial-code.legacy-grace-until: "2026-09-30"
```

四条硬规则：

1. **闸是默认值不是 DRM。** 商业版 / 私有部署 / 自行构建改回 `true` 即完全恢复，刻意不做防篡改。
   **2026-09-29 起（登录后置，dev-board#1046/#1047）启动不设门**：launch 不读 `unlocked`，不登录也能打开和使用
   应用；AI / 广场付费 / 团队 / 手机同步看的是账户连接（4011），试用码代替不了。这个开关因此只剩两层作用：
   登录框（`AccountLoginDialog`）是否提供「试用码 / 账户 Key」输入、存量 `mode=trial` 票据是否走过渡期。
   README 里原来「自行构建改一行恢复离线试用」那一节已删并写明原因（门都没了，不存在「不给钥匙」）。
2. **不要改用 `security.local-mode: false` 来达成同一目的。** 那一位是「这是单机桌面版」的判别位，
   翻它会连带关掉解锁门本身、免费额度、平台 AI 通道、本机设备令牌与切站能力，并让
   `/api/account/login` 自己锁死（走 `MachineAccountGuard`，非 local-mode 要求先有 session）。
   完整论证见 `docs/superpowers/specs/2026-08-18-desktop-account-required-design.md` §1。
3. **`legacy-grace-until` 留空或格式非法一律按已到期处理**，硬期限当天也算到期。安全侧默认：
   配错一个日期不会变成永久宽限。
4. **`daysRemaining` / `graceKind` 只在需要提醒时下发**，不需要时 `status()` 的形状与过去一模一样。
   顶栏右上角账户入口下拉里的提醒行（`AccountEntry` 的 `noticeText`，宿主 `project-overview.vue` 的
   `accountNoticeText`；2026-09-29 前是顶栏 `.trial-chip.grace-chip`，dev-board#1047 并进下拉，入口位置见 dev-board#1062）与 unlock 页都只读
   这两个字段，不自己算日期。

**app-e2e 的连带约束**：发版默认值下全新 `user.home` 起来的后端是 `mode=none`，套件没有任何办法
解锁它。冷启动跑法要往隔离 `user.home` 播一份存量 `mode=trial` 票据作起点（真实存在的过渡期状态），
**不要改用 `trial-code.enabled=true`**——那会让发版默认值反而没人测。配方在 `run.mjs` 头部。

在线校验的状态码分类是**跨两个服务共用的一条判据**（`LicenseService.callVerifyKey` 与 `AccountService.handle`）：
4xx = 明确拒绝（清除本地授权 / UNAUTHORIZED），**5xx 与超时 = 不可达**（保留授权，走宽限）。
服务器故障不等于凭据失效——反过来判会让用户一断网就掉线。
