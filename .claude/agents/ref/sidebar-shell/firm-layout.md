# 第三种布局「事务所」

> 从 `.claude/agents/sidebar-shell.md` 的索引进入。

## 事务所布局（dev-board#3182）

`viewMode: 'firm'`，与 `chat`、`ide` 并列。左栏上半是助理、下半是案件，案件下是它的对话；中间是对话，最多并排三条；右侧是文件清单或打开的文件。主屏沿用对话布局那一套（`isChatMode` 在 `firm` 下也为真），只有左栏和下面列出的几处不同。对外名字只写在 `workbench.firm.mode`。

| 文件 | 管什么 |
|---|---|
| `pages/project-overview/firmLayout.js` | 页面这一侧：并排的对话、右侧文件、默认布局、老用户提示。照 `headerFold.js` 展开进页面 |
| `pages/project-overview/matterScope.js`、`firmMatterFiles.js` | 别的案件并排开着时，文件、指令、权限各归各的；前者是不 import 的纯判断 |
| `pages/project-overview/chatMode.js` | 布局取值、`resolveLayoutDefault`、`resolveInitialViewMode` |
| `components/firm/FirmSidebar.vue`、`firmModel.js` | 左栏。状态、排序、搜索、展开都是 `firmModel.js` 里的纯函数 |
| `components/firm/FirmChatPane.vue` | 并排的一格：自己的 `ChatInterface`，自己取历史 |
| `components/firm/FirmStart.vue`、`FirmFiles.vue` | 空对话里选案件；右侧文件清单 |
| `components/firm/FirmChatTabs.vue` | 每一格对话顶上的标签，主对话和并排的共用 |
| `components/firm/FirmSeam.vue`、`pages/project-overview/firmWidths.js` | 分隔线；左栏、各格对话、文件的宽度 |
| `components/firm/FirmTabDrop.vue`、`pages/project-overview/firmTabDrag.js` | 拖对话标签时的落点提示；落在哪儿算什么 |
| `components/firm/FirmRail.vue`、`pages/project-overview/firmTrail.js` | 最左边的窄图标栏；后退前进的记录 |
| `components/AwdFold.vue` | 展开收起的动效，减少动效时直接切换 |

### 默认布局
- 新用户默认事务所，老用户保留指定的启动页，未指定时沿用上次布局，只提示一次。判断只做一次，存 `awd_layout_default`；`USED_BEFORE_KEYS` 里任何一样有值就算用过。
- 本机没有这些记录、这次才判成新用户的，标签恢复后拿案件清单核一遍（`confirmNewUser`）：有自己建的案件就是用过的人，改回工作台并提示一次。被请进别人的案件不算；清单读不到照原来判的。
- 各种情形：升级——保留原布局，提示一次；换账号、切换本机身份——布局和提示跟着这台电脑，不重判；重装或清了本机记录——案件还在就按用过的人，提示会再出一次，案件也没了就按新用户；换新电脑、本机没有案件——按新用户。
- 事务所要先有随手工作区。建不成时退回工作台并打开欢迎页，不留空屏。
- 客户视角没有布局切换，恒为工作台。
- 窗口 768px 及以下、又不在事务所时，顶栏的「事务所」收进「⋯」（`headerFold.js`）：三个布局名放不下，会把案件名挤到看不清。改布局名或加语种后要重跑 `tests/project-home/topbar-switch-steady-ui.mjs`。
- **会开工作台页面的浏览器测试，全新存储会落进事务所**：走工作台的测试要先写 `awd_layout_default = 'ide'` 和 `awd_firm_nudged = '1'`（后者不写，提示条会盖住画面）。

### 红线
- 切布局、点助理都只换显示，`ChatInterface` 和编辑器不卸载，进行中的一轮照跑。
- 来自某条对话的动作（打开文件、插入、拖文件）送回开着它的那一格，走 `chatPaneFor(conversationId)`，不要直接用 `$refs.chatInterface`。
- 软件替用户发话一律走 `sendToChat` / `resolveChatInterface`，它会先从助理页回到案件对话；绕开它，话会发进被盖住的对话。
- 换对话没打开时不发送，主对话与并排的格子都是。规则见 `ref/ai-chat/chat-ui-input.md`。
- 助理自己的工作区（`projectType: 'ASSISTANT'`）绝不出现在案件里。助理只在桌面端有。
- 助理行第二行（`FirmSidebar.assistantLine`）的次序：等你决定／出错 → 正在做的那一步 → 正在做哪条对话 → 正在处理几件事 → 最后说的一句 → 负责几个案件。那一步来自 `GET /api/ai/conversations` 每条带的 `runStep`（「显示名 · 文件名」）：`AgentOrchestrator.noteRunStep` 在工具开跑时登记，`AgentRunStateService.stepOf` 只在 RUNNING 时给，做完再留 10 秒；只在内存，不落库。没有正式名称的工具不登记，内部工具名不能露给律师。
- 透传给 `ChatInterface` 的事件不写进 `FirmChatPane` 的 `emits`，写了就到不了页面。

