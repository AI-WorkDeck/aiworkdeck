#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Words nobody touched stay as they are (dev-board#3141): each made-up file goes through the host's own relay into the
// real engine, its changes are listed, it is saved as it is, one word is typed elsewhere, it is saved twice, read as the
// assistant, the automatic completion and the writing help do and saved, twice over, opened again, saved, read, typed in,
// saved, and compared each time.
//   node tests/lowa-e2e/docx-untouched-text.mjs            all must stay the same
//   node tests/lowa-e2e/docx-untouched-text.mjs picture    only the files whose name matches
//   PART=1/3 node tests/lowa-e2e/docx-untouched-text.mjs   every third file, so that three can run side by side (own LOWA_E2E_PORT each)
//   DOCX_SHAPE=off node tests/lowa-e2e/docx-untouched-text.mjs   without the rewording: the marked ones must NOT
// Env: LOWA_DIST_DIR, LOWA_ENGINE_DIR, LOWA_E2E_PORT, PUPPETEER_EXECUTABLE_PATH (see _boot.mjs); LOWA_E2E_OUT keeps the files.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { cases, partlyMoved, doubled, movesIn, ours, story } from './fixtures/untouched-text-docx.mjs'

const TYPED = 'ZQX改动处', off = process.env.DOCX_SHAPE === 'off', keep = process.env.LOWA_E2E_OUT
preflight()
if (keep) fs.mkdirSync(keep, { recursive: true })
const server = await startServer(), puppeteer = await loadPuppeteer(), failures = [], [part, parts] = (process.env.PART || '1/1').split('/').map(Number)
let browser = null, page = null, count = 0
try {
  const inPage = async (action, { bytes, ...params }) => {
    const answer = await page.evaluate(async (a, p, b64) => {
      if (b64) p.bytes = Uint8Array.from(atob(b64), c => c.charCodeAt(0))
      const result = { ...await window.__loExecutor.executeCommand(a, p) }
      for (const key of ['bytes', 'baselineBytes']) if (result[key]) result[key] = btoa(Array.from(new Uint8Array(result[key]), c => String.fromCharCode(c)).join(''))
      return result
    }, action, params, bytes && Buffer.from(bytes).toString('base64'))
    for (const key of ['bytes', 'baselineBytes']) if (answer[key]) answer[key] = new Uint8Array(Buffer.from(answer[key], 'base64'))
    return answer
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
  // For each of these the engine shows the final text, and then the changes again; in a Chinese interface that renames hidden bookmarks.
  const read = async times => {
    for (let i = 0; i < times; i++) {
      await run('get_document_text', { __agent: true })
      for (const action of ['get_completion_context', 'capture_writing_context']) await send(action, {})   // they may have nothing to say here
    }
  }
  for (const [i, [name, source, loses, edits = [], result, { unplaced = 0, settled = 0, floats } = {}]] of [...await cases(), ...await partlyMoved()].entries()) {
    if (!name.includes(process.argv[2] || '') || i % parts !== part - 1) continue
    // The engine never gives back all the memory of a file, with or without the rewording: a long run needs a new one now and then.
    if (count++ % 40 === 0) { await browser?.close(); page = await openEditor(browser = await launchBrowser(puppeteer), { clipboard: false }) }
    const save = async (step, left = 0) => {
      const { bytes, unplacedRevisions = 0, settledRevisions = 0 } = await run('export_document', { name: 'a.docx' })
      if (keep) fs.writeFileSync(path.join(keep, `${name}-${step}.docx`), bytes)
      assert.equal(unplacedRevisions, off ? 0 : left, step + ': marks without a place')
      if (step === 'untouched' && !off) assert.equal(settledRevisions, settled, step + ': marks told of as gone')
      assert.deepEqual(await doubled(bytes), [], step + ': no paragraph with its properties written twice')
      assert.deepEqual(await ours(bytes), [], step + ': no bookmark of ours in the file')
      assert.deepEqual(await movesIn(bytes), await movesIn(step === 'untouched' ? source : result || source), step + ': every move is marked at both ends')
      return bytes
    }
    let problem = ''
    try {
      const before = await story(result || source), given = await story(source)
      const made = edits.some(([action]) => action === 'set_track_changes')   // here and now, so not by the fixture's author
      // Margins the file does not give are the engine's to write.
      const like = (after, file) => { after.sections.forEach((one, i) => { if (!file.sections[i]?.edges) delete one.edges }); return after }
      const anyone = said => {
        if (made) said.body = said.body.replace(/(ins|del) [^{}]*\{/g, '$1{')
        if (floats) said.body = said.body.replace(/\(table at undefined undefined\)/g, '').replace(/¶(?=¶)/g, '')
        return said
      }
      anyone(before)
      const check = async (bytes, step, typed = 1) => {
        const after = like(await story(bytes), before)
        assert.equal(after.body.split(TYPED).length - 1, typed, step + ': the typed word is saved, once for each time')
        after.body = after.body.replace(new RegExp('ins [^{}]*\\{(?:' + TYPED + ')+\\}|(?:' + TYPED + ')+', 'g'), '')
        anyone(after)
        assert.deepEqual(after, before, step)
      }
      await run('load_document', { name: 'a.docx', baseline: true, bytes: source })
      const { revisions } = await run('list_revisions', { limit: 500 })
      assert.ok(!revisions.some(v => /\u2063/.test(v.text + v.paragraph)), 'the character put in for the engine is not listed')
      for (const [, kind, author, words] of given.body.matchAll(/(?:^|[^{}]*?)(ins|del) ([^{} ]*) [^{} ]*\{([^{}]*)\}/g)) {
        // The sign of its own that a note starts with is written by the engine and is in no change it lists.
        for (const word of words.replace(name.match(/with the sign (\S+) of its own/)?.[1] ?? '', '').split(/\[picture\]|[#¶§\v\[\]]/)) assert.ok(!word || revisions.some(v => v.type === (kind === 'del' ? 'Delete' : 'Insert') && v.author === author && v.text.includes(word)), `listed as opened: ${kind} ${author} ${word}`)
      }
      const expected = settled ? before : anyone(given)
      assert.deepEqual(like(anyone(await story(await save('untouched'))), expected), expected, 'saved as it is')
      await run('insert_at_cursor', { text: TYPED })
      for (const [action, { text, ...params }] of edits) {
        const found = async () => (await run('list_revisions', { limit: 500 })).revisions.find(v => v.text === text)?.index
        if (action === 'resolve') await run('resolve_revision', { ...params, index: await found() })
        else if (action === 'new paragraph after') {
          await run('set_track_changes', { on: false })
          await run('goto_revision', { index: await found() })
          await run('collapse_selection', { to: 'end' })
          await run('insert_paragraph', {})
          await run('insert_at_cursor', { text: params.words })
        }
        else if (action === 'resolve at the end') {   // the caret at the paragraph's end, behind the character put in there
          const index = await found()
          await run('goto_revision', { index: off ? index : index + 1 })
          await run('collapse_selection', { to: 'end' })
          const first = await send('resolve_revision_at_cursor', params)   // someone else's: selected first
          assert.deepEqual([first.code, first.index], ['MOVED_TO_NEXT_REVISION', index], 'the change found at the end of the paragraph')
          await run('resolve_revision_at_cursor', params)
        } else await run(action, { text, ...params })
      }
      const saved = await save('saved', unplaced)
      await check(saved, 'saved')
      await check(await save('again', unplaced), 'saved a second time')
      await read(1)
      await check(await save('read-1', unplaced), 'read by the assistant once and saved')
      await read(3)
      await check(await save('read-3', unplaced), 'read by the assistant three times more and saved')
      await run('load_document', { name: 'a.docx', baseline: true, bytes: saved })
      await check(await save('reopened'), 'opened again and saved')
      await read(2)
      await run('insert_at_cursor', { text: TYPED })
      await check(await save('read-typed'), 'read by the assistant, typed in and saved', 2)
    } catch (error) { problem = error.message }
    const right = off && loses ? !!problem : !problem
    console.log(right ? 'PASS' : 'FAIL', name + (off && problem ? ' (changes without the rewording)' : ''))
    if (!right) console.log(problem.slice(0, 300))
    if (!right) failures.push(name + ': ' + (problem.slice(0, 3000) || 'nothing was lost without the rewording: this file proves nothing'))
  }
} finally { await browser?.close(); server.close() }
console.log(`${count - failures.length} of ${count} passed`)
if (failures.length) { console.error('\n' + failures.join('\n\n')); process.exit(1) }
