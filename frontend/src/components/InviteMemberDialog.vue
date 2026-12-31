<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view v-awd-modal="close" v-if="visible" class="workdeck-dialog-mask awd-scrim" :class="{ 'yield-to-login': loginLayerOpen }" @tap="close">
    <view class="workdeck-dialog" @tap.stop>
      <view class="workdeck-dialog-header">
        <text class="workdeck-dialog-title">{{ $t('version.addPeopleTitle') }}</text>
        <view :title="$t('common.close')" class="modal-close" @tap="close">×</view>
      </view>

      <!-- 只有同事和客户两种邀请方式都可用时才显示切换栏。 -->
      <view v-if="showClientTab" class="dialog-tabs">
        <view
          class="dialog-tab"
          :class="{ active: activeTab === 'MEMBER' }"
          @tap="activeTab = 'MEMBER'"
        >
          {{ $t('version.tabColleague') }}
        </view>
        <!-- 客户凭访问码进案卷只对放进案件库的案卷成立（dev-board#1039）：本机未上云的案卷
             访问码落在本机库里，客户那边没有任何入口够得着，生成出来就是一张废码。
             判据与「同事」页签的轨道同源（NEEDS_LIBRARY = local-mode 且未 linked）；
             后端 inviteClient 同一判据再拦一道。 -->
        <view
          v-if="showClientTab"
          class="dialog-tab"
          :class="{ active: activeTab === 'CLIENT' }"
          @tap="activeTab = 'CLIENT'"
        >
          {{ $t('version.tabClient') }}
        </view>
        <!-- Border bottom line -->
        <view
          class="tab-line"
          :style="{ left: activeTab === 'MEMBER' ? '0%' : '50%', width: showClientTab ? '50%' : '100%' }"
        ></view>
      </view>

      <view class="workdeck-dialog-body">
        <!-- Internal Member Form -->
        <view v-if="activeTab === 'MEMBER'">
          <!-- 轨道还没判定出来（读 local-mode 与案件库状态）：先别把输入框摆出来，
               否则律师会在一个下一秒就要整块换掉的界面上开始打字。 -->
          <text v-if="trackLoading" class="role-hint">{{ $t('version.loadingGeneric') }}</text>

          <!-- 待放进案件库：桌面端单机装机的本机用户表里只有本机账号，同事一个都不在，
               在这里加谁都没有意义。先给「放进团队案件库」这一步。 -->
          <template v-else-if="needsLibrary">
            <text class="needs-library-lead">{{ $t('version.peopleNeedLinkFirst') }}</text>
            <view v-if="canShareToLibrary" class="needs-library-action">
              <text class="role-hint">{{ $t('version.addToOfficialLibraryNote') }}</text>
              <view
                class="workdeck-btn workdeck-btn-primary needs-library-btn"
                :class="{ disabled: sharing }"
                @tap="onShareToLibrary"
              >{{ sharing ? $t('version.processingEllipsis') : $t('version.addToOfficialLibraryTitle') }}</view>
            </view>
            <text v-else class="role-hint">{{ $t('version.noLibraryAvailableNote') }}</text>
            <text class="role-hint">{{ $t('version.clientNeedsLibraryHint') }}</text>
            <text v-if="errorMessage" class="form-error">{{ errorMessage }}</text>
            <!-- 连着多于一条云端连接被拒：就地列出这几条供断开，不自动选、不自动断开（问题 126，dev-board#1713） -->
            <LibraryConnectionList
              v-if="tooManyLibraries"
              :connections="connections"
              :official-server-url="officialServerUrl"
              @disconnected="onLibraryDisconnected"
            />
            <!-- 云端写权限门禁拒绝（kind=CLOUD_RECONNECT_REQUIRED）：律师自己点重新连接，不自动重连（问题 126/127） -->
            <view
              v-if="reconnectNeeded && errorMessage"
              class="workdeck-btn workdeck-btn-secondary needs-library-btn"
              :class="{ disabled: sharing }"
              @tap="onReconnectCloud"
            >{{ $t('version.reconnectCloud') }}</view>
            <!-- 只剩一条连接也列出来：重新连接还不管用时，律师能断开它再放进去（教程第 11 集） -->
            <LibraryConnectionList
              v-if="reconnectNeeded && errorMessage && !tooManyLibraries && connections.length"
              :connections="connections"
              :official-server-url="officialServerUrl"
              @disconnected="onLibraryDisconnected"
            />
          </template>

          <template v-else>
            <view class="form-group">
              <text class="form-label">{{ $t('version.accountLabel') }}</text>
              <input
                class="workdeck-input"
                v-model="identifier"
                :placeholder="$t('version.colleagueIdentifierPlaceholder')"
                :focus="activeTab === 'MEMBER'"
              />

              <!-- 结果区：就地显示，一律不走 uni.showToast。
                   （toast 的层级问题已在 App.vue 修掉，但「查到谁了」这种要核对的信息
                   本来就该留在眼前，不该两秒后自己消失。） -->
              <view class="lookup-result">
                <text v-if="lookupBusy" class="lookup-hint">{{ $t('version.lookingUp') }}</text>

                <view v-else-if="candidate" class="member-candidate">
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
                  <text v-if="candidate.alreadyMember" class="lookup-hint">
                    {{ $t('version.alreadyInCaseFileAs', { role: roleLabel(candidate.currentRole) }) }}
                  </text>
                </view>

                <!-- 查不到人分三态（后端 data.reason，见 utils/memberLookup.js 的
                     notFoundPresentation）：还没注册就给邀请链接，不在同一律所/团队、
                     或自己还没加入团队，给的是「去团队设置」——那两种情况把邀请链接
                     发过去也没用，对方早就注册过了。 -->
                <view v-else-if="notFoundMessage" class="lookup-notfound">
                  <text class="lookup-notfound-title">{{ $t(notFound.titleKey) }}</text>
                  <text class="lookup-hint">{{ notFoundMessage }}</text>

                  <text
                    v-if="notFound.action === 'TEAM_SETTINGS'"
                    class="copy-link"
                    @tap="goTeamSettings"
                  >{{ $t('version.goTeamSettings') }}</text>

                  <text v-else-if="!inviteOpen" class="copy-link" @tap="inviteOpen = true">{{ $t('version.goInvite') }}</text>

                  <view v-else class="invite-block">
                    <text class="form-label">{{ $t('version.inviteLinkLabel') }}</text>
                    <view class="invite-link-row">
                      <text class="invite-link-text" selectable>{{ inviteLink }}</text>
                      <text class="copy-link" @tap="copyInviteLink">{{ $t('version.copyLink') }}</text>
                    </view>
                    <text v-if="linkCopied" class="copied-inline">{{ $t('version.copiedInline') }}</text>
                    <text class="role-hint">{{ $t('version.inviteLinkNote') }}</text>

                    <!-- 云端轨额外给整段加入说明：同事装好之后还要从团队案件库把这份
                         案卷取到本机，那几步只有这段话讲得清。本机轨没有这一步。 -->
                    <template v-if="isCloudTrack">
                      <text class="form-label invite-text-label">{{ $t('version.inviteInstructionsLabel') }}</text>
                      <view class="invite-desc-box"><text class="invite-desc">{{ inviteText }}</text></view>
                      <text class="copy-link" @tap="copyInviteText">{{ $t('version.copyThisText') }}</text>
                      <text v-if="textCopied" class="copied-inline">{{ $t('version.copiedInline') }}</text>
                    </template>
                  </view>
                </view>

                <text v-else-if="!errorMessage" class="lookup-hint">{{ $t('version.addColleagueByContactNote') }}</text>
              </view>
            </view>

            <!-- 角色单选：只有真查到一个还不在案卷里的人时才有意义 -->
            <view v-if="canSubmit" class="form-group">
              <text class="form-label">{{ $t('version.memberPermissionLabel') }}</text>
              <view class="role-options">
                 <view
                   v-for="r in ASSIGNABLE_ROLES"
                   :key="r.value"
                   class="role-option"
                   :class="{ active: role === r.value }"
                   :title="r.hint"
                   @tap="role = r.value"
                 >
                   <view class="role-dot"></view>
                   <text>{{ r.label }}</text>
                 </view>
              </view>
              <text class="role-hint">{{ currentRoleHint }}</text>
            </view>

            <!-- 本机轨（自建多用户服务器）加的是本机这份案卷的参与人；案卷同时放进过
                 团队案件库时，库那边的名单是另一张表，不再加一次同事就取不到案卷。
                 云端轨不显示这句——那时加的就是库里那张表本身。 -->
            <text v-if="showDualTrackHint" class="role-hint">
              {{ $t('version.localMemberDualTrackHint') }}
            </text>

            <text v-if="addedName" class="added-inline">{{ $t('version.addedPerson', { name: addedName }) }}</text>
            <text v-if="errorMessage" class="form-error">{{ errorMessage }}</text>
          </template>
        </view>

        <!-- External Client Form -->
        <view v-else>
           <view class="invite-desc-box">
             <text class="invite-desc">{{ $t('version.clientInviteDesc') }}</text>
           </view>

           <view v-if="!clientInviteCode">
               <view class="form-group">
                 <text class="form-label">{{ $t('version.clientNameLabel') }}</text>
                 <input
                   class="workdeck-input"
                   v-model="clientName"
                   :placeholder="$t('version.clientNamePlaceholder')"
                 />
               </view>
               <!-- 默认签具名码：项目沟通只认具名码（通用码是持码人共用的一个身份）。要通用码须明确勾选（B4） -->
               <text v-if="!clientGeneric && !clientName.trim()" class="code-tip">{{ $t('version.clientNameRequired') }}</text>
               <view class="history-option" :class="{ selected: clientGeneric }" role="checkbox" :aria-checked="clientGeneric" @tap="clientGeneric = !clientGeneric">
                 <text class="history-dot" aria-hidden="true">{{ clientGeneric ? '☑' : '☐' }}</text>
                 <text>{{ $t('version.clientGenericOption') }}</text>
               </view>
               <text v-if="clientGeneric" class="code-tip">{{ $t('version.clientChatNeedsName') }}</text>
               <!-- 项目沟通里客户能看到的消息范围（B4）：默认只看加入之后，开放此前消息须明确选择 -->
               <view class="form-group" role="radiogroup" :aria-label="$t('version.clientChatHistoryLabel')">
                 <text class="form-label">{{ $t('version.clientChatHistoryLabel') }}</text>
                 <view class="history-option" :class="{ selected: !clientShareHistory }" role="radio" :aria-checked="!clientShareHistory" @tap="clientShareHistory = false">
                   <text class="history-dot" aria-hidden="true">{{ clientShareHistory ? '○' : '●' }}</text>
                   <text>{{ $t('version.clientChatHistoryAfter') }}</text>
                 </view>
                 <view class="history-option" :class="{ selected: clientShareHistory }" role="radio" :aria-checked="clientShareHistory" @tap="clientShareHistory = true">
                   <text class="history-dot" aria-hidden="true">{{ clientShareHistory ? '●' : '○' }}</text>
                   <text>{{ $t('version.clientChatHistoryAll') }}</text>
                 </view>
               </view>
           </view>

           <view v-else class="code-result-box">
               <text class="code-label">{{ $t('version.accessCodeLabel') }}</text>
               <view class="code-display-row">
                   <text class="code-text">{{ clientInviteCode }}</text>
                   <text class="copy-link" @tap="copyClientCode">{{ $t('version.copy') }}</text>
               </view>
               <!-- 云端轨（dev-board#1050）：码由案件库签发，客户打开案件库托管的门户，
                    链接里的码放在 #code= 里（不进服务器日志）。本机轨（自建服务器）没有门户地址。 -->
               <template v-if="clientPortalLinkText">
                   <text class="code-label">{{ $t('version.clientPortalLinkLabel') }}</text>
                   <view class="code-display-row">
                       <text class="invite-link-text" selectable>{{ clientPortalLinkText }}</text>
                   </view>
               </template>
               <text v-if="clientExpiryDate" class="code-tip">{{ $t('version.clientCodeExpires', { date: clientExpiryDate }) }}</text>
               <text class="code-tip">{{ clientHistoryResult }}</text>
               <text class="code-tip">{{ clientPortalLinkText ? $t('version.clientPortalAccessCodeTip') : $t('version.accessCodeTip') }}</text>
               <view v-if="clientPortalLinkText" class="code-actions-row">
                   <text class="copy-link" @tap="copyClientInvite">{{ $t('version.clientCopyInvite') }}</text>
                   <text v-if="isCloudTrack && clientUserId != null" class="copy-link danger-link" @tap="revokeClientCode">{{ $t('version.revokeClientCode') }}</text>
               </view>
           </view>
        </view>
      </view>

      <view class="workdeck-dialog-footer">
        <view class="workdeck-btn workdeck-btn-secondary" @tap="close">{{ $t('common.cancel') }}</view>

        <block v-if="activeTab === 'MEMBER'">
            <view
              v-if="!trackLoading && !needsLibrary"
              class="workdeck-btn workdeck-btn-primary"
              :class="{ disabled: loading || !canSubmit }"
              @tap="submitMemberInvite"
            >
                {{ loading ? $t('version.processingEllipsis') : $t('version.addAction') }}
            </view>
        </block>
        <block v-else>
            <view v-if="!clientInviteCode" class="workdeck-btn workdeck-btn-primary" @tap="generateClientCode" :class="{ disabled: loading || !canGenerateClientCode }" :aria-disabled="loading || !canGenerateClientCode">
                {{ loading ? $t('version.generatingEllipsis') : $t('version.generateAccessCode') }}
            </view>
            <view v-else class="workdeck-btn workdeck-btn-primary" @tap="close">{{ $t('common.done') }}</view>
        </block>
      </view>
    </view>
  </view>
