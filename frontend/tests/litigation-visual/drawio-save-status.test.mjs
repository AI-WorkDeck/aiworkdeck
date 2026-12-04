// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// After a save, draw.io must be told the document is clean; otherwise its own exit path warns
// "所有修改均将会丢失！" right after the lawyer saw "已保存" (found on the KW r5b Windows round).
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createSerialQueue } from '../../src/utils/asyncSerialize.js'

function loadComponent(name, bindings) {
  const source = readFileSync(new URL(`../../src/components/${name}.vue`, import.meta.url), 'utf8')
  const script = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
    .replace(/^import\s[\s\S]*?from\s+'[^']+'\s*;?\s*$/gm, '')
  return new Function(...Object.keys(bindings), script.replace('export default', 'return'))(...Object.values(bindings))
}
function editor(save) {
  const uni = { $emit() {}, showToast() {} }
  const c = loadComponent('DrawioEditor', { uni, createSerialQueue, saveDrawioDiagram: save, errorText: (e, d) => d })
  const vm = { ...c.data(), projectId: 1, file: { id: 10, parentId: 2, name: 'a.drawio' }, $t: k => k, $emit() {} }
  for (const [n, m] of Object.entries(c.methods)) vm[n] = m.bind(vm)
  vm.posted = []
  vm.post = msg => { vm.posted.push(msg); if (msg.action === 'export') vm.pendingExport.resolve('') }
  return vm
}
const cleared = vm => vm.posted.some(m => m.action === 'status' && m.modified === false)

test('a successful save tells draw.io the document is unmodified', async () => {
  const vm = editor(async () => ({ svgFileId: 11 }))
  vm.dirty = true
  await vm.persistNow('<mxfile/>')
  assert.equal(vm.savedTip, 'editor.drawio.saved')
  assert.ok(cleared(vm), 'expected {action:"status", modified:false} after the save')
})

test('a failed save leaves draw.io marked modified', async () => {
  const vm = editor(async () => { throw new Error('disk full') })
  vm.dirty = true
  await vm.persistNow('<mxfile/>')
  assert.equal(cleared(vm), false)
})

test('edits made while the save was in flight keep draw.io marked modified', async () => {
  let vm
  vm = editor(async () => { vm.changeSeq++; return {} })
  vm.dirty = true
  await vm.persistNow('<mxfile/>')
  assert.equal(cleared(vm), false)
})

test('the web editor URL hides draw.io\'s own exit button (the tab close is the exit)', () => {
  const host = readFileSync(new URL('../../src/services/host.js', import.meta.url), 'utf8')
  assert.match(host.match(/const WEB_DRAWIO_QUERY = '([^']+)'/)[1], /(^|&)noExitBtn=1(&|$)/)
})

test('save exports the current diagram without passing xml (draw.io would reload it and reset zoom/undo) and stores the exported snapshot', async () => {
  const saved = []
  const vm = editor(async (pid, fid, body) => { saved.push(body); return {} })
  const source = {}
  vm.$refs = { frame: { contentWindow: source } }
  const exports = []
  vm.post = msg => {
    vm.posted.push(msg)
    if (msg.action !== 'export') return
    exports.push(msg)
    const svg = 'data:image/svg+xml;base64,' + Buffer.from('<svg>当前</svg>').toString('base64')
    vm.onMessage({ source, data: JSON.stringify({ event: 'export', data: svg, xml: '<mxfile>current</mxfile>', message: { requestId: msg.requestId } }) })
  }
  vm.dirty = true
  await vm.persistNow('<mxfile>from-save-event</mxfile>')
  assert.equal(exports.length, 1)
  assert.equal('xml' in exports[0], false, 'an export carrying xml makes draw.io setFileData() = reload: zoom jumps to fit, undo history is lost')
  assert.equal(saved[0].xml, '<mxfile>current</mxfile>', '.drawio and .svg must come from the same snapshot')
  assert.equal(saved[0].svg, '<svg>当前</svg>')
})
