---
name: utility-tools
description: 辅助小工具领域。任务涉及浏览器面板、截图/OCR、剪贴板、收藏夹、搜索、下载、语音 TTS、文件预览/插入时，先读本文档再动代码。
---

# 辅助小工具 领域地图

职责边界：工作台各辅助面板与桌面能力（浏览器/截图/剪贴板/收藏/搜索/语音/预览插入/OCR）。不含编辑器（doc-editor）、不含左栏布局本身（sidebar-shell）。剪贴板与文件缓存区的**免费额度**在本文档里讲执行方式，权益判定、entitlement 命名与账户连接见 `.claude/agents/licensing-billing.md`。

**Electron 45 剪贴板（dev-board#1624）**：`clipboard.read()` / `readText()` 为异步 API，读取内容为 ClipboardItem/Blob；轮询器必须串行等待并在停用时取消旧代结果，首轮读取完成后才能解除 priming，防止迟到读操作在重启监听后发出旧内容。PNG Blob 经 nativeImage 解码，macOS 文件列表读取 `text/uri-list` 并仅接受本地 file URL；保留原有图片优先、去重与 Windows 不捕获文件的边界。单测在 `desktop/tests/clipboard-watch.test.js`；真实系统剪贴板验证 `test:clipboard-compat` 只允许 GitHub 托管临时 runner，不能在用户桌面绕过环境保护。

## 先读哪份参考文件（索引与各文件的红线）

本文件只留每个任务都用得上的内容：preload IPC 通道、IPC 订阅的正确模式、面板挂载点、跨面板地雷与验证命令。单个面板的说明在 `.claude/agents/ref/utility-tools/` 下，**动手前先打开对应的那一份**（跨主题就开两三份，不必全读）。

- 别处写「见 utility-tools.md 某一节」而这里没有时，用小节名或卡号搜：`grep -rn "关键词" .claude/agents/ref/utility-tools/`。标「（节选）」的是同一节拆开的一部分。
- **新功能的说明写进对应的参考文件**，不写进本文件；新增一条红线时，在下面那份文件的条目里用一句话点名。
- 参考文件不带 frontmatter（带 `name:` 会被当成 agent 加载）。本文件的大小由 `scripts/check-readme-links.mjs` 限制。

**浏览器、截图与剪贴板**

- `browser.md`：BrowserPane、工具栏、BrowserView 生命周期、Web 版 iframe 与后端代理、注入脚本、SSRF 名单、收藏夹、原生网页上的菜单遮挡。红线：不做自动网核抓取；快捷方式抽屉不能改成 absolute 浮层；面板卸载只 detach、标签关闭才 destroy；iframe 沙箱绝不加 `allow-same-origin`；`currentUrl` 与 `iframeUrl` 分开记；代理必须带票据，会话 id 绝不进 URL；注入脚本是一整行，里面不能有 `//` 注释，值要过 `escapeJsString`；`proxify` 拼绝对地址；代理回的 HTML 必须带 charset；SSRF 例外名单不填通配；收藏成功要打开收藏面板并高亮新卡片，不能只弹 toast；保活池分宿主，不两边都开。
- `ocr.md`：截图框选、OCR 接口与计费、按行识别、版面重建、资源管理器「识别文字」、扫描 PDF 转 Word。红线：框选层用半透明字面量，不引用主题令牌；AI 路径上传前过 `OcrCloudConsent`；用户选 local 一律不上传；取消后迟到的 choice 不得重新授权；单页失败不产残缺文件；识别结果不写 `project_file_text_cache`；不新增出站请求或服务商；客户角色一律拒绝。
- `clipboard.md`：剪贴板采集、去重、额度、登录态闸门。红线：`checkba_user` 在桌面免登下恒空，不能当登录态判据，浏览器态仍要挡；轮询必须串行，不许每 tick 整图解码；额度在查询侧过滤，绝不删记录；入库失败不直接弹 toast；`createMainWindow` 必须幂等。

**搜索、文件与预览**

