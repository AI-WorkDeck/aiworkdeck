---
name: plugin-system
description: 插件系统领域（具体插件实现）。任务涉及尽调/脱敏/股东大会等业务插件、skill 定义与注入、PluginService/SkillRegistry/SkillRouter、动态 JAR 插件时，先读本文档再动代码。
---

# 插件系统 领域地图

职责边界：各具体业务插件与插件/skill 运行机制。不含插件市场页与 registry 同步（plugin-marketplace 领域），不含左栏 UI 本身（sidebar-shell 领域）。

- **开放标准 `SKILL.md` 法律技能互操作与三项双语内置法律技能（dev-board#2565）**：`service/ai/skill/SkillMarkdownPackageService` 负责解析/导入/导出开放标准 `SKILL.md`（兼容 `mike-skills` frontmatter、`references/*.md` 与 `table-columns.yaml`），严格只做声明式纯文本指令、绝不执行或落盘脚本（`skippedScripts` 明示）、`SafeConstructor` 防 YAML 炸弹、拦截路径穿越/符号链接逃逸/超大文件，并保留 `provenance`/`author`/`license`；`SkillRegistry.parseSkillDir` 亦支持直接落入 `skills/<id>/SKILL.md` 目录扫描。端点在 `SkillController`（`/api/skills/import/skill-md{/preview,/zip}`、`GET /api/skills/export/skill-md?id=`、`/api/skills/import/tabular-skill`，无新增未探查 `{id}` 路径变量）。前端入口在 `MarketSidebarPanel.vue` / `MarketPane.vue`（`SkillMdImportModal.vue`）与 `MarketDetailPane.vue`（导出 `SKILL.md` + 溯源行 + 导入技能卸载），表格审阅 `official-plugins/tabular-review/web/skill-md-playbook.js` 支持零 AI 成本直导 `table-columns.yaml` / `SKILL.md`。同步新增 3 个 IDE 原生双语内置法律技能：`citation-hallucination-audit`（引文与事实核验）、`closing-cp-checklist`（交割先决条件清单）、`deal-issues-list`（交易争议与修订清单），均 `tool_policy: passthrough`、`languages: [zh-CN, en-US]`。回归：`SkillMarkdownPackageServiceTest`、`SkillControllerSkillMdTest`、`BuiltinSkillsTest`、`frontend/tests/market/skill-md-import-export.test.mjs`、`official-plugins/tabular-review/tests/skill-md-playbook.test.mjs`。

## 四类插件形态

1. **内置面板型**：前端组件直接内嵌 project-overview.vue 面板区，无启停开关，靠 `leftSidebarPlugins.js` 静态配置 + 角色过滤（`getPluginsForUser`，CLIENT 角色只见 dd-files）。
2. **Skill 型**：后端 prompt 包（skill.yml + prompt.md），对话关键词触发。
3. **动态 JAR 插件**：plugins/ 目录下 manifest.json + JAR，前端用 PluginPane iframe 承载。
4. **原生资源包（native pack，2026-08 立项）**：重资源（脚本运行时/平台二进制/静态资产）的运行时下载分发，规范 `docs/NATIVE_PACK_DISTRIBUTION.md`。后端 `service/pack/NativePackService` + `/api/packs`；skill.yml 用 `requires_pack: <packId>` 声明依赖；落盘 `~/.aiworkdeck/packs/<id>/<version>/` + `current.json` 原子指针。首个对象是诉讼可视化（litviz+graphviz+drawio）。

**「面板型插件在广场里启停」的体验对齐（2026-08-19，PR#433）与真下载分发的关系**：诉讼可视化、会议录音、脱敏这几个左栏面板靠 `enabled_by_default:false` + `requiresSkill` 门控在广场呈现「安装/卸载」。资源随包在场时，「安装」仍只是 `POST /api/skills/{id}/enable` 翻启用位（不联网）；skill 声明了 `requires_pack` 且资源不在场（新版本已从安装包摘除、或老用户升级后资源随 .app 替换消失）时，「安装」会先走 `/api/packs/{id}/install` 下载资源包（字节级进度）再启用，后端启动时对「已启用但资源缺失」的 skill 自动补下载。随包资源优先于 pack（老用户不强迫重下）。

## 现有插件清单

**通知与保留审计（dev-board#2576）**：`TabularNotificationService` 复用 `MessageCenterNotice` 持久化指派、成员提及、回复、至少 10 文件运行结束通知；批量指派仅投递一条（改动行数及首行目标），评论复用一次成员/用户快照并按种类分批投递（每批最多 100 收件人）；仅活跃非 CLIENT 项目成员可投递和读取，移出项目后立即拒绝。`TabularMessageCenterSource` 只在本地模式将通知投影到已有消息中心，不上传本地项目 ID；列表按项目缓存权限，只解析展示页目标并逐条隔离坏数据。`tabular.notifications.list/read` 桥由宿主绑定 plugin/project，目标 `{tableId,fileId,columnId}` 可跳到格子。重名提及用 `@[显示名](userId)`，普通 `@显示名` 仅匹配项目内唯一姓名。`TabularAuditExportService` 按 ULID 游标取完整事件（每页最多 500，`next` 继续），`audit/export?format=csv|json` 流式导出；插件导出菜单亦可在 Excel 附审计工作表，单格超 32,000 字分连续行保留全文。删表监听器与文档删除同事务，审计仅写 `archived_at/archived_by`，不删除；已删除表仍能按原 tableId 在项目权限内导出。部署迁移 `db/migration/tabular_audit_retention.sql`，历史已截短事件无法补回。服务端文案 `i18n/tabular.json`，插件 20 语言词条同步；真实 500 文件基准入口 `scripts/benchmark/tabular-fixtures.py` / `tabular-live.mjs`，需显式授权与独立运行目录；实测及费用口径见 `scripts/benchmark/BENCHMARK-2026-12-20.md`。本次基准发现目录失败后重复刷新，`PlatformModelCatalog` 增加 30 秒旧缓存冷却（不跨凭据，用条件替换保护并发新快照），回归 `PlatformModelCatalogTest`。新增测试为 `TabularCollabServiceTest`、`notifications-audit.test.mjs`、`notifications-layout.test.mjs`、消息中心导航及 SDK 桥测试。

**表格审阅（Stella 对齐，2026-11；0.2.0 按 dev-board#2506 重做为「表格优先」，0.2.1–0.2.3 修真机录制 1–3 轮，0.3.0 按 dev-board#2556 / #2557 / #2558 升级 2,500 份规模 / 增量同步 / 10 行试跑 / DRL 导入生列 / 条件依赖列 / 单列参考标准 / 文件组 / 表格问答与批量改表及一键尽调报告 / 按行指派律师 / 格子评论与操作审计日志 / 显式锁定与风险标记 / 对外安全只读分享；旧名「表格化审阅」已统一掉）**：`official-plugins/tabular-review/` 0.3.0，纯 Web 插件（`file_read/file_write/ai`，工作区视图），`minHostVersion` 仍写 0.81.0（发版提交再抬），在没有 `docs.*` 的宿主上只显示升级提示。**Track C 协作与对外只读分享（dev-board#2558）**：后端独立表 `tabular_row_assignment` / `tabular_cell_comment` / `tabular_audit_event`（append-only 不可篡改）/ `tabular_table_share`，服务 `service/tabular/{TabularCollabService,TabularShareService,TabularShareRateLimiter}`，控制器 `controller/tabular/{TabularCollabController,TabularShareAdminController,TabularSharePublicController}`，对外静态只读页 `resources/static/tabular-share/{index.html,share.css,share.js,share-l10n.js,xlsx.js}`（路由 `/share/tabular/{token}` + 公开只读接口 `/api/public/tabular-share/{token}/{meta,access}`，严格安全头 `no-store`/`DENY`/`no-referrer`/`noindex`/严格 CSP）。安全边界：① 按行指派严格校验活跃非 CLIENT 项目成员（拒绝非成员与 CLIENT），写操作记入 `ASSIGNEE_CHANGED` 审计；② 格子显式锁定（`rv.locked === true`）在前端与服务端 `ExtractionRunService.start` 双端生效，防重跑覆盖；③ `ExtractionRunService.writeCells` 通过可选 `TabularAuditHook` 自动写入 `AI_EXTRACTED`/`AI_RERUN`（带模型名与时间戳）；④ 对外分享仅项目管理员（`OWNER`/`ADMIN`）可创建/列举/吊销，非管理员（`PARTICIPANT`/`READ_ONLY`）、`CLIENT` 与跨项目用户一律回 HTTP 403；⑤ 分享令牌为 256-bit 随机串，仅落库 SHA-256 哈希，完整链接仅创建时返回一次；可选密码走 BCrypt(10) + 每 `(IP, tokenHash)` 5 次失败锁 10 分钟（HTTP 429）；到期或吊销立即 HTTP 410；⑥ 严格列白名单与字段投影（`SNAPSHOT` 冻结快照 / `LIVE_APPROVED_ONLY` 仅已确认或修改），绝不暴露未选列、原始路径、其他表/文件、内部评论、审计日志、内部备注、用户邮箱/手机号/ID 与负责人。桥方法 `tabular.*` 经 `frontend/src/utils/pluginDocsBridge.js` 与 `services/pluginDocsApi.js` 转发，`PluginDocService` 删表时通过多监听器一并清理。**随宿主内置（dev-board#2506）**：在 `PluginBundledInstaller.IDS` 与 desktop `extraResources`（manifest/web/l10n）里；`web/awd-plugin-sdk.js` 是 SDK 的逐字副本，由 `node scripts/sync-bundled-sdk.mjs` 写出、`frontend/tests/plugin-sdk/sdk-parity.test.mjs` 守着（`build.sh` 打 zip 时仍从 `sdk/plugin-sdk/` 取，不会重复）。内置安装不覆盖从广场装的同名包，所以新版本还得同时上架广场。表存宿主文档库 `docs.*`（`kind: tabular-review.table`，条目 `meta` / `view` / `col:<id>` / `row:<fileId>` / `rv:<fileId>:<colId>`），逐份读取与作答由宿主 `extract.*` 运行，原文上下文取 `extract.passage`，DRL 解析走 `extract.parseDrl`，登录走 `ai.status` / `ai.signIn`；本版 SDK 无糖衣，一律 `awd.call`。界面在 `web/panel.js`，纯逻辑在 `web/table-model.js`（上限 2,500 份文件 / 50 列 / 100,000 格；`promptHash` 记忆化且带 `dependsOnColumnIds` / `playbookFileId` 时追加 `[deps, playbookFileId]` 与宿主 `ExtractionColumn.promptHash` 逐字节一致；增量同步 `detectNewFiles`、`dryRunTargets`、`autoGroupBySubfolder`/`mergeRowsIntoGroup`/`ungroupRow`、DAG 环检查 `wouldCreateCycle`），行虚拟化 `web/grid.js`（O(1) `rowIndex` 映射 + 重叠滚动 DOM 节点原地复用），Word 写出器 `web/docx.js`，DOM 只经 `web/ui.js` 用 textContent 拼。**0.3.0 关键契约**：`extract.start` 扩展可选 `fileGroups`（主 fileId → 按时间顺序排列的成员 fileId 数组，引文返回成员 `fileId`/`fileName` 供「在原文中打开」直跳对应文件）与 `dependencyValues`（已跑依赖列或律师覆盖值，供条件依赖列跳过/作答；依赖格未约定或失败时宿主写 `failure.class = 'dependency_skipped'`，前端 `c-skipped` 静音呈现而不标整行失败）；`col:<id>` 可选 `dependsOnColumnIds`（最多 5 个，禁环）与 `playbookFileId`（项目内参考标准文件，受项目读权限门控）；`meta` 存 `lastSyncedAt` 与 `syncScope`；桌面端插件 `files.download` 不再传入项目目录，默认落到系统「下载」（回退桌面）以防触发数据室脏标记；`加入并运行这一列` 经 `beginOptimistic` 立即切到运行中/停止态，消除 `运行 N 格` 闪烁。**地雷**：运行从不写律师层，已确认 / 已修改的格子在 `extract.start` 里进 `skip`，单格「重跑」对锁定格不提供；`promptHash` 必须对**实际发送的列对象**按宿主算法算（常规列 `JSON.stringify([title, prompt, type, choices||[], guidance||''])`，带依赖或 playbook 时追加 `[dependsOnColumnIds, playbookFileId]` 的 SHA-256 前 32 位，插件自带纯 JS 实现，sandbox 里不依赖 crypto.subtle），改了问题而没重跑时宿主不知道，插件自己比较标「待重跑」且不清空旧答案；表宽必须写成各列之和（`table-layout: fixed` 在 `width: max-content` 下会被长答案撑开列，真机上撑到约 690px），横向滚动按列宽算并在冻结列边上对齐列首（最后几列靠 `.g-pad` 定位点补表尾空白）；标题行的全表合计优先用宿主 `extract.status` 的 `run.tableCost`（宿主数全表所有运行，但只加同币种、别的币种静默跳过，所以插件账上有别的币种、或宿主 `tableCost.excludedRuns > 0` 时不叫全表合计）；宿主带 `cost.ocr` / `tableCost.ocr: "billed_separately"` 时扫描件识别另行计费、不在金额里，标题行花费后写「不含扫描件识别（另行计费）」，但只在表里有扫描件时写（宿主不标识别成功的扫描件，插件只能看 `no_text_layer` 失败，加上本次打开面板以来见过的 `S.scanSeen`，重开面板后识别成功的扫描件不再算）；插件自己的花费账（`run:<runId>` 条目）只在老宿主没有 `tableCost` 时用于显示（只有格子上的 `runId` 都在账上且同币种才叫合计，否则写「已记下的 N 次运行合计」；账写失败只有 `permission_denied` 才当只读，其余下次一并补记）；`value.check:{note}`（引文没直接写明答案）与 `verified:false` 一样算「需核对」（计数、筛选、导出状态），但不改是 / 否（格子仍写「是」带需核对标签，律师不用修改就能确认）；宿主的 note 只写中英文，界面一律显示插件词条 `panel.side.checkNote`（悬停、右侧栏、导出理由）；`conflict.kind:'amended'` 的原条款一律经 `M.oldQuotes`（去掉与答案引文相同的，兼容老宿主把答案引文抄进 `conflict.quotes`），空列表不显示「原条款」；`files.download` 回 `saved:true` 时宿主自己提示存放位置，插件不再说「已开始下载」，`cancelled`（用户关了另存为）静默；「在原文中打开」对一段之内、`occurrence` 为 1、不含「…」（宿主把多段拼起来的引文不是原文）且包含定位句的引文发全文（宿主按词边界截短），其余仍发 `locator.quote`（宿主的 occurrence 数的是定位句出现的次数）；重读后仍读不了时，只有「OCR 没开」（`ocrOff`）且运行语言等于界面语言、又是中英文时才直接写宿主的 `files[].failureDetail`（只有这一句宿主按运行语言写，繁体也转），其余一律按失败类用插件自己的词条；`extract.passage` 与 `docs.*` 共用宿主每分钟 300 次额度，导出取上下文每分钟最多 120 次、遇 `quota_exceeded` 即停且不缓存成取不到（只缓存 `not_found`），右侧栏与导出同一个 `before` 长度；扫描件是否「OCR 没开」靠宿主 `no_text_layer` 的固定说法里有没有「识别失败」区分（宿主若改说法或加字段要同步 `table-model.js` 的 `ocrOff`）；`basis:'not_read'`（没读全 / 失败）绝不能显示成「未约定」；`run_in_progress` 带不回 `runId`（SDK 只复制 code/message），改用 `extract.status({tableId})` 接上；中断的运行不自动继续。有筛选、查找或排序时 `refreshAfterData` 不增删、不挪动行（只去掉已不在表里的行），差几行记在 `S.drift`、计数行给「刷新筛选」，只有用户改筛选或点它才重算（film r2 #13/#15；宿主在窗口回到前台、刷新文件时发的 `files.changed` 也一样，有筛选时走 `refreshAfterData` 而不是 `renderGridRows`，review-2414 #1），选中行不在表里时 `fixSel` 移到第一行或关右侧栏；修改框打开时重画右侧栏会把原来的 `.edit-box` 节点放回去（不换掉输入框），保存 / 取消 / 是否三段在 mousedown 上 `preventDefault` 不夺焦点（film r2 #12）；问题栏「加一列」放在 `.side-foot.stack`（不随清单滚动，film r2 #14）；设置页预估调宿主 `extract.estimate {fileIds, columns, language, tableId?}` → `{calls, cents, currency}`（宿主的确切参数名以宿主 PR 为准，回 `unknown_method` 后不再问；只有 `invalid_params` / `permission_denied` 才把这组选择记成没有预估，超时等临时错误下次再问），OCR 按钮调 `ui.openSettings {section:'ocr'}`（`unknown_method` 时收起按钮并记进插件 KV `noOpenSettings: {caps}`，`caps` 是握手 `context.capabilities` 的 JSON，能力表变了才重新给按钮）；右侧栏原文段落用 `M.passageParts`（PDF 只接引文所在句子的那几行：前文停在上一个句末、空行或标题行，后文只在引文没到句末时跨行、到第一个句末且不跨进下一条——全部接上会把「第七条 违约责任」接进正文，review-2414 #3）。`web/xlsx.js` 是导出 Excel 的写出器（0.2.2 加了可选 `widths`），`web/review-core.js` 不再被本插件界面使用，两者都被 pitch-materials 逐字节复用，改动须同步并抬 pitch 版本。旧 0.1.2 的插件 KV 表第一次打开时导入「审阅表（旧版迁移）」后清掉 KV。测试：`tests/web-panel.mjs`（JSDOM + `tests/lib/fake-host.mjs`）、`tests/film-r1.test.mjs`、`tests/film-r1-host.test.mjs`、`tests/review-2408.test.mjs`、`tests/review-2408-b.test.mjs`、`tests/review-2409.test.mjs`、`tests/film-r2.test.mjs`、`tests/film-r2-layout.test.mjs`（后者要 `CHROME_PATH`）、`tests/review-2414.test.mjs`、`tests/film-r3.test.mjs`、`tests/grid-virtual.test.mjs`、`tests/scale-2000.test.mjs`（2,500×50 上限、2,200×15 性能、虚拟滚动 DOM 复用）、`tests/harvey-parity.test.mjs`（增量同步、10 行试跑、DRL 导入、条件依赖列、参考标准、文件组、零闪烁、Word 导出、OCR 设置、en-US 零中文残留）、`tests/track-b.test.mjs`、`tests/track-c-collab-share.test.mjs`、`tests/track-c-share-view.test.mjs`、`TabularCollabServiceTest`、`TabularShareSecurityTest`、`frontend/tests/plugin-sdk/docs-extract-bridge.test.mjs`、`tests/model.test.mjs`；无头截图与真机走查步骤见 `tests/README.md`。设计依据：dev-board#2506 的 phase2/ui-options/ui-spec.md、dev-board#2556、dev-board#2557 与 dev-board#2558。
- **Track B（dev-board#2557）**：后端新增模块化服务 `com.checkba.service.tabular.*`（`TabularTableReaderService`、`TabularAskService`、`TabularBatchEditService`、`TabularDdReportDocxBuilder`、`TabularDdReportService`）、撤销快照表 `tabular_batch_snapshot`、REST `TabularReviewController`（`/api/plugins/{pluginId}/projects/{projectId}/tabular/{tableId}/{ask,batch/preview,batch/apply,batch/undo,dd-report}`）及 AI 助手工具 `TabularReviewTools`（`tabular_list_tables` / `tabular_query_table` / `tabular_batch_preview` / `tabular_batch_apply` / `tabular_batch_undo` / `tabular_generate_dd_report`，归入 `ToolDisclosurePolicy` 的 `tabular` 类目，不进核心集，前两个只读工具进 `ASK_READ_TOOLS`）。前端 `pluginDocsBridge.js` 扩展 `tabular.*` 桥方法；`tabularCellLink.js` 将聊天回答里的 `[[cell:tableId:fileId:colId|Label]]` 渲染成可点击胶囊，`project-overview.vue` 提供 `openTabularCell` 打开表格审阅并经 `sidebar.command`（`focus-cell`）滚动选中对应格与出处栏。插件 `rv:<fileId>:<colId>` 支持 `flag`（`red`/`amber`/`green`）、`flagReason`、`batchValue`/`batchShort` 与 `batch` 元数据；默认严格跳过律师已修改/已确认锁定格，除非显式勾选覆盖；每次批量写入生成 `TabularBatchSnapshot` 支持一键撤销；`xlsx.js` 支持可选风险底色（与 `pitch-materials/web/xlsx.js` 保持逐字节同步）。一键 Word 尽调报告严格按 `chinese-word-format-gate.md` 排版并经 `ProjectFileService.createFileWithContent` 直接落盘到项目目录（默认 `尽调报告/`），支持立即打开。回归：`TabularAskServiceTest`、`TabularBatchEditServiceTest`、`TabularDdReportServiceTest`、`official-plugins/tabular-review/tests/track-b.test.mjs`、`frontend/tests/chat/tabular-cell-link.test.mjs`。
  - **地雷（批量改表的原子性）**：`TabularBatchEditService` 的 `apply` / `undo` 把格子写入与撤销快照放在同一个事务里（`PluginDocService.inDocTransaction`），任何一步失败整批回滚、`apply` 失败时预览可原样重试。`PluginDocService.patch` 在外层事务里只是加入事务，它自己的文档锁在提交前就放掉了，所以跨多次写入必须用 `inDocTransaction`（文档锁持有到提交之后），不要自己套 `TransactionTemplate`。回归在 `TabularBatchEditServiceTest`（默认跑桌面版 H2 文件库参数，`-Dtest.pg.url` 跑 PostgreSQL）。
- **引导式建列、枚举/格式/人工列、全表审阅指令、逐列语言与团队模板（dev-board#2574，P1-3 / P2-2）**：后端新增独立服务 `TabularColumnAuthoringService`（`extract.suggestColumns` / `extract.improvePrompt`，随机分隔符防注入、按 `projectId` 隔离样本文件）、实体与服务 `TabularTemplate` / `TabularTemplateRepository` / `TabularTemplateService`（`tabular.templates.{list,save,delete}`，`project`/`team` 范围严格按活跃非 CLIENT 项目成员隔离，团队模板剥离项目私有 `playbookFileId`）与控制器 `TabularAuthoringController`。`ExtractionColumn` 扩展 `manual` 类型（`ExtractionRunService` 跳过 LLM 抽取并允许下游依赖列经 `dependencyValues` 含 `title` 引用律师手工录入值）、`outputLanguage`（注入逐窗/合并提示词与 `YesNo` 文案）、`dateFormat`（`iso`/`zh`）与 `amountFormat`（`original`/`wan`/`currency`，仅展示与导出格式化、不使已付费抽取失活）；`ExtractionRun` 持久化 `tableInstructions`（注入逐窗与合并提示词，与 `outputLanguage` 一并参与 v2 `promptHash` 计算且对未设字段保持旧哈希逐字节兼容）。插件独立模块 `web/column-authoring.{js,css}` 承载「AI 建议列」「优化问法 + 撤销优化」、自定义枚举芯片编辑器、日期/金额格式选择器、人工列直接录入、全表审阅指令折叠区与团队模板保存/新建选用/无损合入；20 语种全量令牌化。回归：`TabularColumnAuthoringServiceTest`、`TabularTemplateServiceTest`、`ExtractionAuthoringFeaturesTest`、`official-plugins/tabular-review/tests/column-authoring.test.mjs`、`official-plugins/tabular-review/tests/column-authoring-chromium.test.mjs`。
- **0.3.3 信任与正确性修复（dev-board#2572，源自独立 Codex 审计 7 P0 + 4 P1）**：① `TabularAskService` 移除 40k 字符静默 `break`，改为全量分块 + 多层分级归并（`hierarchicalReduce`），精确返回 `totalRows/scannedRows/truncatedRows/failedChunks/truncatedCells/chunksUsed/reduceRounds` 并输出部分覆盖与长文本截断提示；② `TabularBatchEditService` 解除 40×20=800 行隐式截断，全量分页扫描、严格校验写回/筛选 JSON 结构与旗标值并披露 `totalCandidates/inspectedCount/failedCount/uninspectedCount/failedRowIds/plannedEditCount/nextOffset`，NL 筛选区分「不匹配」与「解析失败/未知」；③ `TabularTableReaderService` 统一 `EffectiveCell` 的显式锁（`rv.locked=true`）、实时文件/文件组/Playbook 版本指纹、列 `promptHash` 与传递/批量依赖列过期、以及有效确认校验，并用标量 JPQL 绕过 JPA 一级缓存做分页一致性校验，保留 `QuoteRef.fileId/fileName/sourceVersion` 贯通 Ask/DD/外部分享；`TabularCollabService.lockedCellKeys` 与 `TabularShareService` 均改用完整分页加载（消除 10k/20k 截断）；④ `TabularDdReportService` 与 `TabularDdReportDocxBuilder` 将审阅状态与风险评级分栏（`none`→「未评级」，未读→「未审阅」，部分复核标 `部分复核（X/Y）`，正文含红旗措辞未标旗→「待复核」），取消执行摘要 30 格截断并对 >120 项做全量分层摘要、表头段落强制 `<w:keepNext/>`、支持可选委托背景参数并仅精准过滤软件 OCR 设置/计费提示；⑤ 插件 `confirmCell` 确认批量归类格时冻结 `batchValue`/`batchShort` 与 `confirmedValue` 溯源，取消确认保留批量值，`sideAsk` 新增「宽屏展开」（保持键盘焦点）与紧凑短名引用胶囊。新增回归：`TabularTableReaderServiceTest`、`official-plugins/tabular-review/tests/audit-033-regressions.test.mjs`。

