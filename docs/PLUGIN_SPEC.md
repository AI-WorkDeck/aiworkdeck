# 插件规范 v2.10（Plugin Spec v2.10）

> 适用版本：v1 自 0.4.x；v2（权限执行 + 启停过滤）自 Phase 3A；v2.1（插件携带 Skill）自 Phase 3B；
> v2.3（Web 插件 + `packs` 依赖）自 native pack Phase B；v2.4（宿主 SPI `plugin-api` + 后台任务）自尽调 P1；
> v2.5（Web 插件直调工具端点 + 桥新增 `tools.invoke`/`chat.send`/`ui.openFile`）自尽调 P1 补充。
> v2.6（主题通道：`init` 带 `themeTokens`、宿主推送 `type:"theme"`、SDK 自动注入 CSS 变量）随深色模式收口（dev-board#274）加入。
> v2.7（生态路线 P0-P2，宿主 0.27.4 起（v0.27.4 发版恰在 #659 合并后切出，v2.7 随它发布），dev-board#280/281/282）：治理地基（`minHostVersion` + 实验 API
> `x-` 前缀 + §12 只加不改章程）、文档读写权（桥 `doc.exec`/`doc.active` + 事件通道 `type:"event"`）、
> AI 调用权（桥 `ai.request` 走平台 Credits + 权限值 `ai`）。设计定稿见 docs/superpowers/specs/
> 2026-08-29-plugin-p0/p1/p2 三篇；生态总路线 docs/PLUGIN_API_ROADMAP.md。
> v2.8（生态路线 P3，宿主 0.28 起，dev-board#283）：evidence.retrieve.v1 升格公开 Provider 协议——
> manifest 新增 `contributes.evidenceSources`（§13），plugin-api 1.2.0 新增 `evidence` 包
> （EvidenceProvider SPI + conformance 执行器）。
> v2.9（生态路线 P4，宿主 0.28 起，dev-board#284）：声明式长尾——`contributes.templates` /
> `contributes.styleProfiles` / 顶层 `settings` / l10n 字符串表四个贡献点（§14），
> 桥新增 `settings.get` 与 `settings.changed` 事件，SDK 1.4.0。
> v2.10（能力槽与能力包，dev-board#497）：`contributes.capabilities`（§15）把插件目录里的一份实现
> 挂进宿主的某个「能力槽」，用户/AI 可切换、可回滚；首期只注册 `litigation.diagram` 一个槽。
> 配套后端 `com.checkba.service.capability`（槽注册表 / 源码拉取 / 安装计划）+ `/api/capabilities`
> + AI 工具 `capability_list` / `capability_install`（先 url 出计划，确认后 planId 安装）/ `capability_select`。
> 设计定稿见 docs/superpowers/specs/2026-09-07-capability-slots-self-upgrade-design.md。
> 示例插件：[examples/hello-plugin/](../examples/hello-plugin/)（JAR 工具）、
> [examples/hello-web-plugin/](../examples/hello-web-plugin/)（纯前端）。
> 后端实现：`PluginService`（扫描/解析/启停）、`PluginController`（HTTP API）、
> `PluginWebController`（Web 插件静态服务）；
> 前端管理页：`frontend/src/pages/plugin-market/plugin-market.vue`（插件广场，入口在系统管理侧边栏）；
> Web 插件宿主桥：`frontend/src/components/PluginPane.vue`；SDK 源头：[sdk/plugin-sdk/](../sdk/plugin-sdk/)。

## 1. 目录结构

服务端工作目录下的 `plugins/` 目录（可通过配置 `ai.plugins.dir` 覆盖），每个插件一个子目录：

```
plugins/
└── hello-plugin/
    ├── manifest.json          # 必需，插件元数据（本规范核心）
    ├── hello-plugin-1.0.0.jar # 可选，后端工具 JAR（manifest.backendJars 声明）
    └── web/                   # 可选，Web 插件的静态资源（frontendEntry 指向其中，见 §8）
        └── index.html
```

`ai.plugins.dir` 默认是相对路径 `plugins`，**实际落点由后端进程的工作目录决定**：

| 形态 | 工作目录 | 插件目录 |
|---|---|---|
| 本地开发 | `<repo>/backend` | `backend/plugins/` |
| 打包桌面版 | `~/.aiworkdeck` | `~/.aiworkdeck/plugins/` |

桌面版这个位置在**用户家目录下且可写**——任何以该用户身份运行的本地进程都能往里丢
插件，下次启动即被加载。这是威胁模型里必须记住的一条：`plugins/` 目录的写权限
等价于在宿主 JVM 里执行任意代码。

启动时自动扫描；也可在插件广场点击「重新扫描」或调用 `POST /api/plugins/rescan` 热发现新插件（注意：重扫只能发现新插件/新元数据，已加载进 JVM 的旧类不会被卸载，替换 JAR 需重启后端）。

## 2. manifest.json 字段

```json
{
  "id": "hello-plugin",
  "name": "Hello 示例插件",
  "version": "1.0.0",
  "description": "演示插件规范 v1 的最小示例：提供文本回显与字数统计两个 AI 工具。",
  "icon": "🔌",
  "author": "AI WorkDeck",
  "homepage": "https://github.com/zeweihan/checkba_cloud",
  "permissions": ["network"],
  "tools": [
    { "name": "helloEcho", "description": "原样回显输入文本，用于验证插件链路" },
    { "name": "helloWordCount", "description": "统计输入文本的字符数与词数" }
  ],
  "frontendEntry": null,
  "backendJars": ["hello-plugin-1.0.0.jar"]
}
```

| 字段 | 类型 | 必需 | 说明 |
|---|---|---|---|
| `id` | string | **是** | 全局唯一、稳定的插件标识（kebab-case）。缺失则整个插件被跳过；重复 id 只加载先扫描到的目录。启停状态以 id 为键持久化。 |
| `name` | string | 是 | 展示名称（中文优先）。 |
| `version` | string | 是 | 语义化版本，如 `1.0.0`。 |
| `description` | string | 否 | 一句话描述，展示在插件广场卡片上。 |
| `icon` | string | 否 | emoji（如 `🔌`）或图片 URL/绝对路径；缺省时前端显示 `🧩`。 |
| `author` | string | 否 | 作者 / 组织名。 |
| `homepage` | string | 否 | 主页或仓库 URL。 |
| `permissions` | string[] | 否 | 插件**自行声明**会用到的能力，见 §3。缺省视为不需要任何敏感能力。注意这是作者的自述，不是运行时授权。 |
| `tools` | object[] | 否 | 工具清单（`name` + 中文 `description` + 可选 `permissions`），用于插件广场展示、人工审查与 v2 权限校验。`name` 应与 JAR 中 `@Tool` 方法名一致；`permissions` 声明**该工具运行所需**的能力（v2 新增，见 §3）。 |
| `frontendEntry` | string | 否 | **v2.3 起激活**：`web/index.html` 这样的相对路径 = Web 插件（见 §8）；`http(s)://` 绝对 URL = 旧形态，宿主直接 iframe 打开外部页面。 |
| `minHostVersion` | string | 否 | **v2.7 新增**：本插件需要的最低宿主版本（semver）。宿主低于它时插件登记但**不生效**（不加载 JAR、不注册工具、不服务 web/），管理页提示「需要宿主 ≥ X，请升级客户端」，enable 明确拒绝；广场安装与 dev 直装在装前就拦。非法格式视为缺省并 WARN。dev 态宿主（版本 `dev`）跳过校验。注意它保护不了 0.27.3 及更老的宿主（它们不认识这个字段）——用了 v2.7 能力的插件应声明 `"0.27.4"`，缺口随存量宿主升级自然收敛。 |
| `hosts` | string[] | 否 | **W1 新增**：除桌面端与 Office/WPS 任务窗格（缺省就支持）之外还支持的宿主，目前只认 `"web"`。声明了 `["web"]`，本插件的 Agent 工具（JAR `@Tool`、声明式 `tools[]`、`contributes.mcpServers` 投影的工具）才会出现在**网页版**（官网 `/web/` 工作台，`clientCapability:"web"`）会话里；**缺省不出现**——插件工具多数假设桌面环境（本机文件、桌面前端、编辑器桥），判不准时放行在网页上会变成死路径。只声明你的工具在纯云端（无本机文件、无终端、编辑器只开 DOCX）也能跑通的插件。不影响桌面端与任务窗格的可见性。宿主实现见 `ClientCapabilityService` / `WebClientToolSurface`。 |
| `backendJars` | string[] | 否 | 相对插件目录的 JAR 文件名列表，启动/重扫时加载其中带 `@Tool` 注解的类。 |
| `skills` | string[] | 否 | **v2.1 新增**：插件携带的 Skill 子目录名列表（相对插件目录），见 §7。 |
| `packs` | string[] | 否 | **v2.3 新增**：依赖的原生资源包 id 列表，见 §9 与 [NATIVE_PACK_DISTRIBUTION.md](NATIVE_PACK_DISTRIBUTION.md)。 |
| `contributes` | object | 否 | **v2.8 新增**：向宿主贡献的声明式内容——`evidenceSources`（证据来源，§13）；**v2.9 起**再加 `templates`（文书模板）与 `styleProfiles`（样式画像），见 §14；**v2.12 起**新增 `themes`（外观皮肤主题），见 §14.6。按只加不改逐个扩展。 |
| `settings` | object[] | 否 | **v2.9 新增**：用户可配置项声明（§14.3，上限 20 条）。广场详情页渲染成表单，值存宿主侧；插件只读（JAR 经 SPI `Settings.get`、Web 经桥 `settings.get`）。 |

未知字段被忽略（向前兼容）；`permissions` 中出现 v1 未定义的值仅记录 WARN，不拒绝加载。

## 3. permissions 自述与一致性校验（v2）

| 值 | 含义 |
|---|---|
| `file_read` | 读取项目文件内容 |
| `file_write` | 创建 / 修改 / 删除项目文件 |
| `network` | 访问外部网络（HTTP 等出站请求） |
| `editor` | 操作文档编辑器（LOWA/LibreOffice 相关原语） |
| `ai` | **v2.7 新增**：经宿主平台通道调用 AI 模型（桥 `ai.request`，消耗**用户的** Credits）。广场受理时的人工审查重点项 |
| `im` | 项目沟通固定动作（桥 `im.request`、宿主服务 `im`） |
| `notifications` | 向当前用户发宿主通知 |
| `lawfirm` | 律所管理固定动作（桥 `lawfirm.request`、宿主服务 `lawfirm`） |
| `speech` | 本机语音组件进度事件（`speech.progress` / `speech.stopped`） |
| `tasks` | 日程与任务（宿主服务 `calendar`、事件 `calendar.changed`） |
| `clipboard` | 宿主剪贴板历史（服务 `clipboard`、事件 `clipboard.changed`） |
| `worklog_read` | 只读本人工作记录汇总（宿主服务 `worklog.summary`，宿主 0.86.0+） |

权限全集以 `PluginService.KNOWN_PERMISSIONS` 为准，SDK schema、官网上传校验与市场页标签由 `PluginPermissionParityTest` 对拍（官网仓有同名守卫测试）。

> **先读这一段，否则会高估它的作用。**
>
> 这不是权限模型，是 manifest 内部的一致性 lint。校验比较的两个集合——「工具所需」
> 与「插件声明」——**都来自插件作者自己写的同一个 manifest.json**，作者改任意一边
> 即可让校验恒过（顶层写满四个权限，或干脆不写 `tools[].permissions`）。
>
> 更重要的是，**声明与实际行为完全不挂钩**：声明了空权限的工具，方法体里照样可以
> 读写任意文件、发任意网络请求。这四个字符串在后端只用于日志、上述集合比较和前端
> 标签展示，没有任何 FileService / HTTP 客户端 / EditorBridge 会去查它们。
>
> 它的真实价值：帮**诚实的**作者暴露"忘了声明"的疏漏，以及给人工审查提供一份可读的
> 能力自述。对恶意插件零防御力。

> **Web 插件（§8）是例外，也是这套声明第一次真正落地的地方。** 那类插件不进 JVM，
> 跑在 opaque origin 的 sandbox iframe 里，唯一的出口是 postMessage 桥；桥的宿主端
> 逐调用比对 `permissions`（缺 `file_read` 时 `files.*` 直接返回 `permission_denied`），
> `network` 还会改写静态响应的 CSP `connect-src`。同一串字符串，在 JAR 插件上是自述，
> 在 Web 插件上是**由浏览器与宿主共同执行的边界**。

两级声明 + 分发时校验（实现在 `PluginService.missingPermissionsForTool()` +
`ToolRegistry.execute()`）：

- **插件级 `permissions`**：插件自述会用到的能力全集，人工审查的对象。
- **工具级 `tools[].permissions`**：单个工具自述运行所需的能力。
- **校验规则**：分发插件工具前检查「工具所需 ⊆ 插件声明」；有所需权限未在插件级
  `permissions` 声明时**拒绝执行**，返回
  `Error: permission denied — tool 'x' requires permission(s) [...] not declared in the plugin manifest "permissions"`。
- **v1 兼容**：工具未列入 `tools[]` 或未写 `permissions` 视为无敏感能力需求，直接放行；
  内置工具（不属于任何插件）不参与校验。

### 真实的信任边界在哪里

插件 JAR 与宿主**同一个 JVM、同一个 Spring 容器、同一份权限**。`URLClassLoader` 的
父加载器就是宿主自己，所以插件可以直接 `import com.checkba.*` 拿到 `DataSource`、
`SystemSettingService`（**AI 供应商 API Key 存在这里**）等任意 Bean，也能读写用户
home 下的任意文件、起子进程、改 JVM 全局状态。

Java 侧没有进程内沙箱可用（`SecurityManager` 已于 JEP 411 废弃、JEP 486 在 JDK 24
永久禁用，OpenJDK 官方给出的替代方案就是进程外隔离）。因此：

**安装一个 JAR 插件 = 信任它等同于信任一个本机应用程序。** 这一点对本地手放的插件
无法通过技术手段缓解，只能靠分发链路（签名、审核、封禁）把不可信来源挡在外面——
见 [docs/PLUGIN_DISTRIBUTION.md](PLUGIN_DISTRIBUTION.md)。

## 4. 后端工具（backendJars）约定

- 工具类需有**无参构造函数**，工具方法用 langchain4j 的 `dev.langchain4j.agent.tool.@Tool` 注解（当前宿主版本 **0.36.0**，编译时以 `provided` 作用域依赖 `langchain4j-core`，运行时由宿主提供）。
- 工具名 = 方法名，全局唯一；与内置工具或其他插件重名时后注册的覆盖先注册的（避免与内置工具重名）。
- 每个 JAR 一个 `URLClassLoader` 实例，**父加载器是宿主的应用 ClassLoader**——这是标准双亲委派，
  不是隔离：插件能看见宿主的全部类（Spring、项目自己的 `com.checkba.*` service/repository）。
  依赖冲突自行规避；无法解析的类会被跳过。
- `backendJars` 的路径必须落在插件目录内（含子目录），`../` 逃逸会被拒绝并记 ERROR。
- **`HostAware`（v2.4）**：工具类若实现 `com.checkba.plugin.api.HostAware`，宿主在无参构造实例化后
  立即调用 `setHost(PluginHost)`，注入按插件 id 绑定的宿主门面（项目文件 / 文本抽取与 OCR / 标签 /
  证据链接 / 后台任务 / 编辑器桥 / 设置 / LLM）。不实现则与旧规范完全一致。方法表见 §11。
  插件代码**只许**引用 `com.checkba.plugin.api.*`：SPI 之外的宿主内部类（`com.checkba.service.*` 等）
  虽然在同一 JVM 里看得见，但不是契约，随时会改；插件仓应有一条「源码不含 `import com.checkba.service`」
  的静态测试（ArchUnit 风格反射断言）。

