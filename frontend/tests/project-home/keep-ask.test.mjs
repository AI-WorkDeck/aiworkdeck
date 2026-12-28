// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 「以后都这样？」（dev-board#2816）：答完才问，不理它就没了，点了才存；出现时正文不动。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import zhChat from '../../src/locales/zh-CN/chat.js'

const require = createRequire(import.meta.url)
const { JSDOM } = require('jsdom')
const { compileScript, parse } = require('@vue/compiler-sfc')
const dom = new JSDOM('<!doctype html><body></body>', { url: 'http://localhost' })
for (const key of ['window', 'document', 'Document', 'Element', 'Node', 'HTMLElement', 'SVGElement', 'Event']) globalThis[key] = dom.window[key]
const Vue = require('vue/dist/vue.cjs.js')
const { useChatReadingPosition } = await import('../../src/composables/useChatReadingPosition.js') // after the document: it loads vue
const read = (rel) => readFileSync(new URL('../../src/' + rel, import.meta.url), 'utf8')
const tick = async () => { for (let i = 0; i < 3; i++) { await new Promise((r) => setImmediate(r)); await Vue.nextTick() } }
const run = (source, scope) => new Function(...Object.keys(scope), source)(...Object.values(scope))

function setup(answers, input, storage = {}) {
  const calls = []
  const uni = { getStorageSync: (k) => storage[k], setStorageSync: (k, v) => { storage[k] = v } }
  const api = Object.fromEntries(['requestKeepAsk', 'saveKeepAsk', 'undoKeepAsk'].map((name) => [name, async (...args) => {
    calls.push([name, ...args])
    const answer = answers[name]
    if (answer instanceof Error) throw answer
    return typeof answer === 'function' ? answer() : answer
  }]))
  const useKeepAsk = run(read('composables/useKeepAsk.js').replace(/^import .*$/gm, '').replace(/^export /gm, '') + '\nreturn useKeepAsk',
    { ref: Vue.ref, nextTick: Vue.nextTick, watch: Vue.watch, onBeforeUnmount: () => {}, uni, ...api })
  const conversationId = Vue.ref('c1')
  const project = Vue.ref(1)
  const streaming = Vue.ref(false)
  const held = []
  const keep = useKeepAsk({ conversationId, projectId: () => project.value, streaming, hold: (add) => { held.push(1); add() }, input: Vue.shallowRef(input) })
  return { ...keep, conversationId, project, streaming, calls, held, answers, storage }
}
const TWO = { lines: [{ text: '写函一律用“贵公司”', here: false }, { text: '给青砚的函不写“违约”', here: true, fixed: true }], allMatters: false, saved: [] }
const names = (calls) => calls.map((c) => c[0])

test('the same line is the same here and on the server; another number is another line', async () => {
  const { same, different } = JSON.parse(readFileSync(new URL('../../../backend/src/test/resources/keep-ask-bare-lines.json', import.meta.url), 'utf8'))
  const bareLine = run(read('composables/useKeepAsk.js').replace(/^import .*$/gm, '').replace(/^export /gm, '') + '\nreturn bareLine', {})
  for (const [a, b] of same) assert.equal(bareLine(a), bareLine(b), `${a} = ${b}`)
  for (const [a, b] of different) assert.notEqual(bareLine(a), bareLine(b), `${a} ≠ ${b}`)
  // Not wanting 1.5 says nothing about 15
  const lines = (text) => ({ lines: [{ text }], saved: [] })
  const k = setup({ requestKeepAsk: lines('违约金按 1.5 倍算') })
  await k.finished(); k.skip()
  await k.finished()
  assert.equal(k.ask.value, null)
  k.answers.requestKeepAsk = lines('违约金按 15 倍算')
  await k.finished()
  assert.equal(k.ask.value.lines[0].text, '违约金按 15 倍算')
})

test('every line is ticked, the scope is this matter, and nothing is saved by itself', async () => {
  const k = setup({ requestKeepAsk: TWO })
  await k.finished()
  assert.deepEqual(k.ask.value.lines.map((l) => l.on), [true, true])
  assert.equal(k.ask.value.all, false)
  assert.equal(k.held.length, 1, 'shown without moving the text')
  // The next message is sent: it goes away, and only the question itself was ever requested.
  k.streaming.value = true
  await tick()
  assert.equal(k.ask.value, null)
  assert.deepEqual(names(k.calls), ['requestKeepAsk'])
})