</template>

<script>
import { personalName } from '@/utils/editorAuthor.js'
import { errorText } from '@/utils/errorToast.js'
import {
  addProjectMember, lookupProjectMember, inviteClient,
  getCloudStatus, getOfficialCloud, listCloudConnections,
  shareProjectToCloud, addCloudMember, lookupCloudMember,
  inviteCloudClient, removeCloudMember, reconnectOfficialCloud,
} from '@/services/api.js'
import { ASSIGNABLE_ROLES, roleLabel } from '@/config/memberRoles.js'
import AvatarInitial from '@/components/account/AvatarInitial.vue'
import { getAppLanguage } from '@/utils/appLanguage.js'
import { siteBaseUrl } from '@/utils/siteLinks.js'
import { shareProjectToLibrary, needsCloudReconnect, reconnectRequiredMessage } from '@/utils/cloudShare.js'
import { showLargeFileBackupBlock } from '@/utils/largeFileBackup.js'
import { PROJECT_MEMBERS_CHANGED } from '@/utils/projectSharing.js'
import { requireAccount, accountLoginOpen } from '@/utils/requireAccount.js'
import { readLocalMode } from '@/services/accountProfile.js'
import LibraryConnectionList from '@/components/collab/LibraryConnectionList.vue'
import {
  TRACK, resolveTrack, isWorthLooking, lookupIdentifier, inviteLinkFor, notFoundPresentation,
  clientPortalLink, expiryDate,
} from '@/utils/memberLookup.js'

