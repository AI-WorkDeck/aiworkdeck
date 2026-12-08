// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// QA N11: Continue must not re-open the cut-off line. Same cases as the Java ContinuationSeamTest.
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { trimRestart, cutLine, seamKey } from '../../src/utils/continueSeam.js'

const { cases } = JSON.parse(fs.readFileSync(new URL('../../../backend/src/test/resources/continue-seam-cases.json', import.meta.url), 'utf8'))

for (const c of cases) {
  test(`seam: ${c.name}`, () => {
    assert.equal(trimRestart(c.cut, c.cont).text, c.out)
  })
  test(`seam, streamed one char at a time: ${c.name}`, () => {
    // the live bubble buffers while pending, then appends what trimRestart returns and stops checking
    let buf = ''
    let out = ''
    let open = true
    for (const ch of c.cont) {
      if (!open) { out += ch; continue }
      buf += ch
      const r = trimRestart(c.cut, buf, false)
      if (!r.pending) { out += r.text; open = false }
    }
    if (open) out += trimRestart(c.cut, buf).text
    assert.equal(out, c.out)
  })
}

test('cutLine is the last visible line, tool blocks removed', () => {
  assert.equal(cutLine('<process name="x"><tool_code>f()</tool_code></process><tool_output status="SUCCESS">工具输出</tool_output>**建议**\n1. 明确上限。\n2. 设定严格的通知'), '2. 设定严格的通知')
  assert.equal(cutLine('<process name="x"><tool_code>f()</tool_code></process><tool_output status="SUCCESS">out'), '')
})

test('seamKey strips numbering, markup and whitespace only', () => {
  assert.equal(seamKey('4. **加入买方单方'), '加入买方单方')
  assert.equal(seamKey('（2）明确违约金'), '明确违约金')
  assert.equal(seamKey('- Set strict notice'), 'Setstrictnotice')
  assert.equal(seamKey('违约金，过高。'), '违约金，过高。')
})
