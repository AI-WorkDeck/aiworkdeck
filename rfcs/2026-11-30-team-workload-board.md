<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# 团队工作量看板与工作记录默认开启

- **Status**: 第 1 部分 Implemented（PR #1871）；第 2 部分「律所级同意」桌面端 + 契约已实现（功能开关默认关），官网侧待实现
- **Created**: 2026-11-30
- **Discussion**: zeweihan/dev-board#1890；PR AI-WorkDeck/aiworkdeck#1871（第 1 部分）与第 2 部分的草稿 PR

## Summary

宣传片 v11 F 场景（「每一步都自动留下记录，月底不用再补工时；谁忙不过来，谁还有余力，一眼就看明白」）。
韩泽伟 2026-11-30 决定：做真的团队看板；新用户默认开启工作记录。
结论：第 1 部分（默认开启 + 一次性告知）在本仓实现；第 2 部分要的「成员只上报聚合、按成员同意、看板合并、只给同所成员看」
大部分已由团队通道（dev-board#496/#1713）提供，**不另建第二条上报通道，不新增出站端点**。
唯一缺口是「按律所同意」：今天成员自己打开共享就会上报，律所从未表态。第 2 部分补上这一道律所级开关（见 §3）。

## Design

### 1. 工作记录默认开启（`frontend/src/utils/activityTracker.js`）

- 开关键 `awd_work_log_recording` 不存在（uni 回 `''`）= 从没选过 → 落盘 `true`，并置 `awd_work_log_recording_notice=pending`。
- 存过 `false`（明确关过）→ 升级后保持关，不告知；存过 `true` → 不告知。
- 工作台 `startActivityTracking` 经 `takeDefaultOnNotice()` 弹一次说明：按项目记时长、可导入工时、在顶栏「工作记录」按钮（窄窗口在「⋯」菜单）关闭。20 语种令牌。
- 工作记录只发往本机后端（`/api/activity`），不出本机，`legal/PRIVACY.md` 无需新增条目。
- 本机律所管理插件的工作量指数（`LawFirmManagementService` 近 30 天投入时长）与「导入工时」都读这份记录，默认开启后不再依赖律师记得手动打开。

### 2. 团队看板：既有通道与卡片要求逐条对照

| 卡片要求 | 既有实现 | 证据 |
|---|---|---|
| 只上报聚合（计数 + 分时段时长），不带内容/文件名 | `TeamUsageRollupService` 日聚合：分钟数、计数、不可逆项目短码；项目名另需本人一次性确认 | `TeamUsageRollupServiceTest.payloadCarriesNoFreeText` 等 |
| 按律所同意 | **缺**——见 §3 | — |
| 成员本人同意 | `team.usage.enabled` 默认关，只有本人能在「设置 › 团队」打开；四道闸（开关 / local-mode / 已连账户 / 在团队里） | `TeamUsageUploadServiceTest.disabledSwitchUploadsNothing` 等 |
| 按律所组织、看板合并 | 官网 `POST /api/account/team/usage` 落库，`GET /api/account/team/summary?scope=team\|firm` 合并；桌面 `TeamWeekBoard.vue` 按已结束工作日分 有余力 / 适中 / 忙碌 | 官网 `scripts/verify-team.mts` [5][13] |
| 访问控制：只给同所、同意上报的成员 | 官网按团队/律所成员身份与角色判定：MEMBER 明细只含自己；子团队 OWNER 看全所合计 + 本队明细；未入所 `scope=firm` 404；无 Bearer 401。没打开上报的成员没有数据 | 官网 `verify-team.mts` [6][13]，83 项通过（2026-11-30，官网 master dcf8153，Node 22） |
| 新出站请求写进 PRIVACY | 已在 `legal/PRIVACY.md` 第十一节「团队使用统计（可选，默认关闭）」声明 | — |

`LawFirmAccessPolicy`（一台桌面一位真人）只约束本机插件，不影响上面这条云端通道。