const LOOKUP_DEBOUNCE_MS = 500

export default {
  name: 'InviteMemberDialog',
  components: { AvatarInitial, LibraryConnectionList },
  props: {
    visible: {
      type: Boolean,
      default: false
    },
    projectId: {
      type: [Number, String],
      required: true
    },
    // 宿主已经拉过的云端状态（形状同 CollabDialog 的 cloud prop：{linked, ...}）。
    // 不传就自己调 getCloudStatus——项目列表页没有这个状态，弹窗不能因此瘫掉。
    cloud: {
      type: Object,
      default: null
    },
    // 下面两个只用于云端轨的「发给同事的加入说明」（同 CollabDialog.inviteText）
    projectName: {
      type: String,
      default: ''
    },
    inviterName: {
      type: String,
      default: ''
    },
    // C45: 「邀请客户」 opens on the 客户 tab ('CLIENT'); everything else on 所里同事
    initialTab: {
      type: String,
      default: 'MEMBER'
    }
  },
  emits: ['update:visible', 'close', 'success'],
  // 工作台 provide 的离开出口（先落盘再 reLaunch）与设置标签入口；挂在项目列表页时为 null
  inject: { leaveWorkbench: { default: null }, openSettingsTab: { default: null } },
  data() {
    return {
      activeTab: 'MEMBER', // 'MEMBER' | 'CLIENT'
      identifier: '',
      role: 'PARTICIPANT',
      clientName: '',
      clientShareHistory: false,
      clientGeneric: false,
      clientHistoryEcho: null,
      clientInviteCode: '',
      // 云端轨签码回执（dev-board#1050）：门户地址、有效期、案件库那一侧的客户用户 id（撤销用）
      clientPortalUrl: '',
      clientExpiresAt: '',
      clientUserId: null,
      loading: false,
      // ---- 轨道 ----
      track: '',
      trackLoading: false,
      linked: false,
      connections: [],
      officialAvailable: false,
      // 只用来在「连着多个案件库」的列表里标出哪条是官方的
      officialServerUrl: '',
      // 连着多于一条连接、「放进团队案件库」被拒：就地列出连接供断开
      tooManyLibraries: false,
      sharing: false,
      // ---- 边输入边查 ----
      // 递增序号：快速改输入时，早发出的请求可能后回来，旧回包不能覆盖新结果
      lookupSeq: 0,
      lookupBusy: false,
      candidate: null,
      avatarBroken: false,
      notFoundMessage: '',
      // 后端给的拒绝理由（NOT_REGISTERED / NOT_IN_ORG / REQUESTER_NO_TEAM）。
      // 老服务端不回这个字段，空串就落回今天的「还没有这个账户 + 去邀请」。
      notFoundReason: '',
      // ---- 就地反馈 ----
      errorMessage: '',
      // 放进案件库被云端写权限门禁拒绝：errorMessage 里是后端原话，这里决定要不要给「重新连接云端」
      reconnectNeeded: false,
      // 律师已经明确重新连接过：重放还被拒就换一句话，不原样重显
      reconnectAttempted: false,
      addedName: '',
      inviteOpen: false,
      linkCopied: false,
      textCopied: false,
      ASSIGNABLE_ROLES
    }
  },
  computed: {
    // 登录层（z-index 9990）开着时本弹窗（9999）整块收起让路，登录完自己回来
    loginLayerOpen() {
      return accountLoginOpen.value
    },
    isCloudTrack() {
      return this.track === TRACK.CLOUD
    },
    needsLibrary() {
      return this.track === TRACK.NEEDS_LIBRARY
    },
    // 轨道未判定时也先不给：判定出 NEEDS_LIBRARY 再把页签收回去会闪一下
    showClientTab() {
      return !this.trackLoading && !!this.track && !this.needsLibrary
    },
    // 本机既没有官方案件库也没有任何连接时，这份案卷放不进任何地方，按钮不给
    canShareToLibrary() {
      return this.officialAvailable || this.connections.length > 0
    },
    canSubmit() {
      return !!(this.candidate && !this.candidate.alreadyMember)
    },
    notFound() {
      return notFoundPresentation(this.notFoundReason)
    },
    showDualTrackHint() {
      return this.track === TRACK.LOCAL && this.linked
    },
    clientPortalLinkText() {
      return clientPortalLink(this.clientPortalUrl, this.clientInviteCode)
    },
    // A named code unless the lawyer explicitly asked for a shared one (which cannot be used for project chat).
    canGenerateClientCode() { return this.clientGeneric || !!this.clientName.trim() },
    clientHistoryResult() {
        if (this.clientHistoryEcho === true) return this.$t('version.clientChatHistoryResultAll')
        if (this.clientHistoryEcho === false || !this.clientShareHistory) return this.$t('version.clientChatHistoryResultAfter')
        return this.$t('version.clientChatHistoryNotApplied')
    },
    clientExpiryDate() {
      return expiryDate(this.clientExpiresAt)
    },
    currentRoleHint() {
      const r = ASSIGNABLE_ROLES.find((x) => x.value === this.role)
      return r ? r.hint : ''
    },
    inviteLink() {
      return inviteLinkFor(siteBaseUrl(), getAppLanguage())
    },
    // 与 CollabDialog.inviteText 同源同键：有/无邀请人分两个键，
    // 英文人名后要空格，单键拼 {inviter} 在两种语言里无法同时成立。
    inviteText() {
      // 打码手机号/邮箱不当邀请人名字：这段话会被复制发给同事（dev-board#2167）
      const inviter = personalName(this.inviterName)
      return inviter
        ? this.$t('version.inviteTextOfficial', { inviter, project: this.projectName })
        : this.$t('version.inviteTextOfficialNoInviter', { project: this.projectName })
    }
  },
  watch: {
    showClientTab(val) {
      if (val && this._wantClientTab) { this.activeTab = 'CLIENT'; this._wantClientTab = false }
    },
    visible(val) {
      if (val) {
        // Reset state on open
        this.activeTab = 'MEMBER'
        // C45: the 客户 tab only exists once the track is known; switch to it then (see the showClientTab watcher)
        this._wantClientTab = this.initialTab === 'CLIENT'
        if (this._wantClientTab && this.showClientTab) { this.activeTab = 'CLIENT'; this._wantClientTab = false }
        this.identifier = ''
        this.role = 'PARTICIPANT'
        this.clientName = ''
        this.clientShareHistory = false
        this.clientGeneric = false
        this.clientHistoryEcho = null
        this.clientInviteCode = ''
        this.clientPortalUrl = ''
        this.clientExpiresAt = ''
        this.clientUserId = null
        this.loading = false
        this.sharing = false
        this.errorMessage = ''
        this.tooManyLibraries = false
        this.reconnectAttempted = false
        this.addedName = ''
        this.clearLookupResult()
        this.resolveTrackState()
      } else {
        this.cancelPendingLookup()
      }
    },
    identifier(val) {
      // 值一变先把上一次的结果清掉：留着旧人卡的话，律师改了号码却仍看着上一个人，
      // 点「加进来」加的是他没打算加的那个。
      this.clearLookupResult()
      this.cancelPendingLookup()
      if (!isWorthLooking(val)) return
      this._lookupTimer = setTimeout(() => this.runLookup(val), LOOKUP_DEBOUNCE_MS)
    }
  },
  beforeUnmount() {
    this.cancelPendingLookup()
  },
  methods: {
    roleLabel,
    close() {
      this.$emit('update:visible', false)
      this.$emit('close')
    },
    cancelPendingLookup() {
      if (this._lookupTimer) {
        clearTimeout(this._lookupTimer)
        this._lookupTimer = null
      }
    },
    clearLookupResult() {
      // 序号也要推进：已经在飞的那个请求回来时要被当成过期结果丢掉
      this.lookupSeq += 1
      this.lookupBusy = false
      this.candidate = null
      this.avatarBroken = false
      this.notFoundMessage = ''
      this.notFoundReason = ''
      this.errorMessage = ''
      this.addedName = ''
      this.inviteOpen = false
      this.linkCopied = false
      this.textCopied = false
    },
    /**
     * 判定这次该走哪条轨（三态见 utils/memberLookup.js 的 TRACK）。
     * forceFetch：刚「放进案件库」完，宿主传进来的 cloud prop 还是旧的，必须重拉。
     */
    async resolveTrackState({ forceFetch = false } = {}) {
      this.trackLoading = true
      try {
        const localMode = await readLocalMode()
        let linked = false
        if (this.cloud && !forceFetch) {
          linked = !!this.cloud.linked
        } else {
          try {
            const res = await getCloudStatus(this.projectId)
            linked = !!(res && res.data && res.data.linked)
          } catch (e) {
            linked = false
          }
        }
        this.linked = linked
        this.track = resolveTrack({ localMode, linked })
        if (this.track === TRACK.NEEDS_LIBRARY) await this.loadLibraryOptions()
      } finally {
        this.trackLoading = false
      }
    },
    // 「放进团队案件库」按钮要不要给：官方案件库可得，或本机已经连过库。
    // 两个请求各自失败各自退成「没有」，不互相拖累。
    async loadLibraryOptions() {
      try {
        const res = await listCloudConnections()
        this.connections = (res && res.data && res.data.connections) || []
      } catch (e) {
        this.connections = []
      }
      try {
        const res = await getOfficialCloud()
        this.officialAvailable = !!(res && res.data && res.data.available)
        this.officialServerUrl = (res && res.data && res.data.serverUrl) || ''
      } catch (e) {
        this.officialAvailable = false
        this.officialServerUrl = ''
      }
    },
    async onShareToLibrary() {
      if (this.sharing) return
      // 没有配置好的案件库连接、要走官方案件库：先就地登录 产品账户
      // （登录后置，dev-board#1046）。取消就停在原地
      if (!this.connections.length && this.officialAvailable
          && !(await requireAccount({ reason: 'team' }))) return
      this.sharing = true
      this.errorMessage = ''
      this.reconnectNeeded = false
      try {
        const res = await shareProjectToLibrary({
          projectId: this.projectId,
          connections: this.connections,
          share: shareProjectToCloud,
        })
        if (!res.ok) {
          this.errorMessage = this.$t('version.tooManyLibraries')
          this.tooManyLibraries = true
          return
        }
        this.tooManyLibraries = false
        uni.showToast({ title: this.$t('version.sharedToLibrary'), icon: 'none' })
        this.$emit('success')
        await this.resolveTrackState({ forceFetch: true })
      } catch (e) {
        this.reconnectNeeded = needsCloudReconnect(e)
        // C41: large/AV files with backup off: the lasting dialog with the switch (this dialog closes first)
        if (!this.reconnectNeeded && showLargeFileBackupBlock(e, (k) => this.$t(k), null, { share: true, beforeOpen: () => this.close() })) return
        this.errorMessage = this.reconnectNeeded
          ? reconnectRequiredMessage(e, this.reconnectAttempted, (k) => this.$t(k))
          : (e && e.message) || this.$t('version.shareToLibraryFailed')
      } finally {
        this.sharing = false
      }
    },
    // 「重新连接云端」：走明确重连接口（指纹没变也换新令牌），连好后重放一次「放进团队案件库」
    async onReconnectCloud() {
      if (this.sharing) return
      this.sharing = true
      try {
        await reconnectOfficialCloud()
      } catch (e) {
        this.errorMessage = (e && e.message) || this.$t('version.connectFailed')
        return
      } finally {
        this.sharing = false
      }
      this.reconnectAttempted = true
      await this.loadLibraryOptions()
      await this.onShareToLibrary()
    },
    // 断开了一条：重读连接；剩不到两条就收起列表，律师自己再点「放进团队案件库」（不自动放）
    async onLibraryDisconnected() {
      await this.loadLibraryOptions()
      if (this.connections.length <= 1) {
        this.tooManyLibraries = false
        this.errorMessage = ''
      }
    },
    async runLookup(rawValue) {
      const seq = ++this.lookupSeq
      this.lookupBusy = true
      try {
        const id = lookupIdentifier(rawValue)
        const res = this.isCloudTrack
          ? await lookupCloudMember(this.projectId, id)
          : await lookupProjectMember(this.projectId, id)
        if (seq !== this.lookupSeq) return
        const person = (res && res.data) || {}
        if (person.found) {
          this.candidate = person
          this.avatarBroken = false
        } else {
          // 「这个号还没人用过」是正常结果（后端 code=0），就地显示那句话
          this.notFoundMessage = person.message || this.$t('version.colleagueNotFound')
          this.notFoundReason = person.reason || ''
        }
      } catch (e) {
        if (seq !== this.lookupSeq) return
        // 含限频（「查找同事过于频繁」）：这一条是真的出了状况，红字说清楚
        this.errorMessage = (e && e.message) || this.$t('version.lookupFailed')
      } finally {
        if (seq === this.lookupSeq) this.lookupBusy = false
      }
    },
    async submitMemberInvite() {
       if (this.loading || !this.canSubmit) return
       this.loading = true
       this.errorMessage = ''
       try {
         const id = lookupIdentifier(this.identifier)
         if (this.isCloudTrack) await addCloudMember(this.projectId, id, this.role)
         else await addProjectMember(this.projectId, id, this.role)
         this.addedName = this.candidate.displayName || this.candidate.maskedContact || id
         uni.showToast({ title: this.$t('version.addedSuccess'), icon: 'success' })
         // 欢迎页的项目列表也从这里加人，不走工作台的 loadProjectMembers：开着的记忆页靠这一声马上显示共享提示
         uni.$emit(PROJECT_MEMBERS_CHANGED, { projectId: this.projectId })
         this.$emit('success')
         // 先让「已把某某加进来」这一行留在眼前一拍再关：立刻关掉的话，这次动作
         // 唯一的回执就只剩那个两秒后自己消失的 toast，正是这次要修的那种「没反应」。
         // loading 有意不在这里放开：放开的话这 900ms 里主按钮又变回可点，
         // 手快的人能把同一个人加两次。
         setTimeout(() => this.close(), 900)
       } catch (e) {
         this.errorMessage = (e && e.message) || this.$t('version.addMemberFailed')
         this.loading = false
       }
    },
    /**
     * 「去团队设置」：设置页的「团队」分区，深链 `?nav=team`——nav key 与
     * AdminPane 里「账户与用量」那条「前往团队」（onNavTap({ key: 'team' })）同一个，
     * 深链形制同仓里既有的 `/pages/admin/admin?nav=account`（MarketPane 那几处）。
     *
     * 这个弹窗挂在两处：项目列表页（工作台之外，照「个人中心」按钮的既有形制用
     * navigateTo，设置页看完能退回列表），以及工作台成员堆栈的「+」——工作台里设置是
     * 一个标签，直接开标签、不离开工作台（dev-board#582）；leaveWorkbench 只剩兜底。
     */
    goTeamSettings() {
      this.close()
      if (this.openSettingsTab) return this.openSettingsTab({ nav: 'team' })
      const url = '/pages/admin/admin?nav=team'
      if (this.leaveWorkbench) this.leaveWorkbench(url)
      else uni.navigateTo({ url })
    },
    copyInviteLink() {
      uni.setClipboardData({
        data: this.inviteLink,
        success: () => { this.linkCopied = true },
      })
    },
    copyInviteText() {
      uni.setClipboardData({
        data: this.inviteText,
        success: () => { this.textCopied = true },
      })
    },
    async generateClientCode() {
        if (this.loading || !this.canGenerateClientCode) return
        this.loading = true
        try {
            // 云端轨：案卷在团队案件库里，码必须由案件库签（客户登录的是案件库的门户，
            // 本机签的码案件库上不存在）；本机轨（自建服务器）照旧打本机接口
            const res = this.isCloudTrack
              ? await inviteCloudClient(this.projectId, this.clientGeneric ? '' : this.clientName, this.clientShareHistory)
              : await inviteClient(this.projectId, this.clientGeneric ? '' : this.clientName, this.clientShareHistory)
            if (res.code === 0 && res.data && res.data.accessCode) {
                this.clientInviteCode = res.data.accessCode
                this.clientPortalUrl = res.data.clientUrl || ''
                this.clientExpiresAt = res.data.expiresAt || ''
                this.clientUserId = res.data.clientUserId != null ? res.data.clientUserId : null
                // 服务端回显才算执行了这次选择；老案件库不回显，按「只看加入之后」处理
                this.clientHistoryEcho = typeof res.data.shareHistory === 'boolean' ? res.data.shareHistory : null
            } else {
                throw new Error(this.$t('version.generateFailed'))
            }
        } catch (e) {
            uni.showToast({ title: errorText(e, this.$t('version.generateFailed')), icon: 'none' })
        } finally {
            this.loading = false
        }
    },
    copyClientInvite() {
        const date = this.clientExpiryDate
        const text = date
          ? this.$t('version.clientInviteShareText', { link: this.clientPortalLinkText, code: this.clientInviteCode, date })
          : this.$t('version.clientInviteShareTextNoDate', { link: this.clientPortalLinkText, code: this.clientInviteCode })
        uni.setClipboardData({
            data: text,
            success: () => {
                uni.showToast({ title: this.$t('common.copied'), icon: 'success' })
            }
        })
    },
    // 撤销 = 在案件库上把这个客户用户移出案卷；案件库移出 CLIENT 时连带作废他名下的码
    revokeClientCode() {
        if (this.clientUserId == null) return
        uni.showModal({
            title: this.$t('version.revokeClientCode'),
            content: this.$t('version.revokeClientCodeConfirm'),
            success: async (r) => {
                if (!r.confirm) return
                try {
                    await removeCloudMember(this.projectId, this.clientUserId)
                    uni.showToast({ title: this.$t('version.revokedClientCode'), icon: 'none' })
                    this.clientInviteCode = ''
                    this.clientPortalUrl = ''
                    this.clientExpiresAt = ''
                    this.clientUserId = null
                    this.$emit('success')
                } catch (e) {
                    uni.showToast({ title: errorText(e, this.$t('version.revokeFailed')), icon: 'none' })
                }
            }
        })
    },
    copyClientCode() {
        if (!this.clientInviteCode) return
        uni.setClipboardData({
            data: this.clientInviteCode,
            success: () => {
                uni.showToast({ title: this.$t('common.copied'), icon: 'success' })
            }
        })
    }
  }
}
</script>

