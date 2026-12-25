<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view class="office-nav" :class="kind" :aria-label="$t('editor.navigation.' + (kind === 'calc' ? 'sheets' : 'slides'))">
    <view v-if="kind === 'impress'" class="office-nav-heading">
      <text>{{ $t('editor.navigation.slides') }}</text><text class="office-nav-count">{{ items.length || '—' }}</text>
    </view>
    <view ref="list" class="office-nav-list" role="tablist" :aria-orientation="kind === 'calc' ? 'horizontal' : 'vertical'" @scroll="loadVisibleThumbnails">
      <template v-for="(item, index) in items" :key="item.id">
      <input v-if="renaming === item.id" ref="renameInput" v-model="renameText" class="office-nav-rename" maxlength="31"
             :aria-label="$t('editor.toolbar.calcSheetRename')" @keydown.enter.prevent="commitRename" @keydown.esc.prevent="cancelRename" @blur="commitRename" />
      <button v-else type="button" role="tab"
              class="office-nav-item" :class="{ selected: item.id === activeId }"
              :aria-selected="item.id === activeId" :tabindex="item.id === activeId ? 0 : -1"
              :title="item.name" :aria-label="kind === 'impress' ? $t('editor.navigation.slideLabel', { n: index + 1, name: item.name }) : item.name"
              @click="activate(item)" @keydown="onKey($event, index)">
        <template v-if="kind === 'impress'">
          <text class="office-nav-number">{{ index + 1 }}</text>
          <view class="office-nav-preview" :style="{ aspectRatio: (item.width || 4) + ' / ' + (item.height || 3) }">
            <img v-if="thumbnails[item.id]" :src="thumbnails[item.id]" alt="" draggable="false" />
            <text v-else class="office-nav-placeholder">{{ thumbnailErrors[item.id] ? $t('editor.navigation.previewFailed') : '…' }}</text>
          </view>
        </template>
        <text v-else class="office-nav-sheet-name">{{ item.name }}</text>
      </button>
      </template>
    </view>
    <!-- 巡检 20261203-0330：表格用户先右键/双击工作表标签；改名、删除不再只藏在工具栏菜单里。 -->
    <view v-if="sheetMenu" class="office-nav-menu awd-float" role="menu" :style="{ left: sheetMenu.x + 'px', top: sheetMenu.y + 'px' }" @contextmenu.prevent>
      <button type="button" role="menuitem" class="office-nav-menu-item" @click="startRename(sheetMenu.item)">{{ $t('editor.toolbar.calcSheetRename') }}</button>
      <button v-if="items.length > 1" type="button" role="menuitem" class="office-nav-menu-item danger" @click="deleteSheet(sheetMenu.item)">{{ $t('editor.toolbar.calcSheetDelete') }}</button>
    </view>
    <button v-if="kind === 'calc' && writable" type="button" role="button" tabindex="0" class="office-nav-add" :title="$t('editor.toolbar.calcSheetAdd')" :aria-label="$t('editor.toolbar.calcSheetAdd')" @click="$emit('add-sheet')" @keydown="onActionKey($event, 'add-sheet')">+</button>
    <view v-if="loading || error" class="office-nav-status" role="status">
      <text>{{ error || $t('editor.navigation.loading') }}</text>
      <button v-if="error" type="button" role="button" tabindex="0" class="office-nav-retry" @click="refresh" @keydown="onActionKey($event, 'retry')">{{ $t('editor.retryLoad') }}</button>
    </view>
  </view>
</template>

