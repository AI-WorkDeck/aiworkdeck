# 第三种布局「事务所」

> 从 `.claude/agents/sidebar-shell.md` 的索引进入。

## 事务所布局（dev-board#3182）

`viewMode: 'firm'`，与 `chat`、`ide` 并列。左栏上半是助理、下半是案件，案件下是它的对话；中间是对话，最多并排三条；右侧是文件清单或打开的文件。主屏沿用对话布局那一套（`isChatMode` 在 `firm` 下也为真），只有左栏和下面列出的几处不同。对外名字只写在 `workbench.firm.mode`。

| 文件 | 管什么 |
|---|---|
| `pages/project-overview/firmLayout.js` | 页面这一侧：并排的对话、右侧文件、默认布局、老用户提示。照 `headerFold.js` 展开进页面 |
| `pages/project-overview/chatMode.js` | 布局取值、`resolveLayoutDefault`、`resolveInitialViewMode` |
| `components/firm/FirmSidebar.vue`、`firmModel.js` | 左栏。状态、排序、搜索、展开都是 `firmModel.js` 里的纯函数 |
| `components/firm/FirmChatPane.vue` | 并排的一格：自己的 `ChatInterface`，自己取历史 |
| `components/firm/FirmStart.vue`、`FirmFiles.vue` | 空对话里选案件；右侧文件清单 |
| `components/AwdFold.vue` | 展开收起的动效，减少动效时直接切换 |

### 默认布局
- 新用户默认事务所，用过的人仍是工作台并只提示一次。判断只做一次，存 `awd_layout_default`；`USED_BEFORE_KEYS` 里任何一样有值就算用过。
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
- 透传给 `ChatInterface` 的事件不写进 `FirmChatPane` 的 `emits`，写了就到不了页面。

### 另一个案件的对话并排开着
- `firmPanes[].matter` 有值就是别的案件（`{ id, name, title, sourceChannel }`），能看能聊，**但绝不执行编辑器指令、不接当前案件的文件**：编辑器里开着的是别的案件的文件，放行就会改错案件。
- 指令一律先过 `handleFirmPaneAction`，当场回绝并告诉模型原因，不进 `handleClientAction`；`openChats()` 不含这些对话。给并排的对话新增事件时，先想清楚别的案件该怎么办。
- 只收电脑里拖进来的文件。导出存进它自己的案件。点文件、点「打开这个案件」都整页换过去（`goFirmPaneMatter`）。
- 标题和只读不在 `chatHistoryList` 里，由 `refreshFirmPane` 单独取。

### 换案件时带过去什么
- 换案件仍是整页重开（`leaveWorkbench`），只在事务所布局里带东西。代码在 `matterHandover.js`，存 `sessionStorage` 的 `awd_firm_handover`；带 `owner`，换了人登录就不认。走不成时用 `saveHandover()` 返回的函数还原。
- 并排的几格：新页面在打开对话之前 `restoreFirmPanes` 接回，用一次就清；是不是「别的案件」按新案件重新判断，放到中间的那条不再并排，没说过话又没写字的空格子不带。
- 没发出去的字和文件附件按「案件/对话」记，再打开那一条时放回。框里已有字、只读对话都不放，也不丢。刚按了发送、还没回执就换走的，先等它送到（最多 3 秒，`waitForSends`；从按下算起，存盘、传图那几步也算；用户自己按的发送都走 `sendDraft`）：离开会断开请求，框也要有了回执才清。**粘贴的图片不带。**
- 临时项目和空对话换案件的草稿仍走 `chatDraftCarry.js`，两条路不要合用一份存储。
- 离开前只在「这个案件的对话在跑，而且这一轮已经动过这里的文件」（`_agentTouched`）时问一句。只在回答的不问，后端会接着跑。限度：离开之后才开始要改文件的那一轮，会因为没有编辑器而改不成。
- 左栏首帧用上一页留在内存里的清单（`FirmSidebar.vue` 的 `lastPage`，同样按人核对），新清单回来再换掉。看过的案件换走后照旧展开，也记在这里，重启就不算；用户自己收起过的以 `awd_firm_open_matters` 为准。

### 数据
- 左栏平时每 6 拍取一次 `GET /api/ai/conversations/recent`（各案件最近几条和总数），中间几拍只取正在看的、点开了全部的、正在回答的案件。窗口看不见时不取。
- 「未读」只存在本机（`awd_firm_seen`）。第一次用时把以前的对话都当看过。
- 其余本机记录：`awd_firm_open_matters`、`awd_firm_assistant_height`、`awd_firm_ai_entry_hidden`。

### 对话的改名、置顶、删除
- 入口是对话行右侧的「⋯」和右键，菜单复用 `TabContextMenu`，保存与确认框复用工作台原有的 `saveConversationTitle`、`togglePinConversation`、`confirmDeleteConversation`。别的案件的对话也能改。
- 改名途中左栏不轮询，免得输入框被刷掉；做完或失败都按后端重取。
- 删的是「正在打开、还没换上来」的那条时，先取消打开，再退回屏幕上那条。

### 正在用的 AI 账户
- `components/firm/AiAccountSwitch.vue` 用在两处：左栏底部、输入框里模型名旁边（`compact`）。状态是模块级同一份（`utils/ownAiSwitch.js`），只取一次，没人看着就不重试。
- 读不到正在用哪个时写「AI 账户」，选着的账户用不了时标红要用户重选，两种都**绝不显示成官方**；换账户只在用户点了之后发生。
- 一个都没接：左栏底部是「接入自己的 AI」，输入框旁不显示。网页版、服务器版（404）、非管理员（403）整处不显示。
- 换成后发 `awd:ai-config-changed`；设置页存了或移除了某家发 `awd:own-ai-accounts-changed`，左下角跟着变。

### 验证
`node --test tests/firm/*.test.mjs tests/project-home/chat-mode.test.mjs tests/project-home/chat-opening.test.mjs`、`npm run check:nav`、`npm run check:emits`。改左栏或并排时，浅色、深色、窄窗口各看一遍真界面。
