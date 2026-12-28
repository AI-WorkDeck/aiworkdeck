---
name: litigation-visual
description: 诉讼可视化领域。任务涉及时间轴/流程图/当事人关系图出图、litviz 引擎与 vendor 升级、semantic-map 契约、litigation_* 工具、左栏「诉讼可视化」面板、graphviz 打包时，先读本文档再动代码。
---

# 诉讼可视化 领域地图

职责边界：把案件材料画成图这条链路。不含 AI 编排器本身（ai-chat 领域）、不含
skill 注入机制（plugin-system 领域）、不含文件预览组件（utility-tools 领域）。

## 一句话架构

**模型只做抽取，脚本负责画。** 模型读材料 → 产出 `semantic-map.json`；确定性 Python
脚本算全部几何（列宽、日期比例、折行、防碰撞、连线路由、配色）。出图质量取决于
JSON 对不对，不取决于模型对像素多聪明——这是上游的核心设计，别绕过它。

**绝对不要让模型手写 SVG 坐标。**

## 企业洁净版（dev-board#1941）

clean 档位整块不含诉讼可视化（litviz 为 AGPL-3.0-only）：插件不随包、`litigation-visual` pack 不下载、`LitigationVisualTools` / `LitigationTimelineTools` 的 `isAvailable()` 为 false 不下发给模型、广场显示「本版本不含」。判据 `BuildProfile.excludesPlugin/excludesPack`，清单在 `legal/licence-policy.json`。

## 关键文件

**引擎（vendor，别手改）**
- `litviz/skills/mqc-litigation-visual-redraw/` — 重画引擎 v1.1.0（作者缪奇川，AGPL-3.0-only；作者同意以署名 + 开源为条件并入）拷贝，
  2026-08-25 前叫 `litviz/engine/`。上游已并入 monorepo
  MiaoQichuan/new-litigation-visualization。
- `litviz/skills/mqc-timeline-master/` — 时间轴大师 v2.2.0（同一上游、同作者）：从原始卷宗
  直接出案件时间轴的确定性管线（多泳道/双方对读/纵向分页/忠实性子序列校验）。
  **两个目录名必须保持上游原名**：时间轴脚本与测试有十几处
  `../../mqc-litigation-visual-redraw/scripts` 兄弟目录硬引用（共享内核机制），
  保持原名即原生成立，升级零补丁。
- `litviz/UPSTREAM.md` — vendor 来源、commit、升级步骤。
- `litviz/PATCHES.md` — 本地补丁清单（代码里搜 `[AWD-PATCH n]`；PATCH 6、7 是 pptx 导出的背景判定（标记 + 包含关系））。升级时逐条复核。
- `litviz/README.md` — 分工、命令、依赖矩阵。

**我们写的**
- `litviz/cli.py` — **机器契约层，后端唯一入口**。stdout 恰好一行 JSON，引擎的人类
  输出全转 stderr。子命令 doctor / validate / checkpoint / render / **timeline**
  （驱动时间轴大师分段管线：--workdir 状态目录 + --stage 阶段白名单，
  render 阶段代建输出目录并收产物清单，mark 支持 --emphasis-source）。
- `litviz/tests/test_cli.py` — 契约测试（含时间轴管线端到端）+ 连带跑上游两套回归。
- 时间轴材料进管线前去掉待处理修订标记（`DocxPendingRevisionText.stripMarkers`），`pick.name_of` 去「01-」序号与原扩展名、上限 24 字；
  模型把指引照抄进 `<question>`（含 `stage=` 等）时，面板改显该步 `litigation_timeline_step` 输出里给用户的清单（dev-board#1965）。
  管线各轮提示仍由上游脚本生成中文；非中文界面由 `ChartsUiLanguage` 在工具结果末尾附「只给模型」的转述说明（界面语言、编号/默认项/顺序不变、固定译名表），
  kickoff 加一行语言要求；「第N轮 · 」编号一律去掉只留主题（QA N8，dev-board#2053）。不改上游。非中文界面时面板兜底只删泄漏的指引行、保留模型的译文问题；
  用户选「不出图」等停止项后无图结束显示中性的已停止（cancelled），不当失败。评测：`scripts/eval/sentences/charts-lang-en.json`（--profile intl）。

**后端**
- `service/ai/LitigationVisualService.java` — 进程边界：定位 Python 与 litviz 目录、
  跑 cli.py、解 JSON。含参考文档读取（带路径穿越防护）。
- `service/ai/tools/LitigationVisualTools.java` — 三个 @Tool：`litigation_reference`
  （渐进披露读规范）、`litigation_checkpoint`（三问）、`litigation_render`（出图）。
- `service/ai/tools/LitigationTimelineTools.java` — 时间轴大师的三个 @Tool：
  `litigation_timeline_start`（读材料、回逐句编号清单）、`litigation_timeline_step`
  （逐阶段推进，五轮勾选走 `<question>` 协议）、`litigation_timeline_render`。
  一个会话一个 workdir（LRU 32 挤出即删）；模型产出（verdicts/parts/skeleton/items）
  一律经 modelFilesJson 参数提交，由 Java 写进 workdir；材料由 Java 用 Tika 预转成
  UTF-8 文本再进管线（上游 read_source 只认 UTF-8 文本与 python-docx，后者打包
  运行时没有）；溯源索引由服务端按管线落的 `-trace.json` 用 POI 出 Word 三线表
  （管线自身的索引现由标准库 `trace_index.py` 生成，无需 Node/npm；Java POI 发布路径保留）。守卫：`LitigationTimelineFlowTest`、`litviz/tests/test_timeline_trace_index.py`。
- `service/ai/LitigationPngService.java` — SVG→PNG（Batik，纯 Java）。位图是插进文书
  的那一环，见「已知地雷」里 PNG 那条。
