---
name: plugin-system
description: 插件系统领域（具体插件实现）。任务涉及尽调/脱敏/股东大会等业务插件、skill 定义与注入、PluginService/SkillRegistry/SkillRouter、动态 JAR 插件时，先读本文档再动代码。
---

# 插件系统 领域地图

职责边界：各具体业务插件与插件/skill 运行机制。不含插件市场页与 registry 同步（plugin-marketplace 领域），不含左栏 UI 本身（sidebar-shell 领域）。

## 先读哪份参考文件（索引与各文件的红线）

本文件只留每个任务都用得上的内容：职责边界、插件形态、注册与加载链路、启停过滤、通用地雷与验证命令。单个插件或机制的说明在 `.claude/agents/ref/plugin-system/` 下，**动手前先打开对应的那一份**（跨主题就开两三份，不必全读）。

- 别处写「见 plugin-system.md 某一节」而这里没有时，用小节名、插件名或卡号搜：`grep -rn "关键词" .claude/agents/ref/plugin-system/`。标「（节选）」的是同一节拆开的一部分；正文里的「见下面某节」同样按名字搜。
- **新功能的说明写进对应的参考文件**，不写进本文件；新增一条红线时，在下面那份文件的条目里用一句话点名。
- 参考文件不带 frontmatter（带 `name:` 会被当成 agent 加载）。本文件的大小由 `scripts/check-readme-links.mjs` 限制。
- `brand.md`：随包插件与 skill 里的品牌令牌、上架 zip、插件 JAR 取产品名。红线：令牌只在我们自己随包发的文字里替换，只替换一次；上架 zip 不能带令牌；JAR 不写死 `.aiworkdeck`；改了随包面板要升 `manifest.json` 版本号。

**Skill**

- `skill-files.md`：`SKILL.md` 开放标准、skill.yml 与 manifest 字段、注入对话链路、`use_skill`、可写与只读目录。红线：外来 SKILL.md 只当纯文本指令，绝不执行或落盘脚本；注入侧不许再 match 一次；技能选择器要按 `available` 滤一道。
- `skill-tool-policy.md`：`tool_policy`、`allowed_tools`、base-tools、编排类工具、触发词匹配口径。写 skill 前必读。红线：`restrict` 的白名单必须含编辑面，`doc_*` 与 `office_*` 两族都要列；多个 skill 同时生效时任一 `passthrough` 就整轮不裁；三份工具来源不合并。
- `built-in-skills.md`：股东大会核查（已下线）、上市路径、合同审查、懒人模式、跨境 NDA、法律资讯审校。红线：触发词必须出现在面板发出的 prompt 文本里；触发词不用单字「审查」「审阅」；内置高频工作流禁止卸载。

**插件平台**

- `web-plugin-bridge.md`：三方 Web 插件、桥协议、各版本新增方法、KV、原生包。红线：绝不给 sandbox 加 `allow-same-origin`；桥消息双向校验来源；`tools.invoke` 只认本插件 manifest 声明的工具；SDK 分发副本与源头逐字节一致。
- `web-plugin-views.md`：视图与标签、全局视图、宿主入口「审阅」、图标回退。红线：`ui.openWorkspace` 只能打开自己已声明的 workspace；插件禁止 Alt 双开；sidebar-only 不得被补出标签；图标接口只给 manifest 指到的那一个文件。
- `declarative-tools.md`：声明式 Agent 工具、宿主服务表、权限升级重新同意、官方插件声明的工具。红线：权限升级必须重新征得同意；`destructive` 一律先出确认卡，`confirm:never` 无效；`services.json` 与 `HostServiceRegistry` 同批改；律所写类动作不进表；工具名以插件 id 前缀开头；律所本机台账只在桌面端可用，团队服务器一律拒绝（旧表无法按律所隔离）。
- `host-spi.md`：plugin-api、上下文、`Docs.*`、`Evidence.linkAtQuote`、后台任务。红线：先 install plugin-api 再构建 backend；不绕开 `PluginHostImpl` 直接调 bridge；插件不自己拼证据链接原语；插件 `Files.write` 新建文件走 `createFileWithContent`，不许先建再存。
- `ai-blocked-files.md`：插件看到的清单、正文、字节、OCR、建链、编辑器命令，以及脱敏面板的例外。红线：插件前后端都算 AI 一侧；新宿主服务的名字由出口统一遮，**正文要自己先判断**；AI 发起的脱敏一律全遮、预览不回正文。
- `evidence-provider.md`：证据来源插件。红线：`sourceId()` 与 manifest 声明逐字一致才注册；插件不实现内部接口 `EvidenceRetriever`。
- `contributions.md`：模板、画像、设置、皮肤、主题画廊、HR 模板包下架。红线：皮肤预览 iframe 仅 `allow-scripts`；正式包必须带上皮肤与 l10n 资源。
- `docs-and-extract.md`：`docs.*` 与 `extract.*`。红线：单值不超过 16000 字符；费用确认框由宿主渲染，不加「免确认」参数；停用 / 封禁在下一次调用前停下；预估从不做扫描件识别；运行线程在发起人的付费作用域里读文件；实体里把 `length` 改成 TEXT 必须配升级修复；走用户自己的 AI 账户时不显示金额，等确认期间付费方变了要重新预估再问。
- `capabilities.md`：能力槽与能力包。红线：`capability_install` 只出计划、绝不落盘，等用户确认；免签路径不许绕过签名闸；槽注入用 `@Autowired(required=false)`。
- `plugin-dev.md`：本机免签直装、骨架、内置 skill。红线：dev 安装只收纯 Web 插件；改桥协议或 manifest 规则时同步 `plugin-dev/prompt.md`；文本扩展名两张表一致。
- `connections-and-services.md`：声明式连接、作用域、计费状态、完整验收、代理解析、`chat.send` 回执。红线：plugin-user / plugin-project 作用域不与旧键混用；测试夹具不进生产、不放宽 SSRF；离线缓存不当成新的支付确认。

