# ai-chat / AI PPT 生成

从 `.claude/agents/ai-chat.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。「AI PPT 的模型与密钥不走上面这套」里的「上面这套」指 `models-and-providers.md` 的模型目录。

## AI PPT 出图模型、失败与缺页（0.99.0，2026-12-25）

- **出图模型按站点**：国内站（百炼）`qwen-image-3.0` 不变；自备 OpenRouter Key 仍是 `PptxServiceClient.IMAGE_MODEL`；国际站读 `platform.intl.ppt-image-model`（默认 `microsoft/mai-image-2.7-flash`，`ChatModelFactory.intlPptImageModel()`）。换模型改 application.yml 那一行和同段的 `only-providers`，并同步 `deploy/ops/health-check.env.example` 的 `AWD_HC_ZDR_MODELS`（`IntlPptImageModelConfigTest` 守着）。gemini-3-pro-image-preview 2026-12-25 起没有零留存端点，闭源图像模型又被国际站 Workspace 拒。
- **只出图的模型（mai-image）要求组件 `capabilities.image_modalities`**：旧组件按 `["text","image"]` 请求，OpenRouter 一律 404；`buildModelConfig` 对旧组件抛 `ai-ppt-component`（文案 `pptComponentOutdated`）。组件侧（`image_policy.py`）另有：零留存路由下把 gemini-preview 换成 `PPT_ZDR_IMAGE_SUBSTITUTE`（旧后端也能用）、429 退避重试三次（文字与图片）、平台通道出图并发 4、模板参考图被拒时去掉参考图重试一次（编辑不去）、每页失败原因记进 `progress.failure_kinds`。
- **结果推送**：`/ppt/generate` 结束后控制器发 SSE `ppt_generation_result`（`PptOutcome.payload`：`status` succeeded/partial/failed、`code`、`plannedPages`、`slideCount`=文件里实际幻灯片数、`missingPages` 1 基、`fileId`…）。没登记后台任务就失败、或线程里抛异常，也照发。前端 `utils/pptGenerationResult.js` 改写「开始生成」那条并追加结果气泡。`pptx_generate` 工具调用本身（只弹选项）不再发 `file_change`，失败时不留「已创建」卡。
- **缺页**：出图任务 COMPLETED 但部分页没图时，工具文本首行是 `PPTX 部分生成：…`（不是「生成成功」），带 `- 计划页数` / `- 缺失页` 两行；页数取自文件（`PptxServiceClient.countSlides`）。`POST /api/agent/ppt/retry-missing {conversationId, projectId, fileId, exportEditable}` → `PptxMissingPagesService` 只给缺图的页出图（`page_ids`），整份重新导出，**另存为新文件**（同文件夹，「原名 (补全).pptx」，占用则加序号），原文件不动（生成后可能被改过、编辑器里也可能有没保存的修改）。出图语言取生成时记进文件元数据的 `pptxLanguage`（`PptxTools.LANGUAGE_META`），旧文件才用请求里的 `language`。页面清单读不到时用计划页数对照文件页数（`missingUnknown`），少了也报部分生成。测试：`PptOutcomeTest`、`PptxServiceClientTest.missingPageRetry*`、`PptxToolsTest`、`AiAgentControllerTest.ppt*Pushed*`、`pptx-service/backend/tests/unit/test_image_policy.py`、前端 `tests/chat/ppt-generation-result.test.mjs`。

## PPT 生成与设计流程（2026-10-28，dev-board#1570/#1571/#1572）

内置 `presentation-design` workflow skill 使用 `tool_policy: passthrough`，不锁死原子工具组合。中英文 LOWA 提示共同要求：先明确读者与结论、把证据和结论组织在同页、学习参考的结构与视觉、形成一致配色/字级/网格、编辑后逐页视觉复核。不能为了增加页数拆散可放在一页的内容，也不能用缩小正文掩盖拥挤；修复后重查受影响页。仅完成结构回读不得声称“已视觉验收”。

`slide_create_file` 已纳入工具注册、客户端能力与披露策略，支持直接创建可编辑 PPTX 后组合 `slide_*`。`PdfVisualTools.pdf_inspect_visual` 通过现有辅助模型、权限、计费及用量链路传入真实 PDF 页面图片；参考和目标有分别标注，不是仅给模型文本描述。字体/段落精确值仍由结构读取负责，参考只读选项与部分失败处理见 ai-doc-bridge。

图片型生成仍由 `PptxServiceClient` 接入附属服务：`createProject(topic, templateStyle)` 将风格实际写入请求 `template_style`，旧单参数签名保留；两个同步生成入口都传递该值。质量约束与用户风格共同传入，无用户风格时才加入默认深蓝、浅蓝灰与青绿配色。不能只在客户端配置里保存风格却漏传服务端；这会令无参考图片的图片生成接口拒绝请求。

`pptx_generate` 只新建文件：先写同目录 `~$awd-pptx-*.tmp` 临时文件，生成成功后由 `ProjectFileService.availablePlace` 一起给出名字与存储路径（与 RENAME 同一规则：项目里、回收站里、磁盘上任一处占用就加「 (n)」），`Files.createFile` 占住名字、`ATOMIC_MOVE` 换成正文，再登记；登记失败删掉新文件。进位失败的话不带服务器路径。换了名字时结果里有 `PptxTools.RENAMED_LINE` 一行，`AiAgentController.persistPptOutcome` 把它写进给用户看的那句。目标文件夹一律由 `resolveParentId(projectId, parentId)` 核对（入口、`availablePlace`、失败说明同一个判断），刷新文件列表按本次请求的 conversationId 发：生成跑在 `awd-async` 线程上，那里没有 `ProjectContextHolder` 和当前会话。没有覆盖入口：改已有的 PPT 走 `doc_open_file` + `slide_*`。回归 `PptxGenerateNamingTest`、`PptGenerationFolderTest`。

真实 Word→PPT 与 PPT→PPT 各生成三页，已逐页视觉检查及正常保存重开。Word 场景曾因可选润色反复检查而用自然语言引导收尾；PPT 场景在补强新建入口的参考像素学习要求后，模型自行修复换行/重叠/低对比并结束，一次视觉超时重试成功。两类原稿 hash 未变；失败轮与最终快照范围详见验收记录，不将首稿或纯工具通过称为成品通过。

真实 AI 验收须使用产品 Agent/工具/编辑器完整链，隔离数据与专用 QA 账户；后端 BYOK 可执行条件不等于前端模型选择免登录。模型接口请求成功、技能存在或模拟模型单测通过，都不能替代参考 Word/PPT 的成品逐页视觉验收。当前实测及待验记录见 `docs/dev-notes/verification/2026-10-28-ppt-quality.md`。

- **AI PPT 的模型与密钥**不走上面这套：由 `tools/PptxTools.buildModelConfig` 按 `ai.activeProvider` / `ai.defaultModel` / DB 密钥解析后，随 `model_config` **每次请求**下发给 pptx-service（该字段曾在 re-vendor banana-slides 时被整包替换掉，源码级存活检查在 `pptx-service/compat_smoke_test.sh`）。图像模型按站点定（见「AI PPT 出图模型、失败与缺页」），**刻意不进 AllowedModels**——它按张计费、没有 prompt/completion 单价，进白名单会破坏分档计价的前提。本地 Ollama 档下 AI PPT 在入口即拒（`FeatureNotConfiguredException(feature="ai-ppt")`），因为本地模型没有 OpenAI 兼容的图像生成接口，放行只会跑到图片阶段才失败。
