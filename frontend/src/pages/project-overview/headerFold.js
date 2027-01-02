// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The top bar's two sides are equally wide whatever they hold, so 「对话 | 工作台」 between them never moves
// (dev-board#3030). What a side has no room for goes into 「⋯」, one step at a time, measured against the real width:
// words are 20 languages long, so window-width breakpoints cannot decide this.
//
// Folded steps are listed in `data-fold` on .project-header; project-overview.scss hides what each step names.
// Spread into the component's data / computed / methods like themeSwitch.js: `this` is the project-overview page.
import { themeMenuKeyAction } from './themeMenuKeys.js'

// In give-way order. `sel`: what the step hides (a step with nothing to hide is skipped).
// `menu`: its function moves into 「⋯」, so it is skipped where there is no 「⋯」 (client view).
const START_STEPS = [
  { key: 'copy', sel: '.scratch-copy-btn', menu: true },
  { key: 'promote', sel: '.scratch-promote-btn', menu: true },
  { key: 'collab-text', sel: '.collab-chip-text' },
]
const END_STEPS = [
  { key: 'lang-name', sel: '.header-lang-picker .awd-lang-current' },
  { key: 'update-label', sel: '.update-label' },
  { key: 'tools', sel: '.header-tools-optional', menu: true },
  { key: 'settings', sel: '.signed-out-settings', menu: true },
  { key: 'expired-label', sel: '.header-login-btn.is-expired .account-entry-label' },
  { key: 'split', sel: '.split-btn', menu: true },
  { key: 'bottom', sel: '.bottom-panel-btn', menu: true },
  { key: 'lang', sel: '.header-lang-picker .awd-lang-trigger', menu: true },
  { key: 'theme', sel: '.theme-btn', menu: true },
  { key: 'panels', sel: '.side-panel-btn', menu: true },
  { key: 'login-label', sel: '.header-login-btn .account-entry-label' },
]
const NAME_MIN = 160 // px the case name keeps before the buttons beside it give way (less if the name is shorter)
const CHIP_TEXT_MIN = 60 // px of a cut-off team status still worth reading

const NARROW = 768 // px: three layout names and a readable case name do not fit side by side below this

const shown = (el) => !!el && el.getClientRects().length > 0

export const headerFoldData = () => ({
  headerMoreOpen: false, // 「⋯」菜单（Q28 / X-S10）
  statusMoreOpen: false, // 窄屏底栏「⋯」菜单
  headerFolded: [],
})

export const headerFoldComputed = {
  // What is in 「⋯」 now, in the order it has in the bar
  headerMoreItems() {
    const folded = (key) => this.headerFolded.includes(key)
    const items = []
    const add = (key, label, run, on = false) => items.push({ key, label, run, on })
    // 事务所布局的顶栏不放案件名和它的下拉（左栏已经有了），那几项收在这里
    if (this.isFirmMode) {
      if (this.hasNamedProject) {
        if (this.canRenameProject) add('rename', this.$t('workbench.renameProject'), () => this.startRenameProject())
        add('home', this.$t('workbench.projectHome'), () => this.goProjectHome())
        add('export', this.$t('version.archiveMenuExport'), () => this.openMatterArchive('export'))
      }
      add('verify', this.$t('version.archiveMenuVerify'), () => this.openMatterArchive('verify'))
      add('projects', this.$t('workbench.allProjects'), () => this.goAllProjects())
      if (this.hasNamedProject) add('close', this.$t('workbench.closeProject'), () => this.closeProjectFromSwitcher())
    }
    if (folded('firm')) add('firm', this.$t('workbench.firm.mode'), () => this.switchViewMode('firm'))
    if (folded('promote')) add('promote', this.$t('workbench.chatMode.promoteAction'), () => this.handlePromoteScratchWorkspace())
    if (folded('copy')) add('copy', this.$t('workbench.scratchCopyAction'), () => this.openScratchTransfer())
    if (folded('lang')) add('language', this.$t('common.languagePickerLabel'), () => this.$refs.headerLangPicker.openDropdown())
    if (folded('theme')) add('appearance', this.$t('workbench.appearance'), () => this.openThemeMenu(this.themeCurrentIndex()))
    if (folded('panels') && !this.isFirmMode) add('sidebar', this.sidebarCollapsed ? this.$t('workbench.expandSidebar') : this.$t('workbench.collapseSidebar'), () => this.toggleSidebar(), !this.sidebarCollapsed)
    if (folded('bottom')) add('bottom', this.$t('workbench.toolsPanel'), () => this.toggleToolsPanel(), this.showToolsPanel)
    if (folded('panels') && !this.isFirmMode && this.hasProject) add('ai', this.$t('workbench.aiAssistant'), () => this.toggleAiPanel(), this.showAiPanel)
    if (folded('panels') && !this.isFirmMode && this.isChatMode && this.chatHasCanvasTabs) add('canvas', this.chatCanvasVisible ? this.$t('workbench.chatMode.closeCanvas') : this.$t('workbench.chatMode.showCanvas'), () => this.toggleChatCanvas(), this.chatCanvasVisible)
    if (folded('split')) add('split', this.splitMode ? this.$t('workbench.closeSplit') : this.$t('workbench.openSplit'), () => this.toggleSplitMode(), this.splitMode)
    if (folded('tools')) {
      if (this.hasProject) add('ocr', this.$t('workbench.ocrCapture'), () => this.startOcrCapture())
      add('browser', this.$t('workbench.browserNewTabHint'), () => this.openBrowserTab())
      if (this.hasNamedProject) add('record', this.recordingToggleLabel, () => this.toggleRecording(), this.isRecording)
    }
    if (folded('settings')) add('settings', this.$t('workbench.settingsTabName'), () => this.onAvatarMenuSettings())
    return items
  },
  // 窄屏底栏「⋯ 更多工具」里的可操作项，顺序与底栏一致
  statusMoreItems() {
    const items = []
    const add = (key, label, run, opts = {}) => items.push({ key, label, run, ...opts })
    for (const t of (this.bottomToolsList || [])) {
      add('tool:' + t.key, t.label, () => this.openToolFromStatusBar(t.key), { on: !!(this.showToolsPanel && this.activeToolKey === t.key) })
    }
    if (this.isRecording) {
      add('recording', this.$t('workbench.recordingActive'), () => this.openSettingsTab({ nav: 'work_log' }), { dot: 'recording' })
    }
    if (this.hasNamedProject && this.versionWorkStatus && this.versionWorkStatus.enabled && (this.versionWorkStatus.working || this.versionWorkStatus.onDraft)) {
      add('version', this.versionWorkStatusLabel, () => this.goHandleAdoptConflict(), { dot: 'amber' })
    }
    if (this.collabLinked) {
      add('collab', this.collabStateText, () => this.openCollab('casefile'), { dot: this.collabTone })
    }
    return items
  },
  statusMoreAriaLabel() {
    const base = this.$t('workbench.moreTools')
    return this.isRecording ? `${base} · ${this.$t('workbench.recordingActive')}` : base
  },
}

