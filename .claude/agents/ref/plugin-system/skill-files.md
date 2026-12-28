# plugin-system / skill 文件格式、目录与注入链路

从 `.claude/agents/plugin-system.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

- **开放标准 `SKILL.md` 法律技能互操作与三项双语内置法律技能（dev-board#2565）**：`service/ai/skill/SkillMarkdownPackageService` 负责解析/导入/导出开放标准 `SKILL.md`（兼容 `mike-skills` frontmatter、`references/*.md` 与 `table-columns.yaml`），严格只做声明式纯文本指令、绝不执行或落盘脚本（`skippedScripts` 明示）、`SafeConstructor` 防 YAML 炸弹、拦截路径穿越/符号链接逃逸/超大文件，并保留 `provenance`/`author`/`license`；`SkillRegistry.parseSkillDir` 亦支持直接落入 `skills/<id>/SKILL.md` 目录扫描。端点在 `SkillController`（`/api/skills/import/skill-md{/preview,/zip}`、`GET /api/skills/export/skill-md?id=`、`/api/skills/import/tabular-skill`，无新增未探查 `{id}` 路径变量）。前端入口在 `MarketSidebarPanel.vue` / `MarketPane.vue`（`SkillMdImportModal.vue`）与 `MarketDetailPane.vue`（导出 `SKILL.md` + 溯源行 + 导入技能卸载），表格审阅 `official-plugins/tabular-review/web/skill-md-playbook.js` 支持零 AI 成本直导 `table-columns.yaml` / `SKILL.md`。同步新增 3 个 IDE 原生双语内置法律技能：`citation-hallucination-audit`（引文与事实核验）、`closing-cp-checklist`（交割先决条件清单）、`deal-issues-list`（交易争议与修订清单），均 `tool_policy: passthrough`、`languages: [zh-CN, en-US]`。回归：`SkillMarkdownPackageServiceTest`、`SkillControllerSkillMdTest`、`BuiltinSkillsTest`、`frontend/tests/market/skill-md-import-export.test.mjs`、`official-plugins/tabular-review/tests/skill-md-playbook.test.mjs`。

## skill 文件格式（docs/SKILL_SPEC.md、docs/PLUGIN_SPEC.md）

目录式：`skills/<id>/skill.yml + prompt.md`。skill.yml 字段：`id`（必需，kebab-case，启停键）、`name`、`description`、`triggers`（必需，关键词数组，用户输入"包含"即命中；拉丁串两端要求整词，口径见下文「触发词匹配口径」）、`prompt`（默认 prompt.md）、`tool_policy`（`passthrough`（缺省，不裁工具）/ `restrict`）、`allowed_tools`（须为 ToolRegistry 真实工具名；只在 `restrict` 下参与裁剪）、`output`、`requires`（如 evidence.retrieve.v1，v1 仅声明）。未知字段忽略；解析失败跳过不阻断。

**应用语言字段（EN 版 PR5，全部可选）**：`languages`（数组，可用的应用语言；**缺省 = 只在 zh-CN 可用**——存量第三方 skill 没这个字段，英文版自动隐藏，方向安全）、`name_en` / `triggers_en` / `output_en`（英文侧文本；triggers_en 只在 en-US 参与匹配，zh-CN 匹配行为不变）、目录下可放 `prompt.en.md`（存在即加载，英文注入优先用它，缺省回退 prompt.md）。语言过滤收口在 `SkillRegistry.isAvailable`（match/钉选/注入三条路径共用，不会只滤列表不滤注入）；内置三 skill：股东大会核查与上市路径 `languages: [zh-CN]`（中国法深度绑定，且后者触发词含 IPO/SPAC/VIE 会命中英文输入，必须真隐藏），诉讼可视化双语（带 triggers_en + prompt.en.md）。守卫在 BuiltinSkillsTest / SkillRouterTest 的语言组测试。注意 `/api/skills/list` 与广场列表**不做**语言过滤（管理面照常展示，只是英文模式下 zh-only skill 永不注入）。**因此该列表带了 `available` 字段（= `SkillRegistry.isAvailable`）与 `nameEn`**：对话面板那个「主动加载技能」选择器必须自己按 `available` 滤一道，否则英文界面下用户能勾中一个 zh-only skill，勾了永远不生效也没有提示。

插件携带 skill：manifest.json `skills` 字段列子目录名，PluginService 只收集目录（`getPluginSkillDirs()`），解析/启停归 SkillRegistry，记 sourcePluginId。

manifest.json 要点：id（必需）/name/version/icon/author/permissions（file_read/file_write/network/editor）/tools[]/frontendEntry/backendJars[]/skills[]。

## skill 注入对话链路（backend/src/main/java/com/checkba/service/ai/skill/）

- `SkillRegistry.java` — 发现/加载：扫内置 skills/ 目录 + 插件携带目录，SnakeYAML 解析，id 去重（先扫到优先）；`isAvailable` = 自身启用 且 所属插件未禁用。
- `SkillRouter.java` — `match(userInput)` 取最长命中关键词（自动匹配仍是单选）；`activateForTurn(conv, input, pinnedSkillId, manualSkillIds)` 每条用户消息刷新一次**生效集合**；`activeSkills(conv)` 返回 `List<ActiveSkill(definition, displayName, source)>`（`activeSkill` 是它的单值出口）；`visibleTools` 先看 `tool_policy`——**任一生效 skill 是 passthrough 就整轮不裁**，全体 restrict 时才按整个集合的 allowed_tools 并集 ∪ baseTools ∪ `ORCHESTRATION_TOOLS` 裁剪（业务工具零命中则不裁剪）；`promptInjectionFor(skill)` 拼一个 skill 的注入块；`displayName(skill)` 按应用语言解析展示名。
- **生效集合 = 手动选择 ∪ 触发词自动命中**（2026-08 AI 面板 skill 可见性改造）：
  - 手动选择来自 `POST /api/agent/chat` 的 `skillIds`（旧字段 `pinnedSkillId` 收编为「只有一项的手动列表」，已 `@Deprecated`）。**无状态**，前端每轮携带，后端不持久化。
  - **并集而不是覆盖**：手动选择表达的是「这轮务必带上它」，不是「只准用它」。集合顺序把手动放在前面，于是 `activeSkill` 这个单值出口仍返回用户明确选的那个（旧的「钉选优先于触发词匹配」语义因此保持）。
  - 同一个 skill 既被手动选中又命中触发词时只出现一次，source 标 `manual`。
  - 埋点 `skill.activated` 每个生效的 skill 各一条（`how` 取值仍是旧字面量 pinned/matched，官网账本按它分组）；`matter.classified` 只取首个——一轮对话只能有一个事项类型。
- **第三条生效路径：模型中途调 `use_skill(skillId)`**（dev-board#1065，对标 Claude Code 的 Skill 工具）。前两条（手动选择、触发词）都在起跑时、都要求用户说对词；
  这条让模型自己判断「这件事该按某个 skill 的流程走」（「把这次股东会的材料核一遍」一个触发词都没有）。工具 `tools/SkillTools` 返回
  `SkillRouter.skillInstructionsFor(skill)`（模板 + 输出约定，语言同注入口径）作为工具结果；编排器分发后调 `SkillRouter.activateMidRun`：
  restrict 且白名单非空的记进 `midRunByRun`（与 `activeByRun` 分开，不进 `activeSkills`，所以不补注入 system、不发 `skill_update`），
  并把 allowed_tools 涉及的类目并进展开集。**中途生效只加不减**：`visibleTools` 在起跑时已裁过的回合里并上它的白名单，起跑时没裁的回合维持不裁。
  可调用口径 `SkillRouter.invocableSkill(s)` = 可用（`isAvailable`）且**不是仅手动**。模型从 `list_tools()` 目录页末尾的 skills 段拿 id。
  **写 skill 的人要知道**：`description` 的第一行会原样出现在模型的目录里（截 120 字），它现在是模型决定调不调这个 skill 的唯一依据——写成一句「做什么、什么时候用」。
- 编排接入（纯旁路两处）：`AgentOrchestrator.java` activateForTurn + 发 SSE `skill_update`（~:430）+ visibleTools（~:1160）；`ContextAssemblerService.java` **activeSkills→promptInjectionFor 逐个注入**（~:165）。ASK 模式跳过注入，且手动选择在 ASK 下整体不参与激活。
- **地雷已修（别改回去）**：`ContextAssemblerService` 原来在注入处自己 `match(userPrompt)` 重新匹配了一遍，判据与编排器裁工具用的那套不是同一个——于是 pinnedSkillId **只裁工具不注入 prompt**，`enabled_by_default` 之外最阴险的一类静默故障。现在两者同源读 `skillRouter.activeSkills(conversationId)`。**注入侧一律不许再 match 一次。**
- 配置：`SkillProperties.java`（ai.skills.dir / base-tools / disabled-cache-ttl-ms / registry-url）。

## skill 目录：可写 vs 只读内置（2026-08）

`SkillRegistry` 扫**两个**目录：

1. `ai.skills.dir`（默认相对目录 `skills`，**可写**）——广场安装/卸载的落点。
   打包态后端 cwd 是用户数据目录，所以它解析到 `<userData>/skills`。
2. `ai.skills.builtin-dir`（**只读**，绝对路径）——随发行版分发的内置 skill。
   桌面端用 `AI_SKILLS_BUILTIN_DIR` 注入 `Resources/skills`；dev 态留空。

**先扫可写目录**：id 去重是「先扫到优先」，于是广场装的同 id skill 能覆盖随包内置的
那份——内置 skill 出问题可以走广场热修，不必等客户端发版。

**历史坑（v0.11.1 及以前）**：`backend/skills/` 从未进过安装包，而打包态 `skills`
相对目录解析到一个空目录——上市路径与股东大会核查两个内置 skill **在发行版里根本不
存在，只在 dev 生效**。已实证（发行版 Resources 下无任何 skill 痕迹）。修复即上面的
双目录 + extraResources。`SkillRegistryTest` 有六条测试钉住这套语义。

内置 skill 的 `allowed_tools` 是否都是真实工具名，由 `BuiltinSkillsTest` 反射扫
`@Tool` 方法名逐条核对——上面那条「部分写错更阴险」的地雷从此会在 CI 里红。
