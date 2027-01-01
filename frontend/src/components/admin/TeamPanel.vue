<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  「团队」分区（dev-board#496）。设置页「个人」组的一栏，三态：
    1. 未连接账户 —— 团队挂在官网账户上，先去「账户与用量」连接；
    2. 已连接但没有团队 —— 创建团队 / 邀请码加入 / 收到的邀请，三条路并排；
    3. 有团队 —— 数据共享开关 / KPI / 律所 / 成员 / 项目 / 管理区。

  协作层级是「律所 → 团队 → 项目」；个人是成员身份，不另作层级。每层都必须有看得见的入口，
  这是维护者定的验收线（尽调插件的教训：能力做好了没入口，等于没做）：
    - 无团队态三条路并排，一条都不藏在二级菜单里；
    - 「律所」区常显——没入所时给「创建 / 并入」，入所后给团队列表与范围切换；
    - 数据共享开关在看板顶部，不在最底下。

  五条界面口径（改这个文件前逐条对一遍）：
    - 「节约时间」必须带「估算」二字并把公式摆出来。公式取自服务端下发的
      savedMinutesFormula，不在前端写死系数——写死的话服务端调了系数，
      界面上的脚注就开始骗人。取不到公式时只说「口径取不到」，不编一个。
    - 项目默认以匿名短码出现。项目名只有在团队显式打开「共享项目名」时才会存在，
      这里绝不拿本机的项目名去「补全」看板上的短码——那等于绕过团队设置把名字露出来。
    - 数据共享开关的可用性读后端下发的 available，不靠「有没有桌面壳」猜。
    - 角色判定全在官网。这里的 canManage / canManageFirm 只决定「显不显示按钮」，
      不是闸门——桌面端改一个布尔值不该换来任何权限。
    - 服务端没给的值不编：邀请到期时间、活跃人数的分母、律所各团队合计，
      取不到就不显示或明说取不到。
