<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view v-awd-modal="close" v-if="visible" class="awd-mask collab-mask awd-scrim" :class="{ 'yield-to-login': loginLayerOpen }" @tap.self="close">
    <view class="awd-dialog collab-dialog" @tap.stop>
      <view class="awd-header collab-header">
        <text class="awd-title">{{ $t('version.collabTitle') }}</text>
        <view :title="$t('common.close')" class="collab-close" @tap="close">×</view>
      </view>

      <view class="collab-tabs">
        <view
          v-for="t in tabs"
          :key="t.key"
          class="collab-tab"
          :class="{ active: activeTab === t.key }"
          @tap="switchTab(t.key)"
        >{{ t.label }}</view>
      </view>

      <view class="awd-body collab-body">
        <!-- ==================== 这份案卷 ==================== -->
        <template v-if="activeTab === 'casefile'">
          <template v-if="!linked">
            <view class="collab-lead">
              {{ $t('version.collabLeadNotLinked', { name: projectName }) }}
            </view>
            <!-- 一条连接都没有、但本站有官方案件库：直接给「放进去」，后端用本机的
                 产品账户自动连上——律师不该被要求填一个他不知道的服务器地址。 -->
            <view v-if="!connections.length && official.available" class="collab-empty-action">
              <text class="collab-note">{{ $t('version.addToOfficialLibraryNote') }}</text>
              <view
                class="awd-btn awd-btn-primary"
                :class="{ 'awd-btn-disabled': busy }"
                @tap="onShare"
              >{{ $t('version.addToOfficialLibraryTitle') }}</view>
            </view>
            <!-- 官方案件库不可得（国际站）且本机也没有经配置连上的库：这台机器上没有
                 任何可放进去的案件库，界面上如实说一句就够——手填服务器地址的入口已经
                 撤掉，自建部署改由 cloud.collab.base-url 指过来（见 deploy/web/README.md）。 -->
            <view v-else-if="!connections.length" class="collab-empty-action">
              <text class="collab-note">{{ $t('version.noLibraryAvailableNote') }}</text>
            </view>
            <template v-else>
              <view class="collab-actions">
                <view
                  class="awd-btn awd-btn-primary"
                  :class="{ 'awd-btn-disabled': busy }"
                  @tap="onShare"
                >{{ $t('version.addToTeamLibrary') }}</view>
              </view>
            </template>
            <!-- 连着多于一条云端连接被拒：就地列出这几条，律师自己断开不用的，剩一条再点「放进团队案件库」。
                 不自动选、不自动断开（问题 126，dev-board#1713） -->
            <view v-if="tooManyLibraries" class="collab-empty-action collab-reconnect">
              <text class="collab-error">{{ $t('version.tooManyLibraries') }}</text>
              <LibraryConnectionList
                :connections="connections"
                :official-server-url="official.serverUrl"
                @disconnected="onLibraryDisconnected"
              />
            </view>
            <!-- 放进案件库失败、又不是要重新连接（例如案件库服务器配置不全）：原因留在弹窗里，
                 不只闪一下 toast（教程第 11 集：「此服务器未开通统一账户充值」一闪就没，像没点上） -->
            <view v-if="shareError && !reconnectMessage" class="collab-empty-action collab-reconnect">
              <text class="collab-error">{{ shareError }}</text>
              <text class="collab-hint">{{ $t('version.cloudServiceIssueHint') }}</text>
            </view>
            <!-- 云端写权限门禁拒绝（kind=CLOUD_RECONNECT_REQUIRED）：原因写在这里，不只闪一下 toast；
                 重新连接要律师自己点，不自动重连（问题 126/127） -->
            <view v-if="reconnectMessage" class="collab-empty-action collab-reconnect">
              <text class="collab-error">{{ reconnectMessage }}</text>
              <view
                class="awd-btn awd-btn-secondary"
                :class="{ 'awd-btn-disabled': busy }"
                @tap="onReconnectCloud"
              >{{ $t('version.reconnectCloud') }}</view>
              <!-- 只剩一条连接也列出来：重新连接还不管用时，律师能断开它再放进去（教程第 11 集） -->
              <LibraryConnectionList
                v-if="reconnectMessage && !tooManyLibraries && connections.length"
                :connections="connections"
                :official-server-url="official.serverUrl"
                @disconnected="onLibraryDisconnected"
              />
            </view>
          </template>

          <template v-else>
            <view class="collab-state-row">
              <view class="collab-dot" :class="stateClass"></view>
              <text class="collab-state-text">{{ stateText }}</text>
            </view>
            <view class="collab-meta">
              <text class="collab-meta-line">{{ $t('version.caseFileLabel', { name: projectName }) }}</text>
            </view>
            <view class="collab-actions">
              <!-- C8：只读成员 / 已被移出的人没有可交的稿：不给交稿按钮 -->
              <view
                v-if="!cloud || (!cloud.removed && cloud.myRole !== 'READ_ONLY')"
                class="awd-btn awd-btn-primary"
                :class="{ 'awd-btn-disabled': busy }"
                @tap="onUpload"
              >{{ $t('version.submitDraftAction') }}</view>
              <view
                class="awd-btn awd-btn-secondary"
                :class="{ 'awd-btn-disabled': busy }"
                @tap="onUpdate"
              >{{ $t('version.pullLatestAction') }}</view>
              <view
                class="awd-btn awd-btn-secondary"
                :class="{ 'awd-btn-disabled': busy }"
                @tap="onRefresh"
              >{{ $t('version.refreshStatus') }}</view>
              <!-- 「案件库那边到底发生了什么」的去处：抽屉只说得出一句状态，
                   逐版逐人的经过在中栏的提交历史标签页里（dev-board#624）。 -->
              <view class="awd-btn awd-btn-secondary" @tap="$emit('open-history')">
                {{ $t('version.viewCommitHistory') }}
              </view>
            </view>
            <view class="collab-note">
              {{ $t('version.collabActionsNote') }}
            </view>
            <!-- 交稿/取回被云端写权限门禁拒绝：先让律师明确重新连接（换新令牌、已入库案卷跟着换门禁）；
                 重新连接过还被拒（云端那份已不在或没权限）才给「重新绑定这份案卷」（教程第 11 集） -->
            <view v-if="reconnectMessage" class="collab-empty-action collab-reconnect">
              <text class="collab-error">{{ reconnectMessage }}</text>
              <view class="collab-actions">
                <view
                  class="awd-btn awd-btn-secondary"
                  :class="{ 'awd-btn-disabled': busy }"
                  @tap="onReconnectCloud"
                >{{ $t('version.reconnectCloud') }}</view>
                <view
                  v-if="reconnectAttempted"
                  class="awd-btn awd-btn-secondary"
                  :class="{ 'awd-btn-disabled': busy }"
                  @tap="onRebindCaseFile"
                >{{ $t('version.rebindCaseFile') }}</view>
              </view>
              <LibraryConnectionList
                v-if="reconnectMessage && connections.length"
                :connections="connections"
                :official-server-url="official.serverUrl"
                @disconnected="onLibraryDisconnected"
              />
            </view>
          </template>
          <!-- 常驻的说明入口：这三个按钮各自干什么、为什么有时点了交稿反而被拦下来，
               只在被拦下来的那一刻讲一次不够——律师会在没被拦的时候想弄明白。 -->
          <text class="collab-copy-link collab-help-link" @tap="openHelp">
            {{ $t('version.submitGuideHelpEntry') }}
          </text>
        </template>

        <!-- ==================== 案件参与人 ==================== -->
        <template v-else-if="activeTab === 'people'">
          <template v-if="!linked">
            <view class="collab-lead">
              {{ $t('version.peopleNeedLinkFirst') }}
            </view>
            <view class="collab-actions">
              <view class="awd-btn awd-btn-secondary" @tap="switchTab('casefile')">{{ $t('version.goAddToLibrary') }}</view>
            </view>
          </template>
          <template v-else>
            <view v-if="membersLoading" class="collab-note">{{ $t('version.loadingGeneric') }}</view>
            <view v-else-if="!members.length" class="collab-note">{{ $t('version.onlyYouInCaseFile') }}</view>
            <view v-else class="collab-member-list">
              <view v-for="m in lawyerMembers" :key="m.username || m.id" class="collab-member-row">
                <text class="collab-member-name">{{ personalName(m.displayName) || $t('version.unnamedColleague') }}</text>
                <!-- C9：能改的人显示一个小选择器（矩阵同案件库：负责人改任何律师；管理员只在协作人/只读之间改） -->
                <AwdSelect
                  v-if="roleOptionsFor(m).length"
                  class="collab-member-role-select"
                  :range="roleOptionsFor(m).map(roleLabel)"
                  :value="Math.max(0, roleOptionsFor(m).indexOf(m.role))"
                  :aria-label="$t('version.changeRoleTitle')"
                  :disabled="memberBusy"
                  @change="(i) => onChangeRole(m, roleOptionsFor(m)[i])"
                />
                <text v-else class="collab-member-role">{{ roleLabel(m.role) }}</text>
                <!-- 移出（dev-board#1050）：同事与凭访问码进来的客户都在这里移；移出客户连带作废
                     他的访问码。能不能移（不能移自己、参与者只能移只读与客户）由案件库判。 -->
                <text
                  v-if="m.role !== 'OWNER' && m.userId != null"
                  class="collab-member-remove"
                  @tap="onRemoveMember(m)"
                >{{ $t('version.removeFromCaseFile') }}</text>
              </view>
            </view>
            <!-- C16：凭访问码进来的客户：谁、什么时候进来的、能不能看加入之前的消息；撤销立即生效（案件库那一侧
                 移出客户连带作废他的访问码，下一次请求就被拒） -->
            <view v-if="clientMembers.length" class="collab-member-list collab-client-list">
              <text class="collab-label">{{ $t('version.clientsInCaseFile', { count: clientMembers.length }) }}</text>
              <view v-for="m in clientMembers" :key="'c-' + (m.userId || m.id)" class="collab-member-row">
                <text class="collab-member-name">{{ personalName(m.displayName) || $t('version.unnamedClient') }}</text>
                <text class="collab-member-role">{{ clientMetaText(m) }}</text>
                <text v-if="m.userId != null" class="collab-member-remove" @tap="onRevokeClient(m)">{{ $t('version.revokeClientAccess') }}</text>
              </view>
            </view>
            <!-- dev-board#2143：负责人可把这份案卷整个从团队案件库移除（所有访问码作废、本机文件不动） -->
            <view v-if="viewerRole === 'OWNER' && !(cloud && cloud.removed)" class="collab-library-remove">
              <text class="collab-member-remove" @tap="onRemoveFromLibrary">{{ $t('version.removeFromLibrary') }}</text>
            </view>

            <!-- 加人分两步：先按手机号/邮箱查出是谁，看清头像姓名再确认加入。
                 号码打错一位就把陌生人加进案卷，而案卷里是客户材料——这一步是唯一的可核对环节。 -->
            <view class="collab-field">
              <text class="collab-label">{{ $t('version.addColleagueLabel') }}</text>
              <view class="collab-add-row">
                <input
                  v-model="addContact"
                  class="awd-input"
                  :placeholder="$t('version.colleagueContactPlaceholder')"
                  @confirm="onLookup"
                />
                <view
                  class="awd-btn awd-btn-secondary"
                  :class="{ 'awd-btn-disabled': lookupBusy || !addContact }"
                  @tap="onLookup"
                >{{ lookupBusy ? $t('version.lookingUp') : $t('version.lookupAction') }}</view>
              </view>
              <!-- 查不到人分三态（后端 data.reason，见 utils/memberLookup.js 的
                   notFoundPresentation）：还没注册就给邀请链接，不在同一律所/团队、
                   或自己还没加入团队，给的是「去团队设置」——那两种情况把邀请链接
                   发过去也没用，对方早就注册过了。老服务端不回 reason，落回
                   「还没有这个账户 + 去邀请」，与今天的呈现一字不差。 -->
              <view v-if="notFoundMessage" class="collab-notfound">
                <text class="collab-notfound-title">{{ $t(notFound.titleKey) }}</text>
                <text class="collab-note">{{ notFoundMessage }}</text>

                <text
                  v-if="notFound.action === 'TEAM_SETTINGS'"
                  class="collab-copy-link"
                  @tap="goTeamSettings"
                >{{ $t('version.goTeamSettings') }}</text>

                <text
                  v-else-if="!inviteOpen"
                  class="collab-copy-link"
                  @tap="inviteOpen = true"
                >{{ $t('version.goInvite') }}</text>

                <view v-else class="collab-invite-block">
                  <text class="collab-label">{{ $t('version.inviteLinkLabel') }}</text>
                  <view class="collab-invite-link-row">
                    <text class="collab-invite-link-text" selectable>{{ inviteLink }}</text>
                    <text class="collab-copy-link" @tap="copyInviteLink">{{ $t('version.copyLink') }}</text>
                  </view>
                  <text v-if="linkCopied" class="collab-note">{{ $t('version.copiedInline') }}</text>
                  <text class="collab-note">{{ $t('version.inviteLinkNote') }}</text>
                </view>
              </view>

              <!-- 请求本身失败（网络/限频）是另一回事，仍旧只出那一行原因 -->
              <text v-else-if="lookupMessage" class="collab-note">{{ lookupMessage }}</text>
              <text v-else-if="!candidate" class="collab-note">{{ $t('version.addColleagueByContactNote') }}</text>

              <!-- 被拒绝时绝不能同时挂着上一次查到的人：那张卡片带确认加入按钮，
                   看着就像「查到了但拒绝了」，点下去加的却是上一个人。 -->
              <view v-if="candidate && !notFoundMessage" class="member-candidate">
                <view class="member-candidate-head">
                  <image
                    v-if="candidate.avatarUrl && !avatarBroken"
                    :src="candidate.avatarUrl"
                    class="member-candidate-avatar"
                    @error="avatarBroken = true"
                  />
                  <view v-else class="member-candidate-avatar member-candidate-initial">
                    <AvatarInitial :name="candidate.displayName" />
                  </view>
                  <view class="member-candidate-id">
                    <text class="member-candidate-name">{{ candidate.displayName || candidate.maskedContact }}</text>
                    <!-- 手机号注册的账号展示名就是脱敏号，重复渲染一遍看着像出了错 -->
                    <text
                      v-if="candidate.maskedContact && candidate.maskedContact !== candidate.displayName"
                      class="member-candidate-contact"
                    >{{ candidate.maskedContact }}</text>
                  </view>
                </view>

                <template v-if="candidate.alreadyMember">
                  <text class="collab-note">
                    {{ $t('version.alreadyInCaseFileAs', { role: roleLabel(candidate.currentRole) }) }}
                  </text>
                  <view class="collab-actions">
                    <!-- C9：只读的人再查一次，直接给「改为协作人」，不用先移出再加回 -->
                    <view
                      v-if="candidate.currentRole === 'READ_ONLY' && candidate.memberUserId != null && canPromoteReadOnly"
                      class="awd-btn awd-btn-primary"
                      :class="{ 'awd-btn-disabled': memberBusy }"
                      @tap="onChangeRole({ userId: candidate.memberUserId, role: 'READ_ONLY', displayName: candidate.displayName }, 'PARTICIPANT')"
                    >{{ $t('version.makeCollaborator') }}</view>
                    <view v-else class="awd-btn awd-btn-secondary awd-btn-disabled">{{ $t('version.alreadyAMember') }}</view>
                    <view class="awd-btn awd-btn-secondary" @tap="clearCandidate">{{ $t('version.lookupAnother') }}</view>
                  </view>
                </template>
                <template v-else>
                  <view class="collab-role-picker">
                    <view
                      v-for="r in ASSIGNABLE_ROLES"
                      :key="r.value"
                      class="collab-picker-item"
                      :class="{ checked: addRole === r.value }"
                      @tap="addRole = r.value"
                    >
                      <view class="collab-radio-dot"></view>
                      <text class="collab-picker-text">{{ r.label }}</text>
                      <text class="collab-picker-hint">{{ r.hint }}</text>
                    </view>
                  </view>
                  <view class="collab-actions">
                    <view
                      class="awd-btn awd-btn-primary"
                      :class="{ 'awd-btn-disabled': memberBusy }"
                      @tap="onAddMember"
                    >{{ $t('version.confirmAddMember') }}</view>
                    <view class="awd-btn awd-btn-secondary" @tap="clearCandidate">{{ $t('version.lookupAnother') }}</view>
                  </view>
                </template>
              </view>
            </view>

            <view class="collab-field">
              <text class="collab-label">{{ $t('version.inviteInstructionsLabel') }}</text>
              <view class="collab-invite-box"><text class="collab-invite-text">{{ inviteText }}</text></view>
              <view class="collab-actions">
                <view class="awd-btn awd-btn-secondary" @tap="copyInvite">{{ $t('version.copyThisText') }}</view>
              </view>
              <text class="collab-note">
                {{ $t('version.inviteFooterNote') }}
              </text>
            </view>
          </template>
        </template>
      </view>

      <view class="awd-footer">
        <view class="awd-btn awd-btn-secondary" @tap="close">{{ $t('common.close') }}</view>
      </view>
    </view>
  </view>
