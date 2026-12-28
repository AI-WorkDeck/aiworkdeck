# office-addin / PowerPoint 面

从 `.claude/agents/office-addin.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 已知地雷（节选）

- **PowerPoint 文本读写要 PowerPointApi 1.4**（TextFrame/TextRange；Microsoft 365 较新版本才有，2019/2021 永久版没有）——执行器 requirePptTextApi 前置报错，别绕开它直接调 API。Excel 查找是客户端扫已用区域（兼容旧宿主），别改成 ExcelApi 1.9 的 findAll。
- **PPT 能力对齐批次（issue 批次7）两级版本门槛**：`ppt_format_text`/`ppt_add_text_box`/`ppt_add_shape`/`ppt_get_slide_details`/`ppt_delete_shape`（按文字定位分支）都卡在 PowerPointApi 1.4（与既有 get_slides/replace_text 同档）；`ppt_move_slide` 与 `ppt_add_slide` 的挪位置分支卡在 **PowerPointApi 1.8**（`Slide.moveTo`，比其余 PPT 工具门槛更高）——`ppt_add_slide` 在 1.8 缺失时不报错，退化为"追加到末尾、不挪位置"并在返回值 `note` 字段坦白，别把这条也做成硬拒绝。`slides.add()`（1.3）**没有生产可用的插入位置参数**：`AddSlideOptions.index` 官方文档标注 preview-only 不能用，"插到第 N 页"只能靠"先追加到末尾、再用 moveTo 搬过去"两步近似，改这条逻辑要保留这个顺序。`ppt_format_text` 用 `TextRange.getSubstring(start,len)` 精确切子串设字体（不改变文本长度，不需要 Word 那种从右到左的字符级修订顺序）。
- **Office/PPT `loadPptTextFrames` 支持组合形状递归**：`Shape.group` / `ShapeGroup.shapes`
  是 **PowerPointApi 1.8**（微软官方文档核实；`ShapeType.group` 本身是 1.4）。
  **1.8 不可用时静默退化成只收顶层、绝不报错**。表格文字不并进来——Office 面有
  `ppt_table_read` / `ppt_table_set_cell` 专门通道（WPS 面没有，所以它把表格并进了遍历）。
- **`ppt_replace_text` 只改命中段**：整框回写 `textRange.text` 会抹平框内所有分段字符格式
  与超链接还报成功。改逐处 `getSubstring` 并**从右到左应用**（偏移按原文算，右边先改
  不推移左边）。`TextRange.text` 可写与 `getSubstring` 都是 PowerPointApi 1.4，无需新守卫。
- `office_ppt_add_slide` 的工具描述与实现对齐（实现是「新页成为第 N 页」，描述写的是
  「插到第 N 页之后」，差一位；两个执行器一致，改的是描述）。