**Summit Legal（原 AI Firm；1.0.15 起按所有人 12-12 更名，各语种只叫「Summit Legal」，不加「律师端 / Lawyer Desk」——#2056 的禁词规则仍有效，`tests/plugin.test.mjs` 守着；图标为 Summit Legal「Open ridge」标，取自 Summit Legal 标志定稿；不得把 Summit Legal 写成律所、律师或法律意见提供方，律师来自独立律所金杜 / King & Wood。2026-11 原名 Venture AI 律师端，1.0.5–1.0.14 叫 AI Firm，pluginId `aifirm-partner` 不变，dev-board#2056）**：`official-plugins/aifirm-partner/` 0.9.0，Web 工作区（全局）+ 侧栏卡片（全局）+ 插件 JAR，最低宿主 0.88.2。连接 `https://ai-firm.aiworkdeck.com` 的 `/api/portal/*`（办公室作参数，取 `web/firm.js` 的 offices；1.0.5 起只有 sv：2026-11-28 Draft AI 拆分后服务器对 AI WorkDeck 律师只开美国所，office=tw 的 preview/lead/matter 返回 404 unknown_office。firm.js 由 AI Firm 仓 build-plugin.mjs 从 firms/claws.json 生成，两边要一致），律师以 AI WorkDeck 账号登录、由该服务批准。JAR 两个工具 `aifirmPartnerPutDocx` / `aifirmPartnerReadDocx` 均 `agent:false`（只供面板 `tools.invoke`），经 `PluginHost.files()` 把案件最新版 .docx 放进项目（同名不覆盖）并读回；「在 AI WorkDeck 中编辑」依赖宿主 `openProjectId` + `ui.openWorkspace({ projectId })`（`context.capabilities` 探测），旧宿主隐藏该入口。文案口径（所有人 11-27）：律师只「标记已审阅」（Mark reviewed），最终由客户决定；任何语种都不写 finalise/审定/定稿，也不写律师「签署」（`tests/plugin.test.mjs` 守着）。1.0.6 起（dev-board#2069）：`GET /api/portal/matters` 答 `desk: 'firm'` 时为律所自有工作台——不显示线索市场、通行证到期、补全资料提示与 KPI 行，状态页签带计数，操作栏只有一个按状态的主按钮（接受案件 → 与客户共享修改 → 应用修改 · 标记已审阅），其余收进「更多」；两张清单统一叫 Open points / For the lawyer to verify（待商定事项 / 待律师确认）。1.0.7 起（#2069 B4）：案件顶部「对话摘要」（AI 在客户申请审阅时生成，服务器 `deskReview`，含空/加载/失败态与重试），每条待商定事项、待律师确认、客户问题下折叠一条「AI 建议」（修改前→修改后、理由、依据），律师可接受/拒绝/修改/撤销（`matterReviewPrepare` / `matterReviewDecide`），接受与修改的汇入「待与客户确认的修改」；不改动草稿（共享给客户与应用修改属 B5）。1.0.8 起（#2069 B3b，自 feat/aifirm-us-framing 移植 `web/framing.js`，不含录音）：sv 办公室多一个「方案沟通」页签（律所工作台也显示）——AI 通话前简报、客户只提了时间时由律师确认、通话记录→AI 框架与文件清单→发给客户、按清单起草的文件逐份 AI 核对；客户自助预约（或律师确认）的通话自动在律师一次性选定的项目日历里建 MEETING（`calendar.create`，键 = 案件 id@时间，存插件 storage `frCalendar`，不重复）并发消息中心通知（`notifications.publish`），未选项目前只通知不写日历。新操作 `svConfig`（GET /sv/api/matter/config，取模板目录）。1.0.9 起（#2069 B5）：「待与客户确认的修改」可一键共享给客户（`matterReviewShare`，状态转待客户回复），客户在 AI Firm 页面逐条批准或提意见，桌面实时显示回复；全部批准后主按钮「应用修改 · 标记已审阅」（`matterReviewApply`）由服务器把修改写成下一版（Word 文件为修订标记 + 理由批注），随即打开标记已审阅对话框；共享后律师又改了决定则主按钮变「重新共享修改」。框架沟通页一次只有一个主按钮（确认时间 → 简报 → AI 计划 → 发给客户）。回归：`./official-plugins/aifirm-partner/build.sh`。

**投标与提案（Pitch，2026-11）**：`official-plugins/pitch-materials/` 0.1.0，Web 面板（工作区视图）+ 插件 JAR + 技能，权限 `file_read/file_write/ai/lawfirm`，最低宿主 0.81.0，**不改宿主**；源码交付不代表已上架。JAR 唯一工具 `pitch_materials_action(action, json)`（`PitchTools`）：库与招标对照表存插件设置（`plugin.pitch-materials.library.u<userId>` / `matrix.u<userId>.p<projectId>`，SystemSetting，**按用户隔离**，团队服务器上也不跨用户/律所；服务器 MySQL 的 TEXT 只有 64 KB，所以按 UTF-8 ≤60 KB 分段存一代新键 `<key>.g<代>.<i>`，最后才把主键改成 `#g<代>:<段数>`，旧代清空；宿主设置调用每插件 60 次/分钟、全用户共享，库上限 1 MB，配额中途用完时主键仍指向上一代完整内容）。**对话里的调用（`ToolCall.conversationId` 非空）结果会进模型**：`library.get`/`quote.compute` 只给脱敏视图（去 `client`，除 id/clientAlias/source/kind 外所有文字字段递归换对外称谓），`generate` 只回 `leakCount`，`library.save/export` 回 `panel_only`（防招标文件注入指令清空/外泄库）；面板直调端点 conversationId 为空，`Quote` 整数分算报价与人民币大写，`Ooxml` 只用 JDK zip+DOM 填 Word/PPT 模板（**必须用 `DocumentBuilderFactory/TransformerFactory.newDefaultInstance()`**：宿主类路径上的 XML 实现不支持安全开关，`newInstance()` 在真宿主里直接抛错而单测发现不了；数据值里的花括号先换成私用区字符再填，防库/招标文本被当占位符；内容控件 w:sdt 里的段落组也展开，填不了的列表占位符报进 unknown）（`{{字段}}` 先按段落合并被拆开的 run；列表字段在表格行里逐行复制、在连续段落里整组复制、PPT 表格外则整页幻灯片复制，复制页去掉备注页关系；PPT 表格增行后下方形状随之下移），字段表单一出处 `Fields.java`（README 同步）。生成结果写当前项目「投标材料」（`ConflictPolicy.RENAME`，SPI 无覆盖写，所以库不放项目文件）。对外模式（默认）客户名换「对外称谓」，所有文本字段里出现的真实客户名一并替换，生成后对全文做真实客户名泄露检查（`leaks`）；面板另可调「文件脱敏」服务（`sensitive.preview/redact`，排除姓名与公司类型，真实客户名作自定义词）出脱敏副本。招标对照在 Web 侧：`web/review-core.js`、`web/xlsx.js` 与表格审阅**逐字节相同**（`tests/core.test.mjs` 守着，改一边要同步另一边），`web/pitch-core.js` 做抽取/对照提示词与解析——引文找不到原文的要求保留但标「原文未核验」（漏要求比多要求代价大，与表格审阅「丢弃」口径不同）、对照只接受库里存在的 id、「满足」却无依据降为部分满足、律师改过的行不被重跑覆盖；送模型的库摘要只含对外称谓不含真实客户名。从律所管理导入走 `lawfirm.request('overview')`（只在桌面 local-mode 可用），已立案/已结案事项进业绩，重复导入不覆盖律师补的对外称谓/角色/简介。错误一律回 `code`，面板按 `panel.err.<code>` 翻译（`tests/l10n.test.mjs` 校验 JAR 里每个 code 都有词条）。回归：`./official-plugins/pitch-materials/build.sh`（node 测试 + `mvn verify`，`PITCH_DUMP=<目录>` 时 `PitchToolsTest` 写出生成的 docx/pptx 供 LibreOffice 渲染目检）；示例模板与虚构测试数据由 `templates-src/make_templates.py`（python-docx/python-pptx）生成。

**投标与提案 0.2.0：个人经验积累与分享（2026-11，依赖律所云端底座 #1563）**：后端 `service/pitch/PitchCloudFeature`（律所云端功能 `pitch`，`pluginIds` = pitch-materials，开关名称由 `names()/descriptions()` 提供），实体 `pitch_shared_entry`（作者、localId 唯一、scope team/firm、teamIds、includeClient、payload 白名单字段、@Version、撤回即清空 payload）与 `pitch_entry_use`（使用人、材料名、时间）。动作 `pitch.context/share/withdraw/mine/search/recordUse/usage`；**可见性只在服务端判断**：同律所 + （firm 或 查看人团队与条目团队有交集，团队每次检索经 `LawFirmAuthority.scope` 现查）；只能分享给自己当前所在团队，多团队必须明确选；真实客户名只在勾选时存；recordUse 只记可见的别人的条目；usage 只给作者。工作记录：`service/activity/WorklogSummaryService`（本人 + 指定项目，按月/类别小时数与用时最多的文件，毫秒累计换算小时），REST `GET /api/activity/project-summary`，宿主服务 `worklog.summary`（`services.json` 与 `HostServiceRegistry.TABLE` 同批改，权限 `worklog_read` 已加入 `PluginService.KNOWN_PERMISSIONS`，市场页显示 `market.permWorklogRead`），面板经 `PluginPane` 的 `worklog` 委托调用。插件侧：分享设置存在条目的 `share` 字段（scope/teams/includeClient/cloudId/version），保存后再同步云端，失败还原分享设置；同事条目以 `x:<id>` 并入工作库（`withShared`），生成时作为 `externalCredentials/externalLawyers` 传给 JAR（只收 x: 开头、白名单字段，合并后统一脱敏），成功后 `pitch.recordUse`。回归：`PitchCloudFeatureTest`、`WorklogSummaryServiceTest`、`HostServiceRegistryTest`、插件 `build.sh`。

**项目沟通助手（dev-board#1423/#1424）**：`official-plugins/project-im/` 0.2.0 使用宿主 `im.request` 的 `agentScopes/ensureAgent/agentInfo/agentReply`，最低宿主0.69.0；源码交付不代表已发布。产品层级仅律所→团队→项目；`imDirectory.organization` 是旧桥字段，实际来自 `team`，用户文案必须叫团队。插件和 `PluginWorkspaceSummary` 以会话优先、通讯录折叠，`projectColleagues` 展示当前项目成员。

- 云端 `ImAgentService`：每层级共享群唯一绑定，另按用户绑定 `AGENT_DIRECT` 私聊。项目UUID仅用于群归属，不授予项目或群访问权；项目群非成员须邀请码，团队/律所群按 `MemoryOrganizationGateway` 每次复核。AI 为 `actorType=AGENT` 的系统参与者，不注册User；旧消息无actorType按真人处理。`ImAgentTurn` 持久保存请求状态，以原消息ID幂等，模型在事务外执行，发回前复核成员和附件可见性。
- 宿主 `ImScopedAgentHost` 验当前项目与账号，仅为匹配项目的私聊调用 `ImPrivateProjectContext`，丢弃插件传来的 `projectContext`。项目身份由 `ImProjectFiles` 复用 Git 内 `项目沟通/项目标识.json`，不能直接用克隆后会重新分配的数据库 `Project.uid`。**打开消息中心或项目群聊时的 `agentScopes` 只读不写（QA D15）**：未关联云端项目时走 `previewIdentity`（有标识文件读文件，没有就回 `ProjectCatalogService.ensureProjectUid` 的值，只落数据库、不进项目文件），标识文件要等用户点开项目助手（`ensureAgent`）、关联会话（`binding`）或归档/导入时才由 `ensureIdentity` 写入，两者给出同一个 uid。**项目群聊面板打开时也不再自动 `ensureAgent`（插件 0.2.9，QA D15 第二轮）**：已有项目助手私聊就直接选中接着聊，没有时留在左侧「项目助手」入口等用户点。护栏 `ImScopedAgentHostTest.catalogueCombinesOnlyCurrentProjectAndAuthorizedRemoteScopes`、`ImProjectFilesTest.previewingTheIdentityNeverWritesIntoTheProjectButMatchesWhatIsLaterRecorded`。身份初始化需要插件 `file_write` 及内部成员写权限；回复仅只读，无标识不阻断团队/律所助手。群不加载本机案卷；团队/律所不借当前项目ID读取案卷。私聊上下文只读当前项目档案、项目记忆索引和有界可读文件，发送前复查角色与文件权限，不使用含个人记忆的 `contextIndexes()`。共享附件仅允许 `clientVisible=true`，即使当前都是律师，也不能把内部材料答案留给后来入群的客户。
- 云端助手固定调用 `ChatModelFactory.getPlatformChatModel` 和 `TokenUsageService.recordPlatformUsage`，使用提问者平台额度，不能服从服务端全局BYOK默认或借用machine key。UI明确云端处理，与桌面模型选择独立。项目撤权只阻止后续本机资料提取；已提交云端的本轮上下文快照与会话历史不能靠本机ACL追溯收回，勿宣称即时全面撤权。
- 工作台只保留一份会话列表：`PluginWorkspaceSummary` 通过现有 `sidebar.command` 的 `host-sidebar` 指令声明可见性，插件仅接受匹配项目的声明；`sidebar.sync` 握手补齐加载时序。宿主卸载或切换时声明旧项目不可见，插件恢复独立导航；插件的通讯录按钮可展开宿主通讯录。验证须同时挂载真实摘要组件与隔离iframe，不能只看独立插件截图。
- 独立升级三件：宿主、云端后端、插件ZIP；保持原国际站拒绝和固定官方路由，不因失败回落本地IM。验证：`ImAgentServiceTest`、`ImScopedAgentHostTest`、`ImPrivateProjectContextTest`、`ImPluginControllerTest`、插件 `build.sh` 及 `frontend/tests/plugin-sdk/im-workspace-summary.test.mjs`。合成模型和浏览器桥测试不等于付费实模或正式客户端联调。

**DPIA 工作台（dev-board#1347）**：`official-plugins/dpia-workbench/` 为可选独立 JAR+Web+skill 插件，保留上游 AGPL-3.0-only 来源和报告门槛；`runtime/adapter.mjs` 把 DSH 会话换成 `PluginHost.sessions()`（plugin-api 1.3.0）。宿主 `PluginAgentSessionService` / `PluginAgentSession` 持久化插件+用户+项目绑定，提交走原生 inbox。Web `chat.open` 验证当前项目历史，`ui.openUrl` 只许 HTTPS。AI 只可调用绑定本案/冻结任务的 task，不能代点 UI 人工确认。Node/Python/LibreOffice 由设置与系统路径提供；导出保存到项目。最低宿主 0.65.0，当前源码交付不代表已签名上架或客户端已升级。验证：插件 `build.sh`、`tests/adapter.test.mjs`、上游 Node/Python 测试、宿主 `PluginAgentSession*Test`、`frontend/tests/plugin-sdk/dpia-navigation.test.mjs`；真实渲染使用临时合成 DOCX，模型替身不能称模型联调。详见 `docs/PLUGIN_SPEC.md` §18 及插件 README。

**Windows DPIA 运行环境（dev-board#1394）**：适配器子进程与 Java 环境检测入口都明确设置 `PYTHONUTF8=1`、`PYTHONIOENCODING=utf-8`，前者控制上游默认文件读写、后者控制管道协议；不能只在 CI 设编码来掩盖产品问题。Windows LibreOffice 优先命令行 `soffice.com`，再兼容 `.exe`，显式配置仍受尊重。Windows Server 普通账户实测已发现 `.exe --version` 持续超时、`.com` 正常返回，完整新包回归以验收报告为准。

**尽调清单与客户协作（dev-board#1421）**：`DdFilesPanel.vue` + `DdRequestEditor.vue` 现承载律师侧清单导入、草稿要求、AI 示例、发布、版本化提交复核、申诉与底稿/报告入口。`services/ddWorkflow.js` 独立封装新 API；`utils/ddWorkflow.js` 的状态汇总把 AI 结果与律师决定分开，异步任务按真实 job 状态轮询，网络失败仅继续查询同一任务。“补齐示例”仅叶项缺图参与，串行生成（最多一项在途），真实完成后再推进；失败保留当前项，明确终态失败才允许用户重试新任务。发布后冻结要求，复制新草稿再改；审核必须带 `submissionId` 和 `revision`，409 保留意见并要求刷新。归档只读。有子项且没有当前提交或旧上传的父节点按分类展示，不计入收件进度；已有父项历史材料仍保留审核。`components/dd/DdClientWorkspace.vue` 在完整 App 独立标签中连接受邀项目，不切主账号；旧 CLIENT 路径由 `DdClientChecklist.vue` 兼容。律师清单入口仍仅云端轨道开放。底稿导入走本机 `/api/projects/{pid}/dd-materials/import`，报告走 `/report`，两者异步任务查询 `/dd-materials/jobs/{id}`；来源文件与报告勾稽由后端维护。新增双语文案在 `locales/*/ddWorkflow.js`。 **参考图在国际站平台通道不提供（dev-board#2820）**：`ChatModelFactory.referenceImagesAvailable()` 随 `GET /api/dd/requests/{id}` 的 `referenceImagesAvailable` 下发（案件库的清单由案件库自己回答，不要改成读 `/api/ai/config`），`DdRequestEditor` 据此不显示两个生成入口；`DdAiService.example` 与 `DdAiGateway.example` 各拦一次。已生成的旧示例照常可看。

**客户材料宽窄窗口（dev-board#1475）**：`DdClientChecklist.vue` 按材料区实际容器宽度显示列表/详情双栏或单栏；窄屏返回只隐藏详情，不销毁已选材料表单，保留逐项草稿与文件。`DdClientWorkspace.vue` 在空间不足时将项目/清单改为顶部选择；材料提交期间由 `busy-change` 锁定切换，异步提交捕获原 scope，并以 `operationGeneration` 拒绝重置或卸载后的回调。验收用 `frontend/tests/dd-workflow/client-responsive-fixture.mjs` 的本地合成数据，检查 382/430/620/900 宽度及上传中连续缩放；它不等于真实客户后端或真机相机验收。

以下为旧尽调模块的历史布局，报告联通以本段新增接口为准：前端 `frontend/src/components/DdFilesPanel.vue` + `DdRequestEditor.vue`；后端 `controller/DdController.java`（/api/dd）+ `service/DdService.java`；实体 DdRequest/DdItem/DdComment + 对应 Repository。无 skill。此前与尽调报告模块（dev-board#100，EvidenceLink 驱动的底稿驱动起草）分离；现通过上述底稿导入与报告接口联通。新模块的交付件导出（底稿目录/查验计划/缺口清单，`service/DdExportService.java` + `controller/DdExportController.java` + `service/ai/tools/DdExportTools.java`）内置在主仓、不是插件，详见 `.claude/agents/ai-doc-bridge.md`「EvidenceLink 契约」节的「P2 交付件导出」小节；尽调插件本体（`dd_ingest`/句式库/表格模板/skill）仍按 P1 设计（`docs/superpowers/specs/2026-08-21-dd-p1-drafting-design.md`）规划在私有仓 `aiworkdeck-dd-plugin`，尚未落地。P3 的网核 zip 接入（`service/evidence/webverify/`，SPI `WebVerifyProvider` + 离线实现 `ManualWebVerifyProvider` + `WebVerifyImportService` + `controller/WebVerifyController.java` + `service/ai/tools/WebVerifyTools.java`）同样内置在主仓、不门控——原方案 §7 把「网核适配层」划给尽调插件，落地时按 EvidenceLink 的分层口径改为内置：它只是往 EvidenceLink 里塞 target 的又一个来源。**红线**：网核只留接口，不做自动爬取、不碰验证码与合规风险（维护者 2026-08-21 拍板），任何联网抓取的实现都不许进这个包，详见 `.claude/agents/ai-doc-bridge.md`「P3 网核 zip 接入」节。

**脱敏**：前端 `frontend/src/components/DesensitizePane.vue`；后端 `controller/SensitiveController.java`（/api/sensitive：GET /options、POST /desensitize）+ `service/SensitiveService.java`（PDF 走 PDFBox PDFTextStripper 定位坐标涂黑，Word 走 XWPFDocument 段落级文本遮蔽）+ OcrService 辅助。**skill 型门控（2026-08-19）**：`backend/skills/desensitize/`（`enabled_by_default:false`，广场启停），`leftSidebarPlugins.js` 的 `desensitize` 条目带 `requiresSkill: 'desensitize'`——照搬诉讼可视化那套模式，装了才在左栏出现。**这个 skill 背后没有 AI 编排注入的能力**（无 `allowed_tools`，因此也不写 `tool_policy` = passthrough，命中它不裁剪本轮工具集——dev-board#799 之前这里会把 `doc_*` 全部裁掉，用户说「把这份合同脱敏后再帮我改第三条」时模型只能回「我无法修改文档」）：命中触发词「脱敏」时 prompt.md 只引导模型把用户指向面板手动操作，不假装能在对话里完成脱敏；面板本身仍是直连 `/api/sensitive` 的老路径，和 AI 编排无关。`languages` 只给 `zh-CN`——`DesensitizePane.vue` 本身已 i18n 化，但策略勾选项文案来自 `SensitiveType` 枚举（label/description 只有中文，`SensitiveController` 直接拼 `"label (example)"` 无语言分支），面板核心内容英文版下会露出中文，等 `SensitiveType` 补英文文案（需要改 `.java`）再解禁双语。

**中文姓名自动识别（2026-09-11，dev-board#599，取代 #531 的手填唯一入口口径）**：用户明确要求“百家姓规则＋上下文规则”。`CHINESE_NAME` 恢复为自动类型并默认勾选；`ChineseNameRecognizer` 结合单姓/复姓、人物字段、称谓/动作、名单与独立姓名行，排除普通词、公司和地址。同文已识别姓名在其他段落复用，但公司/地址中的同名片段不跟着替换，即便这些类别未勾选。不要恢复任意 2–4 汉字全遮蔽。识别与预览、DOCX、PDF、文本处理共用 `SensitiveTextEngine`，全程本地规则，不调用模型。

- “补充敏感词（可选）”保留首屏入口，与保留词一起纠正规则漏报/误报；不再要求逐个填写姓名。旧 `customWords` 请求兼容保留。
- `SensitiveChineseNameRecognitionTest` 验证正例、普通正文误报、复姓、同文复用及复敏；原 `SensitiveChineseNameOfflineTest` 继续守住无姓名正文与 DOCX 不变。前端 `test:desensitize` 验证默认勾选与双语文案。
- 不带冒号的角色词（当事人/委托人/第三人/申请执行人/被执行人及原有的原告/被告/申请人等）后的姓名同样识别（dev-board#1964，巡检发现「委托人张晓明」「当事人王示例」漏遮）；回归 `namesAfterRoleWordsWithoutColon` 与 `roleWordsKeepOrdinaryProse`。
- 规则不保证穷尽所有姓名，少见姓名、民族姓名、英文姓名与无上下文歧义词需人工复核。不得把合成样例通过率表述为真实材料准确率。

**地址默认识别（2026-10-21，dev-board#1420）**：`ADDRESS` 在 `DesensitizePane.fetchOptions` 默认勾选，真实本地识别走 `service/sensitive/ChineseAddressRecognizer`，不再只靠 `SensitiveType.ADDRESS` 的旧字段正则。注册地址/住所/通讯地址以及有明确行政层级或门牌的正文地址，共用预览、TXT、DOCX、PDF 检测链；不跨文本行/段落，后续联系人、法定代表人等字段及常见叙述动词截断候选；`ChineseNameRecognizer` 的地址保护区也共用该范围，避免漏掉同一行的联系人姓名。MASK 只留原文行政层级（如 `XX省XX市XX区XXXX`），无行政层级的详细地址为 `XXXX`；TOKEN 把此层级写进完整唯一编号，不能拆成编号外的前缀，否则复敏会残留掩码。PDF 仍为不可逆黑框，图片/扫描内容不做自动识别。引擎版本 `SensitiveService.VERSION` 与 skill 元数据为 2.3.0，不代表桌面包已发版。`SensitiveAddressRecognitionTest` 覆盖合成字段/正文、混合楼宇/门牌、边界/负例、TXT预览生成一致、DOCX跨run/表格、唯一编号与复敏/再次处理；不能用这些样本宣称穷尽所有地址。罕见地名、外文地址、跨行地址须在预览中人工核查。

**合同常用语不是姓名或地址（2026-12-25，dev-board#2799/#2800）**：「应/须/曾/能＋副词＋动词」（乙方应自收到、应及时支付、须书面确认）由 `ChineseNameRecognizer.isWording` 按**整词清单**排除，只认清单里的原词，应自强、曾志远照旧遮；明确字段值（姓名：应先）、独占一行、后接称谓/「，男」/「的证言」/「诉」仍按姓名处理。`ChineseAddressRecognizer` 正文候选先跳过期限（「收到定金后90日内将设备运抵」），只判断后面的部分，3批、第2阶段这类数量不当门牌；期限前已出现路名、门牌或园区，或句中有「从」、花园/广场/大厦/公寓等名称时不跳，整段照旧遮，宁多勿漏。期限和数量只能用来放过没有真实地名的句子：句中有区、镇、街道、路等（`REAL_PLACE`，厂区、园区、道路这类泛指除外）时，即使没有门牌号也照旧遮。「本市、该县、所在镇」这类泛指（`GENERIC_PLACE`）不算真实地名，否则竞业条款会被遮掉地域。改这里要用不带门牌号的地名做新旧对比，只用带门牌号的地址测不出漏。加词前先跑 `SensitiveContractWordingTest`，它同时守普通条款原样和真名真址不漏。没有门牌也没有行政区划的地名（人民广场）仍不识别。

**当事人称谓与全文同名（2026-12-25，dev-board#2803）**：租赁、借款、买卖、劳动、股权、委托、担保合同与诉讼文书的称谓集中在 `ChineseNameRecognizer.PARTY_LABEL`，加称谓只改这一处；「乙方（承租人）：」「出租人为X」同样识别。规则分三层：称谓后接 `IN_CLAUSE` 里的词，能确定姓名结尾；接不认识的词，由 `unclearEnds` 按常见长度遮（单姓三字、复姓四字），最多多遮一个字，这种不进全文同名表；逗号后或句首没有称谓时只认 `PARTY_CLAUSE`，放宽它会把普通正文大片误遮。姓名在文件任何一处识别后，全文同名一律遮，不看后面接什么字（公司名、地址里的片段除外）。`AMBIGUOUS`（方可、明月、平安）既是词又可能是人名：只在有把握处遮，其余进预览的 `suspectItems` 和提示语「请核对」，不计入 `suspects`（那个数只算校验不过的号码）。没有称谓、但第二三字是常见名用字（`GIVEN_NAME`，张丽芳、应宏伟）的三字片段同样只进「请核对」；不要去掉名用字这个条件，去掉后普通正文约 8% 的行会被提示。`ORDINARY` 是正文里从不当人名的词，明确字段「称谓：值」不受它限制。公司「（以下简称“星河”）」里自定义的简称也全文遮，「甲方」「目标公司」这类角色除外。没有写明简称的公司缩写等仍靠预览核对。每次预览都带一行「自动识别可能有遗漏，请通读一遍再生成。」（`i18n/redaction.json`，20 语种，由后端 warnings 下发；放前端词条会让五个官方插件的产物过期），任何文案不得承诺姓名全部识别。「请核对」提示语只写个数、不写词本身，词由面板的 `suspectItems` 列出。加单字到 `IN_CLAUSE` 前先查它会不会是名字的末字（李英才、孙秀如）：两个长度都收得住时按长的遮（`endsCleanlyLater`），张三丰按另一个名字整体遮。**拿真实公告校过（2026-12-25）**：PDF 换行会把姓名断开、把句子中间推到行首（`isWrapped` 不当作开头）；并列名单由 `listed` 从一个已识别的姓名向两边认；董事、监事、候选人等职务算称谓。改规则后除虚构句子外，再拿几十份上市公司公告跑一遍，按出现次数看遮掉的词，「权益」这类一旦被认成姓名会全文遮。加姓氏前先查以它开头的常用词（付款、涂改、官方），常用词多的放进 `WORDY_SURNAME`，两字值要有称谓、职务或名用字才算。四字单姓值：后面跟个人信息、第二字也是姓或含名用字的整名遮，其余在「方」类称谓后只进「请核对」（多为公司简称），任何时候不许只遮四字里的三字。「先生/女士」前只有称呼（敬请王女士、市长先生）不算姓名，算了会全文扩散。回归 `SensitivePublishedDocumentsTest`（姓名虚构）。回归 `SensitivePartyLabelTest`，含 Word 表格、页眉页脚。

