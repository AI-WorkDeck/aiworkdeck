# sidebar-shell / 业务侧栏插件与入口声明

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 业务侧栏真实插件迁移（#1340，待发版）

8个业务包为search/voice/desensitize/litigation-visual/calendar/favorites/clipboard/insight；tmeet由已有tencent-meeting包承接。布局从manifest contributes.views解析，动态PluginPane承载sidebar/workspace，global无项目可开，project受项目/CLIENT门控。源在frontend/plugin-app，构建npm run build:plugins；npm run build:h5先构建8包。业务服务桥分pluginBusinessServices/pluginCollectionServices/pluginVoiceServices/pluginInsightServices，账号与本机设备仍在宿主。日历深链转插件workspace视图，保留task/file/focus过滤。核心保留home/files/dev/market/version/staging/members及受限CLIENT dd-files；projects入口于#1582迁到欢迎目录，详见PLUGIN_SPEC §17盘点。验证除了单元测试还需真实Uni+opaque sandbox：ES模块静态资产需要仅plugin-web路由ACAO:*；不增加allow-same-origin或unsafe-eval。


## 插件与客户协作导航的层级（dev-board#1493/#1494）

通用 `PluginWorkspaceSummary` 以一行工作区导航显示 `workspaceTabState`（当前显示/已打开/打开），简介默认折叠，业务阶段与 AI 动作保留为轻量行。客户协作使用相同导航方式，左栏和中栏名称一致；不再重复大介绍卡与“打开工作区”按钮。状态读取真实左右窗格，定位隐藏右分屏中的已有插件时恢复 splitMode；不创建重复实例，不令普通切标签自动切左栏。回归 `plugin-workspace-tabs` / `dd-client-i18n`。

消息会话与项目沟通插件把上下文、过程状态、附件、输入和发送包在同一输入表面，内部不重复加框；保留云端处理范围与原有发送、附件和重试逻辑。项目沟通实测须使用真实 SDK/opaque iframe，见 `official-plugins/project-im/tests/agent-browser-sandbox.mjs`。全局消息页及入口重整由 #1490 / PR #1223 承接，勿回退它的布局。

### 插件入口按声明选择（dev-board#1531）

`contributes.views: []` 不提供 rail、panel 或工作区。仅 workspace 的插件保留 rail，点击只打开/聚焦标签，不切换当前左栏；rail 高亮取真实工作区状态。仅 sidebar 不自动开标签，两者兼有可通过 SDK `ui.openWorkspace()` 打开自己的 workspace。缺省/null 沿用旧入口。新规则集中在 `utils/pluginViews.js` 与 `pluginWorkspaceTabs.js`，快照恢复及直达入口使用同一闸；每个视图按自己的 scope 检查项目上下文，不能借另一个 global 视图越过 project 限制。旧纯皮肤 gallery（无业务权限、工具及其他贡献）仅作预览，更新宿主即隐藏其入口并清理旧标签；非 gallery 的主题编辑器等业务视图仍按声明显示。