## 5. 启用 / 禁用

- 默认**启用**；禁用名单持久化在 `system_setting` 表（key = `ai.plugins.disabled`，值为插件 id 的 JSON 数组），重启后保持。
- 查询接口：`PluginService.isEnabled(pluginId)`；工具归属：`PluginService.getPluginIdForTool(toolName)`。
- **v2 起 ToolRegistry 按启停过滤**（Phase 3A）：禁用插件后其工具在三处消费点全部不可见——
  LLM 拿不到工具规格（`getAllSpecifications`）、XML 协议解析不识别（`toolNamesLongestFirst`）、
  分发返回 not found（`resolve`）；重新启用即时恢复，内置工具不受影响。

### 禁用到底停掉了什么

| 时机 | 行为 |
|---|---|
| 启动 / rescan 时已处于禁用 | **JAR 不加载**：静态初始化块与构造器都不会执行，元数据仍登记以便管理页展示与启停 |
| 运行中禁用一个已加载的插件 | 工具立即不可见、不可分发，但**类已在 JVM 中无法卸载**——若插件在构造器里起了线程或注册了全局钩子，这些不会因禁用而消失，**需重启后端才能彻底停掉** |
| 运行中启用一个启动时被禁的插件 | 自动补加载其 JAR（`loadJarsIfAbsent`），工具随即可用 |

> 结论：禁用可以阻止**尚未加载**的插件运行，但不能撤销**已加载**插件造成的影响。
> 处置可疑插件的正确顺序是：禁用 → 重启后端 → 从 `plugins/` 目录移除。

### rescan 的限制

`rescan()` 清空元数据与工具映射后全量重扫，用于**发现新装插件**。已由旧 ClassLoader
加载的类不会卸载；替换同名 JAR 的新版本必须重启后端才能生效，否则运行的仍是旧类。
- 启停查询走内存缓存，TTL（配置 `ai.plugins.disabled-cache-ttl-ms`，默认 5000ms）过期后从
  `system_setting` 重读：同 JVM 内启停即时生效，外部直接改库在 TTL 内收敛，工具调用高频路径不打库。

## 6. HTTP API

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| GET | `/api/plugins/list` | 登录 | 插件列表：元数据 + `permissions` + `tools` + `toolCount` + `enabled` |
| POST | `/api/plugins/{id}/enable` | admin | 启用插件 |
| POST | `/api/plugins/{id}/disable` | admin | 禁用插件 |
| POST | `/api/plugins/rescan` | admin | 重新扫描 plugins/ 目录，返回 `{ code, pluginCount, toolCount }` |
| GET | `/api/plugin-web/{id}/**` | 无 | Web 插件静态资源（`plugins/<id>/web/` 之下），见 §8.2 |
| POST | `/api/plugins/{id}/tools/{tool}` | 登录 + 项目写权限 | **v2.5 新增**：直调插件工具，见 §8.7 |

管理接口鉴权与 AdminConfigController 一致：`X-Session-Id` 请求头 → session 用户名为 `admin`。

## 7. 插件携带 Skill（v2.1）

插件可通过 manifest 的 `skills` 字段携带 Skill（Skill 规范见 [docs/SKILL_SPEC.md](SKILL_SPEC.md)）：

```
plugins/
└── my-plugin/
    ├── manifest.json        # "skills": ["my-skill"]
    └── my-skill/
        ├── skill.yml
        └── prompt.md
```

- `skills` 中的每一项是**相对插件目录**的 skill 子目录名；目录不存在时记 WARN 跳过。
- `PluginService` 扫描时只**收集目录**（`getPluginSkillDirs()`），skill.yml 的解析、注册与
  启停统一由 `SkillRegistry` 负责，并记录来源插件 id（`sourcePluginId`）。
- **插件被禁用时，其携带的 skill 不参与触发匹配**（管理页仍可见）；插件重新启用即恢复。
- skill 自身的启停独立持久化（`ai.skills.disabled`），与插件启停叠加生效。

## 8. Web 插件（v2.3）

`frontendEntry` 从「预留，v1 不加载」正式激活。一个只会写 HTML/JS 的开发者由此能造出
看得见的东西——不需要 Java，不需要编译，`web/index.html` 就是全部。

```
plugins/
└── my-web-plugin/
    ├── manifest.json        # "frontendEntry": "web/index.html", "permissions": ["file_read"]
    └── web/
        ├── index.html
        └── awd-plugin-sdk.js
```

纯 Web 插件**可以没有任何 JAR**（`backendJars` 留空或不写）：这类插件不进 JVM，
风险量级比 JAR 低一整档。

### 8.1 frontendEntry 的两种形态

| 形态 | 例子 | 行为 |
|---|---|---|
| `web/` 之下的相对路径 | `web/index.html` | Web 插件：后端静态服务 + sandbox iframe + postMessage 桥 |
| `http(s)://` 绝对 URL | `https://example.com/panel` | 旧形态：iframe 直接打开外部页面，不加 sandbox、不握手、不响应桥调用 |

扫描时校验相对路径：必须以 `web/` 开头、canonical path 落在 `<pluginDir>/web/` 之下、
且文件存在。任一不满足则**置空并记 WARN**，当作没有前端入口，由宿主显示使用引导；不能让一个指到 `../../` 的入口把插件目录之外的文件服务出去。

### 8.1.1 工作区标签页与左栏协作

插件安装与界面入口解耦，按 `contributes.views` 声明提供界面（完整字段见 §17.2）。轻量皮肤、模板等可声明空数组，在主题切换等贡献点使用，不占侧栏或专属标签页；panel 插件只声明 `sidebar`；需要完整工作区的插件声明 `workspace` 并获得左侧按钮。两种视图同时声明时，左侧入口打开 panel，插件可用 `awd.ui.openWorkspace()` 打开自己的工作区。只有工作区时，左侧按钮直接开标签，不强制打开简介 panel。

缺省或 `null` 的 `views` 保持旧插件行为：有 `frontendEntry` 时工作区使用 `PluginPane`，没有时使用 `PluginGuidePane`，并保留左侧简介导航。显式数组是完整的界面声明，不能用 `frontendEntry` 补出未声明的工作区；空数组与缺省必须区分。权限与界面形态独立，不按权限数量推断插件应占几个位置。

标签按 `pluginId` 跨左右窗格保持单例；重复点击聚焦已有标签。普通标签切换保留 iframe 和未提交输入，关闭标签、禁用、卸载、封禁或不兼容会移除实例。跨窗格移动可能重建 iframe，业务数据应按需持久化。项目视图需要当前项目，全局视图可在无项目态使用。

工作区快照只存插件身份和展示名；恢复时用当前启用清单及视图声明核验，入口 URL、权限与开发安装标志取当前元数据，不能信任快照。声明改为无工作区时清理旧标签。已有沙箱与桥协议保持不变，不增加 `allow-same-origin`。

开发验收应按插件实际贡献点覆盖安装、启用、主要操作和禁用清理。轻量插件检查无多余侧栏/标签；panel 检查窄栏操作；工作区检查单例聚焦、切换保活、关闭重开。宿主源码合并与客户端发版分别验收，不能把源码已支持当成旧客户端已升级。

### 8.2 静态服务与 CSP

`PluginWebController`（`GET /api/plugin-web/{id}/**`）把 `plugins/<id>/web/` 服务出来。

**不需要登录态**：这里只有插件包自带的静态资产，没有任何用户数据；而承载它的 iframe
是 opaque origin，本来也带不出任何凭据。要登录既没有安全收益，还会让 iframe 直接白屏。

四道守卫：

1. id 必须过 `^[a-z0-9][a-z0-9-]{1,49}$`；
2. 目标文件 canonical path 必须落在 `<pluginDir>/web/` 之下（同时挡 `../` 与符号链接）；
3. 只服务**已启用**插件——未安装 / 已禁用 / 被平台封禁一律 404（不是 403：不泄露
   「这个 id 存在但被禁用了」），与「禁用即不加载 JAR」同一口径；
4. 响应头：

| 头 | 值 |
|---|---|
| `Content-Security-Policy` | `default-src 'none'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; font-src 'self' data:; connect-src 'none'` |
| 同上，manifest 声明了 `network` 时 | 末段换成 `connect-src https:` |
| `X-Content-Type-Options` | `nosniff` |
| `Cache-Control` | `no-cache` |
| `Content-Type` | 按扩展名（html/js/css/json/svg/png/jpg/gif/webp/ico/woff/woff2/ttf/otf/txt/map），其余 `application/octet-stream` |

### 8.3 sandbox 与桥

宿主端在 `PluginPane.vue`：iframe 带 `sandbox="allow-scripts allow-forms"`，
**绝不含 `allow-same-origin`**。

> 这一条是整个模型的地基。iframe 一旦与应用同源，插件脚本就能读到 localStorage 里的
> `X-Session-Id` 并打全部 `/api/*`，等于把宿主的全部权限白送出去。没有它，iframe 是
> opaque origin，除了 postMessage 桥没有第二条路。

桌面端的插件页里没有 `RTCPeerConnection`（WebRTC 的 ICE 收集会让 macOS 防火墙弹窗），
`src` 为 `javascript:` 的 `<iframe>`/`<frame>` 一插入就会被宿主移除；需要空白子框架请用 `about:blank` 或 `srcdoc`。

协议（宿主端、SDK、官网模板与宿主模拟器共用同一份契约，任何一方单独改动都会让插件跑不起来）：

```
握手  宿主 -> 插件   { awd: 1, type: "init", context: { pluginId, projectId, language, theme, themeTokens } }
请求  插件 -> 宿主   { awd: 1, type: "call", seq, method, params }
响应  宿主 -> 插件   { awd: 1, type: "result", seq, ok, result | error: { code, message } }
主题  宿主 -> 插件   { awd: 1, type: "theme", theme: "light"|"dark", tokens: { "--awd-*": "..." } }   (v2.6)
事件  宿主 -> 插件   { awd: 1, type: "event", event, data }   (v2.7，需先 events.subscribe，见 §8.8)
```

**主题通道（v2.6，宿主 0.27.4 起）**：照 VS Code 给 webview 注入 `--vscode-*` 变量的机制。
`init.context.themeTokens` 与 `theme` 推送里的 `tokens` 是同一张表——宿主当前生效主题的全部
语义色令牌（`--awd-bg` / `--awd-surface` / `--awd-text` / `--awd-border` / `--awd-accent` 等，
名单以宿主 `frontend/src/utils/appTheme.js` 的 `THEME_TOKEN_NAMES` 为准）。SDK 收到即自动：
`documentElement` 挂 `data-theme="light|dark"`、`body` 挂 `awd-theme-light`/`awd-theme-dark`
class、逐个令牌写成 iframe 内的 CSS 自定义属性。插件因此**写 CSS 就能跟随主题**：

```css
body { background: var(--awd-surface, #fff); color: var(--awd-text, #1a1a1a); }
```

（fallback 值是给老宿主准备的：老宿主的 `init` 只有 `theme` 字符串没有 `themeTokens`，
SDK 降级为只挂 `data-theme`/class，不注入变量；老宿主也不发 `theme` 推送，面板停在握手
快照。老 SDK 遇到新宿主的 `theme` 推送则静默忽略——两个方向都不会坏。）
需要脚本联动的用 `awd.theme.onChange(cb)`（见 §8.5）。

来源校验是双向的：宿主校验 `event.source === iframe.contentWindow`，插件校验
`event.source === window.parent`。两侧 `postMessage` 的 targetOrigin 都只能是 `'*'`——
opaque origin 使然，不能靠 `event.origin` 判断。

握手时机：宿主在 iframe `load` 之后立刻发 `init`。**SDK 必须用同步 `<script>` 引入且
排在业务脚本之前**，晚注册监听会错过握手，`ready()` 将永远挂起。

### 8.4 v1 方法表

| 方法 | 参数 | 返回 | 权限 |
|---|---|---|---|
| `context.get` | `{}` | context 对象本身（不包层） | — |
| `files.list` | `{}` | `{ files: [{ path, name, size }] }`，`path` 是项目内相对路径 | `file_read` |
| `files.read` | `{ path }` | `{ path, content, truncated }`，文本上限 5 MB，超限截断且 `truncated: true`（不报错） | `file_read` |
| `ui.toast` | `{ message }` | `{}` | — |
| `storage.get` | `{ key }` | `{ key, value }`，不存在时 `value: null` | — |
| `storage.set` | `{ key, value }` | `{}` | — |
| `evidence.link` | `{ anchor: { selection: true } \| { quote }, docPath?, targets: [{ path, locator?, relation?, method?, note? }] }` | `{ linkKey, targetIds: [] }` | `editor` |
| `evidence.list` | `{ docPath?, path?, sectionPath?, status? }` | `{ links: [{ linkKey, docPath, anchorText, sectionPath, status, targets: [{ targetId, path, locator, relation, method }] }] }` | `file_read` |
| `evidence.locate` | `{ linkKey, targetId? }` | `{}` | `editor` |

错误码：`permission_denied`（manifest 未声明所需权限，或读的不是可抽取文本的格式）、
`unknown_method`、`quota_exceeded`（插件级 KV 超 64 KB）、`not_found`（文件 / 链接 / 底稿位置不存在）、
`anchor_ambiguous`（`anchor.quote` 在文档里 0 或多处命中，或 anchor 形状不对）、
`no_selection`（`anchor.selection: true` 但编辑器当前没有选区）、
`no_active_document`（当前聚焦窗格没有打开的 Word 文档，或 `docPath` 不是它）。

**v2.5 新增方法**（宿主 0.27 起；老宿主对未知方法一律回 `unknown_method`，插件需按此降级）：

| 方法 | 参数 | 返回 | 权限 |
|---|---|---|---|
| `tools.invoke` | `{ name, args? }` | `{ output }`，`output` 是工具原始字符串输出（通常为 JSON，插件自行 `JSON.parse`） | 无独立 permission；工具名必须是本插件 manifest `tools` 里声明的，见 §8.7 |
| `chat.send` | `{ prompt }`，上限 4000 字 | `{}` | — |
| `ui.openFile` | `{ path }` | `{}` | `file_read` |

对应错误码：`invalid_params`（`tools.invoke` 缺 `name`，或 `chat.send` 的 `prompt` 为空）、
`invoke_failed`（`tools.invoke` 的目标工具未声明 / 执行出错）、
`quota_exceeded`（`chat.send` 的 `prompt` 超 4000 字）、
`not_found`（`ui.openFile` 的 `path` 在项目文件里找不到）。

`evidence.*`（EvidenceLink，P0）：

- 路径口径与 `files.*` 一致（项目内相对路径），宿主负责 path 与 fileId 的互换；
- `evidence.link` 只在**当前聚焦的 Word 文档**上建锚点：`{ selection: true }` 用当前选区，
  `{ quote }` 要求 `find_text_locations` **恰好 1 个**命中；锚点是命名书签（名 = `linkKey`，
  `EVID_<ULID>`），随后落库为 `createdByKind: 'plugin'` 的链接；`targets` 至少一条，
  `locator` 原样存为 JSON（页码 1 基、坐标 0..1）；
- `evidence.list` 不给 `docPath`/`path` 时查当前聚焦文档；`path` 是反查某份底稿被谁引用；
- `evidence.locate` 给 `targetId` 打开对应底稿（定位参数由工作台接手），不给则跳到文档里的书签。

