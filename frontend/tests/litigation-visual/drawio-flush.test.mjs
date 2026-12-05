// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#992：draw.io 画布上没点「保存」的改动，在切换标签 / 跨窗格移动 / 关闭 / 离开工作台时静默丢失。
//
// 病灶（对照随包的 draw.io v31.1.8 源码 js/diagramly/EditorUi.js 核实）：embed 协议根本没有 `change`
// 事件——改动只在 load 带 autosave:1 时以 `autosave{xml}` 回报。组件以 autosave:0 加载、监听一个不存在的
// change，于是 dirty 永远是 false、手里也没有画布当前 xml；组件只为活动标签挂载，切走即卸载，
// beforeUnmount 只摘监听。修法：autosave:1 实时拿 xml；flushSave() 供关闭 / 移动 / 离开工作台先落盘；
// 卸载时仍脏就把当前 xml 写回 .drawio（iframe 已在拆，导不出 SVG，.svg/.png 等下次保存再刷新）。
//
// 复核（review-1897）补的四条：① 版本退回后以后端为准重载、丢弃画布改动，卸载兜底不许把退回冲掉；
// ② 卸载保存与其他保存走同一条队列，不并发写同一个文件；③ 卸载保存失败要提示；④ 判脏拿 draw.io
// 自己序列化的基线比，不拿磁盘原文比（诉讼可视化写出的文件格式与 draw.io 的序列化永远不相等）。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createSerialQueue } from '../../src/utils/asyncSerialize.js'

// 磁盘原文（诉讼可视化写出的格式）与 draw.io 读进去后自己序列化的同一张图，字面不同
const ORIGINAL = '<mxfile host="litviz"><diagram id="a">original</diagram></mxfile>'
const NORMALIZED = '<mxfile host="drawio"><diagram id="a" name="P">original</diagram></mxfile>'
const EDITED = '<mxfile host="drawio"><diagram id="a" name="P">edited</diagram></mxfile>'
const REVERTED = '<mxfile host="litviz"><diagram id="a">reverted</diagram></mxfile>'

function loadComponent(bindings) {
  const source = readFileSync(new URL('../../src/components/DrawioEditor.vue', import.meta.url), 'utf8')
  const script = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
    .replace(/^import\s[\s\S]*?from\s+'[^']+'\s*;?\s*$/gm, '')
  return new Function(...Object.keys(bindings), script.replace('export default', 'return'))(...Object.values(bindings))
}

const tick = () => new Promise(r => setTimeout(r, 5))

function setup({ saveImpl } = {}) {
  const saves = []
  const posted = []
  const toasts = []
  const disk = { content: ORIGINAL }
  const frameWindow = {
    postMessage(raw) {
      const msg = JSON.parse(raw)
      posted.push(msg)
      // 假 draw.io：xml 导出回它自己序列化的当前图；svg 导出回一份 data URI
      if (msg.action === 'export' && msg.format === 'xml') {
        setTimeout(() => editor.onMessage({ source: frameWindow, data: JSON.stringify({
          event: 'export', format: 'xml', xml: NORMALIZED, message: msg
        }) }), 1)
      } else if (msg.action === 'export') {
        setTimeout(() => editor.onMessage({ source: frameWindow, data: JSON.stringify({
          event: 'export', format: 'svg', data: 'data:image/svg+xml,%3Csvg%2F%3E', message: { requestId: msg.requestId }
        }) }), 1)
      }
    }
  }
  const uni = { $emit() {}, $on() {}, $off() {}, showToast: (o) => toasts.push(o.title) }
  const bindings = {
    uni, createSerialQueue, window: { addEventListener() {}, removeEventListener() {} },
    errorText: (e, fallback) => fallback,
    saveDrawioDiagram: async (projectId, fileId, body) => {
      saves.push({ projectId, fileId, ...body })
      if (saveImpl) await saveImpl(body)
      disk.content = body.xml
      return { svgFileId: 11 }
    }
  }
  const component = loadComponent(bindings)
  const editor = { ...component.data(), projectId: 1, file: { id: 10, parentId: 2, name: '关系图.drawio' },
    $t: (k, p) => (p ? k + JSON.stringify(p) : k), $emit() {}, $refs: { frame: { contentWindow: frameWindow } } }
  for (const [name, method] of Object.entries(component.methods)) editor[name] = method.bind(editor)
  // boot() 换成「从磁盘重读」：真实 boot 要探 URL、走 fetch，这里只关心它读回的是磁盘内容
  editor.boot = async () => { editor.phase = 'ready'; editor.xml = disk.content }
  editor.xml = ORIGINAL
  editor.phase = 'ready'
  const send = (msg) => editor.onMessage({ source: frameWindow, data: JSON.stringify(msg) })
  const open = async () => { send({ event: 'init' }); send({ event: 'load', xml: editor.xml }); await tick() }
  return { component, editor, send, open, saves, posted, toasts, disk }
}

