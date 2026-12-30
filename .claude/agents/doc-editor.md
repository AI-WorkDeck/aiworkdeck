---
name: doc-editor
description: 文档编辑器（LOWA/zetaoffice）领域。任务涉及 LibreOffice WASM 引擎、编辑器启动/boot、字体/IME、保活池与 LRU、自动保存、.uno: 命令、zetajs 编组时，先读本文档再动代码。
---

# 文档编辑器（LOWA）领域地图

职责边界：编辑器内核与宿主集成。AI 发编辑指令的链路属 ai-doc-bridge 领域。引擎 = LibreOffice 24.2.8 自建 zh-CN 版（LO core 分支 distro/allotropia/zeta-24-2）。

## 先读哪份参考文件（索引与各文件的红线）

本文件只留每个任务都用得上的内容：zetajs 编组硬规则、自动保存、长命令与段落索引、通用地雷、验证。文件地图和单个功能的说明在 `.claude/agents/ref/doc-editor/` 下，**动手前先打开对应的那一份**（跨主题就开两三份，不必全读）。

- 别处写「见 doc-editor.md 某一节」而这里没有时，用小节名、命令名或卡号搜：`grep -rn "关键词" .claude/agents/ref/doc-editor/`。原「关键文件」与「已知地雷」两节按主题拆开了，参考文件里标「（节选）」的就是它们的一部分。
- **新功能的说明写进对应的参考文件**，不写进本文件；新增一条红线时，在下面那份文件的条目里用一句话点名。
- 参考文件不带 frontmatter（带 `name:` 会被当成 agent 加载）。本文件的大小由 `scripts/check-readme-links.mjs` 限制。

**启动与引擎**

- `boot-and-host.md`：启动链路、`host.js`、`LibreOfficeEditor.vue`、`librePool.js` 保活池与备胎、三种传输适配器、冷开首个模型、换屏缩放、交互卡顿根因、低内存预算。红线：前端访问壳只经 `services/host.js`；渲染层与代理一律用 IPC 回的实际 origin，不写死端口；活动文件与保存失败的实例不淘汰；不恢复 Chromium 后台节流或 `display:none`；`ui_ready` 只在首个模型真正成功后发出；缺 `bytes` 的 `load_document` 只更新署名，清场要用 `blank`；`.editors-grid` 必须常驻；网页编辑器探测分三态，「说不准」不缓存、不显示「没装」；改编辑器页的 canvas id 或引擎文件名要同步探测；编辑器页不许自己抢键盘，聚焦一律经 `zetaOfficeFocusGuard.js`。quickstart 浏览器编辑器的引擎没通过仓库内校验时 `/zetaoffice/*` 一律 404、只给预览，绝不加载未校验的引擎（dev-board#1940）。
- `engine-heap.md`：引擎 OOM、按堆高水位换引擎、崩溃后恢复与光标。红线：worker 自己建的 UNO 游标/区域用完必须 `releaseUno`（漏了约一分钟就能把引擎写崩）；不许为了记光标位置重建段落索引；整表读用 `sliced: true`，遇 `REVIEW_READ_SUPERSEDED` 保留旧数据重读；测试里强制 GC 只发给 `em-pthread_1`。
- `engine-build.md`：当前引擎基线与分平台版本、`lowa-build/`、资产下载、输入时钟与 Calc 标题补丁、r17 的 PPT 验收与回退。红线：换 r17 要等两个版本都已发布且独立应用复核通过才能合并；回退 r16 时四处 workflow 版本、下载说明与 `PRESERVATION_ENGINE=r16` 一起改；重编的引擎发布前启动冒烟至少 40 次；换引擎前后 `test:lowa-revision-roundtrip` 必须绿（说明在 `revision-view.md`）；Windows 与网页 demo 用 1 GB 版；`mega-build.sh` 必须带 `--with-wasm-module=calc writer impress`，漏了产物没有 Impress。
- `native-candidate.md`：`AWD_EDITOR_ENGINE=lok` 的原生候选、LOK 侧车、原生审阅与补全、原生 PDF。红线：选中原生后失败不得把写命令重放到另一引擎；未知身份按只读；返回字节前核对当前视口画面与坐标回执；替换修订列表后不得用旧证明；不用界面等待或自动重试掩盖竞争。

**打开、保存与文件**

- `loading-and-failures.md`：空白页、装载预算、`retryLoad`、失败分类、relay 自愈、探活、WebGL 检查、首次显示的菜单屏障、损坏文件。红线：webview 必须带 `backgroundThrottling=no`，非激活实例不许用 `v-show`；装载失败的编辑器不接 AI 命令，回 `EDITOR_LOAD_FAILED`（写进去会报成功却永不落盘）；启动中回 `EDITOR_BOOTING`，等待上限低于后端命令超时；`unresponsive` 只记日志不重启；备胎过继前先探活；诊断不新增出站请求。
- `saving.md`：保存提示、失败重试、保存序号围栏、改名/移动后的保存、关闭与放弃、回收站、只打开不写盘、检查点屏障、导出 PDF、Generator 元数据。红线：失败保留 `dirty`，不能跳过保存直接关；409/404、401/403、其他 4xx、装载失败等不自动重试；装载失败的空白文档不得覆盖真文件；旧序号回 `STALE_SAVE` 不写字节；`mustExist` 绝不在旧路径重建文件；只打开不许标脏写盘，Office 97 之前的格式只读；`uncertain` 上传不得当成已停止，回执丢失只有 `RECEIPT_NOT_FOUND` 才重发原字节；放弃后迟到的导出不得再上传；最终稿导出 PDF 后必须作废段落索引；打标异常退回原字节；worker 里不长期持有形状代理；只有 `settled:true` 才算干净；PPT / Excel 在导出的字节里读回最新输入才显示「已保存」；`final` 不论脏不脏都 settle 并带 `endTextEdit`；DOCX 导出字节先过 `docxSaveGuard.js`，不按名称后缀跳过、不移到上传之后，修复只限两类已验证结构；Excel 只有显式保存与 `final` 代用户提交单元格，自动保存不提交，可能弹框时不代按 Enter。
- `new-and-legacy-files.md`：随包新建模板、缺省字号、限制编辑写回、表格第一屏预览、带密码文件、旧格式。红线：后端 `new XWPFDocument()` 一律经 `DocxDefaults.apply`；存盘只写回原文件写过的缺省；文档保护元素逐字节写回（否则密码保护失效）；**加密失败整笔保存失败，绝不写明文**，加密文件不写预览缓存；带密码的旧格式只读；`submitPassword` 不能提前撤 `docLoadFailed`；预览画不准就不显示；装载组件一律走 `loadOfficeComponent`（首次导入前先写好两项设置）；带嵌入 Office 对象的文件按只读打开，不提供另存副本；宿主 `officeSaveFormat.js` 与 worker 同步。
- `original-retention.md`：首次保存前保留原件、导出丢内容时的 422 询问、草稿与恢复条、本机输入恢复（dev-board#2891）。红线：自动保存、后台重试、LRU 淘汰一律 `allowQuestion: false`，只显示等待条；存不进项目历史就退回单独保留原件，不禁止保存；原件不过期不淘汰，损坏的隔离不删除；输入恢复的文字只留本机，不上云、不给 AI、不写日志。
- `plain-text.md`：`PlainTextEditor.vue`、Markdown、计划审阅态。红线：版本退回或 AI 直改后必须走 `reloadPlainTextInstances(fileId)`，否则旧内容会被存回去；specs 用到的文件不 import `@codemirror/*`。