</template>

<script>
import { personalName } from '@/utils/editorAuthor.js'
import { showLargeFileBackupBlock } from '@/utils/largeFileBackup.js'
const isClientRole = (role) => typeof role === 'string' && role.startsWith('CLIENT')
import { errorText } from '@/utils/errorToast.js'
import {
  listCloudConnections,
  shareProjectToCloud, uploadToCloud, updateFromCloud, checkCloud, getVersionStatus,
  getCloudMembers, addCloudMember, lookupCloudMember, getOfficialCloud, removeCloudMember, changeCloudMemberRole,
  reconnectOfficialCloud, unbindCloudProject, removeFromCaseLibrary, getLibraryAlsoDeleted,
} from '@/services/api.js'
import { showDialog } from '@/utils/dialog.js'
import { assistantState, libraryAssessmentsKey } from '@/utils/caseLibraryDelete.js'
import { clientAgentProject } from '@/services/clientAgent.js'
import { showPulled } from '@/utils/pullNotice.js'
import { roleLabel, ASSIGNABLE_ROLES } from '@/config/memberRoles.js'
import {
  shareProjectToLibrary, needsCloudReconnect, reconnectRequiredMessage, rebindProjectToLibrary,
} from '@/utils/cloudShare.js'
import { requireAccount, accountLoginOpen } from '@/utils/requireAccount.js'
import AvatarInitial from '@/components/account/AvatarInitial.vue'
import { getAppLanguage } from '@/utils/appLanguage.js'
import { siteBaseUrl } from '@/utils/siteLinks.js'
import { inviteLinkFor, notFoundPresentation } from '@/utils/memberLookup.js'
import { remoteAheadText } from '@/utils/collabWording.js'
import { ownerlessText, withoutOwner } from '@/utils/projectHandover.js'
import { submitNeedsGuide, submitFailedOffline } from '@/utils/submitGuide.js'
import LibraryConnectionList from './LibraryConnectionList.vue'
import AwdSelect from '@/components/AwdSelect.vue'