-->
<template>
  <view class="team-pane">
    <!-- 分区头 + 隐私一句话。三态都在，不随状态消失 -->
    <view class="section-card">
      <view class="section-header">
        <text class="section-title">{{ $t('team.navTeam') }}</text>
        <text class="section-subtitle">{{ $t('team.subtitle') }}</text>
      </view>
      <view class="section-body">
        <text class="privacy-line">{{ $t('team.privacyLine') }}</text>
      </view>
    </view>

    <!-- 律所决策者与管委会看板（连接本机 lawfirm-management 引擎，无需云端团队前置）。
         C4：没有团队、没有律所、本机台账也是空的新用户不先看到它（和那排橙色的待处理计数），
         而是先看到「团队是做什么的、怎么邀请」；开发版 / 演示开关打开时照旧显示。 -->
    <SettingsSection
      v-if="showLawfirmDashboard"
      :title="$t('team.lawfirmDashboardTitle')"
      :description="$t('team.lawfirmDashboardDesc')"
    >
      <template #actions>
        <view class="lf-header-actions">
          <view v-if="demoDataTools" class="team-btn small" :class="{ 'is-busy': lawfirmBusy }" @tap="onSeedLawFirmDemo">
            {{ $t('team.lawfirmSeedDemoBtn') }}
          </view>
          <view class="team-btn small primary" :class="{ 'is-busy': lawfirmBusy }" @tap="onOpenLawFirmPlugin('dashboard')">
            {{ $t('team.lawfirmOpenPluginBtn') }}
          </view>
        </view>
      </template>

      <view class="lf-kpi-grid">
        <view class="lf-kpi-card" @tap="onOpenLawFirmPlugin('intake')">
          <text class="lf-kpi-label">{{ $t('team.lawfirmKpiActiveMatters') }}</text>
          <text class="lf-kpi-value">{{ lawfirmKpis.activeMatters }}</text>
        </view>
        <view class="lf-kpi-card" @tap="onOpenLawFirmPlugin('conflict')">
          <text class="lf-kpi-label">{{ $t('team.lawfirmKpiPendingClearances') }}</text>
          <text class="lf-kpi-value warn">{{ lawfirmKpis.pendingClearances }}</text>
        </view>
        <view class="lf-kpi-card" @tap="onOpenLawFirmPlugin('finance')">
          <text class="lf-kpi-label">{{ $t('team.lawfirmKpiContracted') }}</text>
          <text class="lf-kpi-value">{{ lawfirmKpis.totalContractedText }}</text>
        </view>
        <view class="lf-kpi-card" @tap="onOpenLawFirmPlugin('finance')">
          <text class="lf-kpi-label">{{ $t('team.lawfirmKpiBilled') }}</text>
          <text class="lf-kpi-value">{{ lawfirmKpis.totalBilledText }}</text>
        </view>
        <view class="lf-kpi-card" @tap="onOpenLawFirmPlugin('finance')">
          <text class="lf-kpi-label">{{ $t('team.lawfirmKpiCollected') }}</text>
          <text class="lf-kpi-value accent">{{ lawfirmKpis.totalCollectedText }}</text>
        </view>
        <view class="lf-kpi-card" @tap="onOpenLawFirmPlugin('dashboard')">
          <text class="lf-kpi-label">{{ $t('team.lawfirmKpiCollectionRate') }}</text>
          <text class="lf-kpi-value">{{ lawfirmKpis.collectionRate }}</text>
        </view>
      </view>

      <view class="lf-dim-toolbar">
        <view class="scope-tabs">
          <view
            v-for="tab in lawfirmDimTabs"
            :key="tab.key"
            class="scope-tab"
            :class="{ active: lawfirmDimension === tab.key }"
            @tap="lawfirmDimension = tab.key"
          >
            {{ tab.label }}
          </view>
        </view>
      </view>

      <view v-if="lawfirmActiveRows.length" class="team-table lf-dim-table">
        <view class="team-table-head">
          <text class="col col-name">{{ $t('team.lawfirmColName') }}</text>
          <text class="col">{{ $t('team.lawfirmColHead') }}</text>
          <text class="col">{{ $t('team.lawfirmColMatters') }}</text>
          <text class="col">{{ $t('team.lawfirmColContracted') }}</text>
          <text class="col">{{ $t('team.lawfirmColCollected') }}</text>
          <text class="col">{{ $t('team.lawfirmColRate') }}</text>
        </view>
        <view
          v-for="(row, idx) in lawfirmActiveRows"
          :key="row.id || row.name || idx"
          class="team-table-row"
        >
          <text class="col col-name">{{ row.name || row.departmentName || row.leadName || row.userName || row.unitName || row.leadLawyer || '-' }}</text>
          <text class="col">{{ row.headLawyerName || row.headLawyer || row.leadLawyer || row.departmentName || row.department || row.role || (Array.isArray(row.members) ? row.members.join(' / ') : '-') }}</text>
          <text class="col">{{ row.matterCount ?? row.activeMatterCount ?? row.activeCaseCount ?? row.leadMatterCount ?? row.caseCount ?? row.activeMatters ?? 0 }}</text>
          <text class="col">{{ formatLawFirmWan(row.contractedCents, row.contractedWan ?? row.totalContractedWan) }}</text>
          <text class="col">{{ formatLawFirmWan(row.collectedCents, row.collectedWan ?? row.totalCollectedWan) }}</text>
          <text class="col">{{ formatLawFirmRate(row.collectionRate ?? row.collectionRatePercent ?? row.billedCollectionRatePercent) }}</text>
        </view>
      </view>
      <!-- 没建律所 / 台账为空：后端不再塞写死的部门，这里给一句引导（问题 123） -->
      <text v-else class="empty-line lf-empty">{{ $t('team.lawfirmEmpty') }}</text>
    </SettingsSection>

    <!-- 态 1：未连接账户 -->
    <view v-if="!connected" class="section-card">
      <view class="section-header">
        <text class="section-title">{{ $t('team.needAccountTitle') }}</text>
        <text class="section-subtitle">{{ $t('account.accountEntry.teamNeedsLogin') }}</text>
      </view>
      <view class="section-body">
        <!-- 登录后置（dev-board#1046）：就地登录，成功后原地刷新成团队看板，不用跑去账户分区再回来 -->
        <view class="team-btn primary" @tap="onLogin">{{ $t('account.accountEntry.loginAccountButton') }}</view>
        <view class="team-btn" @tap="onGoAccount">{{ $t('team.goAccount') }}</view>
      </view>
    </view>

    <!-- 取数失败：给重试，同时保留本机共享开关让成员断网时也能关掉共享（dev-board#1890 小问题 4） -->
    <template v-else-if="loadError">
      <view class="section-card">
        <view class="section-body">
          <text class="empty-line">{{ $t('team.loadFailed') }}</text>
          <view class="team-btn" @tap="reload">{{ $t('team.retry') }}</view>
        </view>
      </view>
      <SettingsSection
        v-if="sharing.available !== false"
        :title="$t('team.usageSharingSectionTitle')"
        :description="$t('team.sharingDesc')"
      >
        <SettingsRow :label="$t('team.sharingTitle')" :hint="sharingHint">
          <AwdSwitch
            :checked="!!sharing.enabled"
            :disabled="busy || sharing.available === false"
            @change="onToggleSharing"
          />
        </SettingsRow>
      </SettingsSection>
    </template>

    <!-- 态 2：已连接、没有团队。
         三条路并排，一条都不藏在二级菜单里（设计 §10.4 第 4 条）：
         创建团队 / 输入邀请码加入 / 别人按手机号邀请我。 -->
    <template v-else-if="!team">
      <!-- C4：空团队页先说清团队是做什么的、怎么邀请同事 -->
      <view class="section-card team-intro">
        <view class="section-header">
          <text class="section-title">{{ $t('team.emptyIntroTitle') }}</text>
          <text class="section-subtitle">{{ $t('team.emptyIntroBody') }}</text>
        </view>
        <view class="section-body">
          <text class="team-intro-step">{{ $t('team.emptyIntroStep1') }}</text>
          <text class="team-intro-step">{{ $t('team.emptyIntroStep2') }}</text>
          <text class="team-intro-step">{{ $t('team.emptyIntroStep3') }}</text>
        </view>
      </view>
      <view class="join-paths">
        <view class="section-card join-card">
          <view class="section-header">
            <text class="section-title">{{ $t('team.createTitle') }}</text>
            <text class="section-subtitle">{{ $t('team.createDesc') }}</text>
          </view>
          <view class="section-body">
            <!-- 输入框必须包在横向的 .team-row 里：.section-body 是竖向 flex，
                 .team-input 的 flex-basis 一旦是长度值就会落到高度上，把输入框
                 撑成一整块（走查 C 第 2 条）。 -->
            <view class="team-row">
              <input
                v-model="newTeamName"
                class="team-input"
                :placeholder="$t('team.teamNamePlaceholder')"
              />
            </view>
            <view class="team-btn primary" :class="{ 'is-busy': busy }" @tap="onCreateTeam">
              {{ $t('team.createButton') }}
            </view>
          </view>
        </view>

        <view class="section-card join-card">
          <view class="section-header">
            <text class="section-title">{{ $t('team.joinTitle') }}</text>
            <text class="section-subtitle">{{ $t('team.joinDesc') }}</text>
          </view>
          <view class="section-body">
            <view class="team-row">
              <input
                v-model="joinCodeInput"
                class="team-input"
                :placeholder="$t('team.joinCodePlaceholder')"
              />
            </view>
            <view class="team-btn primary" :class="{ 'is-busy': busy }" @tap="onJoinTeam">
              {{ $t('team.joinButton') }}
            </view>
          </view>
        </view>

        <view class="section-card join-card">
          <view class="section-header">
            <text class="section-title">{{ $t('team.invitesTitle') }}</text>
          </view>
          <view class="section-body">
            <text v-if="!receivedInvites.length" class="empty-line">{{ $t('team.invitesEmpty') }}</text>
            <view v-for="inv in receivedInvites" :key="inv.id" class="team-list-row">
              <view class="team-list-main">
                <text class="team-list-name">{{ $t('team.inviteFrom', { team: inv.teamName || inv.teamId }) }}</text>
                <!-- 被邀角色与到期时间：接受之前就该看得见自己会以什么身份进去、
                     这条邀请还剩多久。两者都只显示服务端给的值，取不到就明说取不到。 -->
                <text class="team-list-meta">
                  {{ $t('team.inviteRoleAs', { role: roleLabel(inv.role) }) }} · {{ expiryText(inv.expiresAt) }}
                </text>
              </view>
              <view class="team-btn small primary" @tap="onAcceptInvite(inv)">{{ $t('team.acceptInvite') }}</view>
            </view>
          </view>
        </view>
      </view>
    </template>

    <!-- 态 3：有团队 -->
    <template v-else>
      <!-- 数据共享开关 + 立即上报：看板顶部（设计 §10.4 第 6 条）。
           它决定「这个团队有没有数据可看」，压在最底下等于让用户滚过两张空表
           才发现自己一直没开。 -->
      <SettingsSection :title="$t('team.usageSharingSectionTitle')" :description="$t('team.sharingDesc')">
          <SettingsRow :label="$t('team.sharingTitle')" :hint="sharingHint">
            <AwdSwitch
              :checked="!!sharing.enabled"
              :disabled="busy || sharing.available === false"
              @change="onToggleSharing"
            />
          </SettingsRow>
          <!-- 律所级同意（dev-board#1890，功能开关 team.usage.firm-opt-in.enabled）：
               required=false 时整块不渲染。管理者看到开关，其余成员在没开时看到一句说明。 -->
          <SettingsRow
            v-if="firmOptInRequired && canManageWorkloadBoard"
            :label="$t('team.workloadBoardLabel')"
            :hint="$t(firm ? 'team.workloadBoardFirmHint' : 'team.workloadBoardTeamHint')"
          >
            <AwdSwitch :checked="!!sharing.firmOptIn.enabled" :disabled="busy" @change="onToggleWorkloadBoard" />
          </SettingsRow>
          <view v-else-if="firmOptInRequired && !sharing.firmOptIn.enabled" class="team-row">
            <text class="team-footnote">{{ $t('team.workloadBoardOffNote') }}</text>
          </view>
          <SettingsRow :label="$t('team.lastUploadLabel')">
            <view class="awd-set-row-spread">
              <text class="team-footnote">{{ lastUploadValueText }}</text>
              <view class="team-btn" :class="{ 'is-busy': busy }" @tap="onUploadNow">
                {{ $t('team.uploadNow') }}
              </view>
            </view>
          </SettingsRow>
          <!-- 项目名上云前的一次性确认（C4）。待确认时后台上报正卡在这一关上，
               必须给一个看得见的入口——否则用户只会看到看板一直是空的，无从下手。
               决定过之后如实显示当前档位，并留一条「更改」的路：误点一次不该没有回头路。 -->
          <view v-if="projectNamesPending" class="team-row">
            <text class="team-footnote">{{ $t('team.projectNamesPendingDesc') }}</text>
            <view class="team-btn small primary" @tap="onReviewProjectNames">
              {{ $t('team.projectNamesReview') }}
            </view>
          </view>
          <view v-else-if="projectNamesDecided" class="team-row">
            <text class="team-footnote">{{ projectNamesStateText }}</text>
            <text class="link-action" @tap="onReviewProjectNames">{{ $t('team.projectNamesChange') }}</text>
          </view>
      </SettingsSection>

      <view class="section-card">
        <view class="section-header">
          <text class="section-title">{{ headerTitle }}</text>
          <text class="section-subtitle">{{ headerSubtitle }}</text>
          <!-- 范围切换只在入所后出现：没有律所时「全所」不是一个真实存在的视角。
               能不能看全所由官网按角色判，这里只负责把用户选的视角带上去。 -->
          <view v-if="firm" class="team-days-row">
            <text
              class="team-days-btn"
              :class="{ active: scope === 'team' }"
              @tap="setScope('team')"
            >{{ $t('team.scopeTeam') }}</text>
            <text
              class="team-days-btn"
              :class="{ active: scope === 'firm' }"
              @tap="setScope('firm')"
            >{{ $t('team.scopeFirm') }}</text>
          </view>
          <view class="team-days-row">
            <text
              v-for="d in [7, 30, 90]"
              :key="d"
              class="team-days-btn"
              :class="{ active: range === d }"
              @tap="setRange(d)"
            >{{ $t('team.rangeDays', { n: d }) }}</text>
          </view>
        </view>
        <view class="section-body">
          <template v-if="hasSummary">
            <TeamWeekBoard
              v-if="scope === 'team' && range === 7"
              :summary="summary"
              :last-week-members="lastWeekMembers"
              :my-role="myRole"
              :can-edit-title="canManage"
              @edit-title="onEditTitle"
            />
            <view class="stats-tiles">
              <view class="stat-tile">
                <text class="stat-value">{{ kpi.activeMembers || 0 }}</text>
                <text class="stat-caption">{{ $t('team.kpiActiveMembers') }}</text>
                <!-- 「几人里有几人在用」才是管理者真正想看的比例。档位可切
                     7/30/90，所以标题不许写死「本周」。 -->
                <text v-if="activeMembersCaption" class="stat-sub">{{ activeMembersCaption }}</text>
              </view>
              <view class="stat-tile">
                <text class="stat-value">{{ kpi.projectsCreated || 0 }}</text>
                <text class="stat-caption">{{ $t('team.kpiProjectsCreated') }}</text>
              </view>
              <view class="stat-tile">
                <text class="stat-value">{{ kpi.appStarts || 0 }}</text>
                <text class="stat-caption">{{ $t('team.kpiAppStarts') }}</text>
              </view>
              <view class="stat-tile">
                <text class="stat-value">{{ hoursLabel(kpi.activeMinutes) }}</text>
                <text class="stat-caption">{{ $t('team.kpiActiveMinutes') }}</text>
              </view>
              <view class="stat-tile">
                <text class="stat-value">{{ hoursLabel(kpi.savedMinutes) }}</text>
                <text class="stat-caption">{{ $t('team.kpiSavedMinutes') }}</text>
              </view>
            </view>
            <text class="team-footnote">{{ savedFormulaText }}</text>
            <text class="team-footnote">{{ $t('team.hoursBasisNote') }}</text>
          </template>
          <text v-else class="empty-line">{{ $t(workloadBoardVisible ? 'team.emptyData' : 'team.boardOffEmpty') }}</text>
        </view>
      </view>

      <!-- 全所视角下服务端若给了 teams[]，按团队摊开一张表 -->
      <view v-if="scope === 'firm' && firmTeamRows.length" class="section-card">
        <view class="section-header">
          <text class="section-title">{{ $t('team.firmTeamsTableTitle') }}</text>
        </view>
        <view class="section-body">
          <view class="team-table">
            <view class="team-table-head">
              <text class="col col-name">{{ $t('team.colTeam') }}</text>
              <text class="col">{{ $t('team.colTeamMembers') }}</text>
              <text class="col">{{ $t('team.colTeamMinutes') }}</text>
              <text class="col">{{ $t('team.colAiTurns') }}</text>
            </view>
            <view v-for="row in firmTeamRows" :key="row.id || row.name" class="team-table-row">
              <text class="col col-name">
                {{ row.name }}<text v-if="row.isHead" class="head-badge">{{ $t('team.firmHeadBadge') }}</text>
              </text>
              <text class="col">{{ row.memberCount || 0 }}</text>
              <text class="col">{{ hoursLabel(row.activeMinutes) }}</text>
              <text class="col">{{ row.aiTurns || 0 }}</text>
            </view>
          </view>
        </view>
      </view>

      <!-- 律所区：常显（设计 §10.4 第 5 条）。未入所时也要看得见这一层存在，
           否则「多个团队并成一家所」这条能力就没有任何入口。 -->
      <view class="section-card">
        <view class="section-header">
          <text class="section-title">{{ $t('team.firmTitle') }}</text>
          <text class="section-subtitle">{{ firm ? (firm.name || '') : $t('team.firmNoneDesc') }}</text>
        </view>
        <view class="section-body">
          <template v-if="!firm">
            <template v-if="isTeamOwner">
              <text class="sub-title">{{ $t('team.createFirmTitle') }}</text>
              <view class="team-row">
                <input
                  v-model="newFirmName"
                  class="team-input"
                  :placeholder="$t('team.firmNamePlaceholder')"
                />
                <view class="team-btn primary" :class="{ 'is-busy': busy }" @tap="onCreateFirm">
                  {{ $t('team.createFirmButton') }}
                </view>
              </view>
              <text class="sub-title">{{ $t('team.joinFirmTitle') }}</text>
              <view class="team-row">
                <input
                  v-model="firmCodeInput"
                  class="team-input"
                  :placeholder="$t('team.firmCodePlaceholder')"
                />
                <view class="team-btn" :class="{ 'is-busy': busy }" @tap="onJoinFirm">
                  {{ $t('team.joinFirmButton') }}
                </view>
              </view>
            </template>
            <!-- 不是负责人的人也要知道这一层存在、以及为什么自己点不了 -->
            <text v-else class="empty-line">{{ $t('team.firmOwnerOnly') }}</text>
          </template>

          <template v-else>
            <view v-if="canManageFirm" class="team-row">
              <input
                v-model="firmRenameDraft"
                class="team-input"
                :placeholder="$t('team.firmNameLabel')"
              />
              <view class="team-btn" :class="{ 'is-busy': busy }" @tap="onRenameFirm">
                {{ $t('team.saveFirmName') }}
              </view>
            </view>

            <view v-if="canManageFirm" class="code-row">
              <view class="code-main">
                <text class="code-label">{{ $t('team.firmJoinCodeTitle') }}</text>
                <text class="code-value">{{ firm.joinCode || '—' }}</text>
                <text class="code-desc">{{ $t('team.firmJoinCodeDesc') }}</text>
              </view>
              <!-- 契约里两个 joinCode 都是「按角色缺字段」而不是给 null：没这个字段
                   就别渲染一对点下去必然失败的按钮（走查 C 第 1 条） -->
              <view v-if="firm.joinCode" class="code-actions">
                <view class="team-btn small" @tap="onCopyCode(firm.joinCode)">{{ $t('team.copyCode') }}</view>
                <view class="team-btn small" :class="{ 'is-busy': busy }" @tap="onResetFirmCode">
                  {{ $t('team.resetCode') }}
                </view>
              </view>
            </view>

            <FirmOwnerlessProjects v-if="canManageFirm" />

            <text class="sub-title">{{ $t('team.firmTeamsTitle') }}</text>
            <view v-for="t in firmTeams" :key="t.id" class="team-list-row">
              <view class="team-list-main">
                <text class="team-list-name">
                  {{ t.name }}<text v-if="t.isHead" class="head-badge">{{ $t('team.firmHeadBadge') }}</text>
                </text>
              </view>
              <text class="team-list-count">{{ t.memberCount || 0 }}</text>
              <!-- 动作位恒占宽：总部那行没有「移出律所」，不占位的话它的人数会甩到
                   行尾，整列数字对不齐（走查 C 第 7 条）。
                   总部团队自己不可移出（官网也会拒）。 -->
              <view class="team-list-tail">
                <text
                  v-if="canManageFirm && !t.isHead"
                  class="link-action danger"
                  @tap="onRemoveFirmTeam(t)"
                >{{ $t('team.removeFirmTeam') }}</text>
              </view>
            </view>

            <!-- 子团队负责人的退出口。必须与上面的团队列表断开：贴着列表尾巴时
                 它读起来像「第五个团队」那一行（走查 C 第 8 条）。 -->
            <view v-if="canLeaveFirm" class="firm-leave-row">
              <view class="team-btn small danger" @tap="onLeaveFirm">{{ $t('team.leaveFirm') }}</view>
            </view>

            <!-- 切换律所：本团队退出当前律所 + 用律所码并入另一家，两步非原子。
                 总部团队不能退出律所；非负责人无权操作——都直接说明原因。 -->
            <text class="sub-title">{{ $t('team.switchFirmTitle') }}</text>
            <view v-if="canLeaveFirm" class="team-row">
              <input
                v-model="switchFirmCode"
                class="team-input"
                :placeholder="$t('team.firmCodePlaceholder')"
              />
              <view class="team-btn" :class="{ 'is-busy': busy }" @tap="onSwitchFirm">
                {{ $t('team.switchFirmButton') }}
              </view>
            </view>
            <text v-else-if="firm.isHead" class="empty-line">{{ $t('team.switchFirmHeadBlocked') }}</text>
            <text v-else class="empty-line">{{ $t('team.firmOwnerOnly') }}</text>
          </template>
        </view>
      </view>

      <!-- 成员 -->
      <view class="section-card">
        <view class="section-header">
          <text class="section-title">{{ $t('team.membersTitle') }}</text>
        </view>
        <view class="section-body">
          <!-- 团队邀请码摆在成员区顶部（设计 §10.2）：邀请人的第一动作就是把码发出去。
               只对 OWNER/ADMIN 显示——码等于一张入场券。 -->
          <view v-if="canManage" class="code-row">
            <view class="code-main">
              <text class="code-label">{{ $t('team.joinCodeTitle') }}</text>
              <text class="code-value">{{ joinCode || '—' }}</text>
              <text class="code-desc">{{ $t('team.joinCodeDesc') }}</text>
            </view>
            <!-- 官网把团队邀请码放在 GET /api/account/team 的**顶层**，不在 team 对象里，
                 且 MEMBER 时是「缺这个字段」而不是给 null。所以这里读 this.joinCode，
                 并且只有拿到非空字符串才渲染复制/重置（走查 C 第 1 条）。 -->
            <view v-if="joinCode" class="code-actions">
              <view class="team-btn small" @tap="onCopyCode(joinCode)">{{ $t('team.copyCode') }}</view>
              <view class="team-btn small" :class="{ 'is-busy': busy }" @tap="onResetJoinCode">
                {{ $t('team.resetCode') }}
              </view>
            </view>
          </view>
          <text v-else class="empty-line">{{ $t('team.codeHidden') }}</text>

          <text v-if="!members.length" class="empty-line">{{ $t('team.membersEmpty') }}</text>
          <view v-else class="team-table">
            <view class="team-table-head">
              <text class="col col-name">{{ $t('team.colMember') }}</text>
              <text class="col">{{ $t('team.colRole') }}</text>
              <template v-if="workloadBoardVisible">
                <text class="col">{{ $t('team.colActiveDays') }}</text>
                <text class="col">{{ $t('team.colMinutes') }}</text>
                <text class="col">{{ $t('team.colAiTurns') }}</text>
                <text class="col">{{ $t('team.colLastActive') }}</text>
              </template>
              <text v-if="canManage" class="col col-actions"></text>
            </view>
            <view v-for="m in members" :key="m.accountId" class="team-table-row">
              <text class="col col-name">{{ m.displayName || m.accountId }}</text>
              <text class="col">{{ roleLabel(m.role) }}<text v-if="m.title"> · {{ m.title }}</text></text>
              <template v-if="workloadBoardVisible">
                <text class="col">{{ m.activeDays || 0 }}</text>
                <text class="col">{{ hoursLabel(m.activeMinutes) }}</text>
                <text class="col">{{ m.aiTurns || 0 }}</text>
                <text class="col">{{ m.lastActiveDate || '-' }}</text>
              </template>
              <!-- OWNER 改不了也踢不掉，自己退出走底部单独的「退出团队」。这两行不给动作：
                   给了就是摆两个点下去必然被官网拒掉的按钮（走查 C 第 3 条）。 -->
              <view v-if="canManage" class="col col-actions">
                <template v-if="canActOn(m)">
                  <text class="link-action" @tap="onChangeRole(m)">{{ $t('team.changeRole') }}</text>
                  <text class="link-action danger" @tap="onRemoveMember(m)">{{ $t('team.removeMember') }}</text>
                </template>
              </view>
            </view>
          </view>
        </view>
      </view>

      <!-- 项目（看板未开启时隐藏空项目卡，dev-board#1890 小问题 1） -->
      <view v-if="workloadBoardVisible" class="section-card">
        <view class="section-header">
          <text class="section-title">{{ $t('team.projectsTitle') }}</text>
          <text class="section-subtitle">{{ $t('team.projectsNote') }}</text>
        </view>
        <view class="section-body">
          <text v-if="!projects.length" class="empty-line">{{ $t('team.projectsEmpty') }}</text>
          <view v-else class="team-table">
            <view class="team-table-head">
              <text class="col col-name">{{ $t('team.colProject') }}</text>
              <text class="col">{{ $t('team.colMinutes') }}</text>
              <text class="col">{{ $t('team.colProjectMembers') }}</text>
              <text class="col">{{ $t('team.colAiTurns') }}</text>
              <text v-if="canManage" class="col col-actions"></text>
            </view>
            <view v-for="p in projects" :key="p.projectKey" class="team-table-row">
              <text class="col col-name">{{ p.label || p.projectKey }}</text>
              <text class="col">{{ hoursLabel(p.minutes) }}</text>
              <text class="col">{{ p.members || 0 }}</text>
              <text class="col">{{ p.aiTurns || 0 }}</text>
              <view v-if="canManage" class="col col-actions">
                <!-- 已经有别名时说「改别名」：这时点下去是改，不是起 -->
                <text class="link-action" @tap="onSetAlias(p)">
                  {{ p.label ? $t('team.renameAlias') : $t('team.setAlias') }}
                </text>
              </view>
            </view>
          </view>
        </view>
      </view>

      <!-- 管理区：仅 OWNER/ADMIN -->
      <view v-if="canManage" class="section-card">
        <view class="section-header">
          <text class="section-title">{{ $t('team.manageTitle') }}</text>
        </view>
        <view class="section-body">
          <text class="sub-title">{{ $t('team.inviteTitle') }}</text>
          <view class="team-row">
            <input
              v-model="invitePhone"
              class="team-input"
              :placeholder="$t('team.invitePhonePlaceholder')"
            />
            <AwdSelect
              class="team-select"
              :range="inviteRoleLabels"
              :value="inviteRoleIndex"
              @change="onInviteRolePick"
            />
            <view class="team-btn primary" :class="{ 'is-busy': busy }" @tap="onInvite">
              {{ $t('team.inviteButton') }}
            </view>
          </view>

          <text class="sub-title">{{ $t('team.pendingInvitesTitle') }}</text>
          <text v-if="!pendingInvites.length" class="empty-line">{{ $t('team.pendingInvitesEmpty') }}</text>
          <view v-for="inv in pendingInvites" :key="inv.id" class="team-list-row">
            <view class="team-list-main">
              <text class="team-list-name">{{ inv.phone }}</text>
              <text class="team-list-meta">{{ expiryText(inv.expiresAt) }}</text>
            </view>
            <text class="team-list-count">{{ roleLabel(inv.role) }}</text>
            <!-- 撤销与角色标签之间留够距离：挨在一起时误点的是不可撤销的动作 -->
            <text class="link-action danger team-list-action" @tap="onRevokeInvite(inv)">
              {{ $t('team.revokeInvite') }}
            </text>
          </view>

          <text class="sub-title">{{ $t('team.settingsTitle') }}</text>
          <view class="team-row">
            <input v-model="renameDraft" class="team-input" :placeholder="$t('team.renameLabel')" />
            <view class="team-btn" :class="{ 'is-busy': busy }" @tap="onRename">{{ $t('team.saveName') }}</view>
          </view>
          <view class="switch-row">
            <view class="switch-info">
              <text class="switch-name">{{ $t('team.shareProjectNamesLabel') }}</text>
              <text class="switch-desc">{{ $t('team.shareProjectNamesDesc') }}</text>
            </view>
            <AwdSwitch
              :checked="!!team.shareProjectNames"
              :disabled="busy"
              @change="onToggleShareNames"
            />
          </view>
        </view>
      </view>

      <!-- 切换团队：官网一人一队，切换 = 退出当前团队 + 用邀请码加入新团队，两步非原子。
           负责人不能退出，因此也不能切换——直接说清楚，不给一个必然被拒的按钮。 -->
      <view class="section-card">
        <view class="section-header">
          <text class="section-title">{{ $t('team.switchTeamTitle') }}</text>
          <text class="section-subtitle">{{ $t('team.switchTeamDesc', { team: team.name || '' }) }}</text>
        </view>
        <view class="section-body">
          <template v-if="canLeave">
            <view class="team-row">
              <input
                v-model="switchTeamCode"
                class="team-input"
                :placeholder="$t('team.joinCodePlaceholder')"
              />
              <view class="team-btn" :class="{ 'is-busy': busy }" @tap="onSwitchTeam">
                {{ $t('team.switchTeamButton') }}
              </view>
            </view>
          </template>
          <text v-else class="empty-line">{{ $t('team.switchTeamOwnerBlocked') }}</text>
        </view>
      </view>

      <view v-if="canLeave" class="section-card">
        <view class="section-body">
          <text class="link-action danger" @tap="onLeaveTeam">{{ $t('team.leaveTeam') }}</text>
        </view>
      </view>
    </template>
    <TeamNewCodesDialog v-if="newCodes" v-bind="newCodes" @copy="onCopyCode" @close="newCodes = null" />
  </view>