**输入与界面**

- `input-and-ime.md`：IME 覆盖层、Esc、控制键代收、拖选与滚轮、文字拖移、粘贴与剪贴板、批注结尾锚点、光标定位。红线：不派发 `.uno:Escape`（会退出全屏）；输入框用 `opacity: 0`，不用 `visibility`/`display` 藏；吞尾随 input 的闩不跨事件循环；提前确认不同时清 `composing` 与输入框；退格/删除先跨过批注结尾锚点，否则整条批注丢失；拖选中途不读选区端点；复制失败或截断不得继续剪切；迟到的光标回包不落位；点击校准只作最后兜底。
- `toolbar-and-chrome.md`：`EditorToolbar.vue`、藏原生菜单、弹层定位、标尺、主题配色、格式刷、修改未生效提示。红线：工具栏按钮只走 `ui_command` 白名单，不开放任意 `.uno:`；LO 原生对话框不挂进自建菜单；`hideElement()` 返回值不可信，用 `isElementVisible()` 复核；弹层必须 fixed；画布不再深色化；内层命令的 `{success:false}` 必须原样返回。
- `fonts.md`：系统字体、随包多语种字体、中文度量字体、字体框、样式框名字。红线：字体路由只认白名单 id，其余 404；度量字体的 name 表不得出现源字体名，OFL 与版权记录保留；`get_ui_state` 只读有界文字，不对整个选区 `getString`；不为显示去改导出的样式名。

**修订、审阅与 AI 写作**

- `revision-view.md`：修订显示三态、AI 命令守卫、最终稿里的编辑、撤销、修订处置、署名、批注底色与删除、审阅区宽度、修订往返守卫。**动任何写正文、读正文、导出或切视图的代码前都要读。** 红线：切换只走 `applyUserRevisionView` / `applyRevisionView`，显示与否只读 `ShowChanges`；后台路径不切用户的版面显示；写已有正文区间一律走 `writeRangeTracked`，新的选区编辑入口包 `acrossHiddenMark`，页边/气泡里会改文档的命令必须在内联里录（新的只读命令加进 `NOT_RECORDED_ACTIONS`），拒写时调用方必须检查返回值（否则别人的隐藏删除会丢）；最终稿里只删看得见的字；docx 导出必须是内联全部修订，绕开执行器客户端的新路径要自己去掉 `revisionsHiddenInSettings` 标记；包装函数先判 `isWriterDoc()`，不在非 Writer 上问 Writer 属性；守卫里不 `refresh()`、导出里必须 `refresh()`，还原视图后补一次正文读；守卫跳过条件与 `completionGuard()` 同步改；处置修订看条数变化，不信 dispatch 返回；插批注与建链接在 `RecordChanges` 关闭下做；署名不回落 username；打字路径不等审阅元数据、不逐键读几何；审阅区宽度只有两处可写；页边 / 气泡视图下录的修订处置，只能回到记录它的那种视图里撤销（否则引擎卡死丢稿），也不能把所有撤销一律切内联。
- `review-panel.md`：`ReviewPanel.vue`、计数与刷新、归并显示、当前位置接受/拒绝、版面检查、悬停卡。红线：读失败不许把计数清零；写入判定是「只读白名单之外一律算写入」；`selfAuthor` 与引擎署名同源，拿不到用户名的非 AI 作者一律 `other`；不同作者、不同类型绝不合并；最终稿里不处置看不见的删除，不调「接受全部」绕过命中问题；首开与 resize 不全量读修订；版面检查不自动运行，图片只在用户确认页数与用量后送出。
- `completion-and-ai-review.md`：自动补全、语义写作、AI 审校浮球与清单、右键查询、证据链接单击与拖放。红线：自动调用都在花用户的钱，停笔、间隔、正文哈希三道闸缺一不可，失败不原地重试；绝不替明确关过的人重新打开付费链路；禁止模型回退、换家重发；取正文必须带 `__agent: true`；`stale` / `selection-mismatch` / `readonly` 等错误不降级成普通插入；取消或关闭后的迟到结果不复活；定位禁用 `find_text_locations`；切项目或文档后丢弃旧结果；含义务、承诺或结论的分句必须逐字见于来源；标题带「合同」的报告仍按合同处理。

**表格、演示与命令**

- `calc-and-impress.md`：PPT 占位符、移页、版式、局部格式、交互状态、放映；Excel 排序、类型判定、日期；幻灯片与工作表导航。红线：排序走原生，不回到逐格写回（会移坏公式）；排序先拒受保护表、越界列与超过 5000 格；长数字串保文本；不用局部 `set_chrome` 唤醒派发；插入类操作一步可撤销；高频读取不改回 `activeImpressContext()`；表格先扩行列再设整表尺寸。
- `worker-commands.md`：`buildHouse` 样式画像、EvidenceLink 书签五个命令、`__ai_anchor_*` 与 `EVID_*` 的寿命、脚注、查找导航。红线：`EVID_*` 书签跟着文档存、`__ai_anchor_*` 是临时锚点，不可混用；重名书签会被静默改名；查找与定位只用 `find_navigate` / `goto_bookmark`，**不用 `find_text_locations`**（会往用户文档写书签并触发保存）；画像是 worker 级全局状态，测试末尾要 `reset`。
- `compare-and-merge.md`：桌面文本比对隔离、两份 DOCX 比对稿、隐藏实例借用与释放、大文档比对、三方合并原语。红线：署名只在同一条 worker 命令内有效，`build_merge_draft` / `merge_take_other` 不许拆成几条；对齐核对不放水，对不上就 `fail('align')`；派发原生比较前先藏 LayoutManager；接受与拒绝两侧都要能还原，复杂内容不能安全复制就明确失败；`borrowed` 实例不过继不清理，每流程只释放一次、按唯一 key 删；旧流程收尾不覆盖新流程。