export default {
  name: 'CollabDialog',
  components: { AvatarInitial, LibraryConnectionList, AwdSelect },
  props: {
    visible: { type: Boolean, default: false },
    projectId: { type: [String, Number], required: true },
    projectName: { type: String, default: '' },
    // project-overview 已经拉过的云端状态（{linked, serverUrl, pendingUpload, remoteAhead, offline}），
    // 弹窗不自己再拉一遍，动作完成后 emit('changed') 让页面重拉、再流回来。
    cloud: { type: Object, default: null },
    // 有没有等着做选择的文件（三语境任一），来自页面的 /version/status。
    conflictPending: { type: Boolean, default: false },
    // 本机手头还有没收尾的活（/version/status 的 working），用来避免状态条报假绿灯。
    working: { type: Boolean, default: false },
    // C50: a 交稿 is queued and will be submitted by itself once the library is reachable again
    queued: { type: Boolean, default: false },
    initialTab: { type: String, default: 'casefile' },
    inviterName: { type: String, default: '' },
  },
  // changed：云端状态可能变了，页面重新拉一次。reload-files：磁盘被改写，重载打开中的编辑器。
  // conflict：撞上了要逐份选择的情况，页面把人送到裁决现场。
  // submit-guide / collab-help：都由页面那一个 SubmitDraftGuide 实例接手（三处交稿入口
  // 共用一个实例，各自判断必然走散）。
  emits: ['update:visible', 'changed', 'reload-files', 'conflict', 'open-history', 'submit-guide', 'collab-help', 'queued', 'members-changed'],
  // 工作台 provide 的离开出口（先落盘再 reLaunch）与设置标签入口；宿主不是工作台时为 null
  inject: { leaveWorkbench: { default: null }, openSettingsTab: { default: null } },
  data() {
    return {
      activeTab: 'casefile',
      connections: [],
      busy: false,
      members: [],
      membersLoading: false,
      addContact: '',
      addRole: 'PARTICIPANT',
      memberBusy: false,
      // 查人结果：null=还没查/已清空；对象=查到的那个人（只带展示名、头像、打码联系方式）
      candidate: null,
      lookupMessage: '',
      // 查不到人（后端 code=0、found=false）与「请求失败」分开存：前者要出三态那一块，
      // 后者只是一行原因，混在一个字段里就会给网络故障配上一条「去邀请」。
      notFoundMessage: '',
      // 后端给的拒绝理由（NOT_REGISTERED / NOT_IN_ORG / REQUESTER_NO_TEAM）。
      // 老服务端不回这个字段，空串落回今天的「还没有这个账户 + 去邀请」。
      notFoundReason: '',
      inviteOpen: false,
      linkCopied: false,
      lookupBusy: false,
      // 官网头像 404（对方没传过头像）时降级成首字母方块，不留一个碎图标
      avatarBroken: false,
      // 官方团队案件库（GET /api/cloud/official）。只用 available 这一位：为假（国际站）
      // 且本机也没有连接时，这份案卷放不进任何案件库，界面如实说明。地址不给律师看。
      // serverUrl 只用来在「连着多个案件库」的列表里标出哪条是官方的。
      official: { available: false, serverUrl: '' },
      // 放进案件库被云端写权限门禁拒绝时的原因（后端原话）；有值就显示「重新连接云端」
      reconnectMessage: '',
      shareError: '',
      // 这次打开弹窗后律师已经明确重新连接过：再被拒就换一句话，并给「重新绑定这份案卷」
      reconnectAttempted: false,
      // 连着多于一条连接、「放进团队案件库」被拒：就地列出连接供断开
      tooManyLibraries: false,
      ASSIGNABLE_ROLES,
    }
  },
  computed: {
    // C16：律师与客户分开列——客户不是同事，撤销的含义也不同（作废访问码）
    lawyerMembers() { return (this.members || []).filter(m => !isClientRole(m.role)) },
    // C9：看的人自己在案件库里的角色（checkCloud 的 myRole；负责人是 OWNER）
    viewerRole() { return (this.cloud && this.cloud.myRole) || null },
    canPromoteReadOnly() { return this.viewerRole === 'OWNER' || this.viewerRole === 'ADMIN' },
    clientMembers() { return (this.members || []).filter(m => isClientRole(m.role)) },
    // 登录层（z-index 9990）开着时本弹窗（9999）整块收起让路，登录完自己回来
    loginLayerOpen() {
      return accountLoginOpen.value
    },
    tabs() {
      return [
        { key: 'casefile', label: this.$t('version.tabCaseFile') },
        { key: 'people', label: this.$t('version.tabCaseMembers') },
      ]
    },
    linked() {
      return !!(this.cloud && this.cloud.linked)
    },
    notFound() {
      return notFoundPresentation(this.notFoundReason)
    },
    // 官网的「开始使用」落地页，与 InviteMemberDialog 同一条链接（同一个 inviteLinkFor）
    inviteLink() {
      return inviteLinkFor(siteBaseUrl(), getAppLanguage())
    },
    // 优先级与页面上的状态 chip 同源同序（口径见 project-overview.collabStateText）：
    // 待选择 > 连不上 > 同事交了新稿 > 有改动还没交稿 > 一致。
    stateText() {
      if (this.conflictPending) return this.$t('version.pendingChoice')
      if (!this.cloud) return ''
      // C10：被移出 ≠ 连不上
      if (this.cloud.removed) {
        return this.cloud.ownerName
          ? this.$t('version.removedFromCaseFileBy', { owner: this.cloud.ownerName })
          : this.$t('version.removedFromCaseFileSelf')
      }
      // C50: same wording as the header chip while a queued 交稿 waits for the network
      if (this.cloud.offline) return this.$t(this.queued ? 'workbench.collabQueuedOffline' : 'version.libraryUnreachable')
      if (this.cloud.myRole === 'READ_ONLY' && !this.cloud.remoteAhead) return this.$t('version.readOnlyMemberState')
      if (withoutOwner(this.cloud) && !this.cloud.remoteAhead) {
        return ownerlessText((k) => this.$t(k), this.cloud, this.cloud.pendingUpload || this.working)
      }
      // 「同事交了新稿」四处同源（utils/collabWording.js）
      if (this.cloud.remoteAhead) {
        return remoteAheadText((k, p) => this.$t(k, p), this.cloud, { fallbackKey: 'version.colleagueSubmittedNew' })
      }
      if (this.queued && this.cloud.pendingUpload) return this.$t('workbench.collabQueuedOffline')
      if (this.cloud.pendingUpload || this.working) return this.$t('version.hasUnsubmittedChanges')
      return this.$t('version.inSyncWithTeam')
    },
    stateClass() {
      if (this.conflictPending) return 'collab-dot-amber'
      if (!this.cloud) return ''
      if (withoutOwner(this.cloud) && !this.cloud.offline && !this.cloud.remoteAhead) return 'collab-dot-amber'
      if (!this.cloud.removed && this.queued && (this.cloud.offline || this.cloud.pendingUpload)) return 'collab-dot-blue'
      if (this.cloud.removed || this.cloud.offline) return 'collab-dot-amber'
      if (this.cloud.remoteAhead || this.cloud.pendingUpload || this.working) return 'collab-dot-blue'
      return 'collab-dot-green'
    },
    // 这段话是发给一个此刻手上还没有这份案卷的人的，每一步必须指向他真能看见的入口：
    // 他打开软件停在项目列表页，那里唯一的协作入口就是「从团队案件库取一份案卷」。
    // 界面上已经没有「填服务器地址」这一步（自建部署由 cloud.collab.base-url 指过来），
    // 所以话术只剩一种：同事用自己的产品账号登录桌面端就有这个库。
    inviteText() {
      // 打码手机号/邮箱不当邀请人名字：这段话会被复制发给同事（dev-board#2167）
      const inviter = personalName(this.inviterName)
      // 有/无邀请人分两个键：英文人名后要空格，单键拼 {inviter} 在两种语言里无法同时成立。
      return inviter
        ? this.$t('version.inviteTextOfficial', { inviter, project: this.projectName })
        : this.$t('version.inviteTextOfficialNoInviter', { project: this.projectName })
    },
  },
  watch: {
    visible(v) {
      if (!v) return
      this.activeTab = this.initialTab || 'casefile'
      // 上次查的那个人不能跟着弹窗一起回来——律师会以为这是这次要加的人
      this.addContact = ''
      this.reconnectMessage = ''
      this.reconnectAttempted = false
      this.tooManyLibraries = false
      this.clearCandidate()
      this.loadConnections()
      if (this.linked && this.activeTab === 'people') this.loadMembers()
    },
  },
  methods: {
    personalName,
    roleLabel,
    clientMetaText(m) {
      const parts = []
      // 案件库回的是它那台服务器的本地时间、不带时区，只显示日期，不冒险换算到分钟
      if (m.joinedAt) parts.push(this.$t('version.clientJoinedAt', { date: String(m.joinedAt).slice(0, 10) }))
      if (m.clientShareHistory === true) parts.push(this.$t('version.clientSeesEarlier'))
      else if (m.clientShareHistory === false) parts.push(this.$t('version.clientSeesFromJoin'))
      return parts.join(' · ') || this.$t('version.clientRole')
    },
    onRevokeClient(m) {
      uni.showModal({
        title: this.$t('version.revokeClientAccess'),
        content: this.$t('version.revokeClientConfirm', { name: m.displayName || this.$t('version.unnamedClient') }),
        success: async (r) => {
          if (!r.confirm) return
          try {
            const res = await removeCloudMember(this.projectId, m.userId)
            // dev-board#2967: a shared code is revoked along with the person removed; tell the lawyer in one sentence.
            const sharedCodeRevoked = !!(res && res.data && res.data.sharedCodeRevoked)
            uni.showToast({ title: this.$t(sharedCodeRevoked ? 'version.sharedCodeRevokedNotice' : 'version.clientAccessRevoked'), icon: 'none' })
            this.loadMembers()
            this.$emit('members-changed') // C45: the page's 「这份案卷的客户（N）」 rail count
          } catch (e) {
            uni.showToast({ title: errorText(e, this.$t('version.revokeFailed')), icon: 'none' })
          }
        },
      })
    },
    async onRemoveFromLibrary() {
      const [assistant, assessments] = await Promise.all([
        assistantState(this.projectId, clientAgentProject),
        libraryAssessmentsKey(this.projectId, getLibraryAlsoDeleted),
      ])
      const r = await showDialog({
        title: this.$t('version.removeFromLibrary'),
        content: this.$t('version.removeFromLibraryConfirm') + '\n' + this.$t('projects.deleteChatsAlso') + (assistant.state === 'none' ? '' : '\n' + this.$t(assistant.state === 'unknown' ? 'projects.deleteAssistantMaybe' : 'projects.deleteAssistantAlso')) + (assessments ? '\n' + this.$t(assessments) : ''),
        confirmText: this.$t('version.removeFromLibrary'),
        danger: true,
      })
      if (!r.confirm) return
      try {
        await removeFromCaseLibrary(this.projectId)
        uni.showToast({ title: this.$t('version.removedFromLibrary'), icon: 'none' })
        this.$emit('members-changed')
        this.$emit('changed')
        this.close()
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('version.removeFromLibraryFailed')), icon: 'none' })
      }
    },
    close() {
      this.$emit('update:visible', false)
    },
    switchTab(key) {
      this.activeTab = key
      // C16：每次打开都重读——原来只在名单为空时读一次，客户后来加入，律师这里永远看不到
      if (key === 'people' && this.linked) this.loadMembers()
    },
    async loadConnections() {
      try {
        const res = await listCloudConnections()
        this.connections = (res && res.data && res.data.connections) || []
      } catch (e) {
        this.connections = []
      }
      // 官方案件库状态独立失败：读不到就当没有（界面退到「当前没有可用的案件库」那句话），
      // 不拖累连接列表——本机已经连过库的人不该因为这一次读取失败就点不了「放进去」。
      try {
        const res = await getOfficialCloud()
        this.official = {
          available: !!(res && res.data && res.data.available),
          serverUrl: (res && res.data && res.data.serverUrl) || '',
        }
      } catch (e) {
        this.official = { available: false, serverUrl: '' }
      }
    },
    async onShare() {
      if (this.busy) return
      // 一条连接都没有、要走官方案件库：官方案件库挂在 产品账户上，先就地登录
      // （登录后置，dev-board#1046）。取消就停在原地
      if (!this.connections.length && this.official.available
          && !(await requireAccount({ reason: 'team' }))) return
      // 选哪条连接的规则搬到了 utils/cloudShare.js——InviteMemberDialog 的
      // 「放进团队案件库」按钮用的是同一段判定，复制一份必然慢慢分叉。
      this.busy = true
      this.reconnectMessage = ''
      this.shareError = ''
      try {
        const res = await shareProjectToLibrary({
          projectId: this.projectId,
          connections: this.connections,
          share: shareProjectToCloud,
        })
        if (!res.ok) {
          this.tooManyLibraries = true
          return
        }
        this.tooManyLibraries = false
        uni.showToast({ title: this.$t('version.sharedToLibrary'), icon: 'none' })
        // C9 (lane C): the viewer's role on the library is only known after an online check; without it a dialog
        // opened before sharing never offers 改为协作人 / the role picker. Same hand-over as 刷新状态.
        try {
          const res = await checkCloud(this.projectId)
          this.$emit('changed', { cloud: (res && res.data) || null })
        } catch {
          this.$emit('changed')
        }
      } catch (e) {
        if (needsCloudReconnect(e)) this.reconnectMessage = reconnectRequiredMessage(e, this.reconnectAttempted, (k) => this.$t(k))
        // C41: large/AV files with backup off: the lasting dialog with the switch, not red text over a 「稍后再试」 hint
        else if (showLargeFileBackupBlock(e, (k) => this.$t(k), null, { share: true, beforeOpen: () => this.close() })) { /* dialog shown */ }
        else this.shareError = (e && e.message) || this.$t('version.shareToLibraryFailed')
      } finally {
        this.busy = false
      }
    },
    // 「重新连接云端」：走明确重连接口（指纹没变也换新令牌，已入库案卷跟着换写门禁），
    // 没入库的连好后重放一次「放进团队案件库」；已入库的让律师再交稿/取回一次。
    // 律师明确点了才连，不做自动重连（门禁不放松）。
    async onReconnectCloud() {
      if (this.busy) return
      this.busy = true
      try {
        await reconnectOfficialCloud()
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('version.connectFailed')), icon: 'none' })
        return
      } finally {
        this.busy = false
      }
      this.reconnectAttempted = true
      await this.loadConnections()
      if (this.linked) {
        this.reconnectMessage = ''
        uni.showToast({ title: this.$t('version.reconnectedCloud'), icon: 'none' })
        this.$emit('changed')
        return
      }
      await this.onShare()
    },
    // 「重新绑定这份案卷」：确认后拆掉本机与云端那份的绑定（本机文件不动），再放进去一次
    async onRebindCaseFile() {
      if (this.busy) return
      this.busy = true
      this.shareError = ''
      try {
        const res = await rebindProjectToLibrary({
          projectId: this.projectId,
          connections: this.connections,
          confirm: () => new Promise((resolve) => {
            uni.showModal({
              title: this.$t('version.rebindCaseFileTitle'),
              content: this.$t('version.rebindCaseFileConfirm'),
              confirmText: this.$t('version.rebindCaseFile'),
              success: (r) => resolve(!!(r && r.confirm)),
              fail: () => resolve(false),
            })
          }),
          unbind: unbindCloudProject,
          share: shareProjectToCloud,
        })
        if (res.ok) {
          this.reconnectMessage = ''
          uni.showToast({ title: this.$t('version.sharedToLibrary'), icon: 'none' })
          this.$emit('changed')
        } else if (res.reason) {
          this.reconnectMessage = this.$t('version.tooManyLibraries')
        }
      } catch (e) {
        // 拆完绑定、放进去失败：案卷已回到「未放进案件库」，让页面重拉状态，律师可以再点「放进团队案件库」
        this.$emit('changed')
        if (needsCloudReconnect(e)) this.reconnectMessage = reconnectRequiredMessage(e, this.reconnectAttempted, (k) => this.$t(k))
        else if (showLargeFileBackupBlock(e, (k) => this.$t(k), null, { share: true, beforeOpen: () => this.close() })) { /* C41 */ }
        else this.shareError = (e && e.message) || this.$t('version.shareToLibraryFailed')
      } finally {
        this.busy = false
      }
    },
    // 断开了一条：重读连接；剩不到两条就收起列表，律师自己再点「放进团队案件库」（不自动放）。
    // 断开会删掉经它入库的绑定，所以也让页面重拉状态，门禁那句旧话一并收起。
    async onLibraryDisconnected() {
      await this.loadConnections()
      if (this.connections.length <= 1) this.tooManyLibraries = false
      this.reconnectMessage = ''
      this.$emit('changed')
    },
    openHelp() {
      this.close()
      this.$emit('collab-help')
    },
    async onUpload() {
      if (this.busy) return
      this.busy = true
      try {
        // 手头的活没收尾、或者案件库已经被推进过：先摆一张三步清单（dev-board#645）。
        // 判据由 submitNeedsGuide 现读一次 /version/status，不能用页面递下来的那份
        // working——它不会因为律师刚才的编辑而刷新，而「工作中」直接交并不会被后端
        // 拒掉：主线一动没动，git 回 UP_TO_DATE 算作推成功，界面弹一句「已交稿」
        // 而什么都没交（dev-board 0.44.1 清单 B3）。
        if (await submitNeedsGuide({
          projectId: this.projectId,
          working: this.working,
          cloud: this.cloud,
          readStatus: getVersionStatus,
        })) {
          this.close()
          this.$emit('submit-guide')
          return
        }
        const res = await uploadToCloud(this.projectId)
        const d = (res && res.data) || {}
        if (d.status === 'UPLOADED') {
          uni.showToast({ title: this.$t('version.submitted'), icon: 'none' })
          // 前台交稿被拒后会自动整合，磁盘可能已被改写：受影响文件要走重载链，
          // 否则打开中的编辑器会把整合前的旧字节自动保存写回去。
          const ids = d.affectedFileIds || []
          if (ids.length) this.$emit('reload-files', ids)
        } else if (d.status === 'CONFLICT') {
          this.close()
          this.$emit('conflict')
        } else if (d.status === 'NOTHING_TO_SUBMIT') {
          // 上面那次现读漏拦了（读失败退回快照、或读完到推之间才开的工作段）：这次
          // 什么都没交，后端说的是「先结束本次工作」。别弹「已交稿」，把三步清单摆出来。
          uni.showToast({ title: d.message || this.$t('version.submitGuideOneLeft'), icon: 'none' })
          this.close()
          this.$emit('submit-guide')
        } else {
          uni.showToast({ title: d.message || this.$t('version.submitFailedNotice'), icon: 'none' })
        }
        // C30: a landed 交稿 proves local == library; the page counts it as a fresh check
        this.$emit('changed', d.status === 'UPLOADED' ? { submitted: true } : undefined)
      } catch (e) {
        if (needsCloudReconnect(e)) this.reconnectMessage = reconnectRequiredMessage(e, this.reconnectAttempted, (k) => this.$t(k))
        // 0.91.3: close 协作 when the lasting dialog takes over (as SubmitDraftGuide does); otherwise its
        // 「开启文件云端备份」 opens the consent overlay (z-index 2200) behind this dialog (9999) and seems to do nothing
        else if (showLargeFileBackupBlock(e, (k) => this.$t(k))) this.close()
        else if (await submitFailedOffline(this.projectId, checkCloud, e)) {
          this.$emit('queued')
          uni.showToast({ title: this.$t('version.submitQueuedOffline'), icon: 'none' })
        } else uni.showToast({ title: errorText(e, this.$t('version.submitFailed')), icon: 'none' })
      } finally {
        this.busy = false
      }
    },
    async onUpdate() {
      if (this.busy) return
      this.busy = true
      try {
        const res = await updateFromCloud(this.projectId)
        const d = (res && res.data) || {}
        if (d.status === 'UPDATED') {
          showPulled(this.$t.bind(this), d)
          this.$emit('reload-files', d.affectedFileIds || [])
        } else if (d.status === 'CONFLICT') {
          this.close()
          this.$emit('conflict')
        } else if (d.status === 'OFFLINE') {
          uni.showToast({ title: this.$t('version.libraryOffline'), icon: 'none' })
        } else if (d.status === 'UP_TO_DATE') {
          uni.showToast({ title: this.$t('version.alreadyLatest'), icon: 'none' })
        } else {
          uni.showToast({ title: d.message || this.$t('version.pullFailed'), icon: 'none' })
        }
        this.$emit('changed')
      } catch (e) {
        if (needsCloudReconnect(e)) this.reconnectMessage = reconnectRequiredMessage(e, this.reconnectAttempted, (k) => this.$t(k))
        else uni.showToast({ title: errorText(e, this.$t('version.pullFailed')), icon: 'none' })
      } finally {
        this.busy = false
      }
    },
    async onRefresh() {
      if (this.busy) return
      this.busy = true
      try {
        // C10：真联网核对一次，并把结果交给页面（页面那份状态才是界面上显示的）——
        // 原来核对完只发 changed，页面随后读的是不联网的本地快照，等于白核对
        // C9: the lawyer asked explicitly - re-read the role too (a role the owner just changed shows at once)
        const res = await checkCloud(this.projectId, { fresh: true })
        this.$emit('changed', { cloud: (res && res.data) || null })
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('version.libraryOffline')), icon: 'none' })
      } finally {
        this.busy = false
      }
    },
    async loadMembers() {
      this.membersLoading = true
      try {
        const res = await getCloudMembers(this.projectId)
        // C38: the library marks its case owner with owner=true and role ADMIN; here that row is the 负责人
        this.members = ((res && res.data && res.data.members) || []).map(m => (m && m.owner === true ? { ...m, role: 'OWNER' } : m))
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('version.loadMembersFailed')), icon: 'none' })
      } finally {
        this.membersLoading = false
      }
    },
    // C9：与案件库 ProjectMemberService.changeRole 同一张矩阵。负责人自己的一行是 OWNER、管理员自己的一行是
    // ADMIN，都不在可改范围内，所以「不能改自己」不用另判；最终由案件库裁决。
    roleOptionsFor(m) {
      if (!m || m.userId == null || m.role === 'OWNER' || isClientRole(m.role)) return []
      if (this.viewerRole === 'OWNER') return ['PARTICIPANT', 'READ_ONLY', 'ADMIN']
      if (this.viewerRole === 'ADMIN' && (m.role === 'PARTICIPANT' || m.role === 'READ_ONLY')) return ['PARTICIPANT', 'READ_ONLY']
      return []
    },
    async onChangeRole(m, role) {
      if (!m || !role || role === m.role || this.memberBusy) return
      const name = m.displayName || this.$t('version.unnamedColleague')
      if (role === 'READ_ONLY') {
        const ok = await new Promise((resolve) => uni.showModal({
          title: this.$t('version.changeRoleTitle'),
          content: this.$t('version.changeRoleReadOnlyConfirm', { name }),
          success: (r) => resolve(!!r.confirm),
          fail: () => resolve(false),
        }))
        if (!ok) return
      }
      this.memberBusy = true
      try {
        await changeCloudMemberRole(this.projectId, m.userId, role)
        uni.showToast({ title: this.$t('version.roleChanged', { name, role: roleLabel(role) }), icon: 'none' })
        this.candidate = null
        this.loadMembers()
        this.$emit('changed')
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('version.changeRoleFailed')), icon: 'none' })
      } finally {
        this.memberBusy = false
      }
    },
    onRemoveMember(m) {
      uni.showModal({
        title: this.$t('version.removeFromCaseFile'),
        content: this.$t('version.removeColleagueConfirm', { name: m.displayName || this.$t('version.unnamedColleague') }),
        success: async (r) => {
          if (!r.confirm) return
          try {
            await removeCloudMember(this.projectId, m.userId)
            uni.showToast({ title: this.$t('version.removedFromCaseFile'), icon: 'none' })
            this.loadMembers()
            this.$emit('members-changed')
          } catch (e) {
            uni.showToast({ title: errorText(e, this.$t('version.revokeFailed')), icon: 'none' })
          }
        }
      })
    },
    clearCandidate() {
      this.candidate = null
      this.lookupMessage = ''
      this.notFoundMessage = ''
      this.notFoundReason = ''
      this.inviteOpen = false
      this.linkCopied = false
      this.avatarBroken = false
    },
    async onLookup() {
      if (this.lookupBusy || !this.addContact) return
      this.lookupBusy = true
      this.clearCandidate()
      try {
        const res = await lookupCloudMember(this.projectId, this.addContact)
        const person = (res && res.data) || {}
        if (person.found) {
          this.candidate = person
        } else {
          // 「这个号还没人用过」是正常结果，就地显示那句话，不弹成像故障的提示
          this.candidate = null
          this.notFoundMessage = person.message || this.$t('version.colleagueNotFound')
          this.notFoundReason = person.reason || ''
        }
      } catch (e) {
        this.lookupMessage = (e && e.message) || this.$t('version.lookupFailed')
      } finally {
        this.lookupBusy = false
      }
    },
    async onAddMember() {
      if (this.memberBusy || !this.candidate || this.candidate.alreadyMember) return
      this.memberBusy = true
      try {
        await addCloudMember(this.projectId, this.addContact, this.addRole)
        this.addContact = ''
        this.clearCandidate()
        uni.showToast({ title: this.$t('version.addedSuccess'), icon: 'none' })
        await this.loadMembers()
        this.$emit('changed')
        this.$emit('members-changed') // an open memory page shows the shared-matter notice at once
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('version.addMemberFailed')), icon: 'none' })
      } finally {
        this.memberBusy = false
      }
    },
    /**
     * 「去团队设置」：设置页的「团队」分区，深链 `?nav=team`——nav key 与 AdminPane 里
     * 「账户与用量」那条「前往团队」同一个，深链形制同仓里既有的 `?nav=account`。
     *
     * 这个弹窗挂在工作台（pages/project-overview）里，工作台里设置是一个标签：
     * 直接开「设置」标签定位到团队分区，不离开工作台（dev-board#582）。
     * 下面的跳页只是拿不到注入时的兜底，按导航总规则「凡是工作台参与的跳转一律
     * reLaunch」（sidebar-shell.md）：navigateTo 会把工作台留在页面栈里。
     */
    goTeamSettings() {
      this.close()
      if (this.openSettingsTab) return this.openSettingsTab({ nav: 'team' })
      const url = '/pages/admin/admin?nav=team'
      // 直接 reLaunch 会连同防抖期内还没落盘的文档改动一起销毁（sidebar-shell.md
      // 「离开工作台前必须落盘」），所以走工作台的统一出口
      if (this.leaveWorkbench) this.leaveWorkbench(url)
      else uni.reLaunch({ url })
    },
    copyInviteLink() {
      uni.setClipboardData({
        data: this.inviteLink,
        success: () => { this.linkCopied = true },
      })
    },
    copyInvite() {
      uni.setClipboardData({
        data: this.inviteText,
        success: () => uni.showToast({ title: this.$t('version.copiedPasteToColleague'), icon: 'none' }),
      })
    },
  },
}
</script>