- `service/LitigationVisualPanelService.java` — 面板后端：图廊、换风格、拼 kickoff prompt。
- `controller/LitigationVisualController.java` — /api/litigation-visual。
- `backend/skills/litigation-visual/` — skill.yml + prompt.md（精简路由，细则按需读）。

**内嵌 draw.io（.drawio 那份「可继续编辑版」的归宿）**
- `desktop/scripts/fetch-drawio-assets.js` — 构建期下载钉死版本的 `draw.war`（官方唯一
  发布物，53 MB / 解开 151 MB），**自带最小 zip 读取器**（CI 里这步跑在 `npm ci` 之前，
  没有第三方依赖可用；mac 的 bsdtar 能解 zip 而 GNU tar 不能，不能靠 tar）。裁剪白名单
  是**逐个补 404 实测**出来的，约 40 MB 落盘。升级 draw.io 必须重新实测「能起、能存、能导出」。
- `desktop/main/drawio-server.js` — 本地静态服务（固定端口 47614，理由同 LOWA 的 47613：
  Chromium 缓存按 origin 存）。**不挂在 zetaoffice-server 上**——那条链路带着 COOP/COEP
  跨源隔离，draw.io 一样都不需要。`AIWORKDECK_DRAWIO_DIR` 可覆盖资源目录（dev / 单测）。
- `frontend/src/components/DrawioEditor.vue` — embed + `proto=json` 的 postMessage 协议：
  `init` → `load{xml, autosave:1}` → `autosave{xml}`（每次改动回报画布当前内容）→ `save{xml}` → `export{format:svg}`。
  **地雷（dev-board#992，对照 v31.1.8 源码与真引擎核实）**：draw.io embed 协议**没有 `change` 事件**，改动只在
  `autosave:1` 时以 `autosave{xml}` 回报；以前 `autosave:0` + 监听 change，dirty 永远 false，切标签 / 跨窗格移动 /
  关闭 / 离开工作台时没点保存的改动静默丢失。现在：`liveXml` 跟踪画布、`flushSave()`（PlainTextEditor 同款契约）
  接进 closeFile / `flushTabBeforePaneMove` / `flushDirtyEditors`（实例登记在 `_drawioRefs[pane]`）；切标签走
  `beforeUnmount` 兜底，只把 xml 直写 `.drawio`（iframe 已拆、导不出 SVG，`.svg/.png` 等下次保存刷新）。
  判脏基线是 draw.io 自己序列化的那份（`load` 事件后发 `export{format:'xml', requestId:'awd-drawio-baseline'}`，
  回包 `getFileData(true)` 与 autosave 同口径）——**不能拿磁盘原文比**，litviz 写的文件与 draw.io 序列化永远不等。
  卸载保存同走 `_persistQueue`，失败 toast `editor.drawio.unmountSaveFailed`。版本退回 / 开稿等改写 .drawio 后
  `onVersionReloadFiles` 两条路都调 `reloadDrawioInstances` → `DrawioEditor.reloadFromBackend()`：`saveGeneration++`
  让排队未开始的旧画布保存作废、等在飞的那次结束、以磁盘为准重读——否则卸载兜底会把退回冲掉（review-1897 ①）。
  护栏 `tests/litigation-visual/drawio-flush.test.mjs`。
- `backend/.../LitigationVisualPanelService.saveDrawio` — 一次同步三份产物。

**前端**
- `components/LitigationVisualPanel.vue` — 左栏面板：选材料 → 开始出图 → 图廊 →
  打开（整行点开＝进 draw.io 的可编辑版）/ 看母版（.svg）/ 换风格。
  **面板自己不画标题**（由外壳 `.sidebar-header` 统一出，2026-08-17 起；此前同屏出现两次），
  刷新按钮挪进「本项目的图」分组头的右侧。图廊是**行式列表不是卡片**：整行点开＝打开，
  「编辑」与「换风格」在悬停时才浮出来，换风格是三选一的分段控件而不是三个并列按钮——
  260px 宽的左栏里五个等权按钮必然换行，会把「打开/编辑」这两个主动作挤到第二行。
  密度用 `App.vue` 的 `--awd-panel-*` 令牌，见 ref/sidebar-shell/visual-style.md。
- `config/leftSidebarPlugins.js` — key `litigation-visual`。
- `plugin-app/pages/panel.vue` / `official-plugins/litigation-visual/` — 隔离插件入口。
  通过 `awd.services.request('litigation', operation, params)` 访问业务桥；出图不再调用
  `awd.chat.send`，不打开或替换右侧聊天。
- `composables/useLitigationGeneration.js` / `utils/litigationGeneration.mjs` — 工作台持有独立
  `useAgentStream`，复用原生会话签发、inbox 与 SSE。操作为 generate / generation /
  answer / stop / continue；权限要求 file_read、file_write、ai，技能每轮显式激活。
  左栏显示持续状态、原始确认问题与选项；`AWAITING_APPROVAL` 同时展示 implementation_plan 原文，
  用户明确提交答案后才继续，不把待审批折叠成无内容的“继续”。
  什么都不选直接点「按这些选择继续」＝接受问题里写明的默认项：发出明确的 `litTaskDefaultAnswer` 回答，
  按钮不再因未选未填而禁用（dev-board#1974，此前卡片写「不回 = 默认」却无法继续）。任务按本地账户、
  云账户、API 与项目隔离保存；发前持久化 clientRequestId，回执丢失先查 inbox/history
  再决定恢复或使用原 ID 重试，不能把幂等旧回执误当作新的执行。
