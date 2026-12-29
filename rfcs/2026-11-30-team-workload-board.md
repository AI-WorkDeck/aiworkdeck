<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# 团队工作量看板与工作记录默认开启

- **Status**: 第 1 部分 Implemented（PR #1871）；第 2 部分「律所级同意」桌面端已实现（PR #1874），官网已上线（官网 PR #142）；桌面默认启用随本次 #1890 修复提交，目标 0.100.0，待维护者合并
- **Created**: 2026-11-30
- **Discussion**: zeweihan/dev-board#1890；PR AI-WorkDeck/aiworkdeck#1871（第 1 部分）与 PR #1874（第 2 部分）

## Summary

宣传片 v11 F 场景（「每一步都自动留下记录，月底不用再补工时；谁忙不过来，谁还有余力，一眼就看明白」）。
韩泽伟 2026-11-30 决定：做真的团队看板；新用户默认开启工作记录。
结论：第 1 部分（默认开启 + 一次性告知）在本仓实现；第 2 部分要的「成员只上报聚合、按成员同意、看板合并、只给同所成员看」
大部分已由团队通道（dev-board#496/#1713）提供，**不另建第二条上报通道，不新增出站端点**。
第 2 部分已补齐律所级开关（见 §3）。官网上线后，桌面默认启用这道闸；成员本人共享仍默认关闭。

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
| 按律所同意 | 桌面默认启用同意闸，官网另有拒收与隐藏统计的兜底——见 §3 | `TeamUsageUploadServiceTest`；官网 `verify-team.mts` |
| 成员本人同意 | `team.usage.enabled` 默认关，只有本人能在「设置 › 团队」打开；四道闸（开关 / local-mode / 已连账户 / 在团队里） | `TeamUsageUploadServiceTest.disabledSwitchUploadsNothing` 等 |
| 按律所组织、看板合并 | 官网 `POST /api/account/team/usage` 落库，`GET /api/account/team/summary?scope=team\|firm` 合并；桌面 `TeamWeekBoard.vue` 按已结束工作日分 有余力 / 适中 / 忙碌 | 官网 `scripts/verify-team.mts` [5][13] |
| 访问控制：只给同所、同意上报的成员 | 官网按团队/律所成员身份与角色判定：MEMBER 明细只含自己；子团队 OWNER 看全所合计 + 本队明细；未入所 `scope=firm` 404；无 Bearer 401。没打开上报的成员没有数据 | 官网 `verify-team.mts` [6][13]，83 项通过（2026-11-30，官网 master dcf8153，Node 22） |
| 新出站请求写进 PRIVACY | 已在 `legal/PRIVACY.md` 第十一节「团队使用统计（可选，默认关闭）」声明 | — |

`LawFirmAccessPolicy`（一台桌面一位真人）只约束本机插件，不影响上面这条云端通道。

### 3. 律所级同意（功能开关 `team.usage.firm-opt-in.enabled`，默认开）

**桌面端（本仓，已实现）**
- 上报第五道闸：默认启用，`GET /api/account/team` 回的 `team.workloadBoardEnabled` 不是 `true` 就不上报，跳过原因 `firm_not_opted_in`。
  缺字段 = 没开（fail closed），旧版官网或官网不可达时不上报；每轮先向官网重新确认，撤回后下一轮停止。
- `TeamSettingsCache` 缓存这个值（读团队信息时刷新；退团 / 换账户清回 false）。
- `GET /api/account/team/usage-sharing` 多回 `firmOptIn: {required, enabled}`；`required=false` 时前端不显示任何相关界面。
- 管理者开关：入所团队走 `PUT /api/account/team/firm {workloadBoardEnabled}`（出站 PATCH），未入所团队走
  `PUT /api/account/team {workloadBoardEnabled}`（出站 PATCH）。桌面端只转发这一个布尔值，谁能改由官网判。
- 「设置 › 团队」：管理者看到开关；其他成员在没开时看到一句说明。20 语种。

**官网契约（官网 PR #142 已实现，本仓不改）**

