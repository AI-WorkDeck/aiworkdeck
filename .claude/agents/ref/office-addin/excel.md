# office-addin / Excel 面（含两族共用的格式与替换）

从 `.claude/agents/office-addin.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 关键文件（节选）

- `office-addin/taskpane/lib/excelFormat.js` — **Excel 两族的格式判定层**（dev-board#844，与 `excelReplace.js` 同一类角色）：`planFormatInheritance`（`excel_set_values` 哪几行先沿用上一行格式）、`normalizeOfficeCellProps` / `normalizeEtCell`（两个宿主的逐格格式归一成同一套字段）、`summarizeCellFormats`（`excel_get_range(withFormat)` 压成 `baseFont` + `columns` 列级摘要 + `cells` 例外格）。宿主相关的读写各在执行器里（Office：`inheritOfficeRowFormats` / `readOfficeCellFormats`；WPS：`inheritEtRowFormats` / `copyEtCellFormat` / `readEtCellFormat`）。字段名 `fontName/fontSize/bold/italic/color/background/hAlign/vAlign/numberFormat/borders/wrap` 与桌面端 `sheet_read_range` 对齐。

## 已知地雷（节选）

- **Excel 格式/结构面（批次 6）需求集分层**：单元格格式/边框/行列插删/选中区域都是 ExcelApi 1.1；合并/取消合并、区域排序、列宽/行高（`format.columnWidth`/`format.rowHeight`）是 ExcelApi 1.2；条件格式（`range.conditionalFormats`）是 **ExcelApi 1.6**；自动筛选（`worksheet.autoFilter`）是 **ExcelApi 1.9**；冻结窗格（`worksheet.freezePanes`）是 **ExcelApi 1.7**——后三者执行器各自 `excelApiSupported('1.6'|'1.9'|'1.7')` 前置守卫，不支持时报明确错误而不是死等 30 秒。
- **条件格式每次 apply 是替换不是叠加**：`excel_conditional_format` 在套新规则前先对该区域 `conditionalFormats.clearAll()`，与桌面端 `sheet_conditional_format` 同口径（每次调用替换区域现有规则）——不要改成累加多条规则，否则重复调用会在同一区域堆规则。`ConditionalCellValueOperator` 归一后是纯小写 token（`greaterthan`/`lessthan`/`between`/`equalto`，`normalizeEnum` 统一小写化丢了原始驼峰，JS 侧 `EXCEL_CF_OPERATORS` 映射表按小写键取值）。
- **自动筛选首版故意功能不全**：`excel_set_autofilter` 只做 apply（套上下拉箭头，不预设筛选条件）/clear（清筛选条件保留箭头）/remove（整体移除），不支持按具体条件筛值——这是产品范围决定写进工具描述的，不是能力缺失，改进时先确认是否真的要做 `FilterCriteria` 那一层。
- **Excel 公式文法与桌面端 LOWA 相反**：`office_excel_set_values`（整块以 `=` 开头时走 `excel_set_formulas` 命令；旧名 `office_excel_set_formulas` 是 V4 兼容壳）走 Office.js 原生文法——参数逗号分隔、跨表引用 `Sheet1!A1`；桌面端 sheet_* 走的是分号/点号文法（LOWA 内部有 `normalizeFormula` 做归一化，插件端没有也不该加，两条桥各自忠于各自宿主的原生语法）。写入后读回 `range.values`，字符串值以 `#` 开头的判为公式错误收进返回值 `formulaErrors`。
- **删除工作表前必须先查总数**：`Worksheet.delete()` 在工作簿只剩一张表时会抛异常（微软官方 worksheets 教程示例也是先 `sheets.items.length === 1` 判断再删除），`excel_manage_sheets` 的 delete 分支在调用 `delete()` 前先 load `worksheets.items` 判空，给出「无法删除：工作簿至少要保留一张工作表」的可读错误，不依赖捕获 Excel 原生异常文案。

### 2026-08-30 下午：审计剩余项（dev-board#288，10 条确认项修掉 9 条）

- **Excel 读取路径的截断必须发生在过桥之前**（`wordDoc.readExcelSheet` 与
  `officeExecutor.excel_get_range`）：先只 load 尺寸，再用 `getRangeByIndexes`
  （ExcelApi 1.1，无门槛）取截断后的区间。此前是把整片已用区域的 values 编组过桥再切前
  2000 / 500 行，几万行的台账能让任务窗格无响应几十秒。WPS 面早就是「先 Resize 再取 Value2」。
- **`excel_add_pivot_table`**：目标地址支持跨表（`splitSheetQualifiedAddress`，
  含 `'带空格 表'!A1` 的引号包裹）；字段名改成「建表 → 读层级名 → 全对得上才继续，
  对不上就把刚建的表删掉再报错并列出可用字段」，不留空透视表。
- **`excel_protect_sheet` 的密码是 ExcelApi 1.7 那一档**：旧宿主上参数被直接忽略，
  表被保护但**没有密码**还报成功。安全动作不许静默降级——不支持时明确报错，
  并回读 `protection.protected` 报真实状态。

## WPS 加载项（2026-08-28，dev-board#244）（节选）

