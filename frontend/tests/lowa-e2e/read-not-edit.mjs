// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Real engine: a program reading the document is not an edit. The read shows the final text for a moment; on a contract
// with whole paragraphs deleted that lays the pages out again, in the command and again once the engine is idle, and
// Writer broadcasts that as a change. The host took it for typing: it put the autosave off and read again.
// The other half matters as much: whatever a person or a command really changes is reported every time, also when it
// arrives while the read is running.
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
import { reflowContract } from './_reflow-fixture.mjs'

const DEBUG = `debug_posts() { return { success: true, posts: MOD_POSTS, modified: !!xModel.isModified(), revision: currentReviewRevision() }; },`
const ANCHORS = [
  ['function installModifyListener(model) {', 'let MOD_POSTS = 0;\nfunction installModifyListener(model) {'],
  ["if (modifiedNow) { editGen++; post('modified'); }", "if (modifiedNow) { editGen++; MOD_POSTS++; post('modified'); }"],
  ["if (!exportInFlight && xModel.isModified()) post('modified');", "if (!exportInFlight && xModel.isModified()) { MOD_POSTS++; post('modified'); }"],
  ['const EXEC = {', 'const EXEC = {\n' + DEBUG],
  // the counter itself is no command that may edit: in the margin view it would take the recorded route and count itself
  ["const NOT_RECORDED_ACTIONS = new Set([", "const NOT_RECORDED_ACTIONS = new Set(['debug_posts', "],
]
preflight()
const server = await startServer({ patchServed(url, bytes) {
  if (url === '/office_thread.js') {
    let source = bytes.toString()
    for (const [from, to] of ANCHORS) { assert.ok(source.includes(from), from); source = source.replace(from, () => to) }
    return Buffer.from(source)
  }
  if (/^\/assets\/editor-.*\.js$/.test(url)) return Buffer.from(bytes.toString().replace(/(['"])get_hyperlink_at_cursor\1/, m => m + ',"debug_posts"'))
  return bytes
} })
const browser = await launchBrowser(await loadPuppeteer())
const wait = ms => new Promise(resolve => setTimeout(resolve, ms))
const failures = []
const check = (good, what) => { console.log((good ? 'PASS ' : 'FAIL ') + what); if (!good) failures.push(what) }
try {
  const page = await openEditor(browser)
  const ok = async (a, p = {}) => {
    const r = await page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), a, p)
    assert.equal(r.success, true, a + ': ' + JSON.stringify(r).slice(0, 400))
    return r
  }
  const READ = { startParagraph: 0, maxParagraphs: 200, bulk: true, __agent: true }
  const readAll = () => ok('get_document_text', READ)
  // What was reported while `run` ran and in the idle time after it, where the late half of the layout used to come.
  const during = async (run, idle = 2500) => {
    const before = await ok('debug_posts'), value = await run()
    await wait(idle)
    const after = await ok('debug_posts')
    return { posts: after.posts - before.posts, revised: after.revision !== before.revision, modified: after.modified, value }
  }
  const saved = async () => {
    const r = await ok('export_document', { name: 'read.docx' })
    const bytes = Buffer.from(Array.isArray(r.bytes) ? r.bytes : Object.values(r.bytes))
    return (await JSZip.loadAsync(bytes)).file('word/document.xml').async('string')
  }
  for (const [name, options] of [['tracked', {}], ['plain', { tracked: false }]]) {
    await ok('load_document', { name: name + '.docx', bytes: Array.from(await reflowContract(options)), authorName: '测试用户', baseline: true })
    await wait(2500)
    // opened the way the host opens it, with a baseline taken on load: nobody touches it, the pages are only laid out again
    const zoomed = await during(async () => { for (const value of [80, 120, 100]) { await ok('set_zoom', { value }); await wait(300) } })
    check(zoomed.posts === 0 && !zoomed.modified, `${name}: laying out a document just opened reports nothing (${zoomed.posts} reports)`)
    const untouched = await during(readAll)
    check(untouched.posts === 0 && !untouched.modified, `${name}: reading an untouched document reports nothing`)

    const typed = await during(() => ok('insert_at_cursor', { text: '甲' }))
    check(typed.posts > 0 && typed.modified, `${name}: an edit is reported`)
    for (const [action, params] of [['get_document_text', READ], ['get_document_text', READ], ['get_review_context', {}], ['list_revisions', { limit: 200 }], ['get_completion_context', {}]]) {
      const r = await during(() => ok(action, params))
      check(r.posts === 0 && !r.revised, `${name}: ${action} on a changed document is not one more edit (${r.posts} reports)`)
    }

    // the same for a user who has scrolled away from the caret: the page stays, and the clauses are all there
    const box = await page.evaluate(() => { const r = document.getElementById('qtcanvas').getBoundingClientRect(); return { x: r.x + r.width / 2, y: r.y + r.height / 2 } })
    await page.mouse.move(box.x, box.y)
    for (let i = 0; i < 6; i++) { await page.mouse.wheel({ deltaY: 400 }); await wait(80) }
    await wait(1000)
    const top = async () => (await ok('get_review_layout', { fresh: false })).view.top
    const away = await top(), clauses = await during(() => ok('get_clauses', { __agent: true }))
    check(away > 0 && await top() === away, `${name}: a read leaves the page where the user scrolled it`)
    check(clauses.posts === 0 && !clauses.revised, `${name}: get_clauses is not one more edit`)
    const whole = (await readAll()).totalParagraphs
    check(whole > 0 && clauses.value.totalParagraphs === whole, `${name}: and it read every paragraph (${clauses.value.totalParagraphs} of ${whole})`)

    // typed at the very moment the program reads: both are sent in one go, the engine takes them in turn
    for (const order of ['after', 'before']) {
      const text = order === 'after' ? '读后所写' : '读前所写'
      const r = await during(() => page.evaluate(async (read, text, first) => {
        const run = (a, p) => window.__loExecutor.executeCommand(a, p)
        const jobs = first ? [run('insert_at_cursor', { text }), run('get_document_text', read)] : [run('get_document_text', read), run('insert_at_cursor', { text })]
        return (await Promise.all(jobs)).map(x => x.success)
      }, READ, text, order === 'before'))
      check(r.posts > 0 && r.revised && r.value.every(Boolean), `${name}: typing sent right ${order} a running read is reported`)
      check((await saved()).includes(text), `${name}: and it is in the saved file`)
    }
    for (const [what, run] of [
      ['an AI rewrite', () => ok('insert_at_cursor', { text: 'AI 所写', __agent: true })],
      ['undo', () => ok('undo')], ['redo', () => ok('redo')],
      ...(name === 'tracked' ? [['accepting one change', () => ok('resolve_revision', { index: 0, action: 'accept' })]] : []),
    ]) {
      await readAll()
      const r = await during(run)
      check(r.posts > 0 && r.modified, `${name}: ${what} after a read is still reported`)
    }
    // closing right after typing and a read: the question "anything unsaved?" is still answered yes, until it is saved
    const unsaved = async () => (await ok('get_doc_kind', { settle: true })).changed
    await ok('insert_at_cursor', { text: '丙' }); await readAll()
    check(await unsaved() === true, `${name}: what was typed before a read still counts as unsaved when the document closes`)
    await ok('export_document', { name: 'read.docx', saveSnapshotId: 7 }); await readAll()
    check(await unsaved() === false, `${name}: and no longer once it is saved`)
    // the margin and balloon views broadcast on a read without any switch
    for (const mode of ['margin', 'balloons', 'final']) {
      await ok('set_revision_view', { mode }); await ok('insert_at_cursor', { text: '丁' }); await wait(2500)
      await readAll(); await wait(1500)
      const r = await during(readAll), t = await during(() => ok('insert_at_cursor', { text: '戊' }))
      check(r.posts === 0 && !r.revised, `${name}: a read in the ${mode} view is not one more edit (${r.posts} reports)`)
      check(t.posts > 0 && t.modified, `${name}: an edit in the ${mode} view is reported`)
    }
    await ok('set_revision_view', { mode: 'all' })
    // the two steps that end where the document was read
    await readAll(); await ok('insert_at_cursor', { text: '乙' })
    for (const back of ['undo', 'redo']) {
      const r = await during(() => ok(back))
      check(r.posts > 0 && r.modified, `${name}: ${back} to ${back === 'undo' ? 'where' : 'after'} the document was read is reported`)
      if (back === 'undo') { await ok('redo'); await readAll(); await ok('undo') }
    }
  }
} finally { await browser.close(); server.close() }
assert.deepEqual(failures, [])