**编号当事人与房号回归（2026-10-27，dev-board#1544/#1545）**：`ChineseNameRecognizer` 将“被告一：”“被告（2）：”等编号字段视为人物上下文，只替换姓名，保留角色与编号；仍要求姓氏、姓名边界及公司/地址保护。`ChineseAddressRecognizer` 的明细、字段邮政细节与字段结尾规则均接受“608房”，不能因末尾房号写法未知而整段漏掉。合成起诉状覆盖跨 Word run 的姓名/住址、预览与生成计数一致、MASK 一致及 TOKEN 复敏全文还原，不能据此承诺真实语料全识别。

侧栏顺序为选择文件→选择功能（解释脱敏/复敏）→补充敏感词→自动识别信息类型→替换方式→预览/生成。一般切换功能保持用户已选文件；只有“复敏这份结果”显式选择上次生成副本及其加密映射。预览、保存与密码保护继续生效。回归：`SensitiveChineseNameRecognitionTest`、`SensitiveAddressRecognitionTest`、`frontend/tests/desensitize/*`。

**同类规则与文档边界（2026-10-27，dev-board#1547–#1551）**：明确人物字段补第三人、申请执行人、被执行人、曾用名及有限角色括注；明确姓名字段中的 2–4 字含空格候选按完整原文区间替换，复敏保留空格，不能回退成只替换半个姓名。名单上下文在后续字段处结束，避免把“单位”“曾用名”标签误当姓名。地址接受全角门牌数字，并在手机、身份证号码、编号当事人、出生日期等后续字段前截断。手机号支持全角及 3-4-4 空格/短横线分组，原始写法保存在复敏映射中。

`SensitiveDocx` 的 run 拼接不能跨 `w:br`/`w:cr`/`w:tab`；分隔节点保留在原 XML 中，预览和生成按相同片段处理。PDF 预览和黑框生成共用带行/词分隔符的坐标文本，禁止直接拼接整页文字；仅对已启用且未排除的完整手机号保留已有的跨行数字兼容。新增回归 `SensitiveDocumentSeparatorsTest`、`SensitivePhoneVariantsTest`，并扩展姓名和地址测试。PDF 字体可能把“一、文”等汉字提取为等形部首（#1552）；引擎仅对姓名/地址建立长度不变的部首规范化匹配视图，原始区间、自定义词、保留词与复敏原值不变。以上只覆盖明确结构，不能承诺任意跨行地址或无上下文姓名全部识别；PPT/Excel 自 #1897 起支持（见下）。PDF 黑框纵向范围须包含字体下降部及有限抗锯齿余量（#1553），只从基线向上用 height 会残留笔画；回归同时检查实际渲染像素覆盖和跨行框高。

**项目内自动复敏（2026-10-29，dev-board#1609；接续#1562/#1563/#1565）**：脱敏插件1.0.5移除手选恢复材料入口；用户只选择脱敏正文并输入密码。生成时保存加密材料与正文，并在正文 `ProjectFile.sensitiveRecoveryFileId` 持久关联（不暴露到普通JSON）；按ID匹配不依赖正文改名，旧文件兼容同目录精确路径查找。关联目标仍须同项目、未删除并独立通过读取权限。`POST /api/sensitive/restore` 未传恢复材料时自动解析，旧客户端显式传入仍兼容。

生成文件注册必须核对物理存储：处理临时目录与项目存储不同时显式保存字节，不能只登记或生成空模板；本机单文件的 `loose/` 路径不得用于新输出，新副本写入项目受管存储。保存/关联失败逐项尝试清理本次新文件。复敏界面保留自动加载代次守卫和同次快捷恢复，加载错误可重试；真正缺少材料时明确无法还原，并提供“选择原件重新脱敏”，清除当前编号正文避免误用。密码仅要求非空，AES-GCM/PBKDF2不变。新代码不保证找回旧版从未保存的材料。PPT/Excel不支持，PDF仍不可逆；本轮不改变编辑器内核。源码及插件产物的验证不等同正式客户端已升级。

加密 `.awd-recovery` 虽然是 ASCII 文本，也不得作为 AI 材料读取。`FileContextLoader` 的普通对话与 Agent 文件夹路径跳过它，既不列入材料目录也不占文件配额；单文件上下文、`ProjectFileTextExtractor`（含缓存前与裸字节参考）、`DocumentTextService` 全文索引抽取、`FileTools.read_file` 均按不区分大小写的扩展名拒绝。项目恢复材料 API 不经这些 AI 抽取器，仍可凭密码复敏。`ProjectFileTextExtractorTest` 用真实 Tika 验证密文原本可被当文本读出，再验证各入口拒绝；`FileContextLoaderTest` 验证材料在前且预算仅一份时仍读取后续正文。此边界不承诺对人为改成其他扩展名的文件做内容识别。

**多轮共用映射表 + Excel/PPT（2026-12-01，dev-board#1897，引擎 2.5.0 / 插件 1.1.0；**minHostVersion 由 0.93.0 发版提交升级**——PR 内保持当前宿主 0.92.0：app-e2e 与营销截图 CI 以 `desktop/package.json` 版本当宿主，写高了内置插件直接失效、左栏入口消失；宿主 broker 的 `mapping/saveMapping` 只在 0.93.0+ 存在）**：编号（TOKEN）方式每一轮共用**项目映射表**——一个加密项目文件（信封前缀 `AWD-MAPPING-1:`，与 `AWD-RECOVERY-1:` 同一 AES-GCM/PBKDF2，AAD 不同，扩展名仍是 `.awd-recovery`，所以所有 AI 读取入口照旧跳过），只认服务端登记的 `ProjectFile.sensitiveMapping` 标记（`ProjectFileService.markSensitiveMapping`，最早的那个；内容前缀只作二次核对——伪造同前缀的文件不算，CEO review #1880 item 7），不靠文件名；首次按编号生成或在面板「映射表」里新建时创建在当前文件所在目录，名「脱敏映射表（勿删）」。模型 `service/sensitive/SensitiveMapping`：固定 scope（每项目一个 12 位 hex）+ 递增 `next` + 条目 `{token, value, type, variants[{token,value}], legacy[{token,value}]}`。**每个编号只还原成它替换的那段原文**（原文一经编号不可改、不可删）；`SensitiveTextEngine` 带映射时同一原文复用编号、新实体追加；映射里的原文在**所有方式**（编号/星号/PDF 黑框/预览）都强制遮蔽，但非编号轮次和预览需要映射表密码（只读解密，不写回），没给密码时响应加一条“未套用”警告——加密的映射没有密码读不出来，Agent 路径（无密码）因此不套用。**地雷**：① 映射必须在登记输出**之前**落盘（`SensitiveController` 每项目一把锁），否则失败重试会把同一编号发给不同原文；② 映射表只有操作接口：`add`（加词）、`merge`（被并项的每种写法得到保留项编号的变体 `[[公司名称1-2_…]]` 供以后各轮使用，旧编号进 `legacy` 仍还原成各自原文——合并只影响以后，不改写已交付版本）、`newPassword`（需旧密码）、`reset`（忘记密码：取消标记，下一轮新建；不需要密码，需写权限）；③ 每份副本仍写 v1 单文件恢复包（老客户端可复敏），映射首次建立时把同密码能解开的旧恢复包并入（`importKit`），密码不同的跳过并计数。复敏 = 单文件恢复包 ∪ 项目映射（映射的编辑优先），所以对方改回、没有恢复包的版本也能还原；`recovery` 响应多 `projectMapping` 布尔。映射列表/编辑只走面板（`POST /api/sensitive/mapping`、`/mapping/save`，宿主 broker 操作 `mapping`/`saveMapping`，**只允许 pluginId=desensitize**，读需 file_read、存需 file_write），**不进 `HostServiceRegistry`、不做声明式工具**——原文永不给模型。
`SensitiveDocx` 改名 `SensitiveOoxml`（DOCX 规则不变），加 XLSX（共享字符串、内联串、无公式纯数字单元格——被替换后转内联文本、公式文字结果缓存、页眉页脚、旧批注与线程批注、表格列名（与表头同步替换，防 Excel 修复）、文本框、图表文字与字符串缓存、替代文字）与 PPTX（幻灯片/版式/母版/备注、新旧批注、表格、SmartArt、图表、替代文字），两者的 `embeddings/*.xlsx|docx|pptx`（如图表数据表）递归处理一层。复敏时 DOCX 按修订类（ins/del/moveFrom/moveTo）切片段，编号在对方的修订标记里就原样还原在里面；**脱敏不切**（切了会漏掉跨修订的实体）。复敏结果 `unresolved`（≤100 行）**在复敏之前的文本上计算**，残片只按「[[+已知标签+编号+_scope+]]」形状匹配，绝不向前吞正文（中文无空格，旧实现会把已还原的原文带进报告，CEO review #1880 item 1）：`split`（已知编号被修订/编辑拆开）、`damaged`（本项目 scope 的编号被改）、`unknown`。不处理：工作表名、定义名称、公式本身、数据透视缓存、数据验证列表、超链接地址、批注作者、文档属性、图片与非 Office 嵌入对象（warnings 写明）。解压预算整份文件共享（含嵌套，`SensitiveOoxml.maxUnpackedBytes` 128 MB），嵌入 Office 对象超过 16 个直接拒绝。公式单元格的缓存值一律删除并在 workbook.xml 设 `fullCalcOnLoad="1"`（=A1 的缓存会复制敏感值）。数字单元格整值匹配（「500」不切 15000），`1.38E10`/`500.0` 先规范成整数；复敏时「整格是一个编号、还原后是纯数字」的内联串转回数字（Excel 本身把文本存共享字符串，内联串基本是我们转的）。**更正（CEO re-review #1880）**：不再靠「内联串」猜——数字单元格被替换时编号带数字来源标记 `[[手机号3#_scope]]`（纯文本，对方用 Excel 另存、甚至挪进共享字符串都保留），读取时剥掉标记，复敏后只有这些单元格（内联或共享字符串引用的单元格）转回数字，原本是文本的照旧是文本。读包改用 commons-compress `ZipFile`（中央目录，不信本地头尺寸）：POI SXSSF 流式写的 xlsx（本地头 size=0）不再抛 `ZipException`，损坏/不支持的压缩给本地化错误。**Agent 路径（无映射密码）**：映射表词条只存在加密映射里、不另存明文；控制器回 `mappingTermsNotApplied`，`HostServiceRegistry` 换成 `userNotice: sensitive_mapping_not_applied` + 人话 `mappingNotice`，`ToolRegistry.executeDeclared` 只认白名单 kind（`USER_NOTICE_KINDS`）写进 `ToolResult.userNotice`，编排器 `dispatchTool` 发 `context_notice`，聊天里显示 `chat.contextNoticeSensitiveMappingNotApplied`。Office/WPS 加载项不暴露脱敏（只有账户行脱敏手机号），跨格式联查不适用。回归：`SensitiveMultiRoundTest`（多轮编号、映射编辑、旧恢复包并入、对方修订/批注/拆 run/改坏编号）、`SensitiveSpreadsheetSlidesTest`（xlsx/pptx/嵌入工作簿往返）、`frontend/tests/desensitize/mapping.test.mjs`。
**跨修订边界的词（dev-board#1939，2026-12-04）**：脱敏识别仍按整段（跨边界的词照样识别），但替换时 `SensitiveOoxml.transform(edits, engine::partReplacement)` 把一处命中按修订元素切开，每段在自己的 w:ins/w:del 里各换一个编号（MASK 各自遮蔽），计数仍算一处。此前整串编号落进第一个 run、待处理插入被清空＝静默接受。回归 `DocxRevisionRoundTripTest`。
**PDF 可复敏（#1897 后续，引擎 2.6.0 / 插件 1.2.0）**：PDF 的默认仍是不可逆黑框（面板每次选 PDF 都回到黑框，`pdfMode` 与 Word 的 `mode` 分开存）；选「转为 DOCX（可复敏）」= 请求 `mode:TOKEN`，`SensitiveService.pdfToDocx` 用同一 `pdfPages`（同样拒绝扫描页/旋转/特殊坐标）把文字层按行写成仅含文字的 DOCX（每页首段分页），再走 DOCX + 项目映射那条路，输出 `.docx`，未脱敏的中间 DOCX 只写系统临时目录（`awd-pdf-text-*`，POSIX 下仅本人可读，finally 删除），绝不进项目目录（文件监听/同步看得见、进程被杀会残留）；脱敏后的输出才放回源文件旁。转换前先卡 500 页 / 200 万字（`maxPdfDocxPages/maxPdfDocxChars`），超限给 PDF 专用提示。回归含 Type3 字体造的中文 PDF 夹具（`uniXXXX` 字形名，CI 不需要中文字体）。版式、字体、图片、表格框线、批注不保留（warnings 第一条说明）。`restoreFile` 对 `.pdf` 一律拒绝并提示去选那份 DOCX。回归 `SensitivePdfDocxTest`（拉丁字体夹具，不依赖系统中文字体）、`frontend/tests/desensitize/pdf-docx.test.mjs`、浏览器用例 PDF 模式步骤。

**脱敏编辑流程（2026-09-10，dev-board#557/#558）**：生成后 `open-file` 打开副本，左栏保留面板；结果区「复敏这份结果」选择本次副本并复用内存中的加密映射，密码须重新输入，跨次使用可导入 `.awd-recovery`。切文档标签不自动改变面板处理目标，需「导入当前」明确选择。`prepareFile` 由工作台注入 `sensitiveWorkflow.saveSensitiveInput`，预览/生成/复敏前等待目标编辑器保存，错误或未就绪阻止处理；生成前刚保存了修改则要求重新预览。普通 AI 对话可能附带历史/项目上下文，面板提示其不是隔离会话，不自动触发 AI，也不把恢复密码/映射交给 AI。前端测试用 `node --test frontend/tests/desensitize/*.test.mjs`。


**股东大会核查（已下线，2026-08-17）**：维护者决定不做了。`leftSidebarPlugins.js` 里的 rail 入口已移除、skill 改成 `enabled_by_default: false`，**其余三层代码一律保留**（面板组件、controller、service、实体、api.js 端点），想恢复只需把 rail 条目加回去。存量安装里 skill 仍是启用状态（`SkillRegistry` 的种子化只在首次见到该 id 时生效），要在插件广场手动停用。下面这段是它下线前的实现地图，恢复或翻旧账时照读。

面板 + AI 编排混合型（三层齐备）。**注**：下段那条「pinnedSkillId 只裁剪工具不注入 prompt」的地雷已在 2026-08 修掉（判据同源收敛到 `SkillRouter.activateForTurn`，见上文 skill 注入链路一节）；触发词必须在 prompt 文本里这条仍然成立——面板 kick-off 走的是自动匹配，不带 skillIds。前端 `frontend/src/components/ShareholderMeetingPanel.vue`（会话列表/五组材料槽位/巨潮拉取/开始核查，选文件用 FilePickerDialog 的 accept 过滤）；后端 `controller/ShareholderMeetingController.java`（/api/shareholder-meeting）+ `service/ShareholderMeetingService.java`（底稿夹 `股东大会核查/<公司>_<届次>/01..05` 五子目录、材料复制幂等、kick-off prompt 组装）+ `service/CninfoAnnouncementService.java`（巨潮拉取，挑选启发式移植自内核 skill 且有单测锁定）；skill `backend/skills/shareholder-meeting-verification/`。执行链路：面板 start 接口返回 prompt（以触发词「股东大会核查」开头）→ project-overview 经 `ChatInterface.sendExternalPrompt`（expose）以 AGENT 模式发送 → skill 注入 → AI 用 extract_file_text/run_python/write_docx（带 parentFolderId）产出核查底稿表与法律意见书到 04/05 子目录。**地雷**：pinnedSkillId 只裁剪工具不注入 prompt，触发词必须在 prompt 文本里；ASK 模式跳过注入。

**上市路径选择（Skill 型）**：`backend/skills/listing-pathway/`（skill.yml + prompt.md）。无独立面板，对话触发。

**合同审查（Skill 型，dev-board#375，2026-09-02；dev-board#1431 升格为内置高频工作流）**：`backend/skills/contract-review/`（skill.yml + prompt.md + prompt.en.md，双语，`category: 合同审查起草`，`builtin_workflow: true`）。无独立面板，对话触发（「审查合同/审阅合同/合同审查/审查这份/帮我审/審查合約…」+ 英文 "review the contract/redline this"；**刻意不用单字「审查」「审阅」**——skill 命中会把可见工具裁成本清单，泛触发会把尽调等别的业务工具藏起来）。立项原因：同一份台湾认购合约工作台只报 6 项、Claude Code 报 24 处，差距在工作流不在模型——system prompt 第 7 节与「Precise Execution」教的是单点修改纪律（看→找→改、只做指定那一处），审查恰好相反。prompt 固定五步：先定立场与适用法域（推不出就一次 `<question>`）→ 通读全文 + `doc_audit_structure` 机械核对 → 六遍清单（法律用语与法源 / 立场保护 / 结构与遗留硬伤 / 数字与一致性 / 空白不代填 / 商业条款不越权）→ 成批修订+批注（每轮 6-10 处、说明只进批注、字形跟随原文）→ 分类交付。allowed_tools 同时列 doc_* 与 office_* 两族（ClientCapabilityService 按会话只放行一族），法源核实 law_*（仅内地法）+ search_web/browse_url。回放用例 `skill-contract-review-audit-and-comment-tools-visible`（cases-skill.json）钉住审计/批注/修订工具在可见集里、pptx/python/流式写入被裁掉。**法域清单（dev-board#1957）**：`checklists/{ja-JP,de-DE,fr-FR}.md`（条目 JA-*/DE-*/FR-*）由 `SkillRegistry` 按文件名排序追加到中英两版 prompt 末尾——清单按文档语言/法域取用而非应用语言，所以两版都带全；日/德/法母语触发词放在 `triggers_en`（只在非中文界面匹配）。合成语料 `fixtures/contracts/ml-*.docx` + `multilingual-review-points.json`（`gen-multilingual-contracts.py` 生成），埋点与清单条目的对应由 `ContractReviewChecklistsTest` 守住；同一批文件在 LOWA 修订往返守卫里做字符级修订的排版断言（`frontend/tests/lowa-e2e/_typography-roundtrip.mjs`）。

**懒人模式 · 内置高频工作流（dev-board#1431，2026-10-22）**：高频默认任务（`contract-review` 合同审查、`evidence-linked-report` 证据整理与核查闭环、`legal-opinion-review` 法律意见书核查，以及核心 `files`/`evidence` 渐进工具披露涵盖的「文件整理」「证据整理」）内置于工程主链路（`skill.yml` 声明 `builtin_workflow: true`）。`SkillRegistry` 对 `builtinWorkflow` 强制常驻启用且固定 `AUTO` 激活（忽略停用/仅手动覆盖）；`SkillMarketService` 从在线 Skill 广场过滤同名内置工作流并禁止卸载；`AgentOrchestrator` 在 `skill_update` SSE 事件中携带 `builtinWorkflow: true`。前端（`ChatInterface.vue`、`MarketSidebarPanel.vue`、`MarketPane.vue`）与 Office 插件（`chatSession.js`、`ChatView.vue`）将 `builtinWorkflow` 从手动勾选清单与「已安装 Skill」管理列表中隐藏，并在对话空态提供「内置高频能力 · 免选即用」四宫格快捷卡、Skill 选择器顶部常驻说明、广场「懒人模式」横幅以及自动接管时的 `内置 · {name}` chip 与 Toast 提示。

**诉讼可视化**：面板 + skill + 专用工具三层齐备，详见 `.claude/agents/litigation-visual.md`。skill 在 `backend/skills/litigation-visual/`。

**会议录音**：面板 + skill + 专用工具三层齐备（2026-08-14）。前端 `frontend/src/components/MeetingRecordingPanel.vue`（一键录音/列表/转写稿/说话人改名/生成纪要）+ **模块级录音单例** `frontend/src/utils/meetingRecorder.js`（MediaRecorder 5s 分片边录边追加上传，页面跳转不断录）+ 跨页面浮动指示器 `utils/recordingIndicator.js`→`MeetingRecordingIndicator.vue`（body 级挂载，feedbackWidget 同模式）；后端 `controller/MeetingRecordingController.java`（/api/meetings）+ `service/meeting/`（MeetingRecordingService 生命周期、MeetingTranscriptionService 转写编排：JavaCV 转码 mp3 → OSS 签名 URL → 通义听悟 CreateTask（说话人分离 SpeakerCount=0 + 章节/摘要/待办）→ **poll-on-read** 收结果、TingwuClient/MeetingOssClient 接口+SDK 实现、MeetingTranscriptParser 纯函数解析）；工具 `service/ai/tools/MeetingTools.java`（meeting_list/meeting_get_transcript，V5 合流；旧名 meeting_list_recordings 为兼容壳）；skill `backend/skills/meeting-recorder/`（`enabled_by_default:false`，广场启停，触发词「会议纪要」）。凭证五件套（AK/SK/听悟 AppKey/OSS bucket/endpoint）存 system_setting `meeting.asr.*`/`meeting.oss.*`，admin 页「会议转写」卡片可改（AdminConfigController TingwuConfig）；未配置时录音存档可用、转写降级提示。转写三档（`external.asr.provider` = platform | byok | local，分档在 `MeetingTranscriptionService` 编排层）：platform 走网关、byok 用自己的听悟凭证、**local 走本机 `asr-service`（faster-whisper，音频零出网，没有说话人分离）**，档位与就绪判定见 `.claude/agents/licensing-billing.md` 地雷 36-39。**地雷**：听悟只收公网 URL（必须 OSS 中转，转写完即删）；kick-off prompt 以「会议纪要」开头；录音单例绝不能搬进页面组件（reLaunch 即断录）；local 档全程没有 taskId，「转写中」的自愈判据是进程内 `inFlight` 集合而不是 taskId。

**语音合成**：前端 `frontend/src/components/EasyVoicePane.vue`，与会议录音同占 rail `voice` 位、面板内两个 tab（`project-overview.vue` 的 `effectiveVoiceTab` 计算属性解出实际渲染哪个）。skill `backend/skills/text-to-speech/`——**默认启用**（`enabled_by_default: true`：语音合成此前无门控，老用户升级后入口不能消失，装了广场里能停用即可）。和脱敏同配方：无 `allowed_tools`（也不写 `tool_policy` = passthrough，不裁工具；本 skill 默认启用、触发词含「朗读文档」，dev-board#799 之前它是那条静默故障影响面最大的一个），命中触发词时 prompt 只引导去用面板，不假装能在对话里合成语音；模型下载走 desktop `modelManager`（约 300MB，本机离线引擎），与广场安装动作解耦——广场「安装」只是 `enable` 翻启用位。`leftSidebarPlugins.js` 的 `PANEL_SKILL_IDS` 里手工列了这个 id（和 `meeting-recorder` 一样，因为 `voice` rail 位本身没有 `requiresSkill` 字段，两个 tab 的门控都在面板内部做）。

**「语音」合并插件（dev-board#66，2026-08-20）**：概念模型「左栏一个图标 = 一个插件，skill 只在 AI 对话生效」——text-to-speech 与 meeting-recorder 两个成员 skill 在广场三处 UI 里合并成**一个**「语音」条目（分组定义 `VOICE_PLUGIN_GROUP` + 合成视图 `buildVoiceGroupSkill()`，都在 `leftSidebarPlugins.js`），启停一体：前端开关一次翻全部成员，后端 `SkillRegistry.convergeVoiceMergedSkills()` 每次扫描后把分裂态收敛为「任一启用 → 全部启用」（防「tab 可见但生成纪要 kick-off 命不中 skill」的静默断裂）；meeting-recorder 的 `enabled_by_default` 因此也改为 true。两个 skill 文件本身、AI 对话行为、触发词都没动。

**动态 JAR / Web 插件（dev-board#1531，2026-10-27）**：入口按 `contributes.views` 决定，不以安装或权限数量强制分配侧栏与标签。`views` 缺省/null 才保留旧版 rail + 简介导航 + `frontendEntry` / guide 工作区；显式 `[]` 无独立界面；sidebar-only 只开 panel；workspace-only 的 rail 按钮直接打开单例标签，不强制展开空 panel；两者都有则 rail 开 panel，插件按需用 SDK 1.8 `awd.ui.openWorkspace()` 打开自己的已声明工作区。旧宿主对新桥返回 `unknown_method`，源码支持与客户端发版分开记录。

