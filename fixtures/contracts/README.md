# fixtures/contracts — #1075 合成夹具

**禁止**放入真实客户、当事人姓名、案号、手机号或内部合同。

| ID | 文件 | 覆盖点 |
|---|---|---|
| C1 | `complex-table.docx` | 合并单元格表格 + 目标保密短语 |
| C2 | `with-revisions.docx` | 已有插入/删除修订 + 管辖法院锚点 |
| C3 | `zh-en-mixed.docx` | 中英混排保密/准据法条款 |
| C4 | `revision-roundtrip.docx` | 全类型修订（两位作者的插入/删除、嵌套删除、格式与段落属性修订、段落标记插入、移动、表格行与单元格修订、批注）；`gen-revision-roundtrip.py` 生成，修订往返守卫用（dev-board#1939） |
| C5 | `i18n/ja-supply.docx` + `ja-supply-redlined.docx` | 日语物品供给基本契约：条・項番号、金额/和历日期、植入 5 处瑕疵（支付期限矛盾、定义语漂移、赔偿上限自相矛盾、死引用、准据法与管辖不一致）及字符级红线；`i18n/generate_corpus.py` 生成（issue #1939） |
| C6 | `i18n/de-supply.docx` + `de-supply-redlined.docx` | 德语 Rahmenliefervertrag：§ 编号、德式数字格式（1.250.000,00 EUR）、植入 4 处瑕疵（付款期限矛盾、责任上限被逸失利益条款架空、仲裁与法院管辖并存、术语漂移+死引用）及字符级红线 |
| C7 | `i18n/fr-supply.docx` + `fr-supply-redlined.docx` | 法语 contrat-cadre de fourniture：Article 编号、法式金额（espace fine insécable）、植入 4 处瑕疵（付款条件矛盾、L. 441-10 法定记载缺失、Bruxelles 管辖+巴黎仲裁并存、术语漂移）及字符级红线 |

手测步骤见 `docs/qa/1075-golden-path-checklist.md`。

生成方式：最小 OOXML（stdlib zip）；可用 Word/WPS/LOWA 打开后另存以丰富样式，但勿掺入客户数据。