- `search-and-tags.md`：全文搜索、索引缓存、标签检索、标签类型。红线：写缓存判据与 `ProjectFileTextExtractor` 一致；逐文件核对权限，不跨请求缓存；全文未完成时明确写出结果不完整；手工标签一律不碰；类型判断只走 `normalizeTagType()`。
- `staging-and-storage.md`：文件暂存区与额度、文件存储位置、回收站送系统废纸篓。红线：暂存额度在移入时拦截，已有文件一律不动；`folderId` 必须过 `checkFileInProject`；迁移后原目录保留，绝不删；嵌套判断在 `toRealPath()` 之后做；拖放必须回落到 `window.event`；权益失效后自选存储位置照常可读写；迁移完要复查源侧再换指针，否则迁移期间自动保存的文件留在旧目录。
- `file-preview.md`：文件预览与插入、Office 转 PDF、底稿定位（EvidenceLink `locator`）、PDF 保活与页级操作、图片缩放、音视频播放器。红线：locator 口径不许在前端改，缺字段只打开文件，绝不补默认值凑高亮；带定位绝不自动播放；模板里不出现 `<video>`/`<audio>`；图片滚轮与双击不写回模板；`commons-lang3` 不降到 3.14 以下（现覆盖为 3.18.0）；转换重试不能提前清保存闸；PDF 更新失败不得报成功；新增 `FileTree` 宿主接 `file-export-pdf` 时一并加 `built-in-pdf-export`；生成字幕先过 `ensureAsrNotice`。
- `archive-preview.md`：压缩包内文件预览与原生拖出。红线：zip/rar/7z 必须在 wpsFileId 兜底之前排除；临时文件不在 dragend 删除；启动失败必须结束本次拖出身份。

**语音与其他面板**

- `speech.md`：朗读面板、即时朗读、Kokoro 模型与离线、洁净版朗读。红线：模型下完必须显式 `ensure('kokoro-service')`；停止或改文后旧任务失效，禁止迟到播放；不能直接拼接多个 RIFF 文件；大陆网络 401 不用 hf_xet 去修。
- `recording.md`：会议录音、转写、QTA、付费确认、卡死判定、本地 ASR、自动转写与访谈笔录。红线：`projectId` 与 `status='starting'` 同步写入；轨道必须 stop；QTA 原件不上传、不送 ASR；提交付费转写前每次都问，确认框不显示余额；0 或缺字段不许说「没扣费」；卡死判定的锚点不用 `updatedAt`，且在 `refreshLock` 锁内做；`LOCAL` 阶段文案不出现「上传」；「音频 ↔ 转写稿」不另建关联表；重试先查原 `taskId`。
- `misc-panels.md`：工作记录、下载与插件导出、变量库（已隐藏）、可选软件检测。红线：不再用宿主 window blur 判空闲；客户账号不做工作记录；变量库的休眠件别误删；插件导出等对话框有结果才回复；带 `projectId` 的工作记录只收、只给本人能读的项目。

## preload IPC 通道（desktop/preload/preload.js，window.checkbaDesktop）

- app：`checkba:app-open-internal`（订阅）、`checkba:ui-confirm`（应用内确认弹窗，不被 BrowserView 遮挡）
- browser：invoke create/navigate/set-active/set-bounds/set-views-visible/destroy/get-bounds/wait-ready/get-snapshot/set-ua；订阅 open-new-tab/webmark/title-updated
- ocr：invoke start-selection/capture-window/desktop/view/screen；订阅 selection-result/selection-error
- clipboard：订阅 `checkba:clipboard-copied`
- backend：invoke restart；订阅 status
- model：invoke status/download/cancel/remove；订阅 progress
- services：invoke `checkba:service-ensure`
- utils：invoke `checkba:fs-read-file`（唯一保留的文件读取；旧任意路径 readFile/writeFile 已移除缩小攻击面）
- fs：invoke `fs:showOpenDialog`
- zetaoffice：invoke `checkba:zetaoffice-editor`

## IPC 订阅的正确模式（PR#148/#151 权威范例）

navigateTo 页面栈会存活多个 project-overview 实例，各自绑定全局监听 → 一次事件 N 份副作用。这是**全页面级地雷**。正确模式（都在 project-overview.vue）：
- 活跃实例指针 `window.__checkbaActiveOverviewVm`（mounted ~:1992 置 this，beforeDestroy ~:1783 置空）；守卫 `isActiveOverviewInstance()`（~:2960），全局事件处理先判 `if (!this.isActiveOverviewInstance()) return`（范例 ~:2006/:2046/:2084/:2228）。
- 剪贴板订阅（~:3274-3290）：`_desktopClipboardUnsub` 保存反订阅函数防重复订阅；去重状态挂 window 而非组件实例（`window.__checkbaClipLastText` ~:3258）。
- 编辑器同款模式：非响应式注册表 `_libreExecMap`/`_libreRefs` + `syncLibreExecutor()` 活跃指针（~:5855-5904，注释标明"同 PR#151 模式"）。
**新增任何全局 IPC/事件订阅必须套用此模式。**

