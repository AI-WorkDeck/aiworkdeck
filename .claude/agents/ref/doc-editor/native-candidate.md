# doc-editor / 原生 LOK 候选（默认关闭）

从 `.claude/agents/doc-editor.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## AI 逐段修订与显示切换（dev-board#1131/#1132，2026-10-07）（节选）

**原生候选的页边审阅（dev-board#1474，默认关闭）**：`nativeOfficeSurface` 复用 `zetaOfficeReviewBalloons`，卡片用原生修订 ID 关联完整元数据，定位采用宿主当前 tile 视口，不能用 headless UNO 的整篇视口。侧栏与气泡对同一模型/修订世代共用在途清单读取，完成后不长期缓存。气泡裁决内部切回正文显示时，Writer 的删除摘要会重新展开；只有明确的内部显示切换、Insert/Delete 且完整文字可用时允许该显示摘要差异，原生 ID、作者、类型、时间、UNO 唯一标识和完整文本仍逐一验证。格式修订不放宽。视图重排可能让已排队绘制的页面宽度过期；主进程返回当前尺寸，宿主重新绘制，不把它当引擎崩溃，不重放写操作。完整窗口已验证实际菜单、气泡接受/撤销、三态切换、侧栏批注回复/解决/重开、历史与比较；其他原生编辑能力与最终正常负载门槛仍待验。

原生 `get_review_context`、`goto_review_range`、`apply_review_edit` 复用正文最终稿、UTF-16 坐标及 revision/原文校验；即使非 `__agent` UI 请求也不能读到删除层。最终稿全文与审校读取在缺少证明时分批建立现有完整审阅快照，不能依赖用户先打开侧栏，否则自身显示切换会把刚返回的 revision 弄过期；真实修改仍使旧建议失效。采用建议形成一个跟踪修改撤销组；普通校验拒绝返回确认无变化的回执，写入后异常仅撤回自己新增的组并核验原文，因 redo 身份不确定仍锁定后续写入。`desktop/tests/test_native_review_actions.py` 含便携测试和显式运行时门控的真实读/定位/采用/撤销/重开/故障回滚验收。600 修订诊断仍有约2秒级首次建立证明、随后数百毫秒读取成本，不代表完整 UI 无延迟；正文浮球和自动补全接线另验，不能把三个动作通过称为全部审校体验通过。

## 关键文件

原生补全/续写与右键上下文：`native_completion_uno.py` 保持既有五个写作动作及右键两动作；token 同时校验文档、revision、权限代次、实际选区和前后文，IME/只读/旧 token 拒绝须确认零改动。成功写入后的后续资料 token 必须在宿主确认 revision、重新建立最终稿证明并核对刚写完的位置后取得；期间有新输入则返回空 token，不重放写入。资料为真实多段/表格，默认表格字体、边框、行段距与数字对齐读取同一份 `house-default.json`，缺失/损坏明确失败；项目覆盖画像尚未接线。`test_native_completion.py` 真实引擎覆盖采用、失败回滚、撤销重做、格式和 DOCX 重开。会话元数据（包括 `nativePermissionSeq`）必须在调用工具栏严格参数校验前剥除，`test_native_toolbar.py` 覆盖缩放/视图/外壳分派，防补全接入破坏已有按钮。

`nativeOfficeAssistance` 复用原审校、补全与语义写作组件，但原生同页多实例必须使用各自容器、输入事件目标和视口边界；不能用全 document 查询另一份文档的菜单或监听它的 IME。正文提交应答后才通知补全/学习；权限待确认、撤回、换文档、销毁均撤掉可写状态与旧响应。原 WASM 默认参数不变。真实完整窗口验收独立于 jsdom 的双实例与生命周期回归。

补全、语义写作、审校和标尺的上下文读取，以及 `get_document_text(__agent:true)` 最终正文读取，统一等待当前输入队列提交，宿主通用 transport 与组件直调都必须经过该屏障；返回后再核对模型、输入实例及权限代次，撤权后再授权也不能接回旧结果。补全写操作自身的通知仅在本次操作范围内延后失效，且须有成功回执、写后新 token 与未被真实输入打断的证明；不能用全局 busy 忽略选区或权限变化。`native-office-surface.test.js` 包含回读自触发、输入顺序、换文档与权限往返的负向回归。

Writer 切换修订显示会发出大量 `Modify` 通知，不能一律算真实修改。会话保留完整修订身份并分批核对 UNO 全文，完成一轮后核对 CAPI 映射；纯显示变化保留语义缓存、另读几何。同一个串行写操作只失效一次，仍发 `modified` 触发保存。只有正文、story/选区、撤销、脏状态、跟踪和权限证明一致的回读通知可标 `origin:'view-read'`；原始光标通知照常处理。丢弃 guard 时，待核验或正在核验的 Modify 必须保守失效，未知选区按普通事件发布；替换完整修订列表后不得继续使用旧证明。审校采用、三类补全与标尺写入在同一队列任务内先经过 worker 屏障，再最多核验一轮完整列表，避免合法建议因未完成的只读通知而自过期；不刷新调用者 revision，正文变化、未知回调、撤权或超过核验上限仍拒绝旧请求，普通逐键输入不等待这轮核验。`test_native_revision_read.py` 是独立 600 修订真实引擎验收，包含未完成显示通知时立即采用、精确正文回读与单步撤销；便携回归另覆盖列表替换、权限撤回与在途核验。

原生 PDF 使用 `storeToURL` 导出当前可见修订态的副本，允许只读；不切换源 URL，不改变脏状态、作者、跟踪或撤销栈，输出路径由会话拥有并清理。标尺支持四边页边距与三个段落缩进，每次拖动先取当前页/选区 token，松手只写一次；跨段混合上下文不显示伪一致手柄。锁定的 Writer 26.2 页边距 slot 参数名为 `Page`、单位整数 twip，不能沿用旧版本 property 名或传 mm/100；直接写页样式属性虽会变值却不产生可撤销记录，应走原生命令并回读验证。`test_native_ruler.py` 覆盖七项单步撤销、分数值量化、权限/过期拒绝与全部值保存重开。制表位、镜像页/复杂分节与完整签名包仍未验，不能据此默认替换所有文档引擎。

- `desktop/main/lok-sidecar.js` — 原生 LibreOfficeKit 侧车管理器与协议桥（dev-board#1371）：`encodeFrame`/`FrameDecoder`（8 字节长度前缀帧：`[u32BE totalPayloadLen][u8 type][u24BE requestId][payload]`）、`coalesceInvalidatedTiles`（16ms 窗口按 part 合并失效矩形并重算 256×256 CSS px 瓦片网格）、`resolveEditorEngineMode`（`AWD_EDITOR_ENGINE=lok|lowa` 与自动探测回退 LOWA）、`createLokSidecarManager`（子进程生命周期与 IPC 桥）。架构规范见 `docs/superpowers/specs/2026-10-20-native-lok-sidecar-architecture.md`（含 `desktop/lowa-build/patches/0001..0003` 原生 C++ 可复用性与 `office_thread.js` UNO AI 桥 100% 保留路径）。单测：`desktop/tests/lok-sidecar.test.js`。

### 原生候选入口（dev-board#1472/#1474，默认关闭）

`desktop/main/native/` 是候选正式实现；`desktop/prototypes/workbench/` 的审阅与输入模块只转接同一实现，不能另修一份。`editor-session.js` 管理模型代次、权限、串行命令和审阅快照，Python helper 只访问按 URL 核验的当前模型；原生 worker 仍在 `desktop/prototypes/native-lok/worker.mm`。`frontend/src/composables/nativeOfficeSurface.js` 适配既有 executor transport，`nativeDocumentInput.js` 接 Chromium 预编辑和原生输入回执，导出字节仍交给 `LibreOfficeEditor` 保存。

只有 macOS、显式 `AWD_EDITOR_ENGINE=lok`、有效绝对配置路径、明确只读状态及已知不超过 64 MiB 的 `.docx` 才选原生。比对、三方合并、通用备胎和未知大小等请求在建模型前仍走 WASM；选中原生后失败不得重放写命令到另一引擎。 主进程经窗口参数同步下发原生 DOCX 大小资格，保活池不得把符合资格的文档过继给已绑定 WASM 的备胎；原生文档在前台时暂停额外 WASM 预热，其他格式和默认宿主继续原策略。未知身份按只读处理，授权变更必须核对当前模型代次与权限序号；撤权期间的旧预编辑不能在再次授权后补写。

原生选区通知仅合并同模型/视图/类型的相同值，避免 `get_selection` 回读再发通知形成队列循环；绘制失效仍处理。审阅完整列表明确返回 `truncated:false`，不能因超过默认 500 项误报不完整。当前冻结功能轮已通过实际中文保存、601 项审阅接受/撤销、重载和缩放，但并不代表全部 AI/右键/标尺交互等价。新增动作须做真实文档回读与撤销验证；可移植 Node/Python 测试通过不等于系统候选窗或正常负载通过。实测范围与未完成项见 `desktop/prototypes/EXPERIMENT.md`。

原生文档加载使用与工具栏同源的用户显示偏好，在 `trackingReady` 发布前应用并等待 worker 回执。后续 `set_view_options` 先实读 UNO 属性（含标尺三个属性），完全相同才返回 `unchanged:true`，宿主仍核对归属、权限、已绘制视口和坐标回执；不能用模型缓存推定无需设置。实际需要改变时，必须在队列外共享当前修订读取，再使用现有完整语义证明处理显示回调；匹配检查期间新启动的读取也须纳入，不能穿插在分批读取之间清掉它。已有完整快照直接复用，首次没有读取者时只等待 worker 回执，不为初始化另扫全篇。等待期间的真实输入、换文档、撤权和关闭仍拒绝旧请求。`ready`/无加载浮层并不等同工具栏 `viewPrefsReady`，后台正文读取也必须遵守这一边界；不要用界面等待或自动重试掩盖竞争。定点回归在 `desktop/tests/native-editor-session.test.js`。

修订气泡的定位和接受/拒绝使用捕获时的修订身份；若前序纯回读的显示证明尚未完成，先结清该证明，再验证原请求，不能重写版本号或重试旧目标。保存期间合并自动绘图，真实滚动/缩放仍绘图；返回字节前必须确认当前视口画面和原生坐标回执。必需绘图失败锁闭当前输入，换文档期间旧保存不能恢复旧输入、排旧帧或锁闭新文档。回归分别在 `native-editor-session.test.js` 与 `native-office-surface.test.js`。
