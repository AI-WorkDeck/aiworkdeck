#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Reading leaves the file alone (dev-board#3162): each made-up file with pictures and notes around tracked deletions goes
// through the host's own relay into the real engine and is saved after nothing at all, after the AI read it once and
// again, after one word typed on top of that, after nothing but an auto-completion asked for its context, and after the
// changes were shown in the margin for a while. Every save must hold what the first one holds. Keys typed with an
// auto-completion read after each must save what the same keys save without.
//   node tests/lowa-e2e/docx-read-keeps-content.mjs            all of them
//   node tests/lowa-e2e/docx-read-keeps-content.mjs footnote   only the files whose name matches
// Env: LOWA_DIST_DIR, LOWA_ENGINE_DIR, LOWA_E2E_PORT, PUPPETEER_EXECUTABLE_PATH (see _boot.mjs).
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { story } from './fixtures/untouched-text-docx.mjs'
import { readCases } from './fixtures/read-keeps-content-docx.mjs'

const TYPED = 'ZQX改动处'
// These already differ from the opened file when it is only opened and saved: reading must not add to that.
const OPENING_CHANGES = new Set(['two pictures in one deletion', 'two pictures side by side in a deletion', 'pictures between three deletions',
  'picture in a header', 'deleted footnote changed by two people'])
preflight()
const server = await startServer(), browser = await launchBrowser(await loadPuppeteer())
const failures = []
let count = 0
try {
  const page = await openEditor(browser, { clipboard: false })
  const inPage = async (action, { bytes, ...params }) => {
    const answer = await page.evaluate(async (a, p, b64) => {
      if (b64) p.bytes = Uint8Array.from(atob(b64), c => c.charCodeAt(0))
      const result = { ...await window.__loExecutor.executeCommand(a, p) }
      if (result.bytes) result.bytes = btoa(Array.from(new Uint8Array(result.bytes), c => String.fromCharCode(c)).join(''))
      return result
    }, action, params, bytes && Buffer.from(bytes).toString('base64'))
    return answer.bytes ? { ...answer, bytes: new Uint8Array(Buffer.from(answer.bytes, 'base64')) } : answer
  }
  let receive
  const relay = createRelayExecutor({
    subscribe: handler => { receive = handler; return () => {} },
    send: ({ __lo, reqId, action, params }) => { inPage(action, params).then(result => receive({ __lo, type: 'result', reqId, result })) },
  })
  const run = async (action, params = {}) => {
    const result = await relay.executeCommand(action, params)
    assert.equal(result.success, true, action + ': ' + JSON.stringify(result).slice(0, 300))
    return result
  }
  const save = async () => {
    const { bytes } = await run('export_document', { name: 'a.docx' }), zip = await JSZip.loadAsync(bytes)
    for (const part of Object.keys(zip.files).filter(name => /^word\/[^/]+\.xml$/.test(name))) {
      assert.doesNotMatch(await zip.file(part).async('string'), /_awd[a-z]+_/, 'no bookmark of ours is left in ' + part)
    }
    return bytes
  }
  for (const [name, source] of await readCases()) {
    if (!name.includes(process.argv[2] || '')) continue
    count++
    const lost = []
    const step = async (label, act, given) => {
      try {
        await act()
        const now = await story(await save())
        // What the test itself changes carries today's date.
        now.body = now.body.replace(/ 20\d\d-(?!12-01T00:00:00Z)[^ {})]+/g, ' today').replace(new RegExp('ins [^{}]*\\{' + TYPED + '\\}|' + TYPED), '')
        if (given) assert.deepEqual(now, given)
        return now
      } catch (error) { lost.push(label + ': ' + error.message.slice(0, 1200)) }
    }
    const open = () => run('load_document', { name: 'a.docx', bytes: source })
    const read = async () => { assert.match(JSON.stringify(await run('get_document_text', { __agent: true })), /保留的|前文|正文|留着|最后/, 'the text was read') }
    const given = await step('only opened', open)
    if (given && !OPENING_CHANGES.has(name)) await step('only opened, against the file', () => {}, await story(source))
    const before = (await run('list_revisions', { limit: 500 })).revisions.length
    await step('read once', read, given)
    await step('read twice', async () => { await read(); await read() }, given)
    await step('one word typed', async () => {
      await run('insert_at_cursor', { text: TYPED })
      await read()
      assert.ok(JSON.stringify(await run('get_document_text', { __agent: true })).includes(TYPED), 'the typed word is there')
    }, given)
    await step('auto-completion', async () => { await open(); await run('get_completion_context') }, given)
    // After a key only the edited paragraph is looked at again, so edit right in front of the changes.
    const edit = async pause => {
      await open()
      await run('get_completion_context')
      for (let i = 0; i < 5; i++) await run('move_cursor', { dir: 'right' })
      for (const action of ['insert_at_cursor', 'insert_paragraph', 'delete_forward']) { await run(action, { text: 'z' }); await pause() }
    }
    const edited = await step('edited beside it', () => edit(async () => {}))
    await step('edited beside it, with a read at each pause', () => edit(() => run('get_completion_context')), edited)
    await step('shown in the margin', async () => {
      await open()
      for (const mode of ['balloons', 'all', 'margin', 'all', 'balloons']) await run('set_revision_view', { mode })
      await run('export_document', { name: 'a.docx' })
      await run('set_revision_view', { mode: 'all' })
    }, given)
    if (!lost.length) try { assert.equal((await run('list_revisions', { limit: 500 })).revisions.length, before, 'as many changes listed as before') } catch (error) { lost.push(error.message) }
    console.log(lost.length ? 'FAIL' : 'PASS', name, lost.length ? '(' + lost.map(l => l.split(':')[0]).join(', ') + ')' : '')
    if (lost.length) failures.push(name + '\n' + lost.join('\n'))
  }
} finally { await browser.close(); server.close() }
console.log(`${count - failures.length} of ${count} passed`)
if (failures.length) { console.error('\n' + failures.join('\n\n')); process.exit(1) }