<style scoped>
.code-actions-row { display: flex; gap: 16px; margin-top: 10px; }
.danger-link { color: var(--awd-danger-text); }
/* Workdeck Dialog Styles + Specifics */
.workdeck-dialog-mask {
  position: fixed;
  top: 0; left: 0; right: 0; bottom: 0;
  background-color: var(--awd-overlay);
  display: flex;
  align-items: center;
  justify-content: center;
  z-index: 9999;
  backdrop-filter: blur(var(--awd-blur-scrim));
}
.yield-to-login {
  visibility: hidden;
}

.workdeck-dialog {
  width: 618px; /* Golden Ratio */
  background: var(--awd-surface);
  border-radius: var(--awd-radius-dialog);
  box-shadow: var(--awd-shadow-lg);
  display: flex;
  flex-direction: column;
  overflow: hidden;
  box-sizing: border-box;
}

.workdeck-dialog-header {
  padding: 24px 32px 0;
  position: relative;
  display: flex;
  justify-content: space-between;
  align-items: center;
}

.workdeck-dialog-title {
  font-size: var(--awd-font-size-title);
  font-weight: 600;
  color: var(--awd-text);
}

.modal-close {
  font-size: var(--awd-font-size-title);
  color: var(--awd-text-3);
  cursor: pointer;
  line-height: 1;
  padding: 4px;
}

