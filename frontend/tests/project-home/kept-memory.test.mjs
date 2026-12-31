// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 「AI 记住的」页（dev-board#2816 第四步）：两组，一条一句；就地改、删了能撤销、在两组之间挪；没有文件名。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import zhChat from '../../src/locales/zh-CN/chat.js'
import zhShell from '../../src/locales/zh-CN/shell.js'
import { formatDay } from '../../src/utils/projectHomeFormat.js'

const require = createRequire(import.meta.url)
const { JSDOM } = require('jsdom')
const { compileScript, parse } = require('@vue/compiler-sfc')
const dom = new JSDOM('<!doctype html><body></body>', { url: 'http://localhost' })
for (const key of ['window', 'document', 'Document', 'Element', 'Node', 'HTMLElement', 'SVGElement', 'Event', 'KeyboardEvent']) globalThis[key] = dom.window[key]
globalThis.requestAnimationFrame = (f) => setImmediate(f)
const Vue = require('vue/dist/vue.cjs.js')
const read = (rel) => readFileSync(new URL('../../src/' + rel, import.meta.url), 'utf8')
const tick = async () => { for (let i = 0; i < 4; i++) { await new Promise((r) => setImmediate(r)); await Vue.nextTick() } }
let scrolled = []
dom.window.HTMLElement.prototype.scrollIntoView = function () { scrolled.push(this.dataset.kept) }

const A = { space: 'project', path: 'kept/a1.md', revision: 1, text: '函末写明回复期限', date: '2025-11-03T10:20:00', writable: true }
const B = { space: 'user', path: 'kept/b1.md', revision: 4, text: '写函一律用“贵公司”', date: '2025-12-20T09:00:00', writable: true }
const OLD = { space: 'user', path: 'kept/c1.md', revision: 1, text: '金额后面写上大写', date: '2025-10-01T09:00:00', writable: true }

