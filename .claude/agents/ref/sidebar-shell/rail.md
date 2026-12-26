# sidebar-shell / 左侧 rail 与左栏入口

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 账户浮层、左栏收起入口与 AI 首屏（dev-board#1417/#1418/#1419）（节选）

诉讼可视化（dev-board#1627）选择 `plugin-litigation-visual` 时收起右侧普通 AI 面板，保留已挂载的 ChatInterface 和原会话；右侧其他插件不受影响。确认、后续提问及专属记录在左侧完成，通用历史不能接管专属实时连接；普通项目的 AI 首开规则不变。回归见 `ai-panel-default-open.test.mjs` 与诉讼领域文档。

## 左栏入口（frontend/src/config/leftSidebarPlugins.js）

**侧栏溢出（dev-board#1546）**：普通工具放在 `.rail-tools`，保留既有排序，独立纵向滚动；`.rail-footer` 固定暂存区、版本控制、项目成员和反馈。两区内按钮禁止 flex 压缩；`.rail-tools` 与 `ProjectListPane` 根节点复用 `.awd-hairline-scroll`（dev-board#1575），4px 滑轨静止透明、悬停显形，不再在 rail 写常驻 thumb。不要给整个 `.left-rail` 加 overflow 裁剪，否则成员浮层会被裁掉。隔离布局验证：`node frontend/tests/project-home/rail-overflow-ui.mjs`（需 Chrome）；覆盖30工具、480/640/900窗口高度、滚动后点击末项与成员浮层，非正式客户端验收。


