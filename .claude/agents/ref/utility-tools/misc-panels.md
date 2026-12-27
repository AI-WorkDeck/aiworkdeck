# utility-tools / 工作记录、下载、变量库与可选软件

从 `.claude/agents/utility-tools.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 分组清单（前端组件 / desktop 宿主 / 后端 API 三层）（节选）

**工作记录（`utils/activityTracker.js`，dev-board#1713）**：录制开关全局持久化（uni storage `awd_work_log_recording`）；
**默认开启**（dev-board#1890）：键不存在（uni 回 `''`）= 从没选过 → 落盘 true 并置 `awd_work_log_recording_notice=pending`，
工作台 `startActivityTracking` 经 `takeDefaultOnNotice()` 弹一次说明（在哪里关）；关过的存 false，升级后保持关、不弹。
**客户账号不做工作记录**（dev-board#2665）：工作台 `onLoad` 按 `isClientView` 挂起采集，`startActivityTracking` / `toggleRecording` 不再开启，两个键不看也不改。
只上报 OPEN_FILE / OPEN_URL 会话（旧的 WORK 整段计时已删）。空闲：连续 5 分钟无动作算空闲，整段从 duration 扣掉，
metaInfo 追加 `IdleSegments: <开始毫秒>-<结束毫秒>;...`，`PersonalWorkLogPanel` 解析展示并把空闲加回开始时间。
动作信号 = 宿主 DOM 键鼠事件 + 桌面端每 30 秒 `host.app.getPresence()`（IPC `checkba:app-presence`：主窗口
`isFocused()` + `powerMonitor.getSystemIdleTime()`）。**不许再用宿主 window blur**：编辑器 webview / BrowserView
获得焦点就会触发。页面 onHide 只 `flushActiveSession()`，不关录制；`/api/activity/history?from&to` 默认本月，
有范围时上限 5000 并回 `truncated`。回归 `npm run test:work-log`、`UserActivityLogServiceTest`。
带 `projectId` 的上报只收本人能读的项目（不收的照常回成功），`projectName` 只给本人现在能读的项目；桌面端（`security.local-mode`）
不看这两条。收藏同口径：`POST /api/projects/{id}/favorites` 要能读该项目（客户成员可以），`/api/favorites/my` 的 `projectName` 读不到时为 null。
回归 `ProjectScopedRecordsTest`、`DesktopScopedRecordsTest`。
**下载**：`DownloadList.vue` 是**孤儿组件**（全仓库无引用、未挂载）；文件下载实际走 FileController `GET /api/files/{fileId}/download`。
**插件导出 `files.download`（表格化审阅 film round 1 #14）**：`PluginPane.saveDownload` → `utils/hostDownload.js` 的 `runHostDownload`：
先 `host.fs.setNextDownloadFolder(项目根, 文件名)`（IPC `fs:setNextDownloadFolder`，主进程核实是已存在的绝对目录；每次导出登记一条 `{token, filename, dir}`，will-download 按文件名认领最早一条、两分钟过期，done 回报带 `token`，`watchDownloadDone(fs, name, {token})` 按 token 认领——不要改回单槽位/按文件名认领，并发同名导出和中间插进来的浏览器下载会串，review-2409 #8），
再订阅 `checkba:download-done`、click，**等对话框有结果才回复插件**（取消回 `cancelled`、失败回 `download_failed`；超过 50 秒先回 pending，避开 SDK 60 秒超时）。
存好由宿主弹选项表「已保存到：路径」+「打开 / 在访达中显示」，经 `fs:actOnSavedDownload` 执行——只认 `export-download.js` 记下的 completed 存盘路径，「打开」另限 xlsx/docx/csv/pdf。
网页版无回报，立刻回复且不说「已保存到」。回归 `frontend/tests/plugin-sdk/download-save-flow.test.mjs`、`desktop/tests/plugin-download-folder.test.js`。

## 变量库（2026-08-27 已前端隐藏，dev-board#216）

维护者裁决「不稳定、不好理解，干掉」，执行口径是**前端隐藏、深层保留休眠**（拆除
牵连 LOWA 变量书签胶水，风险大于收益）。隐藏的唯一开关是
`config/panelRegistry.js` 摘掉 `'variables'` 条目 + `config/commands/view.js` 摘掉
`view.toolVariables` 菜单项（`menuCommands.js` 的 `toolVariables` 状态键同删）——
底栏 tab、三档停靠、菜单、状态条入口全部随之消失，存量 `awd_panel_docks` override
由 `sanitizeDockOverrides` 自动清掉。

**仍然活着、动别的功能时别误伤的休眠件**：
- `project-overview.vue` 三处 `VariablePanel` 宿主是**不可达死分支**（left/bottom/right
  host 的 `=== 'variables'` 判断永远不命中），import 与 `getLibreVariableBridge` /
  `handleOpenCreateVariable` / `handleSyncVariable` 三个方法都还在；
- `/pages/variable-library` 独立页仍可直链打开（app-e2e J7 钉着它能渲染）；
- 后端 `/api/variables*`、`/api/file-variables` 端点与数据表原样保留（用户数据不动）；
- LOWA 变量书签胶水（`libreofficeExecutorClient.js` / `office_thread.js` 里的
  variable 函数）一行没动——引擎胶水是高危区。

恢复 = 把注册表条目与菜单项加回来；彻底拆除 = 以上清单倒着清，并同步
`tests/panel-dock/dock-resolve.test.mjs`（已按隐藏后的成员改写）与 e2e J7。

## 可选本地软件检测与安装引导（dev-board#1416，2026-10-21）

`ExternalDependenciesPanel` 明确软件均可选，按用途显示；AVAILABLE 是已安装且探测成功，Docker 的 DAEMON_UNAVAILABLE 是已找到 CLI 但服务未就绪，不要求重装。MISSING 只说未找到可用程序，不断言磁盘上未安装。腾讯会议桌面 App 不等于 CLI。`TmeetCliService.probeCliStatus` 区分 AVAILABLE/MISSING/RUNTIME_MISSING/FAILED/TIMED_OUT，探测仅 `--version`，不读授权。

`TmeetCliLocator` 在 Unix 检查 Node shebang，解析配置、脚本同目录、PATH、用户 `.local/bin`、Homebrew 的 Node 绝对路径；运行、授权与检测共用前缀，不加载 shell 配置。本机 `env PATH=/usr/bin:/bin ~/.local/bin/tmeet --version` 确认原有 npm 入口因找不到 Node 返回127；修复夹具验证脚本旁 Node 在精简 PATH 下被使用；另用编译后的生产定位器在同一精简 PATH 执行本机 `--version` 返回0，未读取授权或安装软件。Windows 仍保留参数数组与 shim/包路径校验。

安装指引核验来源（2026-10-21）：腾讯官方 https://github.com/TencentCloud/tencentmeeting-cli#安装 的 `npm install -g @tencentcloud/tmeet`，前置 Node.js LTS；LibreOffice https://www.libreoffice.org/download/ 保留官方选择系统/架构的下载页；Docker https://docs.docker.com/desktop/setup/install/mac-install/ 与 https://docs.docker.com/desktop/setup/install/windows-install/ 的 main/{arm64,amd64} 官方安装包链接（Windows ARM 按官方标明抢先体验）。打开页面/复制命令不表示安装完成，回到页面重新检测。所有按钮只响应用户点击，不后台下载或安装。

回归：`TmeetCliLocatorTest`、`TmeetCliServiceTest`、`ExternalDependenciesControllerTest`、`PythonToolsDockerProbeTest`、`LibreOfficePdfConverterTest`；`tests/external-dependencies/preparation.test.mjs` 与 `preparation-ui.mjs`。UI/API 与剪贴板均用替身；不代表 Windows 真安装、Docker 服务启动或腾讯账户授权已实测。