### 3. 律所级同意（本次新增，功能开关 `team.usage.firm-opt-in.enabled`，默认关）

**桌面端（本仓，已实现）**
- 上报第五道闸：开关打开时，`GET /api/account/team` 回的 `team.workloadBoardEnabled` 不是 `true` 就不上报，跳过原因 `firm_not_opted_in`。
  缺字段 = 没开（fail closed），所以官网上线前把开关打开只会让上报停下，不会多发数据。
- `TeamSettingsCache` 缓存这个值（读团队信息时刷新；退团 / 换账户清回 false）。
- `GET /api/account/team/usage-sharing` 多回 `firmOptIn: {required, enabled}`；`required=false` 时前端不显示任何相关界面。
- 管理者开关：入所团队走 `PUT /api/account/team/firm {workloadBoardEnabled}`（出站 PATCH），未入所团队走
  `PUT /api/account/team {workloadBoardEnabled}`（出站 PATCH）。桌面端只转发这一个布尔值，谁能改由官网判。
- 「设置 › 团队」：管理者看到开关；其他成员在没开时看到一句说明。20 语种。

**官网契约（待官网仓实现，本仓不改）**

| 端点 | 变化 |
|---|---|
| `GET /api/account/team` | `team.workloadBoardEnabled: boolean`，官网算好：入所 = 律所的开关；未入所 = 本团队的开关。默认 false |
| `PATCH /api/account/team/firm` | 收 `{workloadBoardEnabled: boolean}`；仅总部团队 OWNER/ADMIN，其余 403 `forbidden`；未入所 404 `no_firm` |
| `PATCH /api/account/team` | 收 `{workloadBoardEnabled: boolean}`；仅 OWNER/ADMIN；已入所 409 `firm_managed`（由律所开关决定） |
| `POST /api/account/team/usage` | 开关为 false 时拒收：403 `workload_board_off`（服务端兜底，不依赖桌面端自觉） |
| `GET /api/account/team/summary` | 开关为 false 时 `members[].daily` / 工时类 KPI 不返回（或返回空），旧数据不展示 |

**官网侧剩余工作（照抄进官网卡片）**
1. `lib/db.ts` 加列：`firm.workload_board_enabled`、`team.workload_board_enabled`（INTEGER，默认 0），可重放迁移。
2. 上表五处端点的读写与鉴权；`team` 对象下发计算后的 `workloadBoardEnabled`。
3. `scripts/verify-team.mts` 增加用例：非总部管理者改律所开关 403；入所团队改团队开关 409；开关关时上报 403、summary 不出工时；开关开后照常。
4. 律所关闭开关后历史数据怎么处理（保留不展示 / 删除）——见 Open questions 3。
5. 官网上线后，桌面端把 `team.usage.firm-opt-in.enabled` 默认值改为 true（一行配置，另开 PR），PRIVACY 第十一节「逐步开放」字样同步去掉。

**隐私**：没有新出站端点；开关值随既有的团队信息请求取回，改开关复用既有的律所 / 团队设置端点。
`legal/PRIVACY.md` 第十一节与英文 Part 3 已补「两个开关都开才上报」。

## Alternatives considered

- **新建「工作量摘要」上报通道（官网新端点 + 功能开关）**：与团队通道的同意面、隐私承诺、律所/团队模型完全重叠，用户要对同一类数据同意两次，否决。

## Open questions（待韩泽伟决定，需另开卡）

1. 团队看板工时取自 `work_session`（版本记录工作段），不是本次默认开启的工作记录时长。若改用工作记录时长，会改变团队通道上报口径与 PRIVACY 第十一节文字。
2. 律所开关只「允许」，不替成员打开：成员仍需自己打开共享。若希望律所开启即默认替成员打开（成员可拒绝），属于另一项决定。
3. 律所关掉看板后，已上报的历史数据保留不展示还是删除。
