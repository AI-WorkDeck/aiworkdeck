# office-addin / 隐私、文档上下文、正文读取与附件

从 `.claude/agents/office-addin.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 插件后端隐私与正文可靠性（dev-board#1316–1324，2026-10-16）

此节取代后文历史「内联全文一字不动」「缓存未命中静默兜底」口径。
`POST /api/agent/chat` 鉴权后、入队前按会话+文档标识校验正文哈希；未命中返回
HTTP 409 `{status:"error",code:"INLINE_CONTENT_CACHE_MISS",retryWithInlineContent:true,message:...}`。
任务窗格用本次读取快照只补传一次，同一消息保持原 clientRequestId，不重复添加用户气泡。
缓存保留上传原文及其真实SHA256，模型注入按模型预算进一步取前缀，不能拿注入前缀替代缓存哈希。
恰好200,000字符也按可能被客户端截断处理，模型和context_notice明确完整性限制。
模型预算使用现有model-token-budgets，扣除历史、系统、工具预留和输出预算，属于保守估算，
不是每个供应商tokenizer的绝对保证；超长任务仍须分段读取后才可声称完整审阅。

`AgentInboxService` 持久请求去除inlineContent，只留hash；每个输入独立内存副本最多30分钟，
128条/640万字符总上限。进程重启或驱逐会明确中断缺正文的任务，禁止按裸提问继续。
删输入清message/displayText/requestJson但留幂等墓碑；删会话清消息/Inbox/摘要及正文缓存。
启动分批清历史inline正文，并对可由Inbox识别的Office会话清原始工具载荷与派生摘要；
更早无来源元数据的历史不能猜测归属。Office消息保存前移除tool_code/tool_output载荷，
保留过程状态、用户消息、模型回复及思考；Office不再自动写长期摘要。用户粘贴或AI引用文字
仍随会话保留至删除。不是备份/磁盘物理擦除承诺，完整用户口径见legal/PRIVACY.md。
**`OfficeConversationPrivacy.forStorage` 的复制游标与搜索游标必须分开**（QO-office 真机 QA 2026-11-13）：
早先跳过非载荷 `<` 时把复制起点一起推进，第一个载荷前的内容（`<process …>` 的 `<`、整段
`<thinking>`、工具调用前的正文）全部丢失，回灌气泡以 `process name="…">` 开头，同一段坏文本
还作为对话历史回喂模型；启动时 `AgentInboxService.scrubOfficeHistory` 会对存量行再跑一遍，所以
它必须幂等。已坏的存量行内容回不来，窗格回灌经 `sse.restoreLostTagOpener` 补回开头的 `<`，
只是不再露出残片。护栏 `OfficeConversationPrivacyTest`、`sse.test.js`。

## 核心契约（节选）

- **`office_get_text` 是分页的**（dev-board#806，审计 B-05）：参数 `startChar`（0 开始，缺省 0）/ `maxChars`
  （缺省 50,000，上限 80,000），返回 `{text, startChar, returned, totalChars, truncated, nextStart?}`——
  **`nextStart` 有值就是「还没读完，用它当下一次的 startChar」，没有就是读到文末**。切法与上限的单源是
  `taskpane/lib/textPaging.js`（Office 面与 WPS 文字面共用一份：后端只有一条工具描述，两族不能对模型说两套话），
  后端 `OfficeEditTools` 也夹同一道上限。两个数的来历：80,000 = `ToolFileGuard.MAX_TOOL_TEXT_CHARS`
  （「单条工具结果交给模型」的既有口径，此前一处都没覆盖 office_*，插件侧是它的 2.5 倍）；
  **刻意不复用 `officeExecutor.MAX_TEXT_CHARS`（20 万）**——那个常量同时服务「随消息附带的内联正文上限」
  （对齐 `ContextAssemblerService.MAX_INLINE_CONTENT_CHARS`），动它会连带改掉内联正文口径。
  **`OfficePassChunker` 不受影响**：它切的是 `InlineContentCache` 里模型看到的那份正文，从不调 get_text。
- **文档上下文**：按宿主读取（见 wordDoc.js），经 `activeContext.inlineContent` 内联上送（客户端 200k 截断）；activeContext.id 用合成值 `office-current-document`。后端侧 inlineContent 优先于 read_document（ContextAssemblerService，服务端同样 200k 上限）。**正文省传**：同一会话内文档没变时客户端只上送 `activeContext.inlineContentHash`（SHA-256 十六进制，`wordDoc.js` 的 `hashContent`）、不带 inlineContent；后端 `InlineContentCache`（按会话，LRU 上限 32 条 ≈13MB）凭哈希取回上一轮正文，**哈希后端自算**（客户端上送值只当省传信号），未命中即按「无内联正文」现状处理不报错。**空正文不是缓存查找**（dev-board#2537）：新建空白 Word 的正文是空串，`hashContent('')` 回空串、请求只带 `inlineContent:''` 不带哈希；后端 `AiAgentController.restoreInlineContent` 把「显式空正文」或 `InlineContentCache.isEmptyContentHash`（SHA-256 of ""，旧任务窗格会发）一律当空文档、清掉哈希放行——空正文从不入缓存，按哈希查必 409，首条消息两连 409 发不出去。护栏 `chatSessionEmptyDoc.test.js`、`AiAgentControllerTest.emptyDocumentBodyIsAcceptedWithoutCacheLookup`。
- **本地文件附件上传**（dev-board#262）：ChatView「+」菜单「上传本地文件」→ 隐藏 input type=file（多选，accept 覆盖图片/pdf/txt/md/csv/office 文档）→ `chatSession.uploadLocalFiles`：两步上传对齐桌面端 confirmUploadAndAddContext——`api.js createProjectFile`（POST /api/projects/{pid}/files/file，body {parentId,name,fileType,fileSize,wpsFileId}，返回 ProjectFile 本体无信封）+ `uploadFileBytes`（POST /api/files/{fileId}/upload，裸 octet-stream，X-File-Offset:0 + X-File-Total-Size，只认数字 id——dev-board#1035 删了 wpsFileId 回退；createProjectFile 请求体里的 wpsFileId 服务端忽略、自行生成）。成功并入 attachedFiles（真实 fileId，contextItems 契约不变，图片/PDF 由后端既有 OCR/Tika 抽文本）；中间态在 `uploadingFiles` ref（composer 上方 upload-row pill：上传中转圈、失败标红可重试/移除）。**客户端单文件限 20MB**（UPLOAD_MAX_BYTES，超限不发请求）；createFile 失败无半截状态，字节上传失败不并入附件（空文件比不附更糟）；无选中项目时先 ensureAddinDefaultProject 懒建。fileType 映射与桌面端 getFileTypeFromName 同一张表。回归：`chatSessionUpload.test.js`。
- **模型视觉能力与图片降级明示**（dev-board#266）：后端 `GET /api/ai/models` 每条模型多了 `vision`（boolean）。支持视觉时图片附件由后端作为 image 内容块直送模型，不支持时后端**自动**降级走既有 OCR——**插件端不拦截任何东西**，只负责让用户在选模型那一刻就知道。判定在 `chatSession.activeModelVision`（computed）：`selectedModel || modelCatalog.defaultModel` → 查 `models` 里的 `vision`。三条硬要求：① **必须消费 defaultModel**（`selectedModel===''` 是「跟随后端默认」，也是绝大多数用户的状态，只判显式选中的模型等于对多数人永远静默）；② **三态，undefined 不等于 false**（插件连的是用户自填的服务器地址，很可能是旧后端；当成 false 会对所有模型误报「不支持读图」，未知时什么都不提示）；③ **用 computed 不用一次性赋值的 ref**（`refreshCatalogs` 在模型下线时会把 selectedModel 静默改回空串，赋值式的会僵在已不生效的模型上）。渲染点：模型二级页每行 + **「默认模型」那一行**（改成两行堆叠，230px 面板横排装不下「名目/真名/角标/勾」四件事）、附件面板与 upload-row 的图片条目角标、composer 里的常驻提示 `visionNotice`。**提示必须自成一个 ref，不许复用 `notice`/`banner`**：那两个被 `send()` 与 `finishStreaming()` 无条件清空，发一条消息就没了。两个时机都要覆盖（先选模型后加图 / 先加图后换模型），只做一个会静默一半场景。判图取并集 `isImageAttachment`：`fileType==='image'` **或** `fileTypeFromName(name)==='image'`——项目树里的 fileType 是后端原样透传的，桌面端那张表没有 bmp，只认 fileType 会漏判 .bmp。回归 `visionCapability.test.js`（21 例）。