export const headerFoldMethods = {
  setupHeaderFold() {
    if (typeof ResizeObserver === 'undefined' || this._headerFoldResize) return
    const header = this.$el && this.$el.querySelector && this.$el.querySelector('.project-header')
    if (!header) return
    // Both run before the next paint, so nothing is ever seen overlapping. Attributes are not watched: fitting writes one.
    this._headerFoldResize = new ResizeObserver(() => this.fitHeader())
    for (const sel of ['.header-left', '.header-right']) this._headerFoldResize.observe(header.querySelector(sel))
    this._headerFoldMutation = new MutationObserver(() => this.fitHeader())
    this._headerFoldMutation.observe(header, { childList: true, characterData: true, subtree: true })
    this.fitHeader()
  },
  teardownHeaderFold() {
    if (this._headerFoldResize) this._headerFoldResize.disconnect()
    if (this._headerFoldMutation) this._headerFoldMutation.disconnect()
    this._headerFoldResize = this._headerFoldMutation = null
  },

  fitHeader() {
    if (this.statusMoreOpen && typeof window !== 'undefined' && window.innerWidth > 768) {
      this.statusMoreOpen = false
    }
    const header = this.$el && this.$el.querySelector && this.$el.querySelector('.project-header')
    if (!shown(header)) return // another page is on top: sizes are 0
    const start = header.querySelector('.header-left')
    const end = header.querySelector('.header-right')
    const hasMenu = !!header.querySelector('.header-more-btn')
    const folded = []
    const write = () => { header.dataset.fold = folded.join(' ') }
    const fold = (steps, fits) => {
      for (const { key, sel, menu } of steps) {
        if (fits()) return
        if ((menu && !hasMenu) || !shown(header.querySelector(sel))) continue
        folded.push(key)
        write()
      }
    }
    // 事务所布局：少用的一律收进「⋯」，顶上只留左右两个开关、消息和账户
    if (this.isFirmMode && hasMenu) folded.push(...[...START_STEPS, ...END_STEPS].filter(({ sel, menu }) => menu && header.querySelector(sel)).map(({ key }) => key))
    // 最窄时三个布局名和案件名放不下：不在事务所时，「事务所」先进「⋯」
    else if (hasMenu && window.innerWidth <= NARROW) folded.push('firm')
    write()
    fold(START_STEPS, () => this.headerStartFits(start))
    fold(END_STEPS, () => {
      const boxes = Array.from(end.children).filter(shown).map((el) => el.getBoundingClientRect())
      if (!boxes.length) return true
      const width = Math.max(...boxes.map((b) => b.right)) - Math.min(...boxes.map((b) => b.left))
      return width <= end.getBoundingClientRect().width + 0.5
    })
    // Beside the case facts the chip may end up with room for a letter or two: a dot says as much, and leaves the rest whole
    this.fitHeaderChip()
    const text = start.querySelector('.collab-chip-text')
    if (shown(text) && text.scrollHeight > text.clientHeight + 1 && text.getBoundingClientRect().width < CHIP_TEXT_MIN) {
      folded.push('collab-text')
      write()
      this.fitHeaderChip()
    }
    if (folded.join() !== this.headerFolded.join()) {
      this.headerFolded = folded
      if (!this.headerMoreItems.length) this.headerMoreOpen = false
    }
    // The button the keyboard was on has just moved into 「⋯」
    if (header.contains(document.activeElement) && !shown(document.activeElement)) this.focusHeaderMore()
  },

  // The case name is readable, and nothing in its row sticks out of the start side
  headerStartFits(start) {
    const row = start.querySelector('.project-title-row')
    if (!row) return true
    const chip = row.querySelector('.collab-chip')
    row.style.minWidth = '' // fitHeaderChip's floors, set again at the end
    if (chip) chip.style.minWidth = ''
    const name = row.querySelector('.project-name')
    if (name && name.getBoundingClientRect().width < Math.min(NAME_MIN, name.scrollWidth) - 0.5) return false
    const side = start.getBoundingClientRect()
    return Array.from(row.children).every((el) => {
      if (!shown(el) || ['absolute', 'fixed'].includes(getComputedStyle(el).position)) return true
      const box = el.getBoundingClientRect()
      return box.left >= side.left - 0.5 && box.right <= side.right + 0.5
    })
  },

  // ---- 「⋯」 by keyboard: same keys as the appearance menu; the trigger contains the menu, so one handler does both
  onHeaderMoreKey(e) {
    const key = e && e.key
    const items = Array.from(this.$el.querySelectorAll('.header-more-menu .theme-menu-item'))
    const index = items.indexOf(document.activeElement)
    const activate = key === 'Enter' || key === ' ' || key === 'Spacebar'
    if (!this.headerMoreOpen || (activate && index < 0)) {
      if (!activate && key !== 'ArrowDown' && key !== 'ArrowUp') return
      e.preventDefault()
      this.headerMoreOpen = !this.headerMoreOpen
      if (this.headerMoreOpen) this.$nextTick(() => {
        const now = this.$el.querySelectorAll('.header-more-menu .theme-menu-item')
        if (now.length) now[key === 'ArrowUp' ? now.length - 1 : 0].focus()
      })
      return
    }
    const act = themeMenuKeyAction(key, index < 0 && key === 'ArrowUp' ? 0 : index, items.length)
    if (!act) return
    if (!act.keepDefault) e.preventDefault()
    if (act.type === 'move') items[act.index].focus()
    else if (act.type === 'pick') this.runHeaderMoreItem(this.headerMoreItems[act.index])
    else {
      this.headerMoreOpen = false
      if (!act.keepDefault) this.focusHeaderMore()
    }
  },
  runHeaderMoreItem(item) {
    this.headerMoreOpen = false
    this.focusHeaderMore()
    if (item) item.run()
  },
  focusHeaderMore() {
    const el = this.$el && this.$el.querySelector && this.$el.querySelector('.header-more-btn')
    if (el && el.focus) el.focus()
  },
  // The language list was opened from 「⋯」: its own button is not there to take the focus back
  onHeaderLangClose() {
    if (this.headerFolded.includes('lang')) this.focusHeaderMore()
  },

  // ---- 底栏「⋯ 更多工具」键盘操作：照顶栏「⋯」的做法 ----
  onStatusMoreKey(e) {
    const key = e && e.key
    const items = Array.from(this.$el.querySelectorAll('.status-more-menu .theme-menu-item[role="menuitem"]'))
    const index = items.indexOf(document.activeElement)
    const activate = key === 'Enter' || key === ' ' || key === 'Spacebar'
    if (!this.statusMoreOpen || (activate && index < 0)) {
      if (!activate && key !== 'ArrowDown' && key !== 'ArrowUp') return
      e.preventDefault()
      this.statusMoreOpen = !this.statusMoreOpen
      if (this.statusMoreOpen) this.$nextTick(() => {
        const now = this.$el.querySelectorAll('.status-more-menu .theme-menu-item[role="menuitem"]')
        if (now.length) now[key === 'ArrowUp' ? now.length - 1 : 0].focus()
      })
      return
    }
    const act = themeMenuKeyAction(key, index < 0 && key === 'ArrowUp' ? 0 : index, items.length)
    if (!act) return
    if (!act.keepDefault) e.preventDefault()
    if (act.type === 'move') items[act.index].focus()
    else if (act.type === 'pick') this.runStatusMoreItem(this.statusMoreItems[act.index])
    else {
      this.statusMoreOpen = false
      if (!act.keepDefault) this.focusStatusMore()
    }
  },
  runStatusMoreItem(item) {
    this.statusMoreOpen = false
    this.focusStatusMore()
    if (item) item.run()
  },
  focusStatusMore() {
    const el = this.$el && this.$el.querySelector && this.$el.querySelector('.status-more-btn')
    if (el && el.focus) el.focus()
  },
}