## zetajs 编组硬规则（office_thread.js，PR#107）

- UNO 服务构造器首参必须是 component context（Desktop.create(context) 等）；结构体用值对象 `new css.beans.PropertyValue({Name,Value})`。
- dispatch 的 args sequence 必须是**纯 Array**（不能 typed array）。
- sequence<byte> 有符号且只收 Array：load_document 字节要 `Array.from(new Int8Array(...))`；省略 `_default` 目标帧会让 zetajs 把字节序列当 context。
- export 走 XOutputStream.writeBytes 取回（Int8Array 视图）；**不能** storeToURL 到 MEMFS 再 FS.readFile（pthread 代理 ENOENT）。
- worker 内 `Module.zetajs` 才是 UNO 桥；主线程 resolve 的是 thread port。
- **typedef 成员的 struct**（BorderLine2.Color=util.Color 等）依赖 vendored zeta.js 里补的 TYPEDEF 解析分支（对齐上游语义）；升级 zeta.js 时确认该分支仍在，否则 TableBorder2 双向编组回退到 "bad type description"。
- **枚举型属性读回可能是裸 short**（ParaAdjust 实锤）：与 css.* 枚举成员比较必须走 `enumEq`/`unoEnumVal`（office_thread.js），恒等比较会"set 成功读回不等"。
- **short 型属性（VertOrient/OutlineLevel）set 必须传 `shortAny()`**（带类型 Any）：裸 number 编组成 long，严格 setter（>>= sal_Int16）拒绝且常被 try 吞掉。
- **表后定位不能用 `table.getAnchor().getEnd()`**——会落进 A1 单元格（后续内容写进表格里）；用 `cursorToParagraphAfterTable()`（按表名在正文枚举定位）。
- **往视图光标写字必须用 `vc.getText()`，不是 `xModel.getText()`**（dev-board#627，真机实证）：正文 XText 只接受属于自己的区间，光标在**表格单元格**（或页眉/脚注等别的 story）里时 `xModel.getText().insertString(vc,…)` 抛 `RuntimeException`——IME 提交（`insert_at_cursor`）、粘贴（`replace_selection`）、回车（`insert_paragraph`）整条静默失败，用户看到的就是「表格里打不进字」。与删除路径、修订显示方式都无关（不删直接打也一样失败），删除只是撞上它的场景：页边/气泡视图把删掉的字藏起来，单元格于是看着全空。`insertInlineStyled` 一直用 `vc.getText()`，所以带 markdown 标记的插入在单元格里反而是好的——新增写光标的原语照它的写法。**同族已修**：`anchorBookmark()` 也曾用 `xModel.getText().insertTextContent` 给任意 range 插锚点书签，单元格区间上同样抛 RuntimeException（异常被 `find_text_locations` 的 catch 吞掉 → `anchorId: null`），AI 的 `set_selection` / `replace_at_position` 于是在表格里一律回「anchor not found」；已改成 `range.getText().insertTextContent(...)`（`bookmark_selection` 本来就是这么写的，从未受影响）。**判据是「往谁的 range 写」**：`xModel.getText()` 用来枚举正文（`buildParaIndex` / `get_outline` / `applyHouseToDocument`）或当 `XTextRangeCompare` 比较基准（`paraKeyOf` / `headingChainOf`，跨 story 抛异常是已接受的 -1 语义）都是合法的；`removeTextContent` 本引擎实测容得下别的 story 的书签（`clear_anchors` 用正文 XText 照样摘得掉单元格锚点，`table-retype.mjs` 锚点组守着），只有**插入/写入**必须换成区间自己的 XText。
- **单元格里读选区别信 `vc.getString()`**（dev-board#2268，真机实证）：选区落在**一个表格单元格**里时，视图光标 `getString()` 回 `''`，控制器选区（`ctrl.getSelection()`，`selectionRange()`）才读得到选中的字。按 `vc.getString()` 判「有没有选区」的命令在单元格里会以为没选：AI `delete_selection` 回「nothing selected」，`replace_selection`/粘贴只插入不删选区。现在两者经 `cellTextSelection(vc)` 取单元格内的选区区间再删/改；正文与跨单元格选区仍走视图光标。新增按选区干活的命令照此写。回归：`tests/lowa-e2e/table-cell-hidden-deletions.mjs` 的 `clean-delete_selection`/`clean-replace_selection` 行。
- **选中多个单元格后打字/粘贴/删除照 Word 办**（dev-board#2298）：选区是一组单元格（`tableCellSelection()` 非空）时，`typeOverSelection`、`replace_selection`、`delete_selection` 先走 `editSelectedCells(text, title)`：在一个撤销组里派发引擎自己的 `.uno:Delete`（只清选中的格，修订开着时记成修订；合并/拆分格尚未实测），光标回到左上第一格再插入新字。一次 Cmd+Z 全部找回。回执的 `deletedText` 按行 `\t`/`\n` 拼各格**显示的**字（`shownString`，不含别人的隐藏删除）。同一 PR 里 `replace_selection` 的删+插在所有视图都包进一个撤销组（dev-board#2251，原先只有最终稿）。回归：`table-cell-hidden-deletions.mjs` 的 `grid-*` 行（2×3 表，四种视图，每行恰好一次撤销）。
- **Tab 在表格里是跳格，不是制表符**（#627 的次生问题）：覆盖层此前无条件 `insert_at_cursor('\t')`，在单元格里正因上一条抛异常而静默失败——「Tab 没反应」把它一直掩护着；`vc.getText()` 修完之后同一条分支会真把制表符插进单元格（修订态下还多记一条修订）。现在覆盖层只转发一条 `tab_key {shift}`（已入 `EDITOR_ACTIONS`，宿主发起非 AI 管线），**判定放在 worker**——光标属于哪个 story 只有引擎知道：`vc.getPropertyValue('Cell')` 非空就派发 `.uno:JumpToNextCell` / `.uno:JumpToPrevCell`（2026-09-14 真机实证，24.2.8-zhcn-r5 上两个槽都生效，A1→B1→A2 与反向逐格对得上，**不是哑弹**；末格 Tab 引擎自己新增一行，与 Writer 一致，白拿的），否则走原来的 `insertTextAtCursor(vc, '\t')`。正文里 Tab 与 Shift+Tab 都仍插制表符（改造前就是这样，别顺手把 Shift+Tab 改成别的）。补全菜单打开时 `onAssistanceKey` 先接管 Tab，这条在它之后。

## 自动保存（LibreOfficeEditor.vue）