- **插件与旧技能启停（2026-10-28）**：独立 Web 插件不携带 `manifest.skills`，使用宿主内置的
  `litigation-visual` 技能；安装该插件时，`SkillRegistry.isEnabled` 以插件开关为准，避免默认关闭的
  旧技能成为隐藏的第二道开关。插件停用、封禁、不兼容或缺 file_read/file_write/ai 任一权限仍不可用；
  语言可用性判定照旧。旧技能的持久启停偏好不被修改，无插件的旧安装继续使用原技能开关。
  `SkillRegistryTest` 验证真实插件注册→技能 API 可用→手选技能路由、禁用/重启扫描/封禁/卸载与权限边界；
  前端 `useLitigationGeneration` 继续核查插件和技能，不通过移除门控掩盖后端未激活。
- `pages/project-overview/project-overview.vue` — businessActions 接入独立任务、材料选择与
  图表打开。完成态须由本任务文件 ID（或新目录+会话元数据中的准确图名）与图廊核对；
  优先打开 draw.io。异步详情返回后再次核对项目/账户/页面，避免旧项目文件打开到新项目。
- `tests/litigation-visual/*.test.mjs` — 真实 native stream/controller 的合成网络回归及面板状态。
  `tests/plugins/sensitive-litigation-browser.mjs` — 打包 iframe/SDK/业务桥的鼠标键盘验收；
  runner、后端和选择器是替身，不能据此宣称真实模型或正式客户端端到端已验证。
  插件 1.0.4 要求宿主 >=0.74.1；宿主与插件需一起发布，合并本身不等于发版。

**左侧独立问答（dev-board#1627/#1628）**：原生会话签发、聊天与 SSE 连接明确带
`conversationScope: litigation-visual`（连接使用同名 query）；存入 `ProjectAiMessage.conversationScope`。
通用用户历史及项目历史排除这些会话，普通 AI 面板不能接管它的 SSE 或续写。不能只过滤前端列表：
同一会话只保留一个 SSE emitter；同页虽已有共享传输（PR#1274），但不能让普通聊天
与专属任务各自续写同一流程，跨窗口连接还可能替换原流。恢复本机保存的旧出图任务时，
签发接口可携带原 conversationId 显式归类；服务端核对原用户/项目，不按标题猜测或批量改历史。
每次「开始出图」都新签一个独立会话（dev-board#1713：沿用旧会话会把上一轮的推理带进新确认框），追问（`message`）仍沿用当前会话；左侧默认只呈现当前问题；完整问答在可展开区域回看，
确认原文与审批内容限高滚动而非截断。`message` 操作只在完成态接受追问，仍逐轮授权并显式挂技能。
状态为 AWAITING_INPUT 却解析不出结构化问题时，先 recover() 重读历史（每轮一次），仍没有就用最后一条助手气泡正文（剔除指引块与含工具名/协议的行）作自由作答问题，剔完为空才报「没有收到完整问题」。重读后若服务端已收下回答（末条是用户消息或本轮仍在跑），那条等待信号是上一轮的：回到运行中，不报失败——失败是终态，会把本轮随后交付的图连同图廊刷新一起吞掉（巡检 1203-1630、1205-1350）。完成态恢复也读取服务端历史；展示使用 displayContent，不能泄露 kickoff/确认协议提示。
每轮重置产物信号，历史 fileChanges 按最新请求及助手消息归属核对，不能把上一张图当新成果。
普通追问有文本回复即可结束，不虚构新增图；实际新图仍须在图廊按文件 ID 验证后打开。
两种 render 工具只对返回的已登记产物 ID 发新增文件事件，无文件的文本结果不能退回“当前文档”卡。
验证含真实 stream 合成网络、H2 scope/重启/归类/历史隔离，以及打包 Uni/SDK/业务桥浏览器；
这些不代表真实付费模型或正式客户端已验证。

**打包与分发（2026-08 起转原生资源包，规范 docs/NATIVE_PACK_DISTRIBUTION.md）**
- litviz / graphviz / drawio 三类重资源改走 native pack 运行时下载
  （`~/.aiworkdeck/packs/litigation-visual/`），skill.yml 声明
  `requires_pack: litigation-visual`。资源解析优先级（2026-09 起）：显式 config
  `litviz.dir` → env `LITVIZ_DIR`（打包态的随包内置就走这一档）→ **pack current 目录**
  → dev 目录爬升。老版本随包资源仍优先于 pack，不强迫重下。
  extraResources 摘除在 pack 上架双镜像验证后单独出 PR（随 v0.21.0）。
- `desktop/scripts/prepare-graphviz.js` — 烙最小 graphviz（约 4MB）；现服务于
  pack 构建（`desktop/scripts/build-pack.js`，workflow `pack-release.yml`）。
- `desktop/package.json` extraResources — 摘除前仍含 `graphviz` / `skills` /
  `litviz` 三项（`skills` 永久保留，文本很小）。
- `desktop/main/services/backend-service.js` — 打包态注入 `LITVIZ_DIR`（有
  existsSync 守卫，目录不在不注入）/ `AWD_PYTHON_HOME` / `LITVIZ_GRAPHVIZ_DIR` /
  `AI_SKILLS_BUILTIN_DIR`。python 运行时不进 pack（pysvc 还要用，永远随包）。
- `desktop/main/drawio-server.js` — 多根查找：env 覆盖 → 内置 Resources →
  pack current（读 current.json，revoked / 无 .pack-complete 不参与），
  装完即生效不重启。

## 核心契约

**semantic-map.json**：`layout` + `title_text` + 各布局的数据字段 + `provenance` +
`checkpoint`。schema 在 `litviz/skills/mqc-litigation-visual-redraw/schemas/semantic-map.schema.json`，
字段说明在 `references/semantic-map-schema.md`。

**七种布局**：`numbered_point_timeline`（安全默认）/ `dated_point_timeline` /
`proportional_gantt` / `graphviz_flow` / `graphviz_relation` / `relation_tree` /
`comparison_table`。

