// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3062：复制、导出 AI 回答时的可见标识「AI生成内容」——第一次先问，按回答带或不带。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { errorText } from '../_lib/error-text.mjs'

const read = p => readFileSync(new URL('../../src/' + p, import.meta.url), 'utf8')
const source = read('utils/visibleLabel.js').replace(/^import .*$/gm, '').replace(/^export /gm, '')

function load(state, { confirm = false, saveFails = false, made = {}, focused = true, removes = ids => ids } = {}) {
  const log = { dialogs: [], saved: [], toasts: [], emitted: [], removed: [], looked: 0 }
  const waiting = []
  let current = state
  const api = new Function('t', 'getVisibleLabel', 'setVisibleLabelOff', 'showDialog', 'uni', 'getLabelledFiles', 'removeVisibleLabel', 'document', 'window', 'errorText',
    `${source}\nreturn { visibleLabelFor, withVisibleLabel, requestNoLabel, askAfterFiles, offerLabelRemoval, takeRemovalDue }`)(
    (k, p) => (p ? `${k}:${p.label}` : k),
    async () => { if (current instanceof Error) throw current; return { ...current } },
    async (off, version) => {
      log.saved.push([off, version])
      if (saveFails) throw new Error('409')
      current = { ...current, ask: false, off, label: !off }
      return current
    },
    async o => { log.dialogs.push(o); return { confirm, cancel: !confirm } },
    { showToast: o => log.toasts.push(o.title), $emit: e => log.emitted.push(e) },
    async () => { log.looked++; if (made instanceof Error) throw made; return { ...made } },
    async (projectId, ids) => { log.removed.push([projectId, ids]); return { files: removes(ids) } },
    { hasFocus: () => focused }, { addEventListener: (type, fn) => { assert.equal(type, 'focus'); waiting.push(fn) } }, errorText)
  return { ...api, log, set: s => { current = s }, setMade: m => { made = m }, comeBack: () => waiting.splice(0).forEach(fn => fn()) }
}
const asked = { enabled: true, applies: true, label: true, ask: true, canTurnOff: true, off: false, termsVersion: 'v1', text: 'AI生成内容' }

test('第一次先问；选保留就带，记下后不再问', async () => {
  const m = load(asked)
  const label = await m.visibleLabelFor('c1')
  assert.equal(m.withVisibleLabel('正文', label), 'AI生成内容\n正文')
  await m.visibleLabelFor('c1')
  assert.equal(m.log.dialogs.length, 1)
  assert.deepEqual(m.log.saved, [[false, 'v1']])
  assert.equal(m.log.dialogs[0].checkLabel, 'account.visibleLabelAskCheck', '不加要先勾选确认责任')
})

test('确认不加后，复制的就是原文', async () => {
  const m = load(asked, { confirm: true })
  assert.equal(m.withVisibleLabel('正文', await m.visibleLabelFor('c1')), '正文')
  assert.equal(m.withVisibleLabel('正文', await m.visibleLabelFor('c1')), '正文')
  assert.deepEqual(m.log.saved, [[true, 'v1']])
  assert.equal(m.log.dialogs.length, 1)
})

test('没记上就照旧带并说明，不当成选过保留', async () => {
  const m = load(asked, { confirm: true, saveFails: true })
  assert.equal((await m.visibleLabelFor('c1')).label, true)
  assert.deepEqual(m.log.toasts, ['account.visibleLabelSaveFailed'])
  assert.deepEqual(m.log.saved, [[true, 'v1']])
})

test('条款没生效：不问，照样带；不归它管的对话原样复制', async () => {
  const m = load({ ...asked, ask: false, canTurnOff: false, termsVersion: '' })
  assert.equal((await m.visibleLabelFor('c1')).label, true)
  assert.equal(m.log.dialogs.length, 0)
  const own = load({ ...asked, applies: false, label: false, ask: false })
  assert.equal(own.withVisibleLabel('正文', await own.visibleLabelFor('c1')), '正文')
  assert.equal(await own.visibleLabelFor(''), null)
})

