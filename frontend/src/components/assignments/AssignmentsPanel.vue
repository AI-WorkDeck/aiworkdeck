<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 交办列表（dev-board#2509）：AI 面板顶部「交办」打开的下拉。纯行，不套卡片；行内动作收进「⋯」。 -->
<template>
  <div ref="panel" class="as-panel" tabindex="-1" :aria-label="$t('assignments.title')">
    <div class="as-head">{{ $t('assignments.title') }}</div>
    <div v-if="loading && !loaded" class="as-status" role="status">{{ $t('common.loading') }}</div>
    <div v-else-if="error && !items.length" class="as-error" role="alert">
      <span class="as-error-text">{{ error }}</span>
      <component :is="'button'" type="button" class="awd-btn awd-btn-secondary as-small-btn" @click="load()">{{ $t('common.retry') }}</component>
    </div>
    <AwdEmptyState v-else-if="!items.length" :title="$t('assignments.emptyTitle')" :hint="$t('assignments.emptyHint')" />
    <ul v-else class="as-list">
      <li v-for="item in items" :key="item.id" class="as-row" :class="{ 'is-paused': item.state === 'PAUSED' }">
        <div class="as-main">
          <p class="as-text" :title="item.title || item.instruction">{{ item.title || item.instruction }}</p>
          <p v-if="item.title && item.instruction && item.instruction !== item.title" class="as-instruction" :title="item.instruction">{{ item.instruction }}</p>
          <!-- 实走 X1（窄面板复查）：两行，没有分隔点——各项之间只留空隙，换行时不会有「·」开头或结尾。
               第一行是状态行：状态（含暂停原因）、触发、上次 …，像文字一样接着排，状态不单占一行；第二行：本月运行 … 与未确认的说明 -->
          <p class="as-meta as-meta-run">
            <!-- 窄面板（列表宽 ≤300px）：状态行只写短状态（已暂停），原因留在悬停提示里，详情里本来就有说明 -->
            <span v-if="stateText(item)" class="as-chip" :title="stateText(item)"><span :class="{ 'as-chip-long': stateShort(item) !== stateText(item) }">{{ stateText(item) }}</span><span v-if="stateShort(item) !== stateText(item)" class="as-chip-short">{{ stateShort(item) }}</span></span>
            <span class="as-item">{{ triggerText(item) }}</span>
            <span class="as-item" :class="{ 'is-failed': lastRun(item).failed }"><component :is="'button'" v-if="entryIdOf(item)" type="button" class="as-link" @click="$emit('open-entry', entryIdOf(item))">{{ lastRun(item).text }}</component><template v-else>{{ lastRun(item).text }}</template></span>
            <!-- 复审 19 跟进 5：暂停期间有文件等着，说有几份等恢复后再读 -->
            <span v-if="pausedWaiting(item)" class="as-item">{{ $t('assignments.lastRun.waitingPaused', { count: pausedWaiting(item) }, pausedWaiting(item)) }}</span>
          </p>
          <p v-if="monthText(item) || unconfirmedText(item)" class="as-meta as-meta-cost">
            <span v-if="monthText(item)" class="as-item as-keep">{{ monthText(item) }}</span>
            <span v-if="unconfirmedText(item)" class="as-item">{{ unconfirmedText(item) }}</span>
          </p>
        </div>
        <!-- 拍摄第一轮：暂停 / 恢复放在行上，看得见；编辑与删除留在「⋯」里 -->
        <component :is="'button'" type="button" class="as-toggle" :aria-pressed="item.state === 'PAUSED' ? 'true' : 'false'" @click="togglePause(item)">{{ item.state === 'PAUSED' ? $t('assignments.resume') : $t('assignments.pause') }}</component>
        <component :is="'button'" type="button" class="as-more" :title="$t('assignments.more')" :aria-label="$t('assignments.more')"
          aria-haspopup="menu" :aria-expanded="menu && menu.id === item.id ? 'true' : 'false'" @click.stop="openMenu(item, $event)">
          <svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><circle cx="5" cy="12" r="1.6" /><circle cx="12" cy="12" r="1.6" /><circle cx="19" cy="12" r="1.6" /></svg>
        </component>
      </li>
    </ul>

    <Teleport to="body">
      <div v-if="menu" class="as-menu-mask" @click="closeMenu(true)" @contextmenu.prevent="closeMenu(true)"></div>
      <div v-if="menu" ref="menuEl" class="as-menu" role="menu" :style="{ left: menu.x + 'px', top: menu.y + 'px' }" @keydown="onMenuKey">
        <component :is="'button'" v-if="menuItem && menuItem.state === 'PAUSED' && menuItem.pausedReason === 'NO_BALANCE'" type="button" role="menuitem" class="as-menu-item" @click="runMenu('topUp')">{{ $t('errors.actions.topUp') }}</component>
        <component :is="'button'" type="button" role="menuitem" class="as-menu-item" @click="runMenu('edit')">{{ $t('assignments.edit') }}</component>
        <component :is="'button'" type="button" role="menuitem" class="as-menu-item is-danger" @click="runMenu('delete')">{{ $t('common.delete') }}</component>
      </div>

      <div v-if="editing" v-awd-modal="closeEdit" class="as-dialog-mask" @click.self="closeEdit">
        <div class="as-dialog" role="dialog" aria-modal="true" :aria-label="$t('assignments.editTitle')">
          <div class="as-dialog-header">{{ $t('assignments.editTitle') }}</div>
          <div class="as-dialog-body">
            <label class="as-field-label" for="as-edit-instruction">{{ $t('assignments.editInstruction') }}</label>
            <component :is="'textarea'" id="as-edit-instruction" ref="instructionInput" class="as-input as-textarea" rows="4" maxlength="2000"
              :value="editing.instruction" @input="editing.instruction = $event.target.value" />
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
import { triggerSentence, lastRunText, monthSpendText, stateLabel, capFromInput, capToInput } from '@/utils/assignmentFormat.js'
import { showDialog } from '@/utils/dialog.js'
import { errorText } from '@/utils/errorToast.js'
import { requireRecharge } from '@/utils/requireAccount.js'
import { setGlobalOverlay } from '@/utils/overlayState.js'
import { getAppLanguage } from '@/utils/appLanguage.js'

