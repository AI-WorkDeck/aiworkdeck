# office-addin / WPS 表格面与演示面

从 `.claude/agents/office-addin.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 已知地雷（节选）

- **`Range.Width` 在多列区间上是总宽不是单列宽**（WPS 表格面）：拿它解单列内边距会算出负数，
  被夹成 0 —— `ColumnWidth = 0` 等于**把这几列藏起来**，返回值还报成功。回读只许量第一列，且有永不写 0 的合理性闸。
- **演示面写入侧要走递归形状遍历**（`wpsWppHandlers.textBearingShapes`）：表格单元格与组合子形状里的文字，
  读取侧 `wpsDoc.collectShapeText` 早就按三条路收，写入侧此前只看顶层 TextFrame——
  模型在上下文里读得到那些字，一改就报「未找到」。Office/ppt 面同款问题**尚未修**（见 dev-board#288）。
- **PPT 内联正文里的「第N页：」与「 | 」是插件加的装饰**，已在正文开头加一行交底；
  改这两个读取器时装饰与说明要一起改（`wpsDoc.PPT_INLINE_NOTE` 与 `wordDoc.PPT_INLINE_NOTE` 同源两份）。

## WPS 加载项（2026-08-28，dev-board#244）（节选）

- **表格面实测定案（2026-08-29，WPS 12.1.0.28043，报告在 `office-addin/scripts/measurements/`）**：
  - **公式错误值经 `Value2` 回来的是 CVErr 数值码**（`#DIV/0!` 是 -2146826281 即 0x800A07D7、低位 2007；`#NAME?` 是 2029），**不是** Office.js 那种 `'#DIV/0!'` 字符串——照 Office 口径扫「`#` 开头的字符串」在 WPS 上永远判不出错误，公式写崩了也报成功。改为问宿主要错误单元格：`SpecialCells(xlCellTypeFormulas=-4123, xlErrors=16)`（与绑定形态无关），显示文本取 `Range.Text`（实测给的正是 `#DIV/0!`）。**单格区间不许用 SpecialCells**——VBA 语义下它会改为搜索整张表（实测确认），会把别处的旧错误算到本次写入头上。无错误时 SpecialCells 抛异常是正常路径。
  - **列宽与磅是仿射关系不是正比**：字符宽 5→31.5 磅、10→59.6、20→115.85、40→228.35，解得 `磅 ≈ 5.625 × 字符宽 + 3.35`（截距是单元格内边距）。斜率随标准字体会变，`setColumnWidthPoints` 落笔后读回 `Width` 就地解出截距再修正一次。
  - 已实测可用、不必再怀疑：`Value2` 收二维数组写入、`Formula` 收二维数组写入、空表 `UsedRange` 返回 A1 单格且 `Value2` 为 null、`Range.Sort(Key1=Range)`、`Names.Add`、`FormatConditions.Add/AddColorScale/Delete`、`Validation.Add/Delete`、老式单条批注（`AddComment`/`Comment.Text()`）、`Shapes.AddChart2`、冻结窗格/分组/保护、**透视表全链路**（`PivotCaches().Create` → `CreatePivotTable`，此前列为最高风险的类推链）、`AutoFilterMode=false` 后 `Range.AutoFilter()`。
- **`Range.Sort` 的 Header/Order/Orientation/SortMethod 是会被保存复用的持久设置**（MS 官方明文），必须显式传满到第 12 位。留空就继承用户上一次手动排序的选择——律师手动做过一次「按行排序（从左到右）」之后，AI 的每次排序都会把整张表横着重排。**与 Word 面 Find 宽松度是同一类地雷**。注意 `XlSortOrientation` 命名反直觉：`xlSortColumns=1` 才是「数据行上下重排」。
- **破坏性写入必须「全部校验完再动手」**（`excel_conditional_format` / `excel_set_data_validation`）：这两条都是先 `Delete()` 清空用户既有规则再校验入参，模型把 operator/type 拼错一次，律师配好的条件格式或下拉列表就没了还只收到一句报错。Office.js 那边写入排队到 `context.sync()` 才落地、抛异常天然回滚，**WPS 是同步桥、当场生效**——同一份契约在两个宿主上原子性不同，凡是「先删后建」的命令都要把校验提前。
- **大区域必须先 `Resize` 再取 `Value2`**：`excel_get_range` 只回 500 行、`readEtSheet` 只附 2000 行，却都把整片已用区域编组过同步桥，几万行的台账「一问就把 WPS 卡死几十秒」。截断要发生在过桥之前；`excel_search` 另加 `MAX_SEARCH_SCAN_ROWS=5000` 扫描上限并在返回值里如实交代扫到哪儿（不假装搜完了）；`excel_replace`（dev-board#804）同一口径——值与公式各一次批量读回，**只有真正要改的格才逐格赋值**（过桥次数 = 改动格数，不是区域格数）。
- **演示面实测定案**：`TextRange.Text` 的 JS 下标与 `Characters(start, len)` 的 1 基位置**是对齐的**（段落符 `\r` 计入长度，实测 21=21，跨段命中也对得上）——文字面那种两套坐标系的问题在 WPP **不存在**，别照搬。但 **`Replace` 的续查会串坐标系**：`TextRange.Start` 是**形状内绝对**位置，而 `Characters(start, len)` 的 start 是**相对被调用区间**的，第一轮恰好相等所以看不出来，第二轮起就错，**真机第三处直接抛 COM E_FAIL**。续查必须用形状内绝对游标（每轮从完整 TextRange 重新切），游标跳到刚写进去的内容之后，顺便也解决了「replaceText 里含 searchText 时自噬」。
  - 实测可用：`Slides.Add(Index, Layout)` 带插入位置、`Characters(s,l).ActionSettings.Item(1).Hyperlink.Address` **子串挂链**（此前列为未验证的类推 API）、`Shapes.AddTable` 与 `Table.Cell(r,c).Shape.TextFrame`、`Slide.MoveTo`、`Font.Underline`/`Font.Color.RGB`。
- **演示稿的正文常常不在 TextFrame 里**：表格形状（对比表、时间表、条款对照）的文字在 `Table.Cell(r,c).Shape` 里、组合形状（图示+标注、SmartArt 转出来的）的文字在子形状里。只看 `TextFrame` 会把整页读成「（无文本）」——用户看着满屏字，AI 说这页没内容。`wpsDoc.collectShapeText` 已按「表格 → 组合递归 → 普通文本框」三条路收，单个形状读失败只跳过它、不许拖垮整篇。
- **同步桥的循环纪律（ET/WPP 同样适用）**：`Count` 不许写在 for 的条件位（每轮都要跨桥重取）、`TextFrame`/`Range` 取一次存局部变量。`shapeHasText` 原先连取三次 `TextFrame`，上百页的演示稿光这一处就是几千次白跑。
