// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import { readFileSync } from 'node:fs'
import assert from 'node:assert/strict'
import { FILES_SHARE, chatShares, dragColumns, firmWidthComputed, firmWidthData, firmWidthMethods, listWidth, sideWidth, toShares } from '../../src/pages/project-overview/firmWidths.js'

const columns = [{ width: 400, min: 264 }, { width: 400, min: 264 }, { width: 560, min: 380 }]

test('拖一条线只动它两边的两栏，总宽不变', () => {
  assert.deepEqual(dragColumns(columns, 1, 50), [450, 350, 560])
  assert.deepEqual(dragColumns(columns, 2, -50), [400, 350, 610])
})

test('拖过头就停在最小宽，不去挤第三栏', () => {
  assert.deepEqual(dragColumns(columns, 1, 900), [536, 264, 560])
  assert.deepEqual(dragColumns(columns, 2, -900), [400, 264, 696])
  assert.deepEqual(dragColumns(columns, 2, 900), [400, 580, 380])
  // 已经比最小宽还窄（窗口刚缩小）：不往更窄里拖，也不自己弹开
  assert.deepEqual(dragColumns([{ width: 200, min: 264 }, { width: 500, min: 264 }], 1, -30), [200, 500])
})

test('存的是份数：对话平均 1 份，文件按它折算', () => {
  assert.deepEqual(toShares([300, 500, 800], ['main', '1', 'files']), [0.75, 1.25, 2])
  assert.deepEqual(toShares([400, 800], ['main', 'files']), [1, 2])
})

test('关掉一条并排的对话，剩下的和文件的比例不变', () => {
  assert.deepEqual(chatShares(['main', '1'], { main: 0.75, 1: 1.25 }), { main: 0.75, 1: 1.25 })
  assert.deepEqual(chatShares(['main'], { main: 0.75, 1: 1.25 }), { main: 1 })
  assert.deepEqual(chatShares(['main', '2'], {}), { main: 1, 2: 1 })
})

test('左栏和清单有上下限，没存过用默认宽，坏值不认', () => {
  assert.deepEqual([0, 100, 333.4, 900, 'x', null].map(sideWidth), [280, 220, 333, 500, 280, 280])
  assert.deepEqual([0, 100, 900].map(listWidth), [320, 220, 480])
})

const page = (over = {}) => {
  const self = { ...firmWidthData(), resizing: { active: false }, isFirmMode: true, firmAssistantShown: false, chatCanvasVisible: true, firmFilesShown: false, chatHasCanvasTabs: true, firmPanesShown: false, firmPanes: [], triggerWorkbenchResize() {}, $nextTick: fn => fn(), ...firmWidthMethods, ...over }
  for (const [key, get] of Object.entries(firmWidthComputed)) Object.defineProperty(self, key, { get: () => get.call(self), configurable: true })
  return self
}
const element = (width = 0) => ({ style: {}, getBoundingClientRect: () => ({ width }) })

test('默认 1 : 1.4；另外两种布局、看助理时不写行内样式', () => {
  assert.deepEqual(page().firmFilesStyle, { flexGrow: FILES_SHARE })
  assert.deepEqual(page().firmShare('main'), { flexGrow: 1 })
  assert.deepEqual(page({ firmFilesShown: true, chatHasCanvasTabs: false }).firmFilesStyle, { flexBasis: '320px' })
  for (const over of [{ isFirmMode: false }, { firmAssistantShown: true }, { chatCanvasVisible: false }]) {
    assert.equal(page(over).firmFilesStyle, null)
    assert.equal(page(over).firmShare('main'), null)
  }
})

test('松手存份数，双击回到默认；读回来还在', () => {
  const saved = {}
  globalThis.uni = { getStorageSync: key => saved[key] || '', setStorageSync: (key, value) => { saved[key] = value } }
  const self = page()
  self.resizing.active = true
  self._firmDrag = { what: 'files', at: 1, elements: [element(), element()], columns: [{ key: 'main', width: 400, min: 340 }, { key: 'files', width: 560, min: 360 }] }
  self.moveFirmDrag(-60)
  self.endFirmDrag()
  assert.equal(self.resizing.active, false)
  assert.equal(self.firmFilesStyle.flexGrow, 1.824)
  const next = page()
  next.loadFirmWidths()
  assert.equal(next.firmFilesStyle.flexGrow, 1.824)
  next.resetFirmWidth('files')
  assert.equal(next.firmFilesStyle.flexGrow, FILES_SHARE)
})

test('按下没动就松手：什么都不存', () => {
  let writes = 0
  globalThis.uni = { getStorageSync: () => '', setStorageSync: () => { writes++ } }
  const self = page()
  self._firmDrag = { what: 'side', element: element(280), from: 280 }
  self.endFirmDrag()
  assert.equal(writes, 0)
  assert.deepEqual(self.firmWidths, firmWidthData().firmWidths)
})

test('拖过头停在最窄、最宽；途中页面重画写回旧宽，马上改回拖到的宽', () => {
  globalThis.uni = { getStorageSync: () => '', setStorageSync() {} }
  let changed = null, watching = false
  globalThis.MutationObserver = class {
    constructor(fn) { changed = fn }
    observe() { watching = true }
    disconnect() { watching = false }
  }
  const self = page()
  const side = { style: {}, offsetWidth: 500, getBoundingClientRect: () => ({ width: parseFloat(side.style.width) }) }
  self.$el = { querySelector: () => side }
  self.startFirmDrag('side')
  self.moveFirmDrag(-700)
  assert.equal(side.style.width, '220px')
  side.style.width = '500px'
  changed()
  assert.equal(side.style.width, '220px')
  self.moveFirmDrag(900)
  assert.equal(side.style.width, '500px')
  self.moveFirmDrag(-700)
  self.endFirmDrag()
  assert.deepEqual([watching, self.firmWidths.side], [false, 220])
})

test('分隔线按松手位置落下，丢失指针捕获后能继续拖动', () => {
  const source = readFileSync(new URL('../../src/components/firm/FirmSeam.vue', import.meta.url), 'utf8')
  const events = []
  const seam = new EventTarget()
  seam.setPointerCapture = () => {}
  const component = new Function('window', source.split('<script>')[1].split('</script>')[0].replace('export default', 'return'))(new EventTarget())
  const vm = { ...component.methods, direction: () => -1, $emit: (...args) => events.push(args) }
  const down = () => vm.hold({ pointerId: 1, clientX: 90, currentTarget: seam, preventDefault() {} })
  const fire = type => seam.dispatchEvent(Object.assign(new Event(type), { pointerId: 1, clientX: 60 }))
  down()
  fire('lostpointercapture')
  assert.equal(vm.held, false)
  down()
  fire('pointerup')
  assert.deepEqual(events, [['start'], ['end'], ['start'], ['move', 30], ['end']])
})