### 另一个案件并排开着
- `firmPanes[].matter` 有值就是别的案件（`{ id, name, title, sourceChannel }`）。它的文件开在右侧同一组左右分屏里，是普通文件标签，另带 `workspaceProjectId`（它的案件号）和 `matterName`（案件名，标签上显示）。助理写的文件也带 `workspaceProjectId`，但没有 `matterName`：**认别的案件只看 `matterName != null`**。
- **两边绝不串**：它的 AI 指令一律经 `handleFirmPaneAction` 进 `matterScope(matter)`（`matterScope.js`），由页面那一套原函数处理，但只看得见这个案件的文件、编辑器和对话；写进去的 `_` 记账留在那一边。它的文件不在眼前就没有编辑器可写，不落到打开着的案件那份上。
- `handleClientAction` 一路上新用到「哪份文件、哪个编辑器、哪条对话」时，要在 `createMatterScope` 里给出这个案件自己的答案；新增两边共用的 `_` 字段要登记进 `SHARED`，默认各记各的。
- 能不能改按那个案件自己的成员和案件库状态算（`canWriteMatter`，与页面 `canWriteProject` 同一套规则，单测逐项比对）；没读到按不能改。窗口回到前台重读。
- 每个案件待在自己那一侧（`paneForFile`）；AI 开的文件（`openFile` 的 `quiet`）不把焦点从律师正看着的另一个案件上挪走。
- 打开着的案件的插件、依据、知识库、标签快照、文件树选中都不认别的案件的文件；版本操作只在打开着的案件里做，当场回绝。律师自己动手往编辑器里放东西用 `frontLibreExecutor()`。
- 电脑里拖进来的文件照收；这个案件的文件拖不过去。导出存进它自己的案件。「打开这个案件」整页换过去（`goFirmPaneMatter`）。
- 标题和只读不在 `chatHistoryList` 里，由 `refreshFirmPane` 单独取。

### 换案件时带过去什么
- 换案件仍是整页重开（`leaveWorkbench`），只在事务所布局里带东西。代码在 `matterHandover.js`，存 `sessionStorage` 的 `awd_firm_handover`；带 `owner`，换了人登录就不认。走不成时用 `saveHandover()` 返回的函数还原。
- 并排的几格：新页面在打开对话之前 `restoreFirmPanes` 接回，用一次就清；是不是「别的案件」按新案件重新判断，放到中间的那条不再并排，没说过话又没写字的空格子不带。
- 没发出去的字和文件附件按「案件/对话」记，再打开那一条时放回。框里已有字、只读对话都不放，也不丢。刚按了发送、还没回执就换走的，先等它送到（最多 3 秒，`waitForSends`；从按下算起，存盘、传图那几步也算；用户自己按的发送都走 `sendDraft`）：离开会断开请求，框也要有了回执才清。**粘贴的图片不带。**
- 临时项目和空对话换案件的草稿仍走 `chatDraftCarry.js`，两条路不要合用一份存储。
- 离开前只在「有对话在跑，而且这一轮已经动过文件」（`_agentTouched`）时问一句；并排的别的案件（各自的 `_matterScopes`）和已经收起、换走但仍在后台改的（`followedRuns()`）都算。只在回答的不问，后端会接着跑。限度：离开之后才开始要改文件的那一轮，会因为没有编辑器而改不成。
- 左栏首帧用上一页留在内存里的清单（`FirmSidebar.vue` 的 `lastPage`，同样按人核对），新清单回来再换掉。看过的案件换走后照旧展开，也记在这里，重启就不算；用户自己收起过的以 `awd_firm_open_matters` 为准。