.modal-close:hover {
  color: var(--awd-text);
}

/* Tabs */
.dialog-tabs {
  display: flex;
  position: relative;
  border-bottom: 1px solid var(--awd-border);
  margin-top: 16px;
}

.dialog-tab {
  flex: 1;
  text-align: center;
  padding: 12px 0;
  font-size: var(--awd-font-size-reading);
  color: var(--awd-text-2);
  cursor: pointer;
  font-weight: 500;
  transition: all 0.2s;
}

.dialog-tab:hover {
  color: var(--awd-accent-text);
  background: var(--awd-bg);
}

.dialog-tab.active {
  color: var(--awd-accent-text);
  font-weight: 600;
}

.tab-line {
  position: absolute;
  bottom: 0;
  height: 2px;
  background: var(--awd-accent);
  width: 50%;
  transition: left 0.3s ease;
}

.workdeck-dialog-body {
  padding: 24px 32px;
  min-height: 200px;
}

.form-group {
  margin-bottom: 20px;
}

.form-label {
  display: block;
  font-size: var(--awd-font-size-body);
  font-weight: 500;
  color: var(--awd-text);
  margin-bottom: 8px;
}

.workdeck-input {
  width: 100%;
  height: var(--awd-control-height);
  padding: 0 12px;
  border: 1px solid var(--awd-border-strong);
  border-radius: var(--awd-radius-md);
  font-size: var(--awd-font-size-body);
  color: var(--awd-text);
  transition: all 0.2s;
  box-sizing: border-box;
}