<script>
// ElyOffice's slide strip and sheet tabs inform the layout and interactions;
// rendering and document access use this host's Vue/LOWA contracts.
export default {
  name: 'OfficeNavigation',
  props: {
    executor: Object, kind: String, refreshKey: Number, contentKey: Number,
    currentItem: Object, structureKey: Number, canBackgroundWork: Function,
    active: { type: Boolean, default: true }, writable: Boolean,
  },
  emits: ['navigate', 'add-sheet', 'rename-sheet', 'delete-sheet'],
  data() {
    return { items: [], activeId: null, documentSeq: null, thumbnails: {}, thumbnailErrors: {}, loading: true, error: '', sheetMenu: null, renaming: null, renameText: '' }
  },
  watch: {
    executor() {
      clearTimeout(this._contentRefreshTimer)
      this._contentRefreshTimer = null
      this._readSeq++
      this._activationSeq = (this._activationSeq || 0) + 1
      this._switching = false
      this.clearThumbnails()
      this.items = []
      this.documentSeq = null
      this.activeId = null
      this.loading = true
      this.scheduleRefresh()
    },
    refreshKey() { if (!this.currentItem) this.scheduleRefresh() },
    currentItem(value, previous) {
      if (!value || !previous || value.itemCount !== previous.itemCount) { this.scheduleRefresh(); return }
      if (value.activeId != null && value.activeId !== previous.activeId) {
        this.activeId = value.activeId
        this.$nextTick(() => { this.scrollSelected(); this.loadVisibleThumbnails() })
      }
    },
    structureKey() { this.invalidateThumbnails(); this.scheduleRefresh() },
    contentKey() {
      this._contentRevision = (this._contentRevision || 0) + 1
      const ids = [...new Set([this.activeId, this.currentItem?.activeId])]
        .filter(id => id != null)
      if (ids.length && ids.every(id => this.items.some(item => item.id === id))) ids.forEach(id => this.invalidateItem(id))
      else this.invalidateThumbnails()
      if (this.kind === 'impress') this.scheduleContentRefresh()
      else this.scheduleRefresh()
    },
    active(value) { if (value) this.scheduleRefresh() },
  },
  mounted() {
    this._generation = 0
    this._rendered = {}
    this._readSeq = 0
    this._disposed = false
    this.refresh()
    window.addEventListener('resize', this.loadVisibleThumbnails)
    this._listEl = this.element(this.$refs.list)
    this._onListMenu = e => this.openSheetMenu(e, this.tabAt(e))
    this._onListDblClick = e => this.startRename(this.tabAt(e))
    this._listEl?.addEventListener?.('contextmenu', this._onListMenu)
    this._listEl?.addEventListener?.('dblclick', this._onListDblClick)
  },
  beforeUnmount() {
    this._listEl?.removeEventListener?.('contextmenu', this._onListMenu)
    this._listEl?.removeEventListener?.('dblclick', this._onListDblClick)
    this._disposed = true
    this._readSeq++
    clearTimeout(this._refreshTimer)
    clearTimeout(this._contentRefreshTimer)
    clearTimeout(this._thumbRetryTimer)
    this.clearThumbnails()
    window.removeEventListener('resize', this.loadVisibleThumbnails)
    this.closeSheetMenu()
  },
  methods: {
    element(ref) { return ref?.$el || ref },
    scheduleRefresh() {
      clearTimeout(this._refreshTimer)
      if (this.active) this._refreshTimer = setTimeout(() => this.refresh(), 120)
    },
    scheduleContentRefresh() {
      clearTimeout(this._contentRefreshTimer)
      if (this.active) this._contentRefreshTimer = setTimeout(() => this.refreshContent(), 120)
    },
    refreshContent() {
      this._contentRefreshTimer = null
      if (!this.active || this._disposed) return
      // Typing already invalidated its thumbnail. The document-wide manifest
      // can wait for the same idle window as background thumbnail work.
      if (this._refreshRunning || (this.canBackgroundWork && !this.canBackgroundWork())) {
        this._contentRefreshTimer = setTimeout(() => this.refreshContent(), 250)
        return
      }
      this.refresh()
    },
    invalidateThumbnails() {
      this._generation++
      this.thumbnailErrors = {}
    },
    invalidateItem(id) {
      this._itemRevision ||= {}
      this._itemRevision[id] = (this._itemRevision[id] || 0) + 1
      delete this._rendered[id]
      if (this.thumbnailErrors[id]) this.thumbnailErrors[id] = false
    },
    async refresh() {
      // Merge concurrent refreshes: one read in flight, at most one trailing re-read.
      if (this._refreshRunning) { this._refreshTrailing = true; return }
      this._refreshRunning = true
      try {
        do {
          this._refreshTrailing = false
          await this.readNavigation()
        } while (this._refreshTrailing && !this._disposed)
      } finally { this._refreshRunning = false }
    },
    async readNavigation() {
      if (!this.executor || !this.active || this._disposed) return
      const readSeq = ++this._readSeq
      const contentRevision = this._contentRevision || 0
      // A structural/explicit read also covers preceding edits. Edits arriving
      // after this snapshot schedule their own later read, retaining freshness.
      clearTimeout(this._contentRefreshTimer)
      this._contentRefreshTimer = null
      try {
        const result = await this.executor.executeCommand('office_get_navigation', {})
        if (readSeq !== this._readSeq || this._disposed) return
        if (!result?.success || result.kind !== this.kind) throw new Error(this.$t('editor.navigation.loadFailed'))
        await this.applyManifest(result, contentRevision)
      } catch (e) {
        if (readSeq === this._readSeq && !this._disposed) this.error = this.$t('editor.navigation.loadFailed')
      } finally {
        if (readSeq === this._readSeq) this.loading = false
      }
    },
    async applyManifest(result, contentRevision = 0) {
      const structureChanged = this.documentSeq !== result.documentSeq
        || JSON.stringify(this.items) !== JSON.stringify(result.items)
      if (structureChanged) this.clearThumbnails()
      const selectedChanged = this.activeId !== result.activeId
      this.items = result.items
      this.activeId = result.activeId
      this.documentSeq = result.documentSeq
      // A toolbar snapshot may still name the previous slide when typing starts.
      // Only a manifest read after that edit can settle its thumbnail invalidation.
      if (contentRevision > (this._appliedContentRevision || 0)) {
        this.invalidateItem(result.activeId)
        this._appliedContentRevision = contentRevision
      }
      this.error = ''
      await this.$nextTick()
      if (selectedChanged) this.scrollSelected()
      this.loadVisibleThumbnails()
    },
    clearThumbnails() {
      this.invalidateThumbnails()
      this._rendered = {}
      Object.values(this.thumbnails).forEach(url => URL.revokeObjectURL(url))
      this.thumbnails = {}
      this.thumbnailErrors = {}
    },
    scrollSelected() {
      const list = this.element(this.$refs.list)
      const selected = list?.querySelector('.selected')
      if (!selected) return
      // Scroll this strip only: scrollIntoView can move the whole workbench.
      if (this.kind === 'calc') {
        if (selected.offsetLeft < list.scrollLeft) list.scrollLeft = selected.offsetLeft
        else if (selected.offsetLeft + selected.offsetWidth > list.scrollLeft + list.clientWidth) list.scrollLeft = selected.offsetLeft + selected.offsetWidth - list.clientWidth
      } else {
        if (selected.offsetTop < list.scrollTop) list.scrollTop = selected.offsetTop
        else if (selected.offsetTop + selected.offsetHeight > list.scrollTop + list.clientHeight) list.scrollTop = selected.offsetTop + selected.offsetHeight - list.clientHeight
      }
    },
    async activate(item) {
      if (this._switching || this._disposed) return false
      if (this.thumbnailErrors[item.id]) this.invalidateItem(item.id)
      this._readSeq++ // A manifest read started before activation must not undo it.
      this._switching = true
      const activationSeq = this._activationSeq = (this._activationSeq || 0) + 1
      const executor = this.executor
      const documentSeq = this.documentSeq
      const contentRevision = this._contentRevision || 0
      try {
        const result = await this.executor.executeCommand('office_activate_item', { id: item.id, documentSeq: this.documentSeq })
        if (this._disposed || executor !== this.executor || documentSeq !== this.documentSeq) return false
        if (!result?.success) throw new Error('navigation failed')
        // The activation call already returns the navigation manifest; consume it
        // instead of issuing a second read.
        if (result.kind === this.kind && Array.isArray(result.items)) await this.applyManifest(result, contentRevision)
        else await this.refresh()
        if (this._disposed || executor !== this.executor || documentSeq !== this.documentSeq) return false
        this.$emit('navigate')
        return true
      } catch (e) {
        if (!this._disposed && executor === this.executor && documentSeq === this.documentSeq) this.error = this.$t('editor.navigation.switchFailed')
        return false
      } finally { if (activationSeq === this._activationSeq) this._switching = false }
    },
    // 工作表标签右键菜单 / 双击改名（只读文档、演示文稿不开）。执行仍走工具栏同一条 sheet_manage_sheets，
    // 删除照旧先确认（dev-board#2024）。
    // uni H5 renders <button> and <view> as components that do not forward contextmenu/dblclick,
    // so native listeners on the list element (bound in mounted) resolve the tab from the target.
    tabAt(event) {
      const tab = event?.target?.closest?.('.office-nav-item')
      const tabs = tab ? [...this.element(this.$refs.list)?.querySelectorAll('.office-nav-item') || []] : []
      const shown = this.items.filter(item => item.id !== this.renaming) // the rename box replaces its tab
      return shown[tabs.indexOf(tab)] || null
    },
    openSheetMenu(event, item) {
      if (this.kind !== 'calc' || !this.writable || !item) return
      event.preventDefault()
      this.closeSheetMenu()
      this.sheetMenu = { item, x: event.clientX, y: event.clientY }
      // Like Excel, right-click selects the tab, so "Delete current sheet" names the sheet the user sees.
      if (item.id !== this.activeId) void this.activate(item)
      this._menuOutside = (e) => {
        if (e.type === 'keydown' ? e.key === 'Escape' : !this.element(this.$el)?.querySelector('.office-nav-menu')?.contains(e.target)) this.closeSheetMenu()
      }
      document.addEventListener('pointerdown', this._menuOutside, true)
      document.addEventListener('keydown', this._menuOutside, true)
    },
    closeSheetMenu() {
      this.sheetMenu = null
      if (!this._menuOutside) return
      document.removeEventListener('pointerdown', this._menuOutside, true)
      document.removeEventListener('keydown', this._menuOutside, true)
      this._menuOutside = null
    },
    async startRename(item) {
      this.closeSheetMenu()
      if (this.kind !== 'calc' || !this.writable || !item) return
      this.renaming = item.id
      this.renameText = item.name
      await this.$nextTick()
      const el = this.renameField()
      el?.focus?.(); el?.select?.()
    },
    renameField() {
      const wrapper = this.element([].concat(this.$refs.renameInput || [])[0])
      return wrapper?.querySelector?.('input') || wrapper // uni H5 wraps the native input
    },
    commitRename() {
      if (this.renaming == null) return
      const item = this.items.find(i => i.id === this.renaming)
      // uni's input updates v-model on a throttle: a quick Enter would commit a stale prefix.
      const live = this.renameField()?.value
      const newName = String(typeof live === 'string' ? live : this.renameText || '').trim()
      this.renaming = null
      if (item && newName && newName !== item.name) this.$emit('rename-sheet', item.name, newName)
    },
    cancelRename() { this.renaming = null },
    deleteSheet(item) {
      this.closeSheetMenu()
      if (item && this.items.length > 1) this.$emit('delete-sheet', item.name)
    },
    onActionKey(event, action) {
      if (event.key !== 'Enter' && event.key !== ' ') return
      event.preventDefault()
      if (action === 'retry') this.refresh()
      else this.$emit('add-sheet')
    },
    async onKey(event, index) {
      const previous = this.kind === 'calc' ? 'ArrowLeft' : 'ArrowUp'
      const next = this.kind === 'calc' ? 'ArrowRight' : 'ArrowDown'
      let target
      if (event.key === 'Enter' || event.key === ' ') target = index
      else if (event.key === previous) target = Math.max(0, index - 1)
      else if (event.key === next) target = Math.min(this.items.length - 1, index + 1)
      else if (event.key === 'Home') target = 0
      else if (event.key === 'End') target = this.items.length - 1
      else return
      event.preventDefault()
      const executor = this.executor
      if (!await this.activate(this.items[target]) || executor !== this.executor || this._disposed) return
      this.element(this.$refs.list)?.querySelectorAll('.office-nav-item')[target]?.focus()
    },
    scheduleThumbnailRetry() {
      if (this._disposed || this._thumbRetryTimer != null) return
      this._thumbRetryTimer = setTimeout(() => {
        this._thumbRetryTimer = null
        this.loadVisibleThumbnails()
      }, 250)
    },
    async loadVisibleThumbnails() {
      if (this.kind !== 'impress' || !this.active || this._disposed) return
      if (this._drawing) { this._drawAgain = true; return }
      const list = this.element(this.$refs.list)
      if (!list?.clientHeight) return
      clearTimeout(this._thumbRetryTimer)
      this._thumbRetryTimer = null
      this._drawing = true
      this._drawAgain = false
      const rows = list.querySelectorAll('.office-nav-item')
      const generation = this._generation
      const targets = []
      for (let index = 0; index < this.items.length; index++) {
        const row = rows[index]
        if (!row) break
        if (row.offsetTop >= list.scrollTop + list.clientHeight) break
        if (row.offsetTop + row.offsetHeight > list.scrollTop) targets.push(index)
      }
      // Render visible rows plus at most one adjacent item, one image at a time.
      // Navigation changes and edits cancel the old batch between native calls.
      if (targets.length) targets.push(targets[targets.length - 1] + 1)
      try {
        for (const index of targets) {
          if (this._disposed || !this.active || generation !== this._generation) break
          const row = rows[index]
          const item = this.items[index]
          if (!item || !row || this._rendered[item.id] === generation || this.thumbnailErrors[item.id]) continue
          if (this.canBackgroundWork && !this.canBackgroundWork()) { this.scheduleThumbnailRetry(); break }
          const itemRevision = this._itemRevision?.[item.id] || 0
          try {
            const result = await this.executor.executeCommand('slide_get_thumbnail', { slideNumber: item.id, width: 320, documentSeq: this.documentSeq }, { background: true })
            if (this._disposed || generation !== this._generation) break
            if (itemRevision !== (this._itemRevision?.[item.id] || 0)) { this._drawAgain = true; continue }
            if (!result?.success || result.documentSeq !== this.documentSeq || !result.bytes?.length) throw new Error('thumbnail unavailable')
            if (this.thumbnails[item.id]) URL.revokeObjectURL(this.thumbnails[item.id])
            this._rendered[item.id] = generation
            this.thumbnails[item.id] = URL.createObjectURL(new Blob([new Uint8Array(result.bytes)], { type: 'image/png' }))
          } catch (e) {
            if (generation === this._generation && !this._disposed) this.thumbnailErrors[item.id] = true
          }
          // Yield to the event loop so input and saving preempt the batch.
          await new Promise(resolve => setTimeout(resolve, 0))
        }
      } finally {
        this._drawing = false
        if (!this._disposed && (generation !== this._generation || this._drawAgain)) this.loadVisibleThumbnails()
      }
    },
  },
}
</script>

