// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 顶栏外观切换（dev-board#223）：浅色 / 深色 / 跟随系统三选一。
// 位置就是原「已连接账户」chip 那一格（该 chip 已于 dev-board#221 下线）。
//
// 真正的主题状态与持久化在 utils/appTheme.js，这里只负责顶栏那个按钮的开合与
// 取值展示。「跟随系统」时系统外观变化会经 APP_THEME_EVENT 回来，图标要跟着换
// （太阳/月亮显示的是**当前生效**的外观，不是 mode 本身）。
//
// 经展开进组件 data/methods（同 railSort.js 的形制），`this` 即 project-overview 页面实例。

import { DARK_MODE, GLASS, IS_DEFAULT_BRAND, LIGHT_COLOURS } from '@/config/brand.js'
import { track } from '@/utils/telemetryClient.js'
import { getThemeMode, getResolvedTheme, setThemeMode, getActiveSkinRef, setActiveSkin, APP_THEME_EVENT } from '@/utils/appTheme.js'
import { getGlassMode, setGlassMode, glassBlocked, takeGlassHint, APP_GLASS_EVENT } from '@/utils/glass.js'
import { showActionToast, dismissActionToasts } from '@/utils/toast.js'
import { getContributedThemes, selectContributedTheme } from '@/services/api.js'
import { themeMenuKeyAction } from './themeMenuKeys.js'

export const themeSwitchData = () => ({
  themeMode: getThemeMode(),
  resolvedTheme: getResolvedTheme(),
  themeMenuOpen: false,
  glassMode: getGlassMode(),
  glassBlocked: glassBlocked(),
  activeSkinRef: typeof getActiveSkinRef === 'function' ? getActiveSkinRef() : '',
  contributedSkins: [],
})

