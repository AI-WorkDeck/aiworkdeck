# office-addin / 批量改写与整篇分段过卷

从 `.claude/agents/office-addin.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 关键文件（节选）

- `office-addin/taskpane/lib/batchEdits.js` — **批量改写（replace_batch）的入参契约单源**（dev-board#419）：`normalizeBatchItems`（空批/超 50 条/searchText 空或跨段或超 255 字/**条目间 searchText 重复**一律整批拒绝，进宿主 API 之前就拦下）与 `sortByIndex`。Office 面与 WPS 文字面各有自己的落笔实现，但**入参校验必须共用这一份**——后端只有一个 `office_replace_batch` 工具描述，两边对模型说的话不能有出入。上限 50 与后端 `OfficeEditTools.MAX_BATCH_EDITS` 是同一个数，改一处要改三处（还有工具描述里的字面数字）。
- `backend/.../service/ai/OfficePassChunker.java` + `OfficePassStateStore.java` + `OfficeEditTools.office_pass_step` — **Word 整篇过卷（dev-board#422）**。切块器是纯函数（按 `\n` 切段、序号 1 起与内联正文一一对应、目标块 2500 字、超 2 倍目标的单段独立成块、块数上限 60 靠抬块大小达成）；状态是内存态按会话（游标/累计改动/累计失败/建态时的正文哈希，TTL 30 分钟**滑动窗口**）；工具本体只做机械事——切块、维护游标、校验、转调 `replace_batch` 落笔、汇总。**插件端零改动**：过卷不新增任何宿主命令，落笔复用两个家族都已有的 `replace_batch`。

## 已知地雷（节选）

- **多处修改必须成批（`office_replace_batch`，dev-board#419）**。这不是效率偏好，是**能不能跑完**的问题：`office_replace_text` 一次只改一处，而 Word 面每处的代价是「一整轮 LLM + 一次 SSE 下发 + 一个 `Word.run` + 七次 `context.sync()`」（其中四次只为把修订开关开了又关）。mock 实测（`officeReplaceBatch.test.js` 会把两个数打进 TAP 输出）：**改 20 处，逐处路径 140 次 sync / 40 次修订开关写入 / 20 轮 LLM；批量路径 7 次 sync / 2 次修订开关写入 / 1 轮 LLM**。叠加 `AgentOrchestrator.MAX_LOOP_DEPTH=30`，整篇校对一份合同（几十上百处）走逐处路径**结构上跑不完**，只会一路「正在操作文档」到撞上步数上限暂停——2026-09-03 用户报的正是这个。批量指引写在 `ContextAssemblerService` 的 Word 分支末位（约束挂末位），并有 `wordSessionIsToldToBatchMultiEdits` 钉住；Excel/PPT 宿主没有这个工具，指引也不许对它们说。
- **整篇任务走分段过卷（`office_pass_step`，dev-board#422），不是「再多批几批」**。#419 让「一批 50 处」成为可能，但模型仍要在一轮里把整篇几十上百处一次列全——长文档下要么漏、要么单次输出超长被截断整轮丢弃。过卷把它变成「一块一步」：每块聚焦、每块落笔、进度可见、可停可查。三条不变式：
  - **块不是上下文窗口**：内联正文（system prompt 里的 inlineContent）一字不动，每轮都在；块只是「本轮请你处理的工作面」。块与块之间的勾稽关系（A 块改了称谓，C 块要跟着改）由主模型自己把握，工具不做任何跨块推断，也不调任何子模型。
  - **edits 是全文查找语义，不限于当前块**：处理 C 块时发现 A 块要连带改，可以写进同一份清单。所以「块」只约束模型的注意力，不约束落笔范围——别在校验里加「searchText 必须落在当前块内」那种检查。
  - **切的必须是模型看到的那一份字节**（`InlineContentCache.contentOf`）：段落序号是模型与工具之间唯一的共同坐标系，改从别处（例如 `office_get_text` 重新读一遍）取正文就会错位。正文超 20 万字符不入缓存 → 过卷直接报错，不静默降级。
- **过卷状态是内存态，重启即丢**（`OfficePassStateStore`，刻意不落库）。进程重启后模型下一步会撞上「没有进行中的过卷」，于是从第 1 块重来——可接受，而为它建表做迁移不值。TTL 是**滑动窗口**（每次推进续命）不是固定窗口：一份长文档过卷本来就要跑十几分钟，固定窗口会让它跑到一半自己过期。**取消会清状态，正常收尾不会**——清理调用刻意只挂在 `handleCancellation`，不能放进 `clearCancelledState`（那个方法每轮正常收尾都调，放进去会让「撞步数上限暂停、用户点继续」的续跑丢掉游标从头再来）。
- **游标只在真的落完笔之后才动**。清单校验失败（返回 `Error:`）与过桥失败（超时/插件断开，返回 `{"error":…}`）两条路都**不推进游标**——推了的话模型重试同一份清单会从下一块开始，被跳过的那一块永远没人看，而且不报错。同理，首次调用要等落笔成功才建态。
- **步数预算不是恒 30**：过卷进行中 `AgentOrchestrator.maxLoopDepthFor()` 抬到 `min(30 + 块数, 120)`（无过卷仍 30）。过卷是刻意的多步推进，一块一步，恒 30 会让长文档跑到一半被迫暂停——正是 #419 要根治的形态换个位置复发。120 是硬上限（模型在过卷里打转时不能变成无限跑），撞上仍走既有 `paused/max_depth`，状态保留、用户可点「继续」。暂停提示里的步数按本轮实际预算报数（`maxDepthNotice(budget)`），别改回写死的 30。
- **进度事件 `pass_progress` 只是展示**（载荷与消费点见 ref/ai-chat/sse-events.md 契约节）：发不出去不影响工具结果，客户端收到坏载荷静默忽略；但 `done` 之后与轮次终态（`finishStreaming`）都必须归位，挂着「12/12 段」比不显示更误导。插件端状态在 `chatSession.passProgress`，渲染点是 ChatView 的 `pendingStatusText(msg)`。
- **`office_pass_step` 是唯一一个不对应任何插件端 command 的 office_\* 工具**：它不下发 `office_command`，落笔时转调既有的 `replace_batch`。所以「新增 office_* 工具四件套」那条对它不适用——`COMMAND_HOSTS` / `COMMAND_DISPLAY_NAMES` / 三个 WPS handlers 里都没有它，也不该加。要登记的只有 `frontend/src/utils/toolDisplayNames.js`（`ToolDisplayNameCoverageTest` 护栏）与插件端 i18n 的 `cmdPassStep`。
- **批量原语的两条落笔纪律，两个家族各有各的理由，不能互相照抄**：Office 面靠宿主的**活 Range**（编辑别处后 Range 仍指向同一段逻辑文本）免疫坐标推移，所以按条目顺序落笔即可，真正的不变式是「**所有定位排完、sync 完，才进入落笔阶段**」（阶段 A-F，`replace_batch` 的注释逐条标了）；WPS 面用的是**裸字符偏移**，左侧写入会推移右侧坐标，所以必须**整批按文档位置从右到左**排序后落笔（`wpsWordHandlers.test.js` 的「整批从右到左落笔」用例已实证：把 sort 方向改反当场转红）。另外 WPS 面**不许偏移路径与 Find 兜底混跑**（dev-board#264 老地雷），所以整批统一决策：只要有一条偏移校验不通过，整批改走 Find。
