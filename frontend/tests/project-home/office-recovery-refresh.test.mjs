// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The bar sits above the editor in normal flow, and every refused save (about every 15 s) refreshes it.
// Taking it down and putting it back moved the editor under a pressed mouse, so a click became a drag-select
// and the next keystrokes replaced the selected text. Real component, real template, every DOM change recorded.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import * as Vue from '@vue/runtime-dom'
import { compile } from '@vue/compiler-dom'

const sfc = readFileSync(new URL('../../src/components/OfficeRecoveryBar.vue', import.meta.url), 'utf8')
const script = sfc.slice(sfc.indexOf('<script>') + 8, sfc.indexOf('</script>'))
  .replace(/^import .*$/gm, '').replace('export default {', 'return {')
const { code } = compile(sfc.slice(sfc.indexOf('<template>') + 10, sfc.lastIndexOf('</template>')),
  { mode: 'function', prefixIdentifiers: false, isCustomElement: tag => tag === 'view' || tag === 'text' })
const render = new Function('Vue', code)(Vue)

let changes = []
const node = (tag, text = '') => ({ tag, text, children: [], parent: null })
const drop = el => { if (el.parent) el.parent.children.splice(el.parent.children.indexOf(el), 1); el.parent = null }
const shown = el => el.tag === '#comment' ? '' : el.text + el.children.map(shown).join('')
const { createApp } = Vue.createRenderer({
  createElement: tag => node(tag), createText: text => node('#text', text), createComment: () => node('#comment'),
  insert(el, parent, anchor) {
    drop(el); el.parent = parent
    parent.children.splice(anchor ? parent.children.indexOf(anchor) : parent.children.length, 0, el)
    if (shown(el)) changes.push('+ ' + shown(el))
  },
  remove(el) { if (shown(el)) changes.push('- ' + shown(el)); drop(el) },
  patchProp() {}, setText(el, text) { el.text = text }, setElementText(el, text) { el.children = []; el.text = text },
  parentNode: el => el.parent, nextSibling: el => el.parent?.children[el.parent.children.indexOf(el) + 1] || null,
})
const settle = async () => { for (let i = 0; i < 5; i++) { await new Promise(r => setTimeout(r)); await Vue.nextTick() } }
const KEPT = { keptAt: '2026-12-27T00:00:00Z' }
const draft = id => ({ id, sourceSha256: 'now', savedAt: '2026-12-27T00:00:00Z' })
const state = (uid, original = KEPT) => ({ data: { original, currentSha256: 'now', fileUid: uid } })
const input = text => ({ sessionId: 's', entryId: text, revision: 1, text, fileName: 'case-ledger.xlsx', at: 1 })

// Each read waits for its answer: server.status / .drafts / .inputs hold the outstanding requests, oldest first.
async function open(file = { id: 185, uid: 'uid-a' }, projectId = 107) {
  const server = { status: [], drafts: [], inputs: [] }, writes = []
  const ask = kind => (...args) => new Promise((resolve, reject) => server[kind].push({ args, resolve, reject }))
  globalThis.uni = { $on() {}, $off() {} }
  const options = new Function('officeInputStore', 'getRetainedOfficeOriginal', 'listOfficeRecoveryDrafts', script)(
    (project, target) => ({ list: () => ask('inputs')(project, target), write: async op => { writes.push(op) } }), ask('status'), ask('drafts'))
  const root = node('root'), props = Vue.reactive({ file, projectId, active: true, canWrite: true, refreshSignal: 0 })
  let bar
  const app = createApp({ render: () => Vue.h({ ...options, render }, { ...props, ref: el => { if (el) bar = el } }) })
  app.config.globalProperties.$t = (key, args) => key.split('.').pop() + (args?.file || '')
  app.mount(root)
  const answer = async (uid, { original = KEPT, drafts = [draft('one')], inputs = [] } = {}) => {
    server.status.shift().resolve(state(uid, original)); server.drafts.shift().resolve({ data: drafts })
    server.inputs.shift()?.resolve(inputs); await settle()
  }
  return { bar, props, server, writes, answer, screen: () => shown(root), unmount: () => app.unmount() }
}

test('the same file keeps its bar in place while a refresh is being read', async () => {
  const { bar, answer, screen, unmount } = await open()
  await answer('uid-a', { inputs: [input('未存的第四格')] })
  const before = screen()
  assert.match(before, /originalKept.*draftKept.*未存的第四格/)
  changes = []
  bar.refresh(); bar.refresh() // one refused save asks twice
  await settle()
  assert.equal(screen(), before)
  await answer('uid-a', { inputs: [input('未存的第四格')] }) // the superseded read
  await answer('uid-a', { inputs: [input('未存的第四格')] })
  assert.equal(screen(), before)
  assert.deepEqual(changes, [], 'nothing was taken out of or put into the page')
  unmount()
})

test('the new answer replaces the old notices, and the bar goes away when nothing is kept any more', async () => {
  const { bar, answer, screen, unmount } = await open()
  await answer('uid-a', { drafts: [draft('one'), draft('two')] })
  bar.refresh()
  await answer('uid-a', { drafts: [draft('two')], inputs: [input('新的输入')] })
  assert.deepEqual(bar.drafts.map(d => d.id), ['two'])
  assert.match(screen(), /新的输入/)
  bar.refresh()
  await answer('uid-a', { original: null, drafts: [] })
  assert.equal(screen(), '')
  unmount()
})