test('another conversation or matter: it goes away, also when the answer comes late', async () => {
  const k = setup({ requestKeepAsk: TWO })
  await k.finished()
  k.conversationId.value = 'c2'; await tick()
  assert.equal(k.ask.value, null)
  let answer
  k.answers.requestKeepAsk = () => new Promise((r) => { answer = r })
  const asking = k.finished()
  k.conversationId.value = 'c3'; await tick()
  answer(TWO); await asking
  assert.equal(k.ask.value, null)
})

test('Remember saves the ticked lines as changed, with the chosen scope; Undo takes them back', async () => {
  const saved = [{ space: 'project', path: 'kept/a.md', revision: 1 }]
  const k = setup({ requestKeepAsk: TWO, saveKeepAsk: { saved }, undoKeepAsk: { ok: true } })
  await k.finished()
  k.ask.value.lines[0].on = false
  k.ask.value.lines[1].text = ' 给青砚的函写“未履行” '
  k.ask.value.all = true
  await k.save()
  assert.deepEqual(k.calls.at(-1), ['saveKeepAsk', 'c1', { lines: [{ text: '给青砚的函写“未履行”', here: true, edited: true }], allMatters: true }])
  assert.equal(k.ask.value.state, 'saved')
  assert.equal(k.ask.value.count, 1)
  assert.equal(k.ask.value.here, 1, 'all matters was chosen, one line stays in this one')
  await k.undo()
  assert.deepEqual(k.calls.at(-1), ['undoKeepAsk', 'c1', saved])
  assert.equal(k.ask.value, null)
})

test('not saved: it says so, keeps what was changed and can be tried again', async () => {
  const k = setup({ requestKeepAsk: TWO, saveKeepAsk: new Error('offline') })
  await k.finished()
  k.ask.value.lines[0].text = '改过的'
  await k.save()
  assert.equal(k.ask.value.state, 'failed')
  assert.equal(k.ask.value.lines[0].text, '改过的')
  k.answers.saveKeepAsk = { saved: [{ space: 'project', path: 'kept/a.md', revision: 1 }] }
  await k.save()
  assert.equal(k.ask.value.state, 'saved')
})

test('Not now: the same line is not asked again in this matter, but it is in another one', async () => {
  const k = setup({ requestKeepAsk: { ...TWO, lines: [TWO.lines[0]] } })
  await k.finished()
  k.skip()
  assert.equal(k.ask.value, null)
  k.answers.requestKeepAsk = { ...TWO, lines: [{ text: '写函一律用「贵公司」。', here: false }] }
  await k.finished()
  assert.equal(k.ask.value, null)
  k.project.value = 2; await tick()
  await k.finished()
  assert.equal(k.ask.value.lines.length, 1)
  assert.deepEqual([...new Set(names(k.calls))], ['requestKeepAsk'])
})

test('no question shows nothing; a timeout or failure tells the lawyer it was not remembered', async () => {
  const k = setup({ requestKeepAsk: {} })
  await k.finished(); assert.equal(k.ask.value, null)
  k.answers.requestKeepAsk = new Error('timeout')
  await k.finished()
  assert.equal(k.ask.value.state, 'none')
})

test('leaving for another matter or closing while waiting never saves to the wrong place and says nothing was remembered on return', async () => {
  let answer
  const storage = {}
  const k = setup({ requestKeepAsk: () => new Promise((r) => { answer = r }), saveKeepAsk: { saved: [{ space: 'user' }] } }, null, storage)
  const asking = k.finished()
  // Switch to another matter before the 2nd try comes back.
  k.project.value = 2; k.conversationId.value = 'c2'; await tick()
  answer({ lines: [TWO.lines[0]], allMatters: true, direct: true })
  await asking
  assert.equal(k.ask.value, null, 'nothing shown in the other matter')
  assert.deepEqual(names(k.calls), ['requestKeepAsk'], 'nothing saved to the other matter or behind the lawyer')
  // Returning to the original conversation tells the lawyer it was not remembered.
  k.project.value = 1; k.conversationId.value = 'c1'; await tick()
  assert.equal(k.ask.value.state, 'none')
  // Closing the app while waiting: a fresh session opening c1 sees the same notice instead of silent loss.
  let never
  k.answers.requestKeepAsk = () => new Promise((r) => { never = r })
  k.finished()
  const reopened = setup({ requestKeepAsk: {} }, null, storage)
  assert.equal(reopened.ask.value.state, 'none')
  assert.equal(typeof never, 'function')
})