const MENU_WIDTH = 152
// While a row is running or queued the list re-reads itself this often (dev-board#2509), and stops when none is.
const RUN_POLL_MS = 4000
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
  props: { projectId: { type: String, required: true } },
  emits: ['close', 'open-entry'],
  data: () => ({ items: [], loading: false, loaded: false, error: '', menu: null, editing: null }),
  computed: {
    menuItem() { return this.menu ? this.items.find(item => item.id === this.menu.id) || null : null },
  },
  watch: {
    projectId() { this.items = []; this.loaded = false; this.load() },
    editing(value, old) { if (!!value !== !!old) setGlobalOverlay(!!value, this._overlayKey) },
  },
  mounted() {
    this._alive = true
    this._overlayKey = 'assignments-edit-' + (++instanceSeq)
    this._serial = 0
    this._onChanged = (event) => { if (!event || event.projectId == null || String(event.projectId) === String(this.projectId)) this.load(true) }
    this._onFocus = () => this.load(true)
    this._onMessages = () => this.load(true)
    this._onKey = (event) => this.onKey(event)
    uni.$on('awd:assignments-changed', this._onChanged)
    // A background run ends by leaving an entry in the message center; nothing else tells this list.
    uni.$on('awd:message-center-changed', this._onMessages)
    // A new file may make a row say 「有 1 份新文件，稍后开始」.
    uni.$on('awd:files-changed', this._onChanged)
    window.addEventListener('focus', this._onFocus)
    window.addEventListener('keydown', this._onKey, true)
    // 复审 F11-4: the chat under the list is inert while it is open, so focus moves into the list and goes back on close.
    this._returnFocus = document.activeElement
    if (this.$refs.panel && this.$refs.panel.focus) this.$refs.panel.focus()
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
    setGlobalOverlay(false, this._overlayKey)
    // The host lifts inert in the same update that removes this list: give focus back once that has happened.
    const back = this._returnFocus
    this._returnFocus = null
    if (back && back !== document.body) setTimeout(() => { if (back.isConnected && !back.closest('[inert]')) back.focus() }, 0)
  },
  methods: {
    async load(quiet = false) {
      const serial = ++this._serial, projectId = this.projectId
      if (!quiet) this.loading = true
      try {
        const list = await listAssignments(projectId)
        if (!this._alive || serial !== this._serial) return
        this.items = Array.isArray(list) ? list : []
        this.error = ''
        this.loaded = true
        this.schedulePoll()
      } catch (error) {
        if (!this._alive || serial !== this._serial) return
        // A quiet refresh that fails keeps the rows the lawyer is looking at.
        if (!quiet || !this.items.length) this.error = errorText(error, this.$t('assignments.loadFailed'))
        this.loaded = true
        if (quiet) this.schedulePoll()
      } finally {
        if (this._alive && serial === this._serial) this.loading = false
      }
    },
    schedulePoll() {
      clearTimeout(this._pollTimer)
      if (this._alive && this.items.some(item => isRunActive(item) || waitingCount(item) > 0)) this._pollTimer = setTimeout(() => this.load(true), RUN_POLL_MS)
    },
    triggerText(item) { return triggerSentence(item.trigger, this.$t.bind(this)) },
    pausedWaiting(item) { return (item && item.state === 'PAUSED' && Number(item.waitingFiles && item.waitingFiles.count)) || 0 },
    lastRun(item) {
      const waiting = waitingCount(item)
      if (waiting > 0) return { text: this.$t('assignments.lastRun.waiting', { count: waiting }, waiting), failed: false }
      return lastRunText(item.lastRun, this.$t.bind(this), getAppLanguage())
    },
    monthText(item) { return monthSpendText(item, this.$t.bind(this)) },
    // Runs counted at a stand-in estimate. Not repeated when the paused chip already says the cap rests on estimates.
    unconfirmedText(item) {
      const count = Number(item && item.spentMonth && item.spentMonth.unconfirmedRuns)
      if (!(count > 0) || (item.state === 'PAUSED' && item.spentMonth.capReachedWithUnconfirmed)) return ''
      return this.$t('assignments.month.unconfirmed', { count }, count)
    },
    stateText(item) {
      const paused = stateLabel(item, this.$t.bind(this))
      if (paused || item.state === 'PAUSED') return paused
      return capReached(item) ? this.$t('assignments.state.capReached') : ''
    },
    stateShort(item) {
      return item.state === 'PAUSED' ? this.$t('assignments.state.paused') : this.stateText(item)
    },
    currencyName(currency) { return currency === 'USD' || currency === 'CNY' ? this.$t('assignments.currency.' + currency) : (currency || '') },

    openMenu(item, event) {
      if (this.menu && this.menu.id === item.id) { this.closeMenu(true); return }
      // Below the whole row (above it when there is no room), so the menu never covers the row's own text.
      const trigger = event.currentTarget.getBoundingClientRect()
      const row = (event.currentTarget.closest && event.currentTarget.closest('.as-row')) || event.currentTarget
      const rect = { right: trigger.right, top: row.getBoundingClientRect().top, bottom: row.getBoundingClientRect().bottom }
      const x = Math.max(8, Math.min(rect.right - MENU_WIDTH, window.innerWidth - MENU_WIDTH - 8))
      const below = rect.bottom + 4
      const height = menuHeight(item)
      const y = below + height > window.innerHeight - 8 ? Math.max(8, rect.top - height - 4) : below
      this._menuTrigger = event.currentTarget
      this.menu = { id: item.id, x, y }
      this.$nextTick(() => { const first = this.$refs.menuEl && this.$refs.menuEl.querySelector('.as-menu-item'); if (first) first.focus() })
    },
    closeMenu(refocus = false) {
      this.menu = null
      const trigger = this._menuTrigger
      this._menuTrigger = null
      if (refocus && trigger && trigger.isConnected) trigger.focus()
    },
    onMenuKey(event) {
      if (event.key !== 'ArrowDown' && event.key !== 'ArrowUp') return
      const items = [...this.$refs.menuEl.querySelectorAll('.as-menu-item')]
      const at = items.indexOf(document.activeElement)
      const next = items[(at + (event.key === 'ArrowDown' ? 1 : items.length - 1)) % items.length]
      if (next) { event.preventDefault(); next.focus() }
    },
    onKey(event) {
      if (event.key === 'Tab') { this.onTab(event); return }
      if (event.key !== 'Escape' || event.isComposing || event.keyCode === 229) return
      // The edit dialog (v-awd-modal) and the delete confirmation (AwdDialog) close themselves.
      if (this.editing || document.querySelector('.awd-dlg-mask')) return
      event.preventDefault(); event.stopPropagation()
      if (this.menu) this.closeMenu(true)
      else this.$emit('close')
    },
    // Walk L1: Tab stays inside the list. Without this the workbench's modal focus guard (utils/modalFocusGuard.js) sees
    // the full-screen mask covering the editor and parks focus on the mask, so the row's ⋯ was never reachable.
    // Handled in the window capture phase, before that guard (it yields to a prevented event).
    onTab(event) {
      if (event.isComposing || this.editing || document.querySelector('.awd-dlg-mask')) return
      if (this.menu) { event.preventDefault(); this.closeMenu(true); return }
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
    runMenu(action) {
      const item = this.menuItem
      this.closeMenu()
      if (!item) return
      if (action === 'topUp') requireRecharge()
      else if (action === 'edit') this.openEdit(item)
      else if (action === 'delete') this.remove(item)
    },
    entryIdOf(item) {
      const run = item && item.lastRun
      if (!run || !FINISHED.includes(run.status)) return ''
      const id = run.entryId ?? run.id
      return id != null && /^\d+$/.test(String(id)) ? String(id) : ''
    },
    // The 交办 label in the AI panel header counts active rows: tell the workbench a row changed state.
    notifyChanged() { uni.$emit('awd:assignments-changed', { projectId: this.projectId, source: 'list' }) },
    applyServerRow(item, row) {
      if (row && typeof row === 'object' && String(row.id) === String(item.id)) Object.assign(item, row)
    },

    async togglePause(item) {
      const before = { state: item.state, pausedReason: item.pausedReason }
      const state = item.state === 'PAUSED' ? 'ACTIVE' : 'PAUSED'
      Object.assign(item, { state, pausedReason: state === 'PAUSED' ? 'USER' : null })
      try {
        this.applyServerRow(item, await updateAssignment(item.id, { state }))
        this.notifyChanged()
      } catch (error) {
        Object.assign(item, before)
        uni.showToast({ title: errorText(error, this.$t('assignments.actionFailed')), icon: 'none' })
      }
    },
    openEdit(item) {
      this._editTrigger = document.activeElement
      this.editing = { id: item.id, instruction: item.instruction || '', cap: capToInput(item.capCents), currency: item.capCurrency, error: '', saving: false }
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
      const item = this.items.find(row => row.id === draft.id)
      draft.saving = true; draft.error = ''
      try {
        const row = await updateAssignment(draft.id, { instruction, capCents })
        if (item) { Object.assign(item, { instruction, capCents }); this.applyServerRow(item, row) }
        if (this.editing === draft) this.editing = null
      } catch (error) {
        // Keep the dialog and the typed text; say why it did not save.
        draft.saving = false
        draft.error = errorText(error, this.$t('assignments.actionFailed'))
      }
    },
    async remove(item) {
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
        await deleteAssignment(item.id)
        this.notifyChanged()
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
.as-head { padding: 6px 12px; background: var(--awd-bg); color: var(--awd-text-2); font-size: 11px; font-weight: 600; border-bottom: 1px solid var(--awd-border-subtle); }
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
.as-row { display: flex; align-items: flex-start; gap: 6px; padding-block: 9px; padding-inline: 12px 8px; border-bottom: 1px solid var(--awd-border-subtle); }
.as-row:hover { background: var(--awd-surface-2); }
.as-main { flex: 1; min-width: 0; }
.as-text { margin: 0; font-size: 13px; line-height: 1.5; color: var(--awd-text); display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; overflow-wrap: anywhere; }
.is-paused .as-text, .is-paused .as-instruction, .is-paused .as-meta { color: var(--awd-text-3); }
.is-paused .as-chip { color: var(--awd-text-2); font-weight: 600; }
.as-toggle { flex-shrink: 0; align-self: flex-start; margin: 0; padding: 2px 8px; min-height: 24px; border: 1px solid var(--awd-border); border-radius: 4px; background: var(--awd-surface); color: var(--awd-text-2); font: inherit; font-size: 11px; line-height: 1.6; cursor: pointer; white-space: nowrap; }
.as-toggle::after { border: 0; }
.as-toggle:hover { color: var(--awd-accent-text); background: var(--awd-surface-2); }
.as-toggle:focus-visible, .as-link:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text); outline-offset: 1px; }
.as-link { display: inline; margin: 0; padding: 0; border: 0; background: transparent; color: inherit; font: inherit; line-height: inherit; text-decoration: underline; text-decoration-color: var(--awd-border); text-underline-offset: 2px; cursor: pointer; }
.as-link::after { border: 0; }
.as-link:hover { color: var(--awd-accent-text); text-decoration-color: currentColor; }
.as-instruction { margin: 1px 0 0; font-size: 12px; line-height: 1.5; color: var(--awd-text-2); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
/* 实走 X1: lines flow like text (no flex, no separator dots); items keep a gap, the state chip wraps with the line */
.as-meta { display: block; margin: 3px 0 0; font-size: 11px; line-height: 1.6; color: var(--awd-text-3); overflow-wrap: break-word; }
.as-meta .is-failed { color: var(--awd-danger-text); }
.as-meta-cost { margin-top: 1px; }
.as-item { display: inline; margin-inline-end: 8px; }
.as-item:last-child { margin-inline-end: 0; }
/* 复审 19 跟进 3：状态行的每一项（触发「新文件进入本项目时」、上次 …）不在词组中间断开：每项是一个整体，放不下就整项挪到
   下一行（状态标签照旧在前）；CJK 不按字断（keep-all），有空格的文字只在词与词之间断，一项比整行还长时才在词内断 */
.as-meta-run .as-item { display: inline-block; max-width: 100%; word-break: keep-all; overflow-wrap: anywhere; }
.as-keep { white-space: nowrap; }
.as-chip { display: inline-block; max-width: 100%; box-sizing: border-box; margin-inline-end: 8px; padding: 0 6px; border-radius: 3px; background: var(--awd-surface-2); color: var(--awd-text-2); line-height: 16px; -webkit-box-decoration-break: clone; box-decoration-break: clone; }
.as-row:hover .as-chip { background: var(--awd-surface-3); }
.as-more { flex-shrink: 0; display: inline-flex; align-items: center; justify-content: center; width: 24px; height: 24px; margin: 0; padding: 0; border: 0; border-radius: 4px; background: transparent; color: var(--awd-text-3); cursor: pointer; font: inherit; }
.as-more::after { border: 0; }
.as-more svg { width: 14px; height: 14px; }
.as-more:hover, .as-more[aria-expanded='true'] { color: var(--awd-accent-text); background: var(--awd-surface-3); }
.as-more:focus-visible, .as-menu-item:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text); outline-offset: -2px; }

/* 行内菜单：与历史对话行的「⋯」菜单同款（dock-menu 的尺寸与层级） */
.as-menu-mask { position: fixed; inset: 0; z-index: 10004; }
.as-menu { position: fixed; z-index: 10005; width: 152px; box-sizing: border-box; padding: 4px 0; background: var(--awd-surface); border: 1px solid var(--awd-border); border-radius: 6px; box-shadow: var(--awd-shadow-md); }
.as-menu-item { display: flex; align-items: center; width: 100%; height: 28px; margin: 0; padding: 0 12px; border: 0; border-radius: 0; background: transparent; color: var(--awd-text); font: inherit; font-size: var(--awd-panel-fs, 12px); text-align: start; cursor: pointer; }
.as-menu-item::after { border: 0; }
.as-menu-item:hover { background: var(--awd-surface-2); }
.as-menu-item.is-danger:hover { color: var(--awd-danger-text); }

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