**语义地图是内联参数，不落文件**：`litigation_checkpoint` / `litigation_render` 的第一个
参数就是那段 JSON 字符串。模型不该用 `write_file`/`read_file` 中转（真机上走过这条岔路，
`read_file` 报 "File does not exist."）。落盘只发生在 render 成功之后，由引擎存成
`<图名>.map.json`。禁令写在**三处**：prompt.md/prompt.en.md、两个工具的 `@Tool` 描述、
`LitigationVisualPanelService.buildKickoffPrompt`。

**流程引导挂在工具返回文本里，不能只写 prompt**：skill 是**按轮**生效的
（`SkillRouter.activateForTurn` 每条用户消息重算）。用户那句「确认，就这样」里没有触发词，
于是**恰好在「回填 checkpoint 然后出图」这一步，整份诉讼可视化指引从上下文里消失**——
真机三个症状（改用 write_file 存地图、忘了调 `litigation_render` 就说图好了、连着渲染两次）
都是这一个根因。工具结果留在对话历史里、不随 skill 失活而消失，所以「下一步做什么」
写在 `litigation_checkpoint` 返回文本的分隔线之下（明确标注「不要发给用户」，三问仍原样在上）
以及 `buildDeliveryNote` 的收尾句里。这是仓内「约束要挂消息末位」的同一条经验。
**改 skill/工具时别把这两段话当文案删掉，它们是契约**，由
`backend/src/test/java/com/checkba/service/ai/tools/LitigationVisualFlowTest.java` 钉住。

**kickoff prompt 的两条形状约束**（`LitigationVisualPanelService.buildKickoffPrompt`，
dev-board#456）：真机上点「股权结构」，模型读完材料在对话里给了一张 markdown 表格就收工，
一个 `litigation_*` 都没调，追问才补出图。两个成因都在这段 prompt 的形状里：
- **第一步必须落在工具上**。原来写的是「通读材料做抽取，在心里/回复里写出语义地图 JSON」——
  按它自己的措辞，把抽取结果写进回复就算做完了第一步。现在改成
  「用 extract_file_text / search_project_files 通读材料……不要把它写进回复；
  材料摘要、来源对照表也不是本轮的交付物」，与时间轴分支的第 1 步同构。
- **完成判据挂末位**。每次工具成功后编排器都在消息末位喊「任务完成就立刻输出 `<final>`」
  （`AgentOrchestrator` 的 XML 兜底分支），而这段 prompt 原来的最后一句是 write_file 禁令，
  「必须出图」埋在中间。现在两条分支的最后一段都是完成判据常量
  （`COMPLETION_CRITERION_MAP` / `COMPLETION_CRITERION_TIMELINE`）。
  **判据必须写成「两种合法结束方式」**：`litigation_checkpoint` 三问后停下等用户，
  或 render 成功返回。写成「不出图不许结束」会把人工确认那一停也禁掉，逼出
  「未经确认直接出草稿图」——草稿闸与红色授权制都挂在 checkpoint 上，那比少一张图更糟。
  口径与 `LitigationVisualTools.CHECKPOINT_NEXT_STEPS` 第 1 条、prompt.md §3 一致。
  由 `backend/src/test/java/com/checkba/service/LitigationKickoffPromptTest.java` 钉住
  （连带钉住 write_file/read_file 禁令没被这轮改写顺手删掉）。
  注意这仍是概率性的：`ContextAssemblerService` 会在用户消息后追加「当前已打开文档」提醒，
  所以 prompt 的末位不等于整条用户消息的末位。确定性兜底仍然缺位——面板侧「本轮没出图」
  的提示按钮做不了，因为 `sendExternalPrompt` 在 POST ack 就返回（真正的流走另一条 SSE），
  面板拿不到「这一轮结束了、调了哪些工具」的信号。

**会话级幂等**：`LitigationVisualTools.TURN_STATES`（conversationId → TurnState，LRU 封顶 200）。
同一份地图重复调 checkpoint 不重跑脚本、返回同一份三问并计次提示；同一指纹
（地图+图名+落点+模式+格式）重复调 render 直接回上次的交付说明、不重复出图。
render 成功后清掉 pending checkpoint（下一张图重新走三问）。

**草稿闸**：`checkpoint.confirmed` 不为 true → 产物一律 `*-draft.*`。这是上游的安全
设计（未经确认的读法不许当终稿归档），**包装层不许抹平**。

**红色授权制**：深红 `#991B1B` 只标一处，且必须 `checkpoint.emphasis_source` 交代
来源。地图说不清红从哪来，引擎一点都不画。脚本强制，不靠模型自觉。

**产物落点**：一图一文件夹，没指定目标（或指定根目录）时统一收进项目根下的「诉讼可视化」
父文件夹（`LitigationVisualTools.outputParentId`，名称按当前语言取 `OUTPUT_ROOT_NAMES`、与前端
`config.litigationVisual` 同译名；任一语言的同名文件夹都复用；明确指定子文件夹时照旧，dev-board#1713）。
每个图文件夹内含 svg + png + drawio 三种格式 + `<名>.map.json`
（语义地图，留着才能「换风格」不重新问模型）。曾经默认还出 pptx/vsdx，PR 用户
反馈「版本太多、留一个可编辑的就行」后收窄（`LitigationVisualTools.DEFAULT_FORMATS`）；
引擎本身仍支持这两种格式，只是产品不再默认交付。身份靠 `wpsFileId` 前缀
`project_litviz_` / `project_litvizmap_`，**必须走 `LitigationVisualTools.newMarker()`**
（见「已知地雷」里撞号那条）。

