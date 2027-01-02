<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 交办列表（dev-board#2509）：AI 面板顶部「交办」打开的子视图。顶部带返回对话与关闭按钮；行内直接提供暂停/恢复、编辑、删除。
     助理页的「交办」分页也用它（dev-board#2588）：给 assistantId 时读这个助理在各案件里的交办，按状态分组、每行写明案件，没有返回头。 -->
<template>
  <div ref="panel" class="as-panel" :class="{ 'is-embedded': embedded }" tabindex="-1" :aria-label="$t('assignments.title')">
    <div v-if="!embedded" class="as-head">
      <component :is="'button'" type="button" class="as-back-btn" :title="$t('assignments.backToChat')" @click="$emit('close')">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M15 18l-6-6 6-6" /></svg>
        <span>{{ $t('assignments.backToChat') }}</span>
      </component>
      <span class="as-head-title">{{ $t('assignments.title') }}</span>
      <span class="as-head-spacer" aria-hidden="true"></span>
    </div>
    <div v-if="(items.length > 1 || embedded) && matterSpendText" class="as-matter-spend">{{ matterSpendText }}</div>
    <div v-if="loading && !loaded" class="as-status" role="status">{{ $t('common.loading') }}</div>
    <div v-else-if="error && !items.length" class="as-error" role="alert">
      <span class="as-error-text">{{ error }}</span>
      <component :is="'button'" type="button" class="awd-btn awd-btn-secondary as-small-btn" @click="load()">{{ $t('common.retry') }}</component>
    </div>
    <slot v-else-if="!items.length && embedded" name="empty"></slot>
    <div v-else-if="!items.length" class="as-empty">
      <AwdEmptyState :title="$t('assignments.emptyTitle')" :hint="$t('assignments.emptyHint')" />
      <component :is="'button'" type="button" class="awd-btn awd-btn-primary as-empty-cta" @click="startInChat">{{ $t('assignments.emptyCta') }}</component>
    </div>
    <template v-else>
    <section v-for="group in groups" :key="group.key">
    <h3 v-if="group.label" class="as-group">{{ group.label }}</h3>
    <ul class="as-list">
      <li v-for="item in group.items" :key="item.id" class="as-row" :class="{ 'is-paused': item.state === 'PAUSED', 'is-completed': item.state === 'COMPLETED' }">
        <!-- 助理页（dev-board#2588）：标题 + 一行；动作收进「⋯」，只有暂停的留着「恢复」 -->
        <template v-if="embedded">
          <div class="as-main">
            <p class="as-text" @mouseenter="syncOverflowTitle($event, item.title || item.instruction)">{{ item.title || item.instruction }}</p>
            <p class="as-meta as-meta-run">
              <span class="as-line">
                <span v-for="part in lineOf(item)" :key="part.key" class="as-item" :class="{ 'is-failed': part.failed }"><component :is="'button'" v-if="part.entryId" type="button" class="as-link" @click="$emit('open-entry', part.entryId)">{{ part.text }}</component><template v-else>{{ part.text }}<bdi v-if="part.name">{{ part.name }}</bdi></template></span>
              </span>
            </p>
          </div>
          <component :is="'button'" v-if="item.state === 'PAUSED'" type="button" class="as-toggle" @click="togglePause(item, $event)">{{ $t('assignments.resume') }}</component>
          <component :is="'button'" type="button" class="as-more" aria-haspopup="menu" :title="$t('assignments.more')" :aria-label="$t('assignments.more')" @click="openMenu(item, $event)">
            <svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><circle cx="5" cy="12" r="1.6" /><circle cx="12" cy="12" r="1.6" /><circle cx="19" cy="12" r="1.6" /></svg>
          </component>
        </template>
        <div v-else class="as-main">
          <p class="as-text" @mouseenter="syncOverflowTitle($event, item.title || item.instruction)">{{ item.title || item.instruction }}</p>
          <p v-if="instructionSubtitleText(item)" class="as-instruction" @mouseenter="syncOverflowTitle($event, instructionSubtitleText(item))">{{ instructionSubtitleText(item) }}</p>
          <!-- 实走 X1（窄面板复查）：两行，没有分隔点——各项之间只留空隙，换行时不会有「·」开头或结尾。
               第一行是状态行：状态（启用中/已完成/已暂停含原因）、触发、产出方式、上次 … · 结果；第二行：本月运行 … 与未确认的说明 -->
          <p class="as-meta as-meta-run">
            <!-- 窄面板（列表宽 ≤300px）：状态行只写短状态（已暂停），原因留在悬停提示里，详情里本来就有说明 -->
            <span v-if="stateText(item)" class="as-chip" :class="{ 'is-active': item.state === 'ACTIVE' && !isCapReached(item), 'is-warn': item.state === 'ACTIVE' && isCapReached(item), 'is-done': item.state === 'COMPLETED' }" :title="stateText(item)"><span :class="{ 'as-chip-long': stateShort(item) !== stateText(item) }">{{ stateText(item) }}</span><span v-if="stateShort(item) !== stateText(item)" class="as-chip-short">{{ stateShort(item) }}</span></span>
            <span class="as-item">{{ triggerText(item) }}</span>
            <template v-if="item.outputMode === 'PROPOSE_REVISION'">
              <span class="as-sep" aria-hidden="true">·</span>
              <span class="as-item">{{ $t('assignments.mode.proposeRevision') }}</span>
            </template>
            <span class="as-sep" aria-hidden="true">·</span>
            <span class="as-item" :class="{ 'is-failed': lastRun(item).failed }"><component :is="'button'" v-if="entryIdOf(item)" type="button" class="as-link" @click="$emit('open-entry', entryIdOf(item))">{{ lastRun(item).text }}</component><template v-else>{{ lastRun(item).text }}</template></span>
            <!-- 复审 19 跟进 5：暂停期间有文件等着，说有几份等恢复后再读 -->
            <template v-if="pausedWaiting(item)">
              <span class="as-sep" aria-hidden="true">·</span>
              <span class="as-item">{{ $t('assignments.lastRun.waitingPaused', { count: pausedWaiting(item) }, pausedWaiting(item)) }}</span>
            </template>
          </p>
          <p v-if="item.assistantName || modelOf(item).text || monthText(item) || unconfirmedText(item)" class="as-meta as-meta-cost">
            <template v-if="item.assistantName">
              <span class="as-item"><component :is="'button'" v-if="canOpenAssistant" type="button" class="as-link" @click="$emit('open-assistant', item.assistantId)">{{ assistantLabel(item) }}</component><template v-else>{{ assistantLabel(item) }}</template></span>
              <span v-if="modelOf(item).text || monthText(item)" class="as-sep" aria-hidden="true">·</span>
            </template>
            <template v-if="modelOf(item).text">
              <span class="as-item">{{ modelOf(item).text }}<bdi v-if="modelOf(item).name">{{ modelOf(item).name }}</bdi></span>
              <span v-if="monthText(item)" class="as-sep" aria-hidden="true">·</span>
            </template>
            <span v-if="monthText(item)" class="as-item as-keep">{{ monthText(item) }}</span>
            <span v-if="unconfirmedText(item)" class="as-item">{{ unconfirmedText(item) }}</span>
          </p>
          <!-- Round-2 P1: 暂停/恢复、编辑、删除直接可见可点，不藏在无标签的「⋯」里 -->
          <div class="as-row-actions">
            <component :is="'button'" v-if="item.state !== 'COMPLETED'" type="button" class="as-toggle" :aria-pressed="item.state === 'PAUSED' ? 'true' : 'false'" @click="togglePause(item, $event)">{{ item.state === 'PAUSED' ? $t('assignments.resume') : $t('assignments.pause') }}</component>
            <component :is="'button'" v-if="needsTopUp(item)" type="button" class="as-action-btn as-topup-btn" @click="topUp($event)">{{ $t('errors.actions.topUp') }}</component>
            <component :is="'button'" type="button" class="as-action-btn as-edit-btn" :title="$t('assignments.edit')" @click="openEdit(item, $event)">{{ $t('assignments.edit') }}</component>
            <component :is="'button'" type="button" class="as-action-btn as-delete-btn is-danger" :title="$t('common.delete')" @click="remove(item, $event)">{{ $t('common.delete') }}</component>
          </div>
        </div>
      </li>
    </ul>
    </section>
    </template>

    <Teleport to="body">
      <div v-if="editing" v-awd-modal="closeEdit" class="as-dialog-mask awd-scrim" @click.self="closeEdit">
        <div class="as-dialog" role="dialog" aria-modal="true" :aria-label="$t('assignments.editTitle')">
          <div class="as-dialog-header">{{ $t('assignments.editTitle') }}</div>
          <div class="as-dialog-body">
            <label class="as-field-label" for="as-edit-instruction">{{ $t('assignments.editInstruction') }}</label>
            <component :is="'textarea'" id="as-edit-instruction" ref="instructionInput" class="as-input as-textarea" rows="4" maxlength="2000"
              :value="editing.instruction" @input="editing.instruction = $event.target.value" />
            <div v-if="editing.isDateApproaching" class="as-date-row">
              <div class="as-date-field">
                <label class="as-field-label" for="as-edit-target-date">{{ $t('assignments.editTargetDate') }}</label>
                <component :is="'input'" id="as-edit-target-date" class="as-input as-date-input" type="date"
                  :value="editing.targetDate" @input="editing.targetDate = $event.target.value" />
              </div>
              <div class="as-lead-field">
                <label class="as-field-label" for="as-edit-lead-days">{{ $t('assignments.editLeadDays') }}</label>
                <component :is="'input'" id="as-edit-lead-days" class="as-input as-lead-input" type="number" min="0" max="365" inputmode="numeric"
                  :value="editing.leadDays" @input="editing.leadDays = $event.target.value" @keydown.enter.prevent="saveEdit" />
              </div>
            </div>
            <label class="as-field-label" for="as-edit-cap">{{ $t('assignments.editCap', { currency: currencyName(editing.currency) }) }}</label>
            <component :is="'input'" id="as-edit-cap" class="as-input as-cap" type="text" inputmode="decimal" maxlength="9"
              :value="editing.cap" @input="editing.cap = $event.target.value" @keydown.enter.prevent="saveEdit" />
            <p v-if="editing.error" class="as-dialog-error" role="alert">{{ editing.error }}</p>
          </div>
          <div class="as-dialog-footer">
            <component :is="'button'" type="button" class="awd-btn awd-btn-secondary" @click="closeEdit">{{ $t('common.cancel') }}</component>
            <component :is="'button'" type="button" class="awd-btn awd-btn-primary" :disabled="editing.saving" @click="saveEdit">{{ editing.saving ? $t('common.saving') : $t('common.save') }}</component>
          </div>
        </div>
      </div>
    </Teleport>
  </div>