async function open({ lines = [A, B, OLD], matter = true, answers = {}, wanted = null, page, scope: from = '' } = {}) {
  const calls = []
  scrolled = []
  const server = { page: page || (() => ({ matter, lines: structuredClone(lines) })) }
  const memoryToOpen = Vue.ref(wanted)
  const { descriptor } = parse(read('components/KeptMemory.vue'))
  const compiled = compileScript(descriptor, { id: 'kept', inlineTemplate: true }).content
  const source = compiled.replace(/^import \{([^}]*)\} from ['"]vue['"]$/gm, (_, n) => `const {${n.replace(/ as /g, ': ')}} = Vue`)
    .replace(/^import .*$/gm, '').replace('export default', 'return')
  const words = (key) => { const [ns, k] = key.split('.'); return ({ chat: zhChat, shell: zhShell })[ns][k] }
  const scope = {
    Vue, memoryToOpen, formatDay, t: words,
    getKeptLines: async (projectId) => { calls.push(['list', projectId]); return server.page(projectId) },
    changeKeptLine: async (action, data) => { calls.push([action, data]); const a = answers[action]; const v = typeof a === 'function' ? await a(data) : a; if (v instanceof Error) throw v; return v },
    MemoryBrowser: { props: ['hideKept', 'projectId', 'scope'], template: '<div data-browser :data-scope="scope">{{ hideKept ? "notes" : "everything" }}</div>' },
    SettingsSection: { props: ['title'], template: '<section><h2>{{ title }}</h2><slot name="actions" /><slot /></section>' },
  }
  const component = new Function(...Object.keys(scope), source)(...Object.values(scope))
  const host = document.body.appendChild(document.createElement('div'))
  const project = Vue.ref(7)
  const scopeProp = Vue.ref(from)
  const app = Vue.createApp({ render: () => Vue.h(component, { projectId: project.value, scope: scopeProp.value }) })
  app.config.globalProperties.$t = words
  app.mount(host)
  await tick()
  const line = (path) => host.querySelector(`[data-kept$="${path}"]`)
  const button = (path, words) => [...(path ? line(path) : host).querySelectorAll('button')].find((b) => b.textContent.trim() === words)
  const write = (path, text) => { const t = line(path).querySelector('textarea'); t.focus(); t.value = text; t.dispatchEvent(new window.Event('input')); return t }
  return { host, calls, goTo: async (v) => { scopeProp.value = v; await tick() }, server, switchTo: async (id) => { project.value = id; await tick() }, memoryToOpen, line, button, write, order: () => [...host.querySelectorAll('.kept-group, textarea')].map((e) => e.value ?? e.textContent), close: () => { app.unmount(); host.remove() } }
}
const conflict = () => Object.assign(new Error('changed'), { status: 409 })

test('two groups, one sentence each with its date; no file names, versions or Markdown', async () => {
  const p = await open()
  assert.deepEqual(p.order(), ['本案', A.text, '所有案件', B.text, OLD.text])
  assert.equal(p.line('a1.md').querySelector('[data-kept-date]').textContent, formatDay(A.date))
  assert.doesNotMatch(p.host.textContent, /\.md|kept|markdown|版本|undefined/i)
  assert.equal(p.host.querySelector('h2').textContent, 'AI 记住的')
  assert.equal(formatDay('2026-12-27T10:00:00', new Date(2026, 11, 28), 'zh-CN'), '12月27日')
  assert.equal(formatDay('2025-12-27T10:00:00', new Date(2026, 11, 28), 'zh-CN'), '2025年12月27日')
  assert.match(formatDay('2025-12-27T10:00:00', new Date(2026, 11, 28), 'ar-SA'), /2025|٢٠٢٥/)
  p.close()
})

test('nothing kept: one sentence; no matter open: only all matters, nothing to move', async () => {
  const empty = await open({ lines: [] })
  assert.equal(empty.host.querySelector('.kept-empty').textContent.trim(), zhChat.keptEmpty)
  assert.equal(empty.host.querySelectorAll('.kept-group').length, 0)
  empty.close()
  const p = await open({ lines: [B], matter: false })
  assert.deepEqual(p.order(), ['所有案件', B.text])
  assert.equal(p.button('b1.md', '只用在本案'), undefined)
  p.close()
})

test('changed in place: saved on leaving it; Escape or nothing written changes nothing', async () => {
  const p = await open({ answers: { edit: ({ text }) => ({ line: { ...A, revision: 2, text, date: '2025-12-25T08:00:00' }, here: false }) } })
  p.write('a1.md', ' 函末写明\n三日内回复 ').blur(); await tick()
  assert.deepEqual(p.calls.at(-1), ['edit', { projectId: 7, space: 'project', path: A.path, revision: 1, text: '函末写明 三日内回复' }])
  assert.equal(p.line('a1.md').querySelector('textarea').value, '函末写明 三日内回复')
  assert.equal(p.line('a1.md').querySelector('[data-kept-date]').textContent, formatDay('2025-12-25T08:00:00'))
  const before = p.calls.length
  const t = p.write('a1.md', '写到一半')
  let outside = 0; const count = () => { outside++ }; document.addEventListener('keydown', count)
  t.dispatchEvent(new window.KeyboardEvent('keydown', { key: 'Escape', bubbles: true })); await tick()
  document.removeEventListener('keydown', count)
  assert.equal(t.value, '函末写明 三日内回复')
  assert.equal(outside, 0, 'Escape does not reach the workbench')
  p.write('a1.md', '  ').blur(); await tick()
  assert.equal(t.value, '函末写明 三日内回复')
  assert.equal(p.calls.length, before)
  p.close()
})

test('changed elsewhere: it says so, keeps the words written here, and trying again is on the newer version', async () => {
  let fail = true
  const p = await open({ answers: { edit: ({ text, revision }) => (fail ? conflict() : { line: { ...A, revision: revision + 1, text }, here: false }) } })
  p.server.page = () => ({ matter: true, lines: [{ ...A, revision: 5, text: '别处改的' }] })
  p.write('a1.md', '我改的').blur(); await tick()
  assert.equal(p.line('a1.md').querySelector('textarea').value, '我改的')
  assert.match(p.line('a1.md').querySelector('[role=alert]').textContent, /没有改成/)
  fail = false
  p.button('a1.md', '重试').click(); await tick()
  assert.equal(p.calls.at(-1)[1].revision, 5)
  assert.equal(p.line('a1.md').querySelector('.kept-note'), null)
  p.close()
})

// 个人笔记里写进了本案的人和事：不移走，先问；默认（有焦点、回车按到的）是留在个人笔记，Esc、×、点别处也都是留下
const askingEdit = { edit: ({ text }) => ({ line: { ...B, revision: 5, text }, here: false, askMove: true }), move: (d) => ({ line: { ...B, space: 'project', revision: 1, text: '给青砚的函用“贵公司”' }, here: false }) }
const ask = (p) => p.line('b1.md').querySelector('[data-kept-ask]')
const moves = (p) => p.calls.filter((c) => c[0] === 'move')

test('a personal line that now names this matter stays personal and asks; the default, focused button keeps it', async () => {
  const p = await open({ answers: askingEdit })
  const t = p.write('b1.md', '给青砚的函用“贵公司”')
  t.dispatchEvent(new window.KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true })); await tick()
  assert.deepEqual(p.order(), ['本案', A.text, '所有案件', '给青砚的函用“贵公司”', OLD.text], 'still with the personal lines')
  assert.equal(ask(p).getAttribute('role'), 'alertdialog')
  assert.match(ask(p).textContent, /移到项目笔记后，项目成员都能看到/)
  const stay = document.activeElement
  assert.equal(stay.textContent.trim(), zhChat.keptStayPersonal, 'Enter lands on 留在个人笔记')
  stay.click(); await tick() // 回车按的就是有焦点的这个
  assert.equal(ask(p), null)
  assert.deepEqual(moves(p), [])
  assert.equal(p.order()[3], '给青砚的函用“贵公司”')
  p.close()
})

