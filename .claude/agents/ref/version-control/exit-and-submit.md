# version-control / 提交入口、退出检查与「AI 写说明」

从 `.claude/agents/version-control.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 软件退出的统一项目提交选择（dev-board#1685 / #1687 / #1722）

`App.vue` 的 desktop quit guard 先暂停 AI 并 `flushQuitWorkbenches` 确认文件落盘，再调用全局 `projectExitDialog.js`；不依赖当前项目或页面实例。`WorkSessionService` 在当前后端进程内记录收到真实改动信号及 AI 落版的项目，`GET /api/projects/exit-projects` 同时并入本次启动后文件活动时间不早于启动点的项目，只返回当前用户可见的 ID；`ProjectExitDialog.vue` 立即显示，最多三路读取这批项目及未结回执的 `/version/exit-status`（8 秒请求预算，失败保持可见且可重试），不再扫描未更新项目。设置「退出时检查项目改动」默认开启，偏好读写必须经 `uniStorage`（发行 H5 的裸 `globalThis.uni` 是空壳），关闭后仅保存文件并直接退出；未结回执仍必须处理。只展示有待提交内容、冲突或统计失败的项目，默认不勾选。全部干净时自动退出；直接退出保留未提交改动，最终仍经 quit guard 再次保存校验。选中项目逐个调用既有 `/session/end` 并核查轻量状态；成功回执先取消勾选，部分失败留在弹窗，重试不重复提交已成功项目。退出提交携带 receiptEpoch:UUID；网络失败、超时（退出提交请求 45 秒上限）或 RUNNING/UNKNOWN 回执作为未结提交跨弹窗保留，禁止新增提交，重试复用原请求 ID。普通状态读取成功不能替代提交终态；SUCCEEDED/FAILED 才解除未结保护，旧进程 epoch 不重放。**取消与「不保存版本，直接退出」任何时候都不禁用（dev-board#2033，老板退不出软件）**：提交中点直接退出只给在途提交 3 秒宽限再退，文件靠 quit guard 前后两次 flush；Esc 同取消。`WorkSessionService.endSession` 等仓库锁最多 15 秒（`endSessionLockWaitMs`），等不到即 userFacing 失败——兜底任何长时间持锁者（`CloudSyncService.uploadToCloud` 自 dev-board#2035 起只在本地 git 步骤持锁，对象上传与 push 已移出锁外）。主进程在 'confirming' 阶段不计时，更新重启（`updateRestartRequested`）走同一路径，所以弹窗本身必须永远有出口。切项目仅保存文件，不再询问提交。退出登录沿用原有确认行为。

独立弹窗沿既有 DOM createApp 宿主方式挂载（uni 会覆盖 App 模板），持有全局浮层隐藏原生 BrowserView；取消代次丢弃迟到结果。`projectExitState.js` 严格核对状态及提交回执，不能把读取失败当成零改动；FAILED 回执的 message 保留在对应项目行，提交重试与状态重读分开，直接退出仍保留文件。`ProjectRepoService.init` 对没有 HEAD 且没有任何引用的中断空仓续建初始版本，已有其他引用时拒绝制造无关历史；`ensureSession` 在建工作段前调用该恢复。`LocalRootWatchService` 在事件到达时先登记项目再排防抖对账，覆盖退出撞上 800ms 窗口；`LocalProjectService` 对账同时比较磁盘 mtime 与行更新时间，同尺寸外部编辑也会更新活动；无变化仍不写库。四格式原有保存屏障未变：Word/PPT/Excel 共用 LibreOfficeEditor；PDF 的预览不新增伪保存路径，其他既有编辑实例仍由原注册表校验。回归 `project-exit.test.mjs`、`desktop-quit-app.test.mjs`、`flush-dirty-editors.test.mjs`。浏览器夹具 `tests/project-exit-ui/build.mjs` 生成真实组件+合成API页面，验证窄窗和部分失败；不等于正式客户端/真实文件退出实测。

## 提交弹窗「AI 写说明」

`WorkSessionBar` 命名弹窗的输入框旁有「AI 写说明」：先走 `beforeCommit` 保存打开的文件，再调 `POST /version/session/suggest-title`，回一句标题只填进输入框（可改可删，留空仍走默认标题）；生成中禁止提交。后端 `SessionTitleSuggester` 用辅助模型（`getAuxChatModel`，便宜档，`PlatformAiUserScope` + token 记账），不写仓库。改动范围取 `WorkSessionService.commitPreview`，与 `exitStatus` 同口径：主线工作段 = 分叉点到 HEAD（含自动存档）∪ 工作区未存档改动；稿上只有工作区改动。每个文件掐掉首尾相同段落、只送中间的 -/+ 段落（单文件 1500 字、总 6000 字），正文抽不出的（超 50MB 等）只列文件名。回归 `SessionTitleSuggesterTest`、`tests/version-history/commitTitleSuggest.test.mjs`。

## 工作段状态与动作布局（dev-board#1492）

`WorkSessionBar.vue` 的状态独占一行，操作在下方轻量换行排列；“提交本次改动”用浅色背景，丢弃/放弃保持危险文字但不使用抢眼外框。按钮用原生 button 支持键盘与 busy 禁用，仍调用原来的命名、结束、丢弃和稿操作流程；保留提交前保存文件、待提交计数及确认语义。窄侧栏和长稿名须保留所有动作，不能裁切。回归 `tests/version-history/draftEndSession.test.mjs` 及该目录既有套件。

## 全局版本入口与退出提醒（2026-10-26，dev-board#1486–#1489）

- 文件编辑器只展示文件落盘状态，不再显示 `fileVersionBar` 或“已保存，尚未存为版本”；逐段溯源仍在审阅面板。后端 provenance 的 fileVersion/dirty 兼容字段保留，不得把它们当作未保存或未同步。
- 全局版本入口与底部状态栏的数字只读 `/version/status.changedCount`，口径与退出弹窗的 `/version/exit-status` 相同（`WorkSessionService.changedCountLocked` / `changedFileCount`：工作区未存档路径 ∪ 工作段 merge-base→HEAD 已自动存档路径，去重、排除 `.awd/`；稿分支只算工作区；合并窗口里 = 待裁决文件数）。含义统一为「上个版本之后改动了的文件」：这是退出弹窗要律师处理的东西，而自动存档本来就意味着没有「未保存」的文件（lead 2026-12-08 定，dev-board#2106）。0.94.0 RC3 前状态栏只数相对 HEAD 的文件、自动存档后归零，退出弹窗却说「改动了 7 个文件」，两处对不上。英文文案同其余语种写明「since the last version」。工作段内没有任何改动时用点提示“改动已自动记录，可整理本次提交”。云端待上传/待取回用箭头，绝不把版本数相加到文件数。状态失败显示未知，不能显示已同步。
- 本次用户要求明确“提交”下一步，因此全局按钮采用“提交本次改动”，并解释为整理历史记录；这一处及退出提醒允许 commit 文案，取代原先一律禁止“提交”的规则。文件保存、提交历史、云端同步保持区分；已关联案件库的主线提交仍沿原有自动上传机制。
- 工作台复用状态查询处理角标：Office/文本保存确认广播 `awd:file-saved`，文件树变化防抖刷新；可见的活跃工作台每15秒只读本地快照，联网协作轮询保持原频率。代次/项目/销毁围栏阻止旧响应覆盖；面板读取同一份工作/云端快照。
- 提交前等待所有打开编辑器真正保存，不套用关闭标签的10秒等待预算；失败不提交。无工作段但有脏文件时，面板仍提供提交；`endSession` 在原仓库锁内核对真实 `pendingChanges`，非空才补开工作段并沿原流程提交。干净无段保留原错误，不造空工作段；稿分支和冲突分流不变。
- 关闭窗口、退出应用、离开项目和退出登录前先保存，再读取最新项目状态；有改动时提供“提交并退出”“直接退出”“取消”。提交阶段展示真实保存/提交/确认步骤，成功后继续原退出流程；直接退出不丢弃文件；取消、提交失败或冲突保留现场。`versionExitGuard` 去重并在各异步边界核对项目/生命周期；重启恢复的内部 reLaunch 不再提示一遍。
- 回归：`tests/version-history/{versionEntryState,versionExitGuard,fileVersionBar}.test.mjs`、`tests/project-home/{flush-dirty-editors,desktop-quit,plaintext-flush-save}.test.mjs` 与真实 Uni 合成 API 脚本 `tests/version-history/version-entry-ui.mjs`。后者不证明真实云端传输。

## 退出前轻量项目检查（dev-board#1685/#1687）

`GET /api/projects/{id}/version/exit-status` 继续成员且非客户鉴权，返回 `enabled/working/changedCount/onDraft/conflict/canCommit`。`WorkSessionService.exitStatus` 在现有项目锁下用 `tryLock` 获取一致只读快照，忙时仍报 423；不触发 pending ingest、不遍历版本容量、不查询云端或解析冲突文档。冲突时 `conflict:true/canCommit:false`，不把省略细节误报为可提交。只读成员仍可读摘要，但 `canCommit:false`。

普通工作段的 `changedCount` 合并工作区未存档路径与 merge-base→HEAD 已自动存档路径，去重并排除 `.awd/`；不能仅看工作区相对 HEAD，否则自动存档后会错误显示零改动。草稿沿 `endSessionOnDraft` 语义只算未存档路径，不暗中采纳整稿。工作段存在但用户可见净差异为零时仍可主动结束，沿既有 `endSession` 空段/元数据处理。只省非必要查询，不省磁盘改动核对；超大工作区仍可能因只读状态扫描耗时，不能承诺固定响应时限。

回归：`VersionExitStatusTest`（权限、冲突、草稿、禁用、忙锁、无容量/后台调度）、`WorkSessionServiceTest`（真实 JGit 自动存档/未存档计数与结束后归零、4000 条合成历史目录六轮新旧端点比较）；合成性能数据不能代表用户现场保存失败已独立复现。

退出提交的未知回执不能用一次状态快照推断已结束（旧 POST 可能尚未完成鉴权/入锁）。`exit-status` 附本进程 `receiptEpoch`；退出专用 `session/end` 可带 `requestId=epoch:UUID`。作用域前缀由本进程及用户/项目各自的安全随机 UUID 组成（不暴露身份数字），在登记前先核对；请求标识全局绑定首次用户/项目，异作用域即使先到也只回 `UNKNOWN`，不执行且不泄露回执。控制器原子登记后，重复请求只读 `RUNNING/SUCCEEDED/FAILED` 回执；成功保留原 `sha/notice/conflict`，失败保留本地化错误消息，均不再次提交。不同标题复用同一标识拒绝；不带标识的既有客户端保持原行为。旧进程标识返回 `UNKNOWN` 且不执行，不能自动换新 ID 重提。

回执只在进程内保留，不落盘、不创建线程或任务队列、不淘汰终态（避免旧 ID 被再次执行）。因此重启后未知结果仍需人工核对，不能宣称跨重启 exactly-once。`VersionEndReceiptTest` 覆盖运行中并发重复、迟到重放、失败缓存、冲突回执、权限与身份/项目隔离、重启旧标识拒绝及旧客户端兼容。

- 桌面 local-mode 可无 session 创建和提交本机项目。全局退出清单必须以 `isDesktopHost()` 纳入匿名桌面，不能用缺少 session 跳过；只有未登录 Web 且无待确认提交回执才可略过（#1695）。

- 退出清单通过动态 `component :is` 渲染原生 `label/input/button`，样式必须使用专用 class。Uni H5 会将 CSS 标签选择器 `label/button` 改写为 `uni-label/uni-button`，原生元素因此无法命中；脱离 Uni 的 SFC/esbuild 预览不能发现这一差异。#1695 在真实 H5 编译 CSS 中复现失配，已安装 QA 的 `checkExitList` 同时核对行 `display:flex`、行矩形不重叠和按钮 padding/radius，截图仍需人工复核。