<style lang="scss" scoped>
.awd-mask {
  position: fixed; inset: 0; background: var(--awd-overlay);
  display: flex; align-items: center; justify-content: center; z-index: 9999;
}
.yield-to-login {
  visibility: hidden;
}
.collab-dialog {
  width: 640px; max-width: 92vw; max-height: 80vh;
  display: flex; flex-direction: column; background: var(--awd-surface);
  border-radius: var(--awd-radius-dialog); overflow: hidden;
  box-shadow: var(--awd-shadow-lg);
}
.collab-header {
  padding: 20px 24px 0; display: flex; align-items: center; justify-content: space-between;
}
.awd-title { font-size: var(--awd-font-size-title); font-weight: 600; color: var(--awd-text); }
.collab-close { font-size: var(--awd-font-size-title); color: var(--awd-text-3); cursor: pointer; line-height: 1; padding: 4px; }
.collab-close:hover { color: var(--awd-text); }

.collab-tabs { display: flex; border-bottom: 1px solid var(--awd-border); margin-top: 14px; padding: 0 24px; }
.collab-tab {
  padding: 10px 16px; font-size: var(--awd-font-size-body); color: var(--awd-text-2); cursor: pointer;
  border-bottom: 2px solid transparent; margin-bottom: -1px;
}
.collab-tab:hover { color: var(--awd-accent-text); }
.collab-tab.active { color: var(--awd-accent-text); font-weight: 600; border-bottom-color: var(--awd-accent); }

