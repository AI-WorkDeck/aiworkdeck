// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 事务所布局的栏宽：左栏、并排的几条对话、右侧文件。对话和文件按比例分，窗口变大变小时跟着变。
// 零 import：node 单测直接载入。

export const FIRM_WIDTHS_KEY = 'awd_firm_widths'
export const SIDE_WIDTH = { base: 280, min: 220, max: 500 }
export const LIST_WIDTH = { base: 320, min: 220, max: 480 }
// 一条对话算 1 份时，文件占几份
export const FILES_SHARE = 1.4

const clamp = (value, { min, max }) => Math.round(Math.min(max, Math.max(min, value)))
const number = (value) => (Number.isFinite(Number(value)) && Number(value) > 0 ? Number(value) : 0)

/** 一样就不写：写了又会惊动盯着它的 MutationObserver。数太长时浏览器会存成短的，按数比 */
const setStyle = (element, name, value) => {
  if (!(Math.abs(parseFloat(element.style[name]) - parseFloat(value)) < 0.01)) element.style[name] = value
}

export const sideWidth = (width) => clamp(number(width) || SIDE_WIDTH.base, SIDE_WIDTH)
export const listWidth = (width) => clamp(number(width) || LIST_WIDTH.base, LIST_WIDTH)

/** 只动拖着的那条线两边的两栏，各留住自己的最小宽。columns：[{ width, min }]，at 是线右边（后一栏）的序号 */
export function dragColumns(columns, at, delta) {
  const before = columns[at - 1]
  const after = columns[at]
  if (!before || !after) return columns.map(column => column.width)
  const low = Math.min(0, before.min - before.width)
  const high = Math.max(0, after.width - after.min)
  const move = Math.min(high, Math.max(low, delta))
  return columns.map((column, index) => column.width + (index === at - 1 ? move : index === at ? -move : 0))
}

/** 正露着的几条对话各几份。平均总是 1 份：关掉一条以后，剩下的和文件的比例不变 */
export function chatShares(keys, saved) {
  const shares = keys.map(key => number(saved[key]) || 1)
  const mean = shares.reduce((sum, share) => sum + share, 0) / (shares.length || 1)
  return Object.fromEntries(keys.map((key, index) => [key, shares[index] / mean]))
}

/** 像素宽换成份数：一条对话平均算 1 份，再开一条时它也正好是 1 份 */
export function toShares(widths, kinds) {
  const chats = widths.filter((_, index) => kinds[index] !== 'files')
  const unit = chats.reduce((sum, width) => sum + width, 0) / (chats.length || 1) || 1
  return widths.map(width => Math.round((width / unit) * 1000) / 1000)
}

export const firmWidthData = () => ({ firmWidths: { side: 0, list: 0, files: 0 }, firmChatShares: {} })

export const firmWidthComputed = {
  firmSideStyle() { return { width: sideWidth(this.firmWidths.side) + 'px', maxWidth: 'max(280px, calc(100vw - 760px))' } },
  /** 右侧只有文件清单：按固定宽，不按比例 */
  firmListOnly() { return this.firmFilesShown && !this.chatHasCanvasTabs },
  /** 右侧露着文件，它左边的线能拖 */
  firmFilesBeside() { return this.isFirmMode && !this.firmAssistantShown && this.chatCanvasVisible },
  firmColumnShares() {
    return chatShares(['main', ...(this.firmPanesShown ? this.firmPanes.map(pane => String(pane.key)) : [])], this.firmChatShares)
  },
  firmFilesStyle() {
    if (!this.firmFilesBeside) return null
    return this.firmListOnly
      ? { flexBasis: listWidth(this.firmWidths.list) + 'px' }
      : { flexGrow: number(this.firmWidths.files) || FILES_SHARE }
  },
}