- 工作区仍使用 `pluginWorkspaceTabs.js` 的 `openPluginTab(pluginId)`，身份跨左右窗格保持单例；只挂当前声明允许的工作区。显式空数组或 sidebar-only 不得因为保留 `frontendEntry` 被自动补出标签。
- 皮肤等轻量插件在主题切换等贡献点使用，保留插件中心预览/管理；`frontendEntry` 可以只是预览文件，不等于主界面。三款官方皮肤声明 `views: []`。
- SDK `ui.openWorkspace {}` 无参数，不加权限名，只能打开当前 iframe 自己的已声明 workspace；当前清单不可用、未声明工作区或作用域不允许时返回 `unavailable`。权限与视图声明各自校验，不能通过传其他插件 ID 或 URL 越界。
- **全局视图的项目上下文（本地分支 plugin-global-view-project，未发版）**：全局视图 `projectId` 仍为 null（lawfirm/im/services/ai 及日历、剪贴板等全局官方插件行为不变），另传 `openProjectId`（工作台打开的命名项目，暂存区不算）：只有 `files.*`、`ui.openFile`、`chat.addFile`、`files.prepareDrag`、`tools.invoke` 用它，成员权限照旧逐次校验。`ui.openWorkspace { projectId }` 先查 `/api/projects/my`，不在清单 `permission_denied`，否则 `leaveWorkbench` → `?id=&openPlugin=` 再开本插件标签（`pluginWorkspaceTabs.js` 的 `openPluginWorkspaceInProject` / `pendingPluginWorkspace`）。插件靠 `context.capabilities` 识别；**地雷**：插件自带的旧 SDK 副本的 `openWorkspace()` 不传参数，要用 `awd.call('ui.openWorkspace', { projectId })`。测试 `frontend/tests/plugin-sdk/global-view-project.test.mjs`、`workspace-opening.test.mjs`。
- 左右工作区分别按标签 `v-for/v-show` 保留实例，普通标签切换不丢输入；关闭、禁用、卸载、封禁、不兼容或视图不再提供工作区时清理。跨窗格移动可能重建，不承诺未持久化表单保活。插件禁止 Alt 双开。
- 标签只保存身份，实时 URL/permissions/devInstalled 从 `dynamicPlugins` 解析；快照恢复与插件清单加载两条完成路径都协调清理，清单失败不视为空列表。尚未核验时不挂 iframe。项目视图需要项目，全局视图可以在无项目态使用。
- 不再走 `openFile({fileType:'plugin'})`：文件类型闸不支持它。`fileKind` 把插件列入非文档，避免误入编辑器/AI 文档上下文。
- 新插件参照 `docs/PLUGIN_SPEC.md §8.1.1 / §17.2` 与 `backend/skills/plugin-dev/prompt.md`，按实际贡献点验证安装→启用→主要操作→禁用/卸载；轻量插件验证无多余入口，panel 验窄栏，工作区验单例、保活与关闭。不能只验安装接口。

### 三方 Web 插件（规范 v2.5，docs/PLUGIN_SPEC.md §8）

`manifest.frontendEntry` 从「预留」激活。两种形态在 PluginPane 里**行为刻意不同**：

- **`web/` 相对路径** = Web 插件。后端 `GET /api/plugin-web/{id}/**` 静态服务 `plugins/<id>/web/`；PluginPane 给 iframe 加 `sandbox="allow-scripts allow-forms"`，与插件只走 postMessage 桥。
  `PluginWebController` 保留全局 CORS filter 已设置的来源，仅缺失时使用静态资源的既有 `*` 回退；叠加成 `null, *` 会让 opaque iframe 的 ES module/CSS 被浏览器拒绝。回归必须经过 filter + MVC，不能只直调 controller。
- **`http(s)://` 绝对 URL** = 旧形态。不发握手、不响应桥调用。判据是 URL 里有没有 `/api/plugin-web/`（`PluginPane.isWebPlugin`）。S26 起也带 sandbox：`allow-scripts allow-forms allow-same-origin allow-popups allow-modals allow-downloads`——保留外站自己的源（登录态/存储），只收走顶层导航（不带 sandbox 的外站 iframe 能把整个工作台导航走）。外站与应用页不同源，这里的 allow-same-origin 碰不到宿主；下一条禁令针对 Web 插件。

**绝不给 sandbox 加 `allow-same-origin`。** 同源的 iframe 能读 localStorage 里的 `X-Session-Id` 并打全部 `/api/*`，等于白送宿主权限。

桥协议（`PluginPane.vue` 宿主端 / `sdk/plugin-sdk/awd-plugin-sdk.js` 插件端 / 官网模板与宿主模拟器，**三处同一份契约**）：`init` 握手 → `call{seq,method,params}` → `result{seq,ok,result|error}`；双向来源校验（宿主认 `event.source === iframe.contentWindow`，插件认 `window.parent`），targetOrigin 只能 `'*'`（opaque origin）。v1 方法：`context.get` / `files.list` / `files.read` / `ui.toast` / `storage.get` / `storage.set`；错误码 `permission_denied` / `unknown_method` / `quota_exceeded` / `not_found`。

**v2.5 新增三方法**（`PluginPane.handleCall`，SDK 版本 `1.0.0`→`1.1.0`，老宿主对新方法一律回 `unknown_method`，插件要能降级）：`tools.invoke {name, args?}` -> `{output}`——经直调端点 `POST /api/plugins/{id}/tools/{tool}`（`PluginController.invokeTool`）调本插件自己的 JAR 工具，安全闸自上而下是登录会话 → 项目写权限（`ProjectMemberService.hasWritePermission`）→ 工具名必须是该插件 manifest `tools` 声明的 → 插件启用未封禁，再落到 `ToolRegistry.execute` 走 manifest permissions/宿主 SPI 配额/`ToolContext` 服务端定 projectId·userId 这套 AI 链路同款闸；`chat.send {prompt}`（≤4000 字）-> `{}`——把 prompt 当可见用户消息发进 AI 对话，与 PluginGuidePane quickActions 同一条 kickoff 路；`ui.openFile {path}` -> `{}`（需 `file_read`）——复用 `awd:open-evidence-target` 事件链把项目文件开到工作台中栏。新增错误码 `invalid_params` / `invoke_failed`。设计意图：Web 面板做结构化操作时直调自家工具绕过模型，但一步都不绕过安全闸。

**v2.6 主题通道**（dev-board#274，SDK `1.1.0`→`1.2.0`，照 VS Code 给 webview 注入 `--vscode-*` 的机制）：`init.context` 新增 `themeTokens`（当前主题全部 `--awd-*` 令牌值，名单=宿主 `utils/appTheme.js` 的 `THEME_TOKEN_NAMES`）；宿主切主题时 `PluginPane.pushTheme()` 推 `{awd:1, type:'theme', theme, tokens}`。SDK 收到即自动挂 `data-theme`/body class 并把令牌写成 iframe 内 CSS 变量——插件写 `var(--awd-surface, #fff)` 即可跟随主题（fallback 兼容老宿主）；脚本联动用 `awd.theme.get()/onChange(cb)`。双向兼容：老 SDK 忽略未知 type，老宿主下新 SDK 停在握手快照（无 themeTokens 则只挂 data-theme）。

**v2.7 生态路线 P0-P2（dev-board#280/281/282，宿主 0.27.4 起）**：设计定稿在 `docs/superpowers/specs/2026-08-29-plugin-p0/p1/p2` 三篇，总路线 `docs/PLUGIN_API_ROADMAP.md`。要点：
- **P0 治理**：manifest `minHostVersion`（`PluginService.computeIncompatibleReason`，不兼容 = `isEnabled` 返回 false——既有全部消费点免改自动生效；enable/市场安装/dev 直装三处明确拒绝；宿主版本来自 `telemetry.app-version`←`AWD_APP_VERSION`，dev 态 `"dev"` 跳过）；实验 API `x-` 前缀（`PluginPane.handleCall` 只对 `devInstalled` 放行，`.awd-dev` 标记经 PluginView 透传）；只加不改章程与四处同步纪律 = PLUGIN_SPEC §12。semver 比较用新建的 `com.checkba.util.Semver`（另两份包私有旧拷贝不动）。
- **P1 doc.\*+事件**：桥 `doc.exec`（白名单 `frontend/src/config/pluginDocActions.js` = `PluginHostImpl.DOC_ACTIONS` 同一份，`doc-actions-parity.test.mjs` 对拍；写入带 `__agent`）、`doc.active`；事件通道 `events.subscribe`/`type:'event'`（`PLUGIN_EVENTS` 表：files.changed 需 file_read/500ms、selection.changed 需 editor/300ms、project.switched；事件源 = `FileTree.loadFiles()` 发 `uni.$emit('awd:files-changed')`、`LibreOfficeEditor` selection 分支发 `awd:selection-changed`，PluginPane 按订阅转发，payload 刻意为空）。
- **P2 ai.request**：桥 → `POST /api/plugins/{id}/ai/complete`（`PluginController.aiComplete`，闸序同 invokeTool + `ai` 权限；**projectId 可选**：带了就查项目写权限（数字或数字串，乱填一律 403），全局视图不带则按用户记账、项目为空，dev-board#2069 + 16000 字符 + `PluginHostQuota.acquireAi` 10 次/分钟）→ `PlatformAiUserScope` 里调辅助模型 + `TokenUsageService` 记账（pluginId 只进日志）。manifest 权限值新增 `ai`（KNOWN_PERMISSIONS 与 PluginDevService.ALLOWED_PERMISSIONS 两处都加了）。
- SDK `1.3.0`；测试：`PluginServiceTest`（minHostVersion 五条+dev 标记）、`PluginControllerAiCompleteTest`、`PluginHostQuotaTest`、`events-channel.test.mjs`。

**v2.8 生态路线 P3（dev-board#283，宿主 0.28 起）**：evidence.retrieve.v1 升格公开 Provider 协议（PLUGIN_SPEC §13）。要点：
- **两条通道**：JAR 实现 `com.checkba.plugin.api.evidence.EvidenceProvider`（plugin-api 1.1.0→1.2.0 新增 evidence 包，`loadJar` 扫描 `isAssignableFrom` 检出并实例化）；manifest `contributes.evidenceSources` 声明远程 MCP（transport=mcp，只收 http(s) url——**本地命令型子进程不受理**，现有 MCP 设施也只有 streamable-http）。
- **双校验**：`sourceId()` 必须 `<pluginId>.<name>` 且与 manifest 声明（transport=spi）逐字一致，否则拒注册记 ERROR（`PluginService.registerEvidenceProvider`）。
- **适配层**：`PluginSpiEvidenceRetriever`（10s 超时+异常降级空列表+启用位闸——禁用插件的来源静默）；MCP 走 `McpEvidenceRetriever` 新增的 ad-hoc ServerConfig 构造器 + `McpClientService.callTool(ServerConfig,...)` 新重载。`EvidenceRetrieverRegistry` 新增 registerExternal/unregisterExternal/clearExternal（外部来源独立 ConcurrentHashMap，内置表不动；rescan 整批清空重建）。
- conformance：`EvidenceProviderConformanceKit`（plugin-api 内零依赖执行器，返回空列表=通过）；示例 `examples/hello-evidence-plugin/`（SPI+conformance 全绿）。dev 免签直装**不收** evidenceSources（PluginDevService 校验直接报错）。
- 地雷：插件别实现内部接口 `service.ai.evidence.EvidenceRetriever`（不是契约）；`registerDeclaredMcpEvidenceSources` 在元数据阶段注册（不兼容插件跳过）、SPI 的随 JAR 加载注册——两条路都吃 registry 判空（直接 new PluginService 的测试不受影响）。

**v2.9 生态路线 P4（dev-board#284，宿主 0.28 起）**：声明式长尾四贡献点（PLUGIN_SPEC §14）。要点：
- **落点**：`PluginContributionService`（模板清单/落地、画像选择与降级、设置校验与掩码、外观皮肤 `contributes.themes` 解析与选择、声明文件 canonical 逃逸闸）+ `PluginService.localize`（l10n %key%，表在 `pluginL10n`，rescan 重建）+ `StyleProfileResolver` 插档（可选注入，选中的插件画像在「项目画像」与「系统默认」之间）。
- **外观皮肤（dev-board#1480，PLUGIN_SPEC §14.6）**：`contributes.themes` 声明皮肤 JSON（`roles.light` / `roles.dark`、`fonts`、`effects`、`previewSwatches`），后端 `PluginContributionService` 归一化 `--awd-*` 键并以 `UNSAFE_CSS_VALUE` 过滤 CSS 注入，选择位存 `ui.theme.selected`（`GET /api/plugins/contributed/themes`、`POST /api/plugins/contributed/themes/select`）。前端 `utils/appTheme.js` 的 `setActiveSkin()` 将当前明暗模式对应的皮肤令牌与字体栈挂到 `document.documentElement` 并广播 `APP_THEME_EVENT`（Web 插件 iframe 经 `collectThemeTokens()` 自动同步）；`MarketDetailPane.vue` 与工作台顶部 `.theme-menu`（`themeSwitch.js`）均可一键切换。广场预览 iframe 仅 `allow-scripts`，明暗与令牌由宿主通过现有 `theme` 消息单向推送，禁止 `allow-same-origin` 或读取 parent.document；全局选择位写入沿用管理员闸。正式包 `extraResources` 必须包含皮肤 manifest/web/themes/l10n，既有内置插件也包含 l10n。首批随包内置 3 款官方皮肤插件（`PluginBundledInstaller.IDS`；该清单另含 search/voice/desensitize/litigation-visual/calendar/favorites/clipboard/insight/tabular-review，`desktop/tests/plugin-bundle-context.test.js` 钉住 IDS 与 desktop `extraResources` 的 manifest/web/l10n 一一对应）：`theme-inkwash-zen`（东方水墨 · 飞白禅圆）、`theme-anime-twilight`（日漫晨昏 · 逢魔之时）、`theme-aurora-glass`（深海极光 · 冰刃琉璃），三款皮肤通过显式 `contributes.views: []` 不占 rail 或工作区，主题菜单与插件中心预览继续可用。
- **模板**：`FileTree.handleCreateWord` 变成选择（空白永远第一项，actionsheet 只列前 5；老行为在 `createBlankWord`）；AI 工具 `ContributedTemplateTools`（list/create 两枚，已进 RealToolBeans 与 toolDisplayNames）。
- **设置**：值直存 `plugin.<id>.<key>`（与 SPI Settings 同命名空间，JAR 免转接）；写入只经广场详情页表单（`MarketDetailPane.loadContribution/doSaveSettings`，admin 同启停口径）；保存后 `uni.$emit('awd:plugin-settings-changed')` → PluginPane 只转发给设置所属插件的 `settings.changed` 事件；**secret 不进桥**（桥 settings.get 回 permission_denied），表单里掩码值原样未动 = 不回写。
- **地雷**：manifest `settings[].default` 是 Java 关键字，PluginSettingDecl 用 Hutool `@Alias("default")` 映射（`PluginContributionServiceTest.settingsRoundTrip` 钉着）；dev 直装仍要求 frontendEntry，纯声明插件走广场/手动安装。SDK `1.4.0`；示例 `examples/hello-declarative-plugin/`。

**文档库与逐份提取（dev-board#2506 PR-B，宿主下一版起，PLUGIN_SPEC §8.4）**：桥新增 `docs.*`（项目级、插件命名空间内的 key-value 文档，按条目计版本，`ifVersions` 冲突作为**结果**返回）、`extract.*`（宿主逐份读完文件、按列提取、服务端逐字核验引文）、`ai.status/ai.signIn`，另 `files.list` 加 `id`、`ui.openFile` 收 `fileId`、locator 加 `occurrence`。本轮不动 SDK，插件用 `awd.call` 直调；老宿主回 `unknown_method`。代码：桥分派在 `frontend/src/utils/pluginDocsBridge.js`（由 `PluginPane.vue` 注入依赖；权限 `docs.*` 无、`extract.*` 需 `file_read`+`ai`、`ai.*` 需 `ai`）；后端 `controller/ai/PluginDocController`、`ExtractionController`，`service/plugin/PluginDocService`（限额的唯一出处）、`service/ai/extraction/*`（`ExtractionRunService` 生命周期与并发、`DocumentReadService` 读文件、`QuoteVerifier`、`AnswerReconciler`/`ExtractionPrompts`），实体 `PluginDoc*`、`Extraction*`；配额 `PluginHostQuota`（文档 300 次/分钟、提取模型调用 120 次/分钟，均按 插件+用户，提取是等待不是失败）。文档限额：50 文档/插件/项目、2 万条与 800 万字符/文档、6400 万字符/插件/项目、patch ≤500 条与 100 万字符、value ≤16000 字符；提取限额：≤500 文件、≤30 列、≤10000 格、每份读 200 万字符。地雷：① **value 必须 ≤16000 字符**——MySQL 的 TEXT 只有 64 KB，按 UTF-8 最坏 3 字节折算，放宽会让服务器版写入失败而 H2 的单测发现不了；列规格也因此一列一行（`extraction_run_column`），不要塞回 `columns_json`；H2 里 `key`/`value` 是保留字，列名叫 `entry_key`/`entry_value`；② **CLIENT 角色在所有 `docs.*`/`extract.*` 上被拒**（闸序：会话 → 插件启用未封禁 → manifest 权限 → 项目读/写 → 非 CLIENT → 文件可读 → 限额）；③ 只有发起运行的用户能 `confirm`/`resume`（费用记他名下），写权限成员可 `cancel`；④ 超过 300 次调用估算的费用确认框由宿主渲染（`confirmSpend`），插件无法绕过，不要为方便加「免确认」参数；⑤ SDK 1.9.0 只复制桥错误的 `code`/`message`，`run_in_progress` 带的 `runId` 到不了插件，插件须用 `extract.status({tableId})` 重取；⑥ 重启后运行为 `interrupted`、永不自动继续；`not_read` 不等于「没有该条款」，只有读完全文才会出 `silent`。⑦ 每轮实际模型调用有硬上限 `max(估算×1.2, 300)`（重问、重试都算），到了就停为 partial；运行中插件被停用/封禁在下一次调用前停下——不要去掉这两道闸，第三方插件的 guidance 能让每窗口多问一次；⑧ `QuoteVerifier.find` 用只前进的 KMP 扫描，`extract.passage` 的引文是插件随便传的，改回 `indexOf` 循环在 200 万字的正文上就是 CPU DoS；⑨ 停止后醒来的旧线程在 ctx 锁里先查 `cancelled` 再落库（「继续」沿用同一个 runId），`view()` 只用条件更新写结算额，不整实体保存；⑩ `run.error`/`failure.detail` 只放固定说法，服务商原话与异常只记日志。⑪（录屏第一轮）`conflict.kind:"amended"` 的 `conflict.quotes` 只放**被修改的原条款**，且必须与修改条款是不同的一段原文（区间不重叠、归一后文字不同）；主合同没有这一条就为空，不要再把答案引文抄进去（`AnswerReconciler.originals/keepOriginals`）；⑫ 服务端兜底规则在 `AnswerReconciler`：理由结论是「未约定/不是合同条款（句末）/判决书、函件等非合同文件只是引用别的合同」→ 按未找到（`concludesNotStated`；补充协议、工作说明书援引主合同条款是正面答案，review-2409 #1）；适用法律列只引了「根据《民法典》订立」的鉴于条款、转让限制列只引了「股东变更视为转让」且引文里没有一般转让限制 → 按未找到；模型标 `support:"inferred"`、或答案里有「隐含/可能构成/推定」（该词不在核验过的引文里）、或标题值说这一问本身「未约定」（那句有标题字眼或同义说法如「有效期」，且「未约定」紧后没有点名某一方/其他/例外；「双方未约定合同期限」照样算）而引文里一个这一问的字眼都没有（`offTopic`，录屏第二轮 #10：「X；未约定乙方……」不再标；英文引文按 `EN_TOPICS` 的英文用词与英文标题自己的词比，PR #2416 复核 #2/#3；改完用 round-2 回放核对仍是 8 处、4 处真可疑都在）→ `value.check={note}`（插件显示需核对）；原条款同时列在答案引文里时认作原条款并从答案引文拿掉（`amendingOnly/withoutOriginals`）。扫描件 OCR 不在运行估算与花费里，`cost.ocr/tableCost.ocr = "billed_separately"`；`tableCost.excludedRuns` 是别的币种、未计入合计的运行数。这些正则会影响召回，改动后要跑真模型评分；⑬ 运行线程读文件必须在发起人的 `PlatformAiUserScope` 里（`readAsPayer`），否则扫描件识别同意按「每次询问」判、设置里允许了也永远不识别；⑭ 引文键名模型偶尔写错（实测 `queries`），`quoteList` 兜底，删掉会让照抄的条款变成「引文未核验」。⑮（录屏第二轮）`extract.estimate` 是开跑前的只读预估（与 afterReading 共用 `Estimate`），读文件走 `DocumentReadService.readForEstimate`（`ProjectFileTextExtractor.extractTextWithoutOcr`：与运行同样没有 50MB 闸，不要换回参考入口 `extract`，超大 docx 会被少算），**从不做扫描件识别**——不要改成 `readForRun`/`readAsPayer`，那会在用户点「运行」之前就按页扣识别费；只把打不开的加密文件按「文件 id@指纹」记住（`estimateUnread`；扫描件识别后识别文字进抽取器缓存、指纹不变，下一次预估要读得到，损坏的运行会重试——不要把这两类也记进去，第二轮复核 #4），同一插件同一用户同时只算一次（`estimating`，重复回 `quota_exceeded`）；`ui.openSettings` 会换工作台当前标签，只在插件面板可见、焦点在这个插件的 iframe 里且约 1 秒内刚移进来（宿主 `window` 的 `blur` 时 `activeElement` 是这个 iframe，记 `_frameInputAt`）、宿主有未过期的用户激活时开，用一次作废（`userJustActedHere`；第二轮复核 #5：宿主的 `navigator.userActivation` 是整个窗口的，在聊天框打字也算，单看它不够；焦点早已在 iframe 里时宿主看不到之后的点击，过期就 `frame.blur()` 让出焦点，用户再点一次即新激活）；`ui.openSettings` 只放行白名单分区（`PLUGIN_SETTINGS_SECTIONS`，查表用 hasOwnProperty，`constructor` 之类原型键要拒）；按页读的 PDF 里句中换行是排版折行，定位句跨行接起来（`QuoteVerifier.softWrap/joinWraps`），超长引文与定位句截在句末/分句处（`cutAtBoundary`）。

**批量提取走用户自己的 AI 账户（dev-board#2863）**：`ExtractionCostService.rate()` 返回 `channel:'own'`，预估与结算都没有金额（`cents: null`；没有调用的运行结算为 0），宿主确认框、表格审阅的脚注与状态行只写「模型费用由你自己的 AI 账户收取」，不写无法估算。这样的运行不进 `tableCost` 的合计，个数在 `ownRuns`，大于 0 时不能叫全表合计。自备 Key（`byok`）口径不变。等确认期间付费方变了（换账户、改回官方），`confirm` 先按新的付费方重新预估并再问一次，不直接开跑。

**抽取列 id 字段升级修复（dev-board#2908）**：0.96.0 建的库里 `extraction_run.columns_json` / `extraction_file.column_ids` 是 `varchar(2048)`，0.97.0 起实体是 TEXT，但 ddl-auto: update 不改已有列类型，超过 2048 字的列 id 清单（50 列 × 64 位 id 最长 3249）在落库时报 22001、用户见「服务器内部错误」。`service/ai/extraction/ExtractionColumnTypeRepair` 在 `StartupDataInitializer` 里（第一次 JPA 查询之后、接收请求之前）按 JDBC 元数据只改「有长度上限的 varchar」：PostgreSQL `ALTER COLUMN … TYPE TEXT`（`SET LOCAL lock_timeout = '10s'`，不重写表）、H2 `SET DATA TYPE TEXT`（H2 PostgreSQL 模式下 TEXT 是不限长的 CHARACTER VARYING，所以判据看 COLUMN_SIZE 而不是类型名）、MySQL `MODIFY COLUMN … TEXT`；失败只记 ERROR 不挡启动。手工版 `db/migration/extraction_column_ids_text.sql`。回归：`ExtractionRunServiceTest.longColumnIdListsSaveOnAnUpgradedSchema`（H2，含继续时锁列改写 `column_ids`）、`ExtractionColumnTypeRepairPostgresTest`（临时 PostgreSQL 集群，无二进制时跳过，可用 `PG_BIN`）。实体里把 `length` 改成 TEXT 的同类改动都要配这样的修复。

**这是 manifest permissions 第一次成为真实边界**：缺 `file_read` 时 `files.*` 直接 `permission_denied`；`network` 决定 PluginWebController 下发的 CSP 是 `connect-src 'none'` 还是 `connect-src https:`。JAR 插件同 JVM 同权限，做不到这一点。

插件级 KV 存宿主 `localStorage` 的 `awd_plugin_kv_<pluginId>`，总量 64 KB、每设备各一份——大数据用 `docs.*`（见下一段）；`files.read` 文本上限 5 MB（超限截断且 `truncated:true`，不报错），扩展名不在可抽取文本白名单里的按二进制拒绝。

`manifest.packs: ["<packId>"]`（v2.3）：在线安装成功后 `PluginMarketService` 逐个 `NativePackService.installAsync`，**装不上不回滚插件只记 WARN**。

示例：`examples/hello-web-plugin/`；SDK 源头 `sdk/plugin-sdk/`（官网模板里那份是分发副本，必须逐字节一致）。

### 能力槽与能力包（v2.10 §15，dev-board#497，2026-09-07）

第六种扩展形态**不是新形态**：能力包就是带 `contributes.capabilities` 的普通插件包，复用插件 id、
启停、封禁、rescan、签名全套设施。新的只有「槽」这层间接：`com.checkba.service.capability`
（`CapabilitySlotRegistry` 槽表+候选+选择位+降级、`CapabilitySourceFetchService` 从 GitHub 拉源码、
`CapabilityInstallService` plan/apply 两步）+ `controller/CapabilityController`（`/api/capabilities`，
admin 同 PluginDevController 口径）+ `service/ai/tools/CapabilityTools`（四枚工具）+ 设置页
`AdminPane.vue` 的 `capabilities` 分区。首期只注册一个槽 `litigation.diagram`（协议 `litviz-cli/1`）。

- **槽的消费方接法**：`@PostConstruct` 里 `slotRegistry.registerBuiltin(slotId, () -> 自己的内置链)`，
  再在自己的资源解析链**最前面**插 `slotRegistry.resolve(slotId, includePack)`。`resolve` 只回答
  「有没有选中一个非内置实现」——选了 builtin / 没选 / 选中的实现坏了都返回 empty，消费方接着走原有链。
  **内置定位逻辑因此只有一份**，别在槽里再抄一遍。`LitigationVisualService` 是唯一先例。
- **注入必须是 `@Autowired(required=false)` 字段注入**：`LitigationVisualService` 在单测与 EvalHarness
  里是直接 `new` 出来的，构造器注入会让那些场景整片红；同时 `CapabilitySlotRegistry` 构造器持有
  `PluginService`，改成构造器注入还会成环。
- **三档形态决定谁能装**：`web`/`data` AI 可自动装，`process`（宿主机起进程）默认拒绝，只有
  `system_setting` 的 `capability.dev-mode=true` 时才以 `.awd-dev` 标记安装并在 UI 上永远标「未签名」。
  `backendJars`/`tools`/`skills`/`packs` 任一非空仍一律拒装——免签路径不许绕过签名闸。
- **`PluginDevService.validateManifest` 的 frontendEntry 限制已放宽**（只在「无 frontendEntry 且声明了
  至少一项声明式贡献」时放行）。这条同时惠及纯模板/画像包。改这里要记得 `installFiles` 是
  项目内 dev 直装与「从本地目录装」（能力包）的**唯一**共用实现，两条路的校验必须永远同一套。
