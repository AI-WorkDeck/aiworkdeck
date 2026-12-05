# zotero-bibtex-web-plugin

English: [README.en.md](./README.en.md)

沙箱 Web 插件示例：从当前项目选一个 BibTeX（`.bib`）文件或 Zotero CSL-JSON 导出（`.json`），按作者、年份或标题检索，把格式化的引注插入当前 Word 文档的光标处。没有 Java，没有构建步骤。它只是 `examples/` 下的示例，不进插件广场，也不属于官方插件。

```
zotero-bibtex-web-plugin/
├── manifest.json          frontendEntry 指向 web/index.html；权限 file_read + editor（不联网）
├── l10n/                  en-US.json、zh-CN.json：全部界面和 manifest 文案（唯一来源）
├── web/
│   ├── index.html         只有结构，不含字面文案
│   ├── panel.js           对接宿主桥（awd.*）
│   ├── citations.js       纯函数：解析 / 检索 / 格式化（CitationKit）
│   ├── i18n.js            按宿主语言选字符串表
│   ├── l10n.js            l10n/*.json 的生成镜像（沙箱 CSP 禁止 fetch）
│   └── awd-plugin-sdk.js  SDK 副本（与 sdk/plugin-sdk/ 逐字节一致）
├── scripts/build-l10n.mjs 重新生成 web/l10n.js
└── tests/                 离线 node:test 测试与夹具
```

## 使用

1. 把 Zotero 文献库（或某个分类）导出到项目里：**文件 > 导出文献库...**，格式选 **BibTeX** 或 **CSL JSON**。项目里已有的 `.bib` 也可以。
2. 把插件拷进插件目录（开发时是 `backend/plugins/`，桌面版是 `~/.aiworkdeck/plugins/`），在插件广场点「重新扫描」：`cp -R examples/zotero-bibtex-web-plugin backend/plugins/`
3. 打开一份 Word 文档，打开面板，选文献库文件，检索，点「插入」。文字经 `awd.doc.insertText` 以署名 AI WorkDeck 的修订写入。

检索：普通词匹配作者姓名、标题词或完整年份，所有词都要命中（`smith 2020`）。前缀限定字段：`author:smith`、`year:202`（前缀匹配）、`title:contract`。不区分大小写和重音（`muller` 能找到 Müller）。

格式：文内引注 `(Warren & Brandeis, 1890)`、APA 第 7 版参考文献、Chicago 作者-年份参考文献。作为示例，这些是刻意精简的纯文本近似实现，不是完整的 CSL 引擎。

## 用到的宿主接口

`awd.ready`、`awd.files.list` / `awd.files.read`（`file_read`）、`awd.doc.insertText`（`editor`）、`awd.storage.get/set`（记住上次的文献库和格式）、`awd.events.on('files.changed')`。`no_active_document`、`permission_denied`、`unknown_method` 等错误会显示成可读的提示。

## 主题与语言

CSS 只用宿主的 `--awd-*` 令牌（SDK 按浅色/深色推送）和 SDK 的 `awd-*` 组件类，插件本身不写任何颜色。所有用户可见文案都是 `l10n/<语言>.json` 里的键；面板跟随宿主语言（`zh-*` 用 zh-CN，其余用 en-US）。改完文案后运行 `node examples/zotero-bibtex-web-plugin/scripts/build-l10n.mjs`。

## 测试

```bash
node --test examples/zotero-bibtex-web-plugin/tests/*.test.mjs
```

全部离线。`citations.test.mjs` 覆盖 BibTeX（宏、`#` 拼接、重音、`von` 姓氏前缀、花括号机构作者、格式错误的条目）、CSL-JSON、检索和三种格式。`l10n.test.mjs` 检查键与占位符一致、生成镜像同步、标记里没有字面文案、没有颜色字面量。`panel.test.mjs` 用 JSDOM 加载真实页面并接一个替身宿主桥（需要 `frontend/node_modules`，即在 `frontend/` 下 `npm ci`）。CI 在前端任务里运行它们。
