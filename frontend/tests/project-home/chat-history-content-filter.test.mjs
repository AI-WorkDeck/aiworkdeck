// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// patrol 20261202-0450: "Filter by title or content…" matched only the title and a 60-char preview.
// The content part now comes from GET /api/ai/conversations/search; these tests run the real
// computed + watcher bodies from project-overview.vue against a fake component.
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const src = fs.readFileSync(path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../src/pages/project-overview/project-overview.vue'), 'utf8')

function method(name) {
  const start = src.search(new RegExp(`\\n    ${name}\\(([a-z]*)\\) \\{\\n`))
  assert.ok(start >= 0, `${name} not found`)
  const header = src.slice(start).match(new RegExp(`${name}\\(([a-z]*)\\) \\{`))
  const end = src.indexOf('\n    },', start)
  return { arg: header[1], body: src.slice(start + 1 + header[0].length + 4, end) }
}

function bind(name, deps = {}) {
  const { arg, body } = method(name)
  const names = Object.keys(deps)
  return new Function(...names, `return async function (${arg}) {${body}\n}`)(...names.map(n => deps[n]))
}

const list = [
  { id: 'conv-a', title: 'Formal Chinese Legal Paragraph Rewrite', lastMessage: 'lihua …' },
  { id: 'conv-b', title: 'PDF Contract Email and Date Extraction', lastMessage: '' },
]

function filtered(vm) {
  const { body } = method('filteredChatHistoryList')
  return new Function(body).call(vm)
}

test('a conversation matched only in its content is listed', () => {
  const vm = { chatHistoryList: list, historyFilter: '系由', historyContentMatches: { ids: new Set(['conv-a']) } }
  assert.deepEqual(filtered(vm).map(c => c.id), ['conv-a'])
  vm.historyContentMatches = null // search not back yet / failed: title + preview only
  assert.deepEqual(filtered(vm).map(c => c.id), [])
  vm.historyFilter = 'rewrite'
  assert.deepEqual(filtered(vm).map(c => c.id), ['conv-a'])
})

test('typing searches once after a pause and ignores a stale reply', async () => {
  const calls = []
  let resolveFirst
  const searchAiConversations = (projectId, q) => {
    calls.push(q)
    return q === '系' ? new Promise(r => { resolveFirst = r }) : Promise.resolve(['conv-b'])
  }
  const watcher = bind('historyFilter', { searchAiConversations })
  const vm = { projectId: 1, historyFilter: '', historyContentMatches: { ids: new Set(['old']) } }
  const run = v => { vm.historyFilter = v; return watcher.call(vm, v) }

  await run('系')
  assert.equal(vm.historyContentMatches, null, 'previous keyword matches are dropped at once')
  await new Promise(r => setTimeout(r, 300))
  assert.deepEqual(calls, ['系'])
  await run('系由')
  await new Promise(r => setTimeout(r, 300))
  resolveFirst(['conv-a']) // the older request answers last
  await new Promise(r => setTimeout(r, 0))
  assert.deepEqual(calls, ['系', '系由'])
  assert.deepEqual([...vm.historyContentMatches.ids], ['conv-b'])

  await run('  ')
  await new Promise(r => setTimeout(r, 300))
  assert.equal(vm.historyContentMatches, null)
  assert.equal(calls.length, 2, 'blank filter does not search')
})
