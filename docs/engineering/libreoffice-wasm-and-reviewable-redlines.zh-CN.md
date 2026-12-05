<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# 把 LibreOffice WASM 塞进 Electron，让 AI 写出字符级 Word 修订的工程实战

[English](libreoffice-wasm-and-reviewable-redlines.md) · [项目主页](../../README.zh-CN.md) · [MCP 快速上手](../mcp-server.md) · [编辑原语协议](../AI_EDITOR_PRIMITIVES.md)

大多数面向法律与专业文档的 AI 工具，架构要么是在 Markdown 编辑器旁边挂一个对话框，要么是在服务端拼出一段 `.docx` XML 扔给用户下载。

真正进入一笔融资、并购或诉讼案件后，这两种做法很快就会失灵：律师交付的不是 Markdown，而是对方打开 Microsoft Word / WPS 后编号、表格、样式与修订痕迹全部完整的 `.docx`；而且律师要对签字的文件承担职业责任——任何不能逐条审阅、不能单独接受或拒绝的 AI 改写，在一线都无法落地。

为了造一个真正的「文档 IDE」，我们把 **编译为 WebAssembly 的 LibreOffice 24.2.8**（基于 Allotropia / `zetaoffice` 的 `distro/allotropia/zeta-24-2` 分支）嵌进了 Electron 工作台，并在其上做了字符级修订引擎与本机 MCP 文档执行服务。

本文不写宣传词，只记录这套架构在真实压测和日常使用中踩过的 **8 个硬核工程问题**——附真实前后基准数据，以及本仓库中可直接核对的源码与回归测试入口。

---

## 一、藏在 Embind `ASSERTIONS` 里的 40% CPU 损耗

早期全链路延迟采样（`frontend/tests/desktop-e2e/office-interaction-latency.mjs`）出现了一个反直觉的现象：读一次工具栏状态要 114 ms，写一个表格单元格要 127 ms，首次保存一份 3.3 MB 的 `.docx` 要 11.5 秒。

瓶颈并不在 LibreOffice 自身的排版，而在 `soffice.js` 默认启用了 Embind `ASSERTIONS`：每当一个 C++ 智能指针跨边界传到 JS，`attachFinalizer` 就会执行一次 `new Error()` + `captureStackTrace` + 读取 `.stack`，仅仅为了在 GC 时打印一条 `"leaked C++ instance"` 告警。整机 trace 里，这段堆栈捕获吃掉了 **约 40% 的 worker CPU**。

我们在拉取引擎产物时摘掉了堆栈捕获（保留原本的 `FinalizationRegistry` 回收注册，见 `desktop/scripts/lowa-js-patches.js`），真实引擎耗时立刻大幅下降：

| 操作（真实 LOWA 引擎，同一夹具） | 优化前 | 优化后 |
|---|---:|---:|
| `get_ui_state` 读取界面状态 | 114 ms | 28 ms |
| 演示文稿读页 | 110 ms | 16 ms |
| 电子表格写入单元格 | 127 ms | 17 ms |
| `article.docx` 首次保存 | 11.5 s | 3.6 s |

---

## 二、WASM 1 GB 堆上限与「画布冻住但看似可编辑」的静默 OOM

对一份 150 页带修订的合同做浸泡测试时，可见标签每轮自动保存泄漏约 10 MB，大约 30 轮后引擎触及 1 GB 堆上限中止；更危险的是，画布会停在最后一帧，看起来还能编辑，实际每次保存都静默失败。

逐层排查后定位到三层根因：

1. **Worker JS 堆太小导致 V8 几乎不 GC。** `zetajs` 靠 `FinalizationRegistry` 释放 C++ UNO 代理，但 worker 的 JS 对象极小，V8 根本感知不到背后占用的 WASM 线性内存。我们在无命令在途时显式调用 `zetajs.release()` 释放换下的段落索引数组。
2. **切换修订视图反复清索引。** 后台读最终正文时会在修订视图间切换，原先每次切换都清空段落索引，反复触发原生分配。改为按视图分桶停放（`parkedParaIndexes`），只要正文 `reviewRevision` 未变即可原样复用。
3. **LibreOffice 原生侧不可回收分配。** 即使释放全部 JS 代理，原生逐段 `nextElement` 仍会留存约 0.9 KB/段，每次 `load_document` 留存约 22 MB。