</template>

<script>
import { formatCnyCompact } from '@/utils/cnyAmount'
import { demoDataToolsVisible } from '@/utils/demoData.js'
import { formatDateTime } from '@/utils/projectHomeFormat.js'
import AwdSwitch from '@/components/AwdSwitch.vue'
import AwdSelect from '@/components/AwdSelect.vue'
import SettingsSection from '@/components/settings/SettingsSection.vue'
import SettingsRow from '@/components/settings/SettingsRow.vue'
import TeamWeekBoard from './TeamWeekBoard.vue'
import FirmOwnerlessProjects from './FirmOwnerlessProjects.vue'
import TeamNewCodesDialog from './TeamNewCodesDialog.vue'
import { boardWeek } from '@/utils/teamWeek.js'
import {
  getAccountStatus,
  getTeam, createTeam, updateTeam,
  createTeamInvite, revokeTeamInvite, acceptTeamInvite,
  updateTeamMemberRole, updateTeamMemberTitle, removeTeamMember,
  getTeamSummary, setTeamProjectAlias,
  getTeamUsageSharing, setTeamUsageSharing, uploadTeamUsageNow,
  getTeamProjectNameNotice, setTeamProjectNameConsent,
  joinTeam, regenerateTeamJoinCode,
  createFirm, joinFirm, updateFirm, updateFirmWorkloadBoard, regenerateFirmJoinCode, removeFirmTeam,
  getLawFirmOverview,
  requestLawFirmAction,
  ensureLawFirmPlugin,
} from '@/services/api.js'
import { requireAccount, ACCOUNT_CHANGED_EVENT } from '@/utils/requireAccount.js'
import { notifyOrgChanged } from '@/utils/orgContext.js'
// C3：团队面板开着时轻量刷新成员与邀请的间隔
const TEAM_REFRESH_MS = 20000

