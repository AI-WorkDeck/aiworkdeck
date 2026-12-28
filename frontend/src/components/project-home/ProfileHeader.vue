<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view class="profile-header">
    <!-- 平时：只列已填的 -->
    <template v-if="!editing">
      <text v-if="leadField" class="profile-lead" :class="{ 'profile-field-weak': isWeak(leadField) }" :title="hintOf(leadField)">{{ displayValue(leadField) }}</text>
      <view v-if="shown.rows.length || shown.members || unsavedRows.length" class="profile-fields">
        <view v-for="f in shownFields" :key="f.fieldKey" class="profile-field">
          <text class="profile-field-label">{{ fieldLabel(f) }}</text>
          <text v-if="unsavedOf(f.fieldKey)" class="profile-field-value" dir="auto">{{ unsavedOf(f.fieldKey).value }}</text>
          <text v-else class="profile-field-value" :class="{ 'profile-field-weak': isWeak(f) }" :title="hintOf(f)">{{ displayValue(f) }}</text>
          <component :is="'button'" v-if="unsavedOf(f.fieldKey)" type="button" class="profile-field-hint profile-unsaved" :data-unsaved="f.fieldKey" :disabled="!canEdit || stale" @click="openUnsaved(f.fieldKey)">{{ unsavedLabel(f.fieldKey) }}</component>
        </view>
        <!-- 没存上、平时又不列在这里的（下一步、原来空着的）：也摆出来 -->
        <view v-for="item in unsavedRows" :key="'unsaved-' + item.fieldKey" class="profile-field">
          <text class="profile-field-label">{{ $t('projects.profileField.' + item.fieldKey) }}</text>
          <text class="profile-field-value" dir="auto">{{ item.fieldKey === 'matterType' ? matterTypeLabel(item.value) : item.value }}</text>
          <component :is="'button'" type="button" class="profile-field-hint profile-unsaved" :data-unsaved="item.fieldKey" :disabled="!canEdit || stale" @click="openUnsaved(item.fieldKey)">{{ unsavedLabel(item.fieldKey) }}</component>
        </view>
        <view v-if="shown.members" class="profile-field profile-members">
          <text class="profile-field-label">{{ $t('projects.next.members') }}</text>
          <text class="profile-field-value">{{ $t('projects.next.membersCount', { count: shown.members }, shown.members) }}</text>
        </view>
      </view>
      <component :is="'button'" v-if="canEdit && !stale" type="button" class="profile-link profile-edit-btn" @click="enterEdit"><LinkGlyph :name="shown.complete ? 'pencil' : 'plus'" />{{ $t(shown.complete ? 'projects.next.editProfile' : 'projects.next.fillProfile') }}</component>
    </template>

    <!-- 编辑：五个字段全列出，点哪个改哪个 -->
    <template v-else>
      <view class="profile-edit-head">
        <component :is="'button'" type="button" class="profile-link profile-done-btn" @click="leaveEdit">{{ $t('projects.next.collapseEditing') }}</component>
      </view>
      <view class="profile-fields">
        <view v-for="f in editFields" :key="f.fieldKey" class="profile-field" :class="{ 'is-wide': f.fieldKey === 'nextStep' }">
          <text class="profile-field-label">{{ fieldLabel(f) }}</text>

          <AwdSelect
            v-if="editingKey === f.fieldKey && f.fieldKey === 'matterType'"
            ref="matterSelect"
            :range="matterTypeLabels"
            :value="matterTypeIndex"
            @change="onPickMatterType"
            @cancel="cancelEdit"
          >
            <view class="profile-field-picker">{{ draft ? matterTypeLabel(draft) : $t('projects.selectMatterType') }}</view>
          </AwdSelect>

          <!-- 下一步常是一整句：占满一行、可换行；回车保存，与其余字段一致 -->
          <component
            :is="'textarea'"
            v-else-if="editingKey === f.fieldKey && f.fieldKey === 'nextStep'"
            ref="nextStepInput"
            class="profile-field-input is-multiline"
            rows="3"
            maxlength="2048"
            :value="draft"
            :placeholder="placeholderOf(f.fieldKey)"
            :aria-label="fieldLabel(f)"
            @input="onDraftInput"
            @keydown="onFieldKeydown"
            @blur="onFieldBlur"
          />

          <!-- maxlength 要写：uni 的 input 缺省只收 140 字，多出来的悄悄截掉。2048 是后端这一列的长度。
               不用 uni 的 confirm：它挂在 keyup 上，用回车打开这个框时，同一次按键的 keyup 会立刻把它提交掉 -->
          <input
            v-else-if="editingKey === f.fieldKey"
            class="profile-field-input"
            :maxlength="2048"
            :value="draft"
            :placeholder="placeholderOf(f.fieldKey)"
            :focus="takeFocus"
            :confirm-hold="true"
            @input="onDraftInput"
            @keydown="onFieldKeydown"
            @blur="onFieldBlur"
          />

          <component
            :is="'button'"
            v-else
            type="button"
            class="profile-field-value is-editable"
            :data-field="f.fieldKey"
            :class="{ 'profile-field-empty': !f.fieldValue, 'profile-field-weak': isWeak(f) }"
            :aria-label="fieldLabel(f) + ' ' + (displayValue(f) || placeholderOf(f.fieldKey))"
            :title="f.fieldKey === 'nextStep' ? displayValue(f) : null"
            @click="startEdit(f.fieldKey, { open: true })"
          ><span v-if="f.fieldKey === 'nextStep'" class="profile-next-text" dir="auto">{{ displayValue(f) || placeholderOf(f.fieldKey) }}</span><template v-else>{{ displayValue(f) || placeholderOf(f.fieldKey) }}</template></component>

          <view v-if="conflict !== null && editingKey === f.fieldKey" class="profile-field-hint profile-conflict" role="alert">
            <text class="profile-conflict-title">{{ $t(f.fieldKey === 'nextStep' ? 'projects.next.editBlocked' : 'projects.next.editBlockedField') }}</text>
            <text v-if="conflict" class="profile-conflict-text" dir="auto">{{ conflict }}</text>
            <view class="profile-conflict-actions">
              <component :is="'button'" type="button" class="profile-link profile-use-mine" @click="useMine">{{ $t('projects.unsaved.useMine') }}</component>
              <component :is="'button'" type="button" class="profile-link profile-keep-theirs" @click="keepTheirs">{{ $t('projects.unsaved.keepTheirs') }}</component>
            </view>
          </view>
          <text v-else-if="unsavedOf(f.fieldKey)" class="profile-field-hint profile-unsaved" :data-unsaved="f.fieldKey" role="status">{{ unsavedLabel(f.fieldKey) }}</text>
          <text v-else-if="hintOf(f)" class="profile-field-hint">{{ hintOf(f) }}</text>
        </view>
      </view>
    </template>
  </view>
