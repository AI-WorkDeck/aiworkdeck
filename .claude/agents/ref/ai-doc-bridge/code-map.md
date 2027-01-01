# ai-doc-bridge / 关键文件地图

从 `.claude/agents/ai-doc-bridge.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 关键文件

**后端工具原语**
- **定位参数的基数与方向要写在参数名里，不要都叫 `position`**（dev-board#807，审计 A12）。同一个名字此前有六种含义，其中两对是会静默改错东西的：`slide_add_page`（第 N 页**之后**）vs `office_ppt_add_slide`（第 N 页**之前**）；`doc_table_*`（行列号 **1 基**）vs `office_table_*`（**0 基**）。做法是**加语义明确的新参数、旧参数保位弃用**（描述标「已弃用，等价于 …」，后端仍受理，新名优先）：`slide_add_page.insertAfterPage`、`doc_table_add_row.insertBeforeRow1Based`、`doc_table_delete_row.rowNumber1Based`、`doc_table_add_col.insertBeforeColumn`、`doc_table_delete_col.columnRef`。**新参一律加在签名末尾**（旧会话按位置回放）；worker 的 action 与参数名一个字没改。`office_*` 那一族只改了描述文案（方法体归 K26/K33）。护栏 `ToolChoiceSurfaceTest.insertionParametersSpellOutTheirBaseAndDirection`。
- `backend/src/main/java/com/checkba/service/ai/tools/DocumentEditTools.java` — doc_*/sheet_* 工具原语全集（89 个 @Tool 方法，2026-09-22 复算 `grep -c '@Tool(' DocumentEditTools.java`），翻译成 `editorBridgeService.executeEditorCommand(action, params)`。曾名 WpsTools。格式面：doc_format_selection（字符）、doc_set_paragraph_format（对齐/标题级别/行距/段距/缩进）、doc_set_numbering（bullet/decimal/chinese/multilevel）、doc_format_table、doc_insert_table、doc_get_formatting（读格式）、doc_apply_standard_format（全文标准格式化）。
- `backend/src/main/java/com/checkba/service/ai/tools/SlideEditTools.java` — slide_* 演示文稿（Impress）原语，独立文件（不塞进 DocumentEditTools，后者已 70+ 方法），`List<AgentToolComponent>` 自动发现，ToolRegistry 无需改动。当前只有设计 Phase 1 的 7 个原语，见下方专节。
- `backend/src/main/java/com/checkba/util/DocxStyleHelper.java` — write_docx/AiDocxExportService 两条 flexmark 生成路径的样式：`applyProfile(pkg, StyleProfile)` 在 render 后、save 前调用；`applyStandardFormat(pkg)` = `applyProfile(pkg, StyleProfiles.houseDefault())`。数值不再写在代码里，单源是 `backend/src/main/resources/style-profiles/house-default.json`（见下方「样式画像 styleProfile」节）。
- `backend/src/main/java/com/checkba/util/style/` — `StyleProfile`（Jackson 树 + 类型化访问器 + 叶子 merge）、`StyleProfiles`（houseDefault/parse/toJson）、`Units`/`DocxStyleWriter`（单位换算与 wml 落法）、`DocxProfileReader`（docx4j 直读模板 → 画像）。
- `backend/src/main/java/com/checkba/service/ai/tools/TemplateTools.java` — `docx_inspect_template(fileIds, options?)`：学习团队模板 → styleProfile v1 JSON，并**自己写进项目 `_模板/画像.json`**（同名就地覆盖；名字只被回收站里或没登记的旧文件占着时不保存、不建带编号的；返回值带 `savedProfileFileId`/`savedProfilePath`，失败带 `saveError`）——写端只认这个文件，别让模型转抄；`.doc` 返回「另存 docx 或编辑器打开后学习」提示不报错。
- `backend/src/main/java/com/checkba/service/ai/StyleProfileResolver.java` — 写端画像解析顺序：工具显式 `styleProfileJson` > 项目 `_模板/画像.json` > SystemSetting `dd.styleProfile.default` > house-default；选中的画像总 merge 到 house-default 上补齐缺省叶子。
- `backend/src/main/java/com/checkba/service/ai/tools/CheckpointTools.java` — `doc_restore_checkpoint`。
- `backend/src/main/java/com/checkba/service/ai/tools/ToolMeta.java` — `@ToolMeta(displayName/category/fileEffect)`；`fileEffect="MODIFIED"` 是检查点触发依据。**DocumentEditTools 的每个 `@Tool` 都必须带 `@ToolMeta`**（`DocumentEditToolsToolMetaContractTest` 钉着，见下方地雷「@ToolMeta 是四件套之外的第五件」）。

**桥接服务**
- `backend/src/main/java/com/checkba/service/ai/EditorBridgeService.java` — 核心桥接：生成 requestId、经 SSE `client_action` 下发、CompletableFuture 阻塞等前端结果。曾名 WpsActionService。
  **超时是分级的**（`ACTION_TIMEOUT_SECONDS`，默认 30s）：整文档装载/导出/三方合并 180s，
  写入类与**读取类**同为 120s，只有瞬时交互（`collapse_selection`/`goto`/`undo` 等）还吃 30s 默认值。
  读取类是 dev-board#729 ③ 才进表的——此前全部吃 30s，而本机 telemetry 219 次桥调用里 12 次超时
  共空等 362 秒，后端日志 86 次超时里 **79 次是读取类**（find_text_locations 41、get_document_text 15 居前）。
  根因是 `doc_open_file` 是 fire-and-forget：模型「打开文档 → 立刻读」时那条读命令正撞在装载中
  （`doc_open_file_sync` 自己就给了 180s）。代价还不止那 30 秒——模型拿到失败会再读一次，
  又是一整个 LLM 往返（真机中位 80 秒）。
  **三处同表**：本表 + `frontend/src/composables/libreofficeExecutorClient.js` 与 `zetaOfficeRelay.js`
  的 `ACTION_BUDGET_MS`。**只改后端是无效的**：前端到点会自己 reject 并把错误回传，
  后端那 120 秒等不到任何东西。护栏 `EditorBridgeServiceTest`。
  **`TIMEOUT_RESULT_JSON` 里不许再点名任何读取工具**：旧文案让模型「去调 doc_get_document_text 确认」，
  而读取命令与超时的那条在同一个编辑器上排队，十有八九跟着一起超时——一次超时变成两次。
- `backend/src/main/java/com/checkba/controller/ai/EditorResultController.java` — `POST /editor-result`（旧别名 `/wps-result`）回调解锁 Future。
- `backend/src/main/java/com/checkba/service/ai/AgentOrchestrator.java` — dispatchTool 在首个 MODIFIED 工具前建检查点（~:168）；doc_open_file 后切 activeFileId（~:179）；流式 token 单发 doc_stream_data（~:1371，旧名 wps_stream_data 已摘）。
- `backend/src/main/java/com/checkba/service/ai/AgentStreamHandler.java` — 流式写入编辑器的过滤逻辑（~:69 起）。
- `backend/src/main/java/com/checkba/service/ai/DocumentCheckpointService.java` — run 级快照 `ensureCheckpoint/restore/clearForNewRun`，存 `checkpoints/{conversationId}/{fileId}_{ts}`，恢复后 sendReloadFileAction。

**前端桥接消费**
- `frontend/src/composables/useEditorBridge.js` — 编辑器无关的分发接缝（薄封装），执行器可插拔。
- `frontend/src/composables/libreofficeExecutorClient.js` — **EDITOR_ACTIONS 白名单定义处**（:15-174，2026-09-22 复核行号：数组早已超出旧标注的 :67，实测以 `grep -n '^]'` 收在 :174）+ reqId 关联的 worker port 客户端；白名单外 action 直接拒绝。
- `frontend/src/composables/useAgentStream.js` — SSE 消费：`client_action`（~:1368）；`doc_stream_data`（~:1393，单名）。
- `frontend/src/pages/project-overview/agentClientActions.js` — 命令路由中枢：`handleClientAction`（按 `action.action` / `action.tool` 分派，单名）→ `handleEditorCommand`（打 `__agent:true` 标记后调 executor）。八个读命令（`get_document_text` / `get_paragraph` / `list_revisions` / `find_text_locations` / `get_clauses` / `get_outline` / `get_cursor_context` / `table_read`）的成功对象回执附 `sourceFileId`（dev-board#1097、#3140：派发那一刻经 `resolveLibreExecutorFileId` 从实际 executor 反查，等待期间用户切 tab 不跟随；查不到明确 null，不猜；worker 原结果浅拷贝不就地污染，失败/无关命令不带身份；boot 等待在捕获之前，流程不退化）。回归 `tests/project-home/agent-read-source-file-id.test.mjs`。
- `frontend/src/zetaoffice/public/office_thread.js` — worker 端所有 action 的真实 UNO 实现 + UI_COMMANDS 白名单（:321-332）+ 修订机制。
- `frontend/src/utils/toolDisplayNames.js` — 工具名→中文显示名映射表（NAMES 表 :8-97）。**新增工具必须同步加中文名**。
