// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// QA N8 / honesty-mt-3: the answer the user reads never shows internal tool codes.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'

const source = readFileSync(new URL('../../src/utils/toolDisplayNames.js', import.meta.url), 'utf8')
  .replace(/^import .*$/gm, '').replace(/export function /g, 'function ')
function load(english) {
  const realm = vm.createContext({ isEnglish: () => english, t: key => 'T(' + key + ')' })
  vm.runInContext(source, realm)
  return realm
}
const zh = load(false)
const en = load(true)

test('known tool codes in the answer become their display names (bare, backticked, with call args)', () => {
  const out = zh.humanizeToolNames('我会在这两项有进展时用 `todo_write` 整表更新；已调用 task_update(taskId=5) 标记完成。')
  assert.ok(!/todo_write|task_update/.test(out), out)
  assert.ok(out.includes(zh.toolDisplayName('todo_write')) && out.includes(zh.toolDisplayName('task_update')), out)
  assert.ok(!out.includes('`'), 'the code span goes with the code: ' + out)
  assert.equal(en.humanizeToolNames('I could not run `task_list`.'), 'I could not run ' + en.toolDisplayName('task_list') + '.')
})

test('Charts reply shape (N8): litigation tool code is replaced', () => {
  const out = zh.humanizeToolNames('已按你的选择不出图，未调用 litigation_timeline_render。')
  assert.ok(!out.includes('litigation_timeline_render'), out)
})

test('unknown snake_case words, fenced code and plain text stay as they are', () => {
  assert.equal(zh.humanizeToolNames('字段 user_name 与 due_date 不变'), '字段 user_name 与 due_date 不变')
  const fenced = '示例：\n```python\ntodo_write(items)\n```\n完'
  assert.equal(zh.humanizeToolNames(fenced), fenced)
  assert.equal(zh.humanizeToolNames('没有下划线的回答'), '没有下划线的回答')
  assert.equal(zh.humanizeToolNames(''), '')
  assert.equal(zh.humanizeToolNames(null), null)
})

test('wiring: answer text, copied text and question cards go through the guard', () => {
  const bubble = readFileSync(new URL('../../src/components/AgentMessage/RootBubble.vue', import.meta.url), 'utf8')
  const card = readFileSync(new URL('../../src/components/AgentMessage/QuestionCard.vue', import.meta.url), 'utf8')
  assert.match(bubble, /:content="humanizeToolNames\(stripEmoji\(part\.text\)\)"/)
  assert.match(bubble, /answerPlainText\(humanizeToolNames\(legalReadableText\(/)
  assert.match(card, /<MarkdownPreview :content="humanizeToolNames\(text\)" \/>/)
})

test('Charts plugin panel: language comes from the caller, missing locale keys never reach the user', () => {
  // App language setting says Chinese, the plugin iframe's i18n says English: the caller's flag wins.
  assert.equal(zh.humanizeToolNames('Not calling litigation_render.', true), 'Not calling ' + en.toolDisplayName('litigation_render') + '.')
  assert.equal(en.humanizeToolNames('未调用 litigation_render。', false), '未调用 ' + zh.toolDisplayName('litigation_render') + '。')
  // Business-plugin bundles ship only some locale namespaces; vue-i18n then returns the key itself.
  const plugin = vm.createContext({ isEnglish: () => true, t: key => key })
  vm.runInContext(source, plugin)
  const out = plugin.humanizeToolNames('Used `deadline_compute` first.')
  assert.ok(!out.includes('editor.officeToolNames') && !out.includes('deadline_compute'), out)
})

test('wiring: Charts panel model text goes through the guard with the panel locale', () => {
  const panel = readFileSync(new URL('../../src/components/LitigationVisualPanel.vue', import.meta.url), 'utf8')
  assert.match(panel, /humanizeToolNames\(text, !String\(this\.\$i18n\?\.locale \|\| ''\)\.startsWith\('zh'\)\)/)
  for (const shown of ['humanized(generation.message)', 'humanized(generation.question.text)', 'humanized(option)',
    'humanized(generation.question.descriptions[index])', 'humanized(latestReply)', 'humanized(message.content)']) {
    assert.ok(panel.includes(shown), shown)
  }
  // The answer sent back is the original option text, not the display text.
  assert.match(panel, /selectAnswer\(option\)/)
})