**版本操作忙时的保存重试（dev-board#1472/#1474）**：上传仅在 HTTP 423 且响应同时为 `code:-1`、`reason:VERSION_BUSY`、`writeState:not_started` 时，视为本次正文尚未发布。保留 dirty、失败状态和手动「重试保存」入口，显示版本忙提示；只将本次保存 lease 结束为安全，不清除更早未知上传留下的检查点屏障。网络错误、5xx、其他 423 和进入发布后的异常仍属结果未知。提示按文件/项目/保存代次失效；不得据此自动重载或恢复快照。回归在 `libre-save-recovery.test.mjs`。

触发链：worker modified → 节流 → onDocModified 置 dirty → scheduleAutoSave（延迟 max(200, min(2500, 15000-脏龄))）→ autoSave：**命令在飞（_cmdBusy>0）或距上次命令<1.5s 且脏龄<60s 时让路 2s 重试**（防 export 冻结 Qt 事件循环，PR#182）→ saveDocument → export_document → 整文件 multipart POST /api/files/{id}/upload。失败保持 dirty、停掉防抖排程；安全的失败类别按退避自动重试（见「保存失败与关闭」B7 条），其余只用「重试保存」入口恢复；不能再定时堆积引擎导出。flushSave 在 tab 关闭（~:5051）与 LRU 淘汰前 await。

**本地服务恢复与保存（dev-board#1219）**：底栏 `BackendHealthStatus.vue` 消费 `host.backend.getHealth/onHealthChanged` 的真实快照；无API的旧壳不显示，failed且owned才允许通过既有restart手动恢复。非本壳的 `external-backend` 指引检查启动服务的应用；`startup-failed` 指引重开应用；只有健康端点明确404且wizard能识别旧服务时才用 `external-health-unverified`（degraded），提示旧版服务无法检查健康，不能显示正常或接管重启。订阅先于初始读取，事件到达后迟到的getHealth不能倒退状态，组件销毁即退订。服务健康不等于文稿已保存，恢复提示明确要求重试未保存文稿，绝不自动重载页面/编辑器。LOWA仅对 `uploadBytes` 的网络/超时/5xx标记本次上传失败，恢复后在既有保存失败行提示「服务已恢复，文稿尚未保存，请重试保存」；引擎导出、取消、404/409/权限错误不使用此提示。上传开始时捕获恢复序号，因此健康事件早于旧XHR失败也能识别；文件身份、重载/放弃换代、销毁均使旧提示失效。**恢复即自动补存（B7 起）**：服务由 degraded/restarting/failed 回到 healthy 且 `backendSaveRetryReady()` 成立时，`onBackendHealth` 调 `autoRetrySave()`。以前不敢补存，是因为结果不明的旧上传可能稍后落地、盖掉新稿；现在每笔上传带 `saveSession/saveSeq`，后端在内容锁内拒绝同一会话里更旧的序号（409 STALE_SAVE、不写盘），补存导出的又是当前文档、序号更大，所以旧稿迟到也不会覆盖它。健康检测本身仍不代表文稿已保存：补存走既有 `autoRetrySave` 闸门（放弃、检查点失效/待重载、重载中、装载失败、只能手动的失败类别都不补存），检查点屏障的 uncertain 记账也不因此清除；失败事件晚于恢复事件时没有新事件可等，由退避第一档（5s）补存。回归见 `tests/project-home/backend-health-status.test.mjs` 与 `libre-save-recovery.test.mjs`（健康事件排序、订阅清理、手动重启防重、失败来源、恢复先后及旧上下文失效）；Chrome注入快照仅验证UI接线，不等于真实后端崩溃恢复或真实LOWA落盘验收。

**保存的引擎快照边界（dev-board#1474）**：宿主排入 `export_document` 时，前一次 IME 写入可能还在 office 队列里。仅在排队时清 dirty 会把随后到达、实际已包含在导出中的 modified 误算成新输入，出现上传成功但关闭被阻止。`autoSave`/`flushSave` 给本次导出附递增 `saveSnapshotId`；worker 真正开始同步导出前按同一消息通道发 `save-snapshot`，宿主核对活动保存编号、文件/项目、保存上下文与检查点代次后只消费一次。导出之后的 modified 仍留脏；页面中继收到快照时重置 500 ms 修改节流，避免刚导出后的新输入被漏报。普通下载导出不确认自动保存；旧引擎无此消息时保留原有保守行为。失败/超时恢复 dirty，旧回调不能清掉新文档。回归：`lowa-unit/save-snapshot`、`project-home/libre-save-recovery`（真实正常负载复测另记，单测不替代落盘验收）。

**后端就地改了文件后重载活动实例**：`reloadFromBackend()`（版本退回 / 检查点恢复 / AI 直接改文件都该走它）。组件的 `watch file` **只认 null→文档**（备胎过继，PR#220），文档→文档换内容一概不触发，模板 key 也只含 `file.id`——改 `wpsFileId` 不会让正在显示的实例重新加载，必须显式调这个方法。它按序：取消 `_saveTimer` + 清 `dirty` → 等在途 `saving` 结束 → 清 `_bytesPromise`（预取的是旧字节）→ `loadDocument()` 就地 `load_document` 换文档 → 再清一次脏（retarget 里设 `RecordChanges` 会触发一次 modified）。失败则置 `docLoadFailed`（画布上还是旧内容，保存闸必须落下）。`loadDocument()` 返回 `true`=真换了文档、`false`=后端 0 字节（新建文件，保留空白 boot 文档）。宿主侧入口 `librePool.js` 的 `reloadActiveLibreInstances(fileId)`（只刷 `activeFileId` 命中**且 `inst.file.id` 相符**的实例——空白备胎不注册 `_libreRefs`，这条是硬判据）。**不能用 `closeFile`/淘汰活动实例代替**——那会 `flushSave` 把旧字节写回。

**重载之后必须把 LO 原生 chrome 再藏一次**（v0.44.1 真机反馈 B5）：`load_document` 会把藏好的菜单栏 / 工具栏 / 状态栏 / 标尺**重新拉出来**（同一条实证见 ref/doc-editor/compare-and-merge.md「三方合并的引擎原语」里 `hideNativeChrome` 那段），而藏它的唯一地方是 `EditorToolbar.bootstrap()` 末尾的 `applyChrome(true)`，那条只挂在 `watch executor`（immediate）上——**就地重载换的是同一个 executor 手里的文档，executor 没变、bootstrap 不会再跑**。表现：在稿上编辑 → 「回到主线工作」触发自动重载，编辑区顶上冒出整条「文件 编辑 视图 插入 …」和标尺，关掉标签重开才恢复。修法是 `reloadFromBackend()` 成功换完文档后调 `$refs.toolbar.reapplyChrome()`（落的是**当前**开关状态，不是一律藏起来——设置里留着把 LO chrome 放出来的逃生开关，律师自己开的那一套不该被一次重载摁回去）；取不到工具栏（非 Writer / boot 期间）就什么都不做，且整段 try 住——藏不成顶多多一条菜单栏，绝不能让它把重载本身弄失败。**今后任何新的「换文档但不换 executor」的路径都要补这一刀。** 护栏 `frontend/tests/version-history/reloadChrome.test.mjs`（含「必须排在 load_document 之后」的顺序断言）；真引擎那一半（`load_document` 之后 `isVisible` 读回 true）仍只有真机/lowa-e2e 能验。