| 端点 | 变化 |
|---|---|
| `GET /api/account/team` | `team.workloadBoardEnabled: boolean`，官网算好：入所 = 律所的开关；未入所 = 本团队的开关。默认 false |
| `PATCH /api/account/team/firm` | 收 `{workloadBoardEnabled: boolean}`；仅总部团队 OWNER/ADMIN，其余 403 `forbidden`；未入所 404 `no_firm` |
| `PATCH /api/account/team` | 收 `{workloadBoardEnabled: boolean}`；仅 OWNER/ADMIN；已入所 409 `firm_managed`（由律所开关决定） |
| `POST /api/account/team/usage` | 开关为 false 时拒收：403 `workload_board_off`（服务端兜底，不依赖桌面端自觉） |
| `GET /api/account/team/summary` | 开关为 false 时 `members[].daily` / 工时类 KPI 不返回（或返回空），旧数据不展示 |

**启用与验证（2026-12-29，dev-board#1890）**
- 官网已提供团队/律所开关、写入鉴权、关时拒收和隐藏历史统计；字段与端点契约保持不变。
- 桌面默认要求管理者同意；`TeamSettingsCache` 仍只接受布尔 `true`，缺字段覆盖旧同意为 false。
- 成员面板后台刷新跟随管理者的开关变化；撤回后清掉旧统计，迟到响应不得恢复数字。
- 回归覆盖默认未同意、同意后上传、撤回后下一轮停止、缺字段及官网不可达；本机共享仍须由成员本人开启。
- 复核修复（8 项核心 + 5 项小问题）：
  1. 只上传管理者与本人都同意之后产生的记录（同意当天只算同意时刻以后的工作），关闭或撤回期间不补传。
  2. 换团队、换账户或换律所自动关本机共享、清台账与项目名决定并重新征求同意；官网按 `(teamId, accountId, date, deviceId)` 存储，重置台账不把旧日子挪到新团队。
  3. 换律所服务端隔离：新律所 `scope=firm` 只算并入之后且归属本所的数据，强制全队成员重新同意（`403 firm_reconsent_required`），拒收并入前日期（`403 date_before_firm_join`）。
  4. 多日上传循环每传一天前重查本机开关、账户、归属范围与项目名决定，中途关闭立即停。
  5. 补全上传内容说明与 20 语种同步（含未分派待办数、打开次数、新建项目数、工具调用、token、隔离设备标识）；隐私说明标明「除你同意上传的项目名里自带的以外」并补英文首次确认说明；开启看板提示写明案卷/项目名可能上传。
  6. 开关旁、退出/切换/关闭看板确认框与隐私说明写明「停止上传，已上传的不删除」及谁仍可见；修正 `AccountController` 旧注释。
  7. 启动时按 `lastActivityAt` 收尾遗留 `ACTIVE WORK` 段（不动 `DRAFT`）；存在未结束段时当天跳过且不记已传；官网按设备分开存再相加（旧桌面无 `deviceId` 归 `'legacy'` 不重复相加）。
  8. 周看板无数据成员显示「未共享或暂无数据」而非「有余力」；看板未开显示未开启空态并隐藏空项目卡；断网（`loadError`）保留本机共享开关可随时关闭；修复英文表头重叠与 `Until they do`；补工时口径脚注。
- 官网变更另开 PR（`AI-WorkDeck/aiworkdeck-website`），**上线顺序：官网先上**（数据库只加不删，兼容旧桌面与新桌面），桌面端后上线。
- 目标版本 0.100.0，维护者合并，0.99.0 公开前不合并。隔离联调与 CI 证据随 PR 记录。

**隐私**：没有新出站端点；开关值随既有的团队信息请求取回，改开关复用既有的律所 / 团队设置端点。
`legal/PRIVACY.md` 第十一节与英文 Part 3 已补「两个开关都开才上报」。

## Alternatives considered

- **新建「工作量摘要」上报通道（官网新端点 + 功能开关）**：与团队通道的同意面、隐私承诺、律所/团队模型完全重叠，用户要对同一类数据同意两次，否决。

## Open questions（待韩泽伟决定，需另开卡）

1. 团队看板工时取自 `work_session`（版本记录工作段），不是本次默认开启的工作记录时长。若改用工作记录时长，会改变团队通道上报口径与 PRIVACY 第十一节文字。
2. 律所开关只「允许」，不替成员打开：成员仍需自己打开共享。若希望律所开启即默认替成员打开（成员可拒绝），属于另一项决定。
3. 律所关掉看板后，官网当前保留历史数据但不展示；若改为自动删除，须另行决定。
