# ai-doc-bridge / 结构审计与原生编号元数据

从 `.claude/agents/ai-doc-bridge.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 结构审计工具 `doc_audit_structure`（dev-board#375）

> 同一份分页读取（`DocumentAuditTools.readParagraphs`）还喂给长文档逐段全文审查 `doc_review_full_text`（dev-board#1902，详见 ref/ai-chat/document-output.md）。

`service/ai/tools/DocumentAuditTools.java` → 纯函数 `service/ai/review/ContractStructureAudit.java`（+ `ChineseNumerals`）。
只读：自己用既有 worker action `get_document_text` 按 500 段/页分页拉完全文（worker 每页另有 15000 字符预算，
所以要循环到 `truncated` 消失，上限 60 页），再 `list_revisions {limit:500}`，**不新增 worker 契约**。报告七节，只报事实：
① 字形（繁/简特征字对照表 `SCRIPT_PAIRS`，偶数位简体奇数位繁體，只收两边都不合法的一对一字，避开 后/後、台/臺、于/於）
与混入段落（异体字 ≥2 且多于本体字才报，单个错别字不报）；② 各套编号连续性（第X条 / N. / N.M / (一) / (a) / (1)，
三层作用域：条·章·无条时的「一、」为顶层，N./N.M 为次层，括号编号在次层内要求连续——第 8 条的 (a)…(k) 与第 9 条重新 (a) 起
都正常，同条 (b)→(d) 才报）；③ 正文引用的「第X条」「第X.Y条」「附表X」有没有定义（条款标题本身不算引用）；
④ 空白与待定（下划线/空括号含全角空格/【】/暫定/TBD）；⑤ 金额台账 + 同段「股数×每股价=总价」算术（差整数倍时点明
「多半是万元/元单位写错」——序文 C 940,670 萬元那种病灶）；⑥ 币种并存；⑦ 前一轮修订按作者/类型汇总，≥40 字的删除
单独点名（`LARGE_DELETION_CHARS`，worker 把 text 截到 120，所以「删残」靠这段 + paragraph 上下文看）。
测试：`ContractStructureAuditTest`（病灶取自那份台湾合约实审，每项都配「没病灶不报」的反例）、`DocumentAuditToolsTest`
（分页到底、桥 `{"error"}` 转 Error、修订读失败不掀翻报告）。新增工具类要同步 `RealToolBeans`（EvalToolBeanParityTest 守）。
**system prompt 第 7 节表里已登记**（zh/en 同步），Precise Execution 加了第 4 条「审查类任务的边界是整份文件」，
Operational Rules 第 2 条那句「revision mode disabled、改动立即生效」是陈年错话，已改成修订痕迹口径。

分页读取抽成 `DocumentAuditTools.readParagraphs(bridge, maxPages)`（返回段落 + error + complete），工具本身行为不变；
编排器的系统写后核对（gap P5，`PostWriteCheck` / `review/PostWriteAudit`，见 ref/ai-chat/run-control.md「系统写后核对」）复用它读底稿与改后全文，
编号检查直接调 `ContractStructureAudit.run(...).numbering` 并只取改前没有的发现。改这份读取或编号检查的口径时两边一起看。

### 原生编号元数据（dev-board#1176）

`get_document_text` / `get_document_outline` / `get_review_context` 的段落另带
`numbering:{available,label,listId,level,hasLabel}`；`text` 始终是原文，不拼接自动标签，避免改变引用和定位偏移。
worker 只读 `ListLabelString/ListId/NumberingLevel/NumberingIsNumber`，不枚举 NumberingRules。
读取失败为 `available:false`（其余 null），与成功读取的无列表段落有区别。bullet 可以是空 label、非空 listId、hasLabel:true，不能当作无编号。
`DocumentAuditTools` 与即时审校透传元数据；`ContractStructureAudit` 比较原生标签和正文前缀：同数同层报告重复、异数同层只报疑点。

### 通读里的表格（dev-board#2255）

正文表格不占段号（段号是所有写工具的契约，不动）。`get_document_text` 在本页范围内另回 `tables:[{beforeParagraph, tableName, rows, cols, firstRow, more}]`，只做**标记**：
`beforeParagraph` = 紧跟表格的那一段的 index（最后一页另含文末表格，`beforeParagraph === totalParagraphs`），每张表只出现在一页；`firstRow` 是首行格子以 ` | ` 连接，至多 80 字（超出加 `…`）；`more` 指向 `doc_table_read`。
不给整表文字：先做过整表进通读（每表 1500 字），表格多的文档通读体积 +38–58%，而模型本来就会用 `doc_table_read`；它缺的只是「这里有张表」（lead 2026-12-11 定）。
索引里只存表名（`paraIndex.tables`，代理已释放），取首行时按名重取再 `releaseUno`。之前读不到表格，模型写对了表却以为「散成了文字」，反复删了重插（Q rc3）。
实引擎：`tests/lowa-e2e/doc-read-tables.mjs`；评测行 `g20-read-table-total`（gate-35 中英）。
混用检测收窄到同一 listId/level 的两个相邻自动段之间的已知无列表段，且序号可连续衔接；未知元数据、跨层级、跨列表和重新起号不推断混用。
日期/金额/正常子层级不作为双重编号。原生序列允许有意重新起号；未提供 restart 意图时不直接报跳号错误。旧两参 Paragraph 保持兼容，报告明确未读取原生编号的覆盖缺口；本地规则不调用模型，不改文档。