**默认打开可编辑版（.drawio）**：出图后自动打开的是 `.drawio`（`sendOpenFileAction`，
没出 drawio 才退回 svg），面板图廊整行点开也是 `.drawio`（`openDiagram`），
`.svg` 退成悬停里的「看母版」（`openMaster`）。理由是律师拿到图后的下一个动作多半是
「这里挪一下」，落在只读预览上就得自己去文件树翻可编辑版。改这条要同步四处：
`LitigationVisualTools`（自动打开 + 交付说明）、`LitigationVisualPanel.vue`、
skill.yml 的 `output`/`output_en`、两份 prompt。

**时间轴大师上游三坑（契约盘点结论，dev-board#164；Java 层已各有对策+测试钉住）**
- `style` 空参在上游 CLI 默认成 **2（歸藏风）**，与它文档承诺的「不回 = 奇川风」相悖
  → `litigation_timeline_step` 对空参显式传 "1"。
- `mark` 空参在上游直接 exit 1，「模型代挑」语义在 CLI 上不可达 → Java 空参转 "0"；
  模型代挑时传 emphasisSource=model，cli 在 mark 成功后补写 state.json 的
  emphasis_source（如实记录是谁挑的红，上游的诚实原则）。
- **不要把管线产物再过 `validate_map.py`/jsonschema**：三处泳道上限互相矛盾
  （schema 3 / validate_map 2 / 渲染器 6），且管线会写 schema 外字段 `lane.side`，
  多泳道图必红。管线主路径本来就不调 validate_map。
- 勾选答复只认窄写法：`budget` 只认 `all`（「全部」会 `int()` 抛错，用户被反复带回第四轮），
  `style` 只认编号。`LitigationTimelineTools.normalizeAnswer` 把「全部/全选/所有/all…」统一成 `all`、
  「1、2」规范成「1,2」、风格名（奇川/歸藏/归藏/白描）映射成 1/2/3（名字优先于标签里的数字），
  认不出的风格直接回错误提示（dev-board#1713）。上游 v2.2.0 已改为从 `pick.round_three()` 单一来源取号，
  PATCH 9 只剩 `STEPS` 表的顺序一行。
- 上游 v2.2.0 新增三个阶段：`formats`（第三轮顺带问格式，默认只出 SVG+PPTX）、`scope`（列出范围内的句子）、
  `ack`（用户确认「未上图的原文」）。`cli.py` 与 `STEP_STAGES` 两份白名单都要放行。**宿主要 `.drawio`**
  （`LitigationTimelineTools` 用它打开编辑器），所以 `cli.py` 在 render 前若 state.json 没有 `formats`，
  先替它跑 `formats 全部`，保持升级前「五种格式都出」的行为。
- 材料文字版先过 `normalizeChineseDates`：上游 `pick._DATE` 不认「二〇二六年二月二十日」，合同会被判成
  「0 句带日期」。改写后的阿拉伯数字日期就是管线的原文——子序列忠实性校验与溯源索引都只比对
  `materials/*.txt`，不回头比对原件。
- 另：管线是 **cwd 固定文件名**状态机，一个案件一个 workdir 是硬约束；
  `render` 不自建输出目录（cli 已代建）。

## 依赖矩阵（实测，别凭名字猜）

| | 需要 graphviz？ |
|---|---|
| 三种时间轴 / `relation_tree` / `comparison_table` / **`graphviz_relation`** | 否 |
| `graphviz_flow`（流程图） | 否（v1.1.0 起无 dot 走 `layout_fallback.py`；有 dot 时逐字节不变） |

`graphviz_relation` 名字里带 graphviz，但 v1.0.2 起已换成确定性的无 graphviz 布局
（`_layout_nodes`），那个文件里的 `run_dot` 是死代码。这条矩阵由
`litviz/tests/test_cli.py` 的「无 graphviz 时的布局矩阵」钉住。

Python 下限 **3.11**（与打包运行时一致）。引擎曾要 3.12+（PEP 701），上游 v1.1.0 已自行改掉。

## 已知地雷

- **上游管线按「会读文件的 agent」写，AWD 模型读不到管线临时目录**（QA N19，dev-board#2114）：`scope`（style 末尾自动跑）
  只打印「读 scope.txt 逐句判定」，句子写在临时目录的 scope.txt 里。国内 DeepSeek 第一轮确认后就去找 scope.txt、
  自己重编句号，图出不来（0.94 前就有）。`LitigationTimelineTools.inlineScopeSentences` 把 scope.txt 的「[i] 句子」
  嵌进阶段返回、删掉指向文件的行。上游再新增「读某某文件」的打印时，同样要在 Java 层把内容嵌进返回。
  另：每个阶段都问用户、每次回答是新回合，`litigation_timeline_start/_step` 的结果靠
  `HistoryReplayShape.PIPELINE_RESULT_TOOLS` 在历史回放里保留（它们不是只读工具，#2036 的只读引用不覆盖）。
- **出图引擎目录的解析链最前面多了一档「能力槽」**（v2.10 §15，dev-board#497）：
  `LitigationVisualService.resolveLitvizDir(includePack)` 现在先问
  `CapabilitySlotRegistry.resolve("litigation.diagram", includePack)`——用户在设置页
  「能力升级」里选了某个能力包的实现时，那个目录赢过显式配置/环境变量/cwd 爬升/pack 全部四档。
  原有四档整体搬进 `resolveBuiltinLitvizDir(includePack)`，它同时是槽登记给注册表的
  builtin 探针（`registerPackProbe()` 里一并登记）。三条纪律：
  ① `slotRegistry` 与 `packService` 一样是 `@Autowired(required=false)` **字段注入**——
  本类在单测与 EvalHarness 里是直接 `new` 的，改成构造器注入会让那些场景整片红；
  ② 探针必须指向 `resolveBuiltinLitvizDir` 而不是 `resolveLitvizDir`，否则「内置候选」
  会指向当前选中的能力包，候选表自己咬自己；
  ③ `resolved` 是只算一次的缓存，所以 `registerPackProbe()` 里除了登记探针还登记了
  `slotRegistry.onSlotChanged(slot, this::invalidate)`——切槽是不重启后端的 live 操作，
  不失效缓存的话「切换即生效」就是假的（pack 那条路 2026-08 已经踩过同一个坑）。