**非活动实例的重载靠「卸载 + 下次激活重挂载」，而卸载必须清两个注册表**：入口是 `librePool.unloadInactiveLibreInstances(fileId)`——`libreLruKeys`（常规池）与 `libreSpares`（过继备胎）**都要清**。只摘 LRU 键的话过继备胎那个实例压根不卸载（`leftLibreFiles` 会把「有备胎顶着」的文件整个排除掉），端着的还是改前的字节；而左窗格首开的那份文档一定是过继来的备胎。详情与真机表现见 ref/version-control/reload-open-files.md 地雷 #56。

**重载撞上引擎仍在 boot**（含只读预览接力期）：`reloadFromBackend()` 不能只是跳过——预取的旧字节还排在 `finishDocLoad` 后面，装进来再 autosave 就把退回撤销了。此时置 `_reloadPending` 并返回 `true`（延后而非失败），`finishDocLoad` 发完 `ready` 立刻补一次真重载。只读预览体本身无害（无任何保存路径），有害的是它背后那份陈字节。

守卫（防空文档覆盖，PR#194）：`docLoadFailed` 闸——load 失败或"元数据非空却下载 0 字节"（fileSize>0 而 bytes 空）时置位，此后 onDocModified 与 saveDocument 一律拒绝；fileSize==0 才当新建空白。**该编辑器存/取走整文件 XHR，不含分片上传**。

## 长命令的分批 / 进度 / 取消与段落索引（dev-board#108，PR 见 perf/worker-batching-big-doc）

