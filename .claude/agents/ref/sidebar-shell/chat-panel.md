# sidebar-shell / 右栏 AI 面板：历史下拉与导航列

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## project-overview.vue 内部地图（4939 行，主战场）（节选）

**AI 历史下拉（`.ai-dropdown-panel`，dev-board#796）**：顶部过滤框 + 每行悬停出「重命名 / 置顶 / 删除」。
- 过滤是**纯前端**的（computed `filteredChatHistoryList`，标题 + 末条预览子串匹配，忽略大小写），不发请求。
  **只影响展示**：`historyBadge`、未读判定、深链查找读的都是全量的 `chatHistoryList`，别改成读过滤后的那份。
- 三个端点后端一直都有（`AiChatController` 的 `POST /conversation/{id}/title`、
  新增的 `POST /conversation/{id}/pin`、`DELETE /conversation/{id}`），F10 说的「用户改不了标题」
  是**前端没接线**，不是能力缺失。
- **行内操作必须 `@tap.stop`**：整行点击就是打开会话，不拦住的话点「删除」会先把它打开一遍。
- 重命名是行内 input：`:maxlength="60"`（后端校验 1-60），提交走 `@confirm` + `@blur` 两个入口，
  所以 `commitRenameConversation` 自带防重入（回车之后紧跟一次 blur）；取值优先读事件自带的
  `detail.value`——uni 的 v-model 有 100ms 节流，打完字立刻回车时 `renameDraft` 还是旧值。
- 置顶排序**在后端做**（`ProjectAiMessageService.listConversations` 稳定排序，置顶项在前），
  前端只渲染 `chat.pinned` 标记并在切换后重拉列表，不自己排。
- 删除确认框要写明「产物与检查点不随删」（后端 `deleteConversation` 只删消息本体）。
  删的是当前打开的那条时，页面与 ChatInterface 都要回到空会话——留在原地会是一个指向已不存在
  会话的空壳，再发一条消息还会把它复活。

## AI 面板里的钢琴键导航列（2026-09-22，dev-board#791）

长会话（律师一轮尽调常有二三十问）靠 `components/AgentMessage/ChatTurnRail.vue` 变成可寻址的：
贴在 AI 面板消息区右缘的一列 12px 刻度，每轮一格，hover / 键盘聚焦展开成 200px 浮层逐轮列出提问。
**它在 AI 面板内部，不是工作台的第五列**——面板默认 360px、下限 240px，再切一列会把正文压到 200 以下。
数据与跳转契约见 `.claude/agents/ref/ai-chat/chat-ui-rendering.md` 的「钢琴键会话导航」，外壳这一侧只有三条：

- **它需要一个可定位的容器，而滚动容器自己给不了**：`.message-list` 没有 `position: relative`
  且 `overflow-y:auto` + `overflow-x:hidden`，`.message-list-content` 再叠一层 `overflow:hidden`——
  绝对定位的浮层挂在里面会随内容滚走、展开的部分被两层 overflow 裁掉。所以 `ChatInterface.vue`
  给 `.message-list` 加了**兄弟包裹层 `.message-area`**（`position: relative; display: flex;
  flex: 1; min-height: 0;`），rail 与 `.message-list` 是它的两个 flex 子元素，浮层按 `.message-area`
  定位。形制与同文件 `.return-to-latest`（挂在滚动容器之外）同源。
- **静息刻度占一个真的 12px 列，不覆盖在消息上**：覆盖会把 `.message-list` 右缘的滚动条一起吃掉
  （macOS 的浮层滚动条就在那条线上，点不到）。展开层才是 `position: absolute` 的覆盖层，
  `max-width: calc(100% - 12px)` 让窄面板（<300px）自动收窄——**百分比按 `.message-area` 算，
  这就是浮层必须挂在包裹层而不是 12px 的 rail 根节点上的原因**。
- **z-index 6**：历史上是为了盖住 `.return-to-latest` 的 5。dev-board#870 起 `.return-to-latest` 已改成 `.message-area` **之下**的常驻留白带（36px，在流内、无 z-index），两者不再重叠，6 保留无害。

改这块时 `node tests/chat-presentation-ui/run.mjs` 有一整段真渲染断言守着（刻度数 = 用户轮数、
点第 N 格后那一轮进视口顶部、滚动时当前轮跟随、单轮不渲染、键盘 Enter 可跳、窄面板浮层收在消息区内）。