- **能力包必须自带完整目录结构**：litviz 的两个 vendor 目录名不能改（时间轴脚本有十几处
  兄弟目录硬引用，见上文「关键文件」），第三方替换引擎只换 `render.py` 是跑不起来的；
  槽的可用性判据只查 entry 目录下有没有 `cli.py`，查不出这一类缺失。

- **解析顺序 2026-09 变过：pack 现在压过「dev 目录爬升」**（dev-board#499，
  `LitigationVisualService.resolveLitvizDir`）。理由是 pack 有了自动追新，让爬升压过
  一个签过名、有版本号、会自更新的资源包是错的（打包态 cwd 是用户数据目录，一个
  `~/litviz` 就能无声盖掉刚追新好的包）。**代价直接落在开发机上**：本机装了 pack 之后，
  仓库里的 `litviz/` 不再自动生效，改引擎源码调试必须显式设 `LITVIZ_DIR` 或
  `litviz.dir`（这两档仍是最高优先级）。改回旧顺序会让
  `LitigationVisualServiceTest#packDirWinsOverCwdAscent` 立刻转红。
- **应用更新不等于 native pack 更新**（dev-board#477，v0.35.0 实测）：本机仍装着
  2026-08-20 的 1.0.1，只有旧 `engine/` 和四个 CLI 子命令，没有 `timeline`，所有材料
  都在 argparse 处 exit 2。发布新增引擎能力必须同步发 `pack-release.yml` 并签名上架。
  `timelineUnavailableReason()` 在读材料前检查时间轴模块，`status` 分别返回
  `available` / `timelineAvailable` / `timelineReason`；旧包不能禁掉仍可用的语义地图回退。
  面板可主动更新 ready 的旧包，安装完成后重查能力；引擎无 JSON 的错误必须带退出码与
  有界 stderr 摘要，工具层不能一见 error 字段非空就丢掉 stderr。
  **2026-09（dev-board#499）起这条有了系统性兜底**：`service/pack/PackUpdater` 在启动后
  45s + 每 24h 对已装且启用的 pack 自动追新（开关 `ai.packs.auto-upgrade`，默认开），
  广场详情页另有「有新版本 x.y.z / 立即升级」。**但发布端的义务没变**：新增引擎能力
  仍必须发 `pack-release.yml` 并签名上架双镜像，客户端追新只能追到镜像上真有的版本。

- **GVBINDIR 必须运行时显式设**。graphviz 把插件目录**编译期焊死**在 libgvc 里，
  指向构建机的安装路径。构建机上那个路径真的存在，所以自检会假绿；用户机器上
  报 `Format: "plain" not recognized`。`litviz/cli.py` 负责设，`prepare-graphviz.js`
  有一条**反向自检**（不给 GVBINDIR 就必须失败）守着这个契约。
- **install_name_tool 改过的 Mach-O 必须补 ad-hoc 签名**，否则 Apple Silicon 上
  内核直接 SIGKILL——不报错、不弹窗，进程凭空消失。
- **PNG 由服务端 Batik 出，不靠引擎**（`LitigationPngService`）。引擎自己的 PNG 依赖
  外部光栅器（rsvg-convert / inkscape / soffice / cairosvg），桌面端一个都不随包分发，
  所以那条路在多数用户机器上是空的。**位图不是可选项**：`doc_insert_image` 只收
  jpg/png/gif/bmp/webp，没有 PNG 这张图就插不进用户正在写的起诉状——那是主线工作流。
  - 中文靠**注册随包字体 + 内存里给字体栈追加末位兜底**，不指望系统字体：SVG 标题
    首选方正小标宋等商业字体，干净的 Windows 上一个都没有，落到通用 serif 就是
    Times（不含汉字）。正文那条 sans 栈里有 Microsoft YaHei 所以看着正常，
    于是这个 bug 只坏标题、特别容易漏——与 PATCHES.md 的 PATCH 1 是同一个坑的两侧。
  - 追加而非替换，且插在通用关键字之前（通用关键字一旦命中就不再往后找）。
    磁盘上的 SVG 母版一个字节不动。
  - `LitigationVisualServiceTest` 断言的是「引擎侧 PNG 的有无与本机 doctor 报的
    光栅器能力一致」，不是写死的文件数——写死会让测试变成「构建机装了什么」的探针。
  - `LitigationPngServiceTest` 里字体栈重写与「Batik 接通了」两组**不依赖字体文件**，
    在没跑过 fetch-lowa-assets 的机器（含 CI 后端 job）上照跑；CJK 覆盖与真图光栅化
    两组按字体存在与否 skip。
- **Windows 侧打包体积 19.7 MB，macOS 只有 4.3 MB**（CI 实测）。差的约 15 MB 是
  各种渲染后端 DLL（pango/cairo/gd/poppler…），我们只用 `-Tplain` 其实用不到。
  没削是因为 Windows 上算不出 DLL 依赖闭包（没有 `otool -L` 的等价物），
  盲删的后果是运行期 dlopen 失败、且只在用户机器上出现。**要削得先有台 Windows 验证。**
- **`.drawio` / `.vsdx` 必须挡在 LOWA 编辑器之外**（`fileOpenTabs.js` 的
  `externalSourceTypes`）。它们带 wpsFileId，不挡就会走「可编辑」兜底分支，
  被只有 Writer+Calc 的引擎当文本导入，满屏乱码——与当年 PDF 同一类事故。
  `.drawio` 挡在 LOWA 之外**但另有归宿**（`isDrawioFile` → DrawioEditor.vue）；
  它同时要在 `isFileTypeSupported` 的白名单里，否则双击文件树只会弹「无法打开」。
