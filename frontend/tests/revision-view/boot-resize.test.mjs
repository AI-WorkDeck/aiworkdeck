// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { bootZetaOffice } from '../../src/composables/zetaOfficeBoot.js'

// 引擎启动前先用 document.createElement('canvas') 探 WebGL（dev-board#2491）。桩 document 给这块
// 探针画布一个 WebGL 上下文，boot 才走得到本文件要测的路径；没有 WebGL 的拒绝见
// lowa-unit/no-webgl-boot.test.mjs。
const webglCanvas = () => ({ getContext: (kind) => (kind === 'webgl' ? {} : null) })

test('Qt resize follows actual canvas changes, never an idle heartbeat', async t => {
  const names = ['document', 'Module', 'ResizeObserver', 'dispatchEvent', 'setInterval']
  const saved = new Map(names.map(k=>[k,Object.getOwnPropertyDescriptor(globalThis,k)]))
  t.after(()=>{for(const [k,d] of saved)d?Object.defineProperty(globalThis,k,d):delete globalThis[k]})
  let pulses=0, intervals=0, observe, disconnected=false
  globalThis.setInterval=()=>{intervals++;return 0}
  globalThis.dispatchEvent=e=>{if(e.type==='resize')pulses++}
  globalThis.ResizeObserver=class {
    constructor(fn){observe=fn}
    observe(){}
    disconnect(){disconnected=true}
  }
  const port={onmessage:null}, canvas={clientWidth:800,clientHeight:600,style:{}}
  globalThis.document={createElement:tag=>(tag==='canvas'?webglCanvas():{}),body:{appendChild:s=>{
    globalThis.Module.uno_main=Promise.resolve(port);s.onload()
  }}}
  const boot=await bootZetaOffice({canvas,sofficeBaseUrl:''})
  assert.equal(intervals,0,'idle must not repeatedly send resize into native document transitions')
  assert.equal(typeof observe,'function')
  observe([]);port.onmessage({data:{cmd:'ui_layout'}});assert.equal(pulses,0,'wait until Qt reports ready')
  port.onmessage({data:{cmd:'ui_ready'}})
  assert.equal(pulses,1,'initial surface is painted once')
  observe([]);observe([]);assert.equal(pulses,1,'same size does not repaint')
  canvas.clientWidth=900;observe([]);assert.equal(pulses,2,'split-pane resize updates Qt')
  canvas.clientWidth=0;canvas.clientHeight=0;observe([]);port.onmessage({data:{cmd:'ui_layout'}});assert.equal(pulses,2,'hidden canvas does not resize Qt to zero')
  canvas.clientWidth=900;canvas.clientHeight=600;observe([]);assert.equal(pulses,3,'restoring the same-sized keepalive pane repaints')
  port.onmessage({data:{cmd:'ui_layout'}});assert.equal(pulses,4,'native chrome changes reconcile the same-sized surface once')
  observe([]);assert.equal(pulses,4,'layout notification does not start a heartbeat')
  boot.dispose();assert.equal(disconnected,true)
  canvas.clientWidth=1000;observe([]);assert.equal(pulses,4,'late callback after disposal is ignored')
})

test('only explicit initial-document boot reaches the office pthread; UI stays hidden until model readiness', async t => {
  const names = ['document', 'Module', 'ResizeObserver', 'dispatchEvent']
  const saved = new Map(names.map(k => [k, Object.getOwnPropertyDescriptor(globalThis, k)]))
  t.after(() => { for (const [k, d] of saved) d ? Object.defineProperty(globalThis, k, d) : delete globalThis[k] })
  globalThis.ResizeObserver = class { observe() {} disconnect() {} }
  globalThis.dispatchEvent = () => {}
  for (const initialDocument of [false, true]) {
    const port = { onmessage: null }, canvas = { clientWidth: 800, clientHeight: 600, style: { visibility: 'hidden' } }
    globalThis.document = { createElement: tag => (tag === 'canvas' ? webglCanvas() : {}), body: { appendChild: s => {
      globalThis.Module.uno_main = Promise.resolve(port); s.onload()
    } } }
    const boot = await bootZetaOffice({ canvas, sofficeBaseUrl: 'http://localhost/lowa/', initialDocument, uiLang: '' })
    const bootstrap = await globalThis.Module.mainScriptUrlOrBlob.text()
    const worker = {}, imports = []
    new Function('self', 'importScripts', bootstrap)(worker, url => imports.push(url))
    assert.equal(worker.__awdInitialDocument === true, initialDocument)
    assert.deepEqual(imports, ['http://localhost/lowa/soffice.js'])
    assert.equal(canvas.style.visibility, 'hidden', 'the command port is not document readiness')
    port.onmessage({ data: { cmd: 'ui_ready' } })
    assert.equal(canvas.style.visibility, 'visible')
    boot.dispose()
  }
})