**业务插件**

- `tabular-review.md`：表格审阅、对外分享、建列与模板、后端 `service.tabular`。红线：对外分享仅项目管理员可管，严格列白名单；`not_read` 绝不显示成「未约定」；跨多次写入用 `inDocTransaction`；`promptHash` 按实际发送的列对象算。
- `desensitize-files.md`：文件格式、预览、映射表、复敏、面板。红线：映射在登记输出之前落盘；`.awd-recovery` 不得作为 AI 材料读取，扩展名不动；PDF 直接复敏一律拒绝，转 DOCX 的临时文件不进项目目录；全程不调用 AI / OCR；藏画布用 `visibility`，不用 `display:none`；「浏览」不许静默；公式缓存值一律删除（会带出原文）。
- `desensitize-recognition.md`：姓名、地址、证件号规则与误报边界。红线：不承诺全部识别；同名全文一律遮；不许只遮四字里的三字；校验位闸门不去掉，姓名 / 地址落选不计入 suspects。
- `project-im.md`：项目沟通、沟通助手、客户可见范围、客户门户、轮询成本。红线：客户默认只看入群之后的消息，新增读取路径都要套这个下限；邀请时显式选身份；只有具名码能用项目沟通，且只进该码项目的群；发送必须串行；会改变已显示消息的变化都要动 `revision`；共享附件只给 `clientVisible=true`；沟通助手只用提问者的平台额度，不借机器 Key。
- `lawfirm-management.md`：律所管理、利冲、客户管理、律所云端、计时收费、审计日志。红线：「全所」只给真正的全所数据；等锁之后用加锁查询重读；账单只读快照费率；经插件桥的调用按最小权限放行；审计只放标量，不放正文 / 提示词 / 令牌；金额从真实数字格式化，不在译文里拼单位；律师端镜像（`cloudMatterId` 非空）不进审核、出账单与统计（工时会算两遍）。
- `summit-legal-and-pitch.md`：Summit Legal、投标提案、个人经验分享。红线：不得把 Summit Legal 写成律所、律师或法律意见提供方；经验只能分享给自己当前所在团队；XML 解析用 `newDefaultInstance`。
- `due-diligence.md`：尽调清单与客户协作。红线：审核必须带 `submissionId` 与 `revision`；网核只留接口，任何联网抓取都不进这个包；参考图在国际站平台通道不提供，清单由案件库自己回答。
- `dpia.md`：DPIA 工作台与 Windows 运行环境。红线：AI 不代点人工确认；编码问题在产品里修，不能只在 CI 设。
- `voice-and-recording.md`：会议录音、语音合成、合并后的「语音」。红线：听悟只收公网 URL，转写完即删；录音单例绝不搬进页面组件。
- `tencent-meeting.md`：CLI 契约、授权、自动同步、内置面板。红线：新实例不能取消旧授权；失败不伪造成功；登录锁持有期间不并发 CLI；实体索引用数据库列名。
- `bundled-plugins.md`：八项业务插件的迁移契约。红线：随附 UI 修复必须同步构建并升插件版本，否则不会重新落盘；不覆盖用户的独立安装或卸载记录。

## 四类插件形态