</template>

<script>
import AwdEmptyState from '@/components/AwdEmptyState.vue'
import { listAssignments, updateAssignment, deleteAssignment } from '@/services/assignments.js'
import { listAssistantAssignments } from '@/services/assistants.js'
import { defaultAssistantName } from '@/utils/assistantNames.js'
import { triggerSentence, lastRunText, monthSpendText, matterMonthSpendText, stateLabel, capFromInput, capToInput, shouldShowInstructionSubtitle, instructionSubtitle } from '@/utils/assignmentFormat.js'
import { showDialog } from '@/utils/dialog.js'
import { errorText } from '@/utils/errorToast.js'
import { topUpClosed } from '@/utils/siteLinks.js'
import { requireRecharge } from '@/utils/requireAccount.js'
import { setGlobalOverlay } from '@/utils/overlayState.js'
import { getAppLanguage } from '@/utils/appLanguage.js'

const MENU_WIDTH = 152
// While a row is running or queued the list re-reads itself this often (dev-board#2509), and stops when none is.
// Slower while reads keep failing; one success brings the first pace back.
const RUN_POLL_MS = [4000, 15000, 60000]
const isRunActive = item => ['RUNNING', 'QUEUED'].includes(item && item.lastRun && item.lastRun.status)
// 拍摄走查 F1: new files arrived and wait to settle before the run starts (about 15 s).
const waitingCount = item => (item && item.state === 'ACTIVE' && !isRunActive(item) && Number(item.waitingFiles && item.waitingFiles.count)) || 0
// This month's spend already reached the cap: the backend pauses at the next trigger, the row says it now.
const capReached = item => {
  const cap = Number(item && item.capCents), spent = item && item.spentMonth
  if (!(cap > 0) || !spent || spent.unknown || spent.cents == null || !Number.isFinite(Number(spent.cents))) return false
  if (spent.currency && item.capCurrency && spent.currency !== item.capCurrency) return false
  return Number(spent.cents) >= cap
}
const MENU_ITEM_HEIGHT = 32
const menuHeight = item => 8 + MENU_ITEM_HEIGHT * (item && item.state === 'PAUSED' && item.pausedReason === 'NO_BALANCE' ? 3 : 2)
// The run the row's 「上次 …」 links to: a finished run only (backend `lastRun.entryId`, else the run id).
const FINISHED = ['SUCCEEDED', 'FAILED']
let instanceSeq = 0

