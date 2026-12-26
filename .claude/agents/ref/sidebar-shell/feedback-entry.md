# sidebar-shell / 反馈面板入口

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 反馈面板与外壳的接缝（2026-08 立，2026-09-21 入 rail）

反馈面板**不在页面树里**：`App.vue onLaunch` 经 `utils/feedbackWidget.js`
在 `<body>` 下单独 `createApp` 挂一个实例（因此天生免疫下面那条页面栈多实例地雷）。
它与外壳的接缝：① `utils/overlayState.js` 的 `globalOverlayActive` 被
`desktopOverlayActive` 或进去（面板自己不调 `setViewsVisible`，否则和那个 watcher 抢
BrowserView 显隐）；② admin 页新增 nav key `feedback`（用户反馈看板）。详见
`.claude/agents/feedback-optimizer.md`。

**入口在 rail 底部，全局不再有浮球（dev-board#755）**：原来右下角那颗可拖动的浮钮
（`.awdfb-launcher`）撤了——维护者判词「整个界面浮球太多、看起来非常混乱」。现在三处入口：
工作台 rail 最底下那个图标（`GLYPHS.feedback`，`@tap="openFeedback"`，排在成员堆叠之后、
**不按 `isClientView` 收**——客户也该报得出问题）、项目列表页页头的「反馈」按钮
（那页没有 rail，而它是启动的唯一落点；浏览器端没有应用菜单，这里没入口就等于报不了问题）、
桌面应用菜单「帮助 > 报告问题…」。三处都调
**`utils/feedbackWidget.js` 的 `openFeedbackWidget()`**（内部 `uni.$emit('awd:open-feedback')`）——
面板是 body 级单例，页面组件够不到它的实例，**别各写各的 `uni.$emit`**。
面板本身跟着钉在窗口左下角（`left:58px` = rail 50 + 8，`bottom:34px` 让开 26px 状态条），
不可拖动、不持久化位置；「浮钮避开主操作区」那套让路机制（`utils/keepClear.js` +
`data-awd-keep-clear`）随浮钮一起删了。
护栏 `frontend/tests/feedback-widget/rail-entry.test.mjs`（`npm run test:feedback-widget`，已进 CI）
钉着「浮钮与拖动一行都不许回来」。