1. **内置面板型**：前端组件直接内嵌 project-overview.vue 面板区，无启停开关，靠 `leftSidebarPlugins.js` 静态配置 + 角色过滤（`getPluginsForUser`，CLIENT 角色只见 dd-files）。
2. **Skill 型**：后端 prompt 包（skill.yml + prompt.md），对话关键词触发。
3. **动态 JAR 插件**：plugins/ 目录下 manifest.json + JAR，前端用 PluginPane iframe 承载。
4. **原生资源包（native pack，2026-08 立项）**：重资源（脚本运行时/平台二进制/静态资产）的运行时下载分发，规范 `docs/NATIVE_PACK_DISTRIBUTION.md`。后端 `service/pack/NativePackService` + `/api/packs`；skill.yml 用 `requires_pack: <packId>` 声明依赖；落盘 `~/.aiworkdeck/packs/<id>/<version>/` + `current.json` 原子指针。首个对象是诉讼可视化（litviz+graphviz+drawio）。

**「面板型插件在广场里启停」的体验对齐（2026-08-19，PR#433）与真下载分发的关系**：诉讼可视化、会议录音、脱敏这几个左栏面板靠 `enabled_by_default:false` + `requiresSkill` 门控在广场呈现「安装/卸载」。资源随包在场时，「安装」仍只是 `POST /api/skills/{id}/enable` 翻启用位（不联网）；skill 声明了 `requires_pack` 且资源不在场（新版本已从安装包摘除、或老用户升级后资源随 .app 替换消失）时，「安装」会先走 `/api/packs/{id}/install` 下载资源包（字节级进度）再启用，后端启动时对「已启用但资源缺失」的 skill 自动补下载。随包资源优先于 pack（老用户不强迫重下）。

## 现有插件清单

**诉讼可视化**：面板 + skill + 专用工具三层齐备，详见 `.claude/agents/litigation-visual.md`。skill 在 `backend/skills/litigation-visual/`。

## 注册与加载链路

1. 静态注册：`frontend/src/config/leftSidebarPlugins.js` 导出 LEFT_SIDEBAR_PLUGINS + `getPluginsForUser(role)`。
2. project-overview.vue 计算属性（~:1581）合并静态列表与 dynamicPlugins。
3. 动态插件：`loadDynamicPlugins()`（~:6261）调 `GET /api/plugins/list`，映射成 `{key:'plugin-<id>', pluginId, label, icon, isDynamic, permissions, frontendEntry}`。`frontendEntry` 经 `api.js` 的 `resolvePluginEntryUrl(id, entry)`：相对路径 → `<apiBase>/api/plugin-web/<id>/<entry>`，绝对 URL 原样。**`key` 是 `plugin-<id>`，`pluginId` 才是原始 id**——桥的握手上下文与 KV 分区键用后者，混用会让插件存储串到别的键上。
4. 面板分发（~:531-563）按 leftPaneKey：dd-files→DdFilesPanel、desensitize→DesensitizePane、easyvoice→EasyVoicePane、search→SearchPanel、files→文件树、动态→PluginPane、其余→占位符。
5. 后端 PluginService：由 `StartupDataInitializer` 在普通 Bean 构造完成后、WebServer 接收请求前扫描 `plugins/`（可配 `ai.plugins.dir`），读 manifest.json → PluginMetadata；有 backendJars 时独立 URLClassLoader 加载，扫 langchain4j @Tool 类注册进 ToolRegistry。`POST /api/plugins/rescan` 热重扫。

## 启停存储与过滤

- 存 `system_setting` 表（key/value 键值），值为禁用 id 的 JSON 数组，默认全启用，内存缓存 TTL 5s：插件 `ai.plugins.disabled`（PluginService），skill `ai.skills.disabled`（SkillRegistry）。
- **插件工具的过滤在 ToolRegistry 而非 PluginService**（Phase 3A）：getAllSpecifications / toolNamesLongestFirst / resolve 三处消费点全部隐藏禁用插件的工具；分发前还有 `missingPermissionsForTool` 权限校验。
- skill 过滤在 SkillRouter.match 的 isAvailable 检查。
- **启用插件 = 启用它携带的 skill（dev-board#132，2026-08-23）**：插件携带的 skill 惯例写 `enabled_by_default:false`（插件没装前别出现），于是「装完插件、点了启用，工具注册上了但 skill 仍禁用、对话里触发词永不命中」是第三个看不见的开关。`PluginService.setEnabled(id,true)` 在 `loadJarsIfAbsent` 之后先 `skillRegistry.rescan()` 再 `enableSkillsFromPlugin(id)`（只翻本插件 `sourcePluginId` 命中的 skill，别的插件/内置 skill 不碰）。禁用插件不反向操作——`SkillRegistry.isAvailable` 已按所属插件的启用态兜住。护栏 `PluginServiceTest.enablingPluginEnablesCarriedSkills/disablingPluginLeavesSkillStateAlone`、`SkillRegistryTest.enablingPluginEnablesItsCarriedSkills`。