**rail 从上到下的顺序就是 `LEFT_SIDEBAR_PLUGINS` 数组的顺序，只有这一个出处。**
2026-08-19 起「项目概览」与「插件中心」也收进了数组——它们走的都是普通的
`toggleLeftPane` 语义，单独硬编码成 rail 按钮只会让顺序有两个出处。
当前顺序：**home(项目概览) → projects(项目，dev-board#1047) → files(资源管理器) → search(搜索) → market(插件中心) →
dev(插件开发，requiresSkill 'plugin-dev' 门控，dev-board#61) → voice(语音) →
desensitize(文件脱敏) → litigation-visual(门控) → calendar(日历)**。
**版本记录同一天又挪出了这个数组**（一进一出）：维护者认为它视觉上该挨着
「暂存区」（都是围绕本机改动/存档的动作），不该跟文件树/搜索这类常驻浏览面板
混排。定义照 `DD_FILES_PLUGIN` 的先例独立导出成 `VERSION_PLUGIN`，进
`OFF_RAIL_PLUGINS`（`getLeftSidebarPlugin('version')` 与 `leftPaneTitle` 兜底照常能查到），
rail 底部（spacer 之后由模板单独渲染）现在是**暂存区 → 版本记录 → 成员堆叠 → 反馈**
（暂存区 / 版本 / 成员在无项目态不渲染，无项目态只剩反馈；dev-board#1047 一度在末尾加过账户入口与设置齿轮，
dev-board#1062 撤回、账户入口回到顶栏右上角），最初的三项是**暂存区 → 版本记录 → 成员堆叠**，
版本记录夹在中间；`toggleLeftPane('version')` 语义、面板本身一行未动。

- **home（项目概览）**：左栏是 `components/project-home/ProjectHomePane.vue`（传 `compact`），只放案件信息与动态；
  任务、文件、对话在中栏的 `ProjectNextPane.vue`，见下面「项目概览」一节。顶栏切换器的 `.switcher-home`
  与 rail 第一个按钮是同一个动作（`goProjectHome` → `toggleLeftPane('home')`），只开左栏、不动中栏标签。
  密度按 `.project-home-pane` 的容器宽（`container-name: home-pane`），`.is-compact` 只管「铺满并自己滚动」。
- **voice（语音）**：语音合成 + 会议录音的合并入口。宿主是 `project-overview.vue`
  模板里一段内联的 `.voice-pane`（tab 条 + v-if），**两个面板组件本身一行没改**
  （不做包装组件是为了免掉五个事件的转发与 check:emits 的连带风险）。
  入口常显（语音合成本来就无门控）；「会议录音」tab 由 `meetingRecorderEnabled`
  门控——`enabledSkillIds` **是数组不是 Set**，`null`（还没拉到）按启用处理，
  与 `LEFT_SIDEBAR_PLUGINS` 那处同一个口径。
  它不再占 rail 位，所以 **`PANEL_SKILL_IDS` 里必须手工补上 `'meeting-recorder'`**
  （那张表原本是从数组的 requiresSkill 扫出来的），漏掉会让广场把这个面板型插件
  当成对话型 skill 呈现「生效方式三档」。录音单例 `utils/meetingRecorder.js` 是
  页面树外的模块，不受影响。
- **dd-files(尽调文件) 对律师隐藏**（2026-08-19，同股东大会先例：入口移除即等于
  功能隐藏，`DdFilesPanel.vue` / `/api/dd/*` / 后端全保留）。它**不能从这个文件里
  删掉**——`getPluginsForUser('CLIENT')` 只返回它，所以定义搬成了独立导出的
  `DD_FILES_PLUGIN`，`getLeftSidebarPlugin` 在数组之外再找它一遍（`OFF_RAIL_PLUGINS`）。
  **CLIENT 行为一字未改。**
- **`migrateLeftPaneKey(key)`**：`project_<id>_leftPaneKey` 的存量值映射表
  （easyvoice / meeting-recorder → voice；shareholder-meeting / dd-files → files；
  project-home → home）。工作台 onLoad 恢复时必须过它——落在一个没有面板分支命中的
  key 上，左栏是「加载中…」占位符、rail 上一个高亮按钮都没有，看上去就是坏了。
  **CLIENT 不过这张表**（dd-files→files 对客户是错的，他看不到资源管理器）。
- easyvoice 的展示名沿革：路由键曾是 `easyvoice`（`EasyVoice` 是早已停用的 Docker
  服务代号，不当产品名用；该目录已于 2026-09-09 删除），#389 改展示名为「语音合成」，
  2026-08-19 它成了 voice 面板里的一个 tab，rail 上的名字是「语音」。

版本记录 version→VersionPanel 见 `.claude/agents/version-control.md`。
**shareholder-meeting(股东大会核查) 已于 2026-08-17 下线**：入口从本数组移除即等于功能隐藏，`ShareholderMeetingPanel.vue` / `api.js` 的 `/api/shareholder-meeting/*` / 后端 controller 与实体全部保留（存量案卷数据还在库里），skill 改成 `enabled_by_default: false`。注意 `SkillRegistry` 的种子化只在「第一次见到这个 id」时生效，**存量安装里它仍是启用状态**，要在插件广场手动停用。`EvalHarness` 里显式 `setEnabled(..., true)` 把它开回去——那条回放用例守的是编排契约，与业务在不在产品里无关。requiresSkill 门控入口：litigation-visual(诉讼可视化)；meeting-recorder(会议录音→MeetingRecordingPanel，**2026-08-19 起不占 rail 位，是「语音」面板里的一个 tab**，skill 启用才出现；录音本体是页面树外的模块级单例 `utils/meetingRecorder.js` + body 级浮动指示器 `utils/recordingIndicator.js`，见 ref/plugin-system/voice-and-recording.md)。辅助函数 getLeftSidebarPlugin(key)（数组里找不到再找 OFF_RAIL_PLUGINS，都没有才回退第一项）、getPluginsForUser(role, { cloudTrack })（CLIENT 只见尽调文件，返回 DD_FILES_PLUGIN；律师在云端轨道案卷上 rail 末尾追加 DD_FILES_PLUGIN，本机项目不给，dev-board#1050，判据见工作台 `ddCloudTrack`）。动态插件后端拉取后追加 rail 并用 PluginPane 渲染。**设置入口不在 rail 上了**，见顶栏头像下拉那一节；admin 页/接口后端仍 requireAdmin（用户名 admin）。
**插件广场入口（2026-08 二改：VS Code 扩展栏形态；三改：rail 按钮升成数组里的 market 项，动作不变）**：rail market 项 → `toggleLeftPane('market')` 开左栏列表面板（`MarketSidebarPanel`，leftPaneKey='market'，leftPaneTitle 特判）；点列表行 → `openMarketDetail(spec)` 在中栏开详情 tab（`MarketDetailPane`，`tabType:'market-detail'`、单例、isTabVisible 常显、直接 push 进 leftFiles/rightFiles 绕过 isFileTypeSupported——与浏览器 tab 同法）。独立页面路由保留给 admin 入口与直链（薄壳页 + `<MarketPane :standalone="true">`）。详见 plugin-marketplace.md。

## 规则编辑与侧栏收展（2026-10-27，#1532/#1536）

内置工作流规则从 ChatInterface 通过 provide/inject 的 `openWorkflowEditorTab` 打开单例 `builtin-workflow-settings` 标签；`BuiltinWorkflowEditor.vue` 与 `useBuiltinWorkflows.js` 复用既有版本 API，版本修改广播刷新聊天卡片。两侧标签池用 v-show 保留编辑草稿，切项目重选版本，虚拟标签不进入文件上下文。菜单 Teleport 到 body 并按视口限宽限高，不能再放进聊天栏的裁剪/定位上下文。回归 `builtin-workflow-tab.test.mjs` 与真实 Uni 编辑器测试。

移除侧栏外缘收起按钮及14px占位；再次点当前 rail 入口复用 `toggleSidebar` 收起/展开，保留顶栏/快捷键。收起动态插件时不重新打开工作区；宽度回夹不再扣外缘占位。
