<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# 表格审阅（tabular-review）0.2.2

一组文件 × 一组问题 → 一张审阅表。宿主把每份文件全文读完、按列作答并逐字核验引文；插件只负责表格、核对与导出。

- 形态：纯 Web 插件，工作区视图；权限 `file_read`、`ai`、`file_write`（`files.download` 导出）。
- 宿主接口（dev-board#2506，见 `docs/PLUGIN_SPEC.md` §8.4「文档库与逐份提取」）：`docs.*` 存表，`extract.*` 运行与取结果，
  `extract.passage` 取原文上下文，`ai.status` / `ai.signIn` 就地登录，`ui.openFile` 带 `{fileId, locator:{quote, occurrence, page}}`。
  本版 SDK 没有这些方法的糖衣，一律 `awd.call(方法, 参数)`。老宿主回 `unknown_method` 时只显示升级提示。
- `minHostVersion` 仍是 0.81.0（仓库规则：发版提交再抬）；在没有 `docs.*` 的宿主上会显示升级提示。

## 界面

表始终在屏幕上；点格子在右侧栏看短答案、一句理由和原文上下文（高亮引文，补充协议改掉的旧条款灰色删除线）；
「在原文中打开」是次要动作。方向键移动，Enter 打开 / 确认并下移，E 修改，R 重跑此格，O 打开原文，Esc 逐层关闭。
计数行把每份文件、每个格子归到一类（数字相加等于总数），点一下就筛选；只跑一列时读过的文件仍算「已读」，本次进度在标题行。
「待确认」是 AI 答了、律师还没确认的格子，「需核对」是 AI 自己标出没把握的格子（悬停有说明，筛出空表时写明原因）。
列宽按答案类型固定（表宽写成各列之和，长答案不会撑宽列），选中格横向滚动时整列露出在冻结的文件列之外。
扫描件没开 OCR 时不给没用的「重读」，只说原因和去设置里开；重读的结果用提示条告诉用户。
标题行写这张表一共花了多少（每次运行跑完记进表里的 `run:<runId>` 条目），运行前的预估用上次记下的单价写钱。
首次是一屏设置页（标题「新建审阅表」加一句说明），宿主有 `extract.estimate` 时运行前就写钱，之后从「文件」「问题」按钮和列头菜单改；
问题栏的「加一列」在栏底，不随清单滚动。有筛选、查找或排序时，数据变化（修改、运行填入）不增删、不挪动行，计数行写「有 N 行有变化 · 刷新筛选」；
换了筛选而选中的行不在表里时，右侧栏移到第一行、没有行就关掉。扫描件 OCR 没开时给「打开 OCR 设置」（`ui.openSettings {section:'ocr'}`，老宿主只留说明）。
模板：并购尽调 · 重大合同、借款合同、股东协议 / 投资协议、保密协议、租赁合同、空白。

## 数据

一张表是一个 `docs` 文档（`kind: tabular-review.table`）：`meta`、`view`（排序、筛选、列宽）、`col:<id>`（标题、问题、类型、补充说明）、
`row:<fileId>`（以文件 id 为键，改名不丢行）、`rv:<fileId>:<colId>`（律师的确认 / 修改，`docs.patch` 带 `ifVersions`）、
`run:<runId>`（每次运行的花费 `{cents, currency, settled, at}`，标题行的全表合计由它加总；只读成员写不进时只显示本次）。
导出 Excel：审阅表每个问题三列（答案、理由、核对状态），「读取情况」列一份文件写一次（读不了的原因只写在这里）；
出处表的「位置」与右侧栏同一规则（PDF 页码，Word 前文里最近的条款号或英文编号段落，纯数字编号写成「第 5.1 条」/「Clause 5.1」，导出前按需取 `extract.passage`），PDF 引文的硬换行接上；
两张表的列宽由插件给定（`buildXlsx` 的可选 `widths`），表头就是界面上的列名。
AI 答案在宿主的 `extract.results` 里，运行从不写律师层，所以已确认 / 已修改的格子不会被覆盖；重跑时它们进 `skip`，不再付费。
改了问题的格子由插件按 `promptHash` 比较标「待重跑」，旧答案保留。0.1.2 存在插件 KV 里的表会在第一次打开时导入「审阅表（旧版迁移）」（只迁律师确认 / 修改过的格子），然后清掉 KV。

## 开发

```sh
node official-plugins/tabular-review/scripts/sync-panel-l10n.mjs   # 改了 l10n/*.json 后重新生成 web/panel-l10n.js
NODE_PATH=frontend/node_modules node --test official-plugins/tabular-review/tests/*.mjs
./official-plugins/tabular-review/build.sh                          # 测试并打 dist/tabular-review-<版本>.zip（含 SDK）
```

文件：`web/panel.js`（界面与状态）、`web/table-model.js`（归类、计数、筛选排序、运行范围、哈希、迁移、导出行，纯逻辑）、
`web/grid.js`（行虚拟化）、`web/bridge.js`（桥调用与分页）、`web/templates.js`、`web/docx.js`（Word 写出器）、`web/ui.js`（只用 textContent 拼 DOM）。
`web/review-core.js` 与 `web/xlsx.js` 由 pitch-materials 逐字节复用，改动须同步那边并抬它的版本（0.2.2 给 `xlsx.js` 加了可选列宽 `widths`，已同步，pitch 抬到 0.2.6，它不传 `widths`，行为不变）。
测试与截图说明见 `tests/README.md`。