test('状态读不到时沿用这个对话上一次的结果，不挡复制', async () => {
  const m = load({ ...asked, ask: false })
  await m.visibleLabelFor('c1')
  m.set(new Error('offline'))
  assert.equal((await m.visibleLabelFor('c1')).label, true)
  assert.equal(await m.visibleLabelFor('c2'), null)
})

test('连点两次只问一次，得到同一个回答', async () => {
  const m = load(asked, { confirm: true })
  const both = await Promise.all([m.visibleLabelFor('c1'), m.visibleLabelFor('c1')])
  assert.deepEqual(both.map(l => l.label), [false, false])
  assert.equal(m.log.dialogs.length, 1)
})

test('回答的复制按钮先判断再写剪贴板，只回记对话和带没带，不回传文字', async () => {
  const bubble = read('components/AgentMessage/RootBubble.vue')
  const from = bubble.indexOf('async function copyAnswer()')
  assert.ok(from > 0)
  const body = bubble.slice(from, bubble.indexOf('\n}', from) + 2)
  const run = async (label) => {
    const copied = [], recorded = []
    await new Function('copyableText', 'props', 'visibleLabelFor', 'withVisibleLabel', 'copyToClipboard', 'recordAnswerCopied',
      `${body}\nreturn copyAnswer()`)({ value: '正文' }, { conversationId: 'c1' }, async () => label,
      load(asked).withVisibleLabel, t => { copied.push(t); return true }, async (...a) => { recorded.push(a) })
    return { copied, recorded }
  }
  assert.deepEqual(await run({ label: true, text: 'AI生成内容' }), { copied: ['AI生成内容\n正文'], recorded: [['c1', true]] })
  assert.deepEqual(await run({ label: false, text: 'AI生成内容' }), { copied: ['正文'], recorded: [['c1', false]] })
  assert.deepEqual(await run(null), { copied: ['正文'], recorded: [] })
  assert.match(read('components/ChatInterface.vue'), /<RootBubble[^>]*:conversation-id="currentConversationId"/)
})

test('导出为 Word 之前先问', () => {
  const page = read('pages/project-overview/project-overview.vue')
  const body = page.slice(page.indexOf('async confirmExportWord()'))
  assert.ok(body.indexOf('await visibleLabelFor(this.exportSourceMessage.conversationId)') < body.indexOf('await exportAiDocx('))
  assert.ok(body.indexOf('await visibleLabelFor(') > 0)
})

// ---- AI 直接新建的文件：做完后才问，选「不加」再问要不要去掉刚才那批的 ----
const pending = { ask: true, files: [], termsVersion: 'v1', text: 'AI生成内容' }
const batch = { ask: false, files: [{ id: 1, name: '甲.docx' }, { id: 2, name: '乙.xlsx' }], termsVersion: 'v1', text: 'AI生成内容' }
const settle = () => new Promise(resolve => setTimeout(resolve, 5))

test('做完后问一次；问的话里写明文件也一样处理；没有要问的就不出声', async () => {
  const m = load(asked, { made: pending })
  await m.askAfterFiles(7, () => true)
  assert.equal(m.log.dialogs.length, 1)
  assert.match(m.log.dialogs[0].content, /account\.visibleLabelFilesNote:AI生成内容/)
  assert.deepEqual(m.log.saved, [[false, 'v1']])
  assert.deepEqual(m.log.emitted, [], '选保留不去动文件')
  assert.equal(m.takeRemovalDue(), false)
  const quiet = load(asked, { made: { ...pending, ask: false } })
  await quiet.askAfterFiles(7, () => true)
  assert.equal(quiet.log.dialogs.length, 0)
  const offline = load(asked, { made: new Error('offline') })
  await offline.askAfterFiles(7, () => true)
  assert.equal(offline.log.dialogs.length, 0)
})