</template>

<script>
// 项目档案头。fields 是 GET /api/projects/{id}/profile 的 data.fields 原样：
// 服务端给律师恒 5 条，给客户 4 条（没有「下一步」），本组件不补齐；显示顺序由 overviewNext.js 定。标签按 fieldKey 走界面语言
// （projects.profileField.*，D4：服务端 label 只有中文，英文界面曾直接露出「客户 / 事项类型」）；
// 未知字段才退回服务端 label。
//
// 平时只列已填的字段（下一步在中间主列，不在这里）；没填的不逐行写，只给一个入口。
// 编辑走行内 input 不开弹窗，五个字段一次列全。
import { MATTER_TYPES } from '@/config/matterTypes.js'
import { matterTypeLabel as formatMatterTypeLabel } from '@/config/matterTypes.js'
import { profileFieldHint, formatProfileDate } from '@/utils/projectHomeFormat.js'
import { profileRows, PROFILE_EDIT_ORDER } from '@/components/project-home/overviewNext.js'
import { t } from '@/i18n'
import AwdSelect from '@/components/AwdSelect.vue'
import LinkGlyph from '@/components/project-home/LinkGlyph.vue'
import { CONFIRM_MS, dropEarlyPick, dropKey } from '@/components/project-home/actionGuard.js'
import { dropDraft, keepDraft, nextSeq, onFieldSaved, onQuitCommit, peekIntent, sameValue, saving, storedValue, unsavedDrafts } from '@/components/project-home/profileWrites.js'

// 用 getter 动态取词，确保热切换语言时立即生效
const PLACEHOLDERS = {
  get client() { return t('projects.placeholderClient') },
  get matterType() { return t('projects.selectMatterType') },
  get openedAt() { return t('projects.placeholderOpenedAt') },
  get nextStep() { return t('projects.placeholderNextStep') },
  get counterparty() { return t('projects.placeholderCounterparty') },
}

/** uni 的 input 对内对外各有 100 毫秒的节流 / 防抖，留一点余量 */
const UNI_INPUT_MS = 150

