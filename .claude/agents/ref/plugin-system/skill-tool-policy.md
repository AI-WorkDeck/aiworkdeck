# plugin-system / tool_policy、allowed_tools 与触发词匹配

从 `.claude/agents/plugin-system.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

### tool_policy、allowed_tools、base-tools 与编排类工具（写 skill 前必读）

**裁不裁工具是 skill 自愿声明的**（dev-board#799，审计 A2）：skill.yml 的
`tool_policy: passthrough | restrict`，**缺省 passthrough = 不裁剪**，`allowed_tools` 这时只是
说明能力边界的文档。改之前裁剪与否只看 `allowed_tools` 有没有内容，而它的缺省是空 ArrayList——
于是「本身不带工具」的 skill（`desensitize` / `text-to-speech`，它们的作用是把用户引导去左栏面板，
**刻意不带工具是有意设计**）一旦被触发词命中，整轮可见工具从一百多个塌缩成 base-tools ∪ 编排类
工具十来个、`doc_*` 全部消失，模型只能回一句「我无法修改文档」；而 `text-to-speech` 还是
`enabled_by_default: true`，默认对所有用户生效。误配置回退救不了它：那条判据是「filtered 里是不是
只剩编排类工具」，base-tools 的三个恰好让它为假。不报错、不告警，表现只是「AI 突然不会改文档了」。

三条配套规则：
- **多个 skill 同时生效时，任一 `passthrough` 就整轮不裁**——收窄必须全体同意，否则裁掉的正是
  那个 skill 没机会用白名单申报的能力。
- **`restrict` 却没写 `allowed_tools`** 按 passthrough 兜（加载期 warn）：真按它裁就是上面那个 P1。
- 无法识别的 `tool_policy` 值同样回落 passthrough（判不准时不裁剪）。

八个自带 skill 里六个显式写了 `tool_policy: restrict`（= 保持现状，各自 yml 里有一段理由），
`desensitize` / `text-to-speech` 不写。

**`restrict` 的 skill 白名单必须含编辑面**（dev-board#818，2026-09-22）：裁剪只影响可见性、
不报错也不告警，白名单里没有 `doc_*` / `office_*` 时，命中那一轮模型看不见任何编辑原语，
表现就是「AI 突然不会改文档了」——与 A2 同一形态，只是清单非空所以更隐蔽。
`meeting-recorder`（默认开、触发词「会议纪要」很宽）与 `listing-pathway`（触发词含 IPO/VIE/SPAC）
此前正是这样，已补齐读写基本面（`doc_get_document_text` / `doc_get_outline` / `doc_find_text` /
`doc_get_cursor_context` / `doc_insert_at_cursor` / `doc_insert_under_heading` / `doc_insert_table` /
`doc_find_replace` / `doc_replace_selection` / `doc_undo`）。
**两族都要列**：`ClientCapabilityService` 按会话客户端只放行其中一族（工作台 LOWA 会话见 `doc_*`，
Office/WPS 任务窗格会话见 `office_*`），skill.yml 不能替它挑；只列一族等于对另一类客户端完全失能。
守卫：`BuiltinSkillsTest.restrictingSkillsCarryTheEditingSurface` 给三个 restrict skill 钉了下限，
回放用例 `skill-meeting-recorder-doc-editing-surface-visible`（LOWA 会话）与
`skill-listing-pathway-office-editing-surface-visible`（Word 任务窗格会话，用例里写
`clientCapability: office` 让 `EvalHarness` 登记会话能力）各守一族。
`skill-listing-pathway-trigger-trim-xml` 仍断言裁剪发生——判据换成了「`doc_open_file` /
`doc_start_stream` / `doc_apply_standard_format` 仍在白名单外」，别把它改成整族放开。

### 触发词匹配口径（`SkillRouter.containsTrigger`）

**子串匹配 + 拉丁串两端整词**（dev-board#818）。用户输入与触发词都先转小写，然后：
- 触发词那一端是 ASCII 字母/数字时，输入里相邻的那个字符不能也是 ASCII 字母/数字；
  中文、空白、标点、串首串尾都算边界。同一触发词在输入里出现多次，有一次落在边界上就算命中。
- 触发词两端都不是拉丁字母数字（绝大多数中文触发词）时退化为纯 `contains`，**行为逐字节不变**。

为什么不是全局整词：中文没有词分隔符，「上市路径」在「公司上市路径选择」里就是紧贴中文出现的，
套 `\b` 会让中文触发词一个都匹配不上。为什么不是纯 `contains`：`IPO` / `VIE` / `SPAC` 这类
三四字母缩写会把「VIPO 品牌」「IPOS 系统」「view」「space」也算命中，而命中一个 `restrict` 的
skill 是有代价的（注入无关指引 + 裁工具）。

**它治不了中文语境的过宽**：「帮我把这段 IPO 条款改一下」两端是空格与中文，照样命中。
这一半只能靠两件事兜——把短词写成短语（`红筹`→`红筹架构`/`红筹上市`，`借壳`→`借壳上市`，
`证券化`→`证券化路径`/`实现证券化`，`整理会议`→`整理会议录音`/`整理会议记录`），
以及上面那条「白名单带编辑面」，让误命中退化成「指引不对但能力还在」。
单测 `SkillRouterTest.latinTriggersMatchWholeWordOnly` / `chineseTriggersStayContainsMatching`，
触发词清单守卫 `BuiltinSkillsTest.overBroadTriggersAreTightened`。

命中一个 `restrict` 的 skill 后模型可见的工具 = **allowed_tools ∪ base-tools ∪ 编排类工具**，
三份来源语义不同，别合并：

- `allowed_tools`（skill.yml）——本 skill 的业务能力清单。**不是**「常用工具默认都在」，需要的每个工具都得逐个列出，漏一个就等于对模型隐藏了这个能力。
- `base-tools`（application.yml `ai.skills.base-tools`，只有三个：`read_document / list_files / query_memory`）——业务能力兜底，随部署形态可调。
- 编排类工具（`SkillRouter.ORCHESTRATION_TOOLS`，当前 `todo_write` / `dispatch_subtask`）——**恒定可见，任何 skill 都裁不掉**。编排能力属于「Agent 怎么干活」，不属于任何业务领域。刻意写死在代码里不做成配置项：做成 yml 的话 prod/desktop 覆写一次就能重新裁掉它，而这个故障是静默的。护栏是 `SkillRouterTest.orchestrationToolsAlwaysVisible`（用一个 allowed_tools 故意不含它们的假 skill 断言）。反问走 `<question>` 标签、不是工具，所以不在这组里。

顺带的语义变化：白名单零命中的回退判据现在排除编排类工具（「业务工具零交集」才回退不裁剪），否则「零交集」永远至少剩那两个，原来的误配置保护会被静默废掉。

裁剪只影响可见性、不拦分发（SkillRouter 类注释）。后果是：漏列的工具在**原生 function calling** 下模型压根看不见（永远不会用），但在 **XML 兜底协议**下模型凭 system_prompt 的记忆写出 `<tool_code>` 仍能被分发成功。**同一个 skill 的能力边界因此取决于当前模型走哪套协议**——这类 bug 在换模型时才暴露，排查时先看协议再看白名单。

2026-08 实例：两个自带 skill（`shareholder-meeting-verification`、`listing-pathway`）都漏了 `dispatch_subtask`，而它们恰好是 `prompts/system_prompt.md` 第 6.5 节明确要委派子 Agent 的长程任务。已补上（#323），并由回放评测用例 `skill-shareholder-meeting-dispatch-subtask-visible`（`backend/src/test/resources/ai-eval/cases/cases-skill.json`）守住「skill 命中时 dispatch_subtask 在可见工具集里」。这两处显式声明在编排类工具恒定可见之后**已经冗余，但刻意保留**——显式声明无害且自文档，删掉会让 skill.yml 看起来「不需要子 Agent」。
