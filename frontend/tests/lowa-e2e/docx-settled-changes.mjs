#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// A change accepted or rejected takes its marks out of the file, and the save tells the server how many (dev-board#3141):
// what the editor counts must be what the file has fewer. Fewer than that and a save of an accepted paragraph is held
// back; more and a mark the export lost would go unnoticed. The file is counted here as OfficePackageLoss counts it.
//   node tests/lowa-e2e/docx-settled-changes.mjs [part of a name]
//   PART=1/3 node tests/lowa-e2e/docx-settled-changes.mjs   every third one, so that three can run side by side (own LOWA_E2E_PORT each)
// Env: LOWA_DIST_DIR, LOWA_ENGINE_DIR, LOWA_E2E_PORT, PUPPETEER_EXECUTABLE_PATH (see _boot.mjs).
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { cases, changedWhole, partlyMoved } from './fixtures/untouched-text-docx.mjs'

/** Tracked insertions and deletions by kind and part; one next to another of its kind by the same person is the same. */
async function marks(bytes) {
  const zip = await JSZip.loadAsync(bytes), found = {}
  for (const name of Object.keys(zip.files)) {
    const part = name.match(/^word\/(document|header|footer|footnotes|endnotes)\d*\.xml$/)?.[1], previous = ['']
    if (!part) continue
    for (const [tag, close, kind] of (await zip.file(name).async('string')).matchAll(/<(\/?)([\w:]+)(?:"[^"]*"|[^">])*>/g)) {
      if (close) { previous.pop(); continue }
      const said = /^w:(?:ins|del|moveFrom|moveTo)$/.test(kind) ? kind + tag.match(/ w:author="[^"]*"/)?.[0] : ''
      if (said && said !== previous.at(-1)) found[part + ' ' + kind] = (found[part + ' ' + kind] || 0) + 1
      previous[previous.length - 1] = said
      if (!tag.endsWith('/>')) previous.push('')
    }
  }
  return found
}
const fewer = (before, after) => Object.entries(before).reduce((sum, [key, n]) => sum + Math.max(0, n - (after[key] || 0)), 0)

preflight()
const server = await startServer(), puppeteer = await loadPuppeteer(), failures = []
const [part, parts] = (process.env.PART || '1/1').split('/').map(Number)
let browser = null, page = null, used = 0, count = 0, seen = 0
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
const features = async () => (await run('get_office_features', { waitMs: 60000 })).officeFeatures
/** Opens a file, settles changes in it and saves: how many marks went, and how many the save would tell of. */
async function settle(source, edit, savedBefore) {
  await run('load_document', { name: 'a.docx', bytes: source })
  if (savedBefore) {
    source = (await run('export_document', { name: 'a.docx' })).bytes
    await run('load_document', { name: 'a.docx', bytes: source })
  }
  const before = await features()
  await edit()
  const { bytes, settledRevisions = 0, unplacedRevisions = 0 } = await run('export_document', { name: 'a.docx' }), after = await features()
  return { gone: fewer(await marks(source), await marks(bytes)), told: Math.max(0, before.ins - after.ins) + Math.max(0, before.del - after.del) + settledRevisions, unplaced: unplacedRevisions }
}
const check = async (name, source, edit, expected, exact, savedBefore, tells) => {
  if (!name.includes(process.argv[2] || '') || seen++ % parts !== part - 1) return
  // The engine keeps memory of every file; a new one now and then keeps a long run inside it.
  if (!page || ++used > 40) { await browser?.close(); used = 0; page = await openEditor(browser = await launchBrowser(puppeteer), { clipboard: false }) }
  count++
  let problem = '', said = ''
  try {
    const { gone, told, unplaced } = await settle(source, edit, savedBefore)
    said = `${gone} gone, ${told} told` + (unplaced ? `, ${unplaced} without a place` : '')
    if (expected !== undefined) assert.equal(gone, expected, 'marks gone from the file')
    if (tells !== undefined) assert.equal(told, tells, 'marks told of')
    else assert.ok(told <= gone, 'no more told of than are gone')
    if (exact) assert.deepEqual([told, unplaced], [gone, 0], 'every mark gone is told of')
  } catch (error) { problem = error.message }
  console.log(problem ? 'FAIL' : told(said) ? 'PASS' : 'PASS (some are asked about)', name + ': ' + said)
  if (problem) { console.log(problem.slice(0, 300)); failures.push(name + ': ' + problem.slice(0, 1000)) }
}
const told = said => { const [gone, one] = said.match(/\d+/g).map(Number); return gone === one }
try {
  for (const [name, source, text, gone] of await changedWhole()) {
    for (const action of ['accept', 'reject']) {
      const one = async () => {
        const { revisions } = await run('list_revisions', { limit: 500 }), index = revisions.findIndex(v => v.text.includes(text))
        await run('resolve_revision', { index: revisions[index].index, action })
      }
      await check(`${action} ${name}`, source, one, gone, true)
      // The file as the editor saved it a moment ago, as with every change settled after a first automatic save.
      await check(`${action} ${name}, saved before`, source, one, gone, true, true)
    }
  }
  for (const [name, source] of await cases()) {
    for (const action of ['accept', 'reject']) await check(`${action} all: ${name}`, source, () => run('resolve_all_revisions', { action }))
  }
  // Known to be told of as more than are gone, by this much: until the first save such a move is more marks in the engine than in the file.
  for (const [name, source, , , , { gone, told }] of await partlyMoved()) {
    for (const action of ['accept', 'reject']) await check(`${action} all: ${name}`, source, () => run('resolve_all_revisions', { action }), gone, false, false, told)
  }
} finally { await browser?.close(); server.close() }
console.log(`${count - failures.length} of ${count} passed`)
if (failures.length) { console.error('\n' + failures.join('\n\n')); process.exit(1) }
