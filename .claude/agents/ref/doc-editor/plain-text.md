# doc-editor / 纯文本与 Markdown 编辑

从 `.claude/agents/doc-editor.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 纯文本分流（dev-board#37，不进 LOWA）

- `txt/md/markdown` 走 `frontend/src/components/PlainTextEditor.vue`（CodeMirror 6），**不进 LOWA**。分流表 `fileOpenTabs.js` 的 `PLAIN_TEXT_TYPES`（模块顶部常量）+ `isPlainTextFile()`；判定在 `isEditorOpenableFile` 的 wpsFileId 兜底**之前**——上传文件都被合成了 wpsFileId，不先拦就会被兜底判成"可编辑"送进引擎。当前刻意只收这三种扩展名，别顺手加 json/js。
- 该组件是 **v-if 单实例**（每窗格至多一个，无保活池/LRU/备胎那一套）：切标签即销毁，未保存内容由 `beforeUnmount` 兜底落盘 + `closeFile` 的文本分支显式 `flushSave`。实例登记在 `_plainTextRefs`（`setPlainTextRef`，非响应式，对齐 `_libreRefs` 口径）。
- 存取走与 LOWA 相同的通用字节接口（GET /download、POST /upload multipart）——upload 成功后端 `signalChange` 自动接版本记录，无需额外接线。保存闸：下载失败或"fileSize>0 却空下载"即禁编辑（`_loadOk`，PR#194 同款事故的朴素版预防）。
- **版本退回/AI 直改后必须走 `reloadPlainTextInstances(fileId)`**（fileOpenTabs.js）：`onVersionReloadFiles` 与 `handleTextReloadFile`（SSE `text_reload_file`，AI text_* 工具后端直改后下发）都调用它，让正在显示的实例 `reloadFromBackend()` 就地重载并丢弃本地未保存态——不做的话画面不变、下次 autosave 把旧内容写回去。未激活的文本标签没有实例，下次挂载自然拉新内容。
- 真 `.md` 文件自此可编辑（编辑/预览切换在组件内，markdown-it 渲染）；`isMarkdownTab` 已收窄为只认 `tabType==='markdown'` 的 AI 虚拟产物标签。
- AI 侧对纯文本走后端直读直写（`text_write_file`/`text_find_replace`），不经编辑器桥——契约见 ai-doc-bridge.md。
- **计划审阅态（dev-board#1022，2026-09-29；对话侧入口与回喂契约见 ref/ai-chat/chat-ui-rendering.md「计划审批卡」）**：
  - `PlainTextEditor` 多一个 `review` prop（`{conversationId, artifactId, baselineText}`，宿主「打开修订」时经 `tab.review` 传入）和两个事件 `review-submit {fileId,artifactId,message,displayText,conversationId,ack}` / `review-state {fileId,artifactId,hunks,comments,status}`。`loadReview(fileText)`：review 对象没用过（模块级 `consumedReviewProps` WeakSet，按对象身份）→ `POST .../review` 幂等开记录，基线用编辑器自己下载到的正文（watch 路径用当前编辑器正文），宿主传来的卡片正文 `review.baselineText` 只作拿不到正文时的兜底；否则 `GET .../review`，有 open 记录照样进审阅态（刷新、重开标签不丢审阅）。标签已开着时 `watch review` 就地进审阅态。
  - 审阅态 UI：顶部 `PlanReviewBar.vue`（「计划审阅 · N 处改动 · M 条批注」+ 放弃修改 / 按修订版推进），右栏 `PlanReviewComments.vue`（引用原文 → 评论，可删；只在编辑态显示，预览态不画标记）。REST 封装在 `services/fileReview.js`。
  - CM6 扩展装在一个 `Compartment`（`_reviewCompartment`）里，`applyReviewExtensions()` 按 `reviewActive` 重配，退出审阅即卸下。**两个文件**：`utils/planReviewSpecs.js`（纯函数：`buildDecorationSpecs` 算改动行 / 删除段 / 批注区间，一删一增配对成「改动」、`editedOriginals` 供悬停看原文）与 `utils/planReviewExtensions.js`（`createReviewExtensions({getBaseline,getComments,onAddComment,deletedLabel})` → 行装饰 `cm-review-edited`、删除段块级 widget `cm-review-deleted`「已删除 N 行」、批注 mark `cm-review-commented`、选区旁「+」tooltip `cm-review-add`；打字时装饰随改动平移，停笔 150ms 重算）。**纯函数与 CodeMirror 扩展分两个文件是为了 node:test 能 import**：@codemirror/* 在 node 里不可直接加载，specs 文件不许 import 任何 @codemirror 包。行级 diff 与批注重锚定在 `utils/lineDiff.js` / `utils/planReview.js`（`reanchorComment` 先在原行 ±20 行内找引用原文，再全文找）。
  - 四个令牌 `--awd-review-edited-bg` / `--awd-review-edited-bar` / `--awd-review-deleted-fg` / `--awd-review-comment-bg`：值定义在 `utils/appTheme.js` 的 `PLAN_REVIEW_TOKENS`（light / dark 两套），由 `planReviewExtensions.js` 的 `EditorView.baseTheme` 挂到编辑器根元素上。刻意不进 App.vue 全局令牌、也不进注入插件的 `THEME_TOKEN_NAMES`。光标所在改动行靠 `.cm-line.cm-activeLine.cm-review-edited` 抬特异性盖过 PlainTextEditor 主题里的 `.cm-activeLine` 底色；批注高亮浅色为 `#CFEBDD` 加 `2px solid var(--awd-accent)` 下划线。`lineDiff` 相同文本直接全零，先剪公共前后缀再判 400000 阈值。
  - 提交（先发后落库）= `flushSave` 落盘失败就不提交 → 用本地批注拼回喂消息（正文在落盘成功那一刻取）→ emit `review-submit` 并等宿主 `ack` → `ack(false)` 留在审阅态并提示 `submitNotSent`；`ack(true)` 才 `POST /submit` → `exitReviewMode('submitted')`。放弃 = 确认框（`uni.showModal`，被 `utils/dialog.js` 接管成 `AwdDialog`）→ 先清自动保存定时器并置 `_discarding`（`beforeUnmount` 兜底上传也看它）、等在途上传 → `POST /discard`（服务端写回基线）→ `reloadFromBackend()` → `exitReviewMode('discarded')`。
  - 真渲染走查 `frontend/tests/plan-review/walk-plan-review.mjs`：只从 REST 开的记录只有**新挂载**的编辑器会 GET 到，同 hash 的 `page.goto` 不重挂载，脚本先 `about:blank` 再进工作台。
