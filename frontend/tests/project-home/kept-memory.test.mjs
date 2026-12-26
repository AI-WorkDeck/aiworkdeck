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

async function open({ lines = [A, B, OLD], matter = true, answers = {}, wanted = null, page } = {}) {
  const calls = []
  scrolled = []
  const server = { page: page || (() => ({ matter, lines: structuredClone(lines) })) }
  const memoryToOpen = Vue.ref(wanted)
  const { descriptor } = parse(read('components/KeptMemory.vue'))
  const compiled = compileScript(descriptor, { id: 'kept', inlineTemplate: true }).content
  const source = compiled.replace(/^import \{([^}]*)\} from ['"]vue['"]$/gm, (_, n) => `const {${n.replace(/ as /g, ': ')}} = Vue`)
    .replace(/^import .*$/gm, '').replace('export default', 'return')
  const scope = {
    Vue, memoryToOpen, formatDay,
    getKeptLines: async (projectId) => { calls.push(['list', projectId]); return server.page() },
    changeKeptLine: async (action, data) => { calls.push([action, data]); const a = answers[action]; const v = typeof a === 'function' ? await a(data) : a; if (v instanceof Error) throw v; return v },
    MemoryBrowser: { props: ['hideKept', 'projectId'], template: '<div data-browser>{{ hideKept ? "notes" : "everything" }}</div>' },
    SettingsSection: { props: ['title'], template: '<section><h2>{{ title }}</h2><slot name="actions" /><slot /></section>' },
  }
  const component = new Function(...Object.keys(scope), source)(...Object.values(scope))
  const host = document.body.appendChild(document.createElement('div'))
  const app = Vue.createApp(component, { projectId: 7 })
  app.config.globalProperties.$t = (key) => { const [ns, k] = key.split('.'); return ({ chat: zhChat, shell: zhShell })[ns][k] }
  app.mount(host)
  await tick()
  const line = (path) => host.querySelector(`[data-kept$="${path}"]`)
  const button = (path, words) => [...(path ? line(path) : host).querySelectorAll('button')].find((b) => b.textContent.trim() === words)
  const write = (path, text) => { const t = line(path).querySelector('textarea'); t.focus(); t.value = text; t.dispatchEvent(new window.Event('input')); return t }
  return { host, calls, server, memoryToOpen, line, button, write, order: () => [...host.querySelectorAll('.kept-group, textarea')].map((e) => e.value ?? e.textContent), close: () => { app.unmount(); host.remove() } }
}
const conflict = () => Object.assign(new Error('changed'), { status: 409 })

test('two groups, one sentence each with its date; no file names, versions or Markdown', async () => {
  const p = await open()
  assert.deepEqual(p.order(), ['本案', A.text, '所有案件', B.text, OLD.text])
  assert.equal(p.line('a1.md').querySelector('.kept-date').textContent, formatDay(A.date))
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
  assert.equal(p.line('a1.md').querySelector('.kept-date').textContent, formatDay('2025-12-25T08:00:00'))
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

test('a change to a line for all matters that is about this one: it comes here and says why', async () => {
  const p = await open({ answers: { edit: ({ text }) => ({ line: { ...B, space: 'project', revision: 1, text }, here: true }) } })
  p.write('b1.md', '给青砚的函用“贵公司”').blur(); await tick()
  assert.deepEqual(p.order(), ['本案', '给青砚的函用“贵公司”', A.text, '所有案件', OLD.text])
  assert.equal(p.line('b1.md').querySelector('.kept-note').textContent.trim(), zhChat.keptStays)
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
  assert.match(read('components/admin/AdminPane.vue'), /activeNav === 'memory'[^]{0,120}<KeptMemory :project-id="projectId" \/>/)
  assert.match(read('components/ChatInterface.vue'), /const viewKept = \(saved\) => \{ memoryToOpen\.value = saved;/)
  assert.match(read('components/AgentMessage/KeepAsk.vue'), /\$emit\('view', ask\.saved\)/)
  assert.match(read('components/MemoryBrowser.vue'), /this\.hideKept \? files\.filter\(\(file\) => !file\.path\.startsWith\('kept\/'\)\)/)
})
