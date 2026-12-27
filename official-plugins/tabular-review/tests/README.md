<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# 表格审阅：测试、截图与真机走查

## 自动测试（JSDOM + 假宿主）

```sh
NODE_PATH=frontend/node_modules node --test official-plugins/tabular-review/tests/*.mjs official-plugins/pitch-materials/tests/*.mjs
cd frontend && npm run check:locales
```

- `web-panel.mjs`：首次设置与运行、重开后续上运行、中断后继续、锁定格不被重跑、改问题标待重跑不清空、没读到与未约定分开、
  筛选排序、导出、旧宿主升级提示、旧版数据迁移、未登录就地登录、原文上下文与「在原文中打开」、键盘、删除列撤销、promptHash 与宿主一致。
- `film-r1.test.mjs`：真机录制第 1 轮的问题（列宽不随答案撑开、整列露出不留半截列 LTR/RTL、只跑一列时的计数、全表合计花费与什么也没做的重读、
  扫描件重读、预估写钱、多行修改框、待确认 / 需核对与空筛选说明、导出的位置 / 换行 / 理由列 / 读不了的原因、20 语种一个名字）。
- `film-r1-host.test.mjs`：宿主录屏第 1 轮的改动（contract-changes 23-28）插件跟上：`value.check` 算需核对、标题行用 `run.tableCost`（老宿主仍用插件的账）、
  重读还是读不了写宿主的 `failureDetail`、另存为存好（`saved:true`）不再提示 / 取消静默、修改过的格子只显示真正的原条款、在原文中打开发整句引文。
- `review-2408.test.mjs`：PR #2408 复核（大表导出取上下文不吃光每分钟文档额度、额度错误不缓存、导出提示位置查了几处、PDF 换行补空格、
  最后一列的表尾空白、取消运行的单价、花费账写失败补记、行首日期不算条款号、运行外的格子不显示排队、不全的合计不叫全表合计）。
- `review-2408-b.test.mjs`：PR #2408 第二轮复核（推断的“是”仍写“是”带需核对、不修改就能确认；在原文中打开遇 occurrence ≥ 2 或“…”拼合引文发定位句；
  重读原因只有 OCR 没开那句按运行语言用宿主的，其余按失败类；`value.check` 的说法按界面语言；插件账上有别的币种时不叫全表合计；各语种模板补充说明 ≤ 1,000 字）。
- `review-2409.test.mjs`：宿主 PR #2409 复核（contract-changes 29-30）：扫描件识别另行计费时，表里有扫描件（读不了或这次开着面板见过）才在花费旁写「不含扫描件识别（另行计费）」，
  宿主不带 `ocr` 时不写；`tableCost.excludedRuns > 0` 时不叫全表合计。
- `film-r2.test.mjs`：真机录制第 2 轮：「加一列」在栏底（#14）、按下保存不夺焦点且重画不换掉修改框（#12）、换筛选后右侧栏跟上（#9）、
  筛选中修改 / 运行不增删行并写「有 N 行有变化」（#13 / #15）、PDF 引文接到句末（#16）、导出菜单的文件与格子单位（#17）、
  导出位置写「第 10.1 条」、表头与列名一致、列宽（#19）、设置页标题与 `extract.estimate`（#4 / #5）、`ui.openSettings`（#7）。
- `review-2414.test.mjs`：PR #2414 复核：筛选中宿主发 `files.changed` 不增删行、不关修改框（#1）；老宿主「打开 OCR 设置」回过 `unknown_method` 记进插件 KV（按 `context.capabilities` 区分），重开面板也不再出现（#2）；
  PDF 原文段落标题不接进正文、前后文不漏到别的条款（#3）；预估只在 `invalid_params` / `permission_denied` 时记成没有（#4）；收起「加一列」焦点回到按钮（#5）；
  花费未知（dev-board#2837）：有一次运行花费未知就不写全表合计、预估没算出来时新宿主不用记下的单价、状态行写无法估算。