插件级 KV 存在宿主的 `localStorage`，键为 `awd_plugin_kv_<pluginId>`，
每个插件总量上限 64 KB。

**v2.7 新增方法**（宿主 0.27.4 起；老宿主一律回 `unknown_method`，SDK 已内置降级）：

| 方法 | 参数 | 返回 | 权限 |
|---|---|---|---|
| `doc.exec` | `{ action, params? }` | `{ result }`，result 是原语的原始返回对象 | `editor` |
| `doc.active` | `{}` | `{ fileId, kind }`，kind ∈ writer/calc/impress；没有打开的文档时 `fileId: null` | `editor` |
| `events.subscribe` | `{ events: [名字…] }` | `{ subscribed: [当前生效集合] }` | 按事件（§8.8） |
| `events.unsubscribe` | `{ events: [名字…] }` | 同上 | — |
| `ai.request` | `{ prompt, system?, purpose? }` | `{ text, modelId }` | `ai` |
| `settings.get` | `{ key }` | `{ key, value }`，值统一是字符串 | 无（v2.9；只认 manifest.settings 声明的键，secret 的键回 `permission_denied`，未声明回 `not_found`） |

`doc.exec`（对位 VS Code TextDocument，生态路线 P1）：

- 目标恒为**当前聚焦窗格打开的文档**（与 `evidence.link` 同口径），没有 → `no_active_document`；
- `action`/`params` 与 AI 工具面的下发名**同一套**（doc_\*/sheet_\*/slide_\* 的安全子集）。
  白名单 = 宿主 SPI `PluginHostImpl.DOC_ACTIONS` 的同一份清单（§11.2 `Docs.exec` 行有全文）——
  JAR 与 Web 插件同一张能力面，不另造子集；前端镜像在 `frontend/src/config/pluginDocActions.js`，
  parity 测试 `doc-actions-parity.test.mjs` 对拍两份清单，漏一个就红。白名单外 → `action_not_allowed`；
- 写入自动带 `__agent` 标记：Writer 文档走修订、署名 "AI WorkDeck"，用户可逐条接受/拒绝；
  **Calc/Impress 没有修订机制，插件写入直接生效**——批量写入前插件应在自己的 UI 上先请用户确认；
- doc.exec 之后还有 executor 层 `EDITOR_ACTIONS` 第二道既有闸，插件绕不过。

`ai.request`（对位 `vscode.lm`，生态路线 P2）：

- 经平台 Credits 通道调**辅助模型**（便宜档，与自动打标签同一条），插件免带 Key；
  计费记在发起用户头上，日志带 pluginId 与 `purpose`（≤64 字符的用途自述）；
- `prompt + system` 合计 ≤ 16000 字符；每插件 **10 次/分钟**（`quota_exceeded`）；
- 服务端落点 `POST /api/plugins/{id}/ai/complete`（§8.7 同款安全闸：登录 → 插件启用未封禁 →
  manifest 声明 `ai` → 项目写权限 → 长度/频控 → 平台通道余额闸与记账全部继承既有链路）；
- 项目视图带当前 projectId，查项目写权限；`scope: "global"` 视图不带项目，同样可用，按用户记账、不归项目（宿主 0.94.1 起，dev-board#2069；此前全局视图一律「No access to this project」）；
- v1 刻意不开模型选择与流式——放宽走 `x-` 实验通道（§12.4）验证后再转正；
- 分工：**要工具、要落文档、要让用户看见过程 → `chat.send`；面板内一次性静默推理 → `ai.request`**。

对应新错误码：`action_not_allowed`（doc.exec 原语不对插件开放）、`ai_failed`（模型调用失败）、
`experimental_not_allowed`（x- 实验方法仅对 dev 安装开放，§12.4）。

要经过服务端的方法（`ai.request`、`services.request`、`bidLeads.*`、`projects.create`、`im.request`、`lawfirm.request`、`tools.invoke` 等）另有两个**不许自动重发**的错误码（dev-board#3198）：
`maybe_processed`（请求已送到、没等到结果，可能已经处理并计费：把 `message` 给用户看，由用户刷新确认后决定）、
`maintenance`（服务正在维护：停下，不连续重试）。

**表格化审阅补齐（宿主 0.81.0 起，待发版；老宿主按 `unknown_method` / 忽略 `locator` 降级）**：

| 方法 | 参数 | 返回 | 权限 |
|---|---|---|---|
| `ui.openFile` | `{ path, locator? }`：`locator` 只认 `{ type: 'docx', quote, occurrence? }` 与 `{ type: 'pdf', quote?, page?, occurrence? }`，`quote` 压空白后截 500 字符，`occurrence`（引文第几处，1 起的整数）只在有 `quote` 时保留，其余字段丢弃 | `{}` | `file_read` |
| `files.download` | `{ name, data }`：`data` 为 `ArrayBuffer` 或字节数组，≤ 20 MiB；`name` 只允许 `.xlsx` / `.docx` / `.csv`，宿主清洗文件名并按扩展名定 MIME | `{ started: true, name, saved? }`。桌面版等「另存为」对话框有了结果才回复：存好回 `saved: true`，并由宿主提示存放位置、给出「打开 / 在访达中显示」（插件不必再提示）；用户取消报 `cancelled`（插件宜静默），存盘失败报 `download_failed`；对话框超过约 50 秒未关先回不带 `saved` 的结果，结局仍由宿主提示。对话框默认落在系统下载/桌面目录（避开项目数据室目录，不误触版本记录脏标，dev-board#2556）。网页版立刻回复、不带 `saved`（浏览器下载栏即反馈） | `file_write` |

`locator` 与 EvidenceLink 定位符同形（`docs/EVIDENCE_CONTRACT.md`、§8.4 `evidence.*`），打开后由编辑器/预览的
`pendingLocator` 链路定位：Writer/Calc/Impress 按引文查找选中，PDF 有页码时翻页、只有引文时显示引文卡片。
sandbox 不含 `allow-downloads`，插件要导出办公文件只能走 `files.download`，与 `sensitive/download`、
`voice/download` 同一条宿主 Blob 下载路径。首个使用方：`official-plugins/tabular-review/`。

**文档库与逐份提取（宿主下一版起，待发版，dev-board#2506；老宿主一律回 `unknown_method`，插件须降级；本版 SDK 没有对应封装，一律 `awd.call(方法, 参数)` 直调，SDK 糖衣见后续卡片）**：

| 方法 | 参数 | 返回 | 权限 |
|---|---|---|---|
| `docs.list` | `{ kind? }` | `{ docs: [{ id, name, kind, version, updatedAt, updatedBy, entryCount, sizeChars }] }`，`updatedBy` 是显示名 | 无独立 permission；需项目上下文 |
| `docs.create` | `{ name, kind }`，`name` 1-120 字符，`kind` 匹配 `[A-Za-z0-9._-]{1,32}` | `{ doc }` | 同上，项目写权限 |
| `docs.get` | `{ id, prefix?, keys?, after?, limit? }`，`limit` 默认 500、最大 2000 | `{ doc, entries: [{ key, value, version }], next? }`；一页另限约 100 万字符的值，`next` 是下一页的 `after` | 同上，项目读权限 |
| `docs.patch` | `{ id, set?: {key: value}, remove?: [key], ifVersions?: {key: 版本} }`，`ifVersions` 里版本 0 = 「必须还不存在」 | `{ version, entries: [{ key, version }], conflicts?: [{ key, version, value, updatedBy }] }` | 同上，项目写权限 |
| `docs.rename` / `docs.delete` | `{ id, name }` / `{ id }` | `{}`；删除级联删掉该文档的提取运行与单元格 | 同上，项目写权限 |
| `extract.start` | `{ tableId, files: [fileId], columns: [{ id, title, prompt, type, choices?, guidance?, dependsOnColumnIds?, playbookFileId? }], language, skip?: [[fileId, colId]], fileGroups?: { [primaryFileId]: [fileId, ...] }, dependencyValues?: { [fileId]: { [colId]: { basis?, text?, reason? } } } }` | `{ runId }`；该表已有进行中的运行时报 `run_in_progress` | `file_read` + `ai`；项目写权限 |
| `extract.estimate` | `{ fileIds: [fileId], columns, language?, tableId?, skip?, fileGroups? }`，`columns`/`skip`/`fileGroups` 同 `extract.start`，`tableId` 可省（第一次运行前还没有表）；`fileIds` 也可写成 `files` | `{ calls, windows, cents, currency, channel, approximate: true, needsConfirmation, unread, ocr: 'billed_separately', sampled?, sampleSize? }`：≤300 份文件逐份读取估算，>300 份自动均匀抽样估算（≤60 份），`cents` 单位同 `run.cost`；不知道实际所用模型的价格时 `cents` 为 `null`（界面要说明无法估算，不能当作 0）；`channel` 为 `'own'`（用户在用自己的 AI 账户）时 `cents` 也是 `null`，界面写模型费用由用户自己的账户收取，不写无法估算。只读：不建运行、不调模型、**不做扫描件识别**（扫描件与读不了的文件不计入，个数在 `unread`），读到的正文进缓存供随后的 `extract.start` 复用；加密文件按文件指纹记住，文件没变时再估不重读；扫描件识别过之后，下一次预估就按可读计入。同一插件同一用户同时只算一次，前一次没算完时回 `quota_exceeded` | `file_read` + `ai`；项目写权限；计入 `docs.*` 的每分钟配额 |
| `extract.parseDrl` | `{ fileId?, contentBase64?, fileName?, text?, language?, maxColumns? }`：项目内文件或内存上传（≤10 MB，不落项目磁盘）的尽调清单 | `{ columns: [{ title, prompt, type, guidance? }], sourceName, truncated }`：AI 生成的建议列，不改表，由律师勾选调整后加入 | `file_read` + `ai`；项目写权限；计入 `docs.*` 的每分钟配额 |
| `extract.status` | `{ runId }` 或 `{ tableId }`（后者返回进行中的运行，没有则返回最近一次，从未运行过 `run: null`） | `{ run: { status, phase, tableId, language, counts, cost, estimate, needsConfirmation, remainingFiles, createdAt, confirmedAt, finishedAt, error, tableCost: { cents, unknownRuns, ownRuns, settled, currency, runs, excludedRuns, ocr } }, files: [{ fileId, status, charsRead, charsTotal, windows: "done/total", windowsDone, windowsTotal, pages, fullyRead, failureClass, failureDetail, retryable }] }`；`tableCost.unknownRuns` 是有过 AI 调用、结算与预估却都不知道的运行数，大于 0 时 `tableCost.cents` 为 `null`（界面要说明无法估算，不能当作 0）；`run.cost.channel` 为 `'own'` 的运行走用户自己的 AI 账户，没有金额，不进 `cents`、`runs`、`unknownRuns`，有过调用的个数在 `ownRuns`，大于 0 时合计不能叫全表合计 | `file_read` + `ai`；项目读权限 |
| `extract.results` | `{ tableId, sinceSeq?, limit? }`，`limit` ≤ 1000 | `{ cells: [...], maxSeq, next? }`，单元格形状见下 | 同上 |
| `extract.confirm` | `{ runId }` | `{}`；宿主弹**费用确认框**，用户同意才继续 | `file_read` + `ai`；仅发起人 |
| `extract.cancel` | `{ runId }` | `{}`，已完成的文件保留 | `file_read` + `ai`；项目写权限 |
| `extract.resume` | `{ runId }` | `{}`，接受 `interrupted` / `cancelled` / `partial` / `failed`，只重排未完成的文件和 `model_error` 的文件 | `file_read` + `ai`；仅发起人 |
| `extract.passage` | `{ tableId, fileId, quote, occurrence?, before?, after? }`，`occurrence` 默认 1，`before`/`after` 默认 200、最大 400 | `{ before, match, after, page? }`，取自运行核验引文所用的同一份文本；引文找不到报 `not_found` | 同上，项目读权限 |
| `ai.status` | `{}` | `{ ready, reason?: 'sign_in' \| 'no_balance' \| 'unavailable', channel: 'platform' \| 'byok' \| 'own' }`，`'own'` 是用户自己的 AI 账户 | `ai`；不需要项目 |
| `ai.signIn` | `{}` | `{ connected }`，宿主就地弹登录/连接账户 | `ai` |
| `ui.openSettings` | `{ section }`，`section` 只认 `'ocr'`（设置 → AI 功能设置 → 扫描件识别）；其余报 `invalid_params` | `{}`，宿主在工作台打开设置并定位到该分区，插件看不到也改不了设置本身（宿主下一版起；老宿主 `unknown_method`，插件退回纯文字提示）。会换掉工作台当前的标签，所以只在用户刚在**这个插件**里点击（焦点约 1 秒内刚移进插件的 iframe，且宿主有未过期的用户激活；在宿主别处点击或打字不算）且插件面板可见时生效，一次点击只开一次，否则 `permission_denied`：从按钮的点击处理里同步调用。焦点早已在插件里时宿主看不到之后的点击，这一次回 `permission_denied` 并让出焦点，用户再点一次即可 | `ai` |

既有方法的加法：`files.list` 每项多一个 `id`（字符串，改名后不变，插件的行应以它为键）；`ui.openFile` 除 `{ path }` 外也收 `{ fileId }`（两者都给时 `fileId` 优先）；`locator` 的 `quote` 可带 `occurrence`（1 至 10000 的整数，只在有 `quote` 时保留，表示第几处匹配，从 1 数）。xlsx / pptx 的引文也用 `{ type: 'docx', quote }`，宿主按文件类型选查找路径。

**文档库（`docs.*`）**：给插件存放 `storage.*` 装不下的数据（`storage` 是 64 KB 的 localStorage，且每台设备各一份），除小配置外一律用 `docs.*`。一个文档是一组 `key -> value`（value 是 JSON，每个 ≤ 16,000 字符），按条目计版本；`docs.patch` 整体一次生效（要么全写要么都不写），遇到 `ifVersions` 不符的条目不写入，而是作为**结果**（不是错误）返回 `{ version, entries: [], conflicts }`，由插件决定如何合并。不同条目互不冲突。限额（超出报 `quota_exceeded` 并点名哪一项）：每插件每项目 ≤ 50 个文档；每文档 ≤ 120,000 条、≤ 3,200 万字符；每插件每项目合计 ≤ 1.28 亿字符；每次 patch ≤ 500 条、≤ 100 万字符；键匹配 `[A-Za-z0-9:._-]{1,160}`；每（插件，用户）每分钟 ≤ 300 次文档调用；带 `keys` 的读取过大也报 `quota_exceeded`。可见性：项目里有读权限的成员都能看到该插件在这个项目里的文档，有写权限的成员可改，**客户（CLIENT）角色一律拒绝**；这些文档不随云端同步（要共享用导出）。桌面单机模式是本机自己的一份。