.workdeck-input:focus {
  border-color: var(--awd-accent);
  outline: none;
  box-shadow: 0 0 0 var(--awd-focus-width) var(--awd-accent-wash);
}

/* ---- 查人结果区 ---- */
.lookup-result {
  margin-top: 10px;
  min-height: 20px;
}

.lookup-hint {
  display: block;
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
  line-height: 1.6;
}

.member-candidate {
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-dialog);
  padding: 12px;
  background: var(--awd-bg);
}

.member-candidate-head {
  display: flex;
  align-items: center;
  gap: 10px;
}

.member-candidate-avatar {
  width: 36px;
  height: 36px;
  border-radius: 50%;
  flex-shrink: 0;
}

.member-candidate-initial {
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--awd-accent-soft);
  color: var(--awd-accent-text);
  font-size: var(--awd-font-size-reading);
  font-weight: 600;
}

.member-candidate-id {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.member-candidate-name {
  font-size: var(--awd-font-size-body);
  font-weight: 600;
  color: var(--awd-text);
}

.member-candidate-contact {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
}

.lookup-notfound {
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-dialog);
  padding: 12px;
  background: var(--awd-bg);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.lookup-notfound-title {
  font-size: var(--awd-font-size-body);
  font-weight: 600;
  color: var(--awd-text);
}

.invite-block {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin-top: 6px;
  padding-top: 10px;
  border-top: 1px solid var(--awd-border);
}

.invite-link-row {
  display: flex;
  align-items: center;
  gap: 12px;
}

.invite-link-text {
  flex: 1;
  font-size: var(--awd-font-size-body);
  color: var(--awd-text);
  background: var(--awd-surface-2);
  padding: 6px 10px;
  border-radius: var(--awd-radius-md);
  word-break: break-all;
  user-select: text;
}

.invite-text-label {
  margin-top: 8px;
}

.copied-inline {
  display: block;
  font-size: var(--awd-panel-fs);
  color: var(--awd-accent-text);
}

.added-inline {
  display: block;
  font-size: var(--awd-font-size-body);
  color: var(--awd-accent-text);
  margin-top: 8px;
}

.form-error {
  display: block;
  font-size: var(--awd-font-size-body);
  color: var(--awd-danger-text);
  margin-top: 8px;
  line-height: 1.6;
}

/* ---- 待放进案件库 ---- */
.needs-library-lead {
  display: block;
  font-size: var(--awd-font-size-body);
  color: var(--awd-text);
  line-height: 1.7;
  margin-bottom: 12px;
}

.needs-library-action {
  display: flex;
  flex-direction: column;
  gap: 12px;
  align-items: flex-start;
}

.needs-library-btn {
  align-self: flex-start;
}

/* Role Options */
.role-options {
  display: flex;
  gap: 16px;
}

.role-option {
  display: flex;
  align-items: center;
  gap: 6px;
  cursor: pointer;
  padding: 6px 12px;
  border-radius: 999px;
  border: 1px solid var(--awd-border);
  font-size: var(--awd-font-size-body);
  color: var(--awd-text-2);
  transition: all 0.2s;
}

.role-option:hover {
  border-color: var(--awd-border-strong);
  background: var(--awd-bg);
}

.role-option.active {
  border-color: var(--awd-accent);
  background: var(--awd-bg);
  color: var(--awd-accent-text);
}

.role-dot {
  width: 14px;
  height: 14px;
  border-radius: 50%;
  border: 1px solid var(--awd-border-strong);
  background: var(--awd-surface);
  position: relative;
}

.role-option.active .role-dot {
  border-color: var(--awd-accent);
  background: var(--awd-accent);
}

.role-option.active .role-dot::after {
  content: '';
  position: absolute;
  top: 4px; left: 4px; right: 4px; bottom: 4px;
  background: var(--awd-surface);
  border-radius: 50%;
}

/* Client Invite */
.invite-desc-box {
  background: var(--awd-bg);
  padding: 12px;
  border-radius: var(--awd-radius-dialog);
  margin-bottom: 20px;
}

.invite-desc {
  font-size: var(--awd-font-size-body);
  color: var(--awd-text-2);
  line-height: 1.6;
  white-space: pre-wrap;
}

.role-hint {
  display: block;
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-3);
  margin-top: 8px;
  line-height: 1.6;
}

