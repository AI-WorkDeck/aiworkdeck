# licensing-billing / 品牌目录决定的站点、价格与文案

从 `.claude/agents/licensing-billing.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 品牌

**品牌（dev-board#2616）**：站点地址、注册表公钥、短信签名、发件人名、案件库与插件云主机名都来自品牌目录 `brand/<id>/brand.json`
（规范见 `brand/README.md`），不再写在 Java 或 yml 里。Maven 把目录拷进 `classes/brand/`（`AWD_BRAND_DIR` 选品牌，缺省 `brand/aiworkdeck`；
换品牌或删掉品牌文件不用 `clean`：每次构建先清空 `classes/brand/`，`scripts/tests/brand-backend-build.test.mjs` 守着）。yml 里写 `${brand.sites.cn.hosts.account}`，Java 里用 `com.checkba.brand.BrandConfig`；环境变量仍能覆盖 yml。
品牌缺的值是空，绝不回落到默认品牌的值。测试：`BrandSnapshotTest`（默认品牌逐值不变）、`OtherBrandTest`（`acme` / `onesite` 里没有我们的值）；
单独读 yml 的测试用 `BrandTestSupport.defaultBrandProperties()` 补上 `brand.*`。
**卖什么、卖多少钱来自品牌目录的 `pricing.json`**（按站点；`BrandConfig.sells / sellsCreditIn / price / isLimited`）：没写的不卖——`AccountService`（Pro、充值、解锁、插件通行证）、
`MobileBillingService`（报价、下单、各应用商店档位）和 `MarketPurchaseGate`（付费项不列出、不能装）都在本机拒绝，不联系官网；查单与确认不拦，钱已经付过。
应用不再限制剪贴板与暂存区（dev-board#2827），`unlocks` 只是官网按次出售的价格；默认品牌缺 `pricing.json` 或缺解锁价时仍拒绝启动。界面上的价格数字一律来自官网的回答（`prices.md`），品牌只决定卖不卖、套餐名与充值档位。是不是默认品牌由构建按所选 `brand.json` 的 id 记进 `brand-build.properties`（`src/build/BrandBuild.java`），`BrandConfig` 只有在这条记录与包内 `brand.json` 的 id 一致时才当成别的品牌；类里不许写死我们的品牌 id，否则别的品牌的包过不了 `check-output`。测试 `BrandPricingTest`。
额度用完的提示有两套：站点卖充值时说「充值后重试」，不卖时改说请联系运营方。后端走 `TopUp.text(键, 中, 英)`，第二套 20 语种在 `i18n/no-top-up.json`；加载项用 `sellsTopUp(serverUrl)`。新写这类文案必须两套都有，`BrandTopUpTextTest` 会扫源码。
数据目录名是 `ids.dataDirName`：Spring 里写 `${awd.data-dir}`，Java 里用 `BrandConfig.get().dataDir()`，不要再写 `.aiworkdeck`。
文案里不写产品名、公司名、客服邮箱，写令牌 `[[brand]]`、`[[company]]`、`[[support.main]]`（全表见 `brand/README.md`）：`LangText.branded(...)`（`LangText.of` 不替换：里面常拼着用户数据）、`i18n/*.json`、
`prompts/*.md`、`@Tool` 说明与 `static/` 两个页面会自动替换；只有一种语言的字符串用 `LangText.zh(...)` / `LangText.en(...)` 包一层。

## 账户属于哪个站点

- **一个账户属于哪个站点、随站点走的地址是什么，只在一处回答（dev-board#2616）**：账户地址归哪个站问 `BrandConfig.siteOf`（按品牌站点表里的
  协议+主机+端口精确比对，不按域名的一部分猜；认不出的地址算默认站点）；插件市场、Skill 市场、封禁表、组件源、统计的地址由
  `SiteAddresses.of` 从品牌站点表加运维覆盖算出，启动时与切站后走同一段（`SiteEnvironmentPostProcessor.apply`）。服务在用的时候问
  `SiteProfileService.address` / `packSources`，不要用 `@Value` 在启动时存下来，否则切站后仍是旧站点。
  运维覆盖的结果必须与 0.97.2 一致：`SiteOverridesTest`（录制自 v0.97.2）；切站等于重新启动：`SiteSwitchAddressesTest`。
  账户地址或站点被写死时用户仍可切站（写死的正好是起始站点）：`site.json` 的 `insteadOf` 记下当时写死的值，重启后只要它没变就以用户的
  选择为准，否则写死的优先，与 0.97.2 相同（`SiteSwitchSequencesTest`）。
- **桌面端的账户地址指到品牌不认识的服务器时，其余服务不退回官方地址**（`SiteProfileService.unknownServer`，判据 `BrandConfig.declaredSiteOf` 为空，它认账户地址、官网及其别名、`web.altHosts` 的附加域名和官方云端）：
  手机同步、案件库、反馈上传、使用统计、插件与技能目录、安装包目录及撤销名单，没单独设地址的一律关闭，启动日志每项写一行「没有设置，已关闭」，
  其他功能照常；单独设了的照设的连。只在站点表里改了某站的账户地址时，几个目录算在那台服务器的 `/api/registry` 下。地址为空就是「没有这项服务」，
  新加随站点走的地址时，在 `OwnServices.ALL` 加一项，并让使用处把空地址当作关闭。服务器部署（非 local-mode）不受影响，品牌文件里写明的服务器都算认识。
  守着的测试：`UnknownAccountServerTest`、`SiteOverridesTest`（与 0.97.2 的第二处有意差别）。