- **切标签后先等 `active-ack`，再把键盘交给编辑器**（dev-board#3089，`LibreOfficeEditor.vue` + `editorInputHandoff.js`）：编辑器页卡住时，恢复后先处理排队的键、后处理 `set-active`，提前交焦点会让这些键被静默拦掉。所以：①没收到本次 epoch 的回执就不交焦点，键由主页面替收，`set-active` 按 120/400/1000/2000 ms、之后每 4 s 重发；②键等满 5 s（`HANDOFF_WAIT_MS`）没有回执就提示「没写进去」并作废，不迟到补打，恢复后可继续打字；③每条重发的 `set-active` 都会各回一次 `active-ack`，补打进行中（`isReplaying()`）不得再走一次交接，否则焦点给到仍 `inert` 的框体又落回主页面，后面的键全丢。替收的连续文字合成一次 `insert_at_cursor{replaceSelection:true}`，一次撤销即去掉、落在原光标处。只有 Word 补打；Excel / PPT 提示重新输入；PDF 不走这条路径。替收的键不经过系统输入法，拼音会按原样字母进文件。
- **编辑器卡住时，以「点击发生的时间」作激活时间；投键前先激活引擎窗口**（dev-board#3089 / #3109）：①卡住的页恢复后才处理点击，恢复点（`pointerdown`、`recoverFromCanvasClick`）若用处理那一刻当激活时间，点击之后真实按下的键会被当成切换前的旧键拦掉，所以传事件自己的墙钟；②页面从没得到过焦点时，引擎的容器窗口 `isActive()` 为 false，`postNativeKeys` 投的键全被吞却报成功（脚本打开的 Excel / PPT），所以先 `toFront()` + `processEventsToIdle()`（约 10 ms，只需一次；放映中、引擎对话框在前时不动）；③投完可打印字后引擎明确说没在编辑（点了 PPT 空白处、受保护单元格）就回 `INPUT_NOT_TAKEN`，宿主提示写出丢了哪些字，且 10 秒内不被后续成功的输入清掉；④点工具栏后键盘停在宿主页，由 `EditorToolbar` 根节点的捕获 click 统一发 `return-focus`（菜单等关闭后再发，查找框、字体面板、输入框不还），新加按钮不用各自处理。
- **office 线程是单事件循环**，一条 20s 的命令会把自动保存的 export、IME 的 ui_command 全排队。`find_replace`（全部替换走引擎原生 `replaceAll` 一次完成；只替首处 / 纯插入型回退到逐命中路径，命中 > 50 时按 30 一批）与 `apply_house_style`（500 个顶层元素一批）现在是 **async 原语**：批间 `batchBreak()` 发 `progress`、`await` 一个宏任务、查 cancel、重设修订作者（批间别的命令可能把作者切成用户名）。`execCommand` 对返回 Promise 的原语等它结束再 post result，同步原语路径不变。新增分批原语照 `batchBreak(p, done, total)` 的口径写，**批间允许别的命令插进来**（含写命令），别在批间持有跨批失效的 UNO 对象假设。
- **进度链路**：worker `post('progress', {reqId, done, total})` → `libreofficeExecutorClient` `cmd:'progress'`（按 pending reqId 回调 `callOpts.onProgress`，也给全局 `opts.onProgress(reqId, p)`）→ `serveExecutor` 转成 relay `type:'progress'`（reqId 换成宿主那一侧的）→ `createRelayExecutor({onProgress})` → `LibreOfficeEditor.vue` `$emit('command-progress', {reqId, done, total})`。`apply_house_style` 的 `total` = 正文段数（走 paraIndex）+ 表数，`done` 是已处理顶层元素数；取消时批间那帧已报过同一个 done，结束不再补帧。宿主侧 `project-overview.vue` `onEditorCommandProgress` 用 toast 显示「处理中 x/y」（AI 过程卡没有工具内进度位，先降级）。
- **取消**：宿主 `executeCommand('cancel', {reqId})`，reqId 取自 progress；`serveExecutor` 用 inflight 表把宿主 reqId 换成 worker reqId。协作式：只置位 `CANCELLED[reqId]`，命令在下一个批间检查点停下，返回 `{success:true, cancelled:true, done}`（`apply_house_style` 同时 `truncated:true`；正常完成永远带 `truncated:false`）。
- **分级超时三处同表**（改一处同步另两处）：`libreofficeExecutorClient.js` / `zetaOfficeRelay.js` 的 `ACTION_BUDGET_MS`（load/export 180s；find_replace / apply_house_style / apply_style_profile / resolve_all_revisions / resolve_revisions / insert_table / replace_at_position 120s）与后端 `EditorBridgeService.ACTION_TIMEOUT_SECONDS`（默认 30s）。
- **原生列表编号读取**（dev-board#1176）：`get_document_text` 的每段、`get_paragraph`、`get_review_context` 共用 `paragraphNumberingOf`，新增 `numbering={available,label,listId,level,hasLabel}`。分别读 UNO `ListLabelString` / `ListId` / `NumberingLevel` / `NumberingIsNumber`，不遍历 `NumberingRules`。四项成功且类型有效才 `available:true`；失败是 `available:false` + 其余全 `null`，不能当作无列表。`level` 为 0 基；`hasLabel` 只表示有标签，不表示数字型。r5 实测：普通段 `label/listId` 均空、`level:0,hasLabel:false`；数字列表 `label:"1."` 且 `listId` 非空；bullet 的 `label` **为空**但 `listId` 非空且 `hasLabel:true`。显示标签始终与 `text` 分开，不拼进正文，不改变段号、UTF-16 偏移或编辑锚点；列表 ID 只用于当前快照内分组，不是跨重载稳定 ID。单测 `node --test tests/lowa-unit/paragraph-numbering.test.mjs`；真引擎 `node tests/lowa-e2e/paragraph-numbering.mjs`（可用 `LOWA_ENGINE_DIR` / `LOWA_FONT_DIR` 指向外置资产），仅用合成文档核验三个接口、正文双序号、bullet、光标/撤销/dirty 状态与 DOCX 重开。
- **段落索引缓存** `paraIndex`（`buildParaIndex` 一次枚举存每段 XTextRange）：`get_document_text` / `get_paragraph` / `modify_paragraph` / `select_paragraph` / `eachParagraph` 全走它，150 页二次读从 2s 降到毫秒级。失效：modified 监听器（主闸）、`verifySnapshot()`、undo/redo、索引绑定 `xModel` 引用（换文档自然重建）。`withParaIndex(fn)` 里 **fn 只许读**——段落对象失效抛异常时会重建再调一次；写原语先 `paraAt(idx)` 拿段落再在外面改。
- **地雷（dev-board#2126）**：稿子里有整段（连段落标记）修订删除时，AI 最终文本守卫（`runAgentCommandInMarginView`）切隐藏修订再切回、故意不 `refresh()`，之后那一段的段落对象读出来是空串，**重新枚举拿到的也是同一个坏对象**（不只是暂存索引的问题）。守卫在这种稿子上记 `inlineReflowOwed`，下一次在内联视图 `buildParaIndex` 前重排一次（不动视口）；没人读内联就不排。别把重排挪回守卫里——那是 35/180ms 节拍的常态路径。回归 `npm run test:lowa-agent-read-inline`、`npm run test:lowa-word-review`（两者都在 CI 真引擎任务里）。
- **大文档基线组** `npm run test:lowa-big`（`tests/lowa-e2e/big-doc.mjs`，夹具 `fixtures/gen-big-doc.py` 生成到 `$TMPDIR`）：150 页 / 30 表 / 20 图，六项硬阈三次中位数；改 worker 的全文路径后必跑，数字表在 `tests/lowa-e2e/README.md`。
- **排版广播不等于编辑（dev-board#2131）**：Writer 在空闲排版（跳转后排远处页面、窗口改尺寸）时也广播 `modified`，正文没变、`isModified()` 仍是 false。原监听器只在「没有命令在途」时按正文比对保留索引，读命令在途（`get_review_layout` 等）或还没建索引时一律作废 → `reviewRevision` 无故前进 → 修订面板接受/拒绝、行内补全报「文档已变化」，CI 的 word-review 也因此随机红（6 vs 4）。现在：在途全是 `READ_ONLY_ACTIONS` 白名单里的读命令（或没有命令）时，未修改即保留，已修改再比对正文；写命令/名单外命令在途照旧立即作废；导出与视图切换先返回。`INFLIGHT[reqId]` 存命令名。加白名单前确认该命令不写模型。回归：`word-review.mjs` 改窗口尺寸的排版广播断言（主干 worker 上 8≠6）。注意 open-not-dirty / big-doc / edit-after-save / sheet-image / run.mjs 按 `if (modifiedNow) post('modified');` 这一行打桩计数，改这行要同步改它们。
- **写入慢的真根因是 JS 实现的 XModifyListener**（2026-08-22 探针实证）：只要装着它，引擎每条文档写入（一条 `setPropertyValue` / `setString`）都回调进 JS 一次，一次约 35ms，与回调体做什么无关（空函数体同样 35ms）；摘掉后同一条写入 0.1ms，读操作（getString/getPropertyValue）本来就只要 0.06ms。与 RecordChanges 开关、`lockControllers`、undo 都无关。所以 **批量写命令必须包在 `lockModel()/unlockModel()` 里**——它除了锁控制器还会 `suspendModifyListener()`（摘下监听器，结束装回并补发一次 `modified`）。**两者都是深度计数**：`batchBreak` 取消返回前已解过一次锁，调用方的 `finally { unlockModel() }` 再解一次不会让 `removeActionLock/unlockControllers` 下溢（下溢会让 `hasControllersLocked()` 余生恒 true，PR#554 复核抓到）。`cancel` 只对 `INFLIGHT` 里的 reqId 置位，已结束的返回 `stale:true` 不留 `CANCELLED` 痕迹；lowa-e2e 组 28 断言取消后锁平衡、文档可编辑、`modified` 仍触发；`resolve_all_revisions` 只摘监听器不锁控制器（派发走视图）。`applyHouseChar/applyHousePara` 同时改成 `setPropertyValues` 批写，对象不支持或被拒时自动退回逐个写。
- **find_replace 全部替换走原生 `XReplaceable.replaceAll`**（`nativeTrackedReplaceAll`）：150 命中 0.16s（逐命中 15-20s），RecordChanges 开着时同样每命中一条删除+一条插入修订。为保住 PR#188 的字符级颗粒度，先掐掉 findText/replaceText 的公共前后缀，用正则 `(?<=前缀)中段(?=后缀)` 只替差异中段（替换串里 `\ & $` 要转义，`replaceEscape`）。**引擎不接受零宽匹配**：纯插入型（验收后→验收合格后）回退逐命中路径，进度/取消只在该路径出现。

## 已知地雷