const ROLE_KEYS = ['ADMIN', 'MEMBER']

export default {
  name: 'TeamPanel',
  components: { AwdSwitch, AwdSelect, SettingsSection, SettingsRow, TeamWeekBoard, FirmOwnerlessProjects, TeamNewCodesDialog },
  emits: ['go-account'],
  data() {
    return {
      connected: false,
      loadError: false,
      busy: false,
      team: null,
      myRole: '',
      // 官网 /api/account/team 若下发 myAccountId 才给「退出团队」入口。
      // 契约 §6 只写了 {team, myRole, members[], pendingInvites[]}，没有这个字段——
      // 拿不到就不显示这个动作，**绝不自己编一个 'me' 之类的 id 去打 DELETE**：
      // 猜错的后果是把别人踢出团队。
      myAccountId: '',
      // 团队邀请码。官网把它放在 GET /api/account/team 的顶层（不在 team 里），
      // 且只发给本队 OWNER/ADMIN——MEMBER 那边是**缺字段**，不是 null。
      // 空串 = 没拿到，界面据此不渲染复制/重置。
      joinCode: '',
      // 移除或降级之后服务端换掉的邀请码（TeamNewCodesDialog 的 props）；null = 不显示
      newCodes: null,
      members: [],
      pendingInvites: [],
      receivedInvites: [],
      // 律所（设计 §10.1）。null = 本团队没有并入任何律所——这一层仍要在界面上
      // 看得见，只是给的是「创建 / 并入」两个入口而不是看板
      firm: null,
      summary: null,
      range: 7,
      // 周一看板改看上周一至周五（utils/teamWeek.js boardWeek），7 天档够不着上周一，另取 30 天档的成员日数据
      lastWeekMembers: null,
      // 看板视角。入所之后才有「全所」这回事；能不能看由官网按角色判
      scope: 'team',
      // available 初值刻意是 undefined 而不是 true/false：还没问过后端时既不该
      // 把开关点亮，也不该显示「不可用」的说明
      sharing: { enabled: false, lastUploadAt: '', available: undefined },
      // 项目名上云前的一次性确认（C4）。三个初值都必须是 false——预设为已同意在个保法下无效。
      // pending=true 表示后台上报此刻正卡在这一关上
      projectNames: { decided: false, granted: false, pending: false },
      newTeamName: '',
      joinCodeInput: '',
      newFirmName: '',
      firmCodeInput: '',
      firmRenameDraft: '',
      invitePhone: '',
      inviteRoleIndex: 1,
      renameDraft: '',
      lawfirmBusy: false,
      lawfirmOverview: null,
      lawfirmDimension: 'departments',
      // 切换团队 / 律所用的邀请码输入，与「无团队时加入」那个输入框分开，避免串值
      switchTeamCode: '',
      switchFirmCode: '',
    }
  },
  computed: {
    /** X12：演示数据按钮只在开发版或开发者本机显式打开时出现 */
    showLawfirmDashboard() {
      if (this.team || this.firm || this.demoDataTools) return true
      const k = this.lawfirmKpis || {}
      return Number(k.activeMatters) > 0 || Number(k.pendingClearances) > 0
    },
    demoDataTools() {
      return typeof demoDataToolsVisible === 'function' && demoDataToolsVisible()
    },
    lawfirmDimTabs() {
      return [
        { key: 'departments', label: this.$t('team.lawfirmDimDepartments') },
        { key: 'teamLeads', label: this.$t('team.lawfirmDimTeamLeads') },
        { key: 'units', label: this.$t('team.lawfirmDimUnits') },
      ]
    },
    lawfirmKpis() {
      const ov = this.lawfirmOverview || {}
      const d = ov.kpi || ov.kpis || (ov.dashboard && (ov.dashboard.kpi || ov.dashboard.kpis)) || ov.dashboard || {}
      const matters = Array.isArray(ov.intakes) ? ov.intakes : (Array.isArray(ov.matters) ? ov.matters : [])
      const clearances = Array.isArray(ov.clearances) ? ov.clearances : []
      const activeMatters = d.activeMatterCount ?? d.activeCases ?? d.activeMatters ?? matters.length
      const pendingClearances = d.pendingClearances ?? clearances.filter((c) => c.decision === 'PENDING' || c.status === 'PENDING').length
      const contractedCents = d.totalContractedCents ?? d.contractedCents
      const billedCents = d.totalBilledCents ?? d.billedCents
      const collectedCents = d.totalCollectedCents ?? d.collectedCents
      const totalContractedWan = d.totalContractedWan ?? (contractedCents != null ? (Number(contractedCents) / 1000000).toFixed(2) : '0.00')
      const totalBilledWan = d.totalBilledWan ?? (billedCents != null ? (Number(billedCents) / 1000000).toFixed(2) : '0.00')
      const totalCollectedWan = d.totalCollectedWan ?? (collectedCents != null ? (Number(collectedCents) / 1000000).toFixed(2) : '0.00')
      const rawRate = d.collectionRatePercent ?? d.billedCollectionRatePercent ?? d.collectionRate ?? 0
      const collectionRate = typeof rawRate === 'string' && rawRate.includes('%') ? rawRate : `${rawRate}%`
      return {
        activeMatters,
        pendingClearances,
        totalContractedText: formatCnyCompact(Number(totalContractedWan) * 10000, 'team.lawfirmWanSuffix'),
        totalBilledText: formatCnyCompact(Number(totalBilledWan) * 10000, 'team.lawfirmWanSuffix'),
        totalCollectedText: formatCnyCompact(Number(totalCollectedWan) * 10000, 'team.lawfirmWanSuffix'),
        collectionRate,
      }
    },
    lawfirmActiveRows() {
      const ov = this.lawfirmOverview || {}
      const d = ov.dashboard || {}
      const list = d[this.lawfirmDimension] || ov[this.lawfirmDimension]
      return Array.isArray(list) ? list : []
    },
    canManage() {
      return this.myRole === 'OWNER' || this.myRole === 'ADMIN'
    },
    // 创建律所 / 并入律所都要求团队 OWNER（设计 §10.2）
    isTeamOwner() {
      return this.myRole === 'OWNER'
    },
    // 律所管理者 = 总部团队的 OWNER/ADMIN。isHead 由服务端下发，
    // 不拿 firm.headTeamId === team.id 自己推——两个字段哪个缺了都会推错
    canManageFirm() {
      return !!(this.firm && this.firm.isHead) && this.canManage
    },
    // 子团队负责人可以带着团队退出律所；总部团队不可退出（官网也会拒）
    canLeaveFirm() {
      return !!this.firm && !this.firm.isHead && this.isTeamOwner && !!this.team
    },
    firmTeams() {
      return (this.firm && Array.isArray(this.firm.teams) ? this.firm.teams : [])
    },
    // 全所视角下服务端按团队摊开的合计。没有就不渲染那张表，不拿 firm.teams 顶
    // ——那份只有名册没有统计数字。
    firmTeamRows() {
      return (this.workloadBoardVisible && this.summary && Array.isArray(this.summary.teams) ? this.summary.teams : [])
    },
    // 全所视角下这张卡统计的是整个律所，标题就该是律所名——挂着本团队的名字
    // 会让人把全所的数字当成本队的（走查 C 第 6 条）
    headerTitle() {
      if (this.scope === 'firm' && this.firm) return this.firm.name || this.$t('team.firmTitle')
      return (this.team && this.team.name) || this.$t('team.kpiTitle')
    },
    headerSubtitle() {
      if (this.scope === 'firm' && this.firm) {
        // 团队数只取服务端给的名册长度；取不到就只说「全所」，不编一个数字
        const n = this.firmTeams.length
        return n ? this.$t('team.firmScopeSubtitle', { n }) : this.$t('team.scopeFirm')
      }
      if (this.firm && this.firm.name) return `${this.$t('team.kpiTitle')} · ${this.firm.name}`
      return this.$t('team.kpiTitle')
    },
    // 「6 / 9 人」。总人数取不到时不显示这一行，不拿活跃数顶成分母
    activeMembersCaption() {
      const k = this.kpi
      if (typeof k.memberCount !== 'number') return ''
      return this.$t('team.kpiActiveMembersCaption', {
        active: k.activeMembers || 0,
        total: k.memberCount,
      })
    },
    // OWNER 不能退出团队（退了就没人管了），界面上直接不给这个动作
    canLeave() {
      // OWNER 不能退出（退了就没人管了）；没有 myAccountId 时也不给，见 data 里的注释
      return !!this.team && this.myRole !== 'OWNER' && !!this.myAccountId
    },
    hasSummary() {
      return this.workloadBoardVisible && !!(this.summary && this.summary.kpi)
    },
    kpi() {
      return (this.summary && this.summary.kpi) || {}
    },
    projects() {
      return (this.workloadBoardVisible && this.summary && this.summary.projects) || []
    },
    inviteRoleLabels() {
      return ROLE_KEYS.map((r) => this.roleLabel(r))
    },
    savedFormulaText() {
      const f = this.summary && this.summary.savedMinutesFormula
      if (!f || typeof f.perAgentEdit !== 'number' || typeof f.perAiTurn !== 'number') {
        return this.$t('team.savedFormulaUnknown')
      }
      return this.$t('team.savedFormula', { perAgentEdit: f.perAgentEdit, perAiTurn: f.perAiTurn })
    },
    // dev-board#892：「上次上报」行拆成 label + 值两半，值这里只要时间本身
    // （或「尚未上报过」），「上次上报」四个字已经在 SettingsRow 的 label 里说过一遍
    lastUploadValueText() {
      const at = this.sharing.lastUploadAt
      if (!at) return this.$t('team.lastUploadNever')
      return String(at).replace('T', ' ').slice(0, 16)
    },
    // 开关行的说明。不可用时说明原因，其余时候说这个开关到底会做什么——
    // 绝不把上面那行标题原样再念一遍
    firmOptInRequired() {
      return !!(this.sharing.firmOptIn && this.sharing.firmOptIn.required)
    },
    workloadBoardVisible() {
      return !this.firmOptInRequired || !!this.sharing.firmOptIn.enabled
    },
    // 入所看总部管理者，未入所看本团队管理者。只决定显不显示开关，真正的闸在官网
    canManageWorkloadBoard() {
      return this.firm ? this.canManageFirm : this.canManage
    },
    sharingHint() {
      if (this.sharing.available === false) return this.$t('team.sharingDesktopOnly')
      return this.$t('team.sharingSwitchDesc')
    },
    projectNamesPending() {
      return !!this.projectNames.pending
    },
    projectNamesDecided() {
      return !!this.projectNames.decided
    },
    // 决定过之后如实显示当前档位。没决定过时不显示——「没决定」不是一种档位
    projectNamesStateText() {
      if (!this.projectNames.decided) return ''
      return this.projectNames.granted ? this.$t('team.projectNamesOn') : this.$t('team.projectNamesOff')
    },
  },
  mounted() {
    this.reload()
    this.loadLawFirmDashboard()
    // 在别处登录 / 退出登录之后（登录弹层、顶栏退出），团队态跟着刷新
    uni.$on(ACCOUNT_CHANGED_EVENT, this.reload)
    // C3：同事在另一台电脑上接受了邀请，开着的面板要自己看见——回到窗口时刷一次，
    // 开着时每 20 秒轻量刷新成员与邀请（不动输入中的草稿，失败静默）
    this._teamRefreshOnFocus = () => { if (typeof document === 'undefined' || !document.hidden) this.refreshMembership() }
    if (typeof window !== 'undefined') window.addEventListener('focus', this._teamRefreshOnFocus)
    if (typeof document !== 'undefined') document.addEventListener('visibilitychange', this._teamRefreshOnFocus)
    this._teamRefreshTimer = setInterval(() => {
      if (typeof document !== 'undefined' && document.hidden) return
      this.refreshMembership()
    }, TEAM_REFRESH_MS)
  },
  beforeUnmount() {
    uni.$off(ACCOUNT_CHANGED_EVENT, this.reload)
    if (typeof window !== 'undefined') window.removeEventListener('focus', this._teamRefreshOnFocus)
    if (typeof document !== 'undefined') document.removeEventListener('visibilitychange', this._teamRefreshOnFocus)
    clearInterval(this._teamRefreshTimer)
  },
  methods: {
    unwrapLawFirmData(res) {
      if (!res) return null
      if (res.data && typeof res.data === 'object' && ('intakes' in res.data || 'matters' in res.data || 'dashboard' in res.data || 'overview' in res.data || 'kpi' in res.data)) {
        return res.data
      }
      return res
    },
    formatLawFirmWan(cents, wan) {
      if (wan != null && wan !== '') return formatCnyCompact(Number(wan) * 10000, 'team.lawfirmWanSuffix')
      const c = Number(cents || 0)
      return formatCnyCompact(c / 100, 'team.lawfirmWanSuffix')
    },
    formatLawFirmRate(rate) {
      if (rate == null || rate === '') return '-'
      return typeof rate === 'number' ? `${rate}%` : String(rate)
    },
    async loadLawFirmDashboard() {
      try {
        const res = await getLawFirmOverview()
        const data = this.unwrapLawFirmData(res)
        if (data) {
          this.lawfirmOverview = data.overview || data
        }
      } catch (e) {
        // 本机尚未初始化插件时不阻塞原团队面板
      }
    },
    async onSeedLawFirmDemo() {
      this.lawfirmBusy = true
      try {
        const res = await requestLawFirmAction('seedDemoData', {})
        const data = this.unwrapLawFirmData(res)
        if (data && (data.overview || data.intakes || data.dashboard)) this.lawfirmOverview = data.overview || data
        else await this.loadLawFirmDashboard()
        this.toast(this.$t('account.caseDemoSeededToast'))
      } catch (e) {
        this.toast(e?.message || this.$t('team.lawfirmActionFailedToast'))
      } finally {
        this.lawfirmBusy = false
      }
    },
    async onOpenLawFirmPlugin(tab = 'dashboard') {
      this.lawfirmBusy = true
      try {
        await ensureLawFirmPlugin()
        uni.$emit('awd:market-changed')
        uni.$emit('awd:open-lawfirm-plugin', { tab })
        this.toast(this.$t('account.casePluginOpenedToast'))
      } catch (e) {
        this.toast(e?.message || this.$t('team.lawfirmOpenWorkbenchFailedToast'))
      } finally {
        this.lawfirmBusy = false
      }
    },
    hoursLabel(minutes) {
      const n = Number(minutes || 0)
      return this.$t('team.hours', { hours: (n / 60).toFixed(1) })
    },
    // 能不能对这一行动手。OWNER 不可改不可踢（契约 403），自己退出走「退出团队」。
    // 这只决定显不显示按钮，真正的闸门在官网。
    canActOn(member) {
      if (!this.canManage) return false
      if (member.role === 'OWNER') return false
      return !(this.myAccountId && member.accountId === this.myAccountId)
    },
    roleLabel(role) {
      if (role === 'OWNER') return this.$t('team.roleOwner')
      if (role === 'ADMIN') return this.$t('team.roleAdmin')
      return this.$t('team.roleMember')
    },
    // 邀请到期时间。服务端没给就明说「以官网为准」，绝不自己按「7 天」算一个
    // 日期出来——那个数字看起来精确，但只要官网改了有效期就在骗人
    expiryText(raw) {
      if (!raw) return this.$t('team.inviteExpiresUnknown')
      // C2：官网给的是 UTC。原来把原串截成「2026-12-03 01:49」直接显示，北京时间的律师会读早 8 小时。
      // 不带时区标记的串按 UTC 解析，再按本机时区显示日期和时间；解析不了才退回原串。
      const text = String(raw)
      const iso = /T\d{2}:\d{2}(:\d{2}(\.\d+)?)?$/.test(text) ? text + 'Z' : text
      const local = formatDateTime(iso)
      return this.$t('team.inviteExpires', { date: local || text.replace('T', ' ').slice(0, 16) })
    },
    toast(title) {
      uni.showToast({ title, icon: 'none' })
    },
    // C3：后台轻量刷新——只更新团队、成员、邀请与律所，不碰改名草稿、不报错（下次再试）
    async refreshMembership() {
      if (!this.connected || this._refreshing) return
      this._refreshing = true
      try {
        const data = await getTeam()
        const hadTeam = !!this.team
        const boardWasEnabled = this.team && this.team.workloadBoardEnabled === true
        this.team = (data && data.team) || null
        this.members = (data && data.members) || []
        this.pendingInvites = (data && data.pendingInvites) || []
        this.receivedInvites = (data && data.invites) || []
        this.firm = (data && data.firm) || null
        if (typeof (data && data.myRole) === 'string') this.myRole = data.myRole
        // 管理者可能在另一台电脑关了看板；清掉旧数字，不等用户重进面板。
        if (boardWasEnabled !== (this.team && this.team.workloadBoardEnabled === true)) {
          this.summary = null
          this.lastWeekMembers = null
          await this.loadSharing()
          if (hadTeam && this.team && (!this.firmOptInRequired || this.sharing.firmOptIn.enabled)) await this.loadSummary()
        }
        if (!hadTeam && this.team) { this.renameDraft = this.team.name || ''; await this.loadSummary() }
      } catch (e) { /* keep what is shown */ }
      finally { this._refreshing = false }
    },
    async reload() {
      this.loadError = false
      try {
        const status = await getAccountStatus()
        this.connected = !!(status && status.connected)
      } catch (e) {
        this.connected = false
        return
      }
      if (!this.connected) return
      try {
        const data = await getTeam()
        this.team = (data && data.team) || null
        this.myRole = (data && data.myRole) || ''
        this.myAccountId = (data && data.myAccountId) || ''
        // 缺字段/null 一律归成空串，界面只认「非空字符串才渲染复制与重置」
        this.joinCode = typeof (data && data.joinCode) === 'string' ? data.joinCode : ''
        this.members = (data && data.members) || []
        this.pendingInvites = (data && data.pendingInvites) || []
        this.receivedInvites = (data && data.invites) || []
        this.firm = (data && data.firm) || null
        this.renameDraft = this.team ? this.team.name || '' : ''
        this.firmRenameDraft = this.firm ? this.firm.name || '' : ''
        // 退出律所之后「全所」这个视角就不存在了，停在它上面会一直打一个必然被拒的请求
        if (!this.firm) this.scope = 'team'
      } catch (e) {
        this.loadError = true
        // 断网或官网不可达时仍读本机共享状态，确保成员随时能关掉本机共享开关（dev-board#1890 小问题 4）
        await this.loadSharing()
        return
      }
      await this.loadSharing()
      if (this.team) await this.loadSummary()
    },
    async loadSharing() {
      try {
        const s = await getTeamUsageSharing()
        this.sharing = {
          enabled: !!(s && s.enabled),
          lastUploadAt: (s && s.lastUploadAt) || '',
          available: s ? s.available : undefined,
          // 缺字段按「不需要律所同意 / 没开」：旧后端不下发它
          firmOptIn: {
            required: !!(s && s.firmOptIn && s.firmOptIn.required),
            enabled: !!(s && s.firmOptIn && s.firmOptIn.enabled),
          },
        }
        if (!this.workloadBoardVisible) {
          this.summary = null
          this.lastWeekMembers = null
        }
        // 缺字段一律按「没决定过」，绝不回落成已同意
        const notice = (s && s.projectNames) || {}
        this.projectNames = {
          decided: !!notice.decided,
          granted: !!notice.granted,
          pending: !!notice.pending,
        }
      } catch (e) {
        // 开关读不到不该让整个面板报错：其余部分照常可用
      }
    },
    async loadSummary() {
      this.lastWeekMembers = null
      if (this.firmOptInRequired && !this.sharing.firmOptIn.enabled) {
        this.summary = null
        return
      }
      try {
        const data = await getTeamSummary(this.range, this.scope)
        if (this.firmOptInRequired && !this.sharing.firmOptIn.enabled) return
        this.summary = data || null
        // summary 的成员行带统计数字，比 /team 那份更完整；有就用它
        if (data && Array.isArray(data.members) && data.members.length) {
          // openInvites 只有 /team 下发，换成统计那份时要带过来，否则移除前的提示会漏掉
          const openInvites = new Map(this.members.map((m) => [m.accountId, m.openInvites]))
          this.members = data.members.map((m) => (openInvites.get(m.accountId) ? { ...m, openInvites: openInvites.get(m.accountId) } : m))
        }
      } catch (e) {
        this.summary = null
      }
      this.lastWeekMembers = null
      if (this.scope === 'team' && this.range === 7 && boardWeek(new Date()).lastWeek) this.loadLastWeekMembers()
    },
    async loadLastWeekMembers() {
      try {
        const data = await getTeamSummary(30, 'team')
        if (this.firmOptInRequired && !this.sharing.firmOptIn.enabled) return
        this.lastWeekMembers = data && Array.isArray(data.members) ? data.members : null
      } catch (e) {
        // 取不到就退回 7 天档那份：上周一那格会是空的，但看板照常可用
        this.lastWeekMembers = null
      }
    },
    setRange(days) {
      if (this.range === days) return
      this.range = days
      this.loadSummary()
    },
    setScope(next) {
      if (this.scope === next) return
      this.scope = next
      this.loadSummary()
    },
    async run(fn) {
      if (this.busy) return
      this.busy = true
      try {
        await fn()
      } catch (e) {
        const message = (e && e.message) || ''
        // 官网的业务拒绝（如未绑手机号的 phone_required，dev-board#496 裁决 4）由本地后端
        // AccountService.rejectedMessage 翻成人话再带回；这里只兜「message 为空」。
        this.toast(message || this.$t('team.loadFailed'))
      } finally {
        this.busy = false
      }
    },
    onGoAccount() {
      this.$emit('go-account')
    },
    async onLogin() {
      const ok = await requireAccount({ reason: 'team' })
      if (ok) await this.reload()
    },
    onCreateTeam() {
      const name = (this.newTeamName || '').trim()
      if (!name) {
        this.toast(this.$t('team.createFailedEmpty'))
        return
      }
      this.run(async () => {
        await createTeam(name)
        this.newTeamName = ''
        await this.afterOrgChange('createTeam')
      })
    },
    onJoinTeam() {
      const code = (this.joinCodeInput || '').trim()
      if (!code) {
        this.toast(this.$t('team.joinCodeEmpty'))
        return
      }
      this.run(async () => {
        await joinTeam(code)
        this.joinCodeInput = ''
        await this.afterOrgChange('joinTeam')
      })
    },
    onAcceptInvite(invite) {
      this.run(async () => {
        await acceptTeamInvite(invite.id)
        await this.afterOrgChange('acceptTeamInvite')
      })
    },
    // ---- 邀请码：复制 / 重置 ----
    onCopyCode(code) {
      const value = (code || '').trim()
      if (!value) {
        this.toast(this.$t('team.copyFailed'))
        return
      }
      uni.setClipboardData({
        data: value,
        success: () => this.toast(this.$t('team.codeCopied')),
        fail: () => this.toast(this.$t('team.copyFailed')),
      })
    },
    onResetJoinCode() {
      uni.showModal({
        title: this.$t('team.resetCode'),
        content: this.$t('team.confirmResetCode'),
        success: (res) => {
          if (!res.confirm) return
          this.run(async () => {
            await regenerateTeamJoinCode()
            await this.reload()
          })
        },
      })
    },
    // ---- 律所 ----
    onCreateFirm() {
      const name = (this.newFirmName || '').trim()
      if (!name) {
        this.toast(this.$t('team.firmNameEmpty'))
        return
      }
      this.run(async () => {
        await createFirm(name)
        this.newFirmName = ''
        await this.afterOrgChange('createFirm')
      })
    },
    onJoinFirm() {
      const code = (this.firmCodeInput || '').trim()
      if (!code) {
        this.toast(this.$t('team.joinCodeEmpty'))
        return
      }
      this.run(async () => {
        await joinFirm(code)
        this.firmCodeInput = ''
        await this.afterOrgChange('joinFirm')
      })
    },
    onRenameFirm() {
      const name = (this.firmRenameDraft || '').trim()
      if (!name) {
        this.toast(this.$t('team.firmNameEmpty'))
        return
      }
      this.run(async () => {
        await updateFirm(name)
        await this.afterOrgChange('updateFirm')
      })
    },
    onResetFirmCode() {
      uni.showModal({
        title: this.$t('team.resetCode'),
        content: this.$t('team.confirmResetCode'),
        success: (res) => {
          if (!res.confirm) return
          this.run(async () => {
            await regenerateFirmJoinCode()
            await this.reload()
          })
        },
      })
    },
    onRemoveFirmTeam(t) {
      uni.showModal({
        title: this.$t('team.removeFirmTeam'),
        content: [t.name, this.$t('team.removeFirmCodeNote'), this.$t('team.confirmRemoveFirmTeam')].join('\n'),
        confirmText: this.$t('team.removeFirmTeam'),
        confirmColor: 'var(--awd-danger)',
        success: (res) => {
          if (!res.confirm) return
          this.run(async () => {
            this.showNewCodes(await removeFirmTeam(t.id), this.$t('team.removeDone'), t.name)
            await this.afterOrgChange('removeFirmTeam')
          })
        },
      })
    },
    // 本团队退出律所走的是同一个端点，只是拿自己的 teamId。
    // team.id 取不到就不发——猜一个 id 出去会把别人的团队踢出律所。
    onLeaveFirm() {
      const teamId = this.team && this.team.id
      if (!teamId) {
        this.toast(this.$t('team.loadFailed'))
        return
      }
      uni.showModal({
        title: this.$t('team.leaveFirm'),
        content: this.$t('team.confirmLeaveFirm'),
        success: (res) => {
          if (!res.confirm) return
          this.run(async () => {
            await removeFirmTeam(teamId)
            await this.afterOrgChange('removeFirmTeam')
          })
        },
      })
    },
    onInviteRolePick(index) {
      this.inviteRoleIndex = index
    },
    onInvite() {
      const phone = (this.invitePhone || '').trim()
      if (!phone) {
        this.toast(this.$t('team.invitePhoneEmpty'))
        return
      }
      this.run(async () => {
        await createTeamInvite(phone, ROLE_KEYS[this.inviteRoleIndex] || 'MEMBER')
        this.invitePhone = ''
        await this.reload()
      })
    },
    // 撤销是删行、不可回退，与「移除成员」同款确认
    onRevokeInvite(invite) {
      uni.showModal({
        title: this.$t('team.revokeInvite'),
        content: this.$t('team.confirmRevokeInvite', { phone: invite.phone }),
        success: (res) => {
          if (!res.confirm) return
          this.run(async () => {
            await revokeTeamInvite(invite.id)
            await this.reload()
          })
        },
      })
    },
    // 总部团队的管理员看得到律所邀请码：移除或降级他，服务端会连律所码一起换
    knowsFirmCode(member) {
      return !!(this.firm && this.firm.isHead) && member.role === 'ADMIN'
    },
    // 这个人不再是管理者之后，他发出的、还没被接受的邀请会一并关闭；没有或旧服务端就缺 openInvites
    invitesNote(member) {
      return member.openInvites > 0 ? [this.$t('team.removeInvitesNote', { n: member.openInvites })] : []
    },
    // 旧服务端不换码、响应里也没有新码：那就和以前一样，做完只刷新列表
    showNewCodes(result, title, name) {
      const joinCode = (result && result.joinCode) || ''
      const firmJoinCode = (result && result.firmJoinCode) || ''
      if (joinCode || firmJoinCode) this.newCodes = { title, name, joinCode, firmJoinCode }
    },
    // 改角色是权限变更，点一下就生效太轻了：先把「谁、从什么改成什么」摆出来确认
    onChangeRole(member) {
      const next = member.role === 'ADMIN' ? 'MEMBER' : 'ADMIN'
      const name = member.displayName || member.accountId
      uni.showModal({
        title: this.$t('team.changeRole'),
        content: [
          this.$t('team.confirmChangeRole', { name, from: this.roleLabel(member.role), to: this.roleLabel(next) }),
          ...(this.knowsFirmCode(member) ? [this.$t('team.removeFirmCodeNote')] : []),
          ...(next === 'MEMBER' ? this.invitesNote(member) : []),
        ].join('\n'),
        success: (res) => {
          if (!res.confirm) return
          this.run(async () => {
            const result = await updateTeamMemberRole(member.accountId, next)
            this.showNewCodes(result, this.$t('team.changeRole'), `${name} · ${this.roleLabel(next)}`)
            await this.reload()
          })
        },
      })
    },
    onEditTitle(accountId, currentTitle) {
      uni.showModal({
        title: this.$t('team.weekSetTitle'),
        editable: true,
        placeholderText: this.$t('team.weekTitlePlaceholder', { n: 30 }),
        content: currentTitle || '',
        success: (res) => {
          // 平台不支持 editable 时 content 为 undefined，按取消处理，免得误清空职务
          if (!res.confirm || typeof res.content !== 'string') return
          this.run(async () => {
            await updateTeamMemberTitle(accountId, res.content.trim())
            await this.reload()
          })
        },
      })
    },
    onRemoveMember(member) {
      const name = member.displayName || member.accountId
      uni.showModal({
        title: this.$t('team.removeMember'),
        content: [
          name,
          this.$t('team.removeCodeNote'),
          ...(this.knowsFirmCode(member) ? [this.$t('team.removeFirmCodeNote')] : []),
          ...this.invitesNote(member),
          this.$t('team.confirmRemove'),
        ].join('\n'),
        confirmText: this.$t('team.removeMember'),
        confirmColor: 'var(--awd-danger)',
        success: (res) => {
          if (!res.confirm) return
          this.run(async () => {
            this.showNewCodes(await removeTeamMember(member.accountId), this.$t('team.removeDone'), name)
            await this.afterOrgChange('removeTeamMember')
          })
        },
      })
    },
    onLeaveTeam() {
      uni.showModal({
        title: this.$t('team.leaveTeam'),
        content: this.$t('team.confirmLeave'),
        success: (res) => {
          if (!res.confirm) return
          this.run(async () => {
            await removeTeamMember(this.myAccountId)
            await this.afterOrgChange('removeTeamMember')
          })
        },
      })
    },
    onRename() {
      const name = (this.renameDraft || '').trim()
      if (!name) {
        this.toast(this.$t('team.createFailedEmpty'))
        return
      }
      this.run(async () => {
        await updateTeam({ name })
        await this.afterOrgChange('updateTeam')
      })
    },
    // 组织结构变了：先刷新本面板，再广播给插件通讯录 / 侧栏，让它们丢掉旧组织的成员。
    async afterOrgChange(reason) {
      await this.reload()
      notifyOrgChanged(reason)
    },
    // 切换团队 = 退出当前团队 + 用邀请码加入新团队。官网没有原子接口，所以：
    // 1) 动手前把后果讲清楚；2) 第二步失败时如实说「已退出、未加入」，不假装回滚。
    onSwitchTeam() {
      const code = (this.switchTeamCode || '').trim()
      if (!code) {
        this.toast(this.$t('team.joinCodeEmpty'))
        return
      }
      if (!this.canLeave) {
        this.toast(this.$t('team.switchTeamOwnerBlocked'))
        return
      }
      const fromName = (this.team && this.team.name) || ''
      uni.showModal({
        title: this.$t('team.switchTeamTitle'),
        content: this.$t('team.confirmSwitchTeam', { team: fromName }),
        success: (res) => {
          if (!res.confirm) return
          this.run(async () => {
            await removeTeamMember(this.myAccountId)
            try {
              await joinTeam(code)
            } catch (e) {
              await this.afterOrgChange('switchTeam:left')
              const reason = (e && e.message) || this.$t('team.loadFailed')
              // 半途失败要让人看完整原因，toast 会截断，改用必须点掉的提示框
              uni.showModal({ title: this.$t('team.switchTeamTitle'), content: this.$t('team.switchTeamHalfDone', { team: fromName, reason }), showCancel: false })
              return
            }
            this.switchTeamCode = ''
            await this.afterOrgChange('switchTeam')
            this.toast(this.$t('team.switchTeamDone'))
          })
        },
      })
    },
    // 切换律所 = 本团队退出当前律所 + 用律所码并入另一家。只有子团队负责人可做；总部团队不可退出。
    onSwitchFirm() {
      const code = (this.switchFirmCode || '').trim()
      const teamId = this.team && this.team.id
      if (!code) {
        this.toast(this.$t('team.joinCodeEmpty'))
        return
      }
      if (!this.canLeaveFirm || !teamId) {
        this.toast(this.firm && this.firm.isHead ? this.$t('team.switchFirmHeadBlocked') : this.$t('team.firmOwnerOnly'))
        return
      }
      const fromName = (this.firm && this.firm.name) || ''
      uni.showModal({
        title: this.$t('team.switchFirmTitle'),
        content: this.$t('team.confirmSwitchFirm', { firm: fromName }),
        success: (res) => {
          if (!res.confirm) return
          this.run(async () => {
            await removeFirmTeam(teamId)
            try {
              await joinFirm(code)
            } catch (e) {
              await this.afterOrgChange('switchFirm:left')
              const reason = (e && e.message) || this.$t('team.loadFailed')
              // 半途失败要让人看完整原因，toast 会截断，改用必须点掉的提示框
              uni.showModal({ title: this.$t('team.switchFirmTitle'), content: this.$t('team.switchFirmHalfDone', { firm: fromName, reason }), showCancel: false })
              return
            }
            this.switchFirmCode = ''
            await this.afterOrgChange('switchFirm')
            this.toast(this.$t('team.switchFirmDone'))
          })
        },
      })
    },
    onToggleShareNames(next) {
      this.run(async () => {
        await updateTeam({ shareProjectNames: !!next })
        await this.reload()
      })
    },
    onToggleWorkloadBoard(next) {
      const apply = () => this.run(async () => {
        if (this.firm) await updateFirmWorkloadBoard(!!next)
        else await updateTeam({ workloadBoardEnabled: !!next })
        // 重新拉团队信息：后端借此用官网的权威值刷新本机缓存，再读一次共享状态
        await this.reload()
      })
      if (!next) {
        uni.showModal({
          title: this.$t('team.workloadBoardLabel'),
          content: this.$t('team.confirmDisableWorkloadBoard'),
          success: (res) => {
            if (res && res.confirm) apply()
          },
        })
        return
      }
      apply()
    },
    onToggleSharing(next) {
      this.run(async () => {
        // 切换失败不改本地状态：重新读一次让界面回到真相，而不是显示一个没生效的档位
        await setTeamUsageSharing(!!next)
        await this.loadSharing()
        // 开启共享就是「第一次真的要把项目名发出去」那一刻，闸门落在这里（C4）。
        // 已经决定过的不再打扰（promptProjectNames 未 force 时自己会退出）
        if (next) await this.promptProjectNames()
      })
    },
    onReviewProjectNames() {
      this.run(() => this.promptProjectNames(true))
    },
    /**
     * 项目名上云前的一次性确认（C4）。正文与名字清单都来自后端：正文与版本号同源在
     * Java 侧（改文案就推版本、旧决定作废），名字是本机聚合出来的「还没传的那几天会带上谁」。
     *
     * 同意 = 记下决定并把刚才被拦下的那几天补上；拒绝 = 记下决定、项目名不出本机，
     * 统计其余部分下一轮照常上报。force=true 是用户主动点「查看并确认 / 更改」。
     */
    async promptProjectNames(force = false) {
      const info = await getTeamProjectNameNotice()
      if (!force && info && info.decided) return
      const names = (info && Array.isArray(info.names)) ? info.names : []
      const list = names.length
        ? names.map((n) => `· ${n}`).join('\n')
        : this.$t('team.projectNamesNone')
      const answered = await new Promise((resolve) => uni.showModal({
        title: this.$t('team.projectNamesTitle'),
        content: `${(info && info.body) || ''}\n\n${list}`,
        confirmText: this.$t('team.projectNamesConfirm'),
        cancelText: this.$t('team.projectNamesDecline'),
        // 弹窗本身出不来时按「没同意」处理：拿不到答复不能算同意
        success: (res) => resolve(!!(res && res.confirm)),
        fail: () => resolve(false),
      }))
      await setTeamProjectNameConsent(answered)
      await this.loadSharing()
      if (answered) {
        await this.doUploadNow(false)
      } else {
        this.toast(this.$t('team.projectNamesDeclinedToast'))
      }
    },
    onSetAlias(project) {
      uni.showModal({
        title: this.$t('team.setAlias'),
        editable: true,
        placeholderText: this.$t('team.aliasPlaceholder'),
        content: project.label || '',
        success: (res) => {
          // content 为 undefined 说明这个平台的 showModal 没有实现 editable——
          // 那时把它当成 '' 会静默清掉已有别名，只能按取消处理
          if (!res.confirm || typeof res.content !== 'string') return
          this.run(async () => {
            await setTeamProjectAlias(project.projectKey, res.content)
            await this.loadSummary()
          })
        },
      })
    },
    onUploadNow() {
      this.run(() => this.doUploadNow(true))
    },
    /**
     * 立即上报的正身。allowPrompt=false 是从确认框里回来的那一次调用——
     * 不允许它再弹一次确认框，否则「确认 → 上报 → 又待确认」会绕回去。
     */
    async doUploadNow(allowPrompt = true) {
      const result = await uploadTeamUsageNow()
      await this.loadSharing()
      if (result && result.skipped) {
        const reasons = {
          disabled: 'team.skipDisabled',
          not_local_mode: 'team.skipNotLocalMode',
          not_connected: 'team.skipNotConnected',
          no_team: 'team.skipNoTeam',
          team_unavailable: 'team.skipTeamUnavailable',
          project_names_pending: 'team.skipProjectNamesPending',
          firm_not_opted_in: 'team.skipFirmNotOptedIn',
          reconsent_required: 'team.skipReconsentRequired',
          scope_changed: 'team.skipScopeChanged',
        }
        this.toast(this.$t(reasons[result.reason] || 'team.loadFailed'))
        // 卡在项目名这一关上时就地把确认框摆出来：只丢一句提示等于让用户自己去找入口
        if (allowPrompt && result.reason === 'project_names_pending') {
          await this.promptProjectNames(true)
        }
        return
      }
      const days = (result && result.uploaded) || 0
      this.toast(days ? this.$t('team.uploadDone', { days }) : this.$t('team.uploadNothing'))
      if (days) await this.loadSummary()
    },
  },
}
</script>