test('nothing could be kept: one line says so, without a question', async () => {
  const k = setup({ requestKeepAsk: { lines: [], allMatters: false, saved: [], none: true } })
  await k.finished()
  assert.equal(k.ask.value.state, 'none')
  const m = mountKeep(k.ask.value); await tick()
  assert.equal(m.host.textContent.trim(), zhChat.keepNone)
  assert.equal(m.host.querySelectorAll('button').length, 0)
  m.close()
})

test('the lawyer said all matters: saved at once, only the saved line; not when already gone', async () => {
  const direct = { lines: [TWO.lines[0]], allMatters: true, direct: true }
  const k = setup({ requestKeepAsk: direct, saveKeepAsk: { saved: [{ space: 'user', path: 'kept/b.md', revision: 1 }] } })
  await k.finished()
  assert.deepEqual(k.calls.at(-1), ['saveKeepAsk', 'c1', { lines: [{ text: TWO.lines[0].text, here: false, edited: false }], allMatters: true }])
  assert.equal(k.ask.value.state, 'saved')
  k.answers.saveKeepAsk = new Error('offline')
  await k.finished()
  assert.equal(k.ask.value.state, 'failed')
  assert.equal(k.ask.value.lines.length, 1)
  // The next message was sent before the answer came: nothing is saved behind the lawyer's back.
  let answer; k.answers.requestKeepAsk = () => new Promise((r) => { answer = r })
  const before = k.calls.filter((c) => c[0] === 'saveKeepAsk').length
  const asking = k.finished(); k.streaming.value = true; await tick(); answer(direct); await asking
  assert.equal(k.calls.filter((c) => c[0] === 'saveKeepAsk').length, before)
})

test('adding it below the answer does not scroll; following goes on when it fits', async () => {
  globalThis.requestAnimationFrame = (f) => setImmediate(f)
  const list = { scrollHeight: 1000, clientHeight: 400, scrollTop: 600, querySelector: () => null, getBoundingClientRect: () => ({ top: 0, bottom: 400 }) }
  const p = useChatReadingPosition(Vue.ref(list), Vue.ref(null))
  p.addWithoutMoving(() => { list.scrollHeight = 1160 }); await tick()
  assert.equal(list.scrollTop, 600)
  assert.equal(p.followLatest.value, false, 'the button below leads to it')
  const short = { ...list, scrollHeight: 300, scrollTop: 0 }
  const q = useChatReadingPosition(Vue.ref(short), Vue.ref(null))
  q.addWithoutMoving(() => { short.scrollHeight = 390 }); await tick()
  assert.equal(short.scrollTop, 0)
  assert.equal(q.followLatest.value, true)
})

test('after the answer the cursor is back in the input box, unless the lawyer went elsewhere', async () => {
  const add = (html) => { const el = document.createElement('div'); el.innerHTML = html; return document.body.appendChild(el.firstChild) }
  const input = add('<div contenteditable="true" tabindex="0">写到一半</div>')
  const elsewhere = add('<input>')
  const answers = { requestKeepAsk: TWO, saveKeepAsk: { saved: [{ space: 'project', path: 'kept/a.md', revision: 1 }] }, undoKeepAsk: { ok: true } }
  const k = setup(answers, input)
  await k.finished()
  assert.equal(document.activeElement, document.body, 'the question itself does not take the cursor')
  for (const answer of ['save', 'undo', 'skip']) {
    if (answer === 'skip') await k.finished()
    input.blur(); window.getSelection().removeAllRanges()
    await k[answer](); await tick()
    assert.equal(document.activeElement, input, answer)
    assert.equal(window.getSelection().focusOffset, 1, 'after what is already written')
  }
  const again = setup({ ...answers, requestKeepAsk: { ...TWO, lines: [{ text: '另一条', here: false }] } }, input)
  await again.finished()
  elsewhere.focus()
  await again.save(); await tick()
  assert.equal(document.activeElement, elsewhere)
  // Marking words of the answer: they stay marked.
  elsewhere.blur(); window.getSelection().selectAllChildren(input)
  await again.undo(); await tick()
  assert.equal(document.activeElement, document.body)
  assert.equal(window.getSelection().isCollapsed, false)
  input.remove(); elsewhere.remove()
})