## 面板在 project-overview.vue 的挂载点

FilePickerDialog :298 / EasyVoicePane :537 / DesensitizePane :543 / SearchPanel :550 / PluginPane(左栏) :555 / FileStagingArea :578 / BrowserPane 左:719 右:786 / FilePreview 左:749 右:816 / ProjectFavoritesPanel :892 / ClipboardPanel :900。import 区 :1217-1233，components 注册 :1293-1312。

## 已知地雷

- `checkba:fs-read-file` 有敏感路径拦截，别为新功能开任意路径读写。
- **`POST /api/files/{id}/upload` 同时是编辑器自动保存的落点**（`LibreOfficeEditor.uploadBytes`
  不带 `X-File-Total-Size` 头，命中 `FileController` 的 legacy 分支）。挂在那条分支上的
  「上传完成」副作用因此在一份正在编辑的文档上**每存一次盘就跑一次**。
  已踩过一次：`AutoTaggingService` 每次都调一遍 LLM 拿 5 个新词，而
  `getOrCreateSystemTag` 只按精确字符串去重，标签无上限累积（实测单文件 338 个），
  每次自动保存还白烧一次辅助模型的钱。修法是**在 AutoTaggingService 里加幂等闸**
  （文件已有系统标签就跳过，`AutoTaggingServiceTest` 钉住），不是在 FileController
  里按调用方分类——那要靠猜谁是自动保存。
  **同一条分支上的 `refreshProjectKnowledgeIncremental` 不要跟着砍**：它只做
  `retrieverCache.remove(projectId)`，几乎零成本，而且内容变了让缓存失效正是对的，
  砍掉会让 AI 读到旧内容。往这条分支上加新副作用前，先问「一份文档存 60 次盘，
  这件事跑 60 次可以吗」。
- **免费额度的红线**：剪贴板是「隐藏超出部分」、缓存区是「拒绝新增」，两者都**绝不删除或清理用户已有数据**。任何"顺手清理超额记录"的改动都是回归——用户付费后必须能看到之前被隐藏的全部内容。
- **解锁后的即时刷新（dev-board#201）**：`limited/hiddenCount` 都是后端算的，购买成功后组件不重拉就会停在旧值。`UnlockHint` 购买成功广播 `awd:entitlements-changed`，`ClipboardPanel` 与 project-overview（暂存区用量）都订着它重拉——新加带额度横幅的面板必须同样订阅，别只依赖组件重建。

## 验证

- desktop 服务栈：`cd desktop && npm test`（service-manager/model-manager/pysvc-runtime/**browser-views**/**clipboard-watch**）。
  `browser-views.test.js` 钉住的就是 ref/utility-tools/browser.md 里那套记账：复用不重载、detach 不销毁、隐藏恢复只挂回前台、双开计数。
- 后端相关单测：TtsServiceTest、FileControllerChunkedUploadTest、ProjectFileService*Test、
  **BrowserProxyControllerTest**（SSRF 例外名单默认关、注入脚本能解析、proxify 绝对地址 +
  URL_CHANGED、JS 字面量转义、HTML 带 charset）等；收藏/搜索/OCR 暂无专属测试。
- 剪贴板：`cd frontend && npm run test:clipboard`（`tests/clipboard/`，node:test）——采集桥的
  登录态闸门（桌面免登下必须订阅、浏览器未登录仍不采集）、桌面失败提示每会话至多一次、
  面板删除链路（DELETE → 重拉 → 列表不含该 id）、确认态不自动收起、失败走原生弹窗。
- UI 链路：`cd frontend && npm run test:app-e2e`。其中 **J6.7 浏览器面板**覆盖 Web/H5 这条链路
  （harness 自起两页小站 → 开两个网页标签 → 页内点链接跳第二页 → 切走再切回来断言仍是同一个
  文档实例 + 地址正确）。跑它要给后端加
  `SECURITY_BROWSER_PROXY_E2E_ALLOWED_HOSTS=127.0.0.1`，否则这一段会显式 skip（不假绿）。
  桌面端（BrowserView）那一半在 `npm run test:desktop-e2e`。