<style scoped>
.office-nav { color: var(--awd-text); background: var(--awd-surface); flex-shrink: 0; min-width: 0; }
.office-nav.impress { display: flex; flex-direction: column; flex-basis: clamp(112px, 20%, 196px); min-height: 0; border-right: 1px solid var(--awd-border); }
.office-nav-heading { display: flex; align-items: center; justify-content: space-between; padding: 12px 14px; font-size: var(--awd-panel-fs-meta); color: var(--awd-text-2); }
.office-nav-count, .office-nav-number { font-variant-numeric: tabular-nums; color: var(--awd-text-3); }
.office-nav-list { position: relative; min-height: 0; min-width: 0; scrollbar-width: thin; }
.impress .office-nav-list { flex: 1; overflow-y: auto; padding: 0 10px 12px 6px; }
.office-nav-item { box-sizing: border-box; margin: 0; padding: 0; background: transparent; border: 0; border-radius: 0; font: inherit; color: inherit; cursor: pointer; line-height: 1.4; text-align: left; }
.office-nav-item::after, .office-nav-add::after, .office-nav-retry::after { border: 0; }
.impress .office-nav-item { display: flex; align-items: flex-start; gap: 7px; width: 100%; padding: 4px 0; margin-bottom: 8px; }
.office-nav-number { flex: 0 0 18px; text-align: right; padding-top: 4px; font-size: var(--awd-panel-fs-meta); }
.office-nav-preview { position: relative; flex: 1; min-width: 0; overflow: hidden; background: var(--awd-bg); border: 1px solid var(--awd-border); border-radius: var(--awd-radius-sm); aspect-ratio: 4 / 3; }
/* Absolute so the img's natural size can never stretch the row or the scroll container;
   the fixed aspect-ratio box is the sole source of height. */