### 数据
- 左栏平时每 6 拍取一次 `GET /api/ai/conversations/recent`（各案件最近几条和总数），中间几拍只取正在看的、点开了全部的、正在回答的案件。窗口看不见时不取。
- 「未读」只存在本机（`awd_firm_seen`）。第一次用时把以前的对话都当看过。
- 「助理」「案件」两段的整段收放在 `FirmSidebar.toggleSection`：两段高度一起走 180ms，收着哪段存本机 `awd_firm_shut_sections`；搜索时两段都摊开，不改记下的。
- 其余本机记录：`awd_firm_open_matters`、`awd_firm_assistant_height`、`awd_firm_ai_entry_hidden`。

### 对话的改名、置顶、删除
- 入口是对话行右侧的「⋯」和右键，菜单复用 `TabContextMenu`，保存与确认框复用工作台原有的 `saveConversationTitle`、`togglePinConversation`、`confirmDeleteConversation`。别的案件的对话也能改。
- 改名途中左栏不轮询，免得输入框被刷掉；做完或失败都按后端重取。
- 删的是「正在打开、还没换上来」的那条时，先取消打开，再退回屏幕上那条。

### 正在用的 AI 账户
- `components/firm/AiAccountSwitch.vue` 用在两处：左栏底部（全局默认）、输入框里模型名旁边（`compact`，按对话独立绑定）。账户清单是模块级同一份（`utils/ownAiSwitch.js`，含密钥与套餐），只取一次，没人看着就不重试；各对话的独立绑定存 `utils/conversationOwnAi.js`（走 `GET/PUT /api/ai/own-account/conversations/{id}`），切换对话 A 绝不影响同案对话 B 或并排副栏案件 B。
- 读不到正在用哪个时写「AI 账户」，选着的账户用不了（缺密钥、套餐退出/暂停、未识别）时标红要用户重选，两种都**绝不显示成官方**；换账户只在用户点了之后发生。官方 AI 与「我的 · <供应商>」以 Obsidian Pine 底色 + 圆点清晰区分。
- 一个都没接：左栏底部是「接入自己的 AI」，输入框旁不显示。网页版、服务器版（404）、非管理员（403）整处不显示。
- 全局切换后发 `awd:ai-config-changed`；按对话切换只刷新本 `ChatInterface` 的模型目录与配置（带 `?conversationId=`）；设置页存了或移除了某家发 `awd:own-ai-accounts-changed`，左下角与各对话跟着变。

- 套餐用量（`utils/planUsage.js`）：只在左栏底部、正在用 ChatGPT 套餐时显示，数字来自桌面端 `host.ownAi.planUsage()`。没读到、已过恢复时间、老桌面端没有这个方法：**什么都不放，不放空条**。用到 80% 起把恢复时间一直写出来，这时不画条（画了账户名会被挤成几个字母），其余放在悬停里。

### 对话标签
- `components/firm/FirmChatTabs.vue`，只在事务所。主对话的放进 `ChatInterface` 的 `title` 插槽。存 sessionStorage `awd_firm_chat_tabs`，每个案件各记各的，最多 12 个。
- 「×」只拿走标签，不删对话，在跑的接着跑。收起并排的一格前 `dropFirmPane` 要先 `handOff`，正在改的文件才改得完（见 ref/ai-doc-bridge/edits-while-away.md）；新增收起一格的路都要经过它。关当前的要先把旁边那条打开（`loadHistoryChat` 返回 false 就都留着），不能先拿走标签。
- 已经在某一格标签里的、别的案件的对话，不进主对话这一排。
- 并排的每一格也有自己的一排，记在 `firmPanes[].tabs`，不存盘。这一格换成哪条一律走 `showInFirmPane`：它同时记标签、换别的案件的标题和只读；直接改 `pane.conversationId`，标题就会留成上一条的。
- 别的案件的标签标题来自 `pane.chats`，开这一格时就取（`loadFirmPaneChats`）。
- 关最后一个标签就是关这一格；「⋯」里另有「关闭这一栏」。