export default {
  name: 'ProfileHeader',
  components: { AwdSelect, LinkGlyph },
  props: {
    projectId: { type: Number, required: true },
    fields: { type: Array, default: () => [] },
    canEdit: { type: Boolean, default: false },
    /** 显示的是上次读到的、这次重取没成功：不许从旧值开始改（正在改的那一格不打断） */
    stale: { type: Boolean, default: false },
    memberCount: { type: Number, default: 0 },
  },
  emits: ['save'],
  data() {
    return { editing: false, editingKey: '', draft: '', opened: '', /** 别人刚改成的内容；null = 没有冲突 */ conflict: null, /** 打开的是登录过期时留下的字 */ keptExpired: false, /** 打开输入框时要不要聚焦 */ takeFocus: true, matterTypes: MATTER_TYPES }
  },
  computed: {
    shown() {
      return profileRows(this.fields, this.memberCount)
    },
    leadField() {
      return this.shown.lead ? this.fields.find((f) => f.fieldKey === this.shown.lead) : null
    },
    shownFields() {
      return this.shown.rows.map((key) => this.fields.find((f) => f.fieldKey === key))
    },
    /** 与平时同一个顺序；不认识的字段（后端以后新增）排在后面，不丢 */
    editFields() {
      const rank = (f) => { const i = PROFILE_EDIT_ORDER.indexOf(f.fieldKey); return i < 0 ? PROFILE_EDIT_ORDER.length : i }
      return this.fields.map((f) => f).sort((a, b) => rank(a) - rank(b))
    },
    // 下拉要高亮当前项；draft 不在候选里（历史自由文本、AI 猜的值）时给 -1，
    // 那就是「一个都不高亮」，比强行落在第 0 项上诚实
    matterTypeIndex() {
      return this.matterTypes.indexOf(this.draft)
    },
    matterTypeLabels() {
      return this.matterTypes.map((opt) => this.matterTypeLabel(opt))
    },
    /** 没存上的字（dev-board#2954）：{ fieldKey: { value, conflict } } */
    unsavedMap() {
      // 同一格可能有几条（几个窗口各留一条）：标一处，有一条被改过就按被改过说
      const map = {}
      for (const item of unsavedDrafts(this.projectId)) {
        const had = map[item.fieldKey]
        map[item.fieldKey] = had ? { ...had, conflict: had.conflict || item.conflict } : item
      }
      return map
    },
    /** 平时不列在上面、又有没存上的字的栏 */
    unsavedRows() {
      const listed = new Set(this.shown.rows)
      return Object.values(this.unsavedMap).filter((item) => !listed.has(item.fieldKey) && this.fields.some((f) => f.fieldKey === item.fieldKey))
    },
  },
  watch: {
    // 服务恢复后补存时发现被别人改过：正开着、还没动过的那一格立刻改成「被改过」的提示，让他选
    unsavedMap() {
      const item = this.editingKey && this.unsavedMap[this.editingKey]
      if (item && item.conflict && this.untouched && this.conflict === null && String(this.editingProject) === String(this.projectId)) this.openField(this.editingKey)
    },
    // 换了项目等于离开输入框。存到、留到打开那一格时的项目里（editingProject），不是现在这个
    projectId() {
      this.leaveField()
      this.cancelEdit()
      this.editing = false
    },
    // 正展开着编辑时身份变了：编辑态里列着下一步原文，立刻退出
    canEdit(can) {
      if (can) return
      // 身份没查到也会走到这里：写到一半的字先留着，能改了再打开那一格还给他
      if (this.stash({ refused: true })) this.sayUnsaved()
      this.cancelEdit()
      this.editing = false
    },
  },
  beforeUnmount() {
    if (this.offSaved) this.offSaved()
    if (this.offQuit) this.offQuit()
    this.leaveField()
    clearTimeout(this.quietTimer)
  },
  created() {
    this.editingProject = null // 打开这一格时的项目。保存、留字都用它，不用届时的 projectId：那时可能已经换了
    this.expected = null // 打开时库里的值，保存时带给后端比对
    this.base = null // 他开始写时库里的值；提示「被改过」之后与 expected 不同
    this.unread = false // 知道被改过、但没读到现在的内容
    this.conflictAt = 0
    this.composing = false // 正用输入法组合（拼音还没上屏）
    this.typedAt = 0 // 最近一次真的按键改动
    this.heldSaves = [] // 打字、组合途中落库的保存，等停下来再回填
    this.replaced = null // 刚回填时框里原来的字：uni 晚一拍才把新的写进框，这期间读到它不算
    this.untouched = false // 他在别处时还回来的字，还没动过：失焦不算保存
    this.restored = null // 还回来的是哪一条 { id, seq }：他接着改了，新写的那条替掉它；放弃时删的也是它
    this.expectedSeq = 0 // expected 是在第几次写入之后看到的（打开时取的顺序号）
    this.baseSeq = 0 // base 是在第几次写入之后看到的：还回来的字沿用那一条的，不因为重新打开就变新
    this.selectShownAt = 0 // 事项类型的选项是什么时候展开的
  },
  mounted() {
    // 捕获段：赶在 AwdSelect 自己的回车处理之前。按住不放的重复键由 ProjectHomePane 在外层统一拦掉
    this.$el.addEventListener('keydown', this.onPanelKey, true)
    this.offSaved = onFieldSaved(this.rebase)
    this.offQuit = onQuitCommit(this.commitForQuit)
    // 都挂捕获段：uni 的 input 在自己的输入框上就把这几个事件拦下，冒泡段收不到
    this.$el.addEventListener('compositionstart', () => { this.composing = true }, true)
    this.$el.addEventListener('compositionend', () => { this.composing = false; this.onNativeInput() }, true)
    this.$el.addEventListener('input', this.onNativeInput, true)
  },
  methods: {
    onPanelKey(event) {
      if (['ArrowDown', 'ArrowUp', 'Home', 'End'].includes(event.key)) this.selectShownAt = 0 // 动手挑了，就不是误触
      dropEarlyPick(event, this.selectShownAt)
      // 选择框没有输入框那套回车 / Esc：提示着「被改过」、选项又没展开时，在这里兑现提示里说的两个键
      if (this.editingKey !== 'matterType' || this.conflict === null || !['Enter', 'Escape'].includes(event.key)) return
      const select = [].concat(this.$refs.matterSelect || [])[0]
      if (!select || select.open || !select.$el.contains(event.target)) return
      dropKey(event)
      if (event.key === 'Escape') this.discardField()
      else if (Date.now() - this.conflictAt < CONFIRM_MS) return
      else this.commitEdit()
      this.focusField('matterType')
    },
    fieldLabel(f) {
      const key = 'projects.profileField.' + f.fieldKey
      return this.$te(key) ? this.$t(key) : f.label
    },
    displayValue(f) {
      if (!f || !f.fieldValue) return ''
      if (f.fieldKey === 'matterType') return this.matterTypeLabel(f.fieldValue)
      if (f.fieldKey === 'openedAt') return formatProfileDate(f.fieldValue)
      return f.fieldValue
    },
    matterTypeLabel(val) {
      return formatMatterTypeLabel(val, (key) => (this.$t ? this.$t(key) : t(key)))
    },
    isWeak(f) {
      return f.source === 'default' || f.source === 'ai'
    },
    hintOf(f) {
      return profileFieldHint(f)
    },
    placeholderOf(fieldKey) {
      return PLACEHOLDERS[fieldKey] || ''
    },
    /** 进入编辑状态；案件信息还有没填的就直接停在第一个空字段上（下一步空着不算） */
    enterEdit() {
      this.editing = true
      const blank = this.editFields.find((f) => !f.fieldValue && f.fieldKey !== 'nextStep')
      if (blank) this.startEdit(blank.fieldKey)
    },
    /** 左栏收起、切到别的面板、换了项目：等于离开输入框，写到一半的存下来；正提示着「被改过」的留着，说一声 */
    leaveField() {
      if (!this.editingKey) return
      if (this.conflict === null && !this.untouched) {
        this.readBox()
        this.commitEdit()
      } else if (this.stash() && this.conflict !== null) this.sayUnsaved()
    },
    /** 退出应用之前。正提示着「被改过」：存不了，要他自己按回车或 Esc 决定，返回 true */
    commitForQuit() {
      if (this.conflict === null) {
        if (this.untouched && this.restored) {
          // 还回来的、没动过：照原样补存那一条，不当成新写的（不换顺序号，dev-board#2954 N1）。有没有被别人改过由后端比对
          const { editingProject: projectId, editingKey: fieldKey, draft: value, base: expected } = this
          const retry = { ...this.restored, baseSeq: this.baseSeq }
          this.restored = null
          this.cancelEdit()
          this.$emit('save', { projectId, fieldKey, value, expected, retry })
          return false
        }
        this.untouched = false
        this.leaveField()
        return false
      }
      this.stash() // 字记到本机，退出了也不丢
      return !!this.editingKey && !sameValue(this.draft, this.opened)
    },
    leaveEdit() {
      if (this.stash()) this.sayUnsaved()
      this.cancelEdit()
      this.editing = false
    },
    /**
     * 上一次保存还在路上时又打开了同一格：落库之后把原值换成刚存进去的，不然再存会把自己写的当成别人改的。
     * 他没有真的改过（与打开时相同，或只差首尾空格）：框里还是存之前的旧内容，一并换新，否则离开时会把旧的写回去；
     * 真的改过就不动他的字。拼音还没上屏时不许碰输入框；刚按过键也要等一小会儿：uni 的 input 还会补发一次
     * 节流过的旧值，把刚回填的盖掉。停下来之后再按同一条规则来，先离开的话离开那一刻就来。
     */
    rebase(saved) {
      if (this.editingKey !== saved.fieldKey || String(this.editingProject) !== String(saved.projectId)) return
      this.heldSaves.push(saved)
      this.applyWhenQuiet()
    },
    onNativeInput() {
      this.typedAt = Date.now()
      if (this.heldSaves.length) this.applyWhenQuiet()
    },
    applyWhenQuiet() {
      clearTimeout(this.quietTimer)
      const wait = this.typedAt + UNI_INPUT_MS - Date.now()
      if (this.composing) return // 上屏时会再来
      if (wait > 0) this.quietTimer = setTimeout(this.applyWhenQuiet, wait)
      else this.applySaves()
    },
    applySaves() {
      for (const { from, value, seq = 0 } of this.heldSaves.splice(0)) {
        // 打开这一格之后才发出的写入（他看到的原值不是在它之后）：不替他跟上，存的时候由后端判被改过（dev-board#2954 N1）
        if (!sameValue(this.expected, from) || !(this.expectedSeq > seq)) continue
        this.readBox()
        if (sameValue(this.draft, this.opened)) {
          const old = this.replaced = this.draft
          setTimeout(() => { if (this.replaced === old) this.replaced = null }, UNI_INPUT_MS)
          this.draft = value || ''
        }
        this.opened = value || ''
        this.expected = value
        // 还回来的字原值是那一条自己的：那次写入在它之后发出，就不跟上（store 会把它标成被改过）
        if (this.baseSeq > seq) this.base = value
      }
    },
    /** 从框里或事件里读到的字：刚回填、框里还没换过来时读到的旧字不算 */
    seen(text) {
      return this.replaced !== null && text === this.replaced ? this.draft : text
    },
    /**
     * 会话变了。过期（人没换）：写到一半的留着，返回 true 由上级说一声；退出或换了账号：什么都不留。
     */
    discard({ expired = false, userId = '' } = {}) {
      const kept = expired && this.stash({ who: userId })
      this.cancelEdit()
      this.editing = false
      return kept
    },
    /** uni 的 input 事件有节流：最后几个字可能还只在框里 */
    readBox() {
      const box = this.$el.querySelector('.profile-field-input input, input.profile-field-input, textarea.profile-field-input')
      if (box) this.draft = this.seen(box.value)
    },
    sayUnsaved() {
      uni.showToast({ title: t('projects.saveFailed'), icon: 'none' })
    },
    /** 停在一格上、写的还没存出去（别人改过了、没存成还回来的、选择框不靠失焦保存），又去干别的：先留着 */
    stash({ who, refused = false } = {}) {
      if (!this.editingKey) return false
      this.applySaves()
      this.readBox()
      if (sameValue(this.draft, this.opened)) return false
      const draft = { value: this.draft, expected: this.base, changed: this.unread, refused, conflict: this.conflict !== null, expired: !!this.keptExpired }
      if (this.untouched && this.restored) {
        // 还回来的、他没动过：不是新写的，不另留一条、不换新顺序号（否则会被当成在别的写入之后写的，dev-board#2954 N1）。
        // 只在那一条上补记没有写权限
        if (refused) keepDraft(this.editingProject, this.editingKey, draft, { who, ...this.restored })
        return true
      }
      keepDraft(this.editingProject, this.editingKey, draft, { who, baseSeq: this.baseSeq, replaces: this.restored })
      this.restored = null // 已经替掉了；之后再留就是这个窗口自己那一条
      return true
    },
    /** 放弃这一格：这个窗口留的，和还给他的那一条 */
    dropKept(project, fieldKey, since = this.expectedSeq) {
      // 这次打开之后自己留的那条；打开时正在存、没还给他的那条不归这里删（dev-board#2954 N1）
      dropDraft(project, fieldKey, { since })
      if (this.restored) dropDraft(project, fieldKey, this.restored)
      this.restored = null
    },
    startEdit(fieldKey, { open = false } = {}) {
      if (!this.canEdit || this.stale) return
      this.stash()
      this.takeFocus = true
      this.openField(fieldKey)
      this.takeMatterSelect(open)
    },
    /**
     * 打开一格。上次没存成的字还给他：没动过就离开不算保存；期间那一项已经变了，就按「被别人改过」处理。
     */
    openField(fieldKey) {
      const f = this.fields.find((x) => x.fieldKey === fieldKey)
      const stored = storedValue(f)
      // 上次没存上的字还给他（留在 store 里，存上了才删，界面据此写明「没保存」）；正在存的不算
      const intent = saving(this.projectId, fieldKey) ? null : peekIntent(this.projectId, fieldKey)
      let kept = intent && intent.draft
      if (kept && sameValue(kept.value, stored)) { // 其实已经是这个了
        dropDraft(this.projectId, fieldKey, intent)
        kept = null
      }
      this.restored = kept ? { id: intent.id, seq: intent.seq } : null
      this.expectedSeq = nextSeq()
      this.baseSeq = kept ? intent.baseSeq : this.expectedSeq
      this.editingKey = fieldKey
      this.editingProject = this.projectId
      this.composing = false
      this.heldSaves = []
      this.replaced = null
      this.opened = (f && f.fieldValue) || ''
      this.expected = stored
      this.base = kept ? kept.expected : stored
      this.unread = !!(kept && kept.changed)
      this.keptExpired = !!(kept && kept.expired)
      this.draft = kept ? kept.value : this.opened
      this.untouched = !!kept
      this.conflict = kept && (kept.changed || kept.conflict || !sameValue(kept.expected, stored)) ? (this.unread ? '' : this.displayValue(f)) : null
      this.conflictAt = Date.now()
      if (this.takeFocus) this.focusNextStep()
    },
    /**
     * 事项类型：点那一行就直接展开选项；进编辑时自动停在它上面、或保存失败还回来时只聚焦。
     * 选项收起（选了、选了同一项、取消、点别处）就算改完这一格，焦点回到这一行。
     */
    async takeMatterSelect(open) {
      if (this.stopSelectWatch) this.stopSelectWatch()
      this.stopSelectWatch = null
      if (this.editingKey !== 'matterType') return
      await this.$nextTick()
      const select = [].concat(this.$refs.matterSelect || [])[0]
      if (!select) return
      this.stopSelectWatch = this.$watch(() => select.open, (shown) => {
        if (shown) {
          this.selectShownAt = Date.now()
          return
        }
        // 取消已经由 cancel 事件处理过；还停在这一格说明又选了同一项：没变就不存，上次没存成的再试一次
        if (this.editingKey === 'matterType') this.commitEdit()
        this.focusField('matterType')
      })
      // 焦点留在选择框上，不放到选项上：选项上按一下回车就存了。方向键（或再按一下）才进选项
      if (this.takeFocus) select.focusTrigger()
      if (open) select.openMenu()
    },
    async focusField(fieldKey) {
      await this.$nextTick()
      const button = this.$el.querySelector && this.$el.querySelector(`[data-field="${fieldKey}"]`)
      if (button) button.focus({ preventScroll: true })
    },
    /** 其余字段由 uni 的 input 自己聚焦；这一个是原生 textarea */
    async focusNextStep() {
      if (this.editingKey !== 'nextStep') return
      await this.$nextTick()
      const el = [].concat(this.$refs.nextStepInput || [])[0]
      if (el) el.focus()
    },
    /** uni 的 input 把值放在 detail 里 */
    onDraftInput(event) {
      this.untouched = false
      this.draft = this.typedValue(event)
    },
    typedValue(event) {
      const { detail, target } = event || {}
      const value = detail && detail.value != null ? detail.value : target && target.value
      return typeof value === 'string' ? this.seen(value) : this.draft
    },
    /** 只认输入框自己收到的按下：回车保存、Esc 放弃，之后焦点回到这个字段上 */
    onFieldKeydown(event) {
      // uni 会把事件换成普通对象，输入法状态与输入框的当前值要从原生事件上取
      const e = window.event && window.event.type === 'keydown' ? window.event : event
      if (e.key !== 'Enter' && e.key !== 'Escape') return
      // 输入法上屏的回车不是保存；Shift+回车换行
      if (e.isComposing || e.keyCode === 229 || e.shiftKey) return
      e.preventDefault()
      // 提示刚弹出来，焦点是程序给的：上一次保存连按的第二下不能当成「用我的替换」
      if (e.key === 'Enter' && this.conflict !== null && Date.now() - this.conflictAt < CONFIRM_MS) return
      const field = this.editingKey
      if (e.key === 'Escape') {
        e.stopPropagation()
        this.discardField()
      } else {
        if (e.target && typeof e.target.value === 'string') this.draft = this.seen(e.target.value)
        this.commitEdit()
      }
      this.focusField(field)
    },
    cancelEdit() {
      this.editingKey = ''
      this.draft = ''
      this.conflict = null
    },
    /** 离开输入框等于保存；正提示着「别人改过了」时不算，要他自己按回车决定 */
    onFieldBlur(event) {
      if (!this.editingKey || this.conflict !== null) return
      // uni 的 input 事件有 100 毫秒节流、失焦不补发：最后几个字以失焦这一下带来的为准
      const typed = this.typedValue(event)
      if (typed !== this.draft) this.untouched = false
      this.draft = typed
      if (!this.untouched) this.commitEdit()
    },
    commitEdit() {
      // 回车与随后的 blur 会先后各来一次，第一次已清空 editingKey，第二次直接返回
      if (!this.editingKey) return
      this.applySaves()
      const fieldKey = this.editingKey
      const value = this.draft
      // 与打开时相同就不存，只差首尾空格也算相同。系统推算的值（source='default'）也一样：
      // 只是打开看一眼又关上（或连按两下空格），不能把它变成「用户填写」
      const beforeValue = this.opened
      const project = this.editingProject
      const replaces = this.restored
      const since = this.expectedSeq
      this.cancelEdit()
      if (sameValue(value, beforeValue)) {
        this.dropKept(project, fieldKey, since) // 他改回了原样：没存上的那段不必再补
        return
      }
      this.restored = null
      // 他按下保存：一次新写的，原值是打开时看到的（baseSeq），替掉还给他的那一条
      this.$emit('save', { projectId: this.editingProject, fieldKey: fieldKey, value: value, expected: this.expected, baseSeq: this.expectedSeq, replaces })
    },
    /** Esc：放弃这一格写的，包括上次没存上的那段 */
    discardField() {
      if (this.editingKey) this.dropKept(this.editingProject, this.editingKey)
      this.cancelEdit()
    },
    unsavedOf(fieldKey) {
      return this.unsavedMap[fieldKey] || null
    },
    unsavedLabel(fieldKey) {
      return this.$t(this.unsavedMap[fieldKey] && this.unsavedMap[fieldKey].conflict ? 'projects.unsaved.conflictMark' : 'projects.unsaved.mark')
    },
    /** 平时点「未保存」：打开那一格，字还给他（被改过的就让他选） */
    openUnsaved(fieldKey) {
      if (!this.canEdit || this.stale) return
      this.editing = true
      this.startEdit(fieldKey)
    },
    /** 被别人改过：用我的（以现在库里的为原值存他写的） */
    useMine() {
      if (!this.editingKey || Date.now() - this.conflictAt < CONFIRM_MS) return
      const field = this.editingKey
      this.readBox()
      this.commitEdit()
      this.focusField(field)
    },
    /** 被别人改过：保留现在的，他写的丢掉 */
    keepTheirs() {
      const field = this.editingKey
      if (!field) return
      this.discardField()
      this.focusField(field)
    },
    // AwdSelect 直接抛下标
    onPickMatterType(idx) {
      this.draft = this.matterTypes[Number(idx)] || ''
      this.commitEdit()
    },
    // commitEdit 是乐观退出：emit('save') 后立刻清空编辑态，界面退回显示旧值。没存成时父级先 keepDraft 留下他写的字，
    // 再叫它放回输入框。他正在写别的、已经不能改了，就返回 false：字先留着，下次打开那一格还给他，由父级说一声。
    restoreEdit(fieldKey) {
      if (!this.canEdit || this.editingKey) return false
      // 存的时候他已经去别处打字了：不抢焦点，否则他接着按回车就等于「用我的替换」
      const at = document.activeElement
      this.takeFocus = !at || at === document.body || this.$el.contains(at)
      this.editing = true
      this.openField(fieldKey)
      this.takeMatterSelect(false)
      return true
    },
  },
}
</script>