**逐份提取（`extract.*`）**：宿主替插件把项目文件逐份读完、按列提问、核验引文，插件只管渲染。生命周期 `queued → reading → awaiting_confirmation（仅大批量）→ running → done | partial | cancelled | interrupted | failed`；`run.phase` 为 `reading` / `confirming` / `extracting` / `finished`。后端重启后运行标为 `interrupted`，**不会自动继续**，须由发起人 `extract.resume`。每表同时只有一个进行中的运行，每用户最多 2 个，每运行同时处理 ≤ 3 份文件、≤ 4 次模型调用。限制：每次 ≤ 2,500 份文件、≤ 50 列、≤ 100,000 个单元格，每份（或每个文件组）最多读 2,000,000 字符（超出为「部分读取」）；单个文件组最多 20 份成员文件。列：`type` ∈ `text | yesno | date | amount | quote | choice`；`title` ≤ 200，`prompt` ≤ 500，`guidance` ≤ 1000，`choices` ≤ 30 项、每项 ≤ 100 字符；可选 `dependsOnColumnIds`（最多 5 列，强制无环拓扑波次执行，依赖列为 `silent`/`not_read`/缺失时自动跳过并记 `failure.class:'dependency_skipped'`）与 `playbookFileId`（项目内参考标准文件，最多读 30,000 字作为比对基准）。文件组按成员顺序联合审阅，每条引文精确归属到具体成员文件（`quotes[].fileId` / `quotes[].fileName` / `locator.fileId` / `locator.page`）。每文件每次调用只放一份文件、每次最多 10 列；每个窗口都发给模型；同一文件、同一列有多个窗口的候选答案时再做一次小的合并调用，后面的补充协议 / 修订覆盖前面，矛盾只报告、不裁决；每条引文由服务端在原文里逐字核验，核验不过的引文丢弃并把答案标 `verified:false`；文件没读全不能回答「没有该条款」。

- **费用**：运行估算超过 **300 次模型调用**时进入 `awaiting_confirmation`，`extract.confirm` 由宿主渲染确认框（插件无法绕过、也看不到按钮）；用户拒绝返回 `declined`。费用记在**发起运行的用户**名下（平台通道扣其 Credits，BYOK 走其自己的 Key），其他成员只能查看；只有发起人能 `confirm` / `resume`（他人报 `permission_denied`），有写权限的成员都可 `cancel`。`run.cost = { estimateCents, settledCents, settled, currency, channel, ocr }`，单位是分（保留两位小数，小额运行不足一分），币种为钱包币种（汇率与加价同模型选择器），汇率未知时为 `USD`；`settledCents` 在关联用量全部对上账、或运行结束满 30 分钟（此时取已对上账的合计，平台按累计差分记账，单次运行的结算额是近似值）之前为 `null`、`settled:false`，界面应写「约 X」。平台通道不向用户展示 token 数。实际调用设硬上限：`max(估算调用数 × 1.2, 300)`（JSON 不合格的重问、合并重问都算在内），到达后运行停下为 `partial`（一份没完成则 `failed`），`run.error` 写明原因，未答的格子为 `not_read` + `failure.class:'model_error'`（可重试），发起人 `extract.resume` 时按剩余部分重新估算、超过门槛再确认。运行中插件被停用或封禁时同样停下。若运行之后钱包币种或通道变了，该运行的 `settledCents` 保持 `null`（按估算显示）。
- **单元格**（`extract.results` / 单元格行）：`{ fileId, columnId, seq, runId, updatedAt, promptHash, status: 'done'|'stale_prompt'|'stale_file'|'pending'|'running', basis: 'clause'|'silent'|'not_read', verified, value: { type, text?, bool?, reason?, date?, amount?: { value, currency }, choice?, check?: { note } }, detail?, quotes: [{ text, locator: { type, page?, quote, occurrence? }, window }], looked?: { windows: 'n/n', chars: 'r/t', related? }, conflict?: { kind: 'words_vs_figures'|'inconsistent'|'amended', note, quotes }, failure?: { class, detail, retryable } }`。`basis:'clause'` 才有引文；`silent` 表示读完全文没找到相关条款，`looked` 说明查了哪里；`not_read` 表示没读全或失败，**不能当作「没有该条款」**。`quotes[].window` 为 1 起的窗口序号；`yesno` 的 `value.text` 由宿主按运行语言生成（`bool` 是真值）；`words_vs_figures` 冲突时不给 `value.amount`，`value.text` 同时写出两个金额；只有一处引文且含修订的单元格也带 `conflict.kind:'amended'`。`amended` 时 `conflict.quotes` 只放**被修改的原条款**，且一定是与修改条款不同的另一段原文；原文里没有这一条（补充协议新增的）就是空数组——插件不要把 `quotes` 当作原条款再显示一遍。`value.check` 表示引文没有直接写明这个答案（模型推断、拼合，或答案自称「隐含」「可能构成」），`note` 是宿主的一句固定说法，插件应把这一格算作「需核对」。理由结论是「未约定」、或只是转述别的合同条款的回答，宿主按未找到（`silent`）处理，不给标题值。`pending` / `running` 的单元格保留上一次的答案字段（界面置灰）；取消或中断时，有旧答案的回到 `done` 并保留，没有的成为 `not_read` + `failure.class:'cancelled'`。`stale_file` 在每一页（含增量轮询与分页的后续页）都按文件戳计算；`maxSeq` 在取这一页之前读出，页里只有 `seq ≤ maxSeq` 的单元格，下一次用 `sinceSeq: maxSeq` 轮询不会漏掉两次查询之间写入的单元格；`stale_prompt` 只在**后续运行**发给宿主的列提示词哈希变化而该单元格不在那次范围内时标出，没有重跑的提示词修改宿主看不到，插件应自己比较 `promptHash`。
- **`promptHash`**：对该列实际发送的值计算 `JSON.stringify([title, prompt, type, choices || [], guidance || ''])` 的 UTF-8 的 SHA-256，取前 32 个十六进制字符。按**原值**算：宿主不去首尾空白、不补默认 `type`，没给的 `title` / `prompt` / `type` 按 `undefined`（序列化为 `null`）计。
- **失败类**（`failure.class` / `files[].failureClass`）：`no_text_layer`（扫描件且发起人的「扫描件识别」不是「允许云端识别并计费」，宿主不会为此调用 OCR；允许时运行读文件会按该设置识别，所以改了设置后「重读」即可。`failureDetail` 写明去哪里改设置）、`corrupt`、`empty`、`encrypted`（以上不可重试）、`too_large`（只读了一部分，已找到的答案保留，未命中的格子为 `not_read`）、`model_error`（某窗口的模型调用重试后仍失败，`retryable:true`）、`no_permission`（文件已被删除或无权读取）、`cancelled`。`failureDetail` 与 `run.error` 是宿主给的固定说法（中文或英文，不含服务商原话或本机路径），插件界面应按 `failureClass` 自己翻译。`extract.start` 在建好运行后失败时，该运行记为 `failed`（`extract.status({ tableId })` 会把它作为最近一次返回），不占「每表一个 / 每人两个」的名额。`extract.cancel` 遇到刚好跑完的运行报 `invalid_state`，不会把已完成的运行改成 `cancelled`。`run.tableCost` 是这张表所有运行（同一币种）的花费合计，每次运行按已结算金额、未结算的按预估；只重读一份读不了的文件这类没有调用 AI 的运行 `cost` 为 0，界面显示表的花费应使用 `tableCost`。别的币种的运行不能相加，不计入 `cents`，个数在 `tableCost.excludedRuns`（大于 0 时界面不能把合计说成整张表的花费）；未结算的旧运行结束满 30 分钟后结算额落库。**扫描件的云端识别（OCR）另行计费**：运行读文件时按发起人的设置识别的扫描件，按页扣发起人的 Credits（BYOK 按其 OCR 服务的规则），不在估算、300 次确认门槛、调用上限、`run.cost` 与 `tableCost` 的金额里；`cost.ocr` 与 `tableCost.ocr` 恒为 `"billed_separately"`，界面在花费旁写「不含扫描件识别（另行计费）」。
- **错误码**（本节新增）：`quota_exceeded`（文档库任一限额）、`not_found`（文档 / 运行 / 引文不存在）、`invalid_params`、`permission_denied`（缺 `file_read` / `ai`、CLIENT、非发起人 confirm/resume）、`invalid_state`（运行当前状态不允许该操作）、`declined`（用户拒绝费用确认）、`ai_unavailable`（没登录或没余额，启动时即拒）、`no_project`（没有打开项目）、`cancelled`（调用期间插件会话已切换）、`run_in_progress`（该表已有进行中的运行）。**SDK 注意**：SDK 1.9.0 只复制桥错误的 `code` 与 `message`，`run_in_progress` 带的 `runId` 到不了插件，收到后用 `extract.status({ tableId })` 重新取进行中的运行。

### 8.5 SDK 表面

源头在 [sdk/plugin-sdk/awd-plugin-sdk.js](../sdk/plugin-sdk/awd-plugin-sdk.js)；
官网插件模板 zip 里的那份是**逐字节一致的分发副本**。

```html
<script src="awd-plugin-sdk.js"></script>
<script>
  const ctx = await awd.ready();      // resolve 值即 awd.context
  const files = await awd.files.list();   // 糖衣：直接是数组
  const doc = await awd.files.read(files[0].path);  // 原始 result
  const n = await awd.storage.get('clicks');        // 糖衣：直接是值
  await awd.storage.set('clicks', (n || 0) + 1);
  await awd.ui.toast('你好');
</script>
```

`awd.call(method, params)` 原样调用任意 v1 方法并返回宿主的 `result`；
只有 `files.list()` 与 `storage.get()` 做了解包糖衣，`files.read()` 与 `call()` 返回原始 result。
`awd.evidence.link(params)` / `awd.evidence.list(params)` / `awd.evidence.locate(params)` 是
三个 `call` 的直通包装，同样返回原始 result。

**v2.5**：SDK 版本号 `1.0.0` → `1.1.0`（`awd.version`，与桥协议版本 `PROTOCOL` 无关），新增
`awd.tools.invoke(name, args)`（解包糖衣，直接返回 `output` 字符串）、`awd.chat.send(prompt)`、
`awd.ui.openFile(path)`，均为对应新方法的直通/糖衣包装。

**v2.6**：SDK 版本号 `1.1.0` → `1.2.0`。新增 `awd.theme.get()`（返回
`{ mode: 'light'|'dark', tokens }`）与 `awd.theme.onChange(cb)`（返回退订函数；
`cb(mode, tokens)` 在宿主推送主题切换时触发）。主题的自动应用（data-theme/class/CSS 变量）
不需要调用任何 API，SDK 收到消息即做。

**v2.7**：SDK 版本号 `1.2.0` → `1.3.0`。新增 `awd.doc.exec(action, params)`（解包糖衣，直接返回
原语结果）、`awd.doc.active()`、五个高频糖衣 `awd.doc.getText()/getSelection()/find(text)/
insertText(text)/addComment(anchorText, text)`、`awd.events.on(name, cb)`（返回退订函数，
自动向宿主 subscribe/unsubscribe；老宿主上照常返回退订函数、永不触发，插件不用写版本分支）、
`awd.ai.request(prompt, { system?, purpose? })`（解包糖衣，直接返回输出文本）。

### 8.6 开发工作流

官网插件模板 zip 带一份 `dev/host-simulator.html`——一个假扮宿主桥的静态页，
起个本地静态服务就能在浏览器里开发调试，不必装桌面端。模拟器的 sandbox 属性与桌面端
一致（同样没有 `allow-same-origin`）：调试时为了方便加上它，装进桌面端会立刻失败。

### 8.7 直调插件工具端点（v2.5）

`PluginController.invokeTool`：`POST /api/plugins/{id}/tools/{tool}`。设计意图：Web 面板做
结构化操作时直调自家 JAR 工具，绕过模型、不绕过任何安全闸——是桥 `tools.invoke` 方法
（见 §8.4）的服务端落点。

请求体：`{ projectId, args }`；鉴权走会话（`X-Session-Id`），不是插件自己的 postMessage 桥。

响应：`{ code: 0 | 1, output }`，`output` 是工具执行的原始字符串（`code: 1` 时装的是失败信息，
不是 HTTP 层错误）。

安全闸（自上而下，任一不过直接拒绝，不进 ToolRegistry）：

1. 登录会话有效（否则 401）；
2. 插件存在、已启用、未被平台封禁（否则 404，口径与 §8.2 静态服务一致——不泄露「存在但被禁」）；
3. `tool` 必须是该插件 manifest `tools` 里声明的名字（否则 404：不能借这条路调到别的插件或
   宿主内置工具）；
4. 调用者对 `projectId` 有**项目写权限**（`ProjectMemberService.hasWritePermission`，否则 403）；
5. 落到 `ToolRegistry.execute`：manifest `permissions` 校验（§3）、宿主 SPI 配额（§11.1）、
   `ToolContext` 的 `projectId`/`userId` 以服务端解析结果为准（不信任请求体里的用户身份）——
   与 AI 编排器调用同一插件工具时完全同一套闸，直调端点只是换了个触发源。

### 8.8 事件通道（v2.7）

对位 VS Code 的 `onDid*` 事件系统——此前插件感知不到宿主里发生的任何变化（尽调工作台
只能打开时拉一次）。显式订阅制：宿主只向订阅了的 iframe 推送，默认全静音。

```
订阅  插件 -> 宿主   events.subscribe   { events: [...] }  ->  { subscribed: [...] }
退订  插件 -> 宿主   events.unsubscribe { events: [...] }  ->  { subscribed: [...] }
推送  宿主 -> 插件   { awd: 1, type: "event", event, data }
```

首批三事件：

| 事件 | 订阅所需权限 | data | 触发时机 | 宿主侧节流 |
|---|---|---|---|---|
| `files.changed` | `file_read` | `{ projectId }` | 项目文件清单任何刷新（AI 建改文件、用户增删改、外部改动对账后） | 500ms 合并 |
| `selection.changed` | `editor` | `{ fileId }` | 编辑器光标/选区变化 | 300ms 合并 |
| `project.switched` | 无 | `{ projectId }` | 面板存活期间项目切换（当前架构下切项目会重建面板重新握手，此事件为未来面板持久化预留语义） | 无 |
| `settings.changed` | 无 | `{}` | **v2.9**：宿主设置表单保存后（只推给设置所属的插件），收到后重新 `settings.get` | 无 |

- **payload 刻意为空/极小**：事件是「该重拉了」的信号，不是数据通道——选区内容、文件清单
  由插件经 `doc.exec get_selection` / `files.list` 按各自权限闸拉取，推送本身不成为权限旁路；
- 权限不足或未知的事件名在 subscribe 时**静默剔除**（不报错），以回声的 `subscribed` 集合为准；
  未知事件名的宽容是向前兼容：新事件名发给老宿主不炸；
- 换插件（面板复用换 src）时订阅集合清零，新插件必须自己重新订阅；
- 宿主侧事件源：`FileTree.loadFiles()` 成功后与 `LibreOfficeEditor` 的 selection 中继各发一个
  应用级 `uni.$emit`（`awd:files-changed` / `awd:selection-changed`），`PluginPane` 按订阅转发。

## 9. 插件依赖原生资源包（packs，v2.3）

```json
{ "id": "my-plugin", "packs": ["litviz-fonts"] }
```

- 每项必须过与插件 id 同一套正则，非法项在解析时丢弃并记 WARN——这串字符会被拼进
  注册表 URL 与磁盘路径。
- **在线安装该插件成功后**，`PluginMarketService` 对每个 packId 调
  `NativePackService.installAsync()`。
- **装不上不回滚插件，只记 WARN**：pack 是独立分发物，有自己的状态机、进度条与重试面
  （`/api/packs/{id}/status`）。一次网络抖动不该吃掉用户刚装好的插件。

用途见 [NATIVE_PACK_DISTRIBUTION.md](NATIVE_PACK_DISTRIBUTION.md) §11.4：三方插件要带重资源时
声明 pack 依赖，不把 registry 的 20 MB 受理线撑大。

## 10. 版本演进

- **v1（0.4.x）**：声明式 manifest + 启停持久化 + 插件广场展示。
- **v2（Phase 3A）**：ToolRegistry 按启停过滤三处消费点 + `tools[].permissions`
  分发前权限校验（诚实声明模型）+ 启停缓存 TTL。