test('窗口不在前面就不弹，回来时重新查过再问', async () => {
  const m = load(asked, { made: pending, focused: false })
  const done = m.askAfterFiles(7, () => true)
  await settle()
  assert.equal(m.log.dialogs.length, 0)
  m.comeBack()
  await done
  assert.equal(m.log.dialogs.length, 1)
  assert.equal(m.log.looked, 2)

  const answered = load(asked, { made: pending, focused: false })
  const later = answered.askAfterFiles(7, () => true)
  await settle()
  answered.setMade({ ...pending, ask: false })
  answered.comeBack()
  await later
  assert.equal(answered.log.dialogs.length, 0, '这期间在别处答过了')
})

test('回来时 AI 又在干活，或已经离开项目：不问', async () => {
  const m = load(asked, { made: pending })
  await m.askAfterFiles(7, () => false)
  assert.equal(m.log.dialogs.length, 0)
  assert.deepEqual(m.log.saved, [])
})

test('选了不加才去问那批文件，只取走一次；没记上不算', async () => {
  const m = load(asked, { confirm: true })
  await m.visibleLabelFor('c1')
  assert.deepEqual(m.log.emitted, ['awd:visible-label-off'])
  assert.deepEqual([m.takeRemovalDue(), m.takeRemovalDue()], [true, false])
  const failed = load(asked, { confirm: true, saveFails: true })
  await failed.visibleLabelFor('c1')
  assert.deepEqual([failed.log.emitted, failed.takeRemovalDue()], [[], false])
})

test('去掉刚才那批的标识：先存盘，再去掉，再换成新内容', async () => {
  const steps = []
  const m = load(asked, { confirm: true, made: batch, removes: ids => { steps.push(['remove', ...ids]); return ids } })
  await m.offerLabelRemoval(7, { save: async id => { steps.push(['save', id]); return true }, reload: async id => steps.push(['reload', id]) })
  assert.deepEqual(steps, [['save', 1], ['save', 2], ['remove', 1, 2], ['reload', 1], ['reload', 2]])
  assert.match(m.log.dialogs[0].content, /甲\.docx\n乙\.xlsx/)
  assert.deepEqual(m.log.toasts, ['account.visibleLabelRemoved:undefined'])
})

test('存不下的文件不动，并说明还有几个没去掉', async () => {
  const m = load(asked, { confirm: true, made: batch })
  await m.offerLabelRemoval(7, { save: async id => id === 2, reload: async () => {} })
  assert.deepEqual(m.log.removed, [[7, [2]]])
  assert.deepEqual(m.log.toasts, ['account.visibleLabelRemoveLeft:undefined'])
  const none = load(asked, { confirm: true, made: batch })
  await none.offerLabelRemoval(7, { save: async () => false, reload: async () => {} })
  assert.deepEqual(none.log.removed, [])
  assert.deepEqual(none.log.toasts, ['account.visibleLabelRemoveLeft:undefined'])
})

test('选保留、或没有还带标识的文件：一个都不动', async () => {
  const keep = load(asked, { made: batch })
  await keep.offerLabelRemoval(7, { save: async () => assert.fail('不该存盘'), reload: async () => {} })
  assert.deepEqual([keep.log.dialogs.length, keep.log.removed], [1, []])
  const empty = load(asked, { confirm: true, made: { ...batch, files: [] } })
  await empty.offerLabelRemoval(7, { save: async () => true, reload: async () => {} })
  assert.deepEqual([empty.log.dialogs.length, empty.log.removed], [0, []])
})