<style scoped>
.profile-header {
  padding: var(--awd-space-2) var(--awd-panel-pad-x) var(--awd-space-3);
}

/* 事项类型：这是什么案子。比字段值大一号、加粗，不带标签 */
.profile-lead {
  --profile-lead-size: 14px;
  display: block;
  padding: var(--awd-space-1) 0 6px;
  color: var(--awd-text);
  font-size: var(--profile-lead-size);
  font-weight: 600;
  line-height: var(--awd-line-height-ui);
  overflow-wrap: anywhere;
}

/* 标签列按内容自适应、最多占 45%，各行共用同一条对齐线（subgrid）；太长的标签自己换行，不压值 */
.profile-fields {
  display: grid;
  grid-template-columns: fit-content(45%) minmax(0, 1fr);
  column-gap: var(--awd-space-3);
}

.profile-field {
  display: grid;
  grid-column: 1 / -1;
  grid-template-columns: subgrid;
  align-items: baseline;
  padding: 6px 0;
  border-bottom: 1px solid var(--awd-border-subtle);
}

.profile-field:last-child {
  border-bottom: 0;
}

.profile-field-label {
  overflow-wrap: anywhere;
  color: var(--awd-text-2);
  font-size: var(--awd-panel-fs);
  line-height: var(--awd-line-height-ui);
}