export default {
  name: 'AssignmentsPanel',
  components: { AwdEmptyState },
  props: {
    projectId: { type: String, default: '' },
    // 助理页：列这个助理的交办，不按项目
    assistantId: { type: [String, Number], default: null },
    // 助理页：接口给的本月合计（含已删除的交办花掉的），不把现有各行相加
    monthSpent: { type: Object, default: null },
    canOpenAssistant: { type: Boolean, default: false },
  },
  emits: ['close', 'open-entry', 'start-in-chat', 'open-assistant', 'open-menu'],
  data: () => ({ items: [], loading: false, loaded: false, error: '', editing: null }),
  computed: {
    embedded() { return this.assistantId != null },
    groups() {
      if (!this.embedded) return [{ key: 'all', label: '', items: this.items }]
      const keyOf = item => (item.state === 'COMPLETED' ? 'done' : item.state === 'PAUSED' ? 'paused' : isRunActive(item) ? 'running' : 'waiting')
      return ['running', 'paused', 'waiting', 'done']
        .map(key => ({ key, label: this.$t(key === 'paused' ? 'assignments.state.paused' : 'assistants.group.' + key), items: this.items.filter(item => keyOf(item) === key) }))
        .filter(group => group.items.length)
    },
    matterSpendText() {
      if (!this.embedded) return matterMonthSpendText(this.items, this.$t.bind(this))
      const spent = this.monthSpent
      return spent && (spent.cents > 0 || spent.unknown) ? matterMonthSpendText([{ spentMonth: spent }], this.$t.bind(this)) : ''
    },
  },
  watch: {
    projectId() { this.items = []; this.loaded = false; this.load() },
    editing(value, old) { if (!!value !== !!old) setGlobalOverlay(!!value, this._overlayKey) },
  },
  mounted() {
    this._alive = true
    this._overlayKey = 'assignments-edit-' + (++instanceSeq)
    this._serial = 0
    this._onChanged = (event) => { if (this.embedded || !event || event.projectId == null || String(event.projectId) === String(this.projectId)) this.load(true) }
    this._onFocus = () => this.load(true)
    this._onMessages = () => this.load(true)
    this._onKey = (event) => this.onKey(event)
    uni.$on('awd:assignments-changed', this._onChanged)
    // A background run ends by leaving an entry in the message center; nothing else tells this list.
    uni.$on('awd:message-center-changed', this._onMessages)
    // A new file may make a row say 「有 1 份新文件，稍后开始」.
    uni.$on('awd:files-changed', this._onChanged)
    window.addEventListener('focus', this._onFocus)
    // On the assistant page this is an ordinary page section: no Esc-to-close, no focus trap, no focus move.
    if (!this.embedded) {
      window.addEventListener('keydown', this._onKey, true)
      // Closed by a click outside, the focus stays where that click was made: back on the button that opened the list,
      // it would swallow what is typed for the document (dev-board#3203).
      this._onPress = (event) => { this._pressedOutside = event.type === 'pointerdown' && !!this.$refs.panel && !this.$refs.panel.contains(event.target) }
      window.addEventListener('pointerdown', this._onPress, true)
      window.addEventListener('keydown', this._onPress, true)
      // 复审 F11-4: the chat under the list is inert while it is open, so focus moves into the list and goes back on close.
      this._returnFocus = document.activeElement
      if (this.$refs.panel && this.$refs.panel.focus) this.$refs.panel.focus()
    }
    this.load()
  },
  beforeUnmount() {
    this._alive = false
    uni.$off('awd:assignments-changed', this._onChanged)
    uni.$off('awd:message-center-changed', this._onMessages)
    uni.$off('awd:files-changed', this._onChanged)
    clearTimeout(this._pollTimer)
    window.removeEventListener('focus', this._onFocus)
    window.removeEventListener('keydown', this._onKey, true)
    if (this._onPress) {
      window.removeEventListener('pointerdown', this._onPress, true)
      window.removeEventListener('keydown', this._onPress, true)
    }
    setGlobalOverlay(false, this._overlayKey)
    // The host lifts inert in the same update that removes this list: give focus back once that has happened,
    // unless the user explicitly clicked 「去对话里设置交办」 (which focuses the chat composer instead).
    const back = this._suppressReturnFocus || this._pressedOutside ? null : this._returnFocus
    this._returnFocus = null
    this._suppressReturnFocus = false
    if (back && back !== document.body) setTimeout(() => { if (back.isConnected && !back.closest('[inert]')) back.focus() }, 0)
  },
  methods: {
    assistantLabel(item) { return item.assistantIsDefault ? defaultAssistantName(item.assistantName, key => this.$t(key)) : item.assistantName },
    startInChat() {
      this._suppressReturnFocus = true
      this.$emit('start-in-chat')
    },
    // Round-9 P0 #4: 仅在文字真实溢出被截断时才挂原生 title 提示，避免未截断标题被鼠标悬停时弹出的系统 tooltip 盖住下方说明行
    syncOverflowTitle(event, text) {
      const el = event && event.currentTarget
      if (!el) return
      const overflowing = (el.scrollWidth > el.clientWidth + 1) || (el.scrollHeight > el.clientHeight + 1)
      if (overflowing && text) el.setAttribute('title', text)
      else el.removeAttribute('title')
    },
    /** Resolves to whether the list was read; the assistant page slows its polling on false. */
    async load(quiet = false) {
      // 正在暂停 / 删除：这时读回来的可能还是改之前的样子
      if (quiet && this._changing) return
      const serial = ++this._serial, projectId = this.projectId
      if (!quiet) this.loading = true
      try {
        const list = await (this.embedded ? listAssistantAssignments(this.assistantId) : listAssignments(projectId))
        if (!this._alive || serial !== this._serial) return
        this.items = Array.isArray(list) ? list : []
        this.error = ''
        this.loaded = true
        this._failures = 0
        this.schedulePoll()
        return true
      } catch (error) {
        if (!this._alive || serial !== this._serial) return false
        this._failures = (this._failures || 0) + 1
        // A quiet refresh that fails keeps the rows the lawyer is looking at.
        if (!quiet || !this.items.length) this.error = errorText(error, this.$t('assignments.loadFailed'))
        this.loaded = true
        if (quiet) this.schedulePoll()
        return false
      } finally {
        if (this._alive && serial === this._serial) this.loading = false
      }
    },
    // 改一行期间不重读，在途的那次也作废
    async change(work) {
      this._changing = (this._changing || 0) + 1
      this._serial++
      try { return await work() } finally { this._changing-- }
    },
    schedulePoll() {
      clearTimeout(this._pollTimer)
      if (this.embedded) return   // 助理页自己定时重读（AssistantWorkspace.vue）
      if (this._alive && this.items.some(item => isRunActive(item) || waitingCount(item) > 0)) this._pollTimer = setTimeout(() => this.load(true), RUN_POLL_MS[Math.min(this._failures || 0, RUN_POLL_MS.length - 1)])
    },
    triggerText(item) { return triggerSentence(item.trigger, this.$t.bind(this), getAppLanguage()) },
    showInstructionSubtitle(item) {
      if (!item || !item.title || !item.instruction) return false
      return typeof shouldShowInstructionSubtitle === 'function'
        ? shouldShowInstructionSubtitle(item.title, item.instruction)
        : item.instruction !== item.title
    },
    instructionSubtitleText(item) {
      if (!item) return ''
      if (typeof instructionSubtitle === 'function') {
        return instructionSubtitle(item, this.$t.bind(this))
      }
      return this.showInstructionSubtitle(item) ? item.instruction : ''
    },
    pausedWaiting(item) { return (item && item.state === 'PAUSED' && Number(item.waitingFiles && item.waitingFiles.count)) || 0 },
    lastRun(item) {
      const waiting = waitingCount(item)
      if (waiting > 0) return { text: this.$t('assignments.lastRun.waiting', { count: waiting }, waiting), failed: false }
      return lastRunText(item.lastRun, this.$t.bind(this), getAppLanguage())
    },
    // 这件交办按哪个模型运行（dev-board#2817）。没有指定具体模型的旧交办：auto 到点再选，空的用默认模型
    modelOf(item) {
      if (!item || item.modelId === undefined) return { text: '' }
      if (item.modelName) return { text: this.$t('chat.moreModel') + ' ', name: item.modelName }
      return { text: this.$t(item.modelId ? 'chat.autoModelName' : 'admin.defaultModelLabel') }
    },
    // 助理页的一行：案件 · 触发 · 上次结果（暂停的写为什么停）· 模型 · 已花/上限
    lineOf(item) {
      const trigger = item.trigger && item.trigger.type === 'NEW_FILE' ? this.$t('assistants.triggerNewFile') : this.triggerText(item)
      const why = this.pausedWhy(item)
      const last = { key: 'last', ...(why ? { text: why } : this.lastRun(item)), entryId: this.entryIdOf(item) }
      return [{ key: 'place', text: item.projectName }, { key: 'trigger', text: trigger }, last, { key: 'model', ...this.modelOf(item) }, { key: 'spend', text: this.monthText(item) }].filter(part => part.text)
    },
    // 分组标题已经写了「已暂停」，行里只留原因；自己按的暂停没有原因
    pausedWhy(item) {
      if (item.state !== 'PAUSED') return ''
      const paused = this.$t('assignments.state.paused'), text = this.stateText(item)
      return text.startsWith(paused) ? text.slice(paused.length).replace(/^\s*[:：]\s*/, '') : text
    },
    openMenu(item, event) {
      this._menuItemId = item.id
      const actions = [{ key: 'openEdit', label: this.$t('assignments.edit') }, { key: 'remove', label: this.$t('common.delete'), danger: true }]
      if (item.state === 'ACTIVE') actions.unshift({ key: 'togglePause', label: this.$t('assignments.pause') })
      if (this.needsTopUp(item)) actions.unshift({ key: 'topUp', label: this.$t('errors.actions.topUp') })
      this.$emit('open-menu', { actions, label: this.$t('assignments.more'), anchor: event.currentTarget })
    },
    // 菜单开着时列表可能重读过：按 id 找现在的那一行
    runMenu(key) {
      if (key === 'topUp') return this.topUp()
      const item = this.items.find(row => row.id === this._menuItemId)
      if (item) this[key](item)
    },
    monthText(item) { return monthSpendText(item, this.$t.bind(this)) },
    // Runs counted at a stand-in estimate. Not repeated when the paused chip already says the cap rests on estimates.
    unconfirmedText(item) {
      const count = Number(item && item.spentMonth && item.spentMonth.unconfirmedRuns)
      if (!(count > 0) || (item.state === 'PAUSED' && item.spentMonth.capReachedWithUnconfirmed)) return ''
      return this.$t('assignments.month.unconfirmed', { count }, count)
    },
    isCapReached(item) { return capReached(item) },
    stateText(item) {
      if (item && item.state === 'ACTIVE' && capReached(item)) return this.$t('assignments.state.capReached')
      return stateLabel(item, this.$t.bind(this))
    },
    stateShort(item) {
      return item && item.state === 'PAUSED' ? this.$t('assignments.state.paused') : this.stateText(item)
    },
    currencyName(currency) { return currency === 'USD' || currency === 'CNY' ? this.$t('assignments.currency.' + currency) : (currency || '') },
    needsTopUp(item) {
      return item.state === 'PAUSED' && item.pausedReason === 'NO_BALANCE' && !topUpClosed()
    },
    topUp(event) {
      if (event && event.detail > 0 && event.currentTarget && typeof event.currentTarget.blur === 'function') event.currentTarget.blur()
      requireRecharge()
    },
    onKey(event) {
      if (event.key === 'Tab') { this.onTab(event); return }
      if (event.key !== 'Escape' || event.isComposing || event.keyCode === 229) return
      // The edit dialog (v-awd-modal) and the delete confirmation (AwdDialog) close themselves.
      if (this.editing || document.querySelector('.awd-dlg-mask')) return
      event.preventDefault(); event.stopPropagation()
      this.$emit('close')
    },
    // Walk L1: Tab stays inside the list. Without this the workbench's modal focus guard (utils/modalFocusGuard.js) sees
    // the full-screen mask covering the editor and parks focus on the mask.
    onTab(event) {
      if (event.isComposing || this.editing || document.querySelector('.awd-dlg-mask')) return
      const root = this.$refs.panel
      if (!root) return
      const controls = [...root.querySelectorAll('button, [href], input, select, textarea, [tabindex]:not([tabindex="-1"])')]
        .filter(el => !el.disabled && el.getAttribute('aria-hidden') !== 'true')
      event.preventDefault(); event.stopPropagation()
      if (!controls.length) { root.focus(); return }
      const at = controls.indexOf(document.activeElement)
      const next = event.shiftKey ? controls[at <= 0 ? controls.length - 1 : at - 1] : controls[(at + 1) % controls.length]
      next.focus()
    },
    entryIdOf(item) {
      const run = item && item.lastRun
      if (!run || !FINISHED.includes(run.status)) return ''
      const id = run.entryId ?? run.id
      return id != null && /^\d+$/.test(String(id)) ? String(id) : ''
    },
    // The 交办 label in the AI panel header counts active rows: tell the workbench a row changed state.
    notifyChanged(item) { uni.$emit('awd:assignments-changed', { projectId: this.embedded && item ? item.projectId : this.projectId, source: 'list' }) },
    applyServerRow(item, row) {
      if (row && typeof row === 'object' && String(row.id) === String(item.id)) Object.assign(item, row)
    },

    async togglePause(item, event) {
      // Round-4 Bug #12: pointer click blurs immediately so no sticky focus ring remains on 恢复; keyboard activation keeps focus
      if (event && event.detail > 0 && event.currentTarget && typeof event.currentTarget.blur === 'function') event.currentTarget.blur()
      const before = { state: item.state, pausedReason: item.pausedReason }
      const state = item.state === 'PAUSED' ? 'ACTIVE' : 'PAUSED'
      Object.assign(item, { state, pausedReason: state === 'PAUSED' ? 'USER' : null })
      try {
        this.applyServerRow(item, await this.change(() => updateAssignment(item.id, { state })))
        this.notifyChanged(item)
      } catch (error) {
        Object.assign(item, before)
        uni.showToast({ title: errorText(error, this.$t('assignments.actionFailed')), icon: 'none' })
      }
    },
    openEdit(item, event) {
      if (event && event.detail > 0 && event.currentTarget && typeof event.currentTarget.blur === 'function') event.currentTarget.blur()
      this._editTrigger = document.activeElement
      const isDateApproaching = !!(item && item.trigger && item.trigger.type === 'DATE_APPROACHING')
      this.editing = {
        id: item.id,
        instruction: item.instruction || '',
        cap: capToInput(item.capCents),
        currency: item.capCurrency,
        isDateApproaching,
        targetDate: isDateApproaching ? (item.trigger.targetDate || '') : '',
        leadDays: isDateApproaching && item.trigger.leadDays != null ? String(item.trigger.leadDays) : '0',
        error: '',
        saving: false,
      }
      this.$nextTick(() => { const el = this.$refs.instructionInput; const node = el && (el.$el || el); if (node && node.focus) node.focus() })
    },
    closeEdit() {
      if (this.editing && this.editing.saving) return
      this.editing = null
    },
    async saveEdit() {
      const draft = this.editing
      if (!draft || draft.saving) return
      const instruction = draft.instruction.trim()
      const capCents = capFromInput(draft.cap)
      if (!instruction) { draft.error = this.$t('assignments.instructionRequired'); return }
      if (capCents == null) { draft.error = this.$t('assignments.capInvalid'); return }
      const patch = { instruction, capCents }
      if (draft.isDateApproaching) {
        const targetDate = String(draft.targetDate || '').trim()
        if (!/^\d{4}-\d{2}-\d{2}$/.test(targetDate)) { draft.error = this.$t('assignments.targetDateInvalid'); return }
        const leadRaw = String(draft.leadDays ?? '').trim()
        const leadDays = /^\d{1,3}$/.test(leadRaw) ? Number(leadRaw) : -1
        if (leadDays < 0 || leadDays > 365) { draft.error = this.$t('assignments.leadDaysInvalid'); return }
        patch.targetDate = targetDate
        patch.leadDays = leadDays
      }
      const item = this.items.find(row => row.id === draft.id)
      draft.saving = true; draft.error = ''
      try {
        const row = await updateAssignment(draft.id, patch)
        if (item) { Object.assign(item, { instruction, capCents }); this.applyServerRow(item, row) }
        this.notifyChanged(item)
        if (this.editing === draft) this.editing = null
      } catch (error) {
        // Keep the dialog and the typed text; say why it did not save.
        draft.saving = false
        draft.error = errorText(error, this.$t('assignments.actionFailed'))
      }
    },
    async remove(item, event) {
      if (event && event.detail > 0 && event.currentTarget && typeof event.currentTarget.blur === 'function') event.currentTarget.blur()
      const { confirm } = await showDialog({
        title: this.$t('assignments.deleteTitle'),
        content: this.$t('assignments.deleteBody'),
        confirmText: this.$t('common.delete'),
        danger: true,
      })
      if (!confirm || !this._alive) return
      const index = this.items.indexOf(item)
      if (index < 0) return
      this.items.splice(index, 1)
      try {
        await this.change(() => deleteAssignment(item.id))
        this.notifyChanged(item)
      } catch (error) {
        if (!this._alive) return
        this.items.splice(Math.min(index, this.items.length), 0, item)
        uni.showToast({ title: errorText(error, this.$t('assignments.actionFailed')), icon: 'none' })
      }
    },
  },
}
</script>

