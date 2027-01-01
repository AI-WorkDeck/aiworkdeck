# licensing-billing / 应用里的价格、付费前确认与文案

从 `.claude/agents/licensing-billing.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 应用里的价格与文案（dev-board#2827，2026-12-26）

业主口径：只卖「充值」和「Pro」；剪贴板、暂存区、自选存储位置对所有人免费不限量（含未登录）；不再发新试用，已有的用完为止。

- **应用里不写死任何价格**。唯一算法在 `frontend/src/utils/prices.js`（与官网价格页同一套取整），数字来自 `GET /api/gateway/pricing`
  的 `services[]` 与可选的 `offers`（`contractReviewCents`、`pro.monthlyLimitCents`、`pro.weeklyLimitCents`、`pro.cloudStorageBytes`），
  Pro 价格来自 `subscription.introOffer`。官网没回答、字段缺失或 ≤0，就少一行，绝不显示旧数或 0。
- **每周上限不是每个站点都有**（dev-board#2991）：国际站 Pro 每 30 天 20 Credits，没有每周上限，官网把 `weeklyLimitCents` 写成与每 30 天的数相同。
  `hasWeeklyLimit(monthly, weekly)` 判断：周上限 ≥ 月额度就不提「每周」，用 `prices.aiUseNoWeek`，设置页也不显示那一行。改价前买的人仍带旧的周上限，照旧显示。
- **首次价与标准价永远一起出现**（「前 3 次 ¥9.9，之后 ¥149」）；首次价用完的人只看到标准价。
- **金额按站点写 ¥ / $**，前端 `currencySymbol(site)`，后端 `SiteProfile.currencySymbol()`；站点未知时不写金额。
  界面上不出现 Credits / 积分 / 额度（包晴天积分除外），护栏 `frontend/tests/account/money-words.test.mjs`。
- **花钱前先给价格、点「继续」才调用**（法规检索 / 企业信息 / 扫描识别）。每个付款账户在每个站点对每项只问一次，记在系统设置 `price.agreed.<site>:<accountId>.<service>`；换回原账户不用再问，只按站点记的旧记录不沿用。
  规则只在后端 `service/platform/PaidServicePrices.java` 一处：哪项从余额扣（用户接了自己的密钥、没连账户的不问）、现在什么价。
  对话与 Word / WPS 窗格由 `AgentOrchestrator.priceGate` 出价格卡（见 ref/ai-chat/tool-registry.md）；桌面窗口走 `GET/POST /api/platform-services/price-notice`
  （前端 `utils/priceNotice.js` + `priceNoticeGate.js`）。没人在场的交办运行不出卡、照旧执行。
- **核对过的账户就是付钱的账户**：出价时一并给出 `payer`（`AccountService.payer()`：站点、账户 id、这次连接的 Key 指纹），点「继续」时带回来核对。
  账户或站点变了，旧卡作废：不记同意、不调用，按现在的账户另出一张；拿不到账户 id 就当没同意。
  调用包在 `PaidCallScope.call(payer, …)` 里，`PlatformGatewayClient.requirePayer` 在真正发出前再核对一次，对不上报「账户已变化，请重试」。
  scope 是线程变量，换线程要用 `PaidCallScope.wrap` 或 `PlatformAiUserScope.wrap`；没绑定＝不核对（交办运行、录音转写、聊天里的扫描识别卡），空串＝不许花余额。
- **取不到价就不调用**：先等官网 5 秒，再用同一站点 24 小时内取到过的价（`price.last.<site>`），还没有就写「暂时查不到价格，没有扣费」，
  给「重试」「先不用」。查不到不是免费。官网当次回答里没开放或标价 0 的服务不出卡：没开放的官网会拒绝；开放但标价 0 的照常能用，不扣费。
- **标讯（案源面板）按次付费，不走「每项只问一次」**：价格一直写在按钮旁，点击即同意，请求带 `priceShown` 与 `connectionRevision`，后端 `PlatformGatewayBidLeadAdapter`
  先实时问价再比对，不同就 409 重新给价；付款仍经 `PaidCallScope`（dev-board#2934，细则见 `ref/plugin-system/summit-legal-and-pitch.md`）。
- **晚到的回答不许盖掉新画面**：余额、会员、价格、下单的回应都绑定发起时的站点、`getCloudAccountGeneration()` 和这一次打开
  （两个购买窗口的 `askedNow()`，设置页 `loadWallet` 与工作台余额的 `_walletRequest`），对不上就丢，失败也一样。
  付款二维码也一样：图先放局部变量，每次等待之后都核对还是这次打开、这个账户、这张订单，对了才放上去（`tests/account/qr-late.test.mjs`）。
  缺余额字段写「—」，不写 0.00。测试 `frontend/tests/account/late-answers.test.mjs`。
- **送的额度不能买插件和 Skill（2027-01-05 起）**，但可以付 AI 和按次服务（法规检索、企业信息、扫描识别、语音、传文件）。
  所以网关的 `no_credits` 只说余额不足、去充值，不说送的额度的事。`freeCreditForAiOnly` 与 `topUpCents` 只出现在
  官网 `POST /api/account/purchase` 的回包里；应用不调这个接口，购买在官网页面上完成，由官网自己说明。