- **v2.1（Phase 3B）**：manifest 新增 `skills` 字段，插件可携带 Skill（见 §7 与
  docs/SKILL_SPEC.md）。
- **v2.2**：加载期收口——禁用即不加载 JAR（§5）、`backendJars` 路径逃逸校验（§4）；
  在线分发落地：平台 Ed25519 签名 + 人工审核 + 客户端验签 + 远程封禁，见
  [docs/PLUGIN_DISTRIBUTION.md](PLUGIN_DISTRIBUTION.md)。
- **v2.3**：`frontendEntry` 从「预留」激活为 Web 插件形态（§8）——`web/` 静态服务、
  sandbox iframe、postMessage 桥、CSP；**permissions 在 Web 插件上第一次成为真实的执行边界**。
  manifest 新增 `packs` 字段（§9）。
- **v2.4**：JAR 插件的宿主 SPI——独立 Maven 工件 `com.checkba:plugin-api:1.0.0`
  （`backend/plugin-api/`，纯接口、无第三方依赖、版本独立于桌面端、只加不破），`HostAware` 注入（§4），
  `PluginHost` 八个子接口（§11），后台任务 `plugin_job` 表 + `/api/plugin-jobs` + SSE
  `client_action: plugin_job_progress`，每插件每分钟 60 次宿主调用配额。manifest 无新增字段。
- **v2.5**：Web 插件直调工具端点 `POST /api/plugins/{id}/tools/{tool}`（§8.7），
  服务端落点在 `PluginController.invokeTool`；桥/SDK 新增 `tools.invoke`/`chat.send`/`ui.openFile`
  三个方法（§8.4、§8.5），SDK 版本号 `1.0.0` → `1.1.0`。manifest 无新增字段。
- **v2.6**：主题通道（§8.3/§8.5）——`init.context.themeTokens`、宿主推送 `type:"theme"`、
  SDK 自动注入 CSS 变量与 `awd.theme.*`。SDK `1.1.0` → `1.2.0`。manifest 无新增字段。
- **表格化审阅补齐（宿主 0.81.0 起，待发版）**：`ui.openFile` 增加可选 `locator`，新增 `files.download`（§8.4）；
  SDK 未加糖衣，插件用 `awd.call` 直调。
- **文档库与逐份提取（宿主下一版起，待发版，dev-board#2506）**：桥新增 `docs.list/create/get/patch/rename/delete`、
  `extract.start/status/results/confirm/cancel/resume/passage`、`ai.status`、`ai.signIn`；`files.list` 每项加 `id`，
  `ui.openFile` 收 `fileId`，`locator` 加 `occurrence`（§8.4）。只加不改；本版 SDK 无封装（SDK 糖衣与官网宿主模拟器是后续卡片），
  插件用 `awd.call` 直调；老宿主回 `unknown_method`。版本号未升：同「表格化审阅补齐」，随宿主发版时一并定号。
- **v2.9（当前，宿主 0.28 起）**：生态路线 P4（dev-board#284）——声明式长尾四贡献点（§14）：
  `contributes.templates`（新建入口 + AI 工具 `list_contributed_templates`/`create_file_from_template`）、
  `contributes.styleProfiles`（可选为全局默认，插在解析链「项目画像」与「系统默认」之间）、
  顶层 `settings`（广场详情页表单 + 桥 `settings.get` + `settings.changed` 事件）、
  l10n 字符串表（`l10n/<lang>.json` + `%key%` 引用）。SDK `1.3.0` → `1.4.0`。
- **v2.8（宿主 0.28 起）**：生态路线 P3（dev-board#283）——evidence.retrieve.v1 升格公开
  Provider 协议：manifest 新增 `contributes.evidenceSources`（§13），plugin-api 1.1.0 → 1.2.0
  新增 `com.checkba.plugin.api.evidence` 包（EvidenceProvider / EvidenceQuery / EvidenceItem /
  EvidenceProviderConformanceKit）；宿主侧 EvidenceRetrieverRegistry 开放外部注册。
- **v2.7（宿主 0.27.4 起）**：生态路线 P0-P2 同批落地（dev-board#280/281/282）。
  P0 治理：manifest 新增 `minHostVersion`（§2）、实验 API `x-` 前缀机制与只加不改章程（§12）、
  管理页展示不兼容/封禁原因；P1 文档读写权：桥 `doc.exec`/`doc.active`（§8.4）+ 事件通道
  `events.*` 与 `type:"event"` 推送（§8.8）；P2 AI 调用权：桥 `ai.request` + 权限值 `ai`（§3）+
  端点 `POST /api/plugins/{id}/ai/complete`。SDK `1.2.0` → `1.3.0`。
- 规划中：进程外插件形态（MCP server）为不需要独立 UI 的插件提供真正的隔离边界。
  **进程内沙箱不在规划中**——Java 侧无此能力（§3），不要再把它列为待办；
  Web 插件那条路已经用「不同源 + 桥」拿到了同等效果，代价是能力必须逐个显式开放。

## 11. 宿主 SPI（`plugin-api`，v2.4）

工件 `com.checkba:plugin-api`（当前 **1.3.0**：1.1.0 加 `Evidence.linkAtQuote`，1.2.0 加
`evidence` 包——见 §13，1.3.0 加 `PluginSessions`——见 §18；源码 `backend/plugin-api/`，Java 21，无第三方依赖）。
不在远端仓库：本地 `mvn -q -f backend/plugin-api/pom.xml install` 后，插件以 `provided` 依赖它
（示例 `examples/hello-plugin/pom.xml`）。**只加不破**：已发布的方法签名与 record 字段不改不删，
新增能力走新方法 / 新 record 字段追加。

### 11.1 注入与调用上下文

```java
public interface HostAware { void setHost(PluginHost host); }
public interface PluginHost {
    String pluginId(); ToolCall call();
    Files files(); Text text(); Tags tags(); Evidence evidence();
    Jobs jobs(); Docs docs(); Settings settings(); Llm llm();
    default PluginSessions sessions(); // 1.3.0；旧实现默认抛 UnsupportedOperationException
    default Background background();   // dev-board#1888；旧宿主默认抛 UnsupportedOperationException
    default Tasks tasks();             // dev-board#1888；需 manifest 声明 tasks 权限
}
public record ToolCall(Long projectId, String conversationId, Long userId, String modelId) {}
```

- `call()` 是**服务端**的调用上下文（ThreadLocal）：工具分发期由 `ToolRegistry` 在分发插件工具前绑定、
  分发后清除；后台任务体内由宿主按 `Jobs.start` 时的快照重新绑定。模型传进工具参数里的 projectId /
  userId 一律不可信，以 `call()` 为准。
- 两种线程之外（插件自己起的线程、静态初始化）调用宿主 → `IllegalStateException`。
- `background().schedule(tool, argsJson, enabled)`：为当前 `call()` 的用户/项目登记一项宿主周期调用（约每 5 分钟），
  宿主以登记身份经 `ToolRegistry.execute(..., "plugin-background")` 调本插件 manifest 声明的工具——与面板直调同一条链路，
  面板关着也运行。工具自己负责节流和「开关已关」时的空操作；插件停用时跳过、失去项目写权限或不再声明该工具时删除登记。
  参数为不超过 2 KB 的 JSON 对象；登记存宿主 `system_setting`（`plugin-background.registrations`）。
- `tasks().create(projectId, title, notes, dueDate, fileIds)`：以当前用户建项目事项，走宿主服务表 `calendar.create`
  的同一套成员/写权限/CLIENT/SCRATCH 规则；未声明 `tasks` 权限即拒绝。
- **鉴权**：每个方法先校 `call().userId()` 对 projectId 的读/写权限（项目成员表），非成员抛
  `IllegalArgumentException`；fileId 必须属于该 projectId（IDOR 防护）。
- **配额**：每插件每分钟宿主调用上限（滑动窗口）——工具调用线程 60 次，后台任务线程（`JobContext` 绑定期间）1200 次，两者分开计数；超限抛 `HostQuotaException`。这是防 runaway，
  不是计费——`Llm` / `Text.ocr` 的钱按**用户 Credits** 在平台网关算，插件不自带 key。

### 11.2 方法表

| 子接口 | 方法 | 权限 | 宿主落点 / 备注 |
|---|---|---|---|
| `Files` | `list(projectId, parentId, recursive)` | 读 | 返回 `FileInfo{id,name,parentId,folder,fileType,size,path,sha256?,metaJson,updatedAt?}`（`updatedAt` 为 epoch millis、可 null，1.0.0 增量字段、永远是最后一个分量），`path` 从项目根起 |
| | `get(projectId, fileId)` / `open(projectId, fileId)` | 读 | `open` 返回整份字节的 InputStream |
| | `createFolderPath(projectId, segments)` | 写 | `ProjectFileService.ensureFolderPath`，逐级确保；某段是文件则抛 |
| | `write(projectId, parentId, name, bytes, ConflictPolicy)` | 写 | `RENAME` 同名自动 " (n)"，`FAIL` 同名抛；fileType 取扩展名 |
| | `move` / `rename` | 写 | 与前端文件树右键同一条服务路径（同名校验/环检测/物理搬迁都继承） |
| | `setMeta(projectId, fileId, patch)` | 写 | 浅合并进 `ProjectFile.metaJson`，值为 null 的键删除 |
| | `sha256(projectId, fileId)` | 读 | 算一次缓存到 `metaJson.sha256` + `sha256At`（= updatedAt），同版本不再读存储 |
| `Text` | `extract(projectId, fileId, maxChars)` | 读 | `DocumentTextService`（Tika / PDFBox） |
| | `ocr(projectId, fileId, OcrOptions)` | 读 | 图片直接、PDF 逐页渲染（150 dpi，上限 50 页）后走 `OcrService`（平台网关，扣 Credits）；`blocks=true` 时块粒度到页（网关不回坐标） |
| | `pdfPageTexts(projectId, fileId, from, to)` | 读 | PDFBox 分页文本，页码从 1 起闭区间，`to<=0` = 到末页 |
| `Tags` | `getOrCreate(projectId, name, type)` | 写 | `TagService.getOrCreateTag`：同名不同型复用不改型；type 空 = NORMAL |
| | `tagFile` / `tagsOf` | 写 / 读 | 标签必须属于同一项目 |
| `Evidence` | `create(...)` / `addTargets(...)` | 写 | `EvidenceLinkService`，`createdByKind=plugin`（状态 active） |
| | `listByDoc` / `listByFile` | 读 | 精简 `LinkView{id,linkKey,docFileId,anchorText,sectionPath,sectionTitle,status,targets[]}` |
| `Jobs` | `start(kind, title, JobBody)` | 写（有 projectId 时） | 每插件 2 并发、多余排队；任务体在发起用户的计费作用域里跑；`JobContext.progress/checkCancelled/call/result` |
| | `status(jobId)` / `cancel(jobId)` | 读（status）/ 写（cancel），job 有 projectId 时；无 projectId 只认本插件 | 只认本插件的任务（别的插件的当不存在）；取消 = 标记 + 中断线程，任务体要在 `checkCancelled` 处配合 |
| `Docs` | `exec(action, params)` | 会话 | `EditorBridgeService.executeEditorCommand`；无 conversationId 抛 `IllegalStateException("no active conversation")`。action 白名单（`PluginHostImpl.DOC_ACTIONS`）**= AI 工具已暴露的 doc_\*/sheet_\*/slide_\* 下发名 ∪ EvidenceLink 书签原语**，完整清单：writer `insert_at_cursor replace_selection find_replace get_selection find_text_locations replace_nth_match delete_match delete_text get_paragraph modify_paragraph get_outline goto set_selection replace_at_position clear_anchors get_document_text get_cursor_context get_clauses select_paragraph collapse_selection delete_selection format_selection set_paragraph_format undo redo insert_paragraph insert_table insert_break insert_image insert_under_heading format_table get_formatting set_style set_numbering edit_header_footer apply_house_style add_comment list_comments reply_comment set_comment_resolved delete_comment list_revisions resolve_revision resolve_all_revisions set_hyperlink_at_anchor insert_footnote insert_endnote table_read table_set_cell table_add_row table_delete_row table_add_col table_delete_col set_style_profile apply_style_profile insert_toc set_page_setup`；EvidenceLink 书签/链接原语 `bookmark_selection get_bookmark_context goto_bookmark check_link_anchors get_selection_hyperlink set_selection_hyperlink insert_link_with_bookmark`（尽调插件建锚点必需，2026-08-22 复核裁决保留；`insert_link_with_bookmark` 的 url 只放行 `http(s)://` 与 `checkba://`，其它 scheme 双字段拒绝）；calc `sheet_get_overview sheet_read_range sheet_write_cells sheet_format_cells sheet_set_borders sheet_merge_cells sheet_set_row_col sheet_edit_rows_cols sheet_manage_sheets sheet_search sheet_find_replace sheet_select_range sheet_sort_range sheet_set_autofilter sheet_freeze_panes sheet_conditional_format sheet_set_data_validation sheet_define_name sheet_group_rows_cols sheet_protect_sheet sheet_add_chart sheet_add_image sheet_add_pivot_table sheet_add_comment sheet_get_comments sheet_delete_comment`；impress `slide_get_overview slide_get_page slide_goto slide_add_page slide_delete_page slide_move_page slide_add_text_box slide_add_shape slide_add_table slide_delete_shape slide_format_shape slide_format_text slide_read_notes slide_write_notes slide_set_layout slide_set_shape_text slide_replace_text slide_set_shape_geometry slide_set_hyperlink slide_table_read slide_table_set_cell slide_table_set_style slide_add_chart slide_format_chart slide_set_transition`。宿主自用（`load_document` / `export_document` / `export_pdf` / `doc_open_file_sync` / `set_zoom` …）与诊断原语（`debug_revisions`）不开放；`PluginHostImplTest` 扫 `DocumentEditTools` / `SlideEditTools` 源码里的下发名字面量，漏一个就红 |
| | `refreshFiles()` / `openFile(fileId, locator)` | 会话 | 刷新文件树 / 打开文件（locator 非空时追发 `client_action: plugin_open_locator {fileId, locator}`，工作台 `agentClientActions.js` 接到后走 `openFileLinkTarget` 打开并定位，与审阅面板「查看底稿」同一条路）；配额只计一次 |
| `Settings` | `get(key)` / `set(key, value)` | - | `system_setting`，键自动加前缀 `plugin.<id>.` |
| | `projectStyleProfileJson(projectId)` | 读 | 委托 `StyleProfileResolver`：项目 `_模板/画像.json` > `dd.styleProfile.default` > house-default，选中的画像 merge 到 house-default 之上后返回完整 JSON（与 `write_docx` / `doc_open_file` 同一份），永不为 null |
| `Llm` | `complete(system, user, LlmOptions)` | - | 平台通道；`modelId` 空 = 辅助模型（便宜档，与自动打标签同一条）；token 记账带 pluginId 日志 |

### 11.3 后台任务的外部面

- 表 `plugin_job`：`id`（26 位 ULID）、`plugin_id`、`kind`、`title`、`status`（queued / running / done /
  failed / cancelled）、`done` / `total` / `message`、`result_json`、`error`、`project_id`、`user_id`、
  `conversation_id`、时间戳。进度写库按 500ms 节流，内存态才是实时值；终态必落库；宿主重启时
  库里还在 queued / running 的统一标 failed（宿主重启）。
- REST：`GET /api/plugin-jobs?projectId=`、`GET /api/plugin-jobs/{id}`（登录 + 项目成员）、
  `POST /api/plugin-jobs/{id}/cancel`（写权限）。