- **宿主弹窗挡不住键盘，焦点会 Tab 进编辑器 webview（dev-board#883，S1）**：自绘弹窗（.awd-mask / .awd-dialog-mask …）只有 fixed 遮罩没有焦点圈，按钮多是 <view>（不可聚焦），Tab 沿宿主文档顺序落到 <webview>/<iframe>，字带修订写进背景文档并被自动保存。公共层修在 `utils/modalFocusGuard.js`（App.vue onLaunch 装一次）：只认几何——可见框体被一个 position:fixed 的层五点全盖住，就把 Tab 圈在那一层、把闯进框体的焦点拉回、弹窗在打字中弹出时把焦点拉出框体并在关闭后还回。监听挂 document 捕获段，AwdDialog（window 捕获段自带焦点圈）先处理即让路。客体侧 `zetaOfficeImeOverlay` 在窗口拿回焦点且页内无焦点时把键盘交给覆盖层（否则还回框体后打字无处可去）。**别改成隐藏 webview**（#539/#503）。回归 `npm run test:lowa-modal-keyboard`（真引擎 iframe 壳，Electron webview 未覆盖）+ `tests/lowa-unit/modalFocusGuardWiring.test.mjs`。
- **编辑器页不许自己抢键盘（dev-board#2750）**：文档装载时引擎会聚焦 `qtcanvas`，IME 覆盖层挂载时会聚焦自己的输入框；嵌在 iframe / webview 里，这会把光标从宿主的对话框里拽走，用户接着打的字全进了文档。`zetaOfficeFocusGuard.js` 在 `editor-main.js` 启动前包住客体页的 `HTMLElement.prototype.focus`：客体页没有键盘焦点时一律不聚焦，宿主发 `focus-editor` 时经 `allow()` 放行；跳过的聚焦由覆盖层的 `onWindowFocus` 补上。宿主那边，开好后要不要把光标交给文档由 `focusEditorIfSafe` 决定（用户正在输入框里就不交）。Word / Excel / PPT 共用这一页；PDF 不走它。回归 `tests/lowa-unit/focusGuard.test.mjs`。
- **新建文档（后端 0 字节）也要下发署名（dev-board#881）**：worker 的 humanAuthor 只由 load_document 设置，`loadDocument()` 的空字节分支原来一条命令都不发，新建文档里用户的修订全署「未知作者」、面板「我 0」。现在该分支补一条不带 bytes 的 `load_document {authorName}`。回归 `tests/project-home/libre-redline-author.test.mjs` + redline-author.mjs 组 5。
- boot 三地雷勿回退（canvas 必须 id=qtcanvas 且禁 border/padding；COOP/COEP 缺失 SharedArrayBuffer 不可用；locale shim）。
- **lo-relay 的非命令消息**（客体页 → 宿主：`open-url` / `modified` / `selection` / `evidence-drop` / `boot-log` / `cursor-context` / `semantic-writing-state`；宿主 → 客体页：`insight-sub` / `semantic-writing-panel`）。**有据续写那一对（dev-board#748）**：面板本体仍在客体页（`semanticWritingPanel.js`，要跟着正文光标与选区走），但画布右上角那颗固定的启动按钮已撤掉——唯一入口是 `EditorToolbar.vue` 里的「有据续写」（`editor.toolbar.semanticWriting*`）。客体按 `!session || !writable` 算出可用态后用 `semantic-writing-state {available, open}` 回报，宿主 `LibreOfficeEditor` 的 `semanticWritingAvailable/Open` 只认这条（**不本地乐观翻**，否则客体里的「关闭」/Esc 与按下态会漂）；宿主点按钮只发 `semantic-writing-panel {open}`。面板关着时根节点 `root.hidden` 整个 display:none，画布上不占像素也不截点击。换文档（`initWritingAssistance`）宿主先把两个位复位，等客体重新上报。回归 `tests/completion/semantic-panel.test.mjs` 与 `semantic-toolbar.test.mjs`。`cursor-context` / `insight-sub` 是「依据」窗格的正文联动（dev-board#182，契约在 doc-insight.md 的「前端」一节）：**默认关闭**，宿主 `LibreOfficeEditor` 的 `insightSubscribed` prop 置位才下发订阅，客体页此前一次 `get_cursor_context` 都不打。宿主下行走 `this._transportSend`（relay executor 只发命令，非命令消息要自己送），`ready` 时补发一次——webview 重建/换文档后客体页状态是全新的。
- **宿主事件订阅必须在建元素时就挂，不能推迟到 dom-ready**（`LibreOfficeEditor.subscribeHostEvents`，与命令通道 `wireExecutor` 分开）：`boot-log` 从引擎启动第一刻就在发，`modified` 是自动保存的唯一触发信号——晚挂一步就丢开头的消息，丢 `modified` 等于用户的编辑不落盘。命令通道则相反，webview 必须等 dom-ready（此前 send 无处可去）。
- **宿主一改 `<webview>` 元素的尺寸，编辑区就整块黑一帧**（dev-board#503，真 Electron + 真引擎探针实测）：Electron 客体（guest）有自己的合成面，新尺寸的那一帧到达之前，父合成器把整块客体区域画成**黑色**。10 次开关 36px 的查找栏，132 帧里 8~11 帧带黑带，最黑一帧是「工具栏以下 733 CSS px 全黑」。**给 `.libre-host` 或 `<webview>` 元素铺 `--awd-canvas` 底色拦不住**——客体面盖在它上面，实测带底色那一组照样 11/132（所以别再往那个方向修）。唯一有效的是**不改 webview 尺寸**：会随开关出现的行（查找栏这类）一律做成绝对定位浮层，同款钉法见 EvidenceStaleBar 与状态胶囊；改成浮层后同样 10 次开关 0 帧。浮层压在 webview 上是可靠的（探针里截图确认），域文档里「webview 是独立合成层，浮层压上去不可靠」那句只针对**并排挤宽的审阅面板**那种整块布局，不针对细条浮层。
- **iframe 容器不能加 sandbox**：沙箱会掐掉 SharedArrayBuffer 与 Worker，引擎起不来；跨源隔离靠站点级 COOP/COEP，不是 iframe 属性。
- iframe 传输的订阅挂在 `window` 上，不随元素移除消失——`beforeUnmount` 必须显式退订（`_eventUnsub`），否则关一个文档漏一个监听器，且已销毁实例的 `onDocModified` 还会被触发。
- 引擎仅 Writer+Calc 实锤（PR#165），别承诺 Impress。
- 删除键/快捷键必须走 `.uno:` 调度（覆盖层吞键+修订模式手工删卡死教训，PR#164/166）。
- `npm run build:zetaoffice` 会清空 dist 并删掉已 fetch 的引擎——本地反复跑 e2e 用 `LOWA_ENGINE_DIR` 规避，或从兄弟 worktree 复制引擎（CDN 挂时的配方）。
- e2e 探针换文档（`debug_fresh_document`）要跟着生产 retarget 做 `showDeletionsInMargin()`，否则后续断言跑在行内语义下；组 18 还需 `{visible:true}`（批注删除依赖注释窗口）。
- webview/uni 存储格式坑与宿主侧 e2e 配方见 lowa-keepalive 记录（PR#159）。
- **预热备胎是同一个 LibreOfficeEditor 组件（file=null）**：任何在组件树/DOM 里"找编辑器实例"的探针（如 desktop-e2e FIND_EDITOR）必须过滤 `file` 非空，否则命令打在隐藏空白备胎上、样样"成功"但真文档纹丝不动。备胎未激活用 visibility 隐藏（绝对定位占位），不能改 display:none——引擎要在有尺寸画布里 boot。