.collab-body { padding: 20px 24px; overflow-y: auto; flex: 1; min-height: 220px; }
.collab-lead { font-size: var(--awd-font-size-body); color: var(--awd-text-2); line-height: 1.7; margin-bottom: 16px; }
.collab-note { font-size: var(--awd-panel-fs); color: var(--awd-text-3); line-height: 1.7; margin-top: 10px; }

.collab-state-row { display: flex; align-items: center; gap: 8px; margin-bottom: 10px; }
.collab-dot { width: 8px; height: 8px; border-radius: 50%; background: var(--awd-warning); flex-shrink: 0; }
.collab-dot-amber { background: var(--awd-warning); }
.collab-dot-blue { background: var(--awd-info); }
.collab-dot-green { background: var(--awd-accent); }
.collab-state-text { font-size: var(--awd-font-size-reading); font-weight: 600; color: var(--awd-text); }
.collab-meta { display: flex; flex-direction: column; gap: 4px; margin-bottom: 16px; }
.collab-meta-line { font-size: var(--awd-font-size-body); color: var(--awd-text-2); word-break: normal; overflow-wrap: anywhere; }

.collab-actions { display: flex; flex-wrap: wrap; gap: 10px; align-items: center; margin-top: 12px; }
.collab-empty-action { display: flex; flex-direction: column; gap: 10px; align-items: flex-start; }
.collab-reconnect { margin-top: 14px; }
.collab-error { font-size: var(--awd-panel-fs); color: var(--awd-danger-text); line-height: 1.7; }
.collab-hint { font-size: var(--awd-panel-fs-meta); color: var(--awd-text-3); line-height: 1.7; }

