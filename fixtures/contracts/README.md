# fixtures/contracts — #1075 合成夹具

**禁止**放入真实客户、当事人姓名、案号、手机号或内部合同。

| ID | 文件 | 覆盖点 |
|---|---|---|
| C1 | `complex-table.docx` | 合并单元格表格 + 目标保密短语 |
| C2 | `with-revisions.docx` | 已有插入/删除修订 + 管辖法院锚点 |
| C3 | `zh-en-mixed.docx` | 中英混排保密/准据法条款 |
| C4 | `revision-roundtrip.docx` | 全类型修订（两位作者的插入/删除、嵌套删除、格式与段落属性修订、段落标记插入、移动、表格行与单元格修订、批注）；`gen-revision-roundtrip.py` 生成，修订往返守卫用（dev-board#1939） |
| C5 | `revision-stress-tables.docx` | 嵌套表格；gridSpan / vMerge 合并单元格及合并格内嵌套表中的插入/删除；`gen-revision-stress.py` 生成（C5–C8 同） |
| C6 | `revision-stress-notes.docx` | 脚注、尾注内的插入/删除，以修订方式插入的脚注引用 |
| C7 | `revision-stress-headers.docx` | 默认页与首页页眉页脚内的修订，PAGE 域（含整体被修订插入的 PAGE 域） |
| C8 | `revision-stress-clauses.docx` | 三级编号条款，中英混排，数字与百分比修订（30%→35%、人民币 1,000,000→1,200,000 元、单个数位 10%→15%）、整段插入/删除 |
| C9 | `ml-ja-JP-sales.docx` / `ml-de-DE-liefervertrag.docx` / `ml-fr-FR-fourniture.docx` | 日/德/法合成商业合同（虚构当事人），各埋 4-5 个审查点，埋点与 contract-review 法域清单条目的对应见 `multilingual-review-points.json`；本地排版（全角「」、。/ „…“、ß、1.000,50 € / « »、不换行与窄不换行空格）供 LOWA 修订往返守卫做字符级修订断言；`gen-multilingual-contracts.py` 生成（dev-board#1957） |

手测步骤见 `docs/qa/1075-golden-path-checklist.md`。

生成方式：最小 OOXML（stdlib zip）；可用 Word/WPS/LOWA 打开后另存以丰富样式，但勿掺入客户数据。