面对两千万行 C++ 套件里的底层分配残留，最终方案是在宿主层做**无痛换引擎兜底**：保存完成后调用不分配新内存的高水位探针 `get_engine_heap`（**绝不用 `malloc` 试探**）；一旦超过阈值（默认 `recycleAt: 0.7`），且当前处于安静、已全部保存、不在输入法组字状态时，后台无缝换入新引擎实例，并通过 `get_view_position` / `restore_view_position` 还原光标位置（回归见 `npm run test:lowa-heap-cycles` 与 `frontend/tests/desktop-e2e/engine-renew.mjs`）。

---

## 三、把整机内存从 4.4 GB 压回 3.0 GB，同时保住 0.45 秒热开

单套 LOWA 引擎的工作集约 1.3–1.6 GiB，冷启动约 2.9–3.1 秒。为了切换文档跟手，我们最初常驻一个空白预热备胎（`librePool.js`），代价是在 8 GB / 16 GB 办公本上，只开一份文档整机 Electron RSS 就高达 **4,466 MiB**。

两处针对性策略同时兼顾了内存和速度：

- **按物理内存与打开数量动态管理备胎**：物理内存 `< 32 GiB` 时，0 份文档照常预热（保证第一份文档热开），进入单文档态后卸掉空白备胎，只在同时打开第二份文档时再补。真机同文件实测：单文档整机内存从 **4,466 MiB 降至 3,046 MiB**，从双文档退回单文档从 **4,146 MiB 降至 2,172 MiB**；代价仅是打开第二份文档时有一次 615 ms → 2,875 ms 的冷开。
- **空格预览借用热引擎后原样清场归还**：此前演示文稿预览用完即销毁引擎，紧接着点开文档被迫 3.1 秒冷启；现在 `releaseLibreHiddenInstance(..., { recycle: true })` 先发送 `load_document({ blank: true })` 清空前一份状态（注意：空字节不会清场，必须显式传 `blank: true`）再归还池子，紧接着打开文档直接命中热引擎，稳定在 **0.43–0.47 秒**。

---

## 四、窗口从 Retina 屏拖到 1x 外接屏后的永久裁切

窗口在 2x 笔记本屏幕与 1x 外接显示器间拖动时，Word 页面会突然放大、偏右、右半截被裁切且标尺错位，之后再怎么拉窗口都不恢复。

根因在于 Qt for WebAssembly 每次重排都会重读 `emscripten_get_device_pixel_ratio()`，而 LibreOffice 的排版比例在引擎启动那一刻就钉死了；两边一错位，坐标系便永久脱节。修法极其克制：在 `editor.html` 最顶部、`editor-main.js` 加载之前，用几行内联脚本将 `window.devicePixelRatio` 钉在启动值（回归见 `frontend/tests/desktop-e2e/resize-recenter.mjs`，通过 CDP 模拟 2 → 1 像素比切换覆盖 Word / Calc / Impress 三种格式）。

---

## 五、为什么不能粗暴 diff：从 `70% → 30%` 误读成 `730%` 说起

在修订模式下直接调用 `range.setString(newText)`，引擎会生成「整段删除 + 整段插入」。法律条款动辄六七百字，如果只改一个期限或违约金比例却满屏删除线，律师根本没法审。

我们在最贴近引擎的 worker 层（`frontend/src/zetaoffice/public/office_thread.js`）实现了四条硬约束：

1. **用 Myers O((N + M) · D) 取代 LCS DP**：早期 LCS 矩阵设了 500×500 上限，长条款首尾各改一字就退化成整段重写；Myers 只随编辑距离 *D* 增长，千字条款改两处依然精准产出两条独立修订。
2. **数字整词原子化（`numericTokenEdits()`）**：按纯字符 diff，`70% → 30%` 会变成删 `7` 插 `3` 后接未改的 `0%`，行内修订视图里一眼扫过去像 `730%`——这在合同金额与比例审查里极度危险。我们将命中数字（阿拉伯/全角/中文数字、`%‰` 与小数/千分位符）的片段扩展为完整数字词元，确保始终呈现为 ~~`70%`~~ `30%`。
3. **单字巧合合并**：两条相邻改动之间只隔一个巧合相同的字（中文里常见「的」「方」「、」）时并成一条，避免把一句完整表述切得支离破碎；间隔两个字以上保持分离。
4. **在 `lockModel / unlockModel` 内从右向左落盘**：按旧文本坐标降序从右往左应用，避免左侧写入导致右侧偏移全部失效，且整批改动只触发一次布局与修改监听。

---

## 六、用书签锚点取代字符偏移，以及 OOXML 的两颗隐形地雷