- **地雷**：① `capability_install` 只做 plan，绝不落盘；模型必须 `<question>` 停机等用户确认后才调
  `capability_install(planId)`（旧名 `capability_apply` 是 V4 兼容壳）。② 这四枚工具的登录+admin 闸写在 `CapabilityTools.requireAdmin()` 里，
  **不能靠 skill 的 allowed_tools**（只裁可见性不拦分发）。③ `CapabilitySourceFetchService` 是全系统
  唯一「从任意 URL 取代码到宿主机」的路径，URL 白名单/SsrfGuard/限额/解包安全闸四条缺一不可；
  测试注入 `setDownloader` 用本地 tar.gz，**永远不上网**。④ 选择位 `capability.<slot>.selected` 写空串
  与写 `builtin` 语义相同，`effectiveRef()` 是唯一判据——回滚历史里存的必须是 effective 值，
  否则从初始态切走一次之后就永远回不去。

### 插件开发形态（dev-board#61，2026-08-20）

第五种信任路径：**本机用户自己写的插件免签直装**（区别于广场的审核+验签+装后默认禁用）。
链路：项目根「插件开发/<id>/」文件夹是源码（manifest.json + web/，文件树可见、CodeMirror
可编辑、进版本记录）→ `PluginDevService.install` 校验后拷进本机 `plugins/<id>/` + rescan +
**启用**。装出的目录带 `.awd-dev` 标记（JSON：projectId/folderId/installedAt）——
装机拒绝覆盖无标记（=广场装的）同名目录，`dev/uninstall` 也只认带标记的目录。

- **安全红线：dev 安装只收纯 Web 插件**——manifest 的 backendJars / tools / skills / packs
  任一非空一律拒装（JAR 与宿主同 JVM 同权限，免审路径会把签名闸变成摆设；沙箱 Web 插件
  才配「写完直接跑」）。校验错误逐条拼在 IllegalArgumentException.message 里，
  面板与 AI 工具都按原文展示/返回（AI 靠它自我修复迭代）。
- 端点 `/api/plugins/dev/*`（scaffold/status/install/uninstall，PluginDevController，
  写操作 admin 同市场口径）；AI 工具 `plugin_dev_scaffold` / `plugin_dev_install`
  （PluginDevTools，新工具组件记得同步 RealToolBeans——已加）。
- 内置 skill `backend/skills/plugin-dev/`（enabled_by_default:false，requiresSkill 门控
  左栏「插件开发」面板 PluginDevPanel.vue，rail 排在 market 之后）。**prompt.md 是
  Web 插件开发的权威 spec**（目录契约/manifest 规则/沙箱边界/SDK 桥 v1+v2.5 全量 API/迭代流程），
  改桥协议或 manifest 规则时必须同步它，否则 AI 会按旧契约写插件。dev 安装的插件 manifest
  `tools` 强制为空，所以 `tools.invoke` 在本机自测环境下永远只收 `invoke_failed`——
  prompt.md 已加提醒，别让 AI 对用户承诺一个本机测不出效果的功能。
- 骨架模板在 `backend/src/main/resources/plugin-dev/`（template-index.html +
  awd-plugin-sdk.js 副本）。**SDK 至此有四份分发副本 + 宿主端实现**（原三份 + 本 classpath
  副本），classpath 副本与源头的逐字节一致由 `PluginDevSdkParityTest` 守着。
- 文本扩展名白名单已放宽到代码文件（json/js/mjs/css/html/htm/yml/yaml），前后端两张表
  必须一致：`TextFileEditTools.PLAIN_TEXT_TYPES` 与 `fileOpenTabs.js` 的 `PLAIN_TEXT_TYPES`。

## 注册与加载链路

1. 静态注册：`frontend/src/config/leftSidebarPlugins.js` 导出 LEFT_SIDEBAR_PLUGINS + `getPluginsForUser(role)`。
2. project-overview.vue 计算属性（~:1581）合并静态列表与 dynamicPlugins。
3. 动态插件：`loadDynamicPlugins()`（~:6261）调 `GET /api/plugins/list`，映射成 `{key:'plugin-<id>', pluginId, label, icon, isDynamic, permissions, frontendEntry}`。`frontendEntry` 经 `api.js` 的 `resolvePluginEntryUrl(id, entry)`：相对路径 → `<apiBase>/api/plugin-web/<id>/<entry>`，绝对 URL 原样。**`key` 是 `plugin-<id>`，`pluginId` 才是原始 id**——桥的握手上下文与 KV 分区键用后者，混用会让插件存储串到别的键上。
4. 面板分发（~:531-563）按 leftPaneKey：dd-files→DdFilesPanel、desensitize→DesensitizePane、easyvoice→EasyVoicePane、search→SearchPanel、files→文件树、动态→PluginPane、其余→占位符。
5. 后端 PluginService：由 `StartupDataInitializer` 在普通 Bean 构造完成后、WebServer 接收请求前扫描 `plugins/`（可配 `ai.plugins.dir`），读 manifest.json → PluginMetadata；有 backendJars 时独立 URLClassLoader 加载，扫 langchain4j @Tool 类注册进 ToolRegistry。`POST /api/plugins/rescan` 热重扫。

## skill 文件格式（docs/SKILL_SPEC.md、docs/PLUGIN_SPEC.md）

**跨境 NDA 与 SAFE 审查（dev-board#1954）**：`backend/skills/cross-border-nda-safe-review/` 是双语、默认启用、可停用的 `restrict` Skill，清单（G 准据法/争议解决、R 剩余信息、I 知识产权、M MFN/按比例认购权附函、L 清算优先权与转换、B 双语一致、X 跨境监管）是**待律师复核的草稿**，name/description/prompt/output 都标明不构成法律意见。编辑面只放带修订痕迹的锚点/查找替换（`doc_find_text`→`doc_replace_at_anchor`、`office_replace_text`/`office_replace_batch`），刻意不放 `doc_find_replace`/`doc_modify_paragraph`/`doc_insert_*`/整篇写入；`propose_revision` 是本机 MCP 服务器给外部 Agent 的工具，不在 ToolRegistry，只在 prompt 里说明。触发词一律「审查动作 + 文件类型」且长于 contract-review 的同义词，避免只提文件名就裁工具、或并列时并入 contract-review 白名单。合成夹具与植入问题清单在 `fixtures/cross-border-review/`（`gen-cross-border-fixtures.py` 可复现生成），`CrossBorderNdaSafeReviewSkillTest` 守注册、路由、编辑面与夹具覆盖；它不证明真实模型的审查质量。

**法律资讯审校（dev-board#1771，社区愿望 PR#1628）**：`backend/skills/legal-news-review/` 是可启停的双语 Skill，默认启用，非强制内置工作流；通过具体触发词、手动选择或 `use_skill` 使用。采用 `passthrough`，保留各宿主原有读取、检索和编辑能力；工具列表同时披露法律检索与网页读取。先确认尚缺的范围/法域/时点/联网许可，建立覆盖台账，区分已核验、待确认、不适用与范围外；只有明确要求才修订，不能把来源不可访问判成事实错误。`LegalNewsReviewSkillTest` 验证真实注册、语言、路由、启停与客户端工具面；提示词本身不能作为事实准确率或真实模型行为已通过的证明。源码随包分发不等于已安装客户端已可用。

目录式：`skills/<id>/skill.yml + prompt.md`。skill.yml 字段：`id`（必需，kebab-case，启停键）、`name`、`description`、`triggers`（必需，关键词数组，用户输入"包含"即命中；拉丁串两端要求整词，口径见下文「触发词匹配口径」）、`prompt`（默认 prompt.md）、`tool_policy`（`passthrough`（缺省，不裁工具）/ `restrict`）、`allowed_tools`（须为 ToolRegistry 真实工具名；只在 `restrict` 下参与裁剪）、`output`、`requires`（如 evidence.retrieve.v1，v1 仅声明）。未知字段忽略；解析失败跳过不阻断。

**应用语言字段（EN 版 PR5，全部可选）**：`languages`（数组，可用的应用语言；**缺省 = 只在 zh-CN 可用**——存量第三方 skill 没这个字段，英文版自动隐藏，方向安全）、`name_en` / `triggers_en` / `output_en`（英文侧文本；triggers_en 只在 en-US 参与匹配，zh-CN 匹配行为不变）、目录下可放 `prompt.en.md`（存在即加载，英文注入优先用它，缺省回退 prompt.md）。语言过滤收口在 `SkillRegistry.isAvailable`（match/钉选/注入三条路径共用，不会只滤列表不滤注入）；内置三 skill：股东大会核查与上市路径 `languages: [zh-CN]`（中国法深度绑定，且后者触发词含 IPO/SPAC/VIE 会命中英文输入，必须真隐藏），诉讼可视化双语（带 triggers_en + prompt.en.md）。守卫在 BuiltinSkillsTest / SkillRouterTest 的语言组测试。注意 `/api/skills/list` 与广场列表**不做**语言过滤（管理面照常展示，只是英文模式下 zh-only skill 永不注入）。**因此该列表带了 `available` 字段（= `SkillRegistry.isAvailable`）与 `nameEn`**：对话面板那个「主动加载技能」选择器必须自己按 `available` 滤一道，否则英文界面下用户能勾中一个 zh-only skill，勾了永远不生效也没有提示。

插件携带 skill：manifest.json `skills` 字段列子目录名，PluginService 只收集目录（`getPluginSkillDirs()`），解析/启停归 SkillRegistry，记 sourcePluginId。

manifest.json 要点：id（必需）/name/version/icon/author/permissions（file_read/file_write/network/editor）/tools[]/frontendEntry/backendJars[]/skills[]。

## skill 注入对话链路（backend/src/main/java/com/checkba/service/ai/skill/）

- `SkillRegistry.java` — 发现/加载：扫内置 skills/ 目录 + 插件携带目录，SnakeYAML 解析，id 去重（先扫到优先）；`isAvailable` = 自身启用 且 所属插件未禁用。
- `SkillRouter.java` — `match(userInput)` 取最长命中关键词（自动匹配仍是单选）；`activateForTurn(conv, input, pinnedSkillId, manualSkillIds)` 每条用户消息刷新一次**生效集合**；`activeSkills(conv)` 返回 `List<ActiveSkill(definition, displayName, source)>`（`activeSkill` 是它的单值出口）；`visibleTools` 先看 `tool_policy`——**任一生效 skill 是 passthrough 就整轮不裁**，全体 restrict 时才按整个集合的 allowed_tools 并集 ∪ baseTools ∪ `ORCHESTRATION_TOOLS` 裁剪（业务工具零命中则不裁剪）；`promptInjectionFor(skill)` 拼一个 skill 的注入块；`displayName(skill)` 按应用语言解析展示名。
- **生效集合 = 手动选择 ∪ 触发词自动命中**（2026-08 AI 面板 skill 可见性改造）：
  - 手动选择来自 `POST /api/agent/chat` 的 `skillIds`（旧字段 `pinnedSkillId` 收编为「只有一项的手动列表」，已 `@Deprecated`）。**无状态**，前端每轮携带，后端不持久化。
  - **并集而不是覆盖**：手动选择表达的是「这轮务必带上它」，不是「只准用它」。集合顺序把手动放在前面，于是 `activeSkill` 这个单值出口仍返回用户明确选的那个（旧的「钉选优先于触发词匹配」语义因此保持）。
  - 同一个 skill 既被手动选中又命中触发词时只出现一次，source 标 `manual`。
  - 埋点 `skill.activated` 每个生效的 skill 各一条（`how` 取值仍是旧字面量 pinned/matched，官网账本按它分组）；`matter.classified` 只取首个——一轮对话只能有一个事项类型。
- **第三条生效路径：模型中途调 `use_skill(skillId)`**（dev-board#1065，对标 Claude Code 的 Skill 工具）。前两条（手动选择、触发词）都在起跑时、都要求用户说对词；
  这条让模型自己判断「这件事该按某个 skill 的流程走」（「把这次股东会的材料核一遍」一个触发词都没有）。工具 `tools/SkillTools` 返回
  `SkillRouter.skillInstructionsFor(skill)`（模板 + 输出约定，语言同注入口径）作为工具结果；编排器分发后调 `SkillRouter.activateMidRun`：
  restrict 且白名单非空的记进 `midRunByRun`（与 `activeByRun` 分开，不进 `activeSkills`，所以不补注入 system、不发 `skill_update`），
  并把 allowed_tools 涉及的类目并进展开集。**中途生效只加不减**：`visibleTools` 在起跑时已裁过的回合里并上它的白名单，起跑时没裁的回合维持不裁。
  可调用口径 `SkillRouter.invocableSkill(s)` = 可用（`isAvailable`）且**不是仅手动**。模型从 `list_tools()` 目录页末尾的 skills 段拿 id。
  **写 skill 的人要知道**：`description` 的第一行会原样出现在模型的目录里（截 120 字），它现在是模型决定调不调这个 skill 的唯一依据——写成一句「做什么、什么时候用」。
- 编排接入（纯旁路两处）：`AgentOrchestrator.java` activateForTurn + 发 SSE `skill_update`（~:430）+ visibleTools（~:1160）；`ContextAssemblerService.java` **activeSkills→promptInjectionFor 逐个注入**（~:165）。ASK 模式跳过注入，且手动选择在 ASK 下整体不参与激活。
- **地雷已修（别改回去）**：`ContextAssemblerService` 原来在注入处自己 `match(userPrompt)` 重新匹配了一遍，判据与编排器裁工具用的那套不是同一个——于是 pinnedSkillId **只裁工具不注入 prompt**，`enabled_by_default` 之外最阴险的一类静默故障。现在两者同源读 `skillRouter.activeSkills(conversationId)`。**注入侧一律不许再 match 一次。**
- 配置：`SkillProperties.java`（ai.skills.dir / base-tools / disabled-cache-ttl-ms / registry-url）。

### tool_policy、allowed_tools、base-tools 与编排类工具（写 skill 前必读）

**裁不裁工具是 skill 自愿声明的**（dev-board#799，审计 A2）：skill.yml 的
`tool_policy: passthrough | restrict`，**缺省 passthrough = 不裁剪**，`allowed_tools` 这时只是
说明能力边界的文档。改之前裁剪与否只看 `allowed_tools` 有没有内容，而它的缺省是空 ArrayList——
于是「本身不带工具」的 skill（`desensitize` / `text-to-speech`，它们的作用是把用户引导去左栏面板，
**刻意不带工具是有意设计**）一旦被触发词命中，整轮可见工具从一百多个塌缩成 base-tools ∪ 编排类
工具十来个、`doc_*` 全部消失，模型只能回一句「我无法修改文档」；而 `text-to-speech` 还是
`enabled_by_default: true`，默认对所有用户生效。误配置回退救不了它：那条判据是「filtered 里是不是
只剩编排类工具」，base-tools 的三个恰好让它为假。不报错、不告警，表现只是「AI 突然不会改文档了」。

三条配套规则：
- **多个 skill 同时生效时，任一 `passthrough` 就整轮不裁**——收窄必须全体同意，否则裁掉的正是
  那个 skill 没机会用白名单申报的能力。
- **`restrict` 却没写 `allowed_tools`** 按 passthrough 兜（加载期 warn）：真按它裁就是上面那个 P1。
- 无法识别的 `tool_policy` 值同样回落 passthrough（判不准时不裁剪）。

八个自带 skill 里六个显式写了 `tool_policy: restrict`（= 保持现状，各自 yml 里有一段理由），
`desensitize` / `text-to-speech` 不写。

**`restrict` 的 skill 白名单必须含编辑面**（dev-board#818，2026-09-22）：裁剪只影响可见性、
不报错也不告警，白名单里没有 `doc_*` / `office_*` 时，命中那一轮模型看不见任何编辑原语，
表现就是「AI 突然不会改文档了」——与 A2 同一形态，只是清单非空所以更隐蔽。
`meeting-recorder`（默认开、触发词「会议纪要」很宽）与 `listing-pathway`（触发词含 IPO/VIE/SPAC）
此前正是这样，已补齐读写基本面（`doc_get_document_text` / `doc_get_outline` / `doc_find_text` /
`doc_get_cursor_context` / `doc_insert_at_cursor` / `doc_insert_under_heading` / `doc_insert_table` /
`doc_find_replace` / `doc_replace_selection` / `doc_undo`）。
**两族都要列**：`ClientCapabilityService` 按会话客户端只放行其中一族（工作台 LOWA 会话见 `doc_*`，
Office/WPS 任务窗格会话见 `office_*`），skill.yml 不能替它挑；只列一族等于对另一类客户端完全失能。
守卫：`BuiltinSkillsTest.restrictingSkillsCarryTheEditingSurface` 给三个 restrict skill 钉了下限，
回放用例 `skill-meeting-recorder-doc-editing-surface-visible`（LOWA 会话）与
`skill-listing-pathway-office-editing-surface-visible`（Word 任务窗格会话，用例里写
`clientCapability: office` 让 `EvalHarness` 登记会话能力）各守一族。
`skill-listing-pathway-trigger-trim-xml` 仍断言裁剪发生——判据换成了「`doc_open_file` /
`doc_start_stream` / `doc_apply_standard_format` 仍在白名单外」，别把它改成整族放开。

### 触发词匹配口径（`SkillRouter.containsTrigger`）

**子串匹配 + 拉丁串两端整词**（dev-board#818）。用户输入与触发词都先转小写，然后：
- 触发词那一端是 ASCII 字母/数字时，输入里相邻的那个字符不能也是 ASCII 字母/数字；
  中文、空白、标点、串首串尾都算边界。同一触发词在输入里出现多次，有一次落在边界上就算命中。
- 触发词两端都不是拉丁字母数字（绝大多数中文触发词）时退化为纯 `contains`，**行为逐字节不变**。

为什么不是全局整词：中文没有词分隔符，「上市路径」在「公司上市路径选择」里就是紧贴中文出现的，
套 `\b` 会让中文触发词一个都匹配不上。为什么不是纯 `contains`：`IPO` / `VIE` / `SPAC` 这类
三四字母缩写会把「VIPO 品牌」「IPOS 系统」「view」「space」也算命中，而命中一个 `restrict` 的
skill 是有代价的（注入无关指引 + 裁工具）。

**它治不了中文语境的过宽**：「帮我把这段 IPO 条款改一下」两端是空格与中文，照样命中。
这一半只能靠两件事兜——把短词写成短语（`红筹`→`红筹架构`/`红筹上市`，`借壳`→`借壳上市`，
`证券化`→`证券化路径`/`实现证券化`，`整理会议`→`整理会议录音`/`整理会议记录`），
以及上面那条「白名单带编辑面」，让误命中退化成「指引不对但能力还在」。
单测 `SkillRouterTest.latinTriggersMatchWholeWordOnly` / `chineseTriggersStayContainsMatching`，
触发词清单守卫 `BuiltinSkillsTest.overBroadTriggersAreTightened`。

命中一个 `restrict` 的 skill 后模型可见的工具 = **allowed_tools ∪ base-tools ∪ 编排类工具**，
三份来源语义不同，别合并：

- `allowed_tools`（skill.yml）——本 skill 的业务能力清单。**不是**「常用工具默认都在」，需要的每个工具都得逐个列出，漏一个就等于对模型隐藏了这个能力。
- `base-tools`（application.yml `ai.skills.base-tools`，只有三个：`read_document / list_files / query_memory`）——业务能力兜底，随部署形态可调。
- 编排类工具（`SkillRouter.ORCHESTRATION_TOOLS`，当前 `todo_write` / `dispatch_subtask`）——**恒定可见，任何 skill 都裁不掉**。编排能力属于「Agent 怎么干活」，不属于任何业务领域。刻意写死在代码里不做成配置项：做成 yml 的话 prod/desktop 覆写一次就能重新裁掉它，而这个故障是静默的。护栏是 `SkillRouterTest.orchestrationToolsAlwaysVisible`（用一个 allowed_tools 故意不含它们的假 skill 断言）。反问走 `<question>` 标签、不是工具，所以不在这组里。

顺带的语义变化：白名单零命中的回退判据现在排除编排类工具（「业务工具零交集」才回退不裁剪），否则「零交集」永远至少剩那两个，原来的误配置保护会被静默废掉。

裁剪只影响可见性、不拦分发（SkillRouter 类注释）。后果是：漏列的工具在**原生 function calling** 下模型压根看不见（永远不会用），但在 **XML 兜底协议**下模型凭 system_prompt 的记忆写出 `<tool_code>` 仍能被分发成功。**同一个 skill 的能力边界因此取决于当前模型走哪套协议**——这类 bug 在换模型时才暴露，排查时先看协议再看白名单。

2026-08 实例：两个自带 skill（`shareholder-meeting-verification`、`listing-pathway`）都漏了 `dispatch_subtask`，而它们恰好是 `prompts/system_prompt.md` 第 6.5 节明确要委派子 Agent 的长程任务。已补上（#323），并由回放评测用例 `skill-shareholder-meeting-dispatch-subtask-visible`（`backend/src/test/resources/ai-eval/cases/cases-skill.json`）守住「skill 命中时 dispatch_subtask 在可见工具集里」。这两处显式声明在编排类工具恒定可见之后**已经冗余，但刻意保留**——显式声明无害且自文档，删掉会让 skill.yml 看起来「不需要子 Agent」。

## skill 目录：可写 vs 只读内置（2026-08）

`SkillRegistry` 扫**两个**目录：

1. `ai.skills.dir`（默认相对目录 `skills`，**可写**）——广场安装/卸载的落点。
   打包态后端 cwd 是用户数据目录，所以它解析到 `<userData>/skills`。
2. `ai.skills.builtin-dir`（**只读**，绝对路径）——随发行版分发的内置 skill。
   桌面端用 `AI_SKILLS_BUILTIN_DIR` 注入 `Resources/skills`；dev 态留空。

**先扫可写目录**：id 去重是「先扫到优先」，于是广场装的同 id skill 能覆盖随包内置的
那份——内置 skill 出问题可以走广场热修，不必等客户端发版。

**历史坑（v0.11.1 及以前）**：`backend/skills/` 从未进过安装包，而打包态 `skills`
相对目录解析到一个空目录——上市路径与股东大会核查两个内置 skill **在发行版里根本不
存在，只在 dev 生效**。已实证（发行版 Resources 下无任何 skill 痕迹）。修复即上面的
双目录 + extraResources。`SkillRegistryTest` 有六条测试钉住这套语义。

内置 skill 的 `allowed_tools` 是否都是真实工具名，由 `BuiltinSkillsTest` 反射扫
`@Tool` 方法名逐条核对——上面那条「部分写错更阴险」的地雷从此会在 CI 里红。

## 启停存储与过滤

- 存 `system_setting` 表（key/value 键值），值为禁用 id 的 JSON 数组，默认全启用，内存缓存 TTL 5s：插件 `ai.plugins.disabled`（PluginService），skill `ai.skills.disabled`（SkillRegistry）。
- **插件工具的过滤在 ToolRegistry 而非 PluginService**（Phase 3A）：getAllSpecifications / toolNamesLongestFirst / resolve 三处消费点全部隐藏禁用插件的工具；分发前还有 `missingPermissionsForTool` 权限校验。
- skill 过滤在 SkillRouter.match 的 isAvailable 检查。
- **启用插件 = 启用它携带的 skill（dev-board#132，2026-08-23）**：插件携带的 skill 惯例写 `enabled_by_default:false`（插件没装前别出现），于是「装完插件、点了启用，工具注册上了但 skill 仍禁用、对话里触发词永不命中」是第三个看不见的开关。`PluginService.setEnabled(id,true)` 在 `loadJarsIfAbsent` 之后先 `skillRegistry.rescan()` 再 `enableSkillsFromPlugin(id)`（只翻本插件 `sourcePluginId` 命中的 skill，别的插件/内置 skill 不碰）。禁用插件不反向操作——`SkillRegistry.isAvailable` 已按所属插件的启用态兜住。护栏 `PluginServiceTest.enablingPluginEnablesCarriedSkills/disablingPluginLeavesSkillStateAlone`、`SkillRegistryTest.enablingPluginEnablesItsCarriedSkills`。

## 宿主通用入口「审阅」（C1，dev-board#1873，0.92）

插件在**全局工作区视图**上声明 `"entryPoint": "reviews"`（目前唯一取值；校验三处同口径：`PluginManifestContractValidator.VIEW_ENTRY_POINTS`、`frontend/src/utils/pluginViews.js` 的 `VIEW_ENTRY_POINTS`、`scripts/plugin-dev.mjs` + `manifest.schema.json`），再经 `awd.call('ui.setEntry', { entry, visible, badge })` 报告是否适用与待处理数（`badge` 0–99 整数，类型不对 `invalid_params`；未声明入口 `permission_denied`；未连账户 `unavailable`）。
- 状态**只在本机**：`composables/useHostEntries.js` 按官网 accountId 存 uni storage（`awd.hostEntries.v1`，最多 20 个账户）；不上传任何服务器（待处理法律事项数不出本机，CEO 11-28）。切账户先清空 accountKey 再重读。
- 显示（`pages/project-overview/reviewsEntry.js`）：一个插件适用 → 徽标挂它自己的 rail 按钮 + 欢迎页一行；两个以上 → rail 末尾多一个 `host-reviews` 通用项，点开 `uni.showActionSheet` 选插件。插件名不改。
- SDK 便利方法没加：`awd-plugin-sdk.js` 有 10 份必须逐字相同的副本（含 6 个官方插件），改它要连带插件发版；下次 SDK 同步时再补 `awd.ui.setEntry`。
- 文案规则（owner）：只说「审阅」，不用 审定 / 定稿 / finalise。

## 「不给 AI 看」与插件（dev-board#2801）
契约见 `ref/ai-chat/ai-blocked-files.md`。插件的前端和后端都算 AI 一侧：清单里这份文件只显示「一份不给 AI 看的文件（编号）」，正文、字节、OCR、建链和编辑器命令都拒绝；`ui.openFile` 照常（那是律师在点）。例外是脱敏面板走的宿主服务 `sensitive`：律师面板认得原件；AI 发起时一律各类全遮、例外词不生效、预览不回正文。`sensitive.redact` 成功后宿主调 `actions.redacted`，由工作台问律师一次「原件还给不给 AI 看」，插件不参与、也收不到回答。
宿主服务的返回统一在 `HostServiceRegistry.invoke` 出口遮掉被标记文件的名字（按这次调用传入的项目算，它可能不是当前打开的那个），新服务不用自己遮名，正文仍要自己先判断。

## 已知地雷

