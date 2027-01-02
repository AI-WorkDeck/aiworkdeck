// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 切换已打开的文档（程序切换、快捷键「下一个标签」）后，键盘必须跟着显示走：
// 藏起来的那份编辑器不许留着焦点，显示出来的那份接过没人用的焦点。
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import * as handoffModule from '../../src/utils/editorInputHandoff.js'

const source = fs.readFileSync(process.env.FOCUS_EDITOR_SOURCE || new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const script = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
const names = [...script.matchAll(/^import\s+([\s\S]*?)\s+from\s+'[^']+'\s*;?\s*$/gm)].flatMap(([, clause]) => {
  const named = clause.match(/\{([\s\S]*?)\}/)?.[1].split(',').map(s => s.trim().split(/\s+as\s+/).at(-1)).filter(Boolean) || []
  const name = clause.replace(/\{[\s\S]*?\}/, '').replace(/,/g, '').trim()
  return name ? [...named, name] : named
})
// 0.99.x：编辑器靠 editorInputHandoff 的激活纪元、active-ack 与外部焦点判定交接键盘，这几个导入用真实现，其余打桩。
const real = { ...handoffModule, isExternalInteractiveFocus: handoffModule.isInteractiveFocusOutsideEditor }
const options = new Function(...names, script.replace(/^import\s[\s\S]*?from\s+'[^']+'\s*;?\s*$/gm, '').replace('export default', 'return'))(...names.map(n => real[n] || (() => {})))

const body = { tagName: 'BODY' }
const doc = { body, documentElement: { tagName: 'HTML' }, activeElement: body }
globalThis.document = doc
globalThis.getComputedStyle = el => ({ visibility: el.hidden ? 'hidden' : 'visible' })

function element(tagName, extra = {}) {
  const el = { tagName, hidden: false, ...extra,
    focus() { doc.activeElement = el },
    blur() { if (doc.activeElement === el) doc.activeElement = body },
    closest(sel) { return extra.className && String(sel).includes('.' + extra.className) ? el : null } }
  return el
}
let fileSeq = 0
function editor(name) {
  const relay = []
  let hostEvent = null
  const vm = { ...options.methods, name, file: { id: ++fileSeq, name }, active: true, ready: true, docLoadFailed: false, loadingOverlayVisible: false,
    canWrite: true, docKind: 'writer', webviewEl: element('WEBVIEW'), _nativeSurface: null, _activeEpoch: 0,
    $t: key => key,
    $nextTick(fn) { return Promise.resolve().then(fn) } }
  // 客体页收到 set-active(true) 后回 active-ack，键盘在这之后才交过去。
  const send = (msg) => {
    relay.push(msg.type)
    if (msg.type === 'set-active' && msg.active) Promise.resolve().then(() => hostEvent?.({ __lo: 'lo-relay', type: 'active-ack', active: true, epoch: msg.epoch }))
  }
  vm._transportSend = send
  if (handoffModule.createTabInputHandoff) vm._inputHandoff = handoffModule.createTabInputHandoff({ onDropped() {} })
  vm.subscribeHostEvents?.({ subscribe(fn) { hostEvent = fn; return () => {} }, send })
  return { vm, relay }
}
const flush = async () => { for (let i = 0; i < 3; i++) await new Promise(resolve => setImmediate(resolve)) }
// 宿主切标签：两个实例的 active 同一次更新里翻转，watch 的先后不定，两种顺序都要对。
async function switchTo(from, to, order) {
  from.vm.active = false; from.vm.webviewEl.hidden = true
  to.vm.active = true; to.vm.webviewEl.hidden = false
  const off = () => options.watch.active.call(from.vm, false)
  const on = () => options.watch.active.call(to.vm, true)
  if (order === 'off-first') { off(); on() } else { on(); off() }
  await flush()
}

for (const order of ['off-first', 'on-first']) {
  test(`switching six times leaves the keyboard on the shown document (${order})`, async () => {
    // B 显示着；切 A、B、A、B、A（这一回用户点进了 A 的正文）、B，停在 B，不点正文就打字。
    const a = editor('A'), b = editor('B')
    a.vm.webviewEl.hidden = true; a.vm.active = false
    b.vm.webviewEl.focus()
    for (let i = 0; i < 6; i++) {
      if (i % 2 === 0) await switchTo(b, a, order)
      else await switchTo(a, b, order)
      if (i === 4) a.vm.webviewEl.focus()
    }
    assert.equal(doc.activeElement, b.vm.webviewEl, 'focus must be on B (shown), not on A (hidden)')
    assert.ok(b.relay.includes('focus-editor'), 'B guest is told to take the keyboard')
  })
}

test('hiding an editor that holds the keyboard gives the keyboard up', () => {
  const a = editor('A')
  a.vm.webviewEl.focus()
  // Vue 先改 active 再跑 watch。
  a.vm.active = false; a.vm.webviewEl.hidden = true
  options.watch.active.call(a.vm, false)
  assert.notEqual(doc.activeElement, a.vm.webviewEl)
})

test('showing an editor does not take the keyboard from the file tree or an input', async () => {
  for (const owner of [element('UNI-VIEW', { tabIndex: 0, className: 'file-tree' }), element('INPUT')]) {
    const b = editor('B')
    owner.focus()
    options.watch.active.call(b.vm, true)
    await flush()
    assert.equal(doc.activeElement, owner)
  }
})

test('showing an editor in one pane does not take the keyboard from the editor shown in the other pane', async () => {
  const left = editor('L'), right = editor('R')
  left.vm.webviewEl.focus()
  options.watch.active.call(right.vm, true)
  await flush()
  assert.equal(doc.activeElement, left.vm.webviewEl)
})

// 文件树里点一个已经打开的文档（winpc：不点正文直接打字，96/96 一个字都没进去）。
// 点击把键盘留在文件树上；工作台要在打开后把键盘交给显示出来的那份编辑器。
const tabsSource = fs.readFileSync(process.env.FOCUS_TABS_SOURCE || new URL('../../src/pages/project-overview/fileOpenTabs.js', import.meta.url), 'utf8')
const treeFrom = tabsSource.indexOf('    handleFileTreeSelect(file) {')
const treeEnd = tabsSource.indexOf('    toggleQuickLook(file) {', treeFrom)
const treeMethods = new Function('return {' + tabsSource.slice(treeFrom, treeEnd) + '}')()

function workbench(a, b) {
  const tree = element('UNI-VIEW', { tabIndex: 0, className: 'file-tree' })
  const editors = { 1: a, 2: b }
  const wb = { ...treeMethods, useLibreEditor: (file) => file.fileType !== 'pdf', quickLookFile: null, activeFileIdLeft: 1,
    _libreRefs: { 'left:1': a.vm, 'left:2': b.vm },
    closeQuickLook() {},
    // 已打开的标签：openFile 同步改 activeFileIdLeft，两份编辑器的 active 随之翻转。
    openFile(file) {
      const from = editors[this.activeFileIdLeft], to = editors[file.id]
      this.activeFileIdLeft = file.id
      if (from === to) return
      from.vm.active = false; from.vm.webviewEl.hidden = true
      to.vm.active = true; to.vm.webviewEl.hidden = false
      options.watch.active.call(from.vm, false)
      options.watch.active.call(to.vm, true)
    },
    $nextTick(fn) { return Promise.resolve().then(fn) } }
  return { wb, tree }
}

for (const how of ['handleFileTreeSelect', 'handleFileTreeOpen']) {
  test(`switching back to an open document from the file list puts the keyboard on it (${how})`, async () => {
    const a = editor('A'), b = editor('B')
    a.vm.webviewEl.hidden = true; a.vm.active = false
    const { wb, tree } = workbench(a, b)
    wb.activeFileIdLeft = 2
    // B 显示着；六次来回，每次都是先点文件树（键盘落到树上）再选文件，停在 B。
    for (let i = 0; i < 6; i++) {
      tree.focus()
      wb[how]({ id: i % 2 === 0 ? 1 : 2, isFolder: false })
      await flush()
    }
    assert.equal(wb.activeFileIdLeft, 2)
    assert.equal(doc.activeElement, b.vm.webviewEl, 'typing must go to B, the document now shown')
  })
}

// A document opened for the first time: an editor that starts while the list has the keyboard leaves it there, during
// and after loading. The list lets go before openFile, not after it.
for (const how of ['handleFileTreeSelect', 'handleFileTreeOpen']) {
  test(`the file list lets go of the keyboard before the document opens (${how})`, async () => {
    const a = editor('A'), b = editor('B')
    b.vm.webviewEl.hidden = true; b.vm.active = false; b.vm.loadingOverlayVisible = true
    const { wb, tree } = workbench(a, b)
    const open = wb.openFile
    let atOpen = null
    wb.openFile = function (file) { atOpen = doc.activeElement; return open.call(this, file) }
    wb.closeQuickLook = function () { this.$nextTick(() => tree.focus()) } // as in the workbench
    tree.focus()
    wb[how]({ id: 2, isFolder: false })
    assert.notEqual(atOpen, tree)
    await flush()
    assert.notEqual(doc.activeElement, tree)
  })
}

test('a preview (PDF) opened from the file list leaves the keyboard on the list', async () => {
  const a = editor('A'), b = editor('B')
  const { wb, tree } = workbench(a, b)
  wb.openFile = () => {}
  tree.focus()
  wb.handleFileTreeSelect({ id: 3, fileType: 'pdf', isFolder: false })
  await flush()
  assert.equal(doc.activeElement, tree)
})

// 同一份文档在左右两个窗格都开着：从文件树点它，键盘交给当前聚焦窗格里那一份。
test('the same document open in both panes: the file list hands the keyboard to the focused pane', async () => {
  const left = editor('L'), right = editor('R')
  left.vm.paneFocused = false; right.vm.paneFocused = true
  left.vm.file = right.vm.file
  const tree = element('UNI-VIEW', { tabIndex: 0, className: 'file-tree' })
  const wb = { ...treeMethods, useLibreEditor: (file) => file.fileType !== 'pdf', quickLookFile: null, closeQuickLook() {}, openFile() {},
    _libreRefs: { ['left:' + left.vm.file.id]: left.vm, ['right:' + right.vm.file.id]: right.vm },
    $nextTick(fn) { return Promise.resolve().then(fn) } }
  tree.focus()
  wb.handleFileTreeSelect({ id: right.vm.file.id, isFolder: false })
  await flush()
  assert.equal(doc.activeElement, right.vm.webviewEl, 'typing must go to the focused pane')
})