test('Escape, the close button and clicking elsewhere all keep it personal', async () => {
  for (const close of [
    (p) => ask(p).dispatchEvent(new window.KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true })),
    (p) => p.button('b1.md', '×').click(),
    (p) => p.line('a1.md').querySelector('textarea').dispatchEvent(new window.Event('pointerdown', { bubbles: true })),
  ]) {
    const p = await open({ answers: askingEdit })
    p.write('b1.md', '给青砚的函用“贵公司”').blur(); await tick()
    assert.ok(ask(p))
    close(p); await tick()
    assert.equal(ask(p), null)
    assert.deepEqual(moves(p), [])
    assert.deepEqual(p.order(), ['本案', A.text, '所有案件', '给青砚的函用“贵公司”', OLD.text])
    p.close()
  }
})

test('changed again so it no longer names this matter: the question goes away', async () => {
  let names = true
  const p = await open({ answers: { ...askingEdit, edit: ({ text, revision }) => ({ line: { ...B, revision: revision + 1, text }, here: false, askMove: names }) } })
  p.write('b1.md', '给青砚的函用“贵公司”').blur(); await tick()
  assert.ok(ask(p))
  names = false
  p.write('b1.md', '给客户的函用“贵公司”').blur(); await tick()
  assert.equal(ask(p), null, 'no stale question for a line that no longer names the matter')
  assert.deepEqual(moves(p), [])
  assert.deepEqual(p.order(), ['本案', A.text, '所有案件', '给客户的函用“贵公司”', OLD.text])
  p.close()
})

test('only when the lawyer chooses 移到项目笔记 does it move to this matter', async () => {
  const p = await open({ answers: askingEdit })
  p.write('b1.md', '给青砚的函用“贵公司”').blur(); await tick()
  p.button('b1.md', zhChat.keptMoveToProject).click(); await tick()
  assert.deepEqual(moves(p).map((c) => [c[1].space, c[1].to, c[1].revision]), [['user', 'project', 5]])
  assert.deepEqual(p.order(), ['本案', '给青砚的函用“贵公司”', A.text, '所有案件', OLD.text])
  p.close()
})

test('deleted: Undo stands in its place and brings it back with its date', async () => {
  const p = await open({ answers: { delete: { revision: 5 }, restore: { ...B, revision: 6 } } })
  p.button('b1.md', '删除').click(); await tick()
  assert.deepEqual(p.order(), ['本案', A.text, '所有案件', OLD.text])
  assert.equal(p.line('b1.md').textContent.replace(/\s+/g, ''), '已删除撤销')
  assert.equal(document.activeElement, p.button('b1.md', '撤销'))
  p.button('b1.md', '撤销').click(); await tick()
  assert.deepEqual(p.calls.at(-1), ['restore', { projectId: 7, space: 'user', path: B.path, revision: 5, date: B.date }])
  assert.deepEqual(p.order(), ['本案', A.text, '所有案件', B.text, OLD.text])
  p.close()
})