export const firmWidthMethods = {
  loadFirmWidths() {
    try { this.firmWidths = { ...this.firmWidths, ...(uni.getStorageSync(FIRM_WIDTHS_KEY) || {}) } } catch { /* 读不到就用默认宽 */ }
  },
  saveFirmWidths(change) {
    this.firmWidths = { ...this.firmWidths, ...change }
    try { uni.setStorageSync(FIRM_WIDTHS_KEY, this.firmWidths) } catch { /* 存不了就只管这一次 */ }
    this.$nextTick(() => this.triggerWorkbenchResize())
  },
  firmShare(key) { return this.firmPanesShown || this.firmFilesBeside ? { flexGrow: this.firmColumnShares[key] } : null },
  /** 拖着的时候只改这几个元素的样式，松手才写回页面：整页每一帧重画一遍会跟不上手 */
  startFirmDrag(what) {
    this.resizing.active = true
    const root = this.$el
    if (what === 'side') {
      const side = root.querySelector('.firm-side, .firm-market')
      this._firmDrag = { what, element: side, from: side.offsetWidth }
      return this.holdFirmDrag([side])
    }
    const found = Array.from(root.querySelectorAll('.workbench-main > :is(.side-panel-ai, .firm-pane-col, .content-area)')).filter(element => element.offsetWidth)
    const order = element => Number(getComputedStyle(element).order) || 0
    const elements = found.map((element, index) => ({ element, index })).sort((a, b) => order(a.element) - order(b.element) || a.index - b.index).map(item => item.element)
    const columns = elements.map(element => ({
      width: element.getBoundingClientRect().width,
      min: parseFloat(getComputedStyle(element).minWidth) || 0,
      key: element.dataset.column,
    }))
    const at = columns.findIndex(column => column.key === String(what))
    const list = what === 'files' && this.firmListOnly
    this._firmDrag = { what, elements, columns, at, list, from: columns[at]?.width }
    this.holdFirmDrag(elements)
  },
  /** 拖着的这会儿页面自己重画（左栏每几秒刷新一次）会把旧宽写回来：写回来就再改成拖到的宽，不等下一次移动 */
  holdFirmDrag(elements) {
    const drag = this._firmDrag
    drag.observer = new MutationObserver(() => drag.apply?.())
    elements.forEach(element => drag.observer.observe(element, { attributes: true, attributeFilter: ['style'] }))
  },
  moveFirmDrag(delta) {
    const drag = this._firmDrag
    if (!drag) return
    if (drag.what === 'side') {
      drag.width = clamp(drag.from + delta, SIDE_WIDTH)
      drag.apply = () => setStyle(drag.element, 'width', drag.width + 'px')
      return drag.apply()
    }
    if (drag.list) {
      drag.width = clamp(drag.from - delta, LIST_WIDTH)
      drag.apply = () => setStyle(drag.elements[drag.at], 'flexBasis', drag.width + 'px')
      return drag.apply()
    }
    drag.widths = dragColumns(drag.columns, drag.at, delta)
    drag.apply = () => drag.elements.forEach((element, index) => setStyle(element, 'flexGrow', drag.widths[index]))
    drag.apply()
  },
  endFirmDrag() {
    const drag = this._firmDrag
    this._firmDrag = null
    this.resizing.active = false
    if (!drag) return
    drag.observer?.disconnect()
    if (drag.width) {
      // 窗口窄时样式里另有上限，记实际停下的宽，下次从那儿接着拖
      const element = drag.element || drag.elements[drag.at]
      const width = Math.round(element.getBoundingClientRect().width)
      if (drag.element) element.style.width = width + 'px'
      else element.style.flexBasis = width + 'px'
      return this.saveFirmWidths({ [drag.element ? 'side' : 'list']: width })
    }
    if (!drag.widths) return
    const kinds = drag.columns.map(column => column.key)
    const shares = toShares(drag.widths, kinds)
    // 先写到元素上：Vue 只在值变了时才更新，拖回原处时也不能留着像素数
    drag.elements.forEach((element, index) => { element.style.flexGrow = shares[index] })
    this.firmChatShares = Object.fromEntries(kinds.map((key, index) => [key, shares[index]]).filter(([key]) => key !== 'files'))
    const files = kinds.indexOf('files')
    this.saveFirmWidths(files < 0 ? {} : { files: shares[files] })
  },
  /** 双击分隔线：回到默认宽 */
  resetFirmWidth(what) {
    if (what === 'side') return this.saveFirmWidths({ side: 0 })
    if (what === 'files') return this.saveFirmWidths({ [this.firmListOnly ? 'list' : 'files']: 0 })
    this.firmChatShares = {}
    this.saveFirmWidths({})
  },
}
