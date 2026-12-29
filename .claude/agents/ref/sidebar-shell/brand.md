# sidebar-shell / 品牌

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 品牌（dev-board#2620，规则见 `brand/README.md`）

产品名、公司、网址、logo、配色、字体、圆角都来自 `brand/<品牌>/`，构建时由 `AWD_BRAND_DIR` 选品牌，默认 `brand/aiworkdeck/`。**前端源码里不许再写产品名、我们的域名或品牌色**，`brand/tools/check-source.mjs` 在 CI 里拦。

- 文案：locale 文件里写 `[[brand]]`、`[[company]]`、`[[support.main]]`、`~/[[data.dir]]`；土耳其语、韩语、德语带词尾的写 `[[brand:acc]]` 等。`brand/tools/vite-plugin-brand.mjs` 在**构建时**换掉，运行时没有这一步；CI 在 Build H5 之后用 `frontend/scripts/check-dist-brand.mjs` 查产物里品牌提供的每种语言（中英文在主包，其余各一个懒加载包）：缺语言、有没换掉的占位符、没有品牌名都算失败；换品牌构建时用同一个 `AWD_BRAND_DIR`。插件没登记进 `vite.config.js` 时，`build:h5` 自己先失败。只要产品名时用 `$t('common.productName')`。
- 代码：从 `src/config/brand.js` 取（源码地址、默认站点、AI 署名、是否有深色……）。它引 `#brand`：Vite 构建由插件给，Node 测试由 `scripts/brand-node.mjs` 给。用裸 Vite 起页面的测试要加 `brand()` 插件。可选项（例如 `source`）可能没有，没有就把整句或整个入口藏掉。
- 图片：`/static/iconmark_v2.png`、`/static/logo_full_v2.png` 不在 `src/static/`，由 `vite.config.js` 里的 `brand({ assets })` 提供。
- 带名称的标志按界面语言和深浅色取图（`utils/brandLogo.js`，来源 `assets.logo.locales` / `lockupOnDark`）；没有深色图时才由 `awd-brand-logo` 反色。
- 品牌的 `pricing.json` 决定某站点卖不卖、套餐名与充值档位，统一经 `utils/offers.js` 取；没写的就不卖也不显示（`requireRecharge` / `requireSubscription` 直接返回）。价格数字来自官网的回答（`utils/prices.js`，见 `ref/licensing-billing/prices.md`），语言包里不写死价格。
- 配色、字体、圆角、附加阴影：改 `brand/aiworkdeck/palette.json` 或 `theme.json`，再跑 `node scripts/generate-tokens.mjs`。
- 插件面板：随包的八个面板和手写面板都不带产品名，宿主在 `init` 的 `context.brand` 里给，面板用 SDK 的 `awd.brandText()`。改了面板用到的文案要 `npm run build:plugins`，产物与检出目录无关。产物也与所选品牌无关（`tests/brand/brand-build-clean.test.mjs` 用另一个品牌构建八个面板，`git status` 必须为空）；合并分支后戳里若多出 `brand/` 文件，重新构建一次即可。页面标题里的产品名由脚本补上，`web/*.html` 里不写占位符，出包检查会拒绝。
- 改完看三个品牌：默认、`brand/fixtures/acme`、`brand/fixtures/onesite`（只有浅色、中英两种语言、单站点、没有源码地址）。