- SSE：有 conversationId 时每次落库同时发 `client_action` `{action:"plugin_job_progress", jobId, pluginId,
  kind, title, status, done, total, message, error, conversationId}`；前端并入
  `BackgroundTaskIndicator`（类型 `PLUGIN_JOB`），挂载时按项目补拉在跑的。

### 11.4 示例

`examples/hello-plugin` 的 `helloListFiles`：实现 `HostAware`，经 `host.files().list(projectId, null, false)`
列项目根目录；manifest 为它声明 `file_read`。

## 12. 演进章程（v2.7 起，只加不改）

生态路线（docs/PLUGIN_API_ROADMAP.md）P0 的落地条款。VS Code 十几年不破坏兼容靠的是
流程不是天赋——本章是那套流程的本仓版本，**对规范本身的修改也受本章约束**。

### 12.1 只加不改

已发布即冻结：桥方法名/参数/返回字段/错误码、manifest 字段、SPI 方法签名与 record 字段，
发布后不改语义、不删除。扩展一律新增——新方法、新可选参数、record 末位追加字段
（`FileInfo.updatedAt` 先例）。

### 12.2 破坏性变更 = 新名字

语义变了就换名字、双轨共存（`editor_command`/`wps_command`、`evidence.retrieve.v1`→v2 先例）；
旧名至少保留一个发行周期，并在 §10 版本史标注摘除计划。

### 12.3 版本声明与降级

- 宿主每次扩桥：PLUGIN_SPEC 升小版本 + SDK 升版本号（两者独立，见 §8.5）；
- 插件用新能力：manifest 声明 `minHostVersion`（§2），官网模板默认生成；
- 老宿主对新方法回 `unknown_method` 是**契约**而非缺陷，SDK 的既定降级行为
  （events 静默、其余如实抛错）插件可以依赖。

### 12.4 实验 API（x- 前缀）

- 未定稿的桥方法一律带 `x-` 前缀（如 `x-ai.requestStream`）；`x-` 方法**可改可删**，不承诺兼容；
- **运行时闸**：宿主只对本机 dev 免签直装（`.awd-dev` 标记）的插件放行 `x-` 方法，
  其余一律 `experimental_not_allowed`——广场装的插件物理上调不到实验方法；
- **受理规则**：广场拒收调用 `x-` 方法的投稿（审核清单项；自动扫描是后续增强）；
- 转正流程（照抄 VS Code finalization）：有真实插件用过 + 有能跑的示例 + 形状复核
  （过窄/过宽三问）→ 去前缀进 §8.4 正式方法表 + SDK 出正式包装。

### 12.5 桥变更四处同步纪律

桥协议（§8.3-§8.8）任何变更，同一个 PR 里必须改齐：

1. 宿主端 `frontend/src/components/PluginPane.vue`；
2. SDK 源头 `sdk/plugin-sdk/awd-plugin-sdk.js` 及两份仓内逐字节副本
   （`examples/hello-web-plugin/web/`、`backend/src/main/resources/plugin-dev/`，
   parity 测试守着：前端 `sdk-parity.test.mjs`、后端 `PluginDevSdkParityTest`）；
3. 官网仓 `lib/plugin-template.ts`（SDK 内联副本 + `WEB_SDK_METHODS` + `dev/host-simulator.html`
   模拟器实现，**无自动对拍**，靠同批 PR 纪律——2026-08-29 实测漂移过一处注释，别再犯）；
4. `backend/skills/plugin-dev/prompt.md`（AI 写插件的权威 spec，不同步它 AI 就按旧契约写插件）。

外加：本规范升版（§10 记条目）；涉及 doc.exec 白名单时同步 `PluginHostImpl.DOC_ACTIONS`
与 `frontend/src/config/pluginDocActions.js`（`doc-actions-parity.test.mjs` 守着）。

### 12.6 官方吃狗粮

新官方面板能力先问「插件 API 能不能做」；做不了，优先补 API 而不是走私有通道。
不留私有超级 API，第三方才相信「官方能做的我也能做」。

## 13. 证据来源贡献点（contributes.evidenceSources，v2.8）

evidence.retrieve.v1（[docs/EVIDENCE_CONTRACT.md](EVIDENCE_CONTRACT.md)）升格为公开 Provider
协议：第三方按契约接新数据源（工商/裁判文书/财务库/行业库），宿主统一检索与展示——
数据源接一次，所有依据/尽调/核查场景全能用。设计定稿
`docs/superpowers/specs/2026-08-29-plugin-p3-evidence-provider-protocol.md`。

### 13.1 两条接入通道

**通道 A：JAR SPI**（plugin-api 1.2.0，包 `com.checkba.plugin.api.evidence`）

```java
public class MyRegistryProvider implements EvidenceProvider {
    public String sourceId() { return "my-plugin.company-registry"; }
    public List<EvidenceItem> retrieve(EvidenceQuery query) { ... }
}
```

- 宿主扫描 JAR 时自动实例化（无参构造 + `HostAware` 注入照旧）并注册进证据注册表；
- **双校验**：`sourceId()` 必须是 `<pluginId>.<name>`，且与 manifest 声明逐字一致——
  任一不满足拒绝注册并记 ERROR（声明是审查对象，必须真实）；
- 宿主侧每次调用 10 秒超时；异常/超时/返回 null 一律空列表降级，不炸编排主流程；
- 三必填（evidenceId/sourceUri/locator）由 `EvidenceItem` 构造器强制——缺定位符即丢弃、
  不得编造是契约红线，公开 record 与宿主内部各拦一道。

**通道 B：远程 MCP 声明**（零 Java 代码）

```json
"contributes": {
  "evidenceSources": [
    { "sourceId": "my-plugin.caselaw", "name": "判例库", "transport": "mcp",
      "server": { "url": "https://mcp.example.com/sse", "tokenSettingKey": "plugin.my-plugin.mcpToken" },
      "tool": "retrieve_evidence" }
  ]
}
```

- 只收 `http(s)` 的 `server.url`（streamable-http 传输）；远端工具收契约 §2 的
  snake_case 请求字段，返回 `{"items":[EvidenceItem...]}`，缺三必填的条目适配层丢弃并告警；
- **本地命令型（子进程）MCP 不受理**：那是 JAR 档的风险量级，等进程外插件形态立项后
  按其安全模型开放；声明了 `transport: "mcp"` 但没给合法 url 的条目解析时丢弃并 WARN；
- token 建议走 `tokenSettingKey`（`plugin.<id>.` 前缀的系统设置，可在线改），
  不要把密钥写死进 manifest。

### 13.2 声明字段

`contributes.evidenceSources[]`：`sourceId`（必填，`<pluginId>.<name>`，名段
`[A-Za-z0-9][A-Za-z0-9_-]*`）、`name`/`description`（广场展示与审查）、`transport`
（`spi` 缺省 / `mcp`）、`server{url, token?, tokenSettingKey?, timeoutSeconds?}` 与
`tool`（仅 mcp）。非法条目解析时丢弃并 WARN。

### 13.3 治理规则

| 规则 | 内容 |
|---|---|
| 冲突 | 同 sourceId 重复注册先到先得，后来的拒绝并记 ERROR |
| 启停 | 插件禁用/版本不兼容 → 其来源静默返回空列表（适配器自带启用位闸），重新启用即恢复 |
| rescan | 插件来源整批清空重建；内置来源（memory / ai.evidence.mcp-sources 配置的）不动 |
| dev 直装 | **不收** evidenceSources（数据源接入需广场人工审核；dev 校验直接报错） |
| conformance | `EvidenceProviderConformanceKit.run(provider, query)`（零依赖，任何测试框架可调）返回空列表 = 通过；广场受理要求附全绿运行记录 |
| 红线 | 自动爬取类 provider 不受理（验证码/合规风险，2026-08-21 拍板口径不变） |
| 版本 | 协议就是 evidence.retrieve.v1：字段只增不改，破坏性变更升 v2 双轨共存 |

示例插件：[examples/hello-evidence-plugin/](../examples/hello-evidence-plugin/)（SPI 实现 +
conformance 自测全绿）。宿主落点：`PluginService.registerEvidenceProvider` /
`registerDeclaredMcpEvidenceSources`、`EvidenceRetrieverRegistry.registerExternal`、
适配器 `PluginSpiEvidenceRetriever`。

## 14. 声明式长尾贡献点（v2.9）

对位 VS Code 的 languages/snippets/themes——生态数量大头是**零代码声明式插件**。
纯数据文件（JSON/docx/md），不进 JVM、不跑脚本，风险量级最低。设计定稿
`docs/superpowers/specs/2026-08-29-plugin-p4-declarative-contributions.md`（本节为实施后的权威形状，
与设计稿差异：设置值直接存 `plugin.<id>.<key>`——与 SPI Settings 同一命名空间，JAR 免转接；
新增 `settings.changed` 事件）。

### 14.1 文书模板（contributes.templates）

```json
"contributes": {
  "templates": [
    { "id": "labor-contract", "name": "%tpl.labor%", "genre": "contract",
      "file": "templates/labor.docx", "description": "适配 2026 劳动法修订", "language": "zh-CN" }
  ]
}
```

- `file` 相对插件目录（docx/md 等），解析期过相对路径守卫、读取期再过 canonical path 闸，20MB 上限；
- 入口：「新建 Word」按钮变成选择（「空白文档」永远第一项，actionsheet 只列前 5 份）；
  AI 工具 `list_contributed_templates` / `create_file_from_template`（同一条服务链路，
  RENAME 冲突策略）；
- `genre` 自由字符串（contract/pleading/opinion/report/letter…），不做硬枚举；
  `language` 声明后只在对应应用语言下出现。

### 14.2 样式画像（contributes.styleProfiles）

`file` 指向插件目录内的 styleProfile v1 JSON。用户在广场详情页「设为默认画像」后，
写端解析链变为：工具显式 JSON > 项目 `_模板/画像.json` > **选中的插件画像** >
SystemSetting `dd.styleProfile.default` > house-default（选择位 `ai.styleProfile.selected`，
值 `<pluginId>:<profileId>`；插件禁用/文件损坏自动退下一级并 WARN，坏 JSON 在选定时就被拒绝）。

### 14.3 设置（顶层 settings）

```json
"settings": [
  { "key": "region", "type": "select", "label": "%set.region%", "options": ["cn", "intl"], "default": "cn" },
  { "key": "apiToken", "type": "string", "label": "访问令牌", "secret": true }
]
```

- `type` ∈ `string | boolean | number | select`（select 必须给 `options`）；上限 20 条；
  key 过 `[A-Za-z0-9][A-Za-z0-9_.-]{0,63}`；非法条目解析期丢弃并 WARN；
- 存储：`system_setting` 的 `plugin.<id>.<key>`（与宿主 SPI `Settings` 同一命名空间——
  JAR 直接 `host.settings().get(key)` 读到用户配置）；值统一按字符串存取；
- **写入只经宿主表单**（广场详情页，admin 同启停口径；端点
  `GET/POST /api/plugins/{id}/settings`）——配置权在用户手里；保存后向该插件的面板推
  `settings.changed` 事件；
- `secret: true`：表单渲染密码框、回显只给尾 4 位、**不进插件桥**（桥 `settings.get`
  对 secret 键回 `permission_denied`）——密钥给宿主侧服务用，不给 iframe。主线方向是
  免配置（全走平台 Credits），secret 项主要服务自部署数据源类插件。

### 14.4 l10n 字符串表

插件目录 `l10n/zh-CN.json` / `l10n/en-US.json`（单文件 ≤256KB，值必须是字符串）。
manifest 与 contributes/settings 里的 `name`/`description`/`label` 值**整值**形如 `%key%`
时按当前应用语言查表；缺键回退 zh-CN 表，再缺回退 `%key%` 字面量（让作者看见漏了哪个键）。

### 14.5 形态与受理

声明式贡献点可叠加在任何插件形态上；**纯声明插件**（无 backendJars/frontendEntry/skills，
只有 manifest + 数据文件）风险量级最低，广场受理走最轻审核档。宿主落点：
`PluginContributionService`（模板/画像/设置/皮肤）+ `PluginService.localize`（l10n）+
`StyleProfileResolver` 插档；示例 [examples/hello-declarative-plugin/](../examples/hello-declarative-plugin/)。

### 14.6 外观皮肤（contributes.themes，v2.12）

```json
"contributes": {
  "themes": [
    {
      "id": "inkwash-zen",
      "name": "%theme.name%",
      "description": "%theme.desc%",
      "file": "themes/inkwash-zen.json"
    }
  ]
}
```

- `file` 指向插件目录内的皮肤 JSON（上限 20MB，过相对路径与 canonical path 双闸）。
- 皮肤 JSON 结构：
  - `roles.light` / `roles.dark`（或 `light` / `dark`）：键为 `--awd-*` 令牌名（可省略 `--awd-` 前缀，后端自动归一），值经过 `UNSAFE_CSS_VALUE` 安全过滤（拦截 `url()` / `expression()` / `@import` / `;` / `{` / `}` 等 CSS 注入面）。
  - `fonts`：`serif` / `sans` / `mono` 字体栈覆盖（映射为 `--awd-font-*`）。
  - `effects`：`aiPulseStyle`、`surfaceTexture` 等特征标记（挂载到 `html[data-skin-pulse]` / `html[data-skin-texture]`）。
  - `previewSwatches`：4 枚十六进制色样，用于插件广场详情页与顶部外观菜单预览。
- 选择位存 `system_setting` 的 `ui.theme.selected`（值 `<pluginId>:<themeId>`，空串表示恢复默认「温润纸墨」）；插件禁用或卸载时自动回退默认皮肤。
- 切换皮肤时，`frontend/src/utils/appTheme.js` 将当前明暗模式对应的令牌写入 `document.documentElement` 并触发 `APP_THEME_EVENT`；所有打开的 Web 插件 iframe 通过既有 v2.6 主题通道（`collectThemeTokens()` -> `PluginPane.pushTheme()`）自动同步最新皮肤计算值。
- 首批随包内置 3 款「圆融破圈」官方皮肤插件：`theme-inkwash-zen`（东方水墨 · 飞白禅圆）、`theme-anime-twilight`（日漫晨昏 · 逢魔之时）、`theme-aurora-glass`（深海极光 · 冰刃琉璃）。

### 律所审批恢复能力（宿主 0.100.0）

`lawfirm.request` 的方法签名不变。握手 `context.capabilities` 中的 `lawfirm.workflowRecovery` 表示桌面宿主能转发新动作；`workflowOverview.capabilities` 中的 `workflowReassign`、`workflowWithdraw` 表示云端支持相应动作。插件必须同时检查两层能力，旧宿主或旧云端缺少任一声明时隐藏新动作，保留旧流程。

- 管理员：`workflowReassign {committeeId, records:[{recordId,expectedVersion}]}`，一件或批量改派本所待批审批，返回 `{reassigned}`；列表取管理员专用 `reassignmentQueue`，其中不包含案件正文、征询内容，也不包含申请人、主办和被征询人；每件的 `eligibleCommitteeIds` 是可接任的委员编号，插件按它给选项，提交时服务端会再核验。
- 提交人：`workflowWithdraw {recordId,expectedVersion}`，返回状态 `WITHDRAWN` 的原记录；再次提交使用新 `requestId`，不覆盖原申请。
- `workflowOverview.committee[].pendingCount` 是管理员读取时的待批数，撤销前展示提醒，不作为允许撤销的条件。旧字段和动作保持兼容；`workflowReview.expectedVersion` 为新增可选字段，新插件应传入，旧插件仍按当前权限校验。已有结论后，内容相同且版本号正好是上一版的请求按重发处理，其余带版本号的请求一律按已变更拒绝。