- 新增面板型插件三步缺一不可：leftSidebarPlugins.js 注册 + project-overview.vue 面板区加 v-else-if 分支 + 组件本身；漏第二步就是"加载中..."占位符（股东大会曾长期如此，现已实现）。
- **下线一个面板型插件只删 rail 那一条就够**：`v-else-if` 分支与组件留着不会被渲染（`leftPaneKey` 永远取不到那个值），删了反而让恢复变成重写。股东大会核查就是这么下的。
- **面板不要自画标题**：左栏标题由外壳的 `.sidebar-header` 统一出，面板里再画一份就是同屏出现两次（诉讼可视化/会议录音/股东大会核查都犯过）。面板内部只画分组头，密度用 `App.vue` 的 `--awd-panel-*` 令牌，见 sidebar-shell.md。
- skill 的 allowed_tools 写错工具名不会报错，只是白名单零命中回退不裁剪——排查工具可见性问题时先核对 ToolRegistry 真名。**部分**写错更阴险：剩下的名字还能命中，裁剪照常生效，写错的那个工具就静默消失了。（前提是这个 skill 写了 `tool_policy: restrict`；没写的话 allowed_tools 压根不参与裁剪，写错也毫无症状。）
- `RealToolBeans.instantiateAll()`（评测用的工具 bean 清单）与生产的 `AgentToolComponent` 实现集**不是自动同步的**：`TodoTools` 就不在里面，所以 `todo_write` 在回放评测里根本没注册，评测断言不到它的可见性。新增工具组件时要顺手补进去。
- 插件启停语义只影响可见性，不拦截历史工具调用回放。
- **Web 插件的 `frontendEntry` 校验失败是静默降级**：指到 `web/` 之外或文件不存在时 `PluginService` 把它置空并记 WARN，前端表现为「未配置入口地址」的空面板——面板空白先查后端日志的这条 WARN，别去前端找。
- **PluginPane 每次桥调用都重读 `/api/plugins/list` 比对授权（`verifyAuthorization`），比的是 `authorizationFingerprint`，不是整条记录**：列表里工具说明、视图/主题/模板/样式/依据来源的 name/description 按界面语言返回，整条比较会让「切换语言」被当成授权变化——下一次桥调用就作废实例、按 `:key=sessionGeneration` 重建 iframe，所有插件回到入口地址、丢掉当前页签与路由（0.86.0 律所管理 B5）。新增按语言本地化的字段时，同步加进 `LOCALIZED_CONTRIBUTION_TEXT` 或工具的剔除表；安全相关字段（权限、版本、入口、工具名与工具权限、各贡献项 id/文件/入口/服务）不能剔。回归：`frontend/tests/plugin-sdk/live-authorization.test.mjs`。
  **已知成本（dev-board#2055，lead 2026-12-07 决定保留）**：每个桥调用前后各读一次整张列表（调用前核验 + 回响应前再核验），即一次调用 = 两次 `getPlugins`。本机 Neo 实测每次调用约 6 ms、日历启动约 18 个调用；后端慢或插件多时会线性放大。这是「无 TTL、CLI 重装/停用不发界面事件也要即时生效」的撤权契约，不要私自加缓存或 TTL；要优化先提方案（例如只合并同时在途的读取）。