.code-tip {
  display: block;
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-3);
  line-height: 1.6;
  margin-top: 12px;
}

.code-result-box {
  text-align: center;
  padding: 20px 0;
}

.code-label {
  font-size: var(--awd-font-size-body);
  color: var(--awd-text-2);
  margin-bottom: 8px;
  display: block;
}

.code-display-row {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 12px;
}

.code-text {
  font-family: monospace;
  font-size: 1.5em;
  color: var(--awd-text);
  letter-spacing: 2px;
  background: var(--awd-surface-2);
  padding: 4px 12px;
  border-radius: var(--awd-radius-md);
}

.copy-link {
  color: var(--awd-accent-text);
  font-size: var(--awd-font-size-body);
  cursor: pointer;
  text-decoration: underline;
  align-self: flex-start;
}

.workdeck-dialog-footer {
  padding: 20px 32px 24px;
  background: var(--awd-bg);
  display: flex;
  justify-content: flex-end;
  gap: 12px;
  border-top: 1px solid var(--awd-border-subtle);
}

.workdeck-btn {
  height: var(--awd-control-height);
  padding: 0 24px;
  border-radius: var(--awd-radius-md);
  font-size: var(--awd-font-size-body);
  font-weight: 500;
  cursor: pointer;
  display: flex;
  align-items: center;
  justify-content: center;
  transition: all 0.2s;
}

