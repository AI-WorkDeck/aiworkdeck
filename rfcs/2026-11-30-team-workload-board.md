<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# 团队工作量看板与工作记录默认开启

- **Status**: Implemented（第 1 部分）/ 第 2 部分沿用既有通道，无新实现
- **Created**: 2026-11-30
- **Discussion**: zeweihan/dev-board#1890；PR AI-WorkDeck/aiworkdeck#1871

## Summary

宣传片 v11 F 场景（「每一步都自动留下记录，月底不用再补工时；谁忙不过来，谁还有余力，一眼就看明白」）。
韩泽伟 2026-11-30 决定：做真的团队看板；新用户默认开启工作记录。
结论：第 1 部分（默认开启 + 一次性告知）在本仓实现；第 2 部分要的「成员只上报聚合、按成员同意、看板合并、只给同所成员看」
已由团队通道（dev-board#496/#1713）完整提供，**不另建第二条上报通道，不新增出站请求**。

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
| 成员本人同意 | `team.usage.enabled` 默认关，只有本人能在「设置 › 团队」打开；四道闸（开关 / local-mode / 已连账户 / 在团队里） | `TeamUsageUploadServiceTest.disabledSwitchUploadsNothing` 等 |
| 按律所组织、看板合并 | 官网 `POST /api/account/team/usage` 落库，`GET /api/account/team/summary?scope=team\|firm` 合并；桌面 `TeamWeekBoard.vue` 按已结束工作日分 有余力 / 适中 / 忙碌 | 官网 `scripts/verify-team.mts` [5][13] |
| 访问控制：只给同所、同意上报的成员 | 官网按团队/律所成员身份与角色判定：MEMBER 明细只含自己；子团队 OWNER 看全所合计 + 本队明细；未入所 `scope=firm` 404；无 Bearer 401。没打开上报的成员没有数据 | 官网 `verify-team.mts` [6][13]，83 项通过（2026-11-30，官网 master dcf8153，Node 22） |
| 新出站请求写进 PRIVACY | 已在 `legal/PRIVACY.md` 第十一节「团队使用统计（可选，默认关闭）」声明 | — |

`LawFirmAccessPolicy`（一台桌面一位真人）只约束本机插件，不影响上面这条云端通道。

## Alternatives considered

- **新建「工作量摘要」上报通道（官网新端点 + 功能开关）**：与团队通道的同意面、隐私承诺、律所/团队模型完全重叠，用户要对同一类数据同意两次，否决。

## Open questions（待韩泽伟决定，需另开卡）

1. 团队看板工时取自 `work_session`（版本记录工作段），不是本次默认开启的工作记录时长。若改用工作记录时长，会改变团队通道上报口径与 PRIVACY 第十一节文字。
2. 团队通道仍是「成员逐人打开、默认关」。若希望律所管理员一键为全所启用（成员仍可拒绝），属于官网与隐私文本的改动。
