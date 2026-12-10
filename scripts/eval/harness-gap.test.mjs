// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { requiredToolsNotOffered } from './harness-gap.mjs'

const s = { expect: { mustUse: [['litigation_checkpoint']] } }
const call = (name, out) => `<process name="x"><tool_code>${name}({"map": {}})</tool_code></process><tool_output status="FAILURE">${out}</tool_output>`

test('a required tool that came back "Tool not found" is a harness gap', () => {
  const text = call('search_project_files', 'ok') + call('litigation_checkpoint', 'Tool not found or arguments invalid.\n\n[Harness 运行期自愈] …')
  assert.deepEqual(requiredToolsNotOffered(s, text), ['litigation_checkpoint'])
})
test('a required tool that ran (even with an error) is not', () => {
  assert.deepEqual(requiredToolsNotOffered(s, call('litigation_checkpoint', 'Error: map.parties is empty')), [])
})
test('an optional tool that is missing is not', () => {
  assert.deepEqual(requiredToolsNotOffered(s, call('list_tools', 'Tool not found or arguments invalid.')), [])
})
test('sentences without mustUse never report a gap', () => {
  assert.deepEqual(requiredToolsNotOffered({ expect: {} }, call('litigation_checkpoint', 'Tool not found or arguments invalid.')), [])
})