## 已知地雷

- 新增面板型插件三步缺一不可：leftSidebarPlugins.js 注册 + project-overview.vue 面板区加 v-else-if 分支 + 组件本身；漏第二步就是"加载中..."占位符（股东大会曾长期如此，现已实现）。
- **下线一个面板型插件只删 rail 那一条就够**：`v-else-if` 分支与组件留着不会被渲染（`leftPaneKey` 永远取不到那个值），删了反而让恢复变成重写。股东大会核查就是这么下的。
- **面板不要自画标题**：左栏标题由外壳的 `.sidebar-header` 统一出，面板里再画一份就是同屏出现两次（诉讼可视化/会议录音/股东大会核查都犯过）。面板内部只画分组头，密度用 `App.vue` 的 `--awd-panel-*` 令牌，见 ref/sidebar-shell/visual-style.md。
- skill 的 allowed_tools 写错工具名不会报错，只是白名单零命中回退不裁剪——排查工具可见性问题时先核对 ToolRegistry 真名。**部分**写错更阴险：剩下的名字还能命中，裁剪照常生效，写错的那个工具就静默消失了。（前提是这个 skill 写了 `tool_policy: restrict`；没写的话 allowed_tools 压根不参与裁剪，写错也毫无症状。）
- `RealToolBeans.instantiateAll()`（评测用的工具 bean 清单）与生产的 `AgentToolComponent` 实现集**不是自动同步的**：`TodoTools` 就不在里面，所以 `todo_write` 在回放评测里根本没注册，评测断言不到它的可见性。新增工具组件时要顺手补进去。
- 插件启停语义只影响可见性，不拦截历史工具调用回放。
- **Web 插件的 `frontendEntry` 校验失败是静默降级**：指到 `web/` 之外或文件不存在时 `PluginService` 把它置空并记 WARN，前端表现为「未配置入口地址」的空面板——面板空白先查后端日志的这条 WARN，别去前端找。
- **PluginPane 每次桥调用都重读 `/api/plugins/list` 比对授权（`verifyAuthorization`），比的是 `authorizationFingerprint`，不是整条记录**：列表里工具说明、视图/主题/模板/样式/依据来源的 name/description 按界面语言返回，整条比较会让「切换语言」被当成授权变化——下一次桥调用就作废实例、按 `:key=sessionGeneration` 重建 iframe，所有插件回到入口地址、丢掉当前页签与路由（0.86.0 律所管理 B5）。新增按语言本地化的字段时，同步加进 `LOCALIZED_CONTRIBUTION_TEXT` 或工具的剔除表；安全相关字段（权限、版本、入口、工具名与工具权限、各贡献项 id/文件/入口/服务）不能剔。回归：`frontend/tests/plugin-sdk/live-authorization.test.mjs`。
  **已知成本（dev-board#2055，lead 2026-12-07 决定保留）**：每个桥调用前后各读一次整张列表（调用前核验 + 回响应前再核验），即一次调用 = 两次 `getPlugins`。本机 Neo 实测每次调用约 6 ms、日历启动约 18 个调用；后端慢或插件多时会线性放大。这是「无 TTL、CLI 重装/停用不发界面事件也要即时生效」的撤权契约，不要私自加缓存或 TTL；要优化先提方案（例如只合并同时在途的读取）。
- **`/api/plugin-web` 不要加登录闸**：iframe 是 opaque origin，带不出凭据，加了只会让面板白屏；那里也没有用户数据。禁用/未安装/被封禁一律 404（不是 403，不泄露 id 存在性）。
- 改 AgentOrchestrator 构造器（如注入新服务）必须同步 EvalHarness（踩过两次）。
- **「先落中间态再 `executor.submit`」的服务（会议转写就是），测试里断中间态必须先卡住后台线程**：`save` mock 成原样返回入参时，方法返回的对象与测试持有的是同一个可变实例，后台那个瞬间返回的 mock 会抢先把它改成终态，断言成败取决于 runner 调度（#394 修的就是这个间歇红）。用 `CountDownLatch` 卡住后台调用的那个 mock，断完中间态再 `countDown` 放行。
- SubAgentTools 曾因循环依赖断启动，用 @Lazy 解决（PR#98），插件/工具类注入编排器时注意。

## 验证

- 后端：`cd backend && mvn test`（JDK 21）。
- skill 触发链路：起后端后对话输入触发词验证注入；skill 管理 API `/api/skills/list|{id}/enable|{id}/disable|rescan`（admin）。
- 前端面板：`cd frontend && npm run test:app-e2e` 覆盖主要旅程。