test('载入时开 autosave：draw.io 只在 autosave:1 时回报改动，否则宿主永远不知道画布变了', () => {
  const s = setup()
  s.send({ event: 'init' })
  const load = s.posted.find(m => m.action === 'load')
  assert.equal(load.autosave, 1)
})

test('判脏比的是 draw.io 自己的序列化基线：磁盘原文格式不同也不算改动；真改了才脏，改回去又干净', async () => {
  const s = setup()
  await s.open()
  assert.equal(s.editor.baselineXml, NORMALIZED)
  s.send({ event: 'autosave', xml: NORMALIZED })
  assert.equal(s.editor.dirty, false, '只是格式不同（litviz 写的文件）不算改动')
  s.send({ event: 'autosave', xml: EDITED })
  assert.equal(s.editor.dirty, true)
  s.send({ event: 'autosave', xml: NORMALIZED })
  assert.equal(s.editor.dirty, false)
})

test('基线还没回来时的改动按脏处理（宁可多存一次），基线回来与当前一致再清掉', async () => {
  const s = setup()
  s.send({ event: 'init' })
  s.send({ event: 'autosave', xml: NORMALIZED })
  assert.equal(s.editor.dirty, true)
  s.send({ event: 'load', xml: ORIGINAL })
  await tick()
  assert.equal(s.editor.dirty, false)
})

test('flushSave：把画布当前 xml 连同 SVG 落盘，之后不再脏；没改动时不写', async () => {
  const s = setup()
  await s.open()
  assert.equal(await s.editor.flushSave(), true)
  assert.equal(s.saves.length, 0, '没改动不写盘')

  s.send({ event: 'autosave', xml: EDITED })
  assert.equal(await s.editor.flushSave(), true)
  assert.equal(s.saves.length, 1)
  assert.equal(s.saves[0].xml, EDITED)
  assert.equal(s.saves[0].svg, '<svg/>')
  assert.equal(s.editor.dirty, false)
  // 存完以存下的 xml 为基线：再回报同一份不算改动
  s.send({ event: 'autosave', xml: EDITED })
  assert.equal(s.editor.dirty, false)
})

test('卸载时仍脏（切走标签）：把当前 xml 写回 .drawio，不丢改动', async () => {
  const s = setup()
  await s.open()
  s.send({ event: 'autosave', xml: EDITED })
  s.component.beforeUnmount.call(s.editor)
  await tick()
  assert.equal(s.saves.length, 1)
  assert.equal(s.saves[0].fileId, 10)
  assert.equal(s.saves[0].xml, EDITED)
  assert.equal(s.saves[0].svg, '', 'iframe 正在拆，导不出 SVG；后端收到空 svg 只写 .drawio')
})

test('卸载时干净：不写盘', async () => {
  const s = setup()
  await s.open()
  s.component.beforeUnmount.call(s.editor)
  await tick()
  assert.equal(s.saves.length, 0)
})

test('复核②：卸载保存排在正在飞的保存后面，不并发写同一个文件', async () => {
  let release
  const gate = new Promise(r => { release = r })
  let inFlight = 0, maxInFlight = 0
  const s = setup({ saveImpl: async (body) => {
    inFlight++; maxInFlight = Math.max(maxInFlight, inFlight)
    if (body.svg) await gate
    inFlight--
  } })
  await s.open()
  s.send({ event: 'autosave', xml: EDITED })
  const flushing = s.editor.flushSave()
  await tick()
  assert.equal(s.saves.length, 1, '完整保存已在飞')
  s.send({ event: 'autosave', xml: EDITED.replace('edited', 'edited again') })
  s.component.beforeUnmount.call(s.editor)
  await tick()
  assert.equal(s.saves.length, 1, '卸载保存必须等前一次结束')
  release()
  await flushing
  await tick()
  assert.equal(s.saves.length, 2)
  assert.equal(maxInFlight, 1)
  assert.match(s.saves[1].xml, /edited again/)
})

test('复核③：卸载保存失败要提示用户', async () => {
  const s = setup({ saveImpl: async () => { throw new Error('disk full') } })
  await s.open()
  s.send({ event: 'autosave', xml: EDITED })
  s.component.beforeUnmount.call(s.editor)
  await tick()
  assert.equal(s.toasts.length, 1)
  assert.match(s.toasts[0], /editor\.drawio\.unmountSaveFailed/)
  assert.match(s.toasts[0], /关系图\.drawio/)
})

test('复核①：画布有未保存改动 → 版本退回 → 切走标签，文件仍是退回后的内容', async () => {
  const s = setup()
  await s.open()
  s.send({ event: 'autosave', xml: EDITED })
  assert.equal(s.editor.dirty, true)
  s.disk.content = REVERTED                       // 后端执行了退回
  assert.equal(await s.editor.reloadFromBackend(), true)
  assert.equal(s.editor.dirty, false)
  assert.equal(s.editor.xml, REVERTED, '编辑器以后端为准重读')
  s.component.beforeUnmount.call(s.editor)        // 切走标签
  await tick()
  assert.equal(s.saves.length, 0)
  assert.equal(s.disk.content, REVERTED)
})