## 15. 能力槽与能力包（contributes.capabilities，v2.10）

一个**能力槽**（capability slot）= 宿主里一项可替换的能力。每个槽有若干候选实现，
用户或 AI 可切换，切换即生效、可回滚。首期只注册一个槽：

| 槽 id | 协议 | 含义 |
|---|---|---|
| `litigation.diagram` | `litviz-cli/1` | 诉讼可视化出图引擎（`litviz/cli.py` 的命令行协议） |

### 15.1 声明

```json
"contributes": {
  "capabilities": [{
    "capability": "litigation.diagram",
    "id": "engine",
    "kind": "process",
    "entry": "engine/",
    "protocol": "litviz-cli/1",
    "runtime": "python>=3.11"
  }]
}
```

- `capability` 是宿主注册的槽 id（点分小写）；宿主不认识的槽 = 拒装；
- `id` 过 kebab 正则，与插件 id 拼成候选引用 `plugin:<pluginId>:<id>`（同一插件可提供多个实现）；
- `entry` 是插件目录内的相对目录，`../` 逃逸沿用 `backendJars` 的同款拒绝
  （解析期一道 + 读取期 canonical path 一道）；
- `protocol` 必须与槽声明的协议**逐字一致**——这是能力包与槽之间唯一的契约点，
  不匹配的实现会照常列在候选里（否则用户看不见「装了没生效」）但不可选；
- `kind` ∈ `web | data | process`，决定谁能装（见 §15.3）；
- `runtime` 只是自述，宿主展示不强制。
- 非法条目解析期丢弃并 WARN，与其余 contributes 同口径。

### 15.2 候选与选择位

```
capability slot  litigation.diagram
  ├─ builtin                        随包内置那份（永远存在，兜底）
  ├─ pack:<packId>                  签名原生资源包解出的组件目录
  └─ plugin:<pluginId>:<capId>      能力包声明的实现目录
selected = "plugin:acme-litviz:engine"
```

选择位存 `system_setting` 的 `capability.<slot>.selected`，上一次的值存 `.previous`（回滚用）。
形状与降级链**照抄** `ai.styleProfile.selected`：插件被禁用、目录被删、entry 下没有协议要求的
入口文件，一律静默降级到内置并记 WARN，`GET /api/capabilities` 里标 `degraded`。

宿主落点：`CapabilitySlotRegistry`（`com.checkba.service.capability`）。消费方在
`@PostConstruct` 里用 `registerBuiltin(slotId, supplier)` 登记「内置实现在哪」的探针，
并在自己的资源解析链最前面插一档 `slotRegistry.resolve(slotId)`——`resolve` 只回答
「有没有选中一个非内置实现」，选了内置/没选/选中的实现坏了都返回 empty，
消费方接着走原有链。**内置定位逻辑因此只有一份**。

### 15.3 三档形态与受理

| kind | 内容 | 谁能装 | 安装路径 |
|---|---|---|---|
| `web` | 沙箱 iframe 前端 | AI / 设置页可自动装 | 免签直装（`.awd-dev` 标记） |
| `data` | 模板 / 样式画像 / l10n / 声明式数据 | AI / 设置页可自动装 | 同上 |
| `process` | 宿主机上起进程执行的引擎目录（python 等） | 签名 pack / 市场签名插件；开发者模式（默认开）下也放行免签 | pack / 市场；开发者模式下免签直装 |

- **纯声明包免除 `frontendEntry`**（v2.10 起）：manifest 无 `frontendEntry` 但声明了
  至少一项声明式贡献（`contributes.templates` / `styleProfiles` / `capabilities` 或顶层
  `settings`）时，免签安装放行。此前强制 `frontendEntry` 把这一档最低风险的包整个挡在门外。
- **`backendJars` / `tools` / `skills` / `packs` 任一非空仍一律拒装**：免签路径不许绕过签名闸。
- **开发者模式**（`system_setting` 的 `capability.dev-mode`，未设置时视为 `true`——
  维护者裁决 dev-board#497 保留且默认开，设置页显式开关 + 打开前二次确认文案）：
  开着时 process 型实现可以以 `.awd-dev` 标记安装，候选项在 UI 上**永远带「未签名」标签**。
  关掉它不会卸载已装的包，只影响后续安装。

### 15.4 从 GitHub 安装

`POST /api/capabilities/plan {url}` → 只拉取与校验，返回安装计划（仓库、ref、commit、
manifest 摘要、档位、权限、文件数、目标槽、`canAutoInstall`、逐条 `reasons`）；
`POST /api/capabilities/apply {planId}` → 落盘并安装。

- 只收 `https://github.com/<owner>/<repo>[/tree/<ref>]`，实际出站地址过 `SsrfGuard`，
  重定向逐跳复检；
- 限额与免签直装同口径：200 文件 / 单文件 5MB / 总量 20MB；
- 解包逐条目拒 symlink / hardlink / 绝对路径 / `..`；
- 撞广场已装的 id 在 `plan` 阶段就报，不进入 `apply`。

AI 工具 `capability_install(url)` 内部只做 `plan`；模型必须用 `<question>` 停机把计划
念给用户听，确认后才调 `capability_install(planId)`。**工具的登录 + admin 闸写在代码里**，
不靠 skill 的 `allowed_tools`（那份白名单只裁可见性、不拦分发）。

## 16. 项目沟通与项目文件材料（v2.11，宿主 0.61.0+）

SDK 1.5.0 新增可选权限 `im`。`im.request {action,params}` 经 `/api/plugins/{id}/im` 的启用、封禁、权限及身份校验，转到固定协作服务 `/api/im/action`。支持 `self/list/create/invite/join/members/removeMember/leave/messages/send/read/upload/download/fileAccess`；`import/binding/export/sendFile` 在本机执行项目权限校验与文件操作。任意 URL、数据库路径、账户密钥都不进入插件界面。

聊天 ACL 独立于团队/律所和项目 ACL。加入会话不授予项目库权限。邀请为24小时有效的一次性码，私聊最多2人、群聊最多100人，发送使用 clientMessageId 幂等；单附件8 MiB、每会话100 MiB，JSON请求12 MiB。主动存入项目的文件和归档通过普通项目文件链路参与Git；会话关联保存原项目UUID、会话UUID，附件来源保存附件UUID/文件UUID/SHA-256。数据库数字ID不充当跨设备身份，默认不自动归档聊天。项目操作需相应 file_read/file_write 和当前项目权限；sendFile声明两种文件权限，以便首次引用时保存跨Git项目标识。首次引用自动关联须内部写成员，其余成员待关联后才可引用。

`chat.addFile {path}`（file_read）把当前项目真实文件加入AI材料，不自动发送；`files.prepareDrag {path}`（file_read）返回真实文件描述和短时单次 `dragToken/dragType/expiresAt`。插件传入按钮局部 `rect`（left/top/width/height），宿主在该iframe边界内提供原生拖柄，避免opaque iframe无法跨源拖出的浏览器限制；返回 `hostHandle:true`。宿主 dragstart 同步写随机MIME，drop消费票据并再次校验项目；dragend清理。无rect时只能准备票据，不能承诺跨iframe原生拖拽。禁用、卸载、项目/账户变化、失焦与过期清理票据。不得放松sandbox，不信iframe自报的文件ID。

`account.changed` 事件只通知身份改变，不带个人数据；插件必须丢弃缓存及在途结果。SDK源、两份仓内副本及官网模板保持一致。旧宿主返回unknown_method，插件应说明最低版本，不能用localStorage模拟多人通信。

单文件客户权限是服务端统一规则（`ProjectFileAccessService`）：当前项目成员中的内部角色默认可读；项目 CLIENT 或全局 CLIENT 只读自己上传的文件及明确 `clientVisible=true` 的文件。旧 NULL 视为 false。非成员仍不能访问；文件权限不因加入聊天或 Git 克隆扩大。`GET/PUT /api/projects/{projectId}/files/{fileId}/access` 读取或设置客户可见性，写入需非客户项目写权限。拒绝正文固定为“抱歉文件还在准备中，请联系您的律师。”。下载、文本、搜索、移动端文件源共用此规则；拥有整个项目工具能力的律师 AI 工作台及跨文件派生分析暂不向客户开放。

项目文件引用是发送时快照，携带 `source.projectUid/fileUid`，不含本机路径；引用前检查原文件可读。快照权限独立：默认内部可见，上传者本人仍可读，只有会话的非客户 OWNER 或上传者可通过 `fileAccess` 为会话内客户开放/收回。不可读附件消息仅返回 `{id,available:false,message}`，不泄露名称、摘要或来源；下载同样鉴权。权限收回禁止后续读取，但不能撤回对方已保存的副本。每次可见态轮询刷新最近页的附件权限，显式刷新覆盖全部已加载历史。

客户历史可见范围：`invite` 接受可选布尔 `shareHistory`（默认 false），回包回显同名字段；未回显说明协作服务尚未执行该选择。客户身份的新成员（CLIENT 邀请码、持 MEMBER 码的全局 CLIENT 账号、进入项目群的项目客户）默认只能读取入群之后的消息，`messages` 的各种分页、未读数、归档、Agent 只读工具与消息中心同口径；只在入群前发出过的附件 `download` 返回固定待准备提示，逐文件 `clientVisible` 继续叠加。共享助手只依据全体成员都能读到的消息作答。规则上线前已存在的成员不受影响。

上传 `clientMessageId` 与发送相同，仅同一发送重试复用附件；同键异内容/来源拒绝，缺键每次新建，新发送不会继承旧附件公开权限。归档同时受10000条和16 MiB限制，超限回滚，不生成部分成品。项目写入用项目行锁串行化，回滚清理本次新增物理文件。

`im.downloadAttachment {conversationId,attachmentId}`（im）在服务端再次校验附件可读后，由宿主 Blob 下载链路触发另存为，不要求项目写权限、不创建项目文件。返回 `{started:true,name}` 只表示发起下载，不表示用户已保存；文件名清洗、8 MiB边界及账户/项目迟到校验均在宿主完成。客户可直接下载自己的或已开放附件，不必先存入项目。

文件变量、音频转写/纪要读取沿用来源文件ACL；股东核查、诉讼图表、内部插件任务结果等可混合私有材料的模块禁止客户读取。`ProjectMemberService.isClient` 与写权限同时检查全局客户身份，防默认成员/owner角色绕过Git与云端内部成员限制。

## 17. SDK 1.6：可安装视图、共享能力与开发者服务（待随宿主发版）

本节描述已实现的新宿主契约。代码合并不代表已升级用户客户端；新方法在旧宿主上返回 `unknown_method`。开发者应检测错误并提示兼容版本，不能用模拟成功替代真实结果。Web SDK 的类型与 JSON Schema 位于 `sdk/plugin-sdk/`，可运行示例为 `examples/plugin-service-demo/`。

### 17.1 开发、验证和提交

对 Agent 可以直接描述：“基于官方插件模板开发一个……插件，使用宿主文件/文档能力，添加用户设置，在本机开发安装，验证主要操作后打包提交审核。” Agent 应先读取 `backend/skills/plugin-dev/prompt.md` 与 SDK 文档，使用 `plugin_dev_scaffold`、`plugin_dev_install` 形成产品内迭代；有本地开发环境时使用 `node scripts/plugin-dev.mjs` 的 `init / validate / package / dev / status / submit`。命令参数、会话获取边界和包大小限制见 SDK README。`submit` 需要开发者本人已有官网会话和显式 HTTPS 地址；投稿进入人工审核，未经审核签名不成为广场可安装版本。

开发免签只限纯 Web 包，不开放本机进程、任意 JAR 或 stdio MCP。开发包声明远程连接或 MCP 后，还需在宿主插件设置中由管理员明确允许服务调用。授权绑定当前 manifest 内容；重新安装或修改清单后重新审核，撤销后停止后续调用。导入、打包均排除宿主授权标记，插件不能通过携带 `.awd-service-trust` 自行取得授权。

### 17.2 视图与侧边栏

`contributes.views` 的每个视图声明 `id / name / entry / placement / scope`；`entry` 必须是插件 `web/` 中真实文件，`placement` 为 `sidebar` 或 `workspace`，`scope` 为 `project` 或 `global`。可声明 `allowedDocks`（left/right/bottom）与其中一个 `defaultDock`。当前每种 placement 最多一个视图。`views` 缺省或 `null` 保持旧插件的 `frontendEntry` / 使用引导兼容入口；显式 `[]` 表示不提供任何独立界面。显式数组只启用列出的 placement：sidebar-only 不自动补工作区；workspace-only 的 rail 按钮直接打开标签，不强制展开左侧 panel；同时声明二者时先开 panel，可按操作需要进入工作区。`frontendEntry` 在显式空视图下可仅作为插件中心的预览入口，不授予工作区。

同时声明两种视图时，rail 的默认入口为 sidebar，并按 sidebar 的作用域显示；workspace 自身的打开/恢复仍按其作用域核验。需要无项目态从 rail 进入的双视图插件，应将 sidebar 声明为 global。

新 manifest 的 `views` 应省略或写数组；`null` 只作为旧元数据兼容，不是 SDK Schema 允许的新声明。

兼容已安装的旧纯皮肤包：仅含全局 `gallery` 预览、无业务权限/工具/其他贡献的旧声明不生成独立入口，原 gallery 继续供插件中心预览；有独立业务视图的插件仍按声明显示。

**SDK 1.8（待随宿主发版）**：`awd.ui.openWorkspace()` → 桥 `ui.openWorkspace {}` → `{}`。无参数，只打开当前 iframe 所属插件已声明的 workspace；宿主根据当前清单核验可用状态和视图作用域，无可用工作区返回 `unavailable`。不允许指定其他插件、URL 或绕过视图声明，不新增权限名。旧宿主返回 `unknown_method`，开发者应明确提示兼容要求。

**全局视图的项目上下文（宿主 0.88.1 之后，待发版）**：握手 `context` 新增 `openProjectId`（工作台当前打开的命名项目，无项目或随手对话暂存区时为空）。`scope: "global"` 的视图 `projectId` 仍为空，`lawfirm.request`、`im.request`、`services.*`、`ai.request` 行为不变；但 `files.*`、`ui.openFile`、`chat.addFile`、`files.prepareDrag`、`tools.invoke` 按 `openProjectId` 工作，每次调用照旧校验项目成员权限。`awd.ui.openWorkspace({ projectId })` → 桥 `ui.openWorkspace { projectId }`：宿主先核对该项目在用户自己的项目清单（`/api/projects/my`）里，不在则 `permission_denied`；是当前项目则直接打开本插件工作区，否则经工作台离开流程（先落盘）`reLaunch` 进该项目并打开本插件工作区。`projectId` 只接受数字。插件用 `context.capabilities`（含 `view.openProjectId`、`ui.openWorkspace.projectId`）判断；旧宿主没有该字段，且会忽略参数、在原地打开工作区。

搜索、语音、脱敏、诉讼可视化、日历、收藏、剪贴板和洞察使用同一安装、启停、视图与权限通道；源码在 `frontend/plugin-app/`，发行内容在 `official-plugins/<id>/`。宿主保留文件树、工作区编辑器、Agent 对话、账户、插件管理与系统设置等运行基础，以及受权限检查的文件、编辑器和本机设备操作。无需把插件加载器本身再做成插件。

桌面资源通过 `AI_PLUGINS_BUNDLED_DIR` 指向只读随包目录，首次启动复制到可写插件目录；禁用状态迁移，用户卸载后不会每次启动强行恢复。随包升级只更新带宿主管理标记且版本更高的副本，不覆盖独立安装的同名插件；可从广场的“随应用提供”项目重新安装。纯服务端开发需显式配置 `ai.plugins.bundled-dir` 并先构建 Web 包。