- **draw.io 存回来的 SVG 不拿去出 PNG 的位图**：PNG 一律由服务端 Batik
  （`LitigationPngService.rasterize`）出。随包中文字体的注册与字体栈末位兜底都在那条路上，
  绕过去标题在干净的 Windows 上就是方块——与下面 PNG 那条是同一个坑。
- **`stealth=1` 是红线不是可选参数**：删了它 draw.io 会开始往外发请求，功能却完全正常，
  没有测试就没人会发现。`desktop/tests/drawio-server.test.js` 钉住了它。
- **挂 draw.io 的 iframe 之前必须先探那个 URL**（`DrawioEditor.probeEditor`）。宿主的
  `getEditor()` 只回答「资源目录里有 index.html」，回答不了「这个 origin 现在真的在服务它」：
  dev 树没跑过 fetch 脚本、Web 部署没放 `dist/drawio`、端口被别的进程占住，任何一种都会让
  **浏览器的裸 404 页占满整个编辑区**（真机报过 "Error: Not Found"）。探测用 GET 不用 HEAD
  （静态服务未必实现 HEAD），并且**要认内容**——Web 常见的 SPA 兜底 `try_files … /index.html`
  对任何不存在的路径都回 200 + 本应用首页，只看状态码会在 iframe 里套一个自己。
  认的标记是 draw.io index.html 的 `geEditor`（body class），`fetch-drawio-assets.js`
  解包后有一条对应断言，上游改了标记先在那里红。
- **产物 `wpsFileId` 不能只用毫秒时间戳**：一次出图的四五个文件在同一个循环里登记，
  毫秒撞得上；面板（`LitigationVisualPanelService`）靠这个前缀认产物，撞号会让各产物互相错认
  （`/api/files/{id}/download` 曾按 wpsFileId 回退，dev-board#1035 起只认数字主键）。
  统一走 `LitigationVisualTools.newMarker()`（时间戳 + 进程内单调序号），
  前端 `DrawioEditor.fileRef()` 也改成优先用数字主键。
- **对话里的文件卡按「基名」兜底**：`@ToolMeta(fileArg = "diagramName")` 报给
  `file_change` 的是**图名**（也是文件夹名），项目里真正存在的是 `<图名>.drawio` 等。
  `fileOpenTabs.handleOpenFileFromChat`（匹配规则已抽到 `utils/chatFileChange.js` 的 `findChatFile`，
  dev-board#852）精确名找不到时再按 `图名.` 前缀找一轮，并按 drawio > svg > png 排序；
  没有这条兜底，对话里的文件卡点了只会弹「文件不存在」。
- **手工改过的图再「换风格」会被语义地图覆盖**。判据是 `.drawio` 比 `.map.json` 新
  （`DiagramView.handEdited`），面板据此先弹确认框。
- **触发词必须原样出现在 prompt 正文里**才命中 skill 注入（pinnedSkillId 只裁工具
  不注入 prompt）。所以 kickoff prompt 由服务端拼，不交给前端。
- 新增 `litigation_*` 工具要同步**三处**：`frontend/src/utils/toolDisplayNames.js`
  （否则面板里显示英文代号）、skill.yml 的 `allowed_tools`（漏列即对模型隐藏该能力）、
  以及 `RealToolBeans.instantiateAll()`（评测用的工具 bean 清单是手工维护的，
  漏了就等于那个工具在回放评测里从未注册、可见性断言形同虚设——
  `EvalToolBeanParityTest` 现在会红）。
- skill 命中时的工具可见性由回放用例 `skill-litigation-visual-tools-visible`
  （`backend/src/test/resources/ai-eval/cases/cases-skill.json`）守住。
- `schemas/` 的 layout 枚举曾漏 `comparison_table`（PATCH 3）。**升级引擎后
  重跑 `litviz/tests/test_cli.py`，别信上游的自述。**
- **`.drawio` 打不开不能只说「没有编辑器」就完事**：v0.21.0 摘除随包 drawio 资源后，
  `checkba:drawio-editor`（`desktop/main/main.js`）在 `isAvailable()` 为假时除了
  `available:false` 还要带上 `packId:'litigation-visual'`（`drawio-server.js` 导出的
  `PACK_ID` 常量），`DrawioEditor.vue` 桌面态下才能在 unavailable 分支画出「安装图形
  编辑器组件」主按钮——复用 `packInfo`/`packInstall`/`packStatus`（`services/api.js`）
  与 `LitigationVisualPanel.vue` 同一套轮询模式，`state:'ready'` 后自动重新 `boot()`
  挂载编辑器，不用用户再点一次。Web 部署没有这条路（`host.js` 的 Web 能力表 `getEditor()`
  从不带 `packId`），仍是「下载文件」兜底。这条不是给 draw.io 专属加的特权——任何后续
  「资源摘出安装包、改走 native pack」的功能点想做到「打不开时能当场装」，都是这个形状：
  IPC/接口把 `packId` 带出来，前端拿它去连 packInstall/packStatus。

