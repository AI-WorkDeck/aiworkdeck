#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Words nobody touched stay as they are (dev-board#3141): each made-up file goes through the host's own relay into the
// real engine, its changes are listed, it is saved as it is, one word is typed elsewhere, it is saved twice, opened again,
// saved again, and read back; and once more after the assistant, the automatic completion and the writing help have read it.
//   node tests/lowa-e2e/docx-untouched-text.mjs            all must stay the same
//   node tests/lowa-e2e/docx-untouched-text.mjs picture    only the files whose name matches
//   DOCX_SHAPE=off node tests/lowa-e2e/docx-untouched-text.mjs   without the rewording: the marked ones must NOT
// Env: LOWA_DIST_DIR, LOWA_ENGINE_DIR, LOWA_E2E_PORT, PUPPETEER_EXECUTABLE_PATH (see _boot.mjs); LOWA_E2E_OUT keeps the files.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { cases, doubled, inControls, ours, story } from './fixtures/untouched-text-docx.mjs'

const TYPED = 'ZQX改动处', off = process.env.DOCX_SHAPE === 'off', keep = process.env.LOWA_E2E_OUT
preflight()
if (keep) fs.mkdirSync(keep, { recursive: true })
const server = await startServer(), browser = await launchBrowser(await loadPuppeteer())
// The engine itself drops these when it shows the final text and then the changes again, with the rewording or without:
// a floating picture next to deleted text, and the deletion inside a note that is deleted whole. Not compared after that.
const LOST_BY_READING = ['deleted text around a floating picture', 'deleted text left outside its deletion', 'floating picture after a deletion', 'floating picture between deletions',
  'footnotes deleted whole', 'endnotes deleted whole', 'insertion with a note number, a tab and a break deleted again']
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
  const send = (action, params) => off ? inPage(action, params) : relay.executeCommand(action, params)
  const run = async (action, params) => {
    const result = await send(action, params)
    assert.equal(result.success, true, action + ': ' + JSON.stringify(result).slice(0, 300))
    return result
  }
  for (const [name, source, loses, edits = [], result] of await cases()) {
    if (!name.includes(process.argv[2] || '')) continue
    count++
    const save = async step => {
      const { bytes } = await run('export_document', { name: 'a.docx' })
      if (keep) fs.writeFileSync(path.join(keep, `${name}-${step}.docx`), bytes)
      assert.deepEqual(await doubled(bytes), [], step + ': no paragraph with its properties written twice')
      assert.deepEqual(await ours(bytes), [], step + ': no bookmark of ours in the file')
      return bytes
    }
    let problem = ''
    try {
      const before = await story(result || source), given = await story(source)
      const made = edits.some(([action]) => action === 'set_track_changes')   // here and now, so not by the fixture's author
      const anyone = said => { if (made) said.body = said.body.replace(/(ins|del) [^{}]*\{/g, '$1{') }
      anyone(before)
      const check = async (bytes, step) => {
        const after = await story(bytes)
        assert.ok(after.body.includes(TYPED), step + ': the typed word is saved')
        after.body = after.body.replace(new RegExp('ins [^{}]*\\{(?:' + TYPED + ')+\\}|(?:' + TYPED + ')+'), '')
        anyone(after)
        assert.deepEqual(after, before, step)
      }
      await run('load_document', { name: 'a.docx', bytes: source })
      const { revisions } = await run('list_revisions', { limit: 500 })
      for (const [, kind, author, words] of given.body.matchAll(/(?:^|[^{}]*?)(ins|del) ([^{} ]*) [^{} ]*\{([^{}]*)\}/g)) {
        for (const word of words.split(/\[picture\]|[#¶§\[\]]/)) assert.ok(!word || revisions.some(v => v.type === (kind === 'del' ? 'Delete' : 'Insert') && v.author === author && v.text.includes(word)), `listed as opened: ${kind} ${author} ${word}`)
      }
      assert.deepEqual(await story(await save('untouched')), given, 'saved as it is')
      await run('insert_at_cursor', { text: TYPED })
      for (const [action, { text, ...params }] of edits) {
        if (action !== 'resolve') await run(action, { text, ...params })
        else await run('resolve_revision', { ...params, index: (await run('list_revisions', { limit: 500 })).revisions.find(v => v.text === text)?.index })
      }
      const saved = await save('saved')
      await check(saved, 'saved')
      await check(await save('again'), 'saved a second time')
      // For each of these the engine shows the final text, and then the changes again.
      const read = async times => {
        for (let i = 0; i < times; i++) {
          await run('get_document_text', { __agent: true })
          for (const action of ['get_completion_context', 'capture_writing_context']) await send(action, {})   // they may have nothing to say here
        }
        const bytes = await save('read-' + times)
        if (!LOST_BY_READING.includes(name)) await check(bytes, 'read by the assistant and saved, ' + times)
      }
      await read(1)
      await read(3)
      await run('load_document', { name: 'a.docx', bytes: saved })
      await check(await save('reopened'), 'opened again and saved')
      await read(2)
      await run('insert_at_cursor', { text: TYPED })
      const typed = await save('read-typed')
      if (!LOST_BY_READING.includes(name)) await check(typed, 'read by the assistant, typed in and saved')
    } catch (error) { problem = error.message }
    const right = off && loses ? !!problem : !problem
    console.log(right ? 'PASS' : 'FAIL', name + (off && problem ? ' (changes without the rewording)' : ''))
    if (!right) console.log(problem.slice(0, 300))
    if (!right) failures.push(name + ': ' + (problem.slice(0, 3000) || 'nothing was lost without the rewording: this file proves nothing'))
  }
  // The engine copies a bookmark in such a paragraph at every reading, the copies too, until it hangs: there must be none of ours.
  for (const [where, source, left] of off ? [] : await inControls()) {
    const name = 'read thirty times, paragraph deleted whole ' + where
    if (!name.includes(process.argv[2] || '')) continue
    count++
    let problem = ''
    try {
      await run('load_document', { name: 'a.docx', bytes: source })
      const marks = async () => (await ours((await inPage('export_document', { name: 'a.docx' })).bytes)).length
      const first = await marks(), took = []
      for (let i = 1; i <= 30; i++) {
        const from = Date.now()
        await run('get_document_text', { __agent: true })
        took.push(Date.now() - from)
        assert.equal(await marks(), first, `bookmarks of ours after ${i} readings`)
      }
      assert.ok(Math.max(...took.slice(-5)) < 3 * Math.max(...took.slice(0, 5)) + 1000, 'readings take no longer: ' + took.join(' ') + ' ms')
      const { bytes } = await run('export_document', { name: 'a.docx' })
      assert.deepEqual(await ours(bytes), [], 'no bookmark of ours in the file')
      assert.deepEqual(await story(bytes), await story(left), 'the words and their changes are saved')
    } catch (error) { problem = error.message }
    console.log(problem ? 'FAIL' : 'PASS', name)
    if (problem) { console.log(problem.slice(0, 300)); failures.push(name + ': ' + problem.slice(0, 3000)) }
  }
} finally { await browser.close(); server.close() }
console.log(`${count - failures.length} of ${count} passed`)
if (failures.length) { console.error('\n' + failures.join('\n\n')); process.exit(1) }