.office-nav-preview img { position: absolute; inset: 0; width: 100%; height: 100%; object-fit: contain; }
.office-nav-placeholder { position: absolute; inset: 0; display: flex; align-items: center; justify-content: center; color: var(--awd-text-3); font-size: var(--awd-panel-fs-meta); }
.office-nav-item:hover .office-nav-preview { border-color: var(--awd-text-3); }
.selected .office-nav-preview { border-color: var(--awd-mint); box-shadow: 0 0 0 1px var(--awd-mint); }
.selected .office-nav-number { color: var(--awd-accent-text); font-weight: 600; }
.office-nav.calc { display: flex; align-items: center; height: 36px; border-top: 1px solid var(--awd-border); padding: 0 8px; gap: 6px; }
.calc .office-nav-list { display: flex; align-items: stretch; align-self: stretch; flex: 1; overflow-x: auto; }
.calc .office-nav-item { display: flex; align-items: center; flex: 0 0 auto; padding: 0 14px; border-bottom: 2px solid transparent; font-size: var(--awd-panel-fs-meta); color: var(--awd-text-2); white-space: nowrap; }
.calc .office-nav-item:hover { background: var(--awd-surface-2); }
.calc .office-nav-item.selected { color: var(--awd-accent-text); background: var(--awd-accent-soft); border-bottom-color: var(--awd-mint); font-weight: 600; }
.office-nav-sheet-name { max-width: 220px; overflow: hidden; text-overflow: ellipsis; }
.office-nav-rename { flex: 0 0 auto; width: 140px; height: 24px; margin: 0 4px; padding: 0 6px; box-sizing: border-box; border: 1px solid var(--awd-mint); border-radius: 4px; background: var(--awd-surface); color: var(--awd-text); font-size: var(--awd-panel-fs-meta); }
.office-nav-menu { position: fixed; z-index: 1000; transform: translateY(-100%); min-width: 120px; padding: 4px 0; background: var(--awd-surface); border: 1px solid var(--awd-border); border-radius: 6px; box-shadow: 0 6px 18px rgba(0, 0, 0, .16); display: flex; flex-direction: column; }
.office-nav-menu-item { margin: 0; padding: 6px 14px; background: transparent; border: 0; border-radius: 0; font: inherit; font-size: var(--awd-panel-fs-meta); color: var(--awd-text); text-align: left; line-height: 1.4; cursor: pointer; }
.office-nav-menu-item::after { border: 0; }
.office-nav-menu-item:hover { background: var(--awd-surface-2); }
.office-nav-menu-item.danger { color: var(--awd-danger-text); }
.office-nav-add { display: flex; align-items: center; justify-content: center; flex: 0 0 26px; width: 26px; height: 26px; padding: 0; margin: 0; border: 0; border-radius: var(--awd-radius-sm); background: transparent; color: var(--awd-text-2); font-size: var(--awd-panel-fs); line-height: 1; cursor: pointer; }
.office-nav-add:hover { background: var(--awd-accent-soft); color: var(--awd-accent-text); }
.office-nav-item:focus-visible, .office-nav-add:focus-visible, .office-nav-retry:focus-visible { outline: 2px solid var(--awd-mint); outline-offset: -2px; }
.office-nav-status { padding: 8px; font-size: var(--awd-panel-fs-meta); color: var(--awd-text-2); }
.calc .office-nav-status { padding: 0; max-width: 220px; }
.office-nav-retry { border: 0; padding: 2px 4px; background: transparent; color: var(--awd-accent-text); font-size: inherit; cursor: pointer; }
</style>
