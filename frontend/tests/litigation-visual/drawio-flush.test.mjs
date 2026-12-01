// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#992：draw.io 画布上没点「保存」的改动，在切换标签 / 跨窗格移动 / 关闭 / 离开工作台时静默丢失。
//
// 病灶（对照随包的 draw.io v31.1.8 源码 js/diagramly/EditorUi.js 核实）：embed 协议根本没有 `change`
// 事件——改动只在 load 带 autosave:1 时以 `autosave{xml}` 回报。组件以 autosave:0 加载、监听一个不存在的
// change，于是 dirty 永远是 false、手里也没有画布当前 xml；组件只为活动标签挂载，切走即卸载，
// beforeUnmount 只摘监听。修法：autosave:1 实时拿 xml；flushSave() 供关闭 / 移动 / 离开工作台先落盘；
// 卸载时仍脏就直接把当前 xml 写回 .drawio（iframe 已在拆，导不出 SVG，.svg/.png 等下次保存再刷新）。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createSerialQueue } from '../../src/utils/asyncSerialize.js'

const ORIGINAL = '<mxfile><diagram id="a">original</diagram></mxfile>'
const EDITED = '<mxfile><diagram id="a">edited</diagram></mxfile>'

function loadComponent(bindings) {
  const source = readFileSync(new URL('../../src/components/DrawioEditor.vue', import.meta.url), 'utf8')
  const script = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
    .replace(/^import\s[\s\S]*?from\s+'[^']+'\s*;?\s*$/gm, '')
  return new Function(...Object.keys(bindings), script.replace('export default', 'return'))(...Object.values(bindings))
}

function setup() {
  const saves = []
  const posted = []
  const frameWindow = {
    postMessage(raw) {
      const msg = JSON.parse(raw)
      posted.push(msg)
      // 假 draw.io：export 请求在下一拍回一份 SVG（data URI）
      if (msg.action === 'export') {
        setTimeout(() => editor.onMessage({ source: frameWindow, data: JSON.stringify({
          event: 'export', data: 'data:image/svg+xml,%3Csvg%2F%3E', message: { requestId: msg.requestId }
        }) }), 1)
      }
    }
  }
  const uni = { $emit() {}, $on() {}, $off() {}, showToast() {} }
  const bindings = {
    uni, createSerialQueue, window: { addEventListener() {}, removeEventListener() {} },
    errorText: (e, fallback) => fallback,
    saveDrawioDiagram: async (projectId, fileId, body) => { saves.push({ projectId, fileId, ...body }); return { svgFileId: 11 } }
  }
  const component = loadComponent(bindings)
  const editor = { ...component.data(), projectId: 1, file: { id: 10, parentId: 2, name: '关系图.drawio' },
    $t: k => k, $emit() {}, $refs: { frame: { contentWindow: frameWindow } } }
  for (const [name, method] of Object.entries(component.methods)) editor[name] = method.bind(editor)
  editor.xml = ORIGINAL
  editor.phase = 'ready'
  const send = (msg) => editor.onMessage({ source: frameWindow, data: JSON.stringify(msg) })
  return { component, editor, send, saves, posted }
}

test('载入时开 autosave：draw.io 只在 autosave:1 时回报改动，否则宿主永远不知道画布变了', () => {
  const s = setup()
  s.send({ event: 'init' })
  const load = s.posted.find(m => m.action === 'load')
  assert.equal(load.autosave, 1)
})

test('autosave 回报改动 → 标记未保存；内容回到原样 → 不算改动', () => {
  const s = setup()
  s.send({ event: 'init' })
  s.send({ event: 'autosave', xml: EDITED })
  assert.equal(s.editor.dirty, true)
  s.send({ event: 'autosave', xml: ORIGINAL })
  assert.equal(s.editor.dirty, false)
})

test('flushSave：把画布当前 xml 连同 SVG 落盘，之后不再脏；没改动时不写', async () => {
  const s = setup()
  s.send({ event: 'init' })
  assert.equal(await s.editor.flushSave(), true)
  assert.equal(s.saves.length, 0, '没改动不写盘')

  s.send({ event: 'autosave', xml: EDITED })
  assert.equal(await s.editor.flushSave(), true)
  assert.equal(s.saves.length, 1)
  assert.equal(s.saves[0].xml, EDITED)
  assert.equal(s.saves[0].svg, '<svg/>')
  assert.equal(s.editor.dirty, false)
})

test('卸载时仍脏（切走标签）：直接把当前 xml 写回 .drawio，不丢改动', () => {
  const s = setup()
  s.send({ event: 'init' })
  s.send({ event: 'autosave', xml: EDITED })
  s.component.beforeUnmount.call(s.editor)
  assert.equal(s.saves.length, 1)
  assert.equal(s.saves[0].fileId, 10)
  assert.equal(s.saves[0].xml, EDITED)
  assert.equal(s.saves[0].svg, '', 'iframe 正在拆，导不出 SVG；后端收到空 svg 只写 .drawio')
})

test('卸载时干净：不写盘', () => {
  const s = setup()
  s.send({ event: 'init' })
  s.component.beforeUnmount.call(s.editor)
  assert.equal(s.saves.length, 0)
})

test('工作台三条路都先落 draw.io：关闭标签、跨窗格移动、离开工作台', () => {
  const read = p => readFileSync(new URL(p, import.meta.url), 'utf8')
  const overview = read('../../src/pages/project-overview/project-overview.vue')
  const tabs = read('../../src/pages/project-overview/fileOpenTabs.js')
  const drag = read('../../src/pages/project-overview/tabDragSplit.js')
  // 两个窗格的 DrawioEditor 都登记实例
  assert.equal((overview.match(/<DrawioEditor[\s\S]*?:ref="el => setDrawioRef\('(left|right)', el\)"/g) || []).length, 2)
  // 关闭标签
  assert.match(tabs, /isDrawioFile\(file\)[\s\S]{0,400}_drawioRefs[\s\S]{0,400}flushSave\(\)/)
  // 跨窗格移动
  assert.match(drag, /isDrawioFile\(file\)[\s\S]{0,400}_drawioRefs[\s\S]{0,400}flushSave\(\)/)
  // 离开工作台 / 切项目 / 退出：flushDirtyEditors 的每个调用点都带上 draw.io 实例
  const agent = read('../../src/pages/project-overview/agentClientActions.js')
  const calls = [overview, agent].flatMap(src => src.split('flushDirtyEditors(').slice(1).map(rest => rest.slice(0, 160)))
    .filter(rest => !rest.startsWith('libreRefs'))
  assert.ok(calls.length >= 7, calls.join('\n'))
  for (const call of calls) assert.match(call, /^[^)]*?\(?this\._libreRefs[\s\S]*?_drawioRefs/, call)
})