- `film-r2-layout.test.mjs`：#14 的真排版检查（无头 Chrome，1440×900 与 1440×700 下整张「加一列」表单不用滚动就看得见）；没设 `CHROME_PATH` 时跳过。
- `grid-virtual.test.mjs`：300 份 × 20 列挂上的格子不超过 1,500 个，滚动换行，单行更新不重建整表。
- `model.test.mjs`：纯逻辑（SHA-256、运行范围、归类、条款位置、迁移、docx）。
- `lib/fake-host.mjs`：内存里的假宿主（`docs.*` / `extract.*` / `ai.*` / `files.*` / `storage.*`），形状照 PLUGIN_SPEC §8.4 与 contract-changes；
  `host.emit('files.changed')` 触发面板用 `events.on` 登记的处理函数；默认是新宿主（`extract.estimate`、`ui.openSettings`、`run.tableCost`、`cost.ocr` / `tableCost.ocr`、`tableCost.excludedRuns`、`files.download` 网页版回复），`tableCost: false` 模拟老宿主，`ocr: false` 模拟 #2409 之前的宿主，`excludedRuns: n` 模拟别的币种的运行，`unknownPrice: ['run2']` 模拟宿主不知道价格的运行，`download: 'saved' | 'cancelled' | 'failed'` 模拟桌面另存为的结局。

## 无头浏览器截图（真插件 + 假宿主，走真实的 postMessage 桥）

```sh
CHROME_PATH="<Chrome for Testing 可执行文件>" \
TR_DEMO_DATA=<可选：phase2/ui-options/src/data.json，虚构数据> \
TR_LANGS=zh,en \
node official-plugins/tabular-review/tests/harness/shoot.mjs <输出目录> [名字片段]
```

插件放在 `sandbox="allow-scripts allow-forms"` 的 iframe 里（没有 allow-same-origin，与 PluginPane 一致）。Chrome 以无头方式启动，
带 `--use-mock-keychain --password-store=basic`，只访问 127.0.0.1。手动看某个场景：`node tests/harness/serve.mjs`，
打开打印出的地址，`?scene=firstrun|choosing|running|interrupted|budget|failed|done|signedout|partial|scan&theme=dark&lang=en|ar`（`budget` 是调用额度用完停下的运行；
加 `nocheck=1` 时 AI 一格也不标需核对）。`shoot.mjs` 的场景另有 `edittext`（文字列多行修改框、右侧栏开着时选最后一列）、`checkempty`、`exportmenu`、`questions`（问题栏展开「加一列」）、`exportfiltered`（筛选需核对时的导出菜单）；
`TR_HEIGHTS=900,700` 另拍矮窗口，`TR_PAIRS=light-zh,dark-en` 只拍这几种主题 × 语言。

## 真机走查（桌面版 + 真宿主，协调人在集成包上做）

前提：集成包里同时有 PR-B（`docs.*` / `extract.*`）和本插件 0.2.2；用 QA 账号登录平台通道；材料用 phase1 的虚构夹具（A 数据室、B 借款合同、C1 股东协议、C2 保密协议）。

1. 装插件：把 `official-plugins/tabular-review/`（`manifest.json`、`web/`、`l10n/`，再放一份 `sdk/plugin-sdk/awd-plugin-sdk.js` 到 `web/`）
   放进 `~/.aiworkdeck/plugins/tabular-review/`，插件广场点「重新扫描」；或用 `build.sh` 打的 zip。PR-D 合入后随包自带。
2. 新建项目，导入一套夹具，左栏打开「表格审阅」：应先出设置页。选模板（A 用并购尽调，B 用借款合同，C1 用股东协议，C2 用保密协议）、全选文件、运行。
3. 观察：标题行「正在读 d / n 份 · 已花约 …」、进度细线、计数行各项相加等于总数；超过 300 次调用时宿主弹费用确认框。
4. 跑到一半关掉标签再打开：应接上同一次运行继续显示进度；重启后端：应显示「已中断，还剩 N 份」和「继续运行」，不会自己继续。
5. 核对：点格子看右侧栏的原文上下文与高亮；「在原文中打开」对 Word 应定位到引文、PDF 应跳到页码；方向键、Enter、E、R、Esc。
6. 改一列的问题：旧答案变灰并标「待重跑」，标题行出现「运行 N 格」；已确认 / 已修改的格子不变，重跑后仍是律师的版本。
7. 长合同（A 里 13–15 万字的 5 份）末尾条款应能答到；扫描件、空文件、损坏文件整行写原因；没读全的文件显示「只读到 p%」，格子是「没读到」不是「未约定」。
8. 导出 Excel（两张表：审阅表带核对状态列，出处表一行一处引文）和 Word（横向表格 + 出处附录），用 Office 打开核对。
9. 退出登录后打开：顶部「登录后才能运行」，点登录就地登录；表里结果照常显示。
10. 0.1.2 留下的旧表（同一项目插件 KV 有 `review:<项目>`）：第一次打开应出现「审阅表（旧版迁移）」。