.profile-conflict {
  display: grid;
  gap: var(--awd-space-1);
}

.profile-conflict-title {
  color: var(--awd-warning-text);
}

.profile-conflict-actions {
  display: flex;
  flex-wrap: wrap;
  gap: var(--awd-space-2);
}

/* 没存上：与「被改过」同一个提醒色，平时可以点开那一格 */
.profile-unsaved {
  appearance: none;
  margin: 0;
  padding: 0;
  border: 0;
  background: none;
  font-family: inherit;
  text-align: start;
  color: var(--awd-warning-text);
}

button.profile-unsaved:not(:disabled) {
  cursor: pointer;
}

.profile-conflict-text {
  color: var(--awd-text);
  overflow-wrap: anywhere;
}

.profile-field-value {
  color: var(--awd-text);
  font-size: var(--awd-font-size-body);
  line-height: var(--awd-line-height-ui);
  overflow-wrap: anywhere;
}

/* 建档时间派生的与 AI 读出来的弱化：不能被当成有人填过的事实 */
.profile-field-value.profile-field-empty,
.profile-field-value.profile-field-weak,
.profile-lead.profile-field-weak {
  color: var(--awd-text-2);
}

.profile-field-value.is-editable,
.profile-link {
  appearance: none;
  margin: 0;
  padding: 0;
  border: 0;
  background: none;
  font-family: inherit;
  text-align: start;
  cursor: pointer;
}