.collab-field { margin-top: 20px; display: flex; flex-direction: column; gap: 8px; }
.collab-label { font-size: var(--awd-font-size-body); font-weight: 500; color: var(--awd-text); }
.collab-add-row { display: flex; gap: 10px; align-items: center; }
.collab-add-row .awd-input { flex: 1; }

.collab-picker, .collab-role-picker { display: flex; flex-direction: column; gap: 6px; }
.collab-picker-item {
  display: flex; align-items: center; gap: 8px; cursor: pointer;
  padding: 8px 10px; border: 1px solid var(--awd-border); border-radius: var(--awd-radius-md);
}
.collab-picker-item.checked { border-color: var(--awd-accent); background: var(--awd-accent-soft); }
.collab-radio-dot {
  width: 12px; height: 12px; border-radius: 50%; border: 1px solid var(--awd-border-strong);
  background: var(--awd-surface); box-sizing: border-box; flex-shrink: 0;
}
.collab-picker-item.checked .collab-radio-dot { border-color: var(--awd-accent); background: var(--awd-accent); }
.collab-picker-text { font-size: var(--awd-font-size-body); color: var(--awd-text); word-break: normal; overflow-wrap: anywhere; }
.collab-picker-hint { font-size: var(--awd-panel-fs); color: var(--awd-text-3); margin-left: 4px; }

