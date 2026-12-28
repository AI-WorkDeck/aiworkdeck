# CLAUDE.md

AI WorkDeck（checkba_cloud）：面向法律行业的 AI 工作台。Java Spring 后端（backend/）+ uni-app/Vue3 前端（frontend/）+ Electron 桌面壳（desktop/），文档编辑器为 LibreOffice WASM（代号 LOWA/zetaoffice），另有 pptx/mineru/kokoro 附属服务。

## 领域文档路由表（先读文档，再动代码）

接到任务后，**不要全量扫描代码库**。先按下表判断任务落在哪个领域，读对应的 `.claude/agents/<领域>.md`——里面有该领域的关键文件地图、核心契约、已知地雷和验证命令。跨领域任务读多份。主文件里有参考文件索引的（`.claude/agents/ref/<领域>/`），再按索引打开与任务对应的那几份。

| 任务涉及 | 领域文档 |
|---|---|
| AI 对话、编排器、工具注册、记忆、SSE 流、评测 | `.claude/agents/ai-chat.md` |
| doc_* 编辑原语、AI 改文档、修订（redline）、检查点、EDITOR_ACTIONS | `.claude/agents/ai-doc-bridge.md` |
| 文档「解析」、依据窗格、实体抽取与外部库检索（企查查/法宝）、文档内部一致性校验 | `.claude/agents/doc-insight.md` |
| LOWA/zetaoffice 编辑器、字体、IME、保活、自动保存、.uno: 命令 | `.claude/agents/doc-editor.md` |
| 浏览器面板、截图、剪贴板、收藏夹、搜索、下载、语音、文件预览/插入、OCR | `.claude/agents/utility-tools.md` |
| 左侧栏、工作台布局、页面路由、面板切换、设置入口、project-overview.vue 结构 | `.claude/agents/sidebar-shell.md` |
| 具体插件（尽调/股东大会、脱敏等）、skill 定义与注入 | `.claude/agents/plugin-system.md` |
| 诉讼可视化（时间轴/流程图/关系图）、litviz 引擎、semantic-map、graphviz 打包 | `.claude/agents/litigation-visual.md` |
| 插件市场页、registry 同步、skill 安装与启停 | `.claude/agents/plugin-marketplace.md` |
| 授权、计费、账户连接、entitlement、广场付费 | `.claude/agents/licensing-billing.md` |
| Office 插件（Word/Excel/PPT 任务窗格）、manifest、Office.js、sideload | `.claude/agents/office-addin.md` |
| 构建、发版、CI、测试体系、本地开发启动 | `.claude/agents/eng-infra.md` |
| 版本记录、工作段、时间线、退回、Git 仓库 | `.claude/agents/version-control.md` |
| 反馈浮窗、反馈落库、优化者（分诊/开 PR/发邮件）、后台反馈看板 | `.claude/agents/feedback-optimizer.md` |
| 手机端同步：项目目录镜像、现场影像云中转（/api/mobile/*）、桥接认领手机号、iOS/小程序客户端 | `.claude/agents/mobile-sync.md` |
| 团队知识库（vault）：本机 Markdown 文件夹（兼容 Obsidian）、/api/vault/*、wiki 链接与反向链接、存入知识库 | `.claude/agents/team-vault.md` |
| 客户问答助手：律师用知识库为受邀客户搭建 AI 问答助手、案件库运行与计费、门户「AI 助手」、转律师待办 | `.claude/agents/client-agent.md` |

这些文件同时是可派遣的 sub-agent 定义：需要并行探查或委托领域内工作时，可直接用对应 agent 类型派子任务。

## 换品牌、自己部署

要把产品换成自己的名称和公司，或在自己的服务器上安装：**不要改仓库里的文件**，一切放进仓库外的品牌文件夹，构建时用 `AWD_BRAND_DIR`（绝对路径）指出来。
建文件夹 `node brand/tools/new-brand.mjs`，检查 `node brand/tools/validate.mjs --draft|--release <文件夹>`，桌面端构建 `desktop/scripts/build-app.sh <版本>`，
服务器 `deploy/self-host/awd-host.sh`，查残留 `node brand/tools/check-output.mjs --brand <文件夹> <产物>`。键的含义在 `brand/schema/brand-schema.json` 和 `brand/README.md`。
动手前先读 `docs/rebranding.zh-CN.md`、`docs/self-hosting.zh-CN.md`、`docs/own-skills.zh-CN.md`：只写看代码猜不到的事（要申请的账号、密钥、先后顺序、哪些值发布后不能再改）。

## 维护规则

- 合并的 PR 如果改变了某领域的文件布局、契约或新增了地雷，**同一个 PR 里顺手更新对应领域文档**，防止文档腐烂。
- 有 `.claude/agents/ref/<领域>/` 目录的领域，主文件每次启动都会整份载入，只放每个任务都要知道的规则、契约与索引；**新功能的说明、文件地图与清单写进 `ref/<领域>/` 里对应的参考文件**，新增红线在主文件索引的那一条里点名一句。新建参考文件要在主文件索引里加一条，且不带 frontmatter。主文件大小与索引由 `node scripts/check-readme-links.mjs` 守。
- 新增领域时在本表加一行。

## 编辑器跨格式联查（用户明确，2026-10-26）

对任意编辑器的性能、功能或交互作改动时，必须同时检查 **Word、PPT、Excel、PDF** 的对应路径，不能只验证本次直接修改的格式。先核对各格式实际使用的引擎、共享宿主与专属实现；在一类编辑器发现的重复读取、阻塞、渲染或保存问题，要检查其余三类是否存在同类问题，适用的优化在同一轮落实。

验收记录逐类说明打开、切换/滚动、输入或批注、保存重开等相关体验，以及共享改动的回归结果。机制不同或确实不适用的项目写明实查依据；尚未验证的项目明确保留，不以 Word 的通过结果代替 PPT、Excel 或 PDF 的结论。不能为了统一实现删除某类编辑器的能力或绕过内容、格式、权限与保存保护。

性能优化必须保留同一文件、相同环境和负载下的多轮前后基线，冷开与预热分开记录。Word、PPT、Excel 使用同一验收链路：打开 → 实际正文画面（用真实空白/正文样本校准）→ 首次成功编辑 → 产品正常自动保存落盘 → 关闭重开核对内容与格式。不能用 ready 回包替代正文、用接口提速替代整体收益，或用手动/强制保存替代自动保存；额外核验不得重置产品的保存等待计时。PDF 按其实际预览、编辑/批注和保存能力映射验证，明确不适用项与未验证项。

来源：本会话用户指示；dev-board#1502。具体文件与验证命令继续维护在原领域文档中。

## 全局约定

- `docs/` 目录在 .gitignore 里，向其中添加需入库的文件要 `git add -f`。
- worktree 有独立的 src/，编辑与构建必须在同一棵树内，不要误用主仓库路径。
- 本机跑 `mvn` 必须 JDK 21（系统默认 25 会 SIGBUS）。
- 前端包管理用 npm（不是 pnpm）。
- 版本号单一来源是 `desktop/package.json`。
- **能切分的活派出去并行做，按档位选模型**：探查、审计、批量改造、跨文件盘点这类
  能拆成独立单点的工作，默认派 subagent / Workflow 并行，别一条线从头读到尾。
  派的时候**逐个 agent 评档**：
  - 机械且可被机器校验兜底的（读文件、grep、按模板改、清单盘点、翻译搬运）→
    显式传 `model: 'sonnet'` + 低 effort，不要默认继承主会话模型；
  - **本身是校验层或裁决层的**（对抗式复核、质量裁决、改模型行为的 prompt 工作、
    带契约地雷的高风险文件）→ 才用主模型。
  省钱不许省到质量上——**复现问题、「还原病灶即转红」的空断言校验、最终定稿**
  这三步永远自己做，不外包给弱模型：误报改坏正常代码比漏修更贵。
  并发也要压着点：2026-08-20 那轮五个 workflow 同时跑撞了服务端限流，
  约 120 个子 agent 白跑。
- **三个 project-\* 路由同名不同物**：`pages/project-overview/project-overview` 在代码里指**工作台**（四列干活界面，刻意不改名）；产品语言里的「项目概览」是工作台里的两块（左栏 `components/project-home/ProjectHomePane.vue`，以及没开任何标签时中栏的 `ProjectNextPane.vue`），`pages/project-home/project-home` 是挂同样两块、只服务直链的薄壳页；启动落点是工作台外壳（无项目态）+ 欢迎标签；`pages/project-list/project-list` 保留为直链薄壳，旧 `pane=projects` 打开欢迎页全部目录；目录入口集中在顶部切换器与欢迎页，`projects` rail 已移除（dev-board#1582）。日历是工作台标签（`tabType:'calendar'`），`pages/calendar/calendar` 是直链薄壳。写代码以路由为准，写文案以本条为准。导航总规则：凡是工作台参与的跳转一律 `reLaunch`，工作台之外的页面之间用 `navigateTo`（同级页面如设置⇄个人中心用 `redirectTo`，压栈会互相弹成死循环）。详见 `.claude/agents/sidebar-shell.md` 的术语表。
- **溯源与许可声明（dev-board#505，规范见 `docs/superpowers/specs/2026-09-09-provenance-license-compliance-design.md`）**：
  新建的一方源文件一律带 SPDX 双行头（`SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors` + `SPDX-License-Identifier: AGPL-3.0-or-later`），CI 的 `scripts/check-spdx.mjs` 只查新增文件。
  引入第三方代码同一个 PR 里补 `UPSTREAM.md`，上游许可头一字不改。
  当前项目管理方及国内、国际业务主体统一为北京公富信息技术有限公司（BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED，用户 2026-11-16 确认，dev-board#1748）。署名变更不代表平台迁移完成；签名证书/Team、短信签名、备案与支付配置继续以实际登记为准，不按公司名称批量替换。历史签署记录、第三方权利与 Git 历史保留。
  **不要提议「统一命名 / 清理历史前缀」**：`com.checkba.*` 包根、`--awd-` 令牌、`checkba://` scheme、`X-AWD-*` 提交尾注、插件握手 `awd: 1`、桌面端口链 `[5269, 5369, 5169]`、文档锚点 `__ai_anchor_` 都是写进用户产物或第三方插件的公开契约，有字面量断言测试守着，看不懂的常量先问再动。
  设置页 / Office 与 WPS 任务窗格 / 桌面 About 的许可告示与后端 `X-Source-Code` 响应头是 AGPL 要求的告示，不许删、不许做成强制 logo。
  硬红线：不新增任何未在 `legal/PRIVACY.md` 声明的出站请求，不做隐蔽回传、混淆、魔数水印、故意 bug 陷阱。
- **多语种令牌化硬规则与合并前必检（dev-board#1477，20 语种体系，术语表与风格指南见 `docs/i18n/`）**：
  1. **Day-One 全量令牌化，严禁写死文案**：任何新增或修改的用户可见文案（前端 `.vue`/`.js`、桌面端 Electron 主进程与菜单、Office/WPS 加载项、官方插件 `manifest.json` 与 Web 面板、后端 Controller/Service 报错提示、AI 工具 `displayName`、Skill 名称与描述），必须从写下第一行代码起走语言令牌：
     - 产品名、公司名、客服邮箱、数据目录一律写品牌令牌（`[[brand]]`、`[[company]]`、`[[support.main]]`、`[[data.dir]]`），不写死「AI WorkDeck」，规则见 `brand/README.md`；
     - 工作台前端：`frontend/src/locales/<locale>/<ns>.js`（通过 `$t('ns.key')` / `t('ns.key')` 调用，`.vue` `<template>` 严禁出现未走 i18n 的裸中文）；
     - 桌面主进程：`desktop/main/app-language.js` 的 `t(...)`；
     - Office/WPS 加载项：`office-addin/taskpane/lib/i18n.js`（`office-addin/taskpane/locales/<locale>.js`）；
     - 官方插件：`official-plugins/<id>/l10n/<locale>.json`；
     - 后端与 AI 工具：`LangText.of(zh, en)` / `LangText.key(...)`、`ToolRegistry` 名称表与 `skill.yml` 多语言字段。
  2. **RTL 排版与 Geo-IP 默认语言分流规范**：
     - `ar-SA`（阿拉伯语）为 RTL（从右往左）语言：新增或修改 UI 布局时，下拉浮层、搜索框图标、引用线、目录缩进等横向定位属性优先使用 CSS 逻辑属性（`inset-inline-start/end`、`padding-inline-start/end`、`border-inline-start`、`text-align: start`），代码块、URL、邮箱、文件路径、快捷键保持 `direction: ltr; unicode-bidi: isolate`。
     - 首访默认语言支持基于 CDN/反向代理 Geo-IP 国家头（`CF-IPCountry` / `X-Vercel-IP-Country` / `CloudFront-Viewer-Country` / `Ali-Cdn-Real-Country` / `X-Geo-Country`）由 `GeoIpLocaleResolver` 与 `matchCountryToLocale` 自动映射。
  3. **合并 PR 前必检与自动补齐**：每次提 PR 或合并 PR 前，必须运行 `cd frontend && npm run check:locales` 并核对 `git diff`；若发现任何未令牌化的硬编码文案、占位符 `{var}` 不一致或词条缺失，**必须先补齐令牌与多语种词条、确保门禁全绿后再提交/合并**。
- **漏洞与安全扫描合并前必检（用户明确，2026-11-04，dev-board#1661）**：
  1. **本地依赖与代码自检**：每次提 PR 或合并 PR 前，若改动涉及 npm 工作区（`frontend`、`desktop`、`office-addin`、`pptx-service/frontend`、`docs/marketing/launch-video/pipeline`），必须在对应目录执行 `npm audit` 确保 0 漏洞；涉及 Maven（`backend/pom.xml` 及 `official-plugins/*/backend/pom.xml`）或 Python（`pptx-service`、`official-plugins/dpia-workbench/runtime`）依赖时同步核对无新增 CVE；新增正则替换 HTML 标签、路径拼接、外部 URL 请求或子进程调用时，按 CodeQL 规则在写代码阶段做好循环剥离/转义、路径边界校验（`realpath`/`normalize`）与 SSRF 协议/私网拦截。
  2. **PR 合并前 GitHub Security 门禁核查**：合并 PR 前必须等待 PR 上的 `CodeQL` 扫描全部通过，并主动执行 `gh api "repos/AI-WorkDeck/aiworkdeck/dependabot/alerts?state=open"` 与 `gh api "repos/AI-WorkDeck/aiworkdeck/code-scanning/alerts?state=open"` 检查主仓及当前 PR 是否存在未处理的 Dependabot 或 CodeQL 告警；发现可修复漏洞必须先在当前分支修完并验证通过后再合并，确属架构设计受控或上游未用路径的需附明确技术依据处理并在汇报中说明。