export const themeSwitchMethods = {
  initThemeSwitch() {
    this._onThemeChanged = (resolved) => {
      this.resolvedTheme = resolved || getResolvedTheme()
      this.themeMode = getThemeMode()
      if (typeof getActiveSkinRef === 'function') {
        this.activeSkinRef = getActiveSkinRef()
      }
    }
    this._onMarketOrSkinChanged = () => {
      if (typeof this.loadContributedSkins === 'function') {
        this.loadContributedSkins()
      }
    }
    this._onGlassChanged = () => {
      this.glassMode = getGlassMode()
      this.glassBlocked = glassBlocked()
    }
    try { uni.$on(APP_THEME_EVENT, this._onThemeChanged) } catch (e) { /* ignore */ }
    this._glassHintTimer = setTimeout(() => this.hintGlass(), 8000)
    try { uni.$on(APP_GLASS_EVENT, this._onGlassChanged) } catch (e) { /* ignore */ }
    try { uni.$on('awd:market-changed', this._onMarketOrSkinChanged) } catch (e) { /* ignore */ }
    try { uni.$on('awd:skin-changed', this._onMarketOrSkinChanged) } catch (e) { /* ignore */ }
    if (typeof this.loadContributedSkins === 'function') {
      this.loadContributedSkins()
    }
  },

  // 升级上来的用户默认还是实底：进工作台、安静下来之后提一次，点「试试」就换上。
  hintGlass() {
    if (!takeGlassHint()) return
    showActionToast({
      title: this.$t('workbench.glassHint'),
      subtitle: this.$t('workbench.glassHintWhere'),
      duration: 15000,
      group: 'glass',
      actionText: this.$t('workbench.glassHintTry'),
      dismissText: this.$t('common.close'),
      onTap: () => this.pickGlass('frosted'),
    })
  },

  disposeThemeSwitch() {
    clearTimeout(this._glassHintTimer)
    dismissActionToasts('glass')
    try { if (this._onThemeChanged) uni.$off(APP_THEME_EVENT, this._onThemeChanged) } catch (e) { /* ignore */ }
    try { if (this._onMarketOrSkinChanged) uni.$off('awd:market-changed', this._onMarketOrSkinChanged) } catch (e) { /* ignore */ }
    try { if (this._onMarketOrSkinChanged) uni.$off('awd:skin-changed', this._onMarketOrSkinChanged) } catch (e) { /* ignore */ }
    try { if (this._onGlassChanged) uni.$off(APP_GLASS_EVENT, this._onGlassChanged) } catch (e) { /* ignore */ }
    this._onThemeChanged = null
    this._onGlassChanged = null
    this._onMarketOrSkinChanged = null
  },

  async loadContributedSkins() {
    if (typeof getContributedThemes !== 'function') return
    try {
      const res = await getContributedThemes()
      const body = res && res.themes !== undefined ? res : (res && res.data) || {}
      const list = Array.isArray(body.themes) ? body.themes : []
      this.contributedSkins = list.map((t) => ({
        ...t,
        ref: `${t.pluginId}:${t.id}`,
      }))
      const selectedRef = typeof body.selected === 'string'
        ? body.selected
        : ((this.contributedSkins.find((s) => s.selected) || {}).ref || '')
      const matched = selectedRef
        ? (this.contributedSkins.find((s) => s.ref === selectedRef) || null)
        : null
      if (typeof setActiveSkin === 'function') {
        setActiveSkin(matched)
      }
      this.activeSkinRef = matched ? matched.ref : ''
    } catch (e) {
      // 未登录或离线时保留本地缓存皮肤，不打断界面
    }
  },

  async pickSkin(skinRef) {
    this.themeMenuOpen = false
    const nextRef = skinRef || ''
    const matched = nextRef
      ? ((this.contributedSkins || []).find((s) => s.ref === nextRef) || null)
      : null
    if (typeof setActiveSkin === 'function') {
      setActiveSkin(matched)
    }
    this.activeSkinRef = matched ? matched.ref : ''
    if (typeof selectContributedTheme === 'function') {
      try { await selectContributedTheme(nextRef) } catch (e) { /* ignore */ }
    }
    try { track('ui.themeSkin', { skin: nextRef || 'default' }) } catch (e) { /* ignore */ }
  },

  pickTheme(mode) {
    this.themeMenuOpen = false
    if (mode === this.themeMode) return
    setThemeMode(mode)
    this.themeMode = getThemeMode()
    this.resolvedTheme = getResolvedTheme()
    try { track('ui.themeMode', { mode }) } catch (e) { /* ignore */ }
  },

  // 菜单不收起：换一档立刻在菜单自己身上看得到，方便比较。
  pickGlass(mode) {
    if (mode === this.glassMode) return
    setGlassMode(mode)
    try { track('ui.glassMode', { mode }) } catch (e) { /* ignore */ }
  },

  // ---- 键盘与辅助技术（v0.49.0 BUG-53）----
  // 菜单项原来是没有角色的 <view>：AXPress 落到可点的祖先（触发按钮的开合开关）上，
  // 菜单收起而主题不变；键盘完全够不着。角色/tabindex 在模板上，这里管按键与焦点。
  // uni-h5 包装后的键盘事件只转发 key/code 与 preventDefault/stopPropagation，够用。
  themeCurrentIndex() {
    const i = (this.themeOptions || []).findIndex((o) => o.value === this.themeMode)
    return i < 0 ? 0 : i
  },

  openThemeMenu(focusIndex) {
    this.themeMenuOpen = true
    this.$nextTick(() => this.focusThemeItem(focusIndex))
  },

  closeThemeMenu() {
    this.themeMenuOpen = false
    this.focusThemeTrigger()
  },

  onThemeTriggerKey(e) {
    const k = e && e.key
    if (k === 'Enter' || k === ' ' || k === 'Spacebar' || k === 'ArrowDown' || k === 'ArrowUp') {
      if (e.preventDefault) e.preventDefault()
      if (this.themeMenuOpen && (k === 'Enter' || k === ' ' || k === 'Spacebar')) {
        this.closeThemeMenu()
        return
      }
      const n = (this.themeOptions || []).length + (this.glassOptions || []).length
      this.openThemeMenu(k === 'ArrowUp' ? n - 1 : this.themeCurrentIndex())
    } else if ((k === 'Escape' || k === 'Esc') && this.themeMenuOpen) {
      if (e.preventDefault) e.preventDefault()
      this.closeThemeMenu()
    }
  },

  onThemeItemKey(e, index) {
    const opts = this.themeOptions || []
    const glass = this.glassOptions || []
    const act = themeMenuKeyAction(e && e.key, index, opts.length + glass.length)
    if (!act) return
    if (!act.keepDefault && e.preventDefault) e.preventDefault()
    if (act.type === 'move') {
      this.focusThemeItem(act.index)
    } else if (act.type === 'pick' && act.index >= opts.length) {
      this.pickGlass(glass[act.index - opts.length].value)
    } else if (act.type === 'pick') {
      const opt = opts[act.index]
      if (opt) this.pickTheme(opt.value)
      this.focusThemeTrigger()
    } else if (act.type === 'close') {
      if (act.keepDefault) this.themeMenuOpen = false
      else this.closeThemeMenu()
    }
  },

  focusThemeItem(index) {
    try {
      const root = (this.$el && this.$el.querySelectorAll) ? this.$el : document
      const items = root.querySelectorAll('.theme-menu .theme-menu-item')
      const el = items[index] || items[0]
      if (el && el.focus) el.focus()
    } catch (e) { /* ignore */ }
  },

  focusThemeTrigger() {
    try {
      const root = (this.$el && this.$el.querySelector) ? this.$el : document
      // Folded into 「⋯」 (headerFold.js): the button itself is gone once the menu closes
      const el = root.querySelector((this.headerFolded || []).includes('theme') ? '.header-more-btn' : '.theme-btn')
      if (el && el.focus) el.focus()
    } catch (e) { /* ignore */ }
  },
}

export const themeSwitchComputed = {
  themeOptions() {
    if (!DARK_MODE) return [{ value: 'light', label: this.$t('workbench.appearanceLight') }]
    return [
      { value: 'light', label: this.$t('workbench.appearanceLight') },
      { value: 'dark', label: this.$t('workbench.appearanceDark') },
      { value: 'system', label: this.$t('workbench.appearanceSystem') },
    ]
  },
  glassOptions() {
    if (!GLASS) return []
    return [
      { value: 'off', label: this.$t('workbench.glassOff') },
      { value: 'frosted', label: this.$t('workbench.glassFrosted') },
      { value: 'clear', label: this.$t('workbench.glassClear') },
    ]
  },
  skinOptions() {
    return [
      {
        ref: '',
        name: this.$t(IS_DEFAULT_BRAND ? 'workbench.skinDefaultName' : 'common.productName'),
        previewSwatches: ['bg', 'accent', 'mint', 'text'].map((role) => LIGHT_COLOURS[role]),
      },
      ...(this.contributedSkins || []),
    ]
  },
}