早期靠纯文本 `indexOf` 偏移映射到富文本 `Range`，遇到分页符、表格单元格和删除修订必然错位。AI WorkDeck 全面执行「锚点优先」契约（[docs/AI_EDITOR_PRIMITIVES.md](../AI_EDITOR_PRIMITIVES.md)）：查找返回随编辑自动跟随的书签锚点 `anchorId` + 前后文；AI 读取一律在页边视图下跳过删除流（后端抽取侧另写了 `DocxPendingRevisionText` 预处理器，防止把 `7 → 15` 抽成「715 日」）；写入前用 `outsideAnchorEcho` 拦截模型顺手复述同段周边原文导致的条款重复。

配合这套机制，我们用 **15 份复杂修订 `.docx` 夹具** 建了真实引擎往返守卫（`npm run test:lowa-revision-roundtrip`），逐条比对 `w:ins`、`w:del`、移动标记、`w:rPrChange`、`w:pPrChange`、批注以及「全部接受 / 全部拒绝」后的正文。它直接帮我们揪出了两颗深埋的 OOXML 地雷：

- **`w:date` 实际上是作者本地挂钟时间**：尽管格式末尾带着 `Z`，Microsoft Word 按惯例在 `w:date` 里写的是本地时间（真 UTC 存在 Word 365 的 `w16du:dateUtc`，见 MS-DOCX §2.12.2.1）。如果「自作聪明」改成真 UTC，文件在 Word 里打开就会整体偏一个时区。
- **4,107 条修订的保存悬崖**：导出前的移动书签修复原本每次保存都逐条遍历 redline（WASM 下每条 2–7 ms，定稿保存白耗 10 秒）。引入单调缓存 `(model, redlineCount, epoch)` 后，同一份超重修订合同的保存耗时从 **11.7 秒降到约 1 秒**。

---

## 七、把这套修订引擎通过本机 MCP 开放给 Claude Code、Cursor 与 Codex

既然本机已经跑通了无损 `.docx` 字符级修订引擎，就没理由把外部编程和推理 Agent 关在门外。从 v0.93 开始，桌面端内置了仅监听 `127.0.0.1` 的 [MCP](https://modelcontextprotocol.io) 服务与零依赖 stdio 桥（`tools/mcp-stdio-bridge/bridge.mjs`），核心写原语刻意设计为**纯提案模式**：

```text
propose_revision(fileId, baseVersion, edits: [{ find, replace, reason }])
```

- **绝不静默改稿**：前置校验 `baseVersion` 是否过期、每条 `find` 是否在顺序应用下**唯一命中**；只要有一处缺失或歧义，整批拒绝并逐行报错。
- **人工审核后再落原生修订**：在工作台点「接受」后，才以字符级 `w:ins` / `w:del` 写入 `.docx`，且作者自动署名为来源客户端（如 `Claude Code · MCP`），在审阅面板中计为 AI 修改，而非同事修改。
- **安全边界**：恒定时间 Bearer 令牌校验（仅落盘 SHA-256）、拒绝所有携带 `Origin` 头的请求（阻断浏览器跨站访问）、4 MB 报文上限、严格限制回环地址。

---

## 八、30 秒上手或直接核对源码

以上全部代码均以 `AGPL-3.0-or-later` 开源：

- **本地一键演示**（无需账号、无需模型 Key）：
  ```bash
  docker run --rm -p 127.0.0.1:8080:8080 -e DEMO_LANG=zh ghcr.io/ai-workdeck/aiworkdeck-demo:latest
  ```
  （或源码构建 `DEMO_LANG=zh docker compose -f demo/compose.yml up --build`，见 [docs/demo.md](../demo.md)）
- **连接 Claude Code / Cursor / Claude Desktop**：[docs/mcp-server.md](../mcp-server.md)
- **核心代码入口**：
  - Worker 字符级修订与 UNO 原语：`frontend/src/zetaoffice/public/office_thread.js`
  - 引擎保活池与堆回收：`frontend/src/composables/librePool.js`
  - Embind 堆栈补丁：`desktop/scripts/lowa-js-patches.js`
  - 修订往返结构守卫：`frontend/tests/lowa-e2e/_revision-structure.mjs`
  - 本机 MCP stdio 桥接器：`tools/mcp-stdio-bridge/bridge.mjs`

如果你也在折腾 LibreOffice WASM、OOXML 修订保真或 Agent 文档执行，欢迎在 [Issues](https://github.com/AI-WorkDeck/aiworkdeck/issues) 或 [Discussions](https://github.com/AI-WorkDeck/aiworkdeck/discussions) 交流。