/* 下一步：自己换的行照着显示，超过六行再省略（全文在提示里，点开也看得到） */
.profile-next-text {
  display: -webkit-box;
  overflow: hidden;
  -webkit-box-orient: vertical;
  -webkit-line-clamp: 6;
  line-clamp: 6;
  white-space: pre-line;
}

.profile-field-value.is-editable:hover {
  color: var(--awd-accent-text);
}

.profile-link {
  display: inline-flex;
  align-items: center;
  gap: var(--awd-space-1);
  min-height: var(--awd-control-sm);
  color: var(--awd-accent-text);
  font-size: var(--awd-font-size-body);
  line-height: var(--awd-line-height-ui);
}

.profile-fields + .profile-edit-btn {
  margin-top: var(--awd-space-1);
}

.profile-link:hover {
  text-decoration: underline;
}

.profile-link:focus-visible,
.profile-field-value.is-editable:focus-visible {
  outline: var(--awd-focus-width) solid var(--awd-accent-text);
  outline-offset: var(--awd-focus-offset);
  border-radius: var(--awd-radius-sm);
}

.profile-edit-head {
  display: flex;
  justify-content: flex-end;
}

.profile-field-input,
.profile-field-picker {
  box-sizing: border-box;
  width: 100%;
  padding: 3px 6px;
  border: 1px solid var(--awd-accent);
  border-radius: var(--awd-radius-sm);
  background: var(--awd-surface);
  color: var(--awd-text);
  font-size: var(--awd-font-size-body);
  line-height: var(--awd-line-height-ui);
}

