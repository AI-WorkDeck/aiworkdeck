<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# Zotero / BibTeX 引用连接器

纯前端沙箱 Web 插件，读取当前项目目录中的本地 `.bib` / `.bibtex` 或 Zotero 导出的 CSL-JSON（`.csl.json` / `.json`）文献库，支持按作者、标题、年份与引用键实时检索，并将格式化引文直接插入当前打开的 `.docx` 草稿。

[English README](README.en.md)

## 核心能力

- **零外部网络请求**：仅声明 `file_read` 与 `editor` 权限，运行在无 `allow-same-origin` 的沙箱 iframe 内，通过官方 `awd-plugin-sdk.js` 桥与宿主通信。
- **稳健的本地解析器（`web/parser.js`）**：
  - 状态机 BibTeX 解析：支持 `@string` 宏展开、`#` 拼接、嵌套 `{...}` / `"..."`、LaTeX 变音符号解码（如 `{\"u}`、`\'e`、`\v{c}`）、机构作者 `{World Health Organization}`、姓氏前缀（`von der` 等）与后缀（`Jr.`），以及异常未闭合条目的降级恢复。
  - Zotero CSL-JSON 解析：兼容顶层数组与 `{ items: [...] }` 导出结构、`issued.date-parts` / `literal` 日期，并自动跳过非文献类的项目 JSON 文件。
- **五种常用引文格式（`web/formatter.js`）**：APA 7th、Chicago Author-Date、IEEE、Bluebook（含判例/法规）与 GB/T 7714（中文文献 `[J]`/`[M]` 标识），支持页码/条款定位符与多选批量插入参考文献列表。
- **原生主题与双语适配**：全部样式基于 `.awd-*` 类与带兜底值的 `--awd-*` 宿主令牌，自动跟随浅色/深色主题，并提供 `l10n/zh-CN.json` 与 `l10n/en-US.json`。

## 本地验证与测试

在仓库根目录执行：

```bash
node --test examples/zotero-bibtex-connector/tests/connector.test.mjs
node scripts/plugin-dev.mjs validate examples/zotero-bibtex-connector
node scripts/check-spdx.mjs
```