test('复核①：退回之前已经排进队列、还没开始的旧画布保存作废', async () => {
  let release
  const gate = new Promise(r => { release = r })
  const s = setup({ saveImpl: async (body) => { if (body.xml === 'first') await gate } })
  await s.open()
  const first = s.editor.persist('first')        // 一次保存在飞
  await tick()
  s.send({ event: 'autosave', xml: EDITED })
  s.component.beforeUnmount.call(s.editor)        // 旧画布的卸载保存排在它后面
  s.disk.content = REVERTED
  const reloading = s.editor.reloadFromBackend()  // 退回
  release()
  await first
  await reloading
  await tick()
  assert.deepEqual(s.saves.map(x => x.xml), ['first'], '排队的旧画布保存不许在退回之后写盘')
})

test('工作台三条路都先落 draw.io：关闭标签、跨窗格移动、离开工作台', () => {
  const read = p => readFileSync(new URL(p, import.meta.url), 'utf8')
  const overview = read('../../src/pages/project-overview/project-overview.vue')
  const tabs = read('../../src/pages/project-overview/fileOpenTabs.js')
  const drag = read('../../src/pages/project-overview/tabDragSplit.js')
  assert.equal((overview.match(/<DrawioEditor[\s\S]*?:ref="el => setDrawioRef\('(left|right)', el\)"/g) || []).length, 2)
  assert.match(tabs, /isDrawioFile\(file\)[\s\S]{0,400}_drawioRefs[\s\S]{0,400}flushSave\(\)/)
  assert.match(drag, /isDrawioFile\(file\)[\s\S]{0,400}_drawioRefs[\s\S]{0,400}flushSave\(\)/)
  const agent = read('../../src/pages/project-overview/agentClientActions.js')
  const calls = [overview, agent].flatMap(src => src.split('flushDirtyEditors(').slice(1).map(rest => rest.slice(0, 160)))
    .filter(rest => !rest.startsWith('libreRefs'))
  assert.ok(calls.length >= 7, calls.join('\n'))
  for (const call of calls) assert.match(call, /^[^)]*?\(?this\._libreRefs[\s\S]*?_drawioRefs/, call)
})

// ---- 复核①的工作台接线：onVersionReloadFiles 两条路都重载 draw.io 实例（真跑 fileOpenTabs.js 里的方法体） ----
const TABS = readFileSync(new URL('../../src/pages/project-overview/fileOpenTabs.js', import.meta.url), 'utf8')
function tabsMethod(name) {
  const start = TABS.indexOf(`    async ${name}(`)
  assert.ok(start >= 0, name)
  const open = TABS.indexOf('{', start)
  let depth = 0
  for (let i = open; i < TABS.length; i++) {
    if (TABS[i] === '{') depth++
    else if (TABS[i] === '}' && --depth === 0) {
      const header = TABS.slice(start, open)
      const params = header.slice(header.indexOf('(') + 1, header.lastIndexOf(')'))
      return new Function('uni', `return async function(${params}) {${TABS.slice(open + 1, i)}}`)({ showToast() {} })
    }
  }
}

function workbench({ projectReload }) {
  const reloaded = []
  const drawio = (id) => ({ file: { id }, reloadFromBackend: async () => { reloaded.push(id); return true } })
  const vm = {
    $refs: {}, $t: k => k, leftFiles: [], rightFiles: [],
    _drawioRefs: { left: drawio(10), right: drawio(20) },
    _projectVersionReload: projectReload ? async () => true : null,
    _pdfPreviewRefs: {},
    useLibreEditor: () => false,
    reloadPdfInstances: async () => true,
    reloadPlainTextInstances: async () => true,
    handleEditorReloadFile: async () => true,
  }
  vm.reloadDrawioInstances = tabsMethod('reloadDrawioInstances').bind(vm)
  vm.onVersionReloadFiles = tabsMethod('onVersionReloadFiles').bind(vm)
  return { vm, reloaded }
}

test('版本操作（逐文件）：只重载受影响的那份 draw.io', async () => {
  const w = workbench({ projectReload: false })
  assert.equal(await w.vm.onVersionReloadFiles([20]), true)
  assert.deepEqual(w.reloaded, [20])
})

test('整项目版本操作（受保护路径、不知道动了哪些文件）：所有打开中的 draw.io 都重载', async () => {
  const w = workbench({ projectReload: true })
  assert.equal(await w.vm.onVersionReloadFiles(undefined), true)
  assert.deepEqual(w.reloaded.sort(), [10, 20])
})