/* uni 的 input 自带 1.4em 的定高，加上内边距和边框后字的上下缘会被裁掉 */
.profile-field-input {
  height: var(--awd-control-sm);
}

.profile-field-input.is-multiline {
  display: block;
  height: auto;
  margin: 0;
  font-family: inherit;
  resize: none; /* 固定三行，更长的在框里滚动 */
}

/* uni 的 input 不带浏览器描边，原生 textarea 带：换成全站的焦点样式 */
.profile-field-input.is-multiline:focus {
  outline: var(--awd-focus-width) solid var(--awd-accent-text);
  outline-offset: -1px;
}

.profile-field.is-wide > * {
  grid-column: 1 / -1;
}

/* 标签在值的正上方：留出焦点框（2px 间隙 + 2px 描边）的位置，不压标签 */
.profile-field.is-wide {
  row-gap: var(--awd-space-1);
}

.profile-field-hint {
  grid-column: 2;
  color: var(--awd-text-2);
  font-size: var(--awd-panel-fs-meta);
}

/* 160px 一档：标签与值上下排，不挤成一条 */
@container home-pane (max-width: 199px) {
  .profile-fields { grid-template-columns: minmax(0, 1fr); }
  .profile-field { row-gap: var(--awd-space-1); }
  .profile-field-hint { grid-column: 1; }
}
</style>