test('moved to the other group by its date, the same element, the cursor stays on its button', async () => {
  const p = await open({ answers: { move: { line: { ...A, space: 'user', revision: 1 }, here: false } } })
  const element = p.line('a1.md')
  p.button('a1.md', '用在所有案件').click(); await tick()
  assert.equal(p.calls.at(-1)[1].to, 'user')
  assert.deepEqual(p.order(), ['所有案件', B.text, A.text, OLD.text], 'an empty group has no title')
  assert.equal(p.line('a1.md'), element, 'it travels, it is not drawn anew')
  assert.equal(document.activeElement, p.button('a1.md', '只用在本案'))
  p.close()
})

test('about this matter: it stays and says why; not looked at: it stays and can be tried again', async () => {
  let answer = new Error('no answer')
  const p = await open({ answers: { move: () => answer } })
  p.button('a1.md', '用在所有案件').click(); await tick()
  assert.match(p.line('a1.md').querySelector('[role=alert]').textContent, /没有改成/)
  answer = { line: A, here: true }
  p.button('a1.md', '重试').click(); await tick()
  assert.equal(p.line('a1.md').querySelector('[role=status]').textContent.trim(), zhChat.keptStays)
  assert.deepEqual(p.order().slice(0, 2), ['本案', A.text])
  p.close()
})

test('already there among all matters: one line is left', async () => {
  const p = await open({ answers: { move: { line: B, here: false } } })
  p.button('a1.md', '用在所有案件').click(); await tick()
  assert.deepEqual(p.order(), ['所有案件', B.text, OLD.text])
  p.close()
})

test('words changed and a button pressed straight away: one after the other, on the new version; twice pressed is once', async () => {
  let finish
  const p = await open({ answers: { edit: ({ text }) => new Promise((r) => { finish = () => r({ line: { ...A, revision: 2, text }, here: false }) }), delete: { revision: 3 } } })
  p.write('a1.md', '新的字').blur()
  const remove = p.button('a1.md', '删除'); remove.click(); remove.click(); await tick()
  assert.equal(p.calls.at(-1)[0], 'edit')
  finish(); await tick()
  assert.deepEqual(p.calls.slice(-2).map((c) => [c[0], c[1].revision]), [['edit', 1], ['delete', 2]])
  p.close()
})

test('View: all new lines are shown and marked, also when the page is already open behind the notes', async () => {
  const p = await open({ wanted: [{ space: 'user', path: OLD.path, revision: 1 }, { space: 'user', path: B.path, revision: 4 }] })
  assert.deepEqual([...p.host.querySelectorAll('.is-new textarea')].map((e) => e.value), [B.text, OLD.text])
  assert.equal(scrolled.length, 1)
  assert.equal(p.memoryToOpen.value, null)
  p.host.querySelector('[data-kept-notes]').click(); await tick()
  assert.equal(p.host.querySelector('[data-browser]').textContent, 'notes', 'the lines are not listed twice')
  assert.equal(p.host.querySelector('h2').textContent, '较长的笔记')
  p.memoryToOpen.value = [{ space: 'project', path: A.path, revision: 1 }]; await tick()
  assert.equal(p.host.querySelector('.is-new textarea').value, A.text)
  p.close()
})

test('only clicked into and left: nothing is written, also when the line has two rows', async () => {
  const p = await open({ lines: [{ ...A, text: '第一行\n第二行' }], answers: { edit: { line: A, here: false } } })
  const t = p.line('a1.md').querySelector('textarea'); t.focus(); t.blur(); await tick()
  assert.equal(p.calls.length, 1)
  p.close()
})

test('changed elsewhere: only clicking into it and leaving does not write over that version; writing on does', async () => {
  const p = await open({ answers: { edit: conflict() } })
  p.server.page = () => ({ matter: true, lines: [{ ...A, revision: 5, text: '别处改的' }] })
  p.write('a1.md', '我改的').blur(); await tick()
  const t = p.line('a1.md').querySelector('textarea'), before = p.calls.length
  t.focus(); t.blur(); await tick()
  assert.equal(p.calls.length, before)
  assert.equal(t.value, '我改的')
  p.write('a1.md', '我改的，再写').blur(); await tick()
  assert.equal(p.calls.filter((c) => c[0] === 'edit').at(-1)[1].text, '我改的，再写')
  p.close()
})