<style scoped>
.team-pane {
  display: flex;
  flex-direction: column;
  gap: 16px;
  /* 右下角的反馈浮窗是全局元素，会压住页面最后一行。这里给它让出高度，
     保证面板最后一个可点控件不被盖住（改这个值前先看反馈浮窗的实际高度）。 */
  padding-bottom: 72px;
}

/* 无团队态的三条路并排。窄了自动换行，但每条仍占满一列不塌成一行文字 */
.team-intro-step { display: block; font-size: var(--awd-font-size-body); color: var(--awd-text-2); line-height: 1.6; }
.join-paths {
  display: flex;
  flex-wrap: wrap;
  gap: 14px;
  align-items: flex-start;
}

.join-card {
  flex: 1 1 240px;
  min-width: 220px;
}

.section-card {
  background: var(--awd-surface);
  border: 1px solid var(--awd-border);
  border-radius: 8px;
  overflow: hidden;
}

.section-header {
  padding: 12px 14px;
  border-bottom: 1px solid var(--awd-border-subtle);
}

.section-title {
  display: block;
  font-size: 14px;
  font-weight: 600;
  color: var(--awd-text);
}

.section-subtitle {
  display: block;
  margin-top: 4px;
  font-size: 12px;
  color: var(--awd-text-2);
  line-height: 18px;
}