for (const [what, change] of [
  ['file', props => { props.file = { id: 186, uid: 'uid-b' } }],
  ['project', props => { props.projectId = 108 }],
]) test(`changing the ${what} clears the old notices before anything is read`, async () => {
  const { props, answer, screen, unmount } = await open()
  await answer('uid-a', { inputs: [input('上一个文件的字')] })
  change(props)
  await Vue.nextTick()
  assert.equal(screen(), '')
  unmount()
})

test('the same id under another uid, and a bar no longer in front, show nothing old', async () => {
  const { props, answer, screen, unmount } = await open()
  await answer('uid-a')
  props.file = { id: 185, uid: 'uid-b' }; props.refreshSignal++
  await Vue.nextTick()
  assert.equal(screen(), '')
  await answer('uid-b')
  assert.notEqual(screen(), '')
  props.active = false; props.refreshSignal++
  await Vue.nextTick()
  assert.equal(screen(), '')
  unmount()
})

test('a failed read shows the error in place of the old notices, and a second failure does not move it', async () => {
  const { bar, server, answer, screen, unmount } = await open()
  await answer('uid-a')
  const fail = async () => { server.status.shift().reject({ statusCode: 503 }); server.drafts.shift(); server.inputs.shift().resolve([]); await settle() }
  bar.refresh(); await fail()
  assert.equal(screen(), 'recoveryUnavailableretry')
  changes = []
  bar.refresh(); await settle(); await fail()
  assert.equal(screen(), 'recoveryUnavailableretry')
  assert.deepEqual(changes, [])
  bar.refresh(); await answer('uid-a')
  assert.match(screen(), /^ ?originalKept/)
  assert.doesNotMatch(screen(), /recoveryUnavailable/)
  unmount()
})

test('a failed read of the unsaved input drops the old input and keeps the rest', async () => {
  const { bar, server, answer, screen, unmount } = await open()
  await answer('uid-a', { inputs: [input('旧的输入')] })
  bar.refresh()
  server.inputs.shift().reject(Error('offline')); await settle()
  await answer('uid-a')
  assert.doesNotMatch(screen(), /旧的输入/)
  assert.match(screen(), /originalKept.*inputActionFailedretry/)
  bar.refresh(); await answer('uid-a')
  assert.doesNotMatch(screen(), /inputActionFailed/)
  unmount()
})

test('notices the server no longer vouches for are dropped: not found, or another file under this id', async () => {
  for (const reply of [s => s.reject({ statusCode: 404 }), s => s.resolve(state('uid-other'))]) {
    const { bar, server, answer, screen, unmount } = await open()
    await answer('uid-a')
    bar.refresh()
    reply(server.status.shift()); server.drafts.shift().resolve({ data: [draft('other')] }); server.inputs.shift().resolve([])
    await settle()
    assert.equal(screen(), '')
    unmount()
  }
})

test('a late older answer or failure never replaces a newer one', async () => {
  const { bar, server, answer, unmount } = await open()
  await answer('uid-a')
  bar.refresh(); bar.refresh(); bar.refresh()
  const [late, lateError] = server.status.splice(0, 2), [lateDrafts] = server.drafts.splice(0, 2), [lateInputs, lateInputError] = server.inputs.splice(0, 2)
  await answer('uid-a', { drafts: [draft('newest')], inputs: [input('newest')] })
  late.resolve(state('uid-a', null)); lateDrafts.resolve({ data: [draft('older')] }); lateInputs.resolve([input('older')])
  lateError.reject({ statusCode: 503 }); lateInputError.reject(Error('offline'))
  await settle()
  assert.deepEqual([bar.original, bar.drafts.map(d => d.id), bar.inputRecords.map(r => r.text)], [KEPT, ['newest'], ['newest']])
  assert.doesNotMatch(shown(bar.$el), /recoveryUnavailable|inputActionFailed/)
  unmount()
})

test('a tab without a uid: input found through the server answer stays during a refresh and goes when that read fails', async () => {
  const { bar, server, answer, screen, unmount } = await open({ id: 185 })
  await answer('uid-a')
  server.inputs.shift().resolve([input('没有编号的页签')]); await settle()
  const before = screen()
  assert.match(before, /没有编号的页签/)
  changes = []
  bar.refresh(); await answer('uid-a')
  assert.equal(screen(), before)
  server.inputs.shift().resolve([input('没有编号的页签')]); await settle()
  assert.equal(screen(), before)
  assert.deepEqual(changes, [])
  bar.refresh(); server.status.shift().reject({ statusCode: 503 }); await settle()
  assert.equal(screen(), 'recoveryUnavailableretry')
  unmount()
})

test('dismissing unsaved input still removes it when a refresh has just re-read the list', async () => {
  const { bar, writes, answer, unmount } = await open()
  await answer('uid-a', { inputs: [input('甲'), input('乙')] })
  const clicked = bar.inputRecords[0]
  bar.refresh(); await answer('uid-a', { inputs: [input('甲'), input('乙')] })
  await bar.dismissInput(clicked)
  assert.equal(writes[0].entryId, '甲')
  assert.deepEqual(bar.inputRecords.map(r => r.text), ['乙'])
  unmount()
})