test('deleted elsewhere while being changed: the words written here stay and it says so', async () => {
  const p = await open({ answers: { edit: conflict() } })
  p.server.page = () => ({ matter: true, lines: [B] })
  p.write('a1.md', '我改了很长一句').blur(); await tick()
  assert.equal(p.line('a1.md').querySelector('textarea').value, '我改了很长一句')
  assert.match(p.line('a1.md').querySelector('[role=alert]').textContent, /没有改成/)
  p.write('a1.md', '').blur(); await tick()
  assert.equal(p.line('a1.md'), null)
  p.close()
})

test('the cursor is not taken from where the lawyer went on writing; after Undo it is back on the line', async () => {
  let finish
  const p = await open({ answers: { move: () => new Promise((r) => { finish = () => r({ line: { ...A, space: 'user' }, here: false }) }), delete: { revision: 5 }, restore: { ...B, revision: 6 } } })
  p.button('b1.md', '删除').click(); await tick()
  p.button('b1.md', '撤销').click(); await tick()
  assert.equal(document.activeElement, p.line('b1.md').querySelector('textarea'))
  p.button('a1.md', '用在所有案件').click(); await tick()
  const chat = document.body.appendChild(document.createElement('input')); chat.focus()
  finish(); await tick()
  assert.equal(document.activeElement, chat)
  chat.remove(); p.close()
})

test('loaded again by View: a line waiting for Undo and words not saved yet are still there', async () => {
  let rows = [A, B, OLD]
  const p = await open({ page: () => ({ matter: true, lines: structuredClone(rows) }), answers: { delete: { revision: 5 } } })
  p.button('b1.md', '删除').click(); await tick()
  p.write('c1.md', '写到一半')
  rows = [A, OLD]
  p.memoryToOpen.value = [{ space: 'project', path: A.path }]; await tick()
  assert.ok(p.button('b1.md', '撤销'))
  assert.equal(p.line('c1.md').querySelector('textarea').value, '写到一半')
  rows = [A, { ...B, revision: 6 }, OLD] // 别处已经找回来了
  p.memoryToOpen.value = [{ space: 'project', path: A.path }]; await tick()
  assert.equal(p.button('b1.md', '撤销'), undefined)
  assert.equal(p.host.querySelectorAll('[data-kept$="b1.md"]').length, 1)
  p.close()
})

test('read aloud: each button says which line it is for', async () => {
  const p = await open()
  assert.equal(p.button('a1.md', '删除').getAttribute('aria-label'), '删除 ' + A.text)
  assert.equal(p.button('a1.md', '用在所有案件').getAttribute('aria-label'), '用在所有案件 ' + A.text)
  assert.equal(p.line('a1.md').querySelector('textarea').getAttribute('aria-label'), 'AI 记住的')
  p.close()
})

test('a reader of the matter sees the lines without buttons', async () => {
  const p = await open({ lines: [{ ...A, writable: false }] })
  assert.equal(p.line('a1.md').querySelectorAll('button').length, 0)
  assert.equal(p.line('a1.md').querySelector('textarea').readOnly, true)
  p.close()
})

test('without this page (web version) the notes are there as before; not loaded: try again', async () => {
  const web = await open({ page: () => { throw Object.assign(new Error('no'), { status: 404 }) } })
  assert.equal(web.host.querySelector('[data-browser]').textContent, 'everything')
  assert.equal(web.button(null, '返回'), undefined)
  web.close()
  const p = await open({ page: () => { throw new Error('offline') } })
  p.server.page = () => ({ matter: true, lines: [A] })
  p.button(null, '重试').click(); await tick()
  assert.deepEqual(p.order(), ['本案', A.text])
  p.close()
})