.section-body {
  padding: 12px 14px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.privacy-line {
  font-size: 12px;
  color: var(--awd-text-2);
  line-height: 18px;
}

/* KPI 磁贴：与 OverviewStatsBar 的 .stat-tile 同一形制。
   刻意用固定五列的 grid，两种更「聪明」的写法都实测不行：
     - flex `1 1 140px`（改前的写法）在 1440 窗口下把五块排成 4+1，最后一块独占整行；
     - `auto-fit + minmax(120px, 1fr)` 只是把这个断点挪到容器 600px 附近，
       而那对应 1280 宽的窗口——最常见的笔记本尺寸，照样 4+1。
   `repeat(5, minmax(0, 1fr))` 实测在容器 600px 以上五块同排且文字零裁切
   （量法：把这段样式搬进静态页，按容器宽逐档量 stat-tile 的 top 分组与 scrollWidth）。
   minmax 的下界必须是 0：默认的 auto 下界等于内容宽，长文案会把列撑开又变回换行。 */
.stats-tiles {
  display: grid;
  grid-template-columns: repeat(5, minmax(0, 1fr));
  gap: 12px;
}

.stat-tile {
  padding: 10px 12px;
  background: var(--awd-bg);
  border-left: 3px solid var(--awd-mint);
  border-radius: 4px;
  /* dev-board BUG-46：给 .stat-value 的 clamp() 提供以磁贴自身宽度为准的
     容器查询上下文（cqi），同时兜底——字号缩到下限仍装不下的极端情况直接
     裁切，不许溢出磁贴边界（复核者否决过纯 nowrap 会溢出的做法）。 */
  container-type: inline-size;
  overflow: hidden;
}

.stat-value {
  display: block;
  font-weight: 600;
  color: var(--awd-accent-text);
  line-height: 1.3;
  /* dev-board BUG-46：1100px 窗口下五列磁贴可用宽度不足，「0.0 小时」这种
     数字+单位组合固定 18px + nowrap 会溢出磁贴。改用 clamp() 按磁贴自身
     宽度（cqi）连续缩字号——18px 是宽磁贴时的上限（不变形），11px 是可读
     下限；仍是 nowrap，但配 overflow:hidden + text-overflow 兜底极端窄宽度，
     不再允许可见溢出，也不发明新的响应式断点。 */
  font-size: clamp(11px, 9cqi, 18px);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

/* 1280 宽下这一列只有 86.4px 可用，而「节约时间（估算）」是 8 个全角字符：
   11px 时正好 88px，溢出 1.6px，最后那个「）」被切掉（走查 C 第 9 条）。
   只放开 white-space 不够——实测 Chrome 在这个宽度上仍不折行（唯一的断点在「估」
   前面，「）」又不许起行），字号必须降到 10.5px（8 × 10.5 = 84px，留 2.4px 余量）。
   量法：把这段样式搬进静态页，按 86.4px 的盒宽取 Range.getClientRects()。
   .stat-sub 跟着一起降，否则副行比正行还大。 */
.stat-caption {
  display: block;
  margin-top: 2px;
  font-size: 10.5px;
  color: var(--awd-text-2);
  white-space: normal;
  overflow-wrap: anywhere;
  line-height: 1.3;
}

.stat-sub {
  display: block;
  margin-top: 1px;
  font-size: 10.5px;
  color: var(--awd-text-3);
  line-height: 1.3;
}

.team-footnote {
  font-size: 11px;
  color: var(--awd-text-3);
  line-height: 16px;
}

/* SettingsRow 控件列里「左边值、右边动作」两端对齐（「上次上报」行）。
   与 components/settings/settings.scss 的 .awd-set-row-spread 同名同形——
   这个文件是纯 CSS（没有 lang="scss"），@import 一个 .scss 文件进纯 CSS
   块不会被预处理，只能就地抄一份。 */
.awd-set-row-spread {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  width: 100%;
  flex-wrap: wrap;
}

.team-days-row {
  display: flex;
  gap: 6px;
  margin-top: 8px;
}

.team-days-btn {
  padding: 3px 10px;
  font-size: 12px;
  color: var(--awd-text-2);
  border: 1px solid var(--awd-border);
  border-radius: 4px;
  cursor: pointer;
}

.team-days-btn.active {
  color: var(--awd-accent-text);
  border-color: var(--awd-accent);
  background: var(--awd-accent-wash);
}

/* 表格：与 telemetry 分区的 .telemetry-list 同一密度 */
.team-table {
  display: flex;
  flex-direction: column;
  border: 1px solid var(--awd-border-subtle);
  border-radius: 4px;
  overflow-x: auto;
}

.team-table-head,
.team-table-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 10px;
  min-width: 560px;
}

.team-table-head {
  background: var(--awd-surface-2);
}

.team-table-row + .team-table-row,
.team-table-head + .team-table-row {
  border-top: 1px solid var(--awd-border-subtle);
}

.col {
  flex: 1 1 0;
  font-size: 12px;
  color: var(--awd-text-2);
}

.team-table-row .col {
  color: var(--awd-text);
}

.col-name {
  flex: 2 1 0;
  font-weight: 500;
}

.col-actions {
  flex: 1.4 1 0;
  display: flex;
  gap: 10px;
  justify-content: flex-end;
}

.link-action {
  font-size: 12px;
  color: var(--awd-accent-text);
  cursor: pointer;
}

.link-action.danger {
  color: var(--awd-danger-text);
}

.team-list-row {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 0;
  border-bottom: 1px solid var(--awd-border-subtle);
}

.team-list-main {
  flex: 1;
  min-width: 0;
}

.team-list-name {
  display: block;
  flex: 1;
  font-size: 13px;
  color: var(--awd-text);
}

.team-list-meta {
  display: block;
  margin-top: 2px;
  font-size: 11px;
  color: var(--awd-text-3);
  line-height: 16px;
}

/* 角色标签与「撤销」贴在一起时误点的是不可撤销的那个 */
.team-list-action {
  margin-left: 16px;
}

.head-badge {
  margin-left: 6px;
  padding: 1px 6px;
  font-size: 11px;
  color: var(--awd-accent-text);
  background: var(--awd-accent-wash);
  border-radius: 3px;
}

.team-list-count {
  /* 固定宽 + 右对齐：一列人数要对得齐，不能跟着后面有没有按钮左右横跳 */
  min-width: 48px;
  text-align: right;
  font-size: 12px;
  color: var(--awd-text-2);
}

/* 动作位恒占宽，总部那行没有「移出律所」时也占着，前面的人数才不会甩到行尾 */
.team-list-tail {
  flex: 0 0 auto;
  min-width: 72px;
  margin-left: 16px;
  display: flex;
  justify-content: flex-end;
}

.team-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

/* flex-basis 必须是 auto：写成长度值（改前是 200px）时，只要这个输入框落在
   竖向 flex 的 .section-body 里，basis 就落到**高度**上，输入框会被撑成 202px
   高的一大块（走查 C 第 2 条）。auto 让 basis 回到 height: 32px。
   刻意不写 width: 100%：那会让 basis 变成整行宽，.team-row 又是 wrap 的，
   「律所名称 + 保存」这类一行两件的行会被折成两行（静态页实测）。 */
.team-input {
  flex: 1 1 auto;
  min-width: 0;
  height: 32px;
  box-sizing: border-box;
  padding: 0 10px;
  font-size: 13px;
  color: var(--awd-text);
  background: var(--awd-bg);
  border: 1px solid var(--awd-border);
  border-radius: 4px;
}

.team-select {
  flex: 0 0 120px;
}

/* .section-body 是竖向 flex，块级按钮会被拉满整张卡的宽度（走查 B1/B2）。
   inline-flex + align-self 让它只占自己的内容宽度。 */
.team-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  align-self: flex-start;
  width: auto;
  padding: 6px 14px;
  font-size: 13px;
  color: var(--awd-text);
  background: var(--awd-surface-2);
  border: 1px solid var(--awd-border);
  border-radius: 4px;
  cursor: pointer;
}