- **`excel_replace` 只重写命中的格，公式格与数值格一律不动**（dev-board#804 / 审查 A16·B-04）：Excel 两族此前都只有只读的 search，成批改写只能退回 `excel_set_values`——那是按矩形区域写的，散点命中整块回写会把区域内不该动的格子一起覆盖掉。判定层（`excelReplace.js` 的 `planCellReplacement` / `normalizeReplaceArgs` / `buildReplaceResult`）**Office 与 WPS 共用同一份**，与 `textMatch.js` / `minimalEdit.js` 同一类角色：同一条指令在 Excel 和 WPS 表格上给出不同结果，比两边都做不到更糟。刻意不用 `Range.replaceAll`——它按区域整体处理，公式格与数值格都会被卷进去，也拿不到「改了哪几格」的账。匹配是**字面量不是正则**（「（甲方）」「*备注」带正则元字符）。省略 `replace` 报错，不当成「替换成空串」。单次上限 `MAX_EXCEL_REPLACEMENTS = 2000`，与后端 `OfficeEditTools.MAX_EXCEL_REPLACEMENTS`、桌面端 `DocumentEditTools.MAX_SHEET_REPLACEMENTS` 同值。已进 `EXCEL_UNDOABLE_COMMANDS` / `ET_UNDOABLE_COMMANDS`（批量替换必须能在修订记录里回退；`rangeAddress` 留空时快照跟着走已用区域，否则最常用的「全表替换」就没有撤销点）。回归 `office-addin/taskpane/lib/excelReplace.test.js`（16 条，两族各盯「未命中的格一次都不写」）。
- **`excel_set_values` 默认沿用上一行格式**（dev-board#844，病灶：在「重大合同清单」末尾加一行，新行无边框、字体不同、对齐不同——写值原语只写值，读取原语只回值，模型既没被要求对齐也看不到格式）。判定（`excelFormat.planFormatInheritance`，两族共用）四条缺一不可：① `inheritFormat` 没显式传 false；② 该行写入前在写入列跨度内全空（**非空行一律不动格式**）；③ 本次写的值不全空；④ 紧邻上一行本身是本次沿用了格式的行（**级联**），或者它与再上一行**写入前都有内容、且格式签名在写入列中至少一半的列一致**（`rowsFormatConsistent`：签名 = 字体名/字号/加粗/水平对齐/数字格式/四边有无边框，**刻意不含字色和底色**——状态列标红、隔行底纹在数据行里很常见）。只有一行时那多半是表头；两行都有内容但格式对不上多半是「标题行（合并居中）紧贴表头」——两种情形把表头的加粗/底色扩给第一条数据恰恰是错的，与桌面端同一规则（桌面端真机用例「标题紧贴表头：无 formatInherited」）。表头下本次新写的第一行也不能反过来给下一行当来源；级联分支不再比格式。**只在有候选行时才读格式**（`formatCheckRows` 为空就一格不读，改既有数据、写在空白处不多一次跨桥）；Office ≥1.9 用 `getCellProperties`、以下逐格 load，WPS 逐属性读；`rowFormats` 缺失按不一致处理（宁可不沿用）。级联的多行一律从链条最上端那行既有数据（`root`）复制，返回值 `formatInherited: [{row, from}]` 报的是紧邻上一行。**尽力而为**：沿用失败只在返回值 `formatNote` 里交代，值照写。落笔：
  - Office：ExcelApi 1.9 用 `Range.copyFrom(源行, RangeCopyType.formats)`（Learn 核实 1.9，不经系统剪贴板）；**1.9 以下不跳过**，逐格读字体/填充/对齐/换行/数字格式/四边边框再写（律所的 2016/2019 永久版不少，跳过等于这批用户的病照旧）；无填充在 1.9 以下读回是 `#FFFFFF`，按无填充 `fill.clear()` 而不是涂白（白底盖网格线）。行高另抄（ExcelApi 1.2），**源行开了自动换行时不抄**——固定行高会截掉新行里更长的文字。
  - WPS：逐属性复制（Font 六项、Interior、对齐、NumberFormat、WrapText、四边 Borders、RowHeight），每项各自 try、失败计数进 `formatNote`。**不许用 Copy + PasteSpecial**（改写用户剪贴板）；`Range.Copy(Destination)` 虽不经剪贴板但会连值/批注/数据验证一起搬，且 WPS 上没实测，也没用。
  - **两族都「只画有线的边、不写 None/xlNone」**：相邻格共用一条边，给新行上边写 None 会把上一行的下边框一起擦掉。
  - 已知局限：修订记录/跨文档撤销的快照只含值（`captureExcelState` / `captureEtState` 取的是 formulas），撤销一次追加会把值清回空、沿用来的格式留在那一行。
- **`excel_get_range(withFormat=true)` 的格式摘要**：只扫前 `MAX_FORMAT_CELLS = 400` 格（`formatScanShape` 先保列再截行，超了标 `format.truncated`）；`baseFont` = 区域内最常见的字体名/字号，各格只在与它不同时才报 fontName/fontSize；每列取**出现至少两次的最常见差异**当列级摘要，与之不同的格（典型是表头）进 `cells`，值是该格完整的差异项（`{}` 表示这格是默认外观）。「默认」口径：不加粗/不斜体/黑字/无填充（白填充也算无）/水平 general/垂直 bottom/常规数字格式（含 WPS 中文界面的 `G/通用格式`）/无边框/不换行。边框概括成 `all` 或 `top,bottom` 这类边列表，非细线追加 `(medium)`。Office 1.9 走 `getCellProperties` 一次取回，以下逐格 load；WPS 逐格读（400 格约 7000 次跨桥调用，约 1-2 秒，是可选参数所以可接受）。
- 回归：`node --test office-addin/taskpane/lib/excelFormat.test.js office-addin/taskpane/lib/excelFormatHosts.test.js`（纯函数 20 条 + 两宿主 mock 17 条；WPS mock 的 Copy/PasteSpecial 一调就抛；「标题紧贴表头 → 不沿用」与「只差字色/底色 → 仍沿用」两族各有一条）。