<style scoped>
.as-panel { display: flex; flex-direction: column; min-height: 0; }
.as-panel:focus { outline: none; }
.as-head { display: grid; grid-template-columns: 1fr auto 1fr; align-items: center; gap: 8px; padding: 6px 10px; background: var(--awd-bg); color: var(--awd-text-2); font-size: 12px; font-weight: 600; border-bottom: 1px solid var(--awd-border-subtle); }
.as-back-btn { justify-self: start; display: inline-flex; align-items: center; gap: 4px; margin: 0; padding-block: 3px; padding-inline: 4px 8px; border: 0; border-radius: 4px; background: transparent; color: var(--awd-accent-text); font: inherit; font-size: 12px; font-weight: 500; cursor: pointer; white-space: nowrap; }
.as-back-btn::after { border: 0; }
.as-back-btn svg { width: 14px; height: 14px; flex-shrink: 0; }
.as-back-btn:hover { background: var(--awd-accent-wash); }
.as-back-btn:focus:not(:focus-visible), .as-empty-cta:focus:not(:focus-visible), .as-toggle:focus:not(:focus-visible), .as-action-btn:focus:not(:focus-visible), .as-link:focus:not(:focus-visible) { outline: none; }
.as-back-btn:focus-visible, .as-empty-cta:focus-visible, .as-action-btn:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text); outline-offset: 1px; }
.as-head-title { text-align: center; font-size: 12px; font-weight: 600; color: var(--awd-text); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.as-head-spacer { display: block; }
.as-group { margin: 0; padding: 0 0 2px; font-size: 12px; font-weight: 600; color: var(--awd-text-2); }
section + section > .as-group { padding-top: 20px; }
.as-matter-spend { padding: 7px 12px; background: var(--awd-bg); border-bottom: 1px solid var(--awd-border); font-size: 11px; color: var(--awd-text-2); font-variant-numeric: tabular-nums; }
.as-empty { display: flex; flex-direction: column; align-items: center; padding-bottom: 20px; }
.as-empty-cta { margin: 4px 0 0; min-height: 30px; padding: 5px 14px; font-size: 12px; font-family: var(--awd-font-sans); }
.as-status { padding: 10px 12px; color: var(--awd-text-3); font-size: 13px; }
.as-error { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; padding: 10px 12px; font-size: 12px; color: var(--awd-danger-text); }
.as-error-text { flex: 1; min-width: 120px; overflow-wrap: anywhere; }
.as-small-btn { height: 26px; padding: 0 10px; font-size: 12px; margin: 0; font-family: var(--awd-font-sans); }
.as-list { list-style: none; margin: 0; padding: 0; container-type: inline-size; }
.as-chip-short { display: none; }
@container (max-width: 300px) {
  .as-chip-long { display: none; }
  .as-chip-short { display: inline; }
}
.as-row { display: flex; align-items: flex-start; gap: 6px; padding-block: 12px; padding-inline: 12px; background: var(--awd-surface); border-bottom: 1px solid var(--awd-border-subtle); transition: background-color 0.15s ease; }
.as-row:hover { background: var(--awd-accent-wash); }
.as-row.is-paused { background: var(--awd-surface); }
.as-row.is-paused:hover { background: var(--awd-surface); }
.as-main { flex: 1; min-width: 0; }
.as-text { margin: 0; font-size: 13px; font-weight: 500; line-height: 1.5; color: var(--awd-text); display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; overflow-wrap: anywhere; }
.is-paused .as-text, .is-paused .as-instruction, .is-paused .as-meta { color: var(--awd-text-3); }
.is-paused .as-chip { color: var(--awd-text-2); font-weight: 600; }
.as-row-actions { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; margin-top: 8px; }
.as-toggle { flex-shrink: 0; margin: 0; padding: 2px 10px; min-height: 24px; border: 1px solid var(--awd-border); border-radius: 4px; background: var(--awd-surface); color: var(--awd-text); font: inherit; font-size: 11px; line-height: 1.6; cursor: pointer; white-space: nowrap; transition: background-color 0.15s ease, border-color 0.15s ease, color 0.15s ease; }
.as-toggle::after { border: 0; }
.as-toggle:hover { color: var(--awd-accent-text); border-color: var(--awd-border-strong); background: var(--awd-accent-wash); }
.as-action-btn { flex-shrink: 0; margin: 0; padding: 2px 10px; min-height: 24px; border: 1px solid var(--awd-border-subtle); border-radius: 4px; background: var(--awd-surface); color: var(--awd-text-2); font: inherit; font-size: 11px; line-height: 1.6; cursor: pointer; white-space: nowrap; transition: background-color 0.15s ease, border-color 0.15s ease, color 0.15s ease; }
.as-action-btn::after { border: 0; }
.as-action-btn:hover { color: var(--awd-accent-text); border-color: var(--awd-border); background: var(--awd-bg); }
.as-action-btn.is-danger { color: var(--awd-text-3); }
.as-action-btn.is-danger:hover,
.as-action-btn.is-danger:focus-visible { color: var(--awd-danger-text); border-color: var(--awd-danger); background: var(--awd-danger-soft); }
.as-action-btn.is-danger:focus-visible { outline-color: var(--awd-danger); }
.as-toggle:focus-visible, .as-link:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text); outline-offset: 1px; }
.as-link { display: inline; margin: 0; padding: 0; border: 0; background: transparent; color: inherit; font: inherit; line-height: inherit; text-decoration: underline; text-decoration-color: var(--awd-border); text-underline-offset: 2px; cursor: pointer; }
.as-link::after { border: 0; }
.as-link:hover { color: var(--awd-accent-text); text-decoration-color: currentColor; }
.as-instruction { margin: 1px 0 0; font-size: 12px; line-height: 1.5; color: var(--awd-text-2); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
/* 实走 X1: lines flow like text (no flex, no separator dots); items keep a gap, the state chip wraps with the line */
.as-meta { display: block; margin: 6px 0 0; font-size: 11px; line-height: 1.6; color: var(--awd-text-3); overflow-wrap: break-word; }
.as-meta .is-failed { color: var(--awd-danger-text); }
.as-meta-cost { margin-top: 4px; }
.as-item { display: inline; margin-inline-end: 6px; }
.as-item:last-child { margin-inline-end: 0; }
.as-sep { display: inline; margin-inline-end: 6px; color: var(--awd-text-3); }
/* 复审 19 跟进 3：状态行的每一项（触发「新文件进入本项目时」、上次 …）不在词组中间断开：每项是一个整体，放不下就整项挪到
   下一行（状态标签照旧在前）；CJK 不按字断（keep-all），有空格的文字只在词与词之间断，一项比整行还长时才在词内断 */
.as-meta-run .as-item { display: inline-block; max-width: 100%; word-break: keep-all; overflow-wrap: anywhere; }
.as-keep { white-space: nowrap; }
.as-chip { display: inline-block; max-width: 100%; box-sizing: border-box; margin-inline-end: 10px; padding: 1px 7px; border-radius: 3px; background: var(--awd-surface-2); color: var(--awd-text-2); line-height: 16px; -webkit-box-decoration-break: clone; box-decoration-break: clone; }
.as-chip.is-active { background: var(--awd-accent-wash); color: var(--awd-accent-text); font-weight: 500; }
.as-chip.is-done { background: var(--awd-surface-2); color: var(--awd-text-2); font-weight: 500; }
.as-chip.is-warn { background: var(--awd-warning-soft, var(--awd-surface-2)); color: var(--awd-warning-text); font-weight: 500; }
.as-row.is-completed .as-text { color: var(--awd-text-2); }
.as-date-row { display: flex; flex-wrap: wrap; gap: 12px; align-items: flex-end; }
.as-date-field { display: flex; flex-direction: column; gap: 6px; flex: 1; min-width: 160px; }
.as-lead-field { display: flex; flex-direction: column; gap: 6px; width: 120px; }
.as-date-input, .as-lead-input { font-variant-numeric: tabular-nums; }
.as-row:hover .as-chip { background: var(--awd-surface-3); }
.as-row:hover .as-chip.is-active { background: var(--awd-accent-soft); }
/* 助理页：行从整页那条左边线起，不铺底色 */
.is-embedded .as-matter-spend { padding: 0 0 16px; background: transparent; border: 0; }
.is-embedded .as-row, .is-embedded .as-row:hover { align-items: center; padding-inline: 0; background: transparent; }
.is-embedded .as-meta { margin-top: 2px; font-size: 12px; overflow: hidden; }
/* 分隔点画在每一项前面，整行往外挪一个点的宽度再裁掉：换行时行首行尾都不留点 */
.as-line { display: flex; flex-wrap: wrap; margin-inline-start: -16px; }
.as-line .as-item { display: block; margin: 0; }
.as-line .as-item::before { content: '·'; display: inline-block; width: 16px; text-align: center; color: var(--awd-text-3); }
.is-embedded .is-paused .as-text { color: var(--awd-text); }
.as-more { flex: none; display: grid; place-items: center; width: 28px; height: 28px; margin: 0; margin-inline-end: -6px; padding: 0; border: 0; border-radius: var(--awd-radius-sm); background: transparent; color: var(--awd-text-2); line-height: 1; cursor: pointer; transition: background-color var(--awd-motion-fast) ease; }
.as-more::after { border: 0; }
.as-more:hover { background: var(--awd-surface-2); color: var(--awd-text); }
.as-more:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text); outline-offset: -2px; }
.as-more svg { width: 16px; height: 16px; }