.team-btn.primary {
  color: var(--awd-text-on-accent);
  background: var(--awd-accent);
  border-color: var(--awd-accent);
}

.team-btn.small {
  padding: 4px 10px;
  font-size: 12px;
}

.team-btn.is-busy {
  opacity: 0.6;
  cursor: not-allowed;
}

/* 次级危险：描边而不是实心，和上面的团队列表拉开，也不抢主按钮的位置 */
.team-btn.danger {
  color: var(--awd-danger-text);
  border-color: var(--awd-danger-text);
  background: transparent;
}

/* 「退出律所」与团队列表之间必须断开，否则它读起来像列表的最后一行 */
.firm-leave-row {
  margin-top: 16px;
  padding-top: 12px;
  border-top: 1px solid var(--awd-border-subtle);
  display: flex;
}

/* 邀请码行：码本身要大到能一眼读出来、也能整串选中复制 */
.code-row {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  padding: 10px 12px;
  background: var(--awd-bg);
  border: 1px solid var(--awd-border-subtle);
  border-radius: 4px;
}

.code-main {
  flex: 1 1 220px;
  min-width: 0;
}

.code-label {
  display: block;
  font-size: 12px;
  color: var(--awd-text-2);
}

.code-value {
  display: block;
  margin-top: 2px;
  font-size: 16px;
  font-weight: 600;
  letter-spacing: 2px;
  color: var(--awd-text);
  user-select: text;
}