## 验证

- 装载失败分类 / relay 超时自愈判据 / 探活预算：`cd frontend && npm run test:lowa-unit`（node --test，不需要引擎；`tests/lowa-unit/editorLoadFailure.test.mjs`）。
- Esc / 原生 chrome 回归：`npm run test:lowa-escape-chrome`（真引擎，`tests/lowa-e2e/escape-chrome.mjs`）——Esc 之后顶层窗口仍与画布同尺寸、Esc 仍取消选区、光标进表格单元格不冒 `tableobjectbar`、画布聚焦时 Backspace 恰好删一个字（防「引擎也在处理 DOM 按键」的双改）。候选可见时的键盘归属由 `npm run test:completion` 里的 `tests/completion/key-routing.test.mjs` 守（jsdom，真覆盖层 + 真补全模块）。
- 核心回归：`cd frontend && npm run test:lowa-e2e`（真引擎 puppeteer-core 无头，35 组人机模拟，2026-09-22 基线 588 步（组 35「锚点错位」12 步，见上「EvidenceLink 书签原语」末的 `__ai_anchor_*` 寿命一节）——组 34 是三方合并那一组，`build_merge_draft` / `merge_take_other` / `sheet_get_active_cell` / `slide_get_current`，夹具由 `tests/lowa-e2e/fixtures/merge/gen.mjs` 现造；前置 `npm run build:zetaoffice` + `node ../desktop/scripts/fetch-lowa-assets.js` 或设 LOWA_ENGINE_DIR）。
- 修订视图三态的接线契约（白名单 / 三态命令序列 / 换文档复位）：`npm run test:revision-view`（node --test，不需要引擎）。
- 修订署名（空 authorName → 引擎兜底「未知作者」/ 只改署名不动文档 / `__agent` 同命令切换）：`npm run test:lowa-redline-author`（真引擎无头，`tests/lowa-e2e/redline-author.mjs`）。
- 滚动稳定性（dev-board#604）：`npm run test:lowa-scroll`（真引擎，`tests/lowa-e2e/scroll-stability.mjs`）。真滚轮滚到第三页后逐条打只读命令（`get_review_context` / `get_completion_context` / `__agent` 读取 / 客体页自发的 180ms 刷新），断言 `get_review_layout().view.top` 一动不动；每步前先断言视口确实已离开文首，防空断言。同一组后半段管**横向**稳定性（dev-board#725）：光标放进带 `<w:del>` 的段落，40 次只读取上下文后 `view.caretX` 必须一个值都不变，再逐字键入 3 次核对「打完字紧接着读」不把光标拽走；末尾把修订全接受，复核无修订文档整段跳过守卫后语义与光标都照旧。防空断言：先断言该段内联正文里真看得见被删的旧字。
- 审阅装订线宽度不抖（dev-board#725）：`npm run test:lowa-review-gutter`（真引擎，`tests/lowa-e2e/review-gutter.mjs`）。300 段 / 120 条修订 / 零批注的夹具在默认内联视图下边打字边读 5 秒，`get_review_layout().sidebarWidth` 的取值集合大小必须为 1（且为 0）。防空断言：第一次读拿到几何的条目必须少于修订总数，否则测不到「未排版」那一档；同时断言此时 `truncated` 为假（内联视图不缺卡片，dev-board#1903）。
- 写作词库采集（dev-board#725）：`npm run test:writing-caret`（真引擎），另跑一档 `LOWA_E2E_DPR=1.25 npm run test:writing-caret`。它从真实正文抽出机构/人名/法规候选，是 `seedDocument` 唯一的端到端护栏——`mode === 'all'` 那道闸在的时候它是红的。
- 原生光标几何（dev-board#725）：`npm run test:lowa-native-caret`（真引擎，`tests/lowa-e2e/native-caret-dpi.mjs`），DPR 1 / 1.25 / 1.5 / 2 × 缩放 100%/194%，每档 20 次 `get_cursor_rect` 都要拿到 `nativeCaret`。单档复跑设 `LOWA_E2E_DPR=`。
- 表格单元格里的键入（dev-board#627）：`npm run test:lowa-table-retype`（真引擎，`tests/lowa-e2e/table-retype.mjs`）。显示方式（内联/气泡）× 删除路径（逐次 Backspace / 带选区一次删）× 输入路径（`insert_at_cursor` / CDP 真 IME 提交）八组，外加未删改的单元格直接键入与回车、正文对照组。每组两头都判：新字既要进单元格文本（`table_read` 比打字前**多出**这几个字，光看「包含李楠」会被行内视图里划掉的旧字骗过），又要真画在单元格里（文档按 200% 显示后数光标带的深色像素；100% 下一个汉字只有十来个像素，和插入符一个量级分不开）。无头 Chrome 第一张截图可能是空白画布，所以每次测量先丢一张热身。末尾还有一轮 Tab：走覆盖层真实 keydown（`page.keyboard.press('Tab')`，输入框已聚焦），断言 A1 →Tab→ B1 →Shift+Tab→ A1、两格都不含 `\t`，再回正文确认 Tab 仍插制表符。`forward()` 即发即忘，所以判定要轮询 `get_ui_state().selection.cellName` 而不是等回包。
- 大文档性能：`npm run test:lowa-big`（同一套启动件 `tests/lowa-e2e/_boot.mjs`；端口被别的 worktree 占着时设 `LOWA_E2E_PORT`）。
- 涉桌面壳/webview：`npm run test:desktop-e2e`（弹 dev Electron 窗口，验证保存落盘链路）。
- 全应用：`npm run test:app-e2e`。改编辑器三件套（原语/白名单/worker）必跑 lowa-e2e。

- 离开工作台/退出登录前，`flushDirtyEditors` 逐个保存后必须同步重扫当前 Office/文本注册表；保存 B 期间重新编辑 A、原本干净实例变脏、或新注册实例变脏都应阻止导航（`flush-dirty-editors.test.mjs` 时序用例），不能只相信每个实例刚保存时的状态。
- 文本标签关闭同样必须检查 `flushSave` 返回值及最终 dirty/saving；失败仅提示原有重试入口并保留标签。`PlainTextEditor.flushSave` 不得吞掉 `save()` 的 false，也不能在保存期间新增输入后报全已保存。