- **插件工具权限升级必须重新征得同意（0.86.1 安全修复）**：`PluginToolApprovals` 给每个插件工具记「安全定义」——access（取声明与 handler 绑定的宿主服务操作档位的高者，未声明按 write）、confirm、对外 MCP 投影生效值、handler、inputSchema 摘要；`contributes.mcpServers` 的远程工具记「url|connectionId|credentialKey + inputSchema」，`contributes.evidenceSources` 的 mcp 来源记「url|token|tokenSettingKey|tool」摘要（未批准时 `retrieve` 返回空）。**生效档位 = 声明与 handler 绑定的宿主服务操作档位取高者**（`PluginToolApprovals.effectiveAccess`），`ToolRegistry.mcpCandidates`/`declaredReadToolNames`/审计都按它判——声明 read 却绑写操作的工具不会被当只读工具投影或在 ASK 放行。已批准基线存 `system_setting` 的 `ai.plugins.tool-approvals.<id>`（**刻意不在 `plugin.<id>.` 下**，那里插件自己能写），卸载不清。`PluginService.loadPlugins` 在 `plugins.add` 之前对账：不升级的定义获批且基线跟过去（降档后再升回去照样要批），升级的进 `pendingToolChanges`、基线保留旧值。升级 = access 升档、confirm 放松（always>auto>never）、MCP 投影从关到开（非 read 降成 read 随缺省打开的除外）、非 read 工具改 handler/schema、新出现的非 read 工具（改名同此）、远程 MCP 工具新增/改地址或凭证引用/改 schema；降档、改文案、read 工具改 handler/schema、新增 read 工具不打扰。无基线（键**不存在**；存了空串/坏值按空基线，失败方向是拦）时：广场/内置按当前定义建基线（装/启用本身经验签与确认，也覆盖升级前已装的插件），**dev 直装从空基线算**（装完即启用，且 Agent 能经 `plugin_dev_install` 自己重装）。闸在后端且**按对象引用判**（`approvedToolDefinitions` 是 IdentityHashMap 集合）：`ToolRegistry.bind` 不绑未批准对象 → 不下发、不投影 MCP、`requiresConfirmation`/`execute` 都找不到；JAR 工具在 `doExecute` 的 fromPlugin 分支与 `getAllSpecifications` 里按名查 manifest 条目；`PluginMcpService.bindings/call` 同样跳过/拒绝（UI 直调也拦）。待批准的工具只以**无参占位规格**下发（`ToolRegistry.pendingApprovalStubs`，说明写「待用户批准」，不带新定义的入参，不进 MCP 投影）：模型照用户要求去调时 `doExecute` 解析不到已批准工具，回 `pendingToolNotice`（点名工具、指向「插件中心」）——不下发占位的话模型只看到工具消失，会对用户说「没装这个插件」（真机实测过）。批准：`POST /api/plugins/{id}/tool-approval {token}`（仅管理员，token = 列表 `toolApprovalToken` = 当前全部定义摘要，查看期间插件又变了回 409；列表通过 `PluginService.toolApprovalView` 在与 rescan/approve 共用的锁内一次读取待批变更与 token，防止旧提示配上新定义凭据）；宿主内置安装路径：`PluginBundledInstaller.install` 直接把已落盘的包写成基线；`LawFirmBundledPluginInstaller` 调 `approveBundledToolDefinitions(id, 内置清单)`，只有当前加载的定义恰好等于内置清单才批准（安装与批准之间被别的来源换掉则照常待批）。`pendingToolNotice` 只在该名字解析不到任何已批准工具时才给（别的插件同名待批条目不挡真正可用的工具）。前端：`utils/pluginToolApproval.js` 弹本地化提示逐条点名工具与变化，入口是 MarketDetailPane 横幅、广场更新后（MarketDetailPane/MarketPane）、PluginDevPanel 装完。列表工具条目现在带 access/confirm/mcp/handler/inputSchema（PluginPane 授权指纹据此作废旧实例），`pendingToolChanges`/`toolApprovalToken` 从指纹里剔除（批准不重建面板）。**手工往 `getPlugins()` 塞元数据的测试要调 `approveToolChanges(id, null)`**，mock PluginService 的测试要 stub `isPluginToolApproved`/`isToolDefinitionApproved` 为 true，否则工具被当成未批准。已知边界：JAR `@Tool` 只对 manifest 里有同名条目的生效（JAR 代码本就在宿主进程里跑，签名广场是唯一来源，不靠本基线兜）；插件级 `permissions` 与工具级 `permissions` 的变化、`agent` 可见性、`connection` 型 handler 指向的连接声明不在本基线内；多实例部署时别的实例要等下次 rescan 才看到批准（失败方向是继续拦）。回归：`PluginToolEscalationConsentTest`、`PluginControllerToolApprovalTest`、`frontend/tests/plugin-sdk/tool-approval-prompt.test.mjs`、`live-authorization.test.mjs`。
- **Manifest icon fallback (dev-board#2134)**: plugins without an entry in `frontend/src/config/pluginIcons.js` show their own manifest `icon` in the rail, tabs and Marketplace. Backend `GET /api/plugin-web/{id}/__icon` (`PluginService.resolvePackageIcon`) serves only the file the manifest names: relative image path (png/jpg/webp/gif/svg), canonical path inside the plugin dir, at most 2 MB, CSP `default-src 'none'`, `private, max-age=300`; served for installed-but-disabled plugins too (Marketplace lists them). Registry `icon` is often an emoji, so only an installed copy's manifest path counts (`isPackageIconPath` / `resolvePluginIconUrl`). Render with `<image>`/`<img>` only, never inline SVG markup; on load error the rail clears `avatarUrl` and tabs/Marketplace use `markPluginIconBroken`, so the glyph (generic grid at worst) shows.
- **`/api/plugin-web` 不要加登录闸**：iframe 是 opaque origin，带不出凭据，加了只会让面板白屏；那里也没有用户数据。禁用/未安装/被封禁一律 404（不是 403，不泄露 id 存在性）。
- 改 AgentOrchestrator 构造器（如注入新服务）必须同步 EvalHarness（踩过两次）。
- **「先落中间态再 `executor.submit`」的服务（会议转写就是），测试里断中间态必须先卡住后台线程**：`save` mock 成原样返回入参时，方法返回的对象与测试持有的是同一个可变实例，后台那个瞬间返回的 mock 会抢先把它改成终态，断言成败取决于 runner 调度（#394 修的就是这个间歇红）。用 `CountDownLatch` 卡住后台调用的那个 mock，断完中间态再 `countDown` 放行。
- SubAgentTools 曾因循环依赖断启动，用 @Lazy 解决（PR#98），插件/工具类注入编排器时注意。

## 宿主 SPI（plugin-api，规范 v2.4，dev-board#109）

JAR 插件拿宿主能力的唯一契约：`com.checkba:plugin-api:1.1.0`（1.0.0 编译的插件照常加载，接口只增不改），源码 `backend/plugin-api/`
（**独立 Maven 工程**，不是 backend 的子模块；backend 以普通依赖引用）。方法表与鉴权/配额规则在
`docs/PLUGIN_SPEC.md` §11，这里只记落点与地雷。

- **先 install 再构建 backend**：`mvn -q -f backend/plugin-api/pom.xml install`。它不在任何远端仓库，
  新机器 / 新 worktree 上 `mvn` backend 报 `Could not resolve com.checkba:plugin-api` 就是漏了这步。
  CI（`ci.yml`）与桌面打包（`desktop-build.yml` 两个平台）都已加这一步。
- 宿主实现：`service/plugin/PluginHostFactory`（按插件 id 缓存 `PluginHost`、持有调用上下文 ThreadLocal、
  集中注入全部宿主服务）、`PluginHostImpl`（八个子接口的内部类）、`PluginHostQuota`（工具线程 60 次/分钟/插件，后台任务线程 1200 次——`PluginHostFactory.bindJob` 标记的 JobContext 期间）、
  `PluginJobService`（后台任务，每插件 2 线程池）+ `PluginJobController`（`/api/plugin-jobs`）+ 实体 `PluginJob`。
- 注入链：`PluginService.loadJar` 实例化后 `injectHostIfAware` → `HostAware.setHost(factory.forPlugin(id))`。
  `PluginService` 经 `ObjectProvider<PluginHostFactory>` 懒取（构造器注入会成启动死环）。
- 调用上下文：`ToolRegistry.execute` 在 `tool.fromPlugin()` 分支 `pluginHostFactory.bindCall(ctx)`，
  结束时还原进入前的绑定（嵌套调用）或 `clear()`（最外层），与 `ToolContextHolder` 同一处。字段注入 `required=false`——
  `new ToolRegistry(...)` 的测试与 EvalHarness 不受影响；后台任务体由 `Jobs.start` 的包装重新绑定快照。
- `ProjectFileService.ensureFolderPath(projectId, userId, segments)` 是「逐级确保文件夹」的单一出处：
  插件 `Files.createFolderPath`、`FileTools.move_file` 目标目录补建、会议录音目录三处都走它。
- 插件 `Files.write` 新建文件走 `ProjectFileService.createFileWithContent`：登记与正文一次写成，写失败整笔撤回，
  不留空登记与 0 字节文件（dev-board#2858）；别改回「先 createFile 再 save」。
- `Settings.projectStyleProfileJson` 当前是 H 的过渡实现（项目 `_模板/画像.json` > SystemSetting
  `dd.styleProfile.default` > classpath `house-default.json`）；单元 I 合并后改调 `StyleProfiles.resolveForProject`。
- **地雷**：`Docs.*` 依赖 `EditorBridgeService` 自己的 ThreadLocal 会话——后台任务线程上是空的，
  `PluginHostImpl` 按 `call().conversationId()` 临时绑定再还原，别绕开它直接调 bridge。
  `Llm.complete` 的温度 / maxTokens 由通道侧模型配置决定（`ChatModelFactory` 给的是预建实例），
  `LlmOptions` 里这两个字段目前是声明性的。
- `PluginJobService.finish` 先更新内存终态再持久化；测试断言终态落库必须等待 repository 保存回执，不能仅等 `status=done`（dev-board#1100）。
- 测试：`PluginJobServiceTest`、`PluginHostImplTest`、`ProjectFileServiceEnsureFolderPathTest`。
  示例：`examples/hello-plugin` 的 `helloListFiles`。

## 验证

- 后端：`cd backend && mvn test`（JDK 21）。
- skill 触发链路：起后端后对话输入触发词验证注入；skill 管理 API `/api/skills/list|{id}/enable|{id}/disable|rescan`（admin）。
- 前端面板：`cd frontend && npm run test:app-e2e` 覆盖主要旅程。

- **`Evidence.linkAtQuote(projectId, docFileId, anchorQuote, targets)`（SPI 1.1.0 新增）**：插件按引文建链的唯一正路。宿主内部走 `EvidenceAnchorService`（查引文必须恰好命中一次 → set_selection → bookmark_selection（书签名 = linkKey）→ 内部超链接 → get_bookmark_context → 落库），与 AI 工具 `doc_link_evidence` **同一份实现**。插件**不要**自己用 `Docs.exec` 拼这套原语——书签名规则、超链接 scheme、章节路径口径都是契约，两份实现必然漂移。

**脱敏/复敏更新（2026-09-10，dev-board#552/#553/#554）**：`SensitiveType` + `service/sensitive/SensitiveTextEngine` 使用本地字段/后缀/号码规则与用户词表；`SensitiveDocx` 以 XML 段落遍历 Word 全部文字节点并保留未命中 run 的格式；PDF 继续不可逆黑框。`SensitiveController` 新增 `POST /preview`、`POST /restore`，`/desensitize` 带 mode 时回 `{file,recoveryKit,counts,warnings}`，未带 mode 的旧调用保留返回 ProjectFile。TOKEN 模式推荐，MASK 为旧星号模式。`SensitiveRecoveryKit` 仅在请求内存中生成/解密映射，密码派生 AES-GCM；加密 `.awd-recovery` 由面板另行下载，不注册进项目。三条端点都鉴权，写操作还需写权限。所有操作不调用 AI/OCR/embedding，skill prompt 明确禁止先把原文读给模型。限制与回归见 `docs/DESENSITIZATION_REVIEW_2026-09-10.md`；`mvn test -Dtest=Sensitive*Test` + `node --test frontend/tests/desensitize/pane.test.mjs`。原介绍中“Word 走 XWPF 段落遮蔽 + OcrService 辅助”已由上述离线 XML 路径替代。


**历史发布整合（2026-09-10，dev-board#585；姓名口径已由 #599 更新）**：脱敏引擎 2.0.0 最终随完整桌面端 0.39.0 交付。当时沿用 #531 的姓名手填整词（每行一个，支持英文公司名里的空格/逗号），旧 customWords JSON 字段由 JsonAlias 兼容。SkillController 对内置 desensitize 返回实际 SensitiveService.VERSION/DESCRIPTION，防止只读 Resources/skills/1.0.0 将补丁引擎误报为旧版；用户自装插件不覆盖。详情页检查更新走工作台 updates 设置标签，不能用重装 skill 文本冒充引擎升级。

## 腾讯会议 CI 契约（dev-board#1129）

- `backend/skills/tencent-meeting/skill.yml` 保留 `restrict`；会议素材读取、纪要产出和任务工具之外，文档基本编辑面同时列 LOWA 与 Office/WPS 对等工具，由 `ClientCapabilityService` 按客户端过滤。`BuiltinSkillsTest.tencentMeetingKeepsEditingToolsForTheCurrentHost` 验证两端可见性，`scripts/check-tool-parity.mjs` 守工具对等。
- `TmeetCliServiceTest` 在 `ProcessBuilder` 边界模拟进程，验证可用/缺失/非零退出/超时及登录状态解析，不依赖机器安装 tmeet 或用户登录；不要把真实账号状态当作单测前提。
- `TencentMeetingRecord` / `TencentMeetingSyncConfig` 的 `@Table` 索引必须用 `user_id` / `start_time` / `project_id` / `record_file_id` 物理列名；`EntityIndexColumnNamingTest` 会实际检查 H2 列与索引，不能只验证 Repository CRUD。
- 验证：JDK 21 下 `cd backend && mvn test -Dtest='TmeetCliServiceTest,TencentMeeting*Test,BuiltinSkillsTest,EntityIndexColumnNamingTest'`；仓库根目录 `node scripts/check-tool-parity.mjs`。

## HR 用工模板包下架（2026-09-15，dev-board#649）

`hr-template-pack` 已从三站注册表下架；`PluginService.isRetired` 在离线扫描与启用判定中拒绝该 ID，`PluginMarketService` 隐藏旧列表并拒绝直接安装。保留插件磁盘文件及用户已创建文书。其他通用插件机制不受影响。上线验证与回退备份位置见 `docs/dev-notes/hr-template-retirement.md`。

## 脱敏面板 v0.44.1 真机三修（引擎 2.2.0）

**C1 两类新内置规则**：`SensitiveType.UNIFIED_SOCIAL_CREDIT`（统一社会信用代码，18 位，
GB 32100-2015 校验码 + 行政区划码；字符集去掉 I/O/S/V/Z）与 `SensitiveType.LAWYER_LICENSE`
（律师执业证号，1 位类别 + 5 或 6 位行政区划 + 4 位年份 + 1 位性质 + 6 位序号 = 17 或 18 位，
用「区划 + 年份 + 性质」三重结构代替校验位）。两者默认勾选——默认清单写在**前端**
`DesensitizePane.fetchOptions`，后端只管把类型放进 `/api/sensitive/options`，加了类型不改前端等于没加。

**C2 `suspects`（形似但校验失败的候选）**：新契约。`SensitiveType.reportsFailedVerification()`
标出四类带确定校验规则的号码（ID_CARD / BANK_CARD / UNIFIED_SOCIAL_CREDIT / LAWYER_LICENSE）；
`SensitiveTextEngine.detect` 把它们的落选候选收进 `failedVerification`，`edits()` 里按 span 去重、
剔掉已被别的规则遮蔽或落在既有编号里的，累加成 `suspects()`。一路经
`SensitiveService.Preview/Result` 与 `/api/sensitive/*` 的 `suspects` 字段到面板，
显示为「另有 N 处疑似证件/卡号未通过校验，未处理」。
**地雷**：姓名/地址的 `isPlausible` 判的是「像不像」而不是「校验对不对」，落选是常态，
绝不能进这个计数——否则每份合同都会报几十处「疑似」，提示立刻变成噪音。
**另一条**：校验不过的号本来就不是有效号码，不许为了「看起来识别到了」去掉校验位闸门
（真机样例 `91370100MA3XK7L92Q` 的 GB 32100 校验位应为 `1`，它是个编造值，
因此落在 suspects 里而不是被遮蔽——这是设计行为，不是漏识别）。

**C3 复敏映射另存为**：文件名由面板给（`kitFileName()`：`<原文件名去扩展名>-复敏-<时间戳>.awd-recovery`，
取的是**原件名**不是生成出来的中性副本名）；默认目录由桌面主进程给
（`desktop/main/recovery-download.js` → `~/Documents/AI WorkDeck 复敏文件/`，
英文界面 `AI WorkDeck Recovery`，不存在就建）。`will-download` 只对 `.awd-recovery` 换
`defaultPath`，其它下载沿用系统默认目录；建目录失败退回裸文件名，不中断下载。
**地雷**：`.awd-recovery` 扩展名是主进程分目录的唯一判据，改文件名模板时别动扩展名。

**B6「浏览」不许静默**：面板没有文件树，`request-file-select` 事件把选择器交给工作台打开。
现在多了**第二个参数 = 同步回执**：`handleDesensitizeSelectFile(callback, ack)` 打开选择器后必须
`ack()`，面板收不到回执就显示 `panels.deBrowseUnavailable`。同时工作台根节点多了
`modal-overlay-open` 类（`modalOverlayOpen` 计算属性：文件选择器/邀请/导出/比对/截图保存/图片预览），
CSS 在弹窗期间把 `.pane-content` 里的 `iframe`/`webview` 置 `visibility: hidden`——
`<webview>` 是独立合成层，HTML 浮层压在它上面的行为不可靠（LibreOfficeEditor.vue 里有同一条说明），
弹窗整个落在文档画布后面就表现为「点了没反应」。**必须用 visibility，不能用 display:none**
（会冻住 LOWA 的 Emscripten/Qt 事件循环，dev-board#539，与 `.libre-standby` 同一套写法）。
`modalOverlayOpen` 刻意不含 `resizing` 与 `showOcrOverlay`（拖拽和 OCR 取词都要看得见画布）。
注意：B6 的真机根因未能在无头环境复现——整条 emit→回执→对话框挂载链路经真渲染用例验证是通的，
所以本轮修的是「没有失败出口」与「浮层压不住原生合成层」这两处，真机复测仍需确认。

验证：`mvn test -Dtest='Sensitive*Test'`（204 项，含新增 `SensitiveCredentialRulesTest`）；
`npm run test:desensitize`（41 项，含新增 `tests/desensitize/credential-rules.test.mjs`）；
`cd desktop && node --test tests/recovery-download.test.js`（7 项，已进 desktop `npm test` 清单）。

## 动态腾讯会议插件授权（dev-board#1495/#1496，2026-10-26）

当前市场插件位于 `official-plugins/tencent-meeting`。opaque iframe 内复制链接先在点击事件中同步执行，并核对复制结果；不可因浏览器提供 Clipboard API 就假设写入成功，也不把短期授权 URL 存入剪贴板历史。授权进程存活时不启动 `--version`、`auth status` 或其他 CLI 命令，以免争用 CLI 凭据锁。宿主内跨插件重扫只共享进程 PID/启动时间；授权 URL 仅保存在原实例内存，新实例不能取消旧授权。前端遇到 pending 恢复轮询并允许继续授权；跨重扫取不回链接时提示回原浏览器完成。验证为插件 Java/前端套件与 `tests/auth-copy-browser.mjs`（真实 Chrome、合成服务和隔离剪贴板）。本契约不保证外部应用同时运行 CLI 的互斥；真实 OAuth 与 Windows 实机需另行验收。

### 腾讯会议插件自动同步（1.1.0，问题 28/30，dev-board#1713）

**1.1.5 起（dev-board#1888）面板关着也跑**：plugin-api 新增 `PluginHost.background()`（宿主 `PluginBackgroundService`，登记存 `system_setting` 的 `plugin-background.registrations`，每 5 分钟按登记的用户/项目经 `ToolRegistry.execute(..., "plugin-background")` 调插件声明的工具，与面板直调同链路；插件停用跳过、失权/工具不再声明则删登记）与 `PluginHost.tasks()`（走 `HostServiceRegistry` 的 `calendar.create`，需 manifest `tasks` 权限）。插件在 `config` 切开关时登记/撤销、`autosync` 每次对齐（内存记上次状态免得每轮写库），面板语言随参数带入；`archive()`（手动导出与自动同步共用）把智能纪要 todos 建为项目事项，键 = sha256(meetingId+内容+负责人) 存在 `archived.tasks`，跨重同步保留。旧宿主（default 方法抛 UnsupportedOperationException）退回下述面板驱动。测试：`PluginBackgroundServiceTest`、`PluginHostImplTest.backgroundUsesTrustedIdentity/tasksRequire…`、插件 `TencentMeetingToolsTest.backgroundSchedule…/archivedActionItems…/taskFailure…`。以下为 1.1.0 原机制：
开关 `config.autoSync`（state.json，按用户/项目，默认 false）。插件 SDK 与 `plugin-api` 没有定时调度、插件自建线程访问宿主会抛 `IllegalStateException`，所以由面板驱动：面板（sidebar/workspace 任一开着）读到开关为真时立即调用一次 `tencent_meeting_action("autosync")`，之后每 60s 再调；后端按 user/project 节流 5 分钟（`AUTO_INTERVAL`，可注入 `clock`）、同一时刻只跑一个 `tencent-meeting-autosync` 任务。任务与手动 sync/export 共用 `startJob` + `lock(scope)`，CLI 仍经 `NativeRunner` 的进程级 `COMMAND_MONITOR` 串行；先查 `loginPending` / `--version` / `auth status`，不满足即记 `state.auto.result=cliMissing|notLoggedIn` 后返回（面板只显示一行状态，不弹窗）。同步窗口 1 天、合并模式（不删旧列表）；对本轮出现、`recordFiles` 非空且无 `archived` 标记的会议走与「导出到项目」同一个 `archive()`（写「<标题>-逐字稿.md」并标 `archived`，手动导出也标；手动 sync 重建条目时保留该标记 = 去重依据），再用 `host.llm()`（辅助模型，与面板手动纪要/待办同一套指令）写「-会议纪要.md」「-待办.md」，LLM 失败只计 `aiFailed`。材料未就绪的会议不标记、下轮重试。只在面板开着时运行；关面板/退应用期间结束的会议在下次打开面板时补（仍限 24 小时）。测试：`TencentMeetingToolsTest.autoSync*`、`manualExportAndResyncCountAsAlreadySynced`、`aiFailureStillArchivesAndIsReported`，`tests/web-panel.mjs` 末尾 auto sync 五条。

## 内置腾讯会议面板契约（dev-board#1197，2026-10-11）

用户截图对应旧内置TencentMeetingPanel，并非动态market插件。认证POST `/api/tmeet/auth/login-start`，状态字段为loggedIn/userName/cliAvailable；不存在`/auth/login`，错误请求会落到NoResourceFoundException。退出data=false不表示断开。同步POST `/sync` 的projectId/force在query（Controller @RequestParam）；两个AI材料端点minutes-prompt/todos-prompt为POST，取data.prompt字符串。失败不能伪造提示词或成功状态。

面板统一消费awd语义token，搜索宽度100%/控件高度32px、触控至少48px，未知连接组件状态不启用连接。连接组件缺失、配置/列表读取失败有本地可操作说明；公共开关/选择器具可访问名称。验证见frontend/tests/tmeet/tmeet-panel-contract.test.mjs。QA隔离后端实读status/config/list通过；QA未装CLI，未声称完成供应商OAuth与真实同步。

### 项目沟通（dev-board#1250，源码 SDK 1.5.0 / 宿主 0.61.0+）

独立纯 Web 插件在 `official-plugins/project-im/`，构建脚本仅从规范 SDK 复制进 zip，不内置到宿主、不自动上架。固定 `im` 权限和桥入口由 `PluginImController` 验证，`service/im/ImService` 持久化会话/成员/消息/附件；本地通过 `ImGatewayService` 官方账户连接转云端，无密钥下发。`ImProjectFiles` 负责主动归档、附件导入和项目文件快照引用，Git只接收显式写入的普通项目文件及标识 JSON，聊天不自动进Git。

文件权限由 `ProjectFileAccessService` 统一：内部成员默认可读，客户（项目或全局CLIENT）仅自己上传/明确开放文件可读。FileTree单文件“客户访问权限”调用 `/files/{id}/access`。IM快照独立 `fileAccess`；客户无权时返回固定待准备提示并剔除附件元数据。详细契约在 `docs/PLUGIN_SPEC.md §16`。客户不可调用拥有整个项目读能力的律师AI/跨文档分析工具。客户也读不到项目成员名单（`GET /api/projects/{id}/members` 对 `isClient` 拒绝，护栏 `ProjectMemberClientRosterTest`）；尽调写路由的客户分类见 `DdClientRouteClassificationTest`（反射穷举 `DdController`/`DdAiController`，白名单 `CLIENT_WRITE_ROUTES`）。

**客户历史可见范围（负责人 2026-11-12 决定，插件 0.2.6）**：客户入群默认只看入群之后的消息，开放此前消息须在邀请时明确选择。`ImMember.historyAfterId`（列 `history_after_id`，可空）是每个成员的下限：null = 全部历史（内部成员，以及本规则上线前已存在的全部成员行——**不回填**，既有客户协作不被截断）；非 null 时只可读 id 更大的消息。`invite` 接受可选布尔 `shareHistory`（存 `ImInvitation.shareHistory`，回包回显，面板靠回显判断服务端是否已执行该选择）；`join` 与 `projectGroup` 新建成员时走 `limitClientHistory`：`client(member)` 为真且邀请未开放历史 → 下限 = 当时会话最大消息 id（持会话行锁，与发送串行）。所以持 MEMBER 码的全局 CLIENT 账号、项目群里的项目客户都按默认受限；项目群没有群邀请码，暂无开放入口。两列都是可空新增列，`ddl-auto: update` 只做 `add column`。**`shareHistory` 只随 CLIENT 邀请生效（QA D1，插件 0.2.8）**：`invite` 对 MEMBER 角色一律记 false 并回显 false，`join` 也只在邀请角色为 CLIENT 时采纳已存的 true（兜住此前直调接口写进库的 MEMBER+true 行）——成员码永远不替客户打开历史。服务端分不出「用普通账号的客户」，所以入口必须让律师每次显式选身份：插件成员弹窗与消息中心「邀请码」（`MessageCenterPane.vue` 的 `invite` 草稿：身份无默认值、客户再选消息范围且默认只看入群之后、显示 24 小时一次性有效、点「确认生成」才请求，生成后按回显给提示与「对方在哪儿输入」）。护栏 `ImServiceTest.memberCodeNeverOpensEarlierMessagesToAClientEvenWhenAskedTo`、`frontend/tests/messages/message-center.test.mjs` 的 QA D1 用例。重新生成邀请码时旧码只置过期、行保留 30 天（`ImInvitationRepository.expireOutstanding` + 过期 30 天清理，QA D4 第二轮：以前直接删行，被替换的旧码在门户只能答「访问码无效」）。客户门户（`ClientInvitationService.validateCode`）收到群聊码时按 `ImInvitation` 哈希识别，回「这是项目沟通的群聊邀请码……在消息中心输入」，不再说「访问码无效」。

**客户门户项目沟通（B4，插件 0.2.13，设计 `readiness/b4/B4-design.md`）**：持访问码的客户（全局 role=CLIENT，只由 `ClientInvitationService` 建）在 `ImService.execute` 入口就被收口，门户、桌面客户代理（`DdClientConnectionService.im`）和直接调 `/api/im/action` 走同一条规则：① 只许 `CLIENT_PORTAL_ACTIONS`（self/projectGroup/members/messages/send/read/upload/download），其余（list/create/join/invite/removeMember/leave/fileAccess/agent*）一律拒——所以持访问码的客户**再也不能用群聊邀请码进别的群**；② 每次请求都经 `ClientInvitationService.activeInvitationFor` 重验访问码（未作废、未过期、仍是项目成员；具名码按 relatedUserId，通用码带称呼登录的用户按用户名 `client_inv{id}_` 反查），过期/撤销在下一次轮询就断；③ 会话必须是该码项目的项目群（`conversation.projectId`），私聊、别的群、私有助手会话拿到 id 也进不去；④ `members` 对他们只回 `{members:[]}`，不带 `humanCount`（参与人数只给律师，用户 2026-12-23 决定；取代此前回 `humanCount` 的约定，dev-board#2675；在项目里是客户角色的自有账号在项目群里同样如此）；⑤ 只有**具名码**（`CLIENT_NAMED`）能用项目沟通——通用码是持码人共用的一个身份（带称呼登录还能顶替别人），一律回 `GENERIC_CODE`；⑥ 移出持码客户 = 撤销访问码：`members` 对律师给持码客户标 `accessCode: true`，面板显示「撤销访问码」并确认后调 `removeMember` 带 `revokeCode: true`，服务端走 `ProjectMemberService.removeMember`（权限检查、删项目成员、作废码）；不带 `revokeCode` 的普通移除拒绝（否则下次轮询就被 `projectGroup` 重建）；⑦ 客户上传有自己的上限，运维可调：`im.client-upload.max-file-mb`（默认 50）、`im.client-upload.max-total-mb`（每客户每项目，默认 512），超限抛 `ImLimitException`（回包带 `reason` FILE_TOO_LARGE / UPLOAD_QUOTA_FULL 与 `limitBytes`，门户按语言区分单个文件与总量）；客户文件不占群的 100MiB（那是律师文件的）；`projectGroup` 给客户回 `uploadLimits`；`/api/im/action` 的请求体上限随客户单文件上限放大（`ImService.maxRequestBytes`），桌面网关回包上限 96MiB（`MAX_REPLY_BYTES`，律师下载客户扫描件），客户单文件上限调到约 70MiB 以上时旧桌面端下载会失败；客户上传的 `source` 一律忽略。拒绝抛 `ImAccessDeniedException`，回包 `{code:1, reason, message}`（reason ∈ CODE_INACTIVE / GENERIC_CODE / OUT_OF_SCOPE / ACTION_NOT_ALLOWED），门户据 reason 停轮询，其余业务错误照常提示；持码客户 `join` 群聊邀请码回「此邀请码用于 AI WorkDeck 账户……」，门户访问码框里输入群聊码 `client-login` 回 `reason: CHAT_INVITE_CODE`。用自己 AI WorkDeck 账号的客户（全局角色不是 CLIENT）不受这些限制，照旧可用群聊邀请码加入临时群。通用码重新签发时 `im_share_history` 只能收窄不能放宽（同一张码已发给别人）。历史：律师签码时选（`project_invitation.im_share_history`，接口 `POST /api/projects/{id}/invite/client` 与桌面代理 `/api/cloud/projects/{id}/invite/client` 的 `shareHistory`，回显 `shareHistory`，老案件库不回显时桌面提示按默认处理），客户第一次进项目群建成员行时读一次，之后重签不改已设下限。消息视图对客户发的消息带 `fromClient: true`（成员角色 CLIENT 或全局 CLIENT），插件与消息中心显示「客户」标。签码对话框默认签具名码（不填称呼不能生成），要通用码须勾选「不填称呼，签发通用码」。门户发送按钮必须是 `type="button" @click`：uni-app 把 `<button>` 编成 uni-button，表单 submit 永远不触发（与消息中心 QA D1 同一坑）。限频（`UserRateLimiter`，只在网络入口 `ImService.executeRequest` 计：`ImController` 与服务端模式网关）：`IM_SEND`（只计 send——带文件的一条消息也只算一次，按发送人；持码客户的 upload 另计 `UPLOAD`，`security.rate-limit.im-send-per-minute`，默认 30）、`IM_READ`（持访问码客户的其余动作，`im-client-read-per-minute`，默认 120）；服务端内部发帖（律所管理通知 `postMessageToConversation`、助手回复）直接调 `execute` 不计。令牌桶语义：先给满 30 个，之后每秒回填 0.5 个，所以第一分钟最多约 60 条、之后稳定 30 条/分；逐条串行、每条往返 1.5 秒左右的脚本永远打不满（2026-11-13 预发复测踩过，要并发连发才验得到 429，护栏 `ImRateLimitCaseProfileIntegrationTest` 在 case profile 下走真实请求路径）。超限是标准 429（code 4290、reason RATE_LIMITED、Retry-After），send 的 message 为「发送太快，请 N 秒后再发」；桌面网关把案件库的 429 原样转成 `RateLimitedException`（以前一律报「云端沟通服务暂不可用」）。审计经 `ClientPortalChatAudit`，实现是 `FirmClientPortalChatAudit`（S20 律所审计日志）：类别 CLIENT、动作 `CLIENT_PORTAL_CHAT_JOINED`，拒绝记同一动作 `.failed()`；明细只有 `shareHistory` 或 `reason`（CODE_INACTIVE / GENERIC_CODE / OUT_OF_SCOPE / ACTION_NOT_ALLOWED），不含正文、访问码、令牌；拒绝按客户+原因 10 分钟内只记一次；码已失效的拒绝也按该码原来的项目归档（`ClientInvitationService.invitedProjectOf`）。拒绝的请求事务会回滚，所以拒绝走 `FirmAuditLog.recordNow`（立即入队），进群走 `record`（提交后入队）。签码事件 `CLIENT_INVITE_ISSUED` 的明细多了 `shareHistory`。护栏 `ImClientPortalTest`。

所有会话内容都从 `ImService.execute` 出去，下限在这几处执行，新增读取路径必须同样处理：① `listMessages`（3 秒增量 `afterId`、默认页、`beforeId` 翻页，`hasMore` 也按下限算；`ImProjectFiles.export` 归档、`HostServiceRegistry` 的 `im.readMessages`、消息中心 `im`/`ddClientIm` 都经它）；② `download`（非本人上传的附件必须出现在下限之后的某条消息里，再叠加 `canRead` 的逐文件客户可见开关；`ImProjectFiles.importAttachment` 经它）；③ `view` 的 `unreadCount`（消息中心未读数同源）；④ `listMessages` 回的 `agentStatus`（下限之前的轮次不回）；⑤ `ImAgentService.snapshot`：共享助手的回答发给全员，历史只取**全体成员下限的最大值**之后的消息，来源消息落在下限之前直接按 audience changed 失败。没有服务端消息搜索（面板搜索只筛会话标题与联系人）；`view` 的 `lastMessageAt`/`createdAt` 仍会让受限客户知道此前有过消息（只有时间，没有内容）。面板新增文案走 `l10n/<locale>.json` 的 `panel.*`，改完跑 `node official-plugins/project-im/scripts/sync-panel-l10n.mjs` 重新生成 `web/panel-l10n.js`（`web-panel.mjs` 有一致性断言）；面板其余文案仍是中文字面量 + 英文覆盖表，属存量。

**会话行锁只给写操作（首次容量压测，2026-11）**：`ImService.execute` 不再是 `@Transactional` 方法，而是按动作选事务。`READ_ONLY_ACTIONS`（`self/list/members/agentInfo/messages/download`）走只读事务、**不锁会话行**——面板每 3 秒轮询一轮，原先每个只读请求都 `SELECT … FOR UPDATE`，同群成员互相排队，100 人就把 30 个连接占满。`read` 也不锁会话行，游标用 `ImMemberRepository.advanceLastRead` 一条只增不减的 UPDATE 推进。其余动作（`send/upload/fileAccess/invite/join/removeMember/leave/agentReply/projectGroup`）照旧先 `lock()`。三条不能破：① **发送必须串行**——消息 id 是全表自增，靠行锁保证同一会话里 id 小的先提交可见，否则 `afterId` 增量轮询会永久漏掉提交慢的那条；② 不加锁的读在读完之后**再查一次成员资格**（`execute` 末尾的 `requireMember`），否则「移除成员 → 之后发的消息」可能落在成员检查与取消息之间被读走；新增只读动作放进 `READ_ONLY_ACTIONS` 即自动带这次复查；③ 调用方自己已开事务时（`ImProjectFiles` 的导入/归档，读完要据此写项目文件）只读动作**仍然加锁**，与 #1529 的口径一致：决定后续写入的读走加锁查询。护栏 `ImReadConcurrencyTest`（真行锁、独立连接：持锁时全部只读动作照常返回而 send/invite 排队；嵌套事务里的读仍排队；轮询中途被移除不回后发消息）。只读事务在 PostgreSQL 上是真的 `READ ONLY`，只读路径里写库会直接报错，而 H2 测不出来。

**轮询成本（容量复测 §12，插件 0.2.7）**：一页消息的视图由 `ImService.messageViews` 批量组装——发送者 `users.findAllById`、头像 `ProjectMemberService.avatarUrlsFor`（`account_binding` 一次 `user_id in`）、附件 `ImAttachmentRepository.metadataIn` 各一条，`client(me)` 每次请求只算一次；消息分页是 `Slice`（多取一行判 `hasMore`，不跑 count）。`account_binding(user_id)`、`im_member(user_id)` 有索引（约 200 行时 PostgreSQL 仍选顺序扫描，属正常）。`ImPollQueryCountTest` 钉住：最近 50 条的语句数不随消息数增长（50 条时 82→11）、无变化的增量轮询不读任何消息行。`messages` 回包带 `revision`（`im_conversation.access_revision` + 本人角色 + 是否客户）：**凡是会让已显示消息渲染不同的变化都必须改变它**——目前是 `fileAccess`（持会话锁时 +1）与本人角色/客户身份；以后新增改动既有消息或附件的动作，要同步 bump `access_revision`，否则 0.2.7 面板最多 30 秒后才刷新。面板只在 `revision` 变了或每 10 轮时重读最近一页（姓名、头像不在 revision 里），旧服务端不回 `revision` 时照旧每轮重读；已被服务端确认的已读位置不重复提交。

回归：`mvn test -Dtest='Im*Test,ProjectFileAccess*Test'`；`node --test official-plugins/project-im/tests/*.mjs frontend/tests/plugin-sdk/im-*.test.mjs frontend/tests/project-home/file-tree-client-access.test.mjs`；`official-plugins/project-im/build.sh`。sandbox 无 allow-modals，应使用插件内 HTML dialog；close() 必须在移除 open 属性前执行。进入 iframe 的父窗口 blur 不代表整个文档失焦，不应清除准备的拖拽票据。

### 律所管理插件与桌面宿主联动（dev-board#1282）

- **官方纯 Web 插件（`official-plugins/lawfirm-management/`）**：包含四主栏（`收案与立项`、`利冲审查中心`、`发票与财务收费`、`决策与业务看板`），走 SDK 桥 `lawfirm.request`（`sdk/plugin-sdk/awd-plugin-sdk.js` 的 `awd.lawfirm.request(action, params)` + `PluginPane.vue` 转发 `POST /api/plugins/{id}/lawfirm`）与事件通道 `lawfirm.navigate`；`manifest.permissions` 声明 `lawfirm`（`PluginService.KNOWN_PERMISSIONS` 校验）。
- **后端领域与法规级利冲引擎**：`LawFirmConflictEngine`（扫描全所在办/历史收案 `LawFirmMatterIntake` 与工作台 `Project`，依据《律师法》第 39/50 条、全国律协《律师执业行为规范》第 50–56 条及《律师服务收费管理办法》第 11–13 条判定 `GREEN`/`YELLOW`/`RED` 风险与风险代理合规预警；命中的「法规依据」由 `ConflictCitations` 按收案参数 `jurisdiction` 给口径：CN/PRC=律师法+全国律协，US/US-XX=ABA Model Rules 1.7/1.9/1.10/1.18（带州码提示核对州规则；DRAFT，`US_CITATIONS_APPROVED=false` 期间只显示中性表述+州规则提示），其他=中性表述；未传时简体中文界面用中国口径、其他界面中性，dev-board#2016。宿主服务 `lawfirm.conflictCheck` 透传 `jurisdiction`；**给人看的文字不带内部规则码**（dev-board#2260）：摘要/依据不再以 `【G0_CLEAR】`、`【YELLOW · Y1_…】`、`Y1_… - ` 开头，旧库里带码的行在读出时由 `ConflictCitations.withoutRuleCode` 去掉（总览收案视图、客户利冲记录、放行记录），规则码只在 `primaryRuleCode` / 放行记录 `conflictRuleCode` / 命中 `ruleCode` 字段里；每条命中带按请求语言生成的 `reason`（`ConflictHit.getReason()`：规则 — 命中对象（命中主体）；旧命中缺 `reason` 时读出补 `description`/`ruleTitle`，云端预检同格式）；已发出的站内信保留原文，不回改）、`LawFirmManagementService`（联动 `ImService` 自动创建 `【利冲征询】` 站内信会话与承办律师放行记录 `LawFirmConflictClearance`，全员放行 + 利冲委员终审 `APPROVE_AND_FILE` 后自动建工作台 `Project`；支持数电票/专票普票申请、手动回款核销、用友/金蝶 CSV 台账导出与 ERP 同步确认；按律师个人、主办律师、业务分类等统计维度汇总全所的 Workload 饱和度指数、签约/开票/实收、账单回收率与合同回款率、AR 账龄）、`LawFirmBundledPluginInstaller`（编译期经 `pom.xml` `generate-resources` 打入 `classpath:/bundled-plugins/lawfirm-management/`，支持一键确保安装启用）。
- **「全所」只给真正的全所数据（QA D11 第二轮，插件 0.1.8）**：`LawFirmAccessPolicy.canViewFirmWide` 在桌面 local-mode 恒为真（单机台账整本可看），但那是本机数据。`overview` 回包另带 `localLedger`（= local-mode），面板 `scoped()` 三档：`restricted` → 「我的…」，`localLedger` → 「本机…」（`access.kpi.*Device` 键），否则才是「全所…」；左栏 `PluginWorkspaceSummary` 的看板按钮同口径（`pwsLfJumpDashboardLocal/Mine`）。护栏 `official-plugins/lawfirm-management/tests/web-panel.mjs` 第 8 例。
- **宿主联动入口**：个人中心 `AdminPane.vue` 新增 `case_intake`（`components/userprofile/PersonalCaseIntakePanel.vue`，展示五步利冲进展条、待我放行征询与利冲终审、发票与回款台账）；设置页 `TeamPanel.vue` 集成律所业务负荷、创收与回收率决策看板；左栏 `PluginWorkspaceSummary.vue` 与 `config/pluginIcons.js` 提供专属天平图标、实时态势摘要卡与四模块快捷深链。
- **地雷（云端利冲 `LawFirmWorkflowService` 的锁后重读）**：等锁之后要重读的行必须用加锁查询（`workflows.lockById`、`clearances.lockByWorkflowId`、`appointments.findByFirmIdAndUserId`），不能再跑一遍等锁之前跑过的普通查询。H2（测试库与桌面本地库）默认开 `OPTIMIZE_REUSE_RESULTS`：同一连接上同 SQL 同参数的普通查询会复用上次结果，而表的修改序号要到对方事务提交可见**之后**才推进（`SessionLocal.commit` 先 `transaction.commit()` 后 `markUsedTablesAsUpdated()`），这个空隙里重读会拿到等锁前的旧行。`FOR UPDATE` 查询不参与复用。PostgreSQL 无此行为。曾致 `LawFirmWorkflowTest.duplicateConcurrentSubmitClearanceAndReviewDeliverOnlyOnce` 偶发「申请已结束或进入终审，不能继续放行」。**桌面库已关**（S22，`application-desktop.yml` 的 `OPTIMIZE_REUSE_RESULTS=FALSE`；`LocalCoreBootstrap.URL_OPTIONS` 必须同步放行该选项，否则本地核心启动被跳过）；测试库仍默认开，写这类代码照旧用加锁重读。
- **客户管理（插件 0.1.12，「客户管理」栏 `web/clients.js`）**：一份主体数据 `LawFirmParty`（表 `lawfirm_party`，`is_client` 为真即客户档案，`clientNo` KH-年-序号；非客户主体=股东/实控人/供应商/配偶等）+ 有向关系 `LawFirmPartyRelation`（`lawfirm_party_relation`：SHAREHOLDER 带 `shareBps`、ACTUAL_CONTROLLER、SUPPLIER、GUARANTOR，及无方向 SPOUSE/FAMILY/CONCERTED_ACTOR/AFFILIATE/OTHER）。**收案 `LawFirmMatterIntake.clientId` 指向客户行——这是「事项→客户」的唯一口子**：收案视图（overview 的 `intakes[]`、`listProjectMatters`）带 `clientId`，`lawfirm.request('getClient', {intakeId})` 或 `{clientId}` 回客户档案；发票/回款经 `intakeId`（回款无 intakeId 时经 `invoiceId→invoice.intakeId`）归到客户。`LawFirmClientService` 处理 listClients/getClient/saveClient/logClientContact/searchParties/saveRelation/deleteRelation（由 `LawFirmManagementService.execute` 分派，同属本机台账）。旧收案在 overview/客户动作时按信用代码或规范化全称归集（`linkUnassignedIntakes`，幂等），收案 `relatedPartiesJson` 转成关系；新收案带 `clientId` 时名称/信用代码以档案为准，只带名称的归到同一主体（非客户主体升为客户）。`LawFirmPartyGraph`（纯内存、无 Spring）：`equityChain` 沿股权/控制边单向推导间接股东/子公司（深度 6，BFS+已访问集合防环，节点封顶 500），`reach` 给利冲用（深度 4，集团/家庭类边可连续穿过，供应商/担保/其他只认起点一跳）。`LawFirmConflictEngine.evaluateConflict(..., graph)` 追加 Y5（对方即本所客户）、Y6（对方经关系链连到客户，交客户维护人）、Y7（新委托人的关联主体是在办案件对方当事人，交该案主办），命中带 `matchedClientId` 与 `relationPath`。「最近往来」= max(登记的联系, 客户项目的 `user_activity_log`, 项目群 `im_conversation.lastMessageAt`, 已过日期的 MEETING/HEARING 日程, 收案提交)；项目=收案的 projectId ∪ 工作台中 `listedCompanyName` 与客户全称规范化一致的项目。可见性：全所资格者看全部，其他人只看自己维护/主办/建档或经手收案的客户。**地雷**：在 `backend/` 下裸跑 jar 会把内置插件解到 `backend/plugins/`（未被 gitignore），别提交。回归 `LawFirmClientTest`、`LawFirmPartyGraphTest`、`official-plugins/lawfirm-management/tests/clients.mjs`。
- **客户管理·律所云端（feat/lawfirm-clients-cloud，堆在律所云端通道基础 PR 上）**：服务器端 `LawFirmCloudClientService`（动作 `clients.list/get/save/saveRelation/deleteRelation/searchParties/import/conflictSearch`，由律所云端通道分派，身份只认账户名录 `LawFirmAuthority`）；表 `lawfirm_cloud_party`、`lawfirm_cloud_relation`（按 firmId 隔离，`@Version` 乐观锁，修改须带 `expectedVersion`，不符抛「该记录已被同事修改，请刷新后再改」）。默认可见：律所管理员（名录 firmAdmin）、客户维护人、主办合伙人看完整档案并可编辑；其他律师只看名称、编号、维护人、主办合伙人（`restricted:true`）。本机 `uploadClientsToCloud` 只传本人可编辑的客户及其关系网（不传收案/收费/往来），云端按信用代码或全称对上已有主体（自然人只认证件号），映射写回本机 `LawFirmParty.cloudPartyId`，可重复上传；对上的云端客户不改档案与维护人。云端利冲：律所开启「客户管理」开关时 `LawFirmWorkflowService` 提交把 `graphForFirm` 交给利冲引擎，Y5/Y6/Y7 命中的征询发给客户维护人（无则主办合伙人），关系链只进被征询人的私密摘要。开关经 `LawFirmCloudClientsSwitch`（由通道开关表实现，缺席=未开启）；桌面端经 `LawFirmCloudCaller`（由通道网关实现）调云端。「管理角色」目前只认名录的 firmAdmin（名录没有单独的合伙人角色；主办合伙人只对自己名下客户有完整权限）。删除：`clients.purge`（仅管理员，须 `confirm:true`）删本所全部云端客户、主体与关系；`purgeFirm(firmId)` 供通道在管理员关闭开关并勾选「同时删除云端客户数据」时调用；`clients.withdraw` 由律师撤回本人维护的客户（连带与之相连的关系和因此孤立的非客户主体），本机 `withdrawClientsFromCloud` 同步清掉 `cloudPartyId`。上传按 `importKey`（上传者 userId:本机 id）保证重复上传幂等。回归 `LawFirmCloudClientTest`、插件 `tests/clients.mjs` 云端各例。
- **律所管理面板多语言（QA post-0.85）**：`web/panel.js` 不再有英文专用词典 `EN_EXACT` 与正则替换。界面上的中文原文（含后端回来的状态、步骤、规则标题）对照 `l10n/*.json` 的 `panel.s.*` 整句词条，由 `tx()` 与 MutationObserver 换成当前语言（20 语种，zh-CN 原样）；带数字的句子在代码里直接用 `L('panel.t.*', 中文模板, ...)`。新增界面文案：静态句子加 `panel.s.*`，带变量的加 `panel.t.*`，20 个语种都要有。**地雷**：不要再在译文里拼单位（曾 `' 万元'→'0k CNY'`、宿主 `'¥{amount}0k'`，把 ¥1,030 万显示成「1,030.000k」）；金额一律从真实数字格式化——插件 `formatWanFromCents`、宿主 `utils/cnyAmount.js#formatCnyCompact`（zh-CN 沿用「x 万」词条，其他语言 Intl compact）。插件每次读 overview 后宿主发 `awd:lawfirm-data-changed`，左栏摘要卡据此刷新。回归 `tests/locale.mjs`。
- **回归**：`JAVA_HOME=$(/usr/libexec/java_home -v 21) mvn test -Dtest=LawFirmWalkthroughTest,LawFirmClientTest,LawFirmPartyGraphTest,PluginServiceTest,PluginDevSdkParityTest,EntityIndexColumnNamingTest`；`bash official-plugins/lawfirm-management/build.sh`；`node --test frontend/tests/lawfirm-management-ui.test.mjs frontend/tests/plugin-sdk/plugin-icons.test.mjs`。
- **计时收费（插件 0.1.13 / 宿主 0.86.0）**：数据流 `user_activity_log`（活动记录器会话，毫秒，已扣空闲，带 projectId）→ `LawFirmBillingService.timeImport` 按「项目 × 日」汇总成 `lawfirm_time_entry` 草稿（`sourceKey=WR:<projectId>:<date>` 唯一，律师改过的 `edited` 不覆盖，删除工作记录来源的条目记 `DISMISSED` 防止复现）→ 律师在宿主 `components/userprofile/WorkLogTimeEntries.vue`（`PersonalWorkLogPanel` 的「计费工时」视图）提交 → 插件 `web/billing.js` 审核（`timeReview` 的 ADJUST/NO_CHARGE/CHARGE/APPROVE/RETURN，每步写 `lawfirm_time_entry_audit`）→ `lawfirm_bill`（明细 JSON 快照）→ `billConfirm` 调 `LawFirmManagementService.submitInvoice` 生成普通 `lawfirm_invoice`，回款仍走 `recordCollection`；实现率只读 `lawfirm_collection`。动作集合 `LawFirmBillingService.ACTIONS`，由 `PluginLawFirmController` 与 `/api/lawfirm/action` 分发；同样 `requireLocalLedger`。事项由 `intakeId` 或 `projectId → 最近一条未驳回收案` 推导，客户维度暂取 `clientName`。金额口径集中在 `LawFirmBillingMath`（6 分钟向上取整、HALF_UP 到分、先折扣后累计封顶、最大余数法分摊），改口径同步 README 与 `LawFirmBillingMathTest`。**地雷**：① 审核通过时才把费率快照到工时，账单金额只读快照，别在出账单时重新解析费率；② `ai_tool` 活动与律师打开文件时间重叠，汇总时必须排除；③ 插件 l10n 生成表 `expenses-l10n.js` 也装 `billing.*`，改 l10n 后跑 `build.sh`。**跨电脑汇总**：服务端 `LawFirmCloudBillingService` 是律所云端的 `time` 功能（`time.status/publishMatter/archiveMatter/submit/mine/pull/outcome`，表 `lawfirm_cloud_matter`、`lawfirm_cloud_time_entry`，`purge` 清本所全部）；只有发布事项的管理员能 pull/outcome，律师只见自己的。本机经 `LawFirmBillingCloudClient`（`LawFirmCloudCaller`）：律师端工时带 `cloudMatterId` 的提交时交云端（幂等键 `cloudClientKey`），打开计费工时时 `time.mine` 回写结论；合伙人端 `cloudBillingPull` 把云端工时落成 `source=CLOUD` 的本机工时（计时人为 `cloud-lawyer-*` 影子用户，费率在费率卡设），本机审核/出账单/撤销后 `time.outcome` 回写，失败记 `cloudSyncPending` 下次取回重试。**地雷**：律师端镜像（`cloudMatterId` 非空）永不进审核、出账单与统计（`inLedger`），否则合伙人自己交的工时会算两遍。封顶与实现率只计 `countsTowardFees` 的账单（作废/红冲发票的已确认账单不计）；出账单与撤销对事项约定行加行锁（`lockMatter`）。回归：`mvn test -Dtest=LawFirmBillingMathTest,LawFirmBillingFlowTest,LawFirmCloudBillingTest`；`node --test official-plugins/lawfirm-management/tests/billing.mjs frontend/tests/project-home/work-log-time-entries.test.mjs`。
- **律所云端统一入口（客户与主体 / 计时工时 / 投标材料共用）**：服务端 `POST /api/lawfirm/cloud`（`LawFirmCloudController` → `LawFirmWorkflowGateway.executeCloud`）；桌面端经同一网关转发到官方协作服务（同一账户凭据、指纹核验、超时，不回落本机），插件桥 `PluginLawFirmController` 遇到云端动作也走这里。`LawFirmCloudService` 先用 `LawFirmAuthority.current` 从名录解析律所与角色，再查本律所开关（`lawfirm_cloud_settings`，一行一律所，`enabledFeatures` 逗号分隔，一个乐观版本；界面版本 = 未建行 0 / 存过后 JPA 版本 + 1，避免两位管理员从「无记录」同时开关都通过），开关关闭时该功能所有动作拒绝，读写开关是 `cloud.settings.get/set`（仅律所管理员可写，可 `purge`）。功能 = 任何包里实现 `LawFirmCloudFeature` 的 Bean（`key()` 即动作前缀与开关名，2–24 位小写），网关白名单与大小上限也取自同一登记表。共用件：`LawFirmCloudVersions.check`（expectedVersion 不符抛「该记录已被同事修改，请刷新后再改」）、`LawFirmAuthority.scope(requester[, target])`（名录里的律所、**团队集合** `teamIds`（名录目前每账户一个团队，调用方一律按集合处理，`sharesTeam` 求交）、管理员事实，跨所拒绝）。**最小权限**：功能用 `pluginIds()` 声明哪些插件可经插件桥调用其动作，`PluginLawFirmController` 走 `executeCloudForPlugin`，其余组合一律拒绝且不出本机；`cloud.settings.*` 只给 `lawfirm-management`；宿主内部服务（如本机台账、客户上云）注入 `LawFirmCloudCaller`（网关实现，= `executeCloud`）；服务端功能复核开关注入 `LawFirmCloudSwitches.enabled(firmId, feature)`（`LawFirmCloudService` 实现）。关开关时勾选删除，统一入口调该功能的 `purge(firmId)`。功能用 `names()/descriptions()` 按语言自带开关文案，开关页优先用它，不必改律所管理插件词条。插件「律所云端」页 `web/cloud.js` 是唯一的开关界面。回归：`mvn test -Dtest=LawFirmCloudServiceTest,LawFirmWorkflowGatewayTest`；`node --test official-plugins/lawfirm-management/tests/cloud.mjs`。
- **律所管理员审计日志（readiness S20）**：`service/audit/FirmAuditLog`（表 `firm_audit_event`，只增；仓库继承最小 `Repository`，唯一删除是保留期清理 `awd.audit.retention-days` 默认 1095）。调用点只 `record(FirmAuditLog.event(category, action)...)`：事务内等 afterCommit 再入队，单写线程解析律所（带项目的归项目所有人的律所，否则归操作人；名录结果缓存 10 分钟，名录不可用重试 3 次后丢弃记 ERROR）、接每律所 SHA-256 哈希链。local-mode 与未配名录时 `enabled()=false` 一律不记。现有埋点：`UserSessionService.issue`（LOGIN）、`AuthController` 口令失败与客户门户登录、`DeviceTokenService.issue/revoke`、`CollabEventService.record` 转发 SHARED/CHECKOUT/MEMBER_*（PUSH/PULLED 不转）、`ClientInvitationService.issueClientCode`、`ImService` invite/join/remove（含 shareHistory）、`FileController` 下载（Range 只记首段）、`LawFirmCloudService.set`、`LawFirmWorkflowService.appoint`。读取走 `cloud.audit.list` / `cloud.audit.verify`（`featureOf` 归 "cloud"，不受开关约束，仅律所管理员，只读本所；网关对 `cloud.audit.*` 回包上限 4MB）。前端 `components/admin/FirmAuditLogPanel.vue`（设置「个人」组 `audit_log`，`cloud.settings.get` 回 firmAdmin 才显示）、CSV 见 `utils/firmAuditCsv.js`（公式注入防护）。**官网事件**走内部上报口 `controller/internal/InternalFirmAuditController`（`POST /api/internal/firm-audit`，case profile `audit.ingest.serve=true` + `AWD_AUDIT_INGEST_SECRET`，四道闸裸 404，动作与 detail 键白名单，`eventId` 幂等落 `event_id` 唯一索引，`source=website`；官网侧 `lib/firm-audit.ts`）。**权限拒绝**用 `recordDenied(userId, resource, reason)`（同人同资源 10 分钟一条、全局每分钟 120 条），已接 `LawFirmCloudService.execute` 与 `LawFirmWorkflowService.execute` 的 AccessDenied 及非管理员读审计日志。失败/拒绝事件经 `record()` 也会立即入队（不等提交）。**加新埋点**：只放标量 detail、绝不放正文/提示词/令牌/验证码。回归：`mvn test -Dtest=FirmAuditLogTest`；`node --test frontend/tests/firm-audit/*.test.mjs`。
- **回归**：`JAVA_HOME=$(/usr/libexec/java_home -v 21) mvn test -Dtest=LawFirmWalkthroughTest,PluginServiceTest,PluginDevSdkParityTest,EntityIndexColumnNamingTest`；`bash official-plugins/lawfirm-management/build.sh`；`node --test frontend/tests/lawfirm-management-ui.test.mjs frontend/tests/plugin-sdk/plugin-icons.test.mjs`。

## SDK 1.6 与声明式服务（#1340/#1341，待发版）

Web协议仍为awd:1。新增contributes.views/connections/mcpServers和settings.scope，规范见docs/PLUGIN_SPEC.md §17；SDK源、类型/schema及CLI在sdk/plugin-sdk与scripts/plugin-dev.mjs，官网模板须字节同步。PluginMcpService把审核声明接入ToolRegistry实际工具链；HTTP MCP协议/DNS/取消边界位于service/ai/mcp/PluginMcp*。PluginConnectionService管理固定操作、OAuth PKCE、按用户/账户加密凭据及开发者订阅；PluginDevTrustService的显式开发授权绑定manifest摘要，安装端排除所有来源/信任标记。scope存储使用plugin-user/plugin-project前缀，不能与旧installation的plugin.<id>.<key>混用。新增测试：PluginMcp*、PluginConnection*、PluginDevTrust*及scripts/tests/plugin-dev.test.mjs。


## 声明式 Agent 工具（规范 v2.13 §20，P1-1/P1-2/P1-3，设计 `docs/plans/agent-app-control.md`）

纯 Web 插件不写 Java 也能被应用内 Agent 调用：manifest `tools[]` 条目带 `access`（必填 read|write|destructive）、`inputSchema`、`handler`、`permissions`、`mcp`、`confirm`、`keywords` 任一字段即为声明式条目（`agent` 不算：`agent:false` 老形态 JAR 条目照旧，用来把仅供界面直调的 JAR 工具如 `baoqingtian_action`/`dpia_workbench_action` 对模型和 MCP 隐藏）；`plugin-dev validate` 对声明式 `description` 套 A5 门禁（首行 ≤80、单语言中文、动词开头；`%key%` 取 `l10n/zh-CN.json`），并拒绝 destructive/`confirm:always`/`agent:false` 工具的 `mcp:true`；只有 name/description/permissions 的老条目照旧按 JAR 解释，零改动兼容。

**确认闸（P2-1）**：`access=destructive`（或绑定的服务操作本身 destructive，如 calendar/delete）与 `confirm:always` 的声明式工具照常注册，但编排器分发前一律暂停并发 ask_user 确认卡，用户答「执行」才以原参数重放一次；`confirm:never` 对 destructive 无效；仍永不投影到 MCP。细节见 ref/ai-chat/tool-registry.md「破坏性确认闸」。

- **解析与校验**：`PluginService.PluginToolInfo`（`isDeclarative()`/`handlerType()`）、`getDeclaredTools()`；规则唯一实现 `PluginManifestContractValidator.validateTools`（与 `scripts/plugin-dev.mjs validate` 同规则：非 JAR 名字前缀 `<id 的 - 换 _>_`、access、inputSchema 子集、`calendar/search/sensitive` 里 service/operation 存在、connectionId/viewId 已声明、permissions ⊆ manifest.permissions）。**加载时非法 → 丢该插件全部声明式条目 + WARN，面板与老 JAR 条目照常**（老条目保留是为了不丢 JAR 工具的权限校验）；广场安装（`PluginMarketService.checkDeclaredTools`）、开发安装、内置安装（`PluginBundledInstaller`）则直接拒装。开发安装只收声明式的非 jar 工具，老形态/`handler=jar` 仍因需要 JAR 被拒。
- **宿主服务表**：`service/plugin/HostServiceRegistry`（静态 `TABLE` + 处理器）= `sdk/plugin-sdk/services.json` 的后端本体，`HostServiceRegistryTest` 钉住两者逐项一致（名字/access/所需权限），改一处必须同批改另一处。当前 calendar（list/listForUser/create/update/delete）、search（query/tags）、sensitive（preview/redact，走 `SensitiveController.executeAs`，**恢复密钥与原词映射不回给模型**）。P2-3 增 **lawfirm**（overview/conflictCheck/feeLedger，全只读，走 `LawFirmManagementService.execute` 的 overview/precheckConflict 动作，**本机台账（`LawFirmManagementService` 的全部动作、`exportFinanceCsvFor`、`listProjectMatters`，以及这三个 Agent 操作）只在 `security.local-mode=true` 的桌面端可用，团队服务器上 `requireLocalLedger` 一律拒绝（旧表无律所归属，无法按律所隔离）；服务器上的利冲只走 `LawFirmWorkflowService`。开票/作废/核销另须申请人、主办律师或全所资格者，旧台账终审须全所资格者（桌面单机恒满足）。**下面的全所资格规则只在桌面端生效：**全所数据（总览/收费台账/CSV 与 ERP 导出）要 `LawFirmAccessPolicy.canViewFirmWide`：桌面 local-mode ∪ 系统管理员（`AdminAccessService.isAdmin`）∪ 律所管理员（`LawFirmAuthority.current().firmAdmin`，即 `workflowAppoint` 指派利冲委员的同一角色；名录不可用=拒绝）**。该判定在 `LawFirmManagementService` 里，REST（`PluginLawFirmController`/`LawFirmManagementController`）、插件 UI 与 Agent 共用：普通成员 REST `overview` 只回与自己相关的收案/放行/发票/回款（`restricted:true`，面板据 `access.restricted` 多语言提示），`exportCsv/syncErp/confirmErpSync` 与 `/finance/export-csv` 直接拒绝；Agent `fee_ledger` 无资格一律拒绝，`matter_overview` 无资格只在传了有读权限的 projectId 时回该项目事项（`listProjectMatters`，无看板/收费）；`conflict_check` 与 UI 收案表单同口径（登录即可，利冲委员「人人可当」）；结果裁剪：不回用户目录、行数上限 ≤100；**写类动作 submitIntake/recordCollection/syncErp 等一律不进表**，`syncErp` 会把发票标成已导出，也算写）与 **im**（listConversations/readMessages，只读，走 `ImGatewayService.execute` 的 list/messages——与 `PluginImController` 同入口，local-mode 会代理到云端；会话成员资格由 `ImService.requireMember` 核，非成员原样回错；只透传 conversationId/limit/beforeId/afterId）。每次调用核目标项目成员权限。**写操作遇 SCRATCH（`Project.isScratchWorkspace()`）项目一律拒绝并要求明确 projectId**（`ProjectTaskService.isScratchProject`；核心 `task_create` 同口径，另有 `projectName` 按名称解析可写的非 SCRATCH 项目：精确→唯一包含，歧义列 ≤5 个候选让模型问用户）。**前端 `services.request` 尚未改走同一张表**（PluginPane 仍是 `pluginCollectionServices.js`/`pluginBusinessServices.js`），后续 PR 接。
- **注册**：见 `ref/ai-chat/tool-disclosure.md`「声明式插件工具」；官方样板 `official-plugins/tencent-meeting`（`tencent_meeting_action` 补 `access:"write"` + `keywords`，handler 缺省 jar），**calendar 不声明工具**（数据已被核心 `task_*` 完整覆盖，重复声明会让模型两套工具二选一，且 `calendar/create` 曾落进隐藏 SCRATCH 项目）；最小示例 `examples/hello-agent-tools/`（`PluginDeclaredToolsTest` 以它为夹具）。
- **地雷**：① 改了官方插件 manifest 必须升版本号才会被 `PluginBundledInstaller` 重新落盘；② 权限全集唯一宿主清单是 `PluginService.KNOWN_PERMISSIONS`（`PluginDevService` 直接复用），`PluginPermissionParityTest` 钉住 SDK schema 各副本、`manifest.d.ts`、市场页标签、执法点与官方 manifest；官网仓 `scripts/verify-plugin-permissions.mts` 钉同一份清单，加权限要两仓同批改；③ 新增 `HostServiceRegistry` 操作要同批改 `services.json`、`PluginManifestContractValidator` 无需改（它读 `TABLE`）、`scripts/plugin-dev.mjs` 无需改（读 `services.json`）。

## 插件服务完整验收（2026-10-18，dev-board#1344/#1345/#1346）

`PluginConnectionService` 的 OAuth 桌面回调跟随实际监听端口；server 模式需显式可信 HTTPS `ai.plugins.oauth-redirect-uri`。失效/过期凭据返回 needsReconnect，重连/断连取消旧 HTTP；不回滚远端副作用。连接响应阻止原始 token 直接回显，非通用泄漏检测。`PluginConnectionSettings` 的列表与订阅各自按请求序号拒绝迟到结果；`openExternalUrlChecked` 同时处理 IPC reject 和 `{ok:false}`，避免失败仍报 opened。

平台 billing.status/checkout 未指定 connectionId 时，前端请求须完全省略该 query 键（Uni 会把 undefined 序列化为空字符串，导致后端误选自有连接）；显式连接 ID 原样传递。平台 billing.status 在机器级权限校验后主动刷新权益，并提供 refreshed 标记；失败可保留本账户离线缓存，不能当成新支付确认。结账入口按 SiteProfileService 与界面语言生成。自有订阅仍只有固定状态/结账接口，不是宿主支付处理器。SDK 类型、示例与官网镜像须同步。验证入口与证据边界见 `docs/plugin-services-validation.md`；`PluginServicesFixtureApplication` 只在 test classpath，精确映射合成域名，不得搬入生产或放宽 SSRF。

官方 desktop local-mode 的 ai.request 云调用仍固定当前账户；BYOK 选路集成测试须在服务端模式解释。插件自己的 BYO connections 独立。测试启动器连接恢复应与生产保持一致（不能禁用默认 retryOnConnectionFailure 后把合成服务闲置断连误报为产品故障），并关闭 mobile.relay 后台同步。

## 八项业务插件迁移行为契约（2026-10-23，dev-board#1448）

八项为搜索、语音、脱敏、诉讼可视化、日程、收藏夹、剪贴板、解析依据。迁移前后对照和实际验证边界见 `docs/dev-notes/verification/2026-10-23-plugin-parity-1448.md`。宿主活动标签ID通过 `pluginBusinessActions.activeFileId` 供脱敏使用，不等同只允许LOWA的 `getPluginActiveEditor`；归属继续由业务服务查当前项目。依据打开文件走 `insightOpenDoc → openInsightDocFile` 保留右窗行为，项目审查标准不依赖活动文档，坐标只接受编辑器已换算的宿主坐标。

`awd:litviz-restyled` 成功信号按项目转 `files.changed`；顶部 `awd:meeting-recording-stopped` 转权限为speech的空 `speech.stopped`，iframe再唤醒原面板列表监听。绘图换风格等待保存也要纳入try/catch，取消时向原项目发结束信号释放保存屏障。脱敏原API为300000ms，适配器和SDK上限一致，SDK默认仍60000ms。录音停止可等待用户确认付费转写，超出单次RPC时继续查询真实状态；宿主按项目和meetingId保存原停止结果（包括失败时null），不能再次stop或把旧结果当新结果。

日程读取完整目录元数据，不能用SDK对外扁平文件投影；更新时可保留已验证原事项中的软删关联，新关联仍查可见文件。插件TaskDialog在窄iframe中滚动/换行，遮罩低于Uni确认框；动态引用图标必须构建期导入，不能请求后端根/static。随附UI修复必须同步构建并提高插件版本，`PluginBundledInstaller` 仅升级更高版本且带 `.awd-bundled` 的安装，不覆盖独立市场安装或用户卸载记录。

### 主题画廊分发与语言（dev-board#1527）

三主题 1.0.2 的 `web/index.html` 使用包内相对 SDK、gallery runtime 与生成的 20 语词典；`official-plugins/build-theme-plugins.sh` 从 canonical SDK 和各包 l10n 重建、打 ZIP，禁止引用不存在的 `/api/plugins/sdk/awd-plugin-sdk.js`。真实静态路由是 `/api/plugin-web/{id}/**`。宿主 0.72.1 的 MarketDetailPane/PluginPane 通过既有 theme 消息携带当前应用 language，监听 APP_LANGUAGE_EVENT 并卸载清理；PluginPane 初次 init.context.language 保持原契约。0.72.0 预览缺语言时明确以 en-US 回退，不能用 navigator 冒充应用偏好。iframe 保持 opaque origin，语言/主题消息只接受 parent。Node 渲染回归见 theme-gallery.test.mjs；浏览器脚本必须连接真实隔离后端，不能伪造 SDK 路由。浏览器受宿主禁用时只报告 HTTP/Node 验证，不称 UI 实测。

## 会议与侧栏面板体验（2026-10-27，#1534/#1535/#1537）

腾讯会议声明 sidebar/account 与 workspace/meetings 两个视图，复用同一可信入口；PluginPane 握手 `context.surface` 区分 `sidebar`/`workspace`，未提供时插件保留 combined 兼容。左栏只处理账号授权及同步范围，工作区为可搜索会议列表与正文双列，620px以下在列表/正文间返回；正文、列表独立滚动，纪要/待办/导出操作常驻。重新聚焦只后台检查授权，不锁按钮或重建列表；同步与刷新列表仍是明确操作，不能在登录锁持有期间并发 CLI 调用。测试 `official-plugins/tencent-meeting/tests/workspace-browser.mjs` 使用真实sandbox iframe/SDK与合成接口。

**文件脱敏 2.4.0 / 插件 1.0.7（dev-board#1713）**：插件名统一「文件脱敏」（manifest、l10n 与 `config.sidebar.desensitize` 对齐）。
姓名候选以 `PERSON_ACTION` 动作动词开头（支付、申请…）时拒绝；自定义词**完全**落在更长的自动实体内且该实体不与其它自定义词部分重叠时，长实体优先（部分重叠仍是自定义词优先）。
预览多回 `suspectItems`（疑似号码原值+类型，去重、最多 100 条，只在本机），面板逐条给「仍然遮蔽」= 写进补充敏感词后重新预览，校验位闸门不放开。
副本名 = 原显示名经同一引擎处理 +「（已脱敏）」（复敏用同一映射还原 +「（已复敏）」），`SensitiveService.Result.name` 给建议名，`SensitiveController.rename` 按同目录（含回收站、磁盘、`.awd-recovery`）加「 (n)」；统计只算正文。
DesensitizePane 与诉讼可视化「安装 / 重试」控件补 role/tabindex/aria-disabled 与 Enter/Space。回归 `Sensitive*Test`、`frontend/tests/desensitize/*`、`tests/litigation-visual/packUpdate.test.mjs`。

语音/脱敏根背景用侧栏 `--awd-bg`，表单保留 surface；脱敏按钮清除 Uni 默认伪元素描边、引用公共控件令牌，窄栏模式按钮纵排。长编号说明在预览阶段显示，不移除不可逆/PDF/恢复密码等必要操作提示。语音/脱敏编译资源与manifest版本应随源码一并准备，源码验证不等于用户已安装新版。
- **官方插件声明的工具（P2-3）**：lawfirm-management（`lawfirm_management_matter_overview/conflict_check/fee_ledger`，read）、project-im（`project_im_list_conversations/read_messages`，read）、desensitize（`desensitize_preview` read、`desensitize_redact` write；redact 走 `SensitiveController.executeAs`，输出恒为**新文件**（`rename` 去重 + `CREATE_NEW` 写恢复包），不覆盖原文件）。三个插件版本已升（0.1.5 / 0.2.4 / 1.0.8）；描述用 `%tool.<name>.desc%`，20 个 l10n 文件都有。测试 `HostServiceRegistryTest`（每个新操作含拒绝）、`OfficialPluginDeclaredToolsTest`（装真实 manifest，启用出现/禁用消失）。**地雷**：① 工具名必须以 `<id 连字符转下划线>_` 开头，所以不是 `lawfirm_overview`/`im_*`；② `ToolRegistry.executeDeclared` 会剥掉模型传的 `userId` 和 `conversationId`（后者是 Agent 会话 id），工具参数不能叫这两个名，IM 的会话参数因此叫 `imConversationId`；③ 核心已有 `search_project_content`/`task_*`，故 search/calendar 不声明（见上）。④ `keywords` 是首轮预放回与 `list_tools(query)` 的唯一线索，要写律师的**自然说法**（lawfirm-management 0.1.10 补了 应收/应收账款/没收回/开票/律师费/所里/案件台账/律所管理…；刻意不收 欠款/尾款/收款，它们在案件与合同里太常见）。

### 插件连接代理解析与 chat.send 回执（dev-board#1768/#1770）

- `PluginMcpEndpointPolicy` 仅在系统 DNS 返回 `198.18.0.0/15` fake-IP 时，用 `PluginPublicDns` 向固定阿里云公共 DNS HTTPS 端点查询 A/AAAA；bootstrap 为固定公网地址，保持证书与域名验证、不跟随重定向、不使用 JVM 代理、不携带业务凭据。返回的实际地址仍逐项通过原公网地址检查，作为 OkHttp 本次连接的 DNS 结果；IP 字面量、私网与 fake-IP 混合答案、私网/空/失败的备用答案都拒绝。新增出站域名用途已记 `legal/PRIVACY.md`；不修改用户代理。
- `chat.send` 通过 `businessActions.sendChatPrompt` 等待工作台实际受理回执：无项目返回 `no_project`，无接收器返回 `unavailable`，忙碌或拒绝返回 `send_failed`，项目/插件作用域变化拒绝迟到发送。`ChatInterface.sendExternalPrompt` 只在回执为 accepted 且有 messageId 时返回发送时捕获的会话 ID。SDK `awd:1`、参数及成功结果 `{}` 不变。
- 验证入口：`PluginPublicDnsTest`、`PluginMcpEndpointPolicyTest`、`PluginConnectionHttpTest`、`PluginMcpHttpClientTest`、`UserMcpOAuthServiceTest`；前端 `tests/plugin-sdk/chat-delivery.test.mjs` / `tests/project-home/plugin-quick-action.test.mjs`。单测与合成环境不代替正式 Electron、Windows 或用户真实账号 AI 验收。
