# plugin-system / 腾讯会议插件与 CLI

从 `.claude/agents/plugin-system.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 腾讯会议 CI 契约（dev-board#1129）

- `backend/skills/tencent-meeting/skill.yml` 保留 `restrict`；会议素材读取、纪要产出和任务工具之外，文档基本编辑面同时列 LOWA 与 Office/WPS 对等工具，由 `ClientCapabilityService` 按客户端过滤。`BuiltinSkillsTest.tencentMeetingKeepsEditingToolsForTheCurrentHost` 验证两端可见性，`scripts/check-tool-parity.mjs` 守工具对等。
- `TmeetCliServiceTest` 在 `ProcessBuilder` 边界模拟进程，验证可用/缺失/非零退出/超时及登录状态解析，不依赖机器安装 tmeet 或用户登录；不要把真实账号状态当作单测前提。
- `TencentMeetingRecord` / `TencentMeetingSyncConfig` 的 `@Table` 索引必须用 `user_id` / `start_time` / `project_id` / `record_file_id` 物理列名；`EntityIndexColumnNamingTest` 会实际检查 H2 列与索引，不能只验证 Repository CRUD。
- 验证：JDK 21 下 `cd backend && mvn test -Dtest='TmeetCliServiceTest,TencentMeeting*Test,BuiltinSkillsTest,EntityIndexColumnNamingTest'`；仓库根目录 `node scripts/check-tool-parity.mjs`。

## 动态腾讯会议插件授权（dev-board#1495/#1496，2026-10-26）

当前市场插件位于 `official-plugins/tencent-meeting`。opaque iframe 内复制链接先在点击事件中同步执行，并核对复制结果；不可因浏览器提供 Clipboard API 就假设写入成功，也不把短期授权 URL 存入剪贴板历史。授权进程存活时不启动 `--version`、`auth status` 或其他 CLI 命令，以免争用 CLI 凭据锁。宿主内跨插件重扫只共享进程 PID/启动时间；授权 URL 仅保存在原实例内存，新实例不能取消旧授权。前端遇到 pending 恢复轮询并允许继续授权；跨重扫取不回链接时提示回原浏览器完成。验证为插件 Java/前端套件与 `tests/auth-copy-browser.mjs`（真实 Chrome、合成服务和隔离剪贴板）。本契约不保证外部应用同时运行 CLI 的互斥；真实 OAuth 与 Windows 实机需另行验收。

### 腾讯会议插件自动同步（1.1.0，问题 28/30，dev-board#1713）

**1.1.5 起（dev-board#1888）面板关着也跑**：plugin-api 新增 `PluginHost.background()`（宿主 `PluginBackgroundService`，登记存 `system_setting` 的 `plugin-background.registrations`，每 5 分钟按登记的用户/项目经 `ToolRegistry.execute(..., "plugin-background")` 调插件声明的工具，与面板直调同链路；插件停用跳过、失权/工具不再声明则删登记）与 `PluginHost.tasks()`（走 `HostServiceRegistry` 的 `calendar.create`，需 manifest `tasks` 权限）。插件在 `config` 切开关时登记/撤销、`autosync` 每次对齐（内存记上次状态免得每轮写库），面板语言随参数带入；`archive()`（手动导出与自动同步共用）把智能纪要 todos 建为项目事项，键 = sha256(meetingId+内容+负责人) 存在 `archived.tasks`，跨重同步保留。旧宿主（default 方法抛 UnsupportedOperationException）退回下述面板驱动。测试：`PluginBackgroundServiceTest`、`PluginHostImplTest.backgroundUsesTrustedIdentity/tasksRequire…`、插件 `TencentMeetingToolsTest.backgroundSchedule…/archivedActionItems…/taskFailure…`。以下为 1.1.0 原机制：
开关 `config.autoSync`（state.json，按用户/项目，默认 false）。插件 SDK 与 `plugin-api` 没有定时调度、插件自建线程访问宿主会抛 `IllegalStateException`，所以由面板驱动：面板（sidebar/workspace 任一开着）读到开关为真时立即调用一次 `tencent_meeting_action("autosync")`，之后每 60s 再调；后端按 user/project 节流 5 分钟（`AUTO_INTERVAL`，可注入 `clock`）、同一时刻只跑一个 `tencent-meeting-autosync` 任务。任务与手动 sync/export 共用 `startJob` + `lock(scope)`，CLI 仍经 `NativeRunner` 的进程级 `COMMAND_MONITOR` 串行；先查 `loginPending` / `--version` / `auth status`，不满足即记 `state.auto.result=cliMissing|notLoggedIn` 后返回（面板只显示一行状态，不弹窗）。同步窗口 1 天、合并模式（不删旧列表）；对本轮出现、`recordFiles` 非空且无 `archived` 标记的会议走与「导出到项目」同一个 `archive()`（写「<标题>-逐字稿.md」并标 `archived`，手动导出也标；手动 sync 重建条目时保留该标记 = 去重依据），再用 `host.llm()`（辅助模型，与面板手动纪要/待办同一套指令）写「-会议纪要.md」「-待办.md」，LLM 失败只计 `aiFailed`。材料未就绪的会议不标记、下轮重试。只在面板开着时运行；关面板/退应用期间结束的会议在下次打开面板时补（仍限 24 小时）。测试：`TencentMeetingToolsTest.autoSync*`、`manualExportAndResyncCountAsAlreadySynced`、`aiFailureStillArchivesAndIsReported`，`tests/web-panel.mjs` 末尾 auto sync 五条。

## 内置腾讯会议面板契约（dev-board#1197，2026-10-11）

用户截图对应旧内置TencentMeetingPanel，并非动态market插件。认证POST `/api/tmeet/auth/login-start`，状态字段为loggedIn/userName/cliAvailable；不存在`/auth/login`，错误请求会落到NoResourceFoundException。退出data=false不表示断开。同步POST `/sync` 的projectId/force在query（Controller @RequestParam）；两个AI材料端点minutes-prompt/todos-prompt为POST，取data.prompt字符串。失败不能伪造提示词或成功状态。

面板统一消费awd语义token，搜索宽度100%/控件高度32px、触控至少48px，未知连接组件状态不启用连接。连接组件缺失、配置/列表读取失败有本地可操作说明；公共开关/选择器具可访问名称。验证见frontend/tests/tmeet/tmeet-panel-contract.test.mjs。QA隔离后端实读status/config/list通过；QA未装CLI，未声称完成供应商OAuth与真实同步。

### 删案卷与再次同步（dev-board#3032）

归在案卷下的逐字稿（`tencent_meeting_record`）随案卷删；同一事务里 `ProjectService.rememberDeletedMeetings` 把「用户 + recordFileId」记进 `tencent_meeting_deletion`，之后的自动和手动同步都跳过，回包 `deletedCount` 说明有几场。只有 `/sync?reimport=true` 才导回来，成功入库就去掉记号；面板目前没有这个入口。没归到案卷的记录不动。同步边下载边写，写库一律走 `store()`：在案卷锁内核对案卷和这一行都还在。`linkProject`、`exportToProjectDoc` 在权限检查之后还要 `requireStillThere`；后者放在 `createFile` 之后（它在云端先锁所有者再锁案卷）。已知边界：导入进行到一半时案卷被删，那一场没有记号，下次自动同步会当作「未归案卷」导入。回归 `TencentMeetingDeletionTest`、`TencentMeetingDeletionPostgresTest`。

市场插件另在本机数据目录存会议列表和同步设置：`plugin-data/tencent-meeting/users/<用户>/projects/<案卷>/state.json`。删案卷时由宿主的 `PluginCaseFiles` 找到这个案卷那一层（途中任何一层是软链接都不进去），`ProjectCleanupService` 在提交后删，删不掉的留记录、每分钟再试，删除接口回 `data.pluginFilesLater`，界面告诉用户；同步任务可能在删完后才写完，`PluginJobService` 在任务结束时核对案卷，不在就调 `ProjectCleanupService.cameLate` 清掉并再照看十分钟。插件改 `statePath` 时要一起改 `PluginCaseFiles`。回归 `ProjectDeleteCoverageTest`、`PluginJobServiceTest`。

## 会议与侧栏面板体验（2026-10-27，#1534/#1535/#1537）（节选）

腾讯会议声明 sidebar/account 与 workspace/meetings 两个视图，复用同一可信入口；PluginPane 握手 `context.surface` 区分 `sidebar`/`workspace`，未提供时插件保留 combined 兼容。左栏只处理账号授权及同步范围，工作区为可搜索会议列表与正文双列，620px以下在列表/正文间返回；正文、列表独立滚动，纪要/待办/导出操作常驻。重新聚焦只后台检查授权，不锁按钮或重建列表；同步与刷新列表仍是明确操作，不能在登录锁持有期间并发 CLI 调用。测试 `official-plugins/tencent-meeting/tests/workspace-browser.mjs` 使用真实sandbox iframe/SDK与合成接口。