test('settings show this page under Memory; the longer notes stay reachable from it', () => {
  assert.match(read('components/admin/AdminPane.vue'), /activeNav === 'memory'[^]{0,120}<KeptMemory :project-id="projectId" :scope="initialService === 'project' \? 'project' : ''" \/>/)
  assert.match(read('components/ChatInterface.vue'), /const viewKept = \(saved\) => \{ memoryToOpen\.value = saved;/)
  assert.match(read('components/AgentMessage/KeepAsk.vue'), /\$emit\('view', ask\.saved\)/)
  assert.match(read('components/MemoryBrowser.vue'), /this\.hideKept \? files\.filter\(\(file\) => !file\.path\.startsWith\('kept\/'\)\)/)
})

// dev-board#2801：「不让 AI 看」之后的「查看并清理」要直接到本项目的记忆，不能停在一句句的那一页
test('coming to clear what the AI noted about the matter opens that part directly; each click does; a kept sentence still wins', async () => {
  const p = await open({ scope: 'project' })
  const browser = () => p.host.querySelector('[data-browser]')
  assert.equal(browser()?.dataset.scope, 'project')
  p.button(null, zhShell.back).click(); await tick()
  assert.equal(browser(), null)
  assert.equal(p.order()[0], '本案')
  await p.goTo(''); assert.equal(browser(), null)
  await p.goTo('project'); assert.equal(browser()?.dataset.scope, 'project')
  p.memoryToOpen.value = [{ space: 'project', path: A.path, revision: 1 }]; await tick()
  assert.equal(browser(), null)
  p.close()
  const kept = await open({ scope: 'project', wanted: [{ space: 'project', path: A.path, revision: 1 }] })
  assert.equal(kept.host.querySelector('[data-browser]'), null)
  assert.ok(kept.line('a1.md'))
  kept.close()
})

// 切案：句子是哪个案件的，动作就发给哪个案件；做完的结果不画到新案件里
const C = { space: 'project', path: 'kept/z8.md', revision: 1, text: '八号案件的句子', date: '2025-11-05T10:20:00', writable: true }
const pages = (all = [B, OLD]) => (id) => ({ matter: true, lines: structuredClone([id === 7 ? A : C, ...all]) })
const later = () => { const waiting = []; return { answer: (value) => (data) => new Promise((r) => waiting.push(() => r(typeof value === 'function' ? value(data) : value))), next: () => waiting.shift()() } }
const sent = (p) => p.calls.filter((c) => c[0] !== 'list').map(([action, d]) => [action, d.projectId, d.space, d.path, d.revision])

test('switched while a delete waits for an edit: both go to the first matter, the other matter looks as it was', async () => {
  const q = later()
  const p = await open({ page: pages(), answers: { edit: q.answer(({ text }) => ({ line: { ...A, revision: 2, text }, here: false })), delete: { revision: 3 } } })
  p.write('a1.md', '七号案件改的').blur(); p.button('a1.md', '删除').click(); await tick()
  await p.switchTo(8)
  q.next(); await tick()
  assert.deepEqual(sent(p), [['edit', 7, 'project', A.path, 1], ['delete', 7, 'project', A.path, 2]])
  assert.deepEqual(p.order(), ['本案', C.text, '所有案件', B.text, OLD.text])
  assert.equal(p.line('a1.md'), null)
  p.close()
})

test('switched while a move waits: it leaves the first matter and shows once among all matters', async () => {
  const q = later()
  let all = [B, OLD]
  const p = await open({ page: (id) => pages(all)(id), answers: {
    edit: q.answer(({ text }) => ({ line: { ...A, revision: 2, text }, here: false })),
    move: () => { const line = { ...A, space: 'user', revision: 1, text: '改过的' }; all = [B, line, OLD]; return { line, here: false } },
  } })
  p.write('a1.md', '改过的').blur(); p.button('a1.md', '用在所有案件').click(); await tick()
  await p.switchTo(8)
  q.next(); await tick()
  assert.deepEqual(sent(p).at(-1), ['move', 7, 'project', A.path, 2])
  assert.deepEqual(p.order(), ['本案', C.text, '所有案件', B.text, '改过的', OLD.text])
  p.close()
})

test('a line for all matters put into the first matter after switching is not drawn into the other one', async () => {
  const q = later()
  let all = [B, OLD]
  const p = await open({ page: (id) => pages(all)(id), answers: { move: q.answer(() => { all = [OLD]; return { line: { ...B, space: 'project', revision: 1 }, here: false } }) } })
  p.button('b1.md', '只用在本案').click(); await tick()
  await p.switchTo(8)
  q.next(); await tick()
  assert.deepEqual(sent(p), [['move', 7, 'user', B.path, 4]])
  assert.deepEqual(p.order(), ['本案', C.text, '所有案件', OLD.text])
  p.close()
})

test('an edit that turns out to be about the first matter does not land in the other one, and a delete pressed there does not reach either', async () => {
  const q = later()
  let all = [B, OLD]
  const p = await open({ page: (id) => pages(all)(id), answers: { edit: q.answer(({ text }) => { all = [OLD]; return { line: { ...B, space: 'project', revision: 1, text }, here: true } }), delete: { revision: 9 } } })
  p.write('b1.md', '给青砚的函用“贵公司”').blur(); await tick()
  await p.switchTo(8)
  p.button('b1.md', '删除').click(); await tick()
  q.next(); await tick()
  assert.deepEqual(sent(p), [['edit', 7, 'user', B.path, 4]])
  assert.deepEqual(p.order(), ['本案', C.text, '所有案件', OLD.text])
  p.close()
})

test('Undo waiting when the matter is switched goes to the first matter; coming back shows the line once', async () => {
  const q = later()
  let there = [A]
  const p = await open({ page: (id) => ({ matter: true, lines: structuredClone(id === 7 ? [...there, OLD] : [C, OLD]) }), answers: {
    delete: () => { there = []; return { revision: 2 } }, restore: q.answer(() => { there = [{ ...A, revision: 3 }]; return there[0] }),
  } })
  p.button('a1.md', '删除').click(); await tick()
  p.button('a1.md', '撤销').click(); await tick()
  await p.switchTo(8); await p.switchTo(7)
  q.next(); await tick()
  assert.deepEqual(sent(p).at(-1), ['restore', 7, 'project', A.path, 2])
  assert.deepEqual(p.order(), ['本案', A.text, '所有案件', OLD.text])
  assert.equal(p.host.querySelectorAll('[data-kept$="a1.md"]').length, 1)
  p.close()
})

test('changed elsewhere and switched meanwhile: read again and tried again in the first matter', async () => {
  const q = later()
  let fail = true
  const p = await open({ page: (id) => pages([fail ? { ...B, revision: 6 } : { ...B, revision: 7, text: '七号案件写的' }, OLD])(id), answers: { edit: q.answer(({ text }) => (fail ? conflict() : { line: { ...B, revision: 7, text }, here: false })) } })
  p.write('b1.md', '七号案件写的').blur(); await tick()
  await p.switchTo(8)
  const before = p.calls.length
  q.next(); await tick()
  assert.deepEqual(p.calls.slice(before), [['list', 7]])
  assert.equal(p.line('b1.md').querySelector('textarea').value, '七号案件写的')
  fail = false
  p.button('b1.md', '重试').click(); await tick()
  assert.deepEqual(sent(p).at(-1), ['edit', 7, 'user', B.path, 6])
  q.next(); await tick()
  assert.deepEqual(p.order(), ['本案', C.text, '所有案件', '七号案件写的', OLD.text])
  p.close()
})

test('the other matter is still loading: a button on a line still on the page goes to the matter that line is from', async () => {
  let arrive
  const p = await open({ page: (id) => (id === 7 ? pages()(7) : new Promise((r) => { arrive = () => r(pages()(8)) })), answers: { delete: { revision: 2 }, edit: ({ text, space }) => ({ line: { ...(space === 'user' ? B : A), revision: 5, text }, here: false }) } })
  await p.switchTo(8)
  p.write('b1.md', '切过来之前的字').blur(); await tick()
  p.button('a1.md', '删除').click(); await tick()
  assert.deepEqual(sent(p).map((c) => [c[0], c[1]]), [['edit', 7], ['delete', 7]])
  arrive(); await tick()
  assert.equal(p.line('a1.md'), null)
  assert.equal(p.order()[1], C.text)
  p.close()
})

test('words written in the first matter and left in the other are checked against the first; new ones against the other', async () => {
  const p = await open({ page: pages(), answers: { edit: ({ text }) => ({ line: { ...B, revision: 5, text }, here: false }) } })
  const t = p.write('b1.md', '在七号案件写的')
  await p.switchTo(8)
  t.blur(); await tick()
  assert.equal(sent(p).at(-1)[1], 7)
  p.write('b1.md', '在八号案件写的').blur(); await tick()
  assert.equal(sent(p).at(-1)[1], 8)
  p.close()
})
