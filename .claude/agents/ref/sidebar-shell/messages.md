# sidebar-shell / 消息入口与手机收件

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 全局消息入口（dev-board#1490，2026-10-26）

消息中心入口在顶栏右上角 `AccountEntry.vue`：已登录头像显示未读数字（超过 99 显示 `99+`），下拉首个动作是「消息中心」。消息来自现有 `messageCenterTab.js` 轮询；来源暂不可用时不能把未读归零，未知且部分失败显示 `·`，并保留不可用说明。余额/宽限提醒小点与消息角标共存。未连接统一账户时，登录按钮旁仍提供消息图标，因为受邀 DD 连接可独立于统一账户使用；旧 CLIENT 视角仍不开放消息入口。

头像动作直接调用 `openMessageCenterTab`，沿用跨左右窗格的单例标签，不切换或展开左栏。`messages` 不再属于 rail / 无项目左栏白名单；旧有项目 `leftPaneKey=messages` 迁移成 `files`，无项目恢复默认空面板并收栏（#1582）。`MessageCenterPane.vue` 保留对话、通知、待处理分类及原业务跳转；阅读不替代业务确认，项目切换仍走落盘出口，账号切换仍清除旧内容和迟到响应。「去处理」指向已安装但限项目使用的插件、而当前没开项目时，`openMessageTarget` 抛带 `projectRequired` 的错误，面板显示「请先打开一个项目」并给「打开项目…」按钮（`openProjects` prop = `openProjectsPane`）；只有插件确实不在可用列表里才说「尚未安装或启用」（QA D3，`tests/messages/message-navigation.test.mjs`）。对话里的「邀请码」不再一键签发成员码，见 ref/plugin-system/project-im.md 的 QA D1 段。

验证：`node --test tests/messages/*.test.mjs tests/account/account-entry-account-changed.test.mjs`（`frontend/`），`npm run check:nav:full`。头像浏览器测试使用实际组件与单例方法、合成账户状态，隔离夹具把 uni `tap` 映射为 H5 点击；不代表正式 Electron 客户端、真实账户或跨设备已验。

### 工作台底栏手机收件（dev-board#1171）

`MobileReceiveStatus` 位于底栏 spacer 之前，桌面态常驻（含无项目态），点击展开本机收件详情；不依赖左栏面板或当前项目。设备完整 ID 与当前项目编号/本地路径用于和手机核对同名项目；列表为全设备最近 100 件本次运行记录。新收到且保存完成的当前项目资料抛 `received`，工作台直接调用已挂载的 `fileTree.loadFiles()` 刷新目录（dev-board#1437）。不能接到 `onVersionReloadFiles([])`：它只重载指定的已打开文档，空编号数组会直接返回。树未挂载时跳过，重新挂载会拉取最新目录；不重载正在编辑的文档。后端定时取件、状态生命周期和验证边界见 ref/mobile-sync/receive-status.md 的 #1171 节。回归除 `tests/media/mobile-receive.test.mjs` 的事件绑定外，`tests/mobile-receive/ui.mjs` 必须验证保存后目录自动出现、展开日期文件夹能看到照片；只验证收件提示不代表资源管理器已刷新。
