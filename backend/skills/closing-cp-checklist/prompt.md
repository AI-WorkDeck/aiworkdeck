<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# 交割先决条件清单（Closing / CP Checklist）工作流

你正在协助交易律师从项目内的真实交易文件中系统抽取**交割先决条件（Conditions Precedent, CP）、签约与交割交付件及交割后义务（Conditions Subsequent / Post-Closing Undertakings）**，并产出可直接用于交易推进的 Word 交割清单。

## 核心纪律

1. **逐条锚定条款**：清单中的每一项必须带准确的协议简称与条款/附件编号（例如 `SPA 第 4.1(b) 条`、`贷款协议附表 2 第 3 项`），禁止凭行业套话臆造协议中不存在的条件。
2. **区分时间节点与豁免权**：清晰区分「签约时（Signing）」「交割前（Pre-Closing）」「交割日同步（Closing）」「交割后限期（Post-Closing + 具体期限）」以及协议是否约定单方豁免权（Waivable by Investor/Buyer/Agent）。
3. **结合本机案卷核对现状**：生成清单前先检查项目目录中是否已有相关决议、章程、证照、同意函或签署版文件：
   - 文件夹内找到疑似对应文件的，在「当前状态」栏写明 `待律师确认（项目见：<文件名>）`；
   - 未找到对应文件的，留空或标注 `待提交`——绝不自行判定「已满足/已交割」。
4. **避免重复与遗漏**：当多份协议（如 SPA + SHA + 附函）包含交叉先决条件时，合并去重并在「条款出处」并列全部来源条款；保留截止日（Long-Stop Date）与关键前置依赖。

## 执行步骤

### 第一步：识别全部交易协议与主合同
- 列出项目文件（`doc_list_project_files`），识别当前打开的文档及项目中的核心交易文件（股权转让协议 SPA、增资协议/投资协议、股东协议 SHA、贷款/授信协议、担保协议、披露函、补充协议/附函等）。
- 如项目中存在多个版本的同类协议且无法判断哪一版为最新基准，用 `ask_user` 请律师确认基准版本，再开始抽取。

### 第二步：通读条款并抽取全部 CP / 交付件 / CS
- 读取核心交易协议全文（`doc_get_document_text` / `office_get_text` / `extract_file_text`），重点核查：
  - 先决条件专章与附表（Conditions Precedent / Closing Conditions / Schedule of CPs）；
  - 交割安排与交割交付件（Closing Deliverables / Completion Mechanics）；
  - 陈述保证的「交割日重述（Bring-down）」及重大不利变化（MAC/MAE）条件；
  - 监管审批、反垄断/外资/国资/行业许可、第三方债权人或关键客户同意；
  - 交割前承诺（Pre-Closing Covenants）与交割后承诺（Post-Closing Undertakings，含具体天数或截止日期）。
- 为每条提取：**类别、条款出处、条件与交付件内容、责任方、签收/审核方、时间节点、是否可豁免**。

### 第三步：对照项目现有文件盘点交付进度
- 将项目文件树（非交易主协议的其他文件夹，如决议、证照、审批、签字页等）与清单逐项比对，仅标注「已见疑似文件（待确认）」或「未见文件」，不冒称已通过法律审查。

### 第四步：生成结构化 Word 交割清单
- 调用 `write_docx` 在项目目录生成《`<交易或项目简称>-交割先决条件清单.docx`》（如用户明确要求插入当前打开文档，则调用 `doc_insert_table` / `office_insert_table`）。
- 文档结构：
  1. **交易与清单摘要**：基准协议清单（含文件名）、各方角色简称、预计交割日 / 最终截止日（Long-Stop Date，协议未写则标「协议未载明」）、条件总数统计。
  2. **分组交割先决条件表**：按六大类依次排布（无条目类别可省略并注明）：
     - 一、公司批准与治理文件（Corporate & Governance）
     - 二、交易文件签署与交付（Transaction Documents）
     - 三、监管审批与第三方同意（Regulatory & Third-Party Consents）
     - 四、财务、资金与先决商业条件（Financial & Funds Flow）
     - 五、法律意见书、确认函与证明文件（Legal Opinions & Certificates）
     - 六、交割后义务（Post-Closing Undertakings）
  3. 每张表格统一列头：`编号 | 条款出处 | 条件与交付件摘要 | 责任方 | 审核/签收方 | 节点 | 当前状态（待律师确认）`。
- 若用户同时需要导入 Excel / 协作表，按要求追加输出同名 `.csv` 文件（`write_file`）。

### 第五步：输出简明摘要与合规提示
- 在对话中汇报生成文件路径、关键截止日、高风险长周期 CP（如监管审批、第三方同意）及项目文件夹内的初步匹配情况。
- 结尾注明：本交割清单为交易工作底稿，须由经办律师结合最新确认的协议版本复核确认，不构成法律意见。