function workbench({ due = false } = {}) {
  const log = { asked: [], offered: [], handlers: {}, reloaded: [] }
  const src = read('pages/project-overview/aiMadeFiles.js').replace(/^import .*$/gm, '').replace('export default', 'return')
  const mixin = new Function('askAfterFiles', 'offerLabelRemoval', 'takeRemovalDue', 'VISIBLE_LABEL_OFF_EVENT', 'uni', src)(
    async (id, idle) => log.asked.push([id, idle]), async (id, act) => log.offered.push([id, act]),
    () => { const d = due; due = false; return d }, 'off',
    { $on: (e, f) => { log.handlers[e] = f }, $off: (e, f) => { if (log.handlers[e] === f) delete log.handlers[e] } })
  const vm = { ...mixin.methods, running: false, active: true, project: { id: 7 }, isClientView: false, leftFiles: [], rightFiles: [], _libreRefs: {},
    isActiveOverviewInstance() { return this.active }, handleEditorReloadFile: (...a) => log.reloaded.push(a) }
  vm.$refs = { chatInterface: { menuState: () => ({ aiRunning: vm.running }) } }
  mixin.mounted.call(vm)
  return { vm, log, mixin, setDue: () => { due = true } }
}

test('只在一轮从「在跑」变成「停了」时问；在跑时一个也不问', async () => {
  const { vm, log } = workbench()
  vm.noteAiFilesDone()
  vm.running = true
  vm.noteAiFilesDone()
  vm.noteAiFilesDone()
  await vm.followUpAiFiles()
  assert.equal(log.asked.length, 0)
  vm.running = false
  vm.noteAiFilesDone()
  vm.noteAiFilesDone()
  assert.deepEqual(log.asked.map(a => a[0]), [7])
  const idle = log.asked[0][1]
  assert.equal(idle(), true)
  vm.running = true
  assert.equal(idle(), false)
  vm.running = false
  vm.project = { id: 8 }
  assert.equal(idle(), false, '换了项目')
})

test('打开项目时补问；客户身份、后台的旧工作台不问', async () => {
  const { vm, log, mixin } = workbench()
  mixin.watch['project.id'].call(vm, 7)
  assert.equal(log.asked.length, 1)
  mixin.watch['project.id'].call(vm, undefined)
  vm.isClientView = true
  mixin.watch['project.id'].call(vm, 7)
  vm.isClientView = false
  vm.active = false
  mixin.watch['project.id'].call(vm, 7)
  assert.equal(log.asked.length, 1)
})

test('选了不加：AI 在跑就等它停下再提去掉；工作台没开着时，下次打开项目再提', async () => {
  const { vm, log, mixin, setDue } = workbench()
  vm.running = true
  vm.noteAiFilesDone()
  setDue()
  log.handlers.off()
  assert.equal(log.offered.length, 0)
  vm.running = false
  vm.noteAiFilesDone()
  assert.equal(log.offered.length, 1)
  assert.equal(log.asked.length, 0)
  mixin.beforeUnmount.call(vm)
  assert.deepEqual(log.handlers, {})
  const later = workbench({ due: true })
  later.mixin.watch['project.id'].call(later.vm, 7)
  assert.equal(later.log.offered.length, 1)
})

test('开着的文件先存盘，存不下或没载入完的不动；只重载开着的，不强刷', async () => {
  const { vm, log } = workbench({ due: true })
  await vm.followUpAiFiles()
  const { save, reload } = log.offered[0][1]
  const editor = (id, over = {}) => ({ file: { id }, ready: true, flushSave: async () => true, ...over })
  vm._libreRefs = { a: editor(1), b: editor(2, { flushSave: async () => false }), c: editor(3, { ready: false }),
    d: editor(4, { flushSave: async () => { throw new Error('x') } }), e: editor(5, { dirty: true }) }
  assert.deepEqual(await Promise.all([1, 2, 3, 4, 5, 6].map(save)), [true, false, false, false, false, true])
  vm.leftFiles = [{ id: '1' }]
  await reload(1)
  await reload(6)
  assert.deepEqual(log.reloaded, [[{ fileId: 1 }, { silentSuccessToast: true }]])
})

test('工作台接上了这一段，对话面板每次报告状态都会看一眼', () => {
  const page = read('pages/project-overview/project-overview.vue')
  assert.match(page, /mixins: \[[^\]]*aiMadeFilesMixin/)
  assert.match(page, /@menu-state="[^"]*noteAiFilesDone\(\)/)
})