/* 编辑框：沿用 awd-dialog 的形制（遮罩 / 头 / 体 / 脚） */
.as-dialog-mask { position: fixed; inset: 0; z-index: 10010; display: flex; align-items: center; justify-content: center; background: var(--awd-overlay); }
.as-dialog { width: 460px; max-width: calc(100vw - 32px); box-sizing: border-box; background: var(--awd-surface); border-radius: var(--awd-radius-dialog); box-shadow: var(--awd-shadow-lg); overflow: hidden; animation: as-dialog-in 0.16s ease-out; }
.as-dialog-header { padding: 18px 20px 12px; font-size: var(--awd-font-size-title); font-weight: 600; color: var(--awd-text); }
.as-dialog-body { display: flex; flex-direction: column; gap: 6px; padding: 0 20px 16px; }
.as-field-label { margin-top: 6px; font-size: 12px; color: var(--awd-text-2); }
.as-input { box-sizing: border-box; width: 100%; padding: 7px 10px; border: 1px solid var(--awd-border); border-radius: var(--awd-radius-md); background: var(--awd-surface); color: var(--awd-text); font: inherit; font-size: 13px; line-height: 1.6; }
.as-input:focus { outline: none; border-color: var(--awd-accent); }
.as-textarea { resize: vertical; min-height: 84px; }
.as-cap { width: 140px; font-variant-numeric: tabular-nums; }
.as-dialog-error { margin: 4px 0 0; font-size: 12px; color: var(--awd-danger-text); overflow-wrap: anywhere; }
.as-dialog-footer { display: flex; justify-content: flex-end; gap: 8px; padding: 12px 20px 18px; }
.as-dialog-footer .awd-btn { margin: 0; min-width: 72px; font-family: var(--awd-font-sans); }
.as-dialog-footer .awd-btn:disabled { opacity: .6; cursor: default; }
.as-dialog-footer .awd-btn:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text); outline-offset: 2px; }
@keyframes as-dialog-in { from { opacity: 0; transform: translateY(6px); } to { opacity: 1; transform: none; } }
@media (prefers-reduced-motion: reduce) { .as-dialog { animation: none; } }
</style>