.member-candidate {
  margin-top: 12px; padding: 14px; border: 1px solid var(--awd-border); border-radius: var(--awd-radius-dialog);
  display: flex; flex-direction: column; gap: 10px; background: var(--awd-bg);
}
.member-candidate-head { display: flex; align-items: center; gap: 12px; }
.member-candidate-avatar {
  width: 40px; height: 40px; border-radius: 50%; flex-shrink: 0; overflow: hidden;
}
.member-candidate-initial {
  display: flex; align-items: center; justify-content: center;
  background: var(--awd-accent-soft); color: var(--awd-accent-text);
  font-size: var(--awd-font-size-title); font-weight: 600;
}
.member-candidate-id { display: flex; flex-direction: column; gap: 2px; min-width: 0; }
.member-candidate-name { font-size: var(--awd-font-size-reading); font-weight: 600; color: var(--awd-text); }
.member-candidate-contact { font-size: var(--awd-panel-fs); color: var(--awd-text-3); }

.collab-member-list { display: flex; flex-direction: column; }
.collab-member-row {
  display: flex; align-items: center; justify-content: space-between;
  padding: 10px 0; border-bottom: 1px solid var(--awd-border-subtle);
}
.collab-member-name { font-size: var(--awd-font-size-body); color: var(--awd-text); }
.collab-member-role { font-size: var(--awd-panel-fs); color: var(--awd-text-2); }
.collab-member-role-select { min-width: 112px; font-size: var(--awd-panel-fs); }
.collab-member-remove { font-size: var(--awd-panel-fs); color: var(--awd-danger-text); cursor: pointer; margin-left: 12px; }
.collab-library-remove { display: flex; justify-content: flex-end; margin-top: 8px; }