### 17.3 设置与共享能力

顶层 `settings` 新增 `scope`：缺省 `installation`，仅管理员在可信宿主表单修改；`user` 按本机用户隔离；`project` 按项目隔离并检查项目写权限。SDK `settings.get/open/update` 可读非密设置、打开宿主表单、写已声明的 user/project 非密设置。凭据放进 connections，不能用项目设置或页面存储承载；旧 installation secret 仅保留兼容接口。

`services.request(service, operation, params, options)` 调用固定服务与动作，不接受任意后端 URL。宿主继续验证当前用户、项目和权限；`services.cancel` 支持中止可取消的在途工作，已经完成的写入不能靠取消回滚。共享模型走 `ai.request`，使用用户平台配置及额度；文档操作走 `doc.*`，IM 走 `im.request`。插件无需取得平台密钥。新增 `speech / tasks / clipboard` 权限分别约束语音设备与合成、任务日历、剪贴板能力，导入导出和文档修改仍需相应文件/编辑器权限。录音和付费云端动作使用可信宿主确认界面。

### 17.4 自有登录、服务和付费

`contributes.connections` 声明最多 10 个连接，每项包含 `id / label / baseUrl / auth / operations`。baseUrl 必须是公共 HTTPS origin；操作定义固定路径与 GET/POST 方法，不能由插件传入新目标。`auth.type` 支持 none、bearer、oauth2。bearer 在宿主可信设置表单输入；oauth2 使用公开客户端 Authorization Code + PKCE（S256），需要 authorizationUrl/tokenUrl/clientId/scopes。桌面把当前后端端口组成 `http://localhost:<port>/api/plugins/oauth/callback`，供应商须允许对应回调；无嵌入客户端密钥。暂不提供设备码、动态注册或 stdio 认证。

凭据按用户、宿主账户、插件、连接隔离，在本机使用 AES-GCM 加密保存，密钥位于用户私有文件；连接目标或认证声明变更要求重新连接。SDK 只取得连接状态及业务结果。退出、切换账户、禁用插件或断开连接会使旧上下文结果失效。网络传输限制公共地址、拒绝重定向，并在实际解析连接时检查地址，防止访问本机和内网服务。

可选 `billing: {statusOperation, checkoutUrl}` 把开发者自己的订阅状态与收银页面接入宿主；statusOperation 对应已声明操作，服务必须返回 `{active:boolean, plan?:string}`。`billing.status(connectionId)` 读取服务端真实权益，`billing.checkout(connectionId)` 经宿主确认打开供应商页面。不传 connectionId 时使用现有主产品插件权益与广场购买入口。主产品提供的插件购买渠道与开发者 SaaS 订阅分别核验；本接口不提供自动代收分账或托管第三方收款密钥。

### 17.5 插件 MCP 与 Agent

`contributes.mcpServers` 每插件最多 8 个服务器，transport 当前为 `streamable-http`，声明公共 HTTPS url、可选 connectionId（同一服务 origin）或兼容 credentialKey，以及 1–64 个 tools。工具声明包含 name、description、inputSchema；宿主将其注册为有命名空间的 Agent 工具，也可用 `awd.mcp.servers/call` 调用。身份和项目权限由宿主绑定，不能从插件参数冒充；每次调用重新检查启停、撤销、开发授权和账户状态。

调用执行 MCP initialize、initialized、tools/list 与 tools/call，支持 JSON/SSE 响应及会话清理。实际服务器工具必须与已审核声明匹配。inputSchema 只支持实现明确验证的对象、数组、标量及约束子集，未知关键字拒绝；不要把此实现称为完整 JSON Schema 引擎。副作用调用失败不会自动重放。暂不支持 stdio、本地可执行扩展宿主、MCP resources/prompts/subscriptions 或 VS Code 扩展包兼容。

### 17.6 验收底线

插件需完成安装、启用、即时出现入口、打开视图、至少一次主要操作、禁用/卸载后入口和在途结果清理。另验证无项目场景、身份切换、权限不足、取消/迟到响应、窄面板和主题。服务接入测试应说明是真实供应商联调还是本地协议替身；单元测试不能代替实际 OAuth、支付或跨平台设备验证。

侧栏保留项逐项理由：home 提供当前项目概况；projects 管理切换项目及离开前保存；files 提供文件树、编辑器与拖放根入口；dev/market 是可信安装和授权管理；version/staging 参与文档合并、落盘和发布事务；members 管理成员及访问控制。CLIENT 的 dd-files 是客户访问码下的受限资料门户，继续按角色隔离，云端律师的尽调资料入口维持云端轨道条件。腾讯会议使用已有 tencent-meeting 插件，不保留重复静态面板。


## 18. 插件原生 Agent 会话（plugin-api 1.3.0，宿主 0.65.0 起）

`PluginHost.sessions()` 为需要多步工具执行、持久任务和可见过程的 JAR 插件提供原生 Agent 会话。`authorize()` 检查当前插件启用/未撤销、`file_read`/`file_write` 权限以及当前用户对项目的内部成员写权限；CLIENT 不可调用。`ensure(key,title)` 创建或复用持久绑定，`status(key)` 返回 `PluginSession(key, conversationId, running)`。key 为 `session-<UUID>`，标题 1–120 字；用户、项目和插件身份均取可信 `ToolCall`，不接受参数自报。绑定在数据库持久化，空会话不保证立即出现在历史列表。

`submit(key,requestId,prompt,skillIds)` 通过现有持久 inbox 排队，沿用 Agent 的模型配置、付费检查、用量记录和工具调用链；必须有 `ai` 权限，且指定该插件拥有并可用的 skill。prompt 不超过 200,000 字符，requestId 不超过 128 字符；重试复用同一 requestId 和冻结输入，不生成第二份任务。返回 true 表示接受，不表示评估成功。`cancel(key)` 删除待执行输入并向在途任务请求取消；回执不代表已经执行的工具已停止或写入已撤回。停用后旧 JAR 实例也不能继续使用这些接口。

Web 侧通过现有 `awd.call` 使用两个新增方法，无需升级 SDK 副本：

- `chat.open {conversationId}`：需 `ai` 权限；只打开当前项目、当前用户历史列表中的原生会话。查询途中切换项目或账户会丢弃结果。
- `ui.openUrl {url}`：需 `network` 权限；只接受不含用户名/密码的 HTTPS 地址，交由宿主浏览器入口打开。

### 18.1 DPIA 工作台参考实现

`official-plugins/dpia-workbench/` 包含独立 manifest、JAR、React 面板、受限 Node 适配器与上游 Python 工具。上游固定为 DSH DPIA Workbench `66c5e11c022277625072a50765793b257a6626a7`（0.3.11-beta.6，AGPL-3.0-only）；作者、模板属性和改动清单见该目录 `UPSTREAM.md`。保留上游事实溯源、冻结任务、补答/复评、追加版本及报告检查门槛。

UI 的 `dpia_workbench_action` 和 Agent 的 `dpia_workbench_task` 按可信调用上下文分离：AI 不能经工具替用户确认事实或审批，任务必须绑定本案件原生会话、冻结 requestId 和当前执行阶段；读写限于本案件及只读 skill，不能执行任意脚本。取消可越过长渲染的项目锁。导出先写入当前项目再用 `ui.openFile` 打开，不依赖 sandbox 下载权限。

运行依赖 Node.js、Python 文档库，PDF/页面渲染另需 LibreOffice；路径来自插件设置或系统安装。案件数据在后端用户目录按用户/项目隔离，禁用/卸载保留。模板核验只访问 EDPB 公开来源，业务材料经用户选择的宿主模型处理。GDPR/EU 方法不自动等同中国个人信息保护影响评估。

本次源码和独立包交付未发布宿主 0.65.0，当前 0.64.1 必须拒载；市场签名发布与客户端升级需单独执行。安装装载、模型替身及报告测试的实际范围见插件 README，不将合成测试等同正式业务结论验收。

## 19. AWD Plugin UI v3.0 视觉与交互规范（宋韵精工 · Neo-Oriental Editorial）

为消除第三方与官方 Web 插件在字栈、间距、卡片质感、深浅色适配上的割裂感，`sdk/plugin-sdk/awd-plugin-sdk.js` 内置了 **AWD Plugin UI v3.0（宋韵精工）** 标准样式层（独立参考样式表位于 `sdk/plugin-sdk/awd-plugin-ui.css`）。插件引入同步 `<script src="awd-plugin-sdk.js"></script>` 后，SDK 会自动在 `<head>` 首部注入 `<style id="awd-plugin-ui-v3">`，并与宿主 `PluginPane.vue` 推送的 `--awd-*` 令牌实时联动。

### 19.1 六项核心设计准则

1. **零独立硬编码颜色（Zero-Hardcode Token Contract）**
   - 插件所有表面、正文、边框、状态色与阴影必须引用宿主注入的 `--awd-*` 令牌（带宣纸浅色 fallback），严禁在业务 CSS 中写死 `#fff`、`#333` 或高饱和 Tailwind 色值，保证浅色「宣纸墨竹」与深色「徽墨夜览」一键无感切换。
   - 新增宋韵精工建筑层次令牌：`--awd-surface-elevated`、`--awd-specular`、`--awd-shadow-island`、`--awd-shadow-card`、`--awd-shadow-btn`、`--awd-control-xs` (`24px`)、`--awd-control-sm` (`28px`)、`--awd-control-md` (`32px`)、`--awd-radius-lg` (`10px`)、`--awd-island-radius` (`10px`)、`--awd-island-gap` (`6px`)。
2. **容器查询双态自适应（Container-Query Adaptive Layout）**
   - 根节点使用 `.awd-plugin-stage`（内置 `container-type: inline-size; max-width: 1120px;`），主布局使用 `.awd-plugin-grid`。
   - 当插件置于侧边栏或窄分屏（容器宽 `< 640px`）时自动单列流式排布；当插件在主工作区展开（容器宽 `>= 640px`）时自动切换为 `minmax(260px, 320px) minmax(0, 1fr)` 主从双栏布局。
3. **宋韵刊头与二级分段导航（Editorial Header & Segmented Subnav）**
   - 页面级标题统一使用 `.awd-plugin-header`（含 `.awd-eyebrow` 大写微章、`.awd-title` 思源宋体/宋体 `20px` 标题、`.awd-subtitle` 副标题及 `.awd-header-actions` 动作区）。
   - 插件内部多视图切换统一使用 `.awd-subnav` + `.awd-subnav-item.is-active` 分段胶囊导航，禁止自绘与宿主工作区 `.tabs-bar` 视觉冲突的顶部页签栏。
4. **统一控件高度契约（3-Tier Control Sizing）**
   - 插件内所有交互控件严格对齐三档高度：紧凑芯片/小按钮 `.awd-btn-xs` (`24px`)、次要按钮 `.awd-btn-sm` (`28px`)、标准按钮/输入框 `.awd-btn` / `.awd-input` / `.awd-select` (`32px`)。
5. **等宽数字与典籍级排版（Tabular Numerals & Editorial Hierarchy）**
   - 凡涉及金额、股权比例、条款编号、耗时统计、文件大小（如 `.awd-kpi-value`、`.awd-badge`、表格数字列），一律开启 `font-variant-numeric: tabular-nums`。
6. **长耗时任务安全进度反馈（Safe Progress Bar）**
   - 超过 2 秒的文档抽取、批量核查或 AI 推理，必须通过 `awd.ui.progress(target, { title, detail, percent, safetyNote, cancelText, onCancel })` 或 `.awd-safe-progress` 展示当前阶段、进度百分比、可取消按钮及「本地底稿与已保存进度不受影响」的安全感知提示，严禁使用无反馈的全屏死锁遮罩。

## 20. 声明式 Agent 工具（tools[]，v2.13）

> 本节是 `docs/plans/agent-app-control.md` C2/C3/C9 的 SDK 侧落地。P1-1 只交付 schema、`sdk/plugin-sdk/services.json`、`plugin-dev validate` 离线校验与文档；宿主运行时注册（`ToolRegistry` 接入、`HostServiceRegistry`、安装期共用校验）由后续 PR 落地，在此之前宿主仍按老形态处理 `tools`。只加不改（§12.1）：只有 `name`/`description`/`permissions` 的老 manifest 继续按 JAR 工具解释。

`tools[]` 每项二选一：

- **老形态（JAR）**：`name` = `@Tool` 方法名，可带 `description`、`permissions`；不得含下列任何声明式字段。
- **声明式**：

| 字段 | 必填 | 说明 |
|---|---|---|
| `name` | 是 | 非 JAR 工具必须以 `<pluginId 连字符转下划线>_` 开头 |
| `description` | 是 | 非空；支持 l10n `%key%`（§14.4）；第一行进模型目录，须满足下方「描述门禁」 |
| `access` | 是 | `read` \| `write` \| `destructive`；读写分级是策略唯一轴 |
| `inputSchema` | 否 | `mcpObjectSchema` 子集（§17.5） |
| `handler` | 否 | 缺省 `{type:"jar"}`；`{type:"service",service,operation}`、`{type:"connection",connectionId,operation}`、`{type:"view",viewId}`（第四期） |
| `permissions` | 否 | 运行所需，⊆ `manifest.permissions` |
| `mcp` | 否 | 是否投影到对外 MCP；缺省 read→true，write/destructive→false。destructive、`confirm:always`、`agent:false` 的工具无论如何不投影（外部 Agent 答不了确认卡），`validate` 对这三类写 `mcp:true` 直接报错 |
| `confirm` | 否 | `auto`（缺省，按 access；destructive 必确认）\| `always` \| `never` |
| `keywords` | 否 | 命中即在起跑时放回本插件工具 |
| `agent` | 否 | `false` = 登记但不下发给模型、不投影 MCP，仅供插件界面直调（对应内置 `offerToModel=false`）；缺省 `true`。**老形态（JAR）条目也可带 `agent:false`**，它不算声明式字段 |

**描述门禁**（`docs/plans/tool-system-v2.md` A5，与内置工具同一把尺子）：`validate` 对声明式工具的 `description`（`%key%` 取 `l10n/zh-CN.json` 的译文；取不到则跳过）检查第一行——到第一个换行或「。」为止——① 不超过 80 字符；② 单一语言（中文；标识符、引号内容、括号里的纯 ASCII 同义词如 `（compare, redline）` 不算）；③ 动词开头，不以「用户」「当」「仅」「先」等名词/条件/禁令起手。「何时用 / 何时不用」写在第二行之后。其他语言的 l10n 译文保持同样的句序即可，不受此门禁检查。老形态条目不检查。

内置 MCP 投影（`McpToolProjection`）另有一张会话内生排除表（`ask_user`、`list_tools`、`todo_write`、`use_skill`、`dispatch_subtask`、`list_attached_files`、`create_skill`）：这些工具只对一次对话有意义，不对外暴露。

`validate` 规则：非 JAR 名字前缀；`access` 必填；`description` 非空；`inputSchema` 过 §17.5 子集；`service/operation` 必须在 `sdk/plugin-sdk/services.json`（宿主服务表发布副本，首批 `calendar`、`search`、`sensitive`，P2-3 增只读 `lawfirm`、`im`）；`connection` 必须是已声明的 `contributes.connections` 且操作存在；`view` 必须是已声明视图；`permissions` ⊆ `manifest.permissions`。SDK：`awd.tools.handle` 仅类型占位（第四期），`awd.tools.list()` 待宿主桥方法。