- **重启后续跑与「没出图」的如实收尾（dev-board#2130）**：时间轴会话表只在内存里，工作目录原先是随机临时名，应用重启后每一步都报「会话不存在，先调 start」，模型从第一轮重问，接着拿项目里同名旧图的标题出图，同名文件夹里文件全部登记失败（「产物未能写入项目」），最后把旧图说成「已完整交付」。现在：① 工作目录按会话 ID 固定在 `java.io.tmpdir/litviz-timeline/<sha>`，`LitigationTimelineTools.session()` 内存没有时按 state.json 找回，渲染序号接着已有 `out-N`；② 时间轴出图与 `litigation_render` 一样用 `diagramFolder`，同名旧图在场（含回收站里的、磁盘上没登记的）就另起「名称 (2)」；③ 编排器按渲染结果（`GeneratedFileLocation.createdIds` / UNCHANGED_PREFIX）记 `diagramDelivered/diagramRenderFailed`，本轮调过出图却一次没登记出文件，正常收尾时在回答末尾补固定的「这次没有生成新图」说明——不看模型怎么说。回归：`LitigationTimelineFlowTest`（真管线中途清会话表）、`AgentOrchestratorFileChangeTargetTest`。
- **交付说明里管线那行「PNG （未生成）」（dev-board#2114）**：时间轴管线自己的光栅器出不来 PNG 时，「可编辑格式」清单写「PNG （未生成） 未生成：…」，随后 Batik 补出 .png。交付说明原样引用管线输出，模型就对用户说「PNG 没生成」。已交付 .png 时 `withoutPipelinePngMiss` 去掉这一行，其他格式的「未生成」照实保留。两条交付说明都以 `DELIVERY_ENDS_THE_TURN` 收尾（交付后不再挂 `<question>`）。护栏 `LitigationTimelineFlowTest.deliveredPngDropsThePipelinesPngMissLine`。
- **勾选卡的选项由代码列（dev-board#2130）**：模型自己写选项时第一轮只剩「1」到「17」、看不到材料名。`LitigationTimelineTools.optionLines` 在 pick/span（`  [N] 名称` 行，含「[全部]」）与 offer（`  N. 名称　（` 行，另加「全部」「你替我定」；offer 里的「[句号] 原句」边界句列表不是选项）的输出后附「──给你（AI）──」选项行 `<option>N · 名称</option>`；答复里的「N ·」由 `normalizeAnswer` 取回编号（pick/span/budget/mark/style 都认）。部分清单空的「首：」「末：」与第五轮同句多项文字一样、半句截断由 litviz [AWD-PATCH 10] 修（`_fill_first_last` / `_event_text`），**这一半随 native pack 发布，不随应用**。要看「这次没有生成新图」说明：在出图前的卡片（图名/重点）停住，把 `<数据目录>/packs/litigation-visual/current` 临时改名再回答，出图即真实失败；看完改回。护栏 `LitigationTimelineFlowTest.checklistOptionsCarryNamesAndAnswersMapBack`、`litviz/tests/test_timeline_checklist_text.py`。
- **格式问的「不回 =」要等于真实默认（dev-board#2122）**：上游 checkpoint.py 第④问写死「不回 = 1,3（SVG + PPTX）」（上游 render.py 的默认），而流程图/关系图不传 formats 时按 `LitigationVisualTools.DEFAULT_FORMATS`（svg,png,drawio）出，用户答「都按默认」就拿不到卡上说的 PPTX。不给上游打补丁：`withDeliveredDefaultFormats` 按 DEFAULT_FORMATS 与 `FORMAT_MENU_KEYS`（上游菜单顺序）改写那一句；改默认只改常量。时间轴默认仍是 SVG + PPTX（卡与产物一致），两种图默认不同，留待统一评审。护栏 `LitigationVisualFlowTest.statedDefaultFormatsAreWhatIsDelivered`（对着真脚本核菜单顺序与默认）。

## 时间轴与「不给 AI 看」（dev-board#2801）
契约见 `ref/ai-chat/ai-blocked-files.md`。工作目录里的 `sources.txt` 记着本次用了哪些文件的编号；`step` / `render` 先逐个重新判断，有一份后来被设为不给 AI 看（或记录查不到、清单缺失）就结束这次并删掉工作目录里的正文，让律师重新开始。升级前就开着的时间轴没有这份清单，同样要重新开始。

## 验证

```bash
python3 litviz/tests/test_cli.py                       # 契约 + 上游 163 项（预期 160/163）
cd backend && mvn test -Dtest='Litigation*,BuiltinSkillsTest,SkillRegistryTest,SkillRouterTest'
node desktop/scripts/prepare-graphviz.js --from "$(brew --prefix graphviz)" --out /tmp/gv
node desktop/scripts/fetch-drawio-assets.js            # 幂等；已就位会跳过
cd desktop && npm test                                 # 含 drawio-server 的 stealth 与穿越守卫
cd frontend && npm run check:emits && npm run build:h5
```

`fetch-drawio-assets.js` 支持 `DRAWIO_WAR_URL=file:///abs/path/draw.war` 从本地包解，
离线或反复调白名单时不用每次下 53 MB。

上游 163 项预期 **160/163**：缺的 3 项是 README 文档守卫（我们没 vendor 上游 README），
测试会断言失败的**正好是且仅是**那 3 项，别把它当成可以忽略的红。

要跑全 `LitigationPngServiceTest`（含中文覆盖与真图光栅化）得先有随包字体：
`node desktop/scripts/fetch-lowa-assets.js`，或从已安装的发行版
`Resources/frontend/dist/zetaoffice/` 拷 `cjk-serif.otf` 与 `cjk.ttc` 过去。
没有字体时那两组自动 skip，其余照跑。

## 安装引导修复（dev-board#1666）

官方插件 manifest 声明 packs: [litigation-visual]，通过已有市场安装流程安装原生资源。插件构建的语言白名单须含 market（安装按钮使用 market.install）。资源未就绪时面板展示安装/下载/失败状态，避免重复展示开发者目录诊断；ready 但引擎不可用仍展示诊断。不要取消默认关闭技能的后台下载保护。

发布版本边界（dev-board#1671）：独立插件 1.0.4 已于 2026-10-30 在两区签名上架。PR#1316 的 packs 依赖及翻译资源修复使用 1.0.5 交付，禁止同版本覆盖，避免已安装用户按同版保留而漏更；原生资源 pack 的独立版本不随插件递增。
