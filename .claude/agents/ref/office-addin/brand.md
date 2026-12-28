# office-addin / 品牌

从 `.claude/agents/office-addin.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 品牌（dev-board#2616）

产品名、公司、加载项 id、后端与官网地址、图标都来自品牌目录（`brand/README.md`，`AWD_BRAND_DIR` 选品牌）。页面代码从 `taskpane/lib/brand.js` 取
（它读 `#brand`：构建时由 `brand/tools/vite-plugin-brand.mjs` 提供，纯 Node 测试与脚本走 `office-addin/brand.mjs`）；文案写 `[[brand]]`、`[[company]]`、
`[[desktop.port]]`，`i18n.js` 载入字典时替换。`manifest.xml` 与 `wps/*.xml` 是模板，只能用 `build-manifest.mjs` / `build-wps.mjs` 的产物。
`vite.config.js` 里品牌工具必须运行时载入：静态 import 会被 Vite 打进配置包，报 `Dynamic require of "node:fs"`。
改动后除 `npm test` 外，用 `acme` 与 `onesite`（单站点、两种语言、没有源码地址）各构建一次，再跑 `brand/tools/check-output.mjs`。