.workdeck-btn-primary {
  background: var(--awd-accent);
  color: var(--awd-text-on-accent);
  border: 1px solid transparent;
}

.workdeck-btn-primary:hover {
  background: var(--awd-accent-hover);
}

/* 没查到人时主按钮是常态禁用（改造前它几乎总是可点，所以没人在意这条）。
   原先禁用态填的是 --awd-info（亮蓝），比可用态的墨绿还抢眼，看着像"这才是要点的按钮"
   ——禁用必须看起来是灰的。 */
.workdeck-btn-primary.disabled,
.workdeck-btn-primary.disabled:hover {
  background: var(--awd-surface-3);
  color: var(--awd-text-3);
  cursor: not-allowed;
}

.workdeck-btn-secondary {
  background: var(--awd-surface);
  color: var(--awd-text-2);
  border: 1px solid var(--awd-border-strong);
}

.workdeck-btn-secondary:hover {
  background: var(--awd-surface-2);
  border-color: var(--awd-info);
  color: var(--awd-text);
}
.history-option { display: flex; align-items: center; gap: 8px; padding: 6px 8px; margin-top: 4px; border-radius: var(--awd-radius-sm); cursor: pointer; }
.history-option.selected { background: var(--awd-surface-2); }
.history-dot { color: var(--awd-accent); }
</style>