function mountKeep(ask) {
  const { descriptor } = parse(read('components/AgentMessage/KeepAsk.vue'))
  const compiled = compileScript(descriptor, { id: 'keep', inlineTemplate: true }).content
  const component = run(compiled.replace(/^import \{([^}]*)\} from ['"]vue['"]$/gm, (_, n) => `const {${n.replace(/ as /g, ': ')}} = Vue`).replace('export default', 'return'), { Vue })
  const events = []
  const host = document.body.appendChild(document.createElement('div'))
  const state = Vue.reactive(ask)
  const app = Vue.createApp({ components: { KeepAsk: component }, setup: () => ({ state, on: (e) => events.push(e) }),
    template: `<KeepAsk :ask="state" @save="on('save')" @skip="on('skip')" @undo="on('undo')" @view="on('view')" />` })
  app.config.globalProperties.$t = (key, p = {}) => zhChat[key.split('.')[1]].replace(/\{(\w+)\}/g, (_, n) => p[n])
  app.mount(host)
  return { host, state, events, close: () => { app.unmount(); host.remove() } }
}
const question = () => ({ state: 'ask', all: false, saved: [], count: 0, lines: TWO.lines.map((l) => ({ ...l, on: true })) })

test('the lines can be changed and unticked; a line of this matter says so when all matters is chosen', async () => {
  const m = mountKeep(question())
  await tick()
  assert.equal(document.activeElement, document.body, 'it does not take the cursor')
  const [first, second] = m.host.querySelectorAll('textarea')
  assert.equal(first.value, '写函一律用“贵公司”')
  first.value = '写函用“贵方”'; first.dispatchEvent(new window.Event('input'))
  assert.equal(m.state.lines[0].text, '写函用“贵方”')
  assert.ok(!m.host.textContent.includes(zhChat.keepOnlyHere))
  m.host.querySelectorAll('[aria-pressed]')[1].click(); await tick()
  assert.equal(m.state.all, true)
  assert.ok(second.parentElement.textContent.includes(zhChat.keepOnlyHere))
  for (const box of m.host.querySelectorAll('input')) { box.checked = false; box.dispatchEvent(new window.Event('change')) }
  await tick()
  const [skip, save] = [...m.host.querySelectorAll('button')].slice(-2)
  assert.equal(save.disabled, true, 'nothing ticked, nothing to save')
  skip.click()
  assert.deepEqual(m.events, ['skip'])
  m.close()
})

const MARKED = { text: '我的函里写金额，前面都加上“人民币”', here: true, fixed: false }
const pressed = (host) => [...host.querySelectorAll('[aria-pressed="true"]')].map((b) => b.textContent)

test('a line taken for one of this matter: the card says so and one click changes it', async () => {
  const k = setup({ requestKeepAsk: { lines: [TWO.lines[0], MARKED], allMatters: true }, saveKeepAsk: { saved: [{ space: 'user' }, { space: 'user' }] } })
  await k.finished()
  const m = mountKeep(k.ask.value); await tick()
  assert.deepEqual(pressed(m.host), [zhChat.keepOnlyHere, zhChat.keepAll], 'as it was marked')
  const own = m.host.querySelectorAll('.keep-scope-line button')
  own[1].click(); await tick()
  assert.deepEqual(pressed(m.host), [zhChat.keepAll, zhChat.keepAll])
  own[0].click(); await tick()
  assert.equal(m.state.lines[1].here, true, 'and back')
  own[1].click(); await k.save()
  assert.deepEqual(k.calls.at(-1)[2].lines[1], { text: MARKED.text, here: false, edited: false })
  m.close()
})

test('choosing All matters never unlocks marked lines in bulk; each marked line stays visible as this matter until clicked itself', async () => {
  const SECOND_MARKED = { text: '这家客户不想提“诉讼”，都写成“通过法律途径解决”', here: true, fixed: false }
  const k = setup({ requestKeepAsk: { lines: [MARKED, SECOND_MARKED], allMatters: false }, saveKeepAsk: { saved: [{ space: 'project' }, { space: 'project' }] } })
  await k.finished()
  const m = mountKeep(k.ask.value); await tick()
  assert.deepEqual(pressed(m.host), [zhChat.keepHere])
  // Clicking the bottom "All matters" toggle must NOT flip either marked line to here=false.
  m.host.querySelectorAll('.keep-foot [aria-pressed]')[1].click(); await tick()
  assert.equal(m.state.all, true)
  assert.deepEqual(m.state.lines.map((l) => l.here), [true, true])
  assert.deepEqual(pressed(m.host), [zhChat.keepOnlyHere, zhChat.keepOnlyHere, zhChat.keepAll], 'the card shows both lines still stay in this matter')
  await k.save()
  assert.deepEqual(k.calls.at(-1)[2], {
    lines: [
      { text: MARKED.text, here: true, edited: false },
      { text: SECOND_MARKED.text, here: true, edited: false },
    ],
    allMatters: true,
  })
  // Explicitly clicking "All matters" on the first line alone widens only that line; words changed later are checked again.
  const k2 = setup({ requestKeepAsk: { lines: [MARKED, SECOND_MARKED], allMatters: false }, saveKeepAsk: { saved: [{ space: 'user' }, { space: 'project' }] } })
  await k2.finished()
  const m2 = mountKeep(k2.ask.value); await tick()
  m2.host.querySelectorAll('.keep-foot [aria-pressed]')[1].click(); await tick()
  m2.host.querySelectorAll('.keep-scope-line')[0].querySelectorAll('button')[1].click(); await tick()
  assert.deepEqual(m2.state.lines.map((l) => l.here), [false, true])
  m2.state.lines[0].text = '写给胡敏的函前面加上“人民币”'
  await k2.save()
  assert.deepEqual(k2.calls.at(-1)[2], {
    lines: [
      { text: '写给胡敏的函前面加上“人民币”', here: false, edited: true },
      { text: SECOND_MARKED.text, here: true, edited: false },
    ],
    allMatters: true,
  })
  m.close(); m2.close()
})

test('clicking All matters on the real card and saving never leaks a marked matter rule into another matter', async () => {
  const matterA = []
  const matterB = []
  const k = setup({
    requestKeepAsk: {
      lines: [
        { text: '我的函里写金额，前面都加上“人民币”，比如人民币 5,000 元', here: true, fixed: false },
        { text: '这家客户不想提“诉讼”，都写成“通过法律途径解决”', here: true, fixed: false },
      ],
      allMatters: false,
    },
    saveKeepAsk: () => {
      const payload = k.calls.at(-1)[2]
      const saved = payload.lines.map((l, i) => {
        const scope = payload.allMatters && !l.here ? 'user' : 'project'
        matterA.push(l.text)
        if (scope === 'user') matterB.push(l.text)
        return { space: scope, path: `kept/k${i}.md`, revision: 1 }
      })
      return { saved }
    },
  })
  await k.finished()
  const m = mountKeep(k.ask.value); await tick()
  // Click the bottom "All matters" button on the real KeepAsk component, then click "Remember".
  m.host.querySelectorAll('.keep-foot [aria-pressed]')[1].click(); await tick()
  m.host.querySelector('.keep-save').click(); await tick()
  assert.deepEqual(m.events, ['save'])
  await k.save()
  assert.equal(matterB.length, 0, `leaked to another matter: ${JSON.stringify(matterB)}`)
  assert.equal(matterA.length, 2)
  m.close()
})

test('only lines of this matter: no choice of scope; saved: one line with View and Undo', async () => {
  const ask = question(); ask.lines = [ask.lines[1]]
  const m = mountKeep(ask); await tick()
  assert.equal(m.host.querySelectorAll('[aria-pressed]').length, 0)
  assert.ok(m.host.textContent.includes(zhChat.keepOnlyHere), 'it says where the line is used')
  Object.assign(m.state, { state: 'saved', count: 1, saved: [{}] }); await tick()
  assert.equal(m.host.textContent.replace(/\s+/g, ' ').trim(), '已记住 1 条查看撤销')
  const line = () => m.host.querySelector('span').textContent
  Object.assign(m.state, { count: 2, here: 1 }); await tick()
  assert.equal(line(), '已记住 2 条，其中 1 条只用在本案')
  m.state.here = 2; await tick()
  assert.equal(line(), '已记住 2 条，只用在本案')
  m.host.querySelectorAll('button').forEach((b) => b.click())
  assert.deepEqual(m.events, ['view', 'undo'])
  m.close()
})

test('the chat asks only when the turn says so, and then makes no other suggestion', () => {
  const chat = read('components/ChatInterface.vue')
  assert.match(chat, /onTurnFinished\(\(end\) => \(end\?\.keepAsk \? keepFinished\(\) : suggestAfterTurn\?\.\(\)\)\)/)
  assert.match(chat, /<KeepAsk v-if="keepAsk && index === bubbles\.length - 1 && !isStreaming"/)
  assert.match(read('composables/useAgentStream.js'), /turnFinishedHandler\.value\?\.\(JSON\.parse\(dataStr\)\)/)
})