.code-desc {
  display: block;
  margin-top: 3px;
  font-size: 11px;
  color: var(--awd-text-3);
  line-height: 16px;
}

.code-actions {
  display: flex;
  gap: 8px;
}

.switch-row {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 10px 12px;
  background: var(--awd-bg);
  border: 1px solid var(--awd-border-subtle);
  border-radius: 4px;
}

.switch-info {
  flex: 1;
}

.switch-name {
  display: block;
  font-size: 13px;
  color: var(--awd-text);
}

.switch-desc {
  display: block;
  margin-top: 3px;
  font-size: 11px;
  color: var(--awd-text-2);
  line-height: 16px;
}

.sub-title {
  display: block;
  margin-top: 6px;
  font-size: 12px;
  font-weight: 600;
  color: var(--awd-text-2);
}

.empty-line {
  font-size: 12px;
  color: var(--awd-text-3);
  line-height: 18px;
}

.lf-header-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.lf-kpi-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px;
}

.lf-kpi-card {
  padding: 10px 12px;
  background: var(--awd-surface-2);
  border: 1px solid var(--awd-border-subtle);
  border-radius: 6px;
  cursor: pointer;
}

.lf-kpi-card:hover {
  border-color: var(--awd-accent);
}

.lf-kpi-label {
  display: block;
  font-size: 11px;
  color: var(--awd-text-2);
}

.lf-kpi-value {
  display: block;
  margin-top: 4px;
  font-size: 15px;
  font-weight: 600;
  color: var(--awd-text);
  font-variant-numeric: tabular-nums;
}

.lf-kpi-value.accent {
  color: var(--awd-accent);
}

.lf-kpi-value.warn {
  color: var(--awd-warning);
}

.lf-dim-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: 4px;
}

.lf-dim-table {
  margin-top: 4px;
}

/* 设置页右侧有 AI 栏时面板只剩六七百像素：等分的六列会把「蔺若曦（合伙人）」逐字折行。
   给行一个最小宽度（表格本身可横向滚动），单元格不折行。 */
.lf-dim-table .team-table-head,
.lf-dim-table .team-table-row {
  display: grid;
  grid-template-columns: minmax(9.5em, 1.5fr) minmax(10.5em, 1.5fr) repeat(4, minmax(5.5em, 1fr));
  min-width: max-content;
}

.lf-dim-table .col {
  white-space: nowrap;
}

.scope-tabs {
  display: inline-flex;
  flex-wrap: wrap;
  gap: 2px;
  padding: 2px;
  background: var(--awd-surface-2);
  border: 1px solid var(--awd-border-subtle);
  border-radius: 6px;
}

.scope-tab {
  padding: 4px 12px;
  font-size: 12px;
  line-height: 18px;
  color: var(--awd-text-2);
  border-radius: 4px;
  cursor: pointer;
  white-space: nowrap;
}

.scope-tab:hover {
  color: var(--awd-text);
}

.scope-tab.active {
  background: var(--awd-surface);
  color: var(--awd-accent-text, var(--awd-accent));
  font-weight: 600;
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.06);
}
</style>
