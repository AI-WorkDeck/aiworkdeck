# ai-chat / Harness² 自愈与自进化

从 `.claude/agents/ai-chat.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## Harness² 自愈、证据挑战与用户自进化（2026-10-26，dev-board#1481）

对齐 Google `Harness²`（Invariant vs. Domain 双层架构 + Propose–Probe–Compose 自愈 + 对比式自进化）、`VeriHarness`（声明式证据挑战网关）与 `EnvHarness`（Setup/Rule/Link 环境扰动评测）：
- **双层诊断与运行时自愈**（`service/ai/harness/HarnessDiagnosticService`）：工具失败时先判 Invariant 层（锚点漂移/文本未命中 → `ANCHOR_PROBE_RECOVERY` 优先引导只读回读探针；类目隐藏未展开 → `EXPAND_TOOL_CATEGORY` 自动展开下一轮工具类目）与 Domain 层（复杂审查未挂技能 → `MOUNT_DOMAIN_SKILL` 按最长触发词挂载；需用户补充事实 → `CLARIFY_WITH_USER`），向前端发 SSE `harness_adaptation`（过程卡渲染运行时自愈诊断与处方）并注入探针提示。
- **声明式证据挑战网关**（`SkillDefinition.VerificationPolicy` + `service/ai/harness/VerificationHarness`）：`skill.yml` 可选声明 `verification_policy: slot_evidence_challenger`（内置 `legal-opinion-review` 已启用）；收尾核验子任务产出解析为结构化 `VerificationReport`，发 SSE `verification_report`，前端 `VerificationReportCard.vue` 展示已证实/待核/冲突计数及逐槽证据明细。
- **对比式自进化、数据库持久化与历史回放**（`service/ai/harness/HarnessEvolutionService` + `model/entity/HarnessEvolutionEntry` (`ai_harness_evolution` 表) + `repository/HarnessEvolutionEntryRepository` + `controller/ai/HarnessEvolutionController`）：从回退重发（`ROLLBACK_CORRECTION`，`ProjectAiMessageService.rollbackWithArchive` 预挂钩 + 下一轮新提示配对）、插话纠偏（`STEER_INTERJECTION`）、自愈成功恢复（`SELF_HEALING_RECOVERY`）三类真实对比信号提取紧凑规则，写入 `MemoryDocumentService` 的 `topics/harness-evo-<id>.md`（带 `description:` frontmatter 自动入 `remember.md` 索引），同时将含 `assistantMessageId` 的完整记录落库 `ai_harness_evolution`（进程重启后仍可按 id 切换作用域/升格/撤销；升格技能限定 `user-evo-*` 命名空间且仅管理员可升格）。前端 `ChatInterface.restoreHarnessEvolutions` + `utils/harnessEvolutionHistory.mjs` 在加载历史时按 `assistantMessageId` 把自进化卡挂回原气泡；`HarnessEvolutionCard.vue` 支持一键切换作用域（项目级 ⇄ 个人全局）、升格为独立 Skill（`POST /api/agent/harness/evolutions/{id}/promote-skill`）或撤销（`DELETE /api/agent/harness/evolutions/{id}`）。没有 projectId 的旧规则（在案件外学到的）不能改存本案，`switchScope` 直接拒绝、规则留在原处；新旧位置是同一空间时不删旧文件（否则会删掉刚写的那份，审查 F2，`switchingAnOldRuleLearnedOutsideAMatterToTheMatterDoesNotDeleteIt`）。
- **三维环境扰动回放**（`test/.../eval/EnvPerturbation` + `EvalHarness.run(EvalCase, EnvPerturbation...)`）：支持 `Setup`、`Rule`、`Link` 三类扰动注入，验证编排器在工具隐藏、锚点漂移、跨步恢复下的鲁棒性。
- `HarnessEvolutionEntry.payloadJson` 必须使用 `@JdbcTypeCode(SqlTypes.LONGVARCHAR)` + `TEXT`，不能加 `@Lob`：PostgreSQL 会将其绑定为 CLOB/OID，DDL 的 `TEXT` 不会覆盖 JDBC 读写类型（dev-board#1522）。`HarnessEvolutionJdbcMappingTest` 验证 PostgreSQL/H2 双方言实际映射及 `setString/getString`，持久化测试另覆盖超过 64K 的 Unicode JSON 落盘回读。
- **自进化只在桌面端运行（dev-board#2667）**：技能目录整个实例共用、技能没有归属人，学到的内容又是当事人的原话。是不是桌面端只问 `DesktopMode.isDesktop`（desktop profile 加有效的 `security.local-mode`，缺失或矛盾都算服务器）。服务器上不学、不升格，`SkillRegistry` 也不加载学来的技能并记日志：认 `skill.yml` 的 `learned: true`，旧文件认 prompt 里的生成标题加一句固定行文或作者，或「生成的 id 格式 + 作者」；单凭名字、目录、作者或标题不算。隐藏的目录不许被导入覆盖（`isTakenOnDisk`）。要在服务器上恢复，必须先给技能加归属人。回归 `LearnedSkillsStayWithOnePersonTest`。
- **插话信号只认真插话**（patrol 20261203-0650）：`STEER_INTERJECTION` 的输入是 `RunGuard.steerInstructions`（只在运行中插话入队处追加，随检查点持久化），不是 `opinionInstructions` 去掉第一条——澄清续轮里那条是用户对 AI 提问卡的 `<ask_user_answer>` 回答，曾被沉淀成「[Domain Rule] …<ask_user_answer id=…」写进项目记忆。回归 `HarnessEvolutionSteerSourceTest`。已写进用户记忆的旧条目未清理。
- 回归：`HarnessDiagnosticServiceTest`、`VerificationHarnessTest`、`HarnessEvolutionServiceTest`、`HarnessEvolutionPersistenceTest`、`EnvHarnessPerturbationEvalTest`、`frontend/tests/project-home/harness-evolution-ui.test.mjs`、真浏览器+隔离真后端端到端 `frontend/tests/ai-alignment-e2e/harness-self-evolving-e2e.mjs`。

### 2026-10-28 Harness² 运行期自愈、独立核验与零打扰自动自进化（dev-board#1481）

- **运行期双层归因与静默自愈（`service/ai/harness/HarnessDiagnosticService`）**：区分 `INVARIANT`（`EXPAND_TOOL_CATEGORY` 动态展开工具类目、`ANCHOR_PROBE_RECOVERY` 强制回读探针）与 `DOMAIN`（`MOUNT_DOMAIN_SKILL` 动态挂载领域技能、`CLARIFY_WITH_USER` 事实缺失澄清）。自愈处方在后台注入编排循环，**不在 `ProcessCard.vue` 内联渲染底层归因诊断块**，避免向用户暴露内部工具名与工程术语。
- **零打扰自动判断自进化（`service/ai/harness/HarnessEvolutionService`）**：
  1. **过滤底层运行期噪音**：`EXPAND_TOOL_CATEGORY` 与 `ANCHOR_PROBE_RECOVERY` 属于单轮内部工具调度机制，`isEvolvableSelfHealing` 一律跳过，绝不写入 `topics/harness-evo-*.md` 污染用户记忆。
  2. **学到的只留在当前案件（dev-board#2816，2026-12-26，取代原来的自动判定范围与自动升格）**：三类信号一律写 `project` 记忆，不看内容猜「是不是通用」，不自动写 `user`、不自动注册 `user-evo-*` 技能；没有项目、或在隐藏工作区（随手对话、独立文件、助理）里不学；本案写不进去就不学，**不回落到个人记忆**。用到所有案件、变成技能只走用户自己选的接口（`/scope`、`/promote-skill`）。以前学到的不动。
     **地雷（2026-11-12 office-tier1 O12）**：`SELF_HEALING_RECOVERY`
     的规则是 Harness 固定处方模板（「停止盲目重试，调用 ask_user」「已挂载技能 X」），只留记忆记录、不自动注册技能；
     挂载 `user-evo-*` 技能本身的 `MOUNT_DOMAIN_SKILL` 不算可沉淀信号。此前一句带「」的 PPT 指令链式生出 15 个只会互相指路的
     同名技能，下次提到触发词就注入「先问用户」。测试：`HarnessEvolutionServiceTest` 末两例。
  3. **对话流零打扰**：`RootBubble.vue` 不挂载 `HarnessEvolutionCard`，不在对话流弹出让用户三选一的卡片；用户可随时在「我的记忆 / 项目记忆」面板或 `/api/agent/harness/evolutions` 查看与回滚。
- **收尾 Challenger 独立核验（`service/ai/harness/VerificationHarness`）**：仅对声明 `verification_policy: slot_evidence_challenger` 的高风险技能（如 `legal-opinion`）在 `<final>` 前执行独立证据核对，未核实主张自动触发 1 次自我修正闭环。
- **回归**：`HarnessDiagnosticServiceTest`、`VerificationHarnessTest`、`HarnessEvolutionServiceTest`、`HarnessEvolutionPersistenceTest`、`frontend/tests/project-home/harness-evolution-ui.test.mjs`、`frontend/tests/ai-alignment-e2e/harness-self-evolving-e2e.mjs`。
