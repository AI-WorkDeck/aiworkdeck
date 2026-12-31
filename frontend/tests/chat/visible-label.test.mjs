// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3062：复制、导出 AI 回答时的可见标识「AI生成内容」——第一次先问，按回答带或不带。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const read = p => readFileSync(new URL('../../src/' + p, import.meta.url), 'utf8')
const source = read('utils/visibleLabel.js').replace(/^import .*$/gm, '').replace(/^export /gm, '')

function load(state, { confirm = false, saveFails = false } = {}) {
  const log = { dialogs: [], saved: [], toasts: [] }
  let current = state
  const api = new Function('t', 'getVisibleLabel', 'setVisibleLabelOff', 'showDialog', 'uni',
    `${source}\nreturn { visibleLabelFor, withVisibleLabel, requestNoLabel }`)(
    (k, p) => (p ? `${k}:${p.label}` : k),
    async () => { if (current instanceof Error) throw current; return { ...current } },
    async (off, version) => {
      log.saved.push([off, version])
      if (saveFails) throw new Error('409')
      current = { ...current, ask: false, off, label: !off }
      return current
    },
    async o => { log.dialogs.push(o); return { confirm, cancel: !confirm } },
    { showToast: o => log.toasts.push(o.title) })
  return { ...api, log, set: s => { current = s } }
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