/* 查不到人的那一块：与候选人卡片同一个盒子形制——两者在同一个位置轮流出现，
   换一种边框会看着像界面跳了一下 */
.collab-notfound {
  margin-top: 12px; padding: 14px; border: 1px solid var(--awd-border); border-radius: var(--awd-radius-dialog);
  display: flex; flex-direction: column; gap: 6px; background: var(--awd-bg);
}
.collab-notfound-title { font-size: var(--awd-font-size-body); font-weight: 600; color: var(--awd-text); }
.collab-invite-block {
  display: flex; flex-direction: column; gap: 6px;
  margin-top: 6px; padding-top: 10px; border-top: 1px solid var(--awd-border);
}
.collab-invite-link-row { display: flex; align-items: center; gap: 12px; }
.collab-invite-link-text {
  flex: 1; font-size: var(--awd-font-size-body); color: var(--awd-text); word-break: break-all;
  background: var(--awd-surface-2); padding: 4px 12px; border-radius: var(--awd-radius-md);
}
.collab-copy-link {
  color: var(--awd-accent-text); font-size: var(--awd-font-size-body); cursor: pointer;
  text-decoration: underline; align-self: flex-start;
}
.collab-help-link { margin-top: 14px; }

.collab-invite-box {
  background: var(--awd-bg); border: 1px solid var(--awd-border); border-radius: var(--awd-radius-dialog); padding: 12px;
}
.collab-invite-text { font-size: var(--awd-font-size-body); color: var(--awd-text); line-height: 1.8; white-space: pre-wrap; }

.awd-input {
  width: 100%; height: var(--awd-control-height); padding: 0 12px; border: 1px solid var(--awd-border-strong);
  border-radius: var(--awd-radius-md); font-size: var(--awd-font-size-body); color: var(--awd-text); box-sizing: border-box;
}
.awd-footer {
  display: flex; justify-content: flex-end; gap: 12px;
  padding: 14px 24px; border-top: 1px solid var(--awd-border-subtle); background: var(--awd-bg);
}
</style>
