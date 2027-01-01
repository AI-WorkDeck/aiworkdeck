// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Framing-call pre-call brief (#2069, 1.0.11): runs web/framing.js against a minimal DOM.
// - a brief in flight survives the desk's 30-second redraw: progress shown, no second paid request, result rendered
// - catalogue ids in the brief read as document names (EN/ZH); unknown ids are dropped, never shown raw
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'

const SRC = readFileSync(process.env.FRAMING_JS || new URL('../web/framing.js', import.meta.url), 'utf8')

// ---- minimal DOM: elements, simple selectors (tag, .class, [attr], [attr="v"]) ----
class El {
  constructor(tag) { this.tagName = tag.toUpperCase(); this.children = []; this.attrs = {}; this.dataset = {}; this.listeners = {}; this._text = ''; this.disabled = false; this.value = ''
    const el = this; this.classList = { toggle(c, on) { const s = new Set((el.attrs.class || '').split(/\s+/).filter(Boolean)); on ? s.add(c) : s.delete(c); el.attrs.class = [...s].join(' ') } } }
  append(...c) { for (const x of c) if (x != null && x !== false) this.children.push(typeof x === 'string' ? Object.assign(new El('#text'), { _text: x }) : x) }
  replaceChildren(...c) { this.children = []; this._text = ''; this.append(...c) }
  set textContent(v) { this.children = []; this._text = String(v) }
  get textContent() { return this._text + this.children.map((c) => c.textContent).join('') }
  set innerHTML(v) { this.children = []; this._text = String(v) }
  get innerHTML() { return this._text }
  all() { return this.children.flatMap((c) => [c, ...c.all()]) }
  matches(sel) {
    const m = sel.match(/^([a-z]*)((?:\.[\w-]+)*)((?:\[[\w-]+(?:="[^"]*")?\])*)$/)
    if (!m) throw new Error('selector ' + sel)
    if (m[1] && this.tagName !== m[1].toUpperCase()) return false
    for (const c of m[2].split('.').filter(Boolean)) if (!(this.attrs.class || '').split(/\s+/).includes(c)) return false
    for (const [, k, v] of m[3].matchAll(/\[([\w-]+)(?:="([^"]*)")?\]/g)) if (!(k in this.attrs) || (v !== undefined && this.attrs[k] !== v)) return false
    return true
  }
  querySelectorAll(sel) { return this.all().filter((e) => e.matches(sel)) }
  querySelector(sel) { return this.querySelectorAll(sel)[0] || null }
  click() { return this.listeners.click && this.listeners.click() }
}
function h(tag, attrs, ...kids) {
  const e = new El(tag)
  for (const [k, v] of Object.entries(attrs || {})) {
    if (k === 'on') Object.assign(e.listeners, v)
    else if (['disabled', 'checked', 'value'].includes(k)) e[k] = v
    else if (v != null) { e.attrs[k] = String(v); if (k.startsWith('data-')) e.dataset[k.slice(5).replace(/-(\w)/g, (_, c) => c.toUpperCase())] = String(v) }
  }
  e.append(...kids.flat())
  return e
}

const CATALOG = [
  { id: 'delaware-coi', title: { en: 'Certificate of Incorporation (Delaware)', zh: '特拉华州公司注册证书' } },
  { id: 'founder-stock-purchase', title: { en: 'Founder Stock Purchase Agreement', zh: '创始人股票购买协议' } },
]
const MATTER = { id: 'm1', facts: {}, consult: { kind: 'framing', status: 'requested', name: 'Ada', topic: 'Incorporate in Delaware', slots: [] } }

function desk(lang = 'en') {
  const nodes = { 'fr-list': new El('div'), 'fr-detail': new El('div') }
  const calls = []
  let pending = []
  const ctx = {
    console,
    document: { getElementById: (id) => nodes[id], documentElement: { lang } },
    awd: { ai: { request: (prompt, opts) => { calls.push({ prompt, opts }); return new Promise((res, rej) => pending.push({ res, rej })) } } },
  }
  ctx.window = ctx
  vm.runInNewContext(SRC, ctx)
  const fails = []
  ctx.AIF_FRAMING.init({
    S: { office: 'sv', firm: true },
    call: async (op) => op === 'matters' ? { matters: [MATTER] } : op === 'matter' ? structuredClone(MATTER) : op === 'svConfig' ? { templates: CATALOG } : op === 'calendars' ? [] : {},
    t: (k) => k, h, toast() {}, fail: (e) => fails.push(e), setFramingCount() {}, openMatter() {},
    E: { pick: (x) => (x && typeof x === 'object' ? x[lang] || x.en : x), locale: () => lang },
  })
  const tick = () => new Promise((r) => setTimeout(r, 0))
  const detail = nodes['fr-detail']
  return {
    calls, fails, detail, tick,
    refresh: async () => { await ctx.AIF_FRAMING.refresh(); await tick() },
    btn: () => detail.querySelector('button[data-step="brief"]'),
    out: () => detail.querySelector('div.ai-out'),
    answer: async (text) => { pending.shift().res(text); await tick(); await tick() },
    fail: async (e) => { pending.shift().rej(e); await tick(); await tick() },
  }
}

test('a brief in flight survives the 30-second redraw: progress kept, no second paid request, result rendered', async () => {
  const d = desk()
  await d.refresh()
  assert.ok(d.btn(), 'brief button rendered')
  d.btn().click(); await d.tick()
  assert.equal(d.calls.length, 1, 'one AI request')
  assert.equal(d.calls[0].opts.purpose, 'aifirm-framing-brief')

  await d.refresh() // the desk redraws the detail while the brief is being prepared
  assert.equal(d.btn().disabled, true, 'redrawn button stays disabled while the brief is in flight')
  assert.equal(d.out().textContent, 'fr.thinking', 'redrawn section shows the progress')
  d.btn().click(); d.btn().listeners.click(); await d.tick()
  assert.equal(d.calls.length, 1, 'never a duplicate paid request while one is in flight')

  await d.answer('**Situation:** Delaware C-corp.')
  assert.match(d.out().innerHTML, /<b>Situation:<\/b> Delaware C-corp\./, 'result lands in the section on screen')
  assert.equal(d.btn().disabled, false)
  assert.equal(d.btn().textContent, 'fr.briefAgain')

  await d.refresh()
  assert.match(d.out().innerHTML, /Delaware C-corp/, 'brief kept after another redraw, no re-select needed')
  d.btn().click(); await d.tick()
  assert.equal(d.calls.length, 2, 'prepare again after it finished is allowed')
})

test('a failed brief re-enables the button, keeps no progress text and reports the error once', async () => {
  const d = desk()
  await d.refresh()
  d.btn().click(); await d.tick()
  await d.refresh()
  await d.fail(new Error('quota'))
  assert.equal(d.fails.length, 1)
  assert.equal(d.btn().disabled, false)
  assert.equal(d.out().textContent, '')
  assert.equal(d.btn().textContent, 'fr.brief')
})

test('likely documents read as catalogue names (EN and ZH); unknown ids are dropped, never shown raw', async () => {
  for (const [lang, coi, fsp] of [['en', 'Certificate of Incorporation (Delaware)', 'Founder Stock Purchase Agreement'], ['zh', '特拉华州公司注册证书', '创始人股票购买协议']]) {
    const d = desk(lang)
    await d.refresh()
    d.btn().click(); await d.tick()
    assert.match(d.calls[0].prompt, /\[\[delaware-coi\]\]: /, 'the catalogue is offered as [[id]] markers')
    await d.answer([
      '**Agenda:** a 20-minute pre-call check-in, follow-up items.',
      '',
      '**Likely documents:**',
      '- [[delaware-coi]]',
      '- [[made-up-doc]]',
      '- founder-stock-purchase: vesting for both founders',
      '- `delaware-coi` again',
      '- safe-note',
      '- `ip-assignment`: assigns prior code',
      'Start with delaware-coi, then [[nope]].',
    ].join('\n'))
    const html = d.out().innerHTML
    for (const raw of ['delaware-coi', 'founder-stock-purchase', 'made-up-doc', 'safe-note', 'ip-assignment', 'nope', '[[']) assert.ok(!html.includes(raw), `${lang}: no raw "${raw}" in ${html}`)
    assert.ok(html.includes('<li>' + coi + '</li>'), `${lang}: ${coi}`)
    assert.ok(html.includes('<li>' + fsp + ': vesting for both founders</li>'), `${lang}: ${fsp}`)
    assert.ok(html.includes(coi + ' again'), `${lang}: backticked id named`)
    assert.ok(html.includes('Start with ' + coi + ', then.'), `${lang}: inline ids named, unknown marker dropped`)
    assert.ok(html.includes('a 20-minute pre-call check-in, follow-up items.'), `${lang}: ordinary hyphenated words untouched`)
    assert.equal((html.match(/<li>/g) || []).length, 3, `${lang}: 3 documents are bullets, unknown-id items dropped: ${html}`)
    assert.ok(html.includes('<p><b>Likely documents:</b></p><ul>'), `${lang}: the heading stays a paragraph (#2157): ${html}`)
    assert.ok(html.includes('</ul><p>Start with '), `${lang}: the closing line after the list stays a paragraph: ${html}`)
  }
})

test('headings inside a list paragraph stay paragraphs, lists stay bullets (#2157)', async () => {
  for (const [lang, agenda, docs] of [['en', 'Agenda (20 minutes):', 'Likely documents:'], ['zh', '议程（20 分钟）：', '可能涉及的文件：']]) {
    const d = desk(lang)
    await d.refresh()
    d.btn().click(); await d.tick()
    await d.answer(['**' + agenda + '**', '1. Goals', '2. Cap table', '**' + docs + '**', '- Founder Stock Purchase Agreement', '* IP assignment'].join('\n'))
    const html = d.out().innerHTML
    assert.equal(html, '<p><b>' + agenda + '</b></p><ul><li>Goals</li><li>Cap table</li></ul><p><b>' + docs + '</b></p><ul><li>Founder Stock Purchase Agreement</li><li>IP assignment</li></ul>', `${lang}: ${html}`)
  }
})

// A call that may already be on the calendar is not added again by the 30-second refresh (dev-board#3198).
function calendarDesk(answers, store = { frCalendar: { project: 'p1', done: {} } }) {
  const nodes = { 'fr-list': new El('div'), 'fr-detail': new El('div') }
  const created = []
  const matter = { id: 'm1', facts: {}, consult: { kind: 'framing', status: 'scheduled', scheduledAt: '2027-01-05T10:00:00Z', name: 'Ada', slots: [] } }
  const ctx = {
    console, document: { getElementById: (id) => nodes[id], documentElement: { lang: 'en' } },
    awd: {
      storage: { get: async (k) => structuredClone(store[k]), set: async (k, v) => { store[k] = structuredClone(v) } },
      services: { request: async (service, op) => {
        if (op === 'projects') return [{ id: 'p1', name: 'Desk' }]
        created.push(op)
        const code = answers.shift()
        if (code) throw Object.assign(new Error('x'), { code })
        return { id: 't1' }
      } },
    },
  }
  ctx.window = ctx
  vm.runInNewContext(SRC, ctx)
  ctx.AIF_FRAMING.init({
    S: { office: 'sv', firm: true },
    call: async (op) => op === 'matters' ? { matters: [matter] } : op === 'matter' ? structuredClone(matter) : op === 'calendars' ? [] : {},
    t: (k) => k, h, toast() {}, fail() {}, setFramingCount() {}, openMatter() {},
    E: { pick: (x) => x, locale: () => 'en' },
  })
  const tick = () => new Promise((r) => setTimeout(r, 0))
  return { created, store, detail: nodes['fr-detail'], tick, refresh: async () => { await ctx.AIF_FRAMING.refresh(); await tick() } }
}
const pick = (d) => d.detail.querySelector('div.cal-pick')

test('a calendar entry that may have been made is not made again until the lawyer asks, even after reopening', async () => {
  const d = calendarDesk(['maybe_processed'])
  await d.refresh(); await d.refresh()
  assert.equal(d.created.length, 1)
  const again = calendarDesk([], d.store)
  await again.refresh()
  assert.equal(again.created.length, 0, 'the desk was reopened')
  assert.ok(pick(again).querySelector('div.awd-notice-warning'), 'the lawyer is told')
  const use = pick(again).querySelector('button'); await again.tick()
  pick(again).querySelector('select').value = 'p1'
  await use.click(); await again.tick()
  assert.equal(again.created.length, 1)
  await again.refresh()
  assert.equal(again.created.length, 1)
})

test('maintenance or a plain failure is tried again by the next refresh', async () => {
  for (const code of ['maintenance', 'invoke_failed']) {
    const d = calendarDesk([code])
    await d.refresh(); await d.refresh(); await d.refresh()
    assert.equal(d.created.length, 2, code)
  }
})

// The same through the page's own code: HTTP answer → error → the code the panel gets.
test('a 502 with an ordinary message, marked or not, makes one calendar entry', async () => {
  const src = (p) => readFileSync(new URL('../../../frontend/src/' + p, import.meta.url), 'utf8')
  const page = src('services/maintenance.js')
  const classify = new Function('t', page.slice(page.indexOf('const READ_ONLY_POST'), page.indexOf('\nfunction baseOf')) + '\nreturn maybeProcessedError')((k) => k)
  const stopCode = new Function('return (' + src('components/PluginPane.vue').match(/^const stopCode = (.*)$/m)[1] + ')')()
  for (const body of [{ code: 502, message: 'Bad Gateway' }, { code: 1, message: 'The server did not answer' }, { code: 502, reason: 'maybe_processed', message: 'x' }, '<html>502</html>']) {
    const err = classify('/api/calendar/tasks', 502, body, 'POST') || Object.assign(new Error('x'), { status: 502, data: body })
    const d = calendarDesk([stopCode(err) || 'invoke_failed'])
    await d.refresh(); await d.refresh(); await d.refresh()
    assert.equal(d.created.length, 1, JSON.stringify(body))
  }
})
