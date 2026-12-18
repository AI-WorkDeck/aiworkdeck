// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Patrol 1205-0330: the composer mode (Ask / Plan / Agent) went back to Agent, the mode that edits files, after every
// reload or restart. The user's choice now persists like the model choice; switches the app makes on the user's
// behalf (local provider can only Ask, a workflow card needs Agent) do not overwrite it.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const chat = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
const ALL_MODES = [{ id: 'AGENT', icon: 'a', nameKey: 'chat.modeAgentName' }, { id: 'PLAN', icon: 'p', nameKey: 'p' }, { id: 'ASK', icon: 'q', nameKey: 'q' }]

function modeBlock(stored) {
  const start = chat.indexOf('    const MODE_STORAGE_KEY')
  const end = chat.indexOf('    const loadAiProvider')
  assert.ok(start > 0 && end > start, 'mode block found')
  const store = { ai_selected_mode: stored }
  const uni = { getStorageSync: k => store[k], setStorageSync: (k, v) => { store[k] = v } }
  const ref = v => ({ value: v }), computed = f => ({ get value() { return f() } })
  const body = chat.slice(start, end) + '\nreturn { currentModeId, selectMode, setModeById }'
  const availableModes = { value: ALL_MODES }
  const api = new Function('uni', 'ALL_MODES', 'ref', 'computed', 't', 'availableModes', body)(uni, ALL_MODES, ref, computed, k => k, availableModes)
  return { ...api, store }
}

test('a stored mode is restored on mount; nothing stored or garbage means Agent', () => {
  assert.equal(modeBlock('PLAN').currentModeId.value, 'PLAN')
  assert.equal(modeBlock(undefined).currentModeId.value, 'AGENT')
  assert.equal(modeBlock('DELETE_EVERYTHING').currentModeId.value, 'AGENT')
})

test('the user choosing a mode stores it; a switch made for the user does not', () => {
  const m = modeBlock('ASK')
  m.selectMode(ALL_MODES[1])
  assert.equal(m.store.ai_selected_mode, 'PLAN')
  m.selectMode(ALL_MODES[0], { persist: false })
  assert.equal(m.currentModeId.value, 'AGENT')
  assert.equal(m.store.ai_selected_mode, 'PLAN', 'forced switch leaves the stored choice alone')
  // 「⋯」菜单里的开关是用户自己选的，要存下来（dev-board#2460）
  m.setModeById('ASK')
  assert.equal(m.store.ai_selected_mode, 'ASK')
})

test('the local-provider fallback and the workflow card switch do not persist', () => {
  assert.match(chat, /selectMode\(ALL_MODES\.find\(m => m\.id === 'ASK'\), \{ persist: false \}\)/)
  assert.equal((chat.match(/if \(agentMode\) selectMode\(agentMode, \{ persist: false \}\)/g) || []).length, 1, 'one helper switches without persisting')
  assert.ok((chat.match(/switchToAgentForTask\(\)/g) || []).length >= 3, 'workflow card, home task and review task card all use it')
})
