// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3136: the host tells the user when a tracked change written in the file is not in the opened document.
// Whether the engine misses one differs per engine and per repair done before opening, so the expected answer is read
// from the document with a different command (list_revisions): notice if and only if a known revision is not there.
//   LOWA_ENGINE_DIR=<engine> node tests/lowa-e2e/revisions-not-shown.mjs
import assert from 'node:assert/strict'
import { preflight, startServer, launchBrowser, loadPuppeteer, openEditor } from './_boot.mjs'
import { caseNames, revisionCase } from './_revisions-not-shown-fixture.mjs'
import { findRevisionsNotShown } from '../../src/utils/docxRevisionCheck.js'

preflight()
const server = await startServer()
const browser = await launchBrowser(await loadPuppeteer())
let failed = 0
try {
  const page = await openEditor(browser)
  const execute = (action, params = {}) => page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p.bytes ? { ...p, bytes: Uint8Array.from(p.bytes) } : p), action, params)
  for (const name of caseNames) {
    const { ins, del, bytes } = await revisionCase(name)
    try {
      const opened = await execute('load_document', { name: name + '.docx', bytes: Array.from(bytes) })
      assert.equal(opened.success, true, 'opens')
      const read = await execute('get_opened_revisions', { rows: true })
      assert.equal(read.success, true, 'the document answers what it marks: ' + JSON.stringify(read))
      assert.equal(read.unreadable, 0)
      const listed = (await execute('list_revisions', { limit: 500, locate: false })).revisions
      const seen = (type, words) => listed.some((r) => r.type === type && String(r.text || '').includes(words))
      const missed = [...ins.filter((w) => !seen('Insert', w)), ...del.filter((w) => !seen('Delete', w))]
      const lost = await findRevisionsNotShown({ bytes, execute })
      if (name === 'control') assert.deepEqual(missed, [], 'the engine reads every revision of the control')
      assert.equal(!!lost, missed.length > 0, `missed ${JSON.stringify(missed)}, reported ${JSON.stringify(lost)}`)
      console.log(`PASS ${name}: ${lost ? 'notice, missed ' + missed.join(' / ') : 'no notice'}`)
    } catch (e) { failed++; console.log(`FAIL ${name}\n  ${e.message}`) }
  }
} finally { await browser.close(); server.close() }
process.exit(failed ? 1 : 0)