### 当前格与拖标签
- 当前格是最后点过、或光标在里面的那一格（`firmFrontKey`，null 是中间的主对话）。照 Orca 不画亮边框，只把其余几格的选中标签变淡。
- 左栏点的对话、左栏「＋」新开的，放进当前格，前提是当前格就是那个案件的；否则进中间。已经开着的只聚焦过去。
- 后退前进只记主对话，走之前先把当前格设回主对话。
- 拖标签照 Orca 的 `tab-drop-zone.ts`：标签排里是排次序，一栏左右各两成宽是在那一边新开一栏，中间是并进那一栏。我们只左右分，最多三格；中间主对话的左边不能开。
- 对话不换案件：别的案件那一栏不收，只能在它旁边开。没说第一句的新对话不能拖；要收起的格里有没发的话先问。
- `firmTabDrag.js` 零 import。`firmLayout.js` 被两份测试以 data: 地址载入，再加相对 import 要在 `firm-layout`、`firm-chat-tabs`、`firm-tab-drag` 三份测试里一起换成 file: 地址。

### 开始页（空对话）
- `FirmStart.vue` 放进 `ChatInterface` 空状态：标题、一排「在哪里办」、输入框、常用任务。「直接聊」落在临时工作区；当前案件的签再点一次就是直接聊。写了一半的字跟着走（`moveFirmDraft`）。
- ⌘／Ctrl＋数字按签的位置选，只在这一屏露着、焦点不在右侧文件里时接管。露出哪几个案件由 `startMatters` 定，其余进「还有 n 个」。
- 发出第一句时输入框从中间滑到底部；打开旧对话、减少动效时不做。

### 宽度
- 并排的每条对话最窄 264px，文件列最窄 380px，放不下时中间横滚。事务所页面同时带 `chat-mode`，**写宽度规则时选择器要比 `.chat-mode.chat-canvas-open .workbench-main > …` 那条更具体**，否则会被它的 340px 盖住，1280 宽时右侧被切掉。
- 三种线都能拖：左栏右边、各格对话之间、对话和文件之间。双击复位，左右键一步 16px。没动过时对话各 1 份、文件 1.4 份，按份数分，窗口变大变小跟着变。
- 左栏、文件清单、文件那几份存本机 `awd_firm_widths`；各格对话之间的比例只在内存里。
- 拖的时候直接写元素的宽，松手才换成份数。拖动中 `resizing.active` 为真，文件里的 iframe 才不会吞鼠标。另外两种布局不写这些行内样式。
- 输入框底栏再窄只缩模型名，右边一组不盖住左边的按钮。
- 模型名后面跟着思考深度，「自动」时不写；点开模型清单，底部一行可改。只在当前模型带 `efforts` 时出现，只有事务所有，另两种布局不带这个字段（`utils/reasoningEffort.js`、`ComposerModel.vue`）。

### 窄图标栏与后退前进
- `FirmRail.vue` 的条目来自 `firmRailItems`；插件列在左栏的位置，详情开在右侧。账户入口在它底部，所以事务所里顶栏不再放账户入口。
- 后退前进只记在内存里，最多 50 步；快捷键方向随 RTL 翻转。

### 快捷键
- 只在事务所生效，Mac 用 ⌘、其余用 Ctrl：K 搜索（左栏收着先放出来），N 在当前那一格的案件里开新对话，L 开关右侧，⇧↑／⇧↓ 上一条、下一条。认键和让位规则在 `firmKeys.js`，接线在页面的 `_ideKeymapHandler`。
- 上一条、下一条走 `FirmSidebar` 的 `stops()`：助理在前、对话在后，只算露着的，到头绕回。搜索时回车打开第一条。
- 光标在右侧文件里打字时全归文件（编辑器在 iframe 里，本来就收不到；助理页的输入框不算文件）；弹窗开着时不接；框里写了字时 ⇧↑／⇧↓ 留给选字。
- ⌘⇧N 一直是菜单里的「新建项目」，没有另给「直接聊」。

### 展开的步骤
- 事务所里步骤行更轻（`project-overview.scss` 末段）：没有底色，做完的不写「已完成」，出错和进行中照写，复制按钮指到那一行才出来。结构和类名仍是 `ProcessCard.vue` 那一份，另两种布局不变。
- 收起的那行点开后直接列每一步，里面不再写第二遍总述（`RootBubble.vue` 的 `isSpread`，三种布局都一样）。
- 回答下面的按钮在事务所里没有边框，只留图标，文字留给读屏和悬停提示；「用到文档」照旧写字。

### 验证
`node --test tests/firm/*.test.mjs tests/project-home/chat-mode.test.mjs tests/project-home/chat-opening.test.mjs`、`npm run check:nav`、`npm run check:emits`。改左栏或并排时，浅色、深色、窄窗口各看一遍真界面。
