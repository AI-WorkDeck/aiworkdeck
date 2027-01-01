#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Text wraps around a picture in the page header, and a picture or shape in line with the words of the body fits neither
// beside nor below it (dev-board#3164): the save and the PDF must end, the wrapping must stay as it is in the file, and a
// file that is not like that must come out as the engine writes it.
//   node tests/lowa-e2e/docx-header-wrap.mjs
// Env: LOWA_DIST_DIR, LOWA_ENGINE_DIR, LOWA_E2E_PORT, PUPPETEER_EXECUTABLE_PATH (see _boot.mjs).
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { headerWrapDocx, headerWrapSections, WRAPS } from './fixtures/header-wrap-docx.mjs'

preflight()
// On request: a save that fails half-way, and an export as the engine does it.
const STORE = "xModel.storeToURL('private:stream', props)"
const patchServed = (url, content) => {
  if (!url.endsWith('office_thread.js')) return content
  const code = content.toString('utf8')
  assert.equal(code.split(STORE).length, 2, 'one place that writes the file')
  const own = code.replace(STORE, `(function () { if (p.failStore) throw Error('store failed'); ${STORE}; })()`)
    .replace("ext === 'docx' ? 'docx' : true", "ext === 'docx' && !p.asIs ? 'docx' : true").replace('unwrapHeaderPictures(true)', '(p.asIs ? null : $&)')
  assert.equal(own.split('p.asIs').length, 3, 'the save and the PDF')
  return Buffer.from(own)
}
const server = await startServer({ patchServed }), browser = await launchBrowser(await loadPuppeteer()), failures = []
let page, relay, count = 0
const within = (work, ms = 30000) => {
  let timer
  return Promise.race([work, new Promise((_, no) => { timer = setTimeout(() => no(Error('the engine does not answer')), ms) })]).finally(() => clearTimeout(timer))
}
const inPage = async (action, { bytes, ...params }) => {
  const answer = await page.evaluate(async (a, p, b64) => {
    if (b64) p.bytes = Uint8Array.from(atob(b64), c => c.charCodeAt(0))
    const result = { ...await window.__loExecutor.executeCommand(a, p) }
    if (result.bytes) result.bytes = btoa(Array.from(new Uint8Array(result.bytes), c => String.fromCharCode(c)).join(''))
    return result
  }, action, params, bytes && Buffer.from(bytes).toString('base64'))
  return answer.bytes ? { ...answer, bytes: new Uint8Array(Buffer.from(answer.bytes, 'base64')) } : answer
}
async function boot() {
  page = await openEditor(browser, { clipboard: false })
  let receive
  relay = createRelayExecutor({
    subscribe: handler => { receive = handler; return () => {} },
    send: ({ __lo, reqId, action, params }) => { inPage(action, params).then(result => receive({ __lo, type: 'result', reqId, result }), () => {}) },
  })
}
const run = async (action, params = {}) => {
  const result = await within(relay.executeCommand(action, params))
  assert.equal(result.success, true, action + ': ' + JSON.stringify({ ...result, bytes: undefined }).slice(0, 300))
  return result
}
const save = async params => (await run('export_document', { name: 'a.docx', ...params })).bytes
// The engine writes a header more than once: every different one counts once.
async function read(bytes) {
  const zip = await JSZip.loadAsync(bytes), body = [], headers = new Set()
  for (const file of Object.values(zip.files)) {
    if (!/^word\/(document|header\d*|footer\d*)\.xml$/.test(file.name)) continue
    const xml = await file.async('string')
    assert.ok(!xml.includes('awdr:'), 'no mark is left')
    const words = [...xml.matchAll(/<w:t(?: [^>]*)?>([^<]*)/g)].map(m => m[1]).join(''), pictures = []
    if (file.name === 'word/document.xml') { body.push(words); continue }
    for (const [anchor] of xml.matchAll(/<wp:anchor\s[\s\S]*?<\/wp:anchor>/g)) {
      pictures.push([anchor.match(/<wp:wrap(\w+)\b[^>]*?(?:\/>|>[\s\S]*?<\/wp:wrap\1>)/)?.[0], anchor.match(/<wp:docPr\s[^>]*?\btitle="([^"]*)"/)?.[1] || '', anchor.match(/\slayoutInCell="(\d)"/)?.[1]])
    }
    if (words || pictures.length) headers.add(JSON.stringify([words, pictures]))
  }
  return { body, headers: [...headers].sort() }
}
async function check(name, body) {
  count++
  try { if (!page) await boot(); await body(); console.log('PASS', name) }
  catch (error) {
    console.log('FAIL', name); failures.push(name + ': ' + error.message)
    page?.close().catch(() => {}); page = null
  }
}

try {
  for (const [name, options] of Object.entries({
    'a square': {}, 'an outline, text through it': { wrap: WRAPS.through }, 'an outline, tight': { wrap: WRAPS.tight },
    'text on the left only': { wrap: WRAPS.left }, 'a picture with a title': { title: '甲 &amp; 乙' }, 'in the footer': { part: 'footer' },
    'a wide picture in the body': { body: 'picture' }, 'a shape in the header': { strip: true }, 'a low picture and a high shape': { cy: 3000000, height: 7600000 },
  })) await check('saved, and the wrapping stays: ' + name, async () => {
    const source = await headerWrapDocx(options), before = await read(source)
    await run('load_document', { name: 'a.docx', bytes: source })
    assert.deepEqual(await read(await save()), before, 'saved as it is')
    await run('insert_at_cursor', { text: '改动' })
    const changed = { ...before, body: ['改动' + before.body[0]] }
    const saved = await save()
    assert.deepEqual(await read(saved), changed, 'saved')
    assert.deepEqual(await read(await save()), changed, 'saved again')
    await run('load_document', { name: 'a.docx', bytes: saved })
    assert.deepEqual(await read(await save()), changed, 'opened again and saved')
  })

  for (const [name, options] of [['picture', {}], ['shape', { strip: true }]]) await check(`the PDF of such a file is written, and the wrapping is on again for the save: a ${name}`, async () => {
    const source = await headerWrapDocx(options), before = await read(source)
    await run('load_document', { name: 'a.docx', bytes: source })
    const pdf = await run('export_pdf')
    assert.equal(Buffer.from(pdf.bytes.slice(0, 5)).toString(), '%PDF-')
    assert.equal(pdf.headerPicturesUnwrapped, true, 'the user is told to check the PDF')
    assert.deepEqual(await read(await save()), before)
  })

  // Which page has the picture in its header, and which one the wide shape of the body (after 'PAGE': the second). The PDF is
  // changed only where the shape can never get to a page with room for it.
  const T = '普通的正文'
  for (const [name, stuck, sections] of [
    ['only the first page has it, the shape is on the second', false, [{ high: ['first'], plain: ['default'], body: [T, 'PAGE', 'WIDE', T] }]],
    ['only the first page has it, and the shape', false, [{ high: ['first'], plain: ['default'], body: ['WIDE', T, 'PAGE', T] }]],
    ['every page but the first has it, the shape is on the first', false, [{ high: ['default'], plain: ['first'], body: ['WIDE', T] }]],
    ['every page but the first has it, the shape is on the second', true, [{ high: ['default'], plain: ['first'], body: [T, 'PAGE', 'WIDE', T] }]],
    ['every page has it, the first one its own', true, [{ high: ['first', 'default'], body: ['WIDE', T] }]],
    ['even pages have it, the shape is on the first', false, [{ high: ['even'], plain: ['default'], body: ['WIDE', T, 'PAGE', T] }]],
    ['even pages have it, the shape is on the second', false, [{ high: ['even'], plain: ['default'], body: [T, 'PAGE', 'WIDE', T] }]],
    ['odd pages have it, the shape is on the first', false, [{ high: ['default'], plain: ['even'], body: ['WIDE', T] }]],
    ['odd and even pages have their own', true, [{ high: ['default', 'even'], body: ['WIDE', T] }]],
    ['the first section has it, the shape is in the second', false, [{ high: ['default'], body: [T] }, { plain: ['default'], body: ['WIDE', T] }]],
    ['the second section has it, the shape is in the first', false, [{ plain: ['default'], body: ['WIDE', T] }, { high: ['default'], body: [T] }]],
    ['the second section has it, and the shape', true, [{ plain: ['default'], body: [T] }, { high: ['default'], body: ['WIDE', T] }]],
  ]) await check('several headers: ' + name, async () => {
    const source = await headerWrapSections(sections), before = await read(source)
    await run('load_document', { name: 'a.docx', bytes: source })
    const pdf = await run('export_pdf')
    assert.equal(Buffer.from(pdf.bytes.slice(0, 5)).toString(), '%PDF-')
    assert.equal(!!pdf.headerPicturesUnwrapped, stuck, stuck ? 'the user is told to check the PDF' : 'the PDF is as the engine writes it')
    assert.deepEqual(await read(await save()), before, 'the wrapping stays')
  })

  await check('a file where everything fits keeps every byte of its header', async () => {
    const headers = async bytes => {
      const zip = await JSZip.loadAsync(bytes)
      return Promise.all(Object.keys(zip.files).filter(name => /^word\/header\d*\.xml$/.test(name)).sort().map(name => zip.file(name).async('string')))
    }
    await run('load_document', { name: 'a.docx', bytes: await headerWrapDocx({ cy: 3000000 }) })
    const own = await headers(await save({ asIs: true }))
    assert.ok(own.some(xml => xml.includes('<wp:wrapSquare')))
    assert.deepEqual(await headers(await save()), own)
    assert.equal('headerPicturesUnwrapped' in await run('export_pdf'), false, 'nothing to tell about its PDF')
  })

  // Should an engine end these by itself, all of this can go.
  for (const action of ['export_document', 'export_pdf']) await check('the engine alone does not end: ' + action, async () => {
    await run('load_document', { name: 'a.docx', bytes: await headerWrapDocx() })
    await assert.rejects(within(relay.executeCommand(action, { name: 'a.docx', asIs: true }), 8000), /does not answer/)
    page.close().catch(() => {}); page = null
  })

  // What the editor holds now: an OpenDocument file is written without any of this.
  const held = async () => {
    const xml = await (await JSZip.loadAsync((await run('export_document', { name: 'a.odt' })).bytes)).file('styles.xml').async('string')
    return { wrap: xml.match(/style:wrap="([^"]*)"/g), title: xml.match(/<svg:title>([^<]*)/)?.[1], mark: xml.includes('awdr:') }
  }
  for (const fails of [false, true]) await check(`after a save that ${fails ? 'fails half-way' : 'works'} the picture is wrapped as before, and undo takes back the typing only`, async () => {
    const source = await headerWrapDocx({ title: '标题' }), before = await read(source)
    await run('load_document', { name: 'a.docx', bytes: source })
    const opened = await held()
    assert.ok(opened.wrap?.includes('style:wrap="parallel"') && opened.title === '标题' && !opened.mark, JSON.stringify(opened))
    await run('insert_at_cursor', { text: '改动' })
    if (fails) assert.equal((await within(relay.executeCommand('export_document', { name: 'a.docx', failStore: true }))).success, false)
    else await save()
    assert.deepEqual(await held(), opened)
    await run('undo')
    assert.deepEqual(await read(await save()), before)
  })
} finally { await Promise.race([browser.close(), new Promise(done => setTimeout(done, 8000))]); server.close() }
console.log(`${count - failures.length} of ${count} passed`)
if (failures.length) console.error('\n' + failures.join('\n\n'))
process.exit(failures.length ? 1 : 0)
