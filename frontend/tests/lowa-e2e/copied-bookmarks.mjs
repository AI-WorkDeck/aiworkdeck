// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Showing the final text, the engine copies the bookmarks in deletions, and the next time the copies as well: every click
// in the text, typing and every AI read made more of them until the editor hung after some twenty (dev-board#3141).
// Reads each file a hundred times the way the editor and the assistant do, saves it, opens it again and reads on: the same
// bookmarks in the same places, and no slower. Files that were saved with such copies open with one of them. The engine
// copies the range of a comment that starts in a deletion as well: no bookmark comes of it, and the comment stays as it was.
// Usage: node tests/lowa-e2e/copied-bookmarks.mjs [part of a name]
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { docx } from './fixtures/untouched-text-docx.mjs'

const READS = Number(process.env.LOWA_E2E_READS) || 100
const p = inner => `<w:p>${inner}</w:p>`
const r = text => `<w:r><w:t xml:space="preserve">${text}</w:t></w:r>`
const d = text => `<w:r><w:delText xml:space="preserve">${text}</w:delText></w:r>`
let id = 100
const del = inner => `<w:del w:id="${id++}" w:author="张三" w:date="2026-12-01T00:00:00Z">${inner}</w:del>`
const start = (n, name) => `<w:bookmarkStart w:id="${n}" w:name="${name}"/>`, end = n => `<w:bookmarkEnd w:id="${n}"/>`
const marked = (n, name, inner) => start(n, name) + inner + end(n)
const reference = name => `<w:r><w:fldChar w:fldCharType="begin"/></w:r><w:r><w:instrText xml:space="preserve"> REF ${name} \\h </w:instrText></w:r><w:r><w:fldChar w:fldCharType="separate"/></w:r>${r('付款')}<w:r><w:fldChar w:fldCharType="end"/></w:r>`
const users = p(r('第一条 ') + marked(1, '付款条款', r('付款')) + r('期限')) + p(r('见 ') + reference('付款条款')) + p(marked(2, '附件_副本_1', r('附件')))
const copies = Array.from({ length: 60 }, (_, i) => `_GoBack_${i % 2 ? '副本' : 'Copy'}_${i + 1}` + (i % 3 ? '_副本_2' : ''))
copies.push(...['副本', '副1', '副g'].map(cut => '_GoBack' + '_副本_1'.repeat(6) + '_' + cut))   // the engine saves no more than 40 characters
const grown = names => p(r('前文 ') + del(d('删掉的')) + names.map((name, i) => start(10 + i, name)).join('') + names.map((_, i) => end(10 + i)).join('') + r('后文')) + users

const from = n => `<w:commentRangeStart w:id="${n}"/>`, to = n => `<w:commentRangeEnd w:id="${n}"/><w:r><w:commentReference w:id="${n}"/></w:r>`
const COMMENTED = {
  'inside a deletion': [1, r('前文 ') + del(d('删一') + from(1) + d('删二') + to(1) + d('删三')) + r('后文')],
  'around a deletion': [1, r('前文 ') + from(1) + del(d('删掉的')) + to(1) + r('后文')],
  'around a deletion and more': [1, r('前文 ') + from(1) + r('留的') + del(d('删掉的')) + r('也留') + to(1) + r('后文')],
  'from a deletion to behind it': [1, r('前文 ') + del(d('删一') + from(1) + d('删二')) + r('留的') + to(1) + r('后文')],
  'behind a deletion': [1, r('前文 ') + del(d('删掉的')) + from(1) + r('后文') + to(1) + r('再后')],
  'two on one deletion': [2, r('前文 ') + from(1) + from(2) + del(d('删掉的')) + to(1) + to(2) + r('后文')],
  'one inside the other': [2, r('前文 ') + del(from(1) + d('删一') + from(2) + d('删二') + to(2) + d('删三') + to(1)) + r('后文')],
  'with a reply': [2, r('前文 ') + from(1) + from(2) + del(d('删掉的')) + to(1) + to(2) + r('后文'), true],
}
const cell = inner => `<w:tc><w:tcPr><w:tcW w:w="4000" w:type="dxa"/></w:tcPr>${p(inner)}</w:tc>`
const table = inner => `<w:tbl><w:tblPr><w:tblW w:w="8000" w:type="dxa"/></w:tblPr><w:tblGrid><w:gridCol w:w="4000"/><w:gridCol w:w="4000"/></w:tblGrid><w:tr>${cell(r('项目'))}${cell(inner)}</w:tr></w:tbl>`
COMMENTED['in a cell of a table'] = [1, COMMENTED['inside a deletion'][1], false, true]
const comment = n => `<w:comment w:id="${n}" w:author="${n === 1 ? '李四' : '王五'}" w:date="2026-12-01T0${n}:00:00Z"><w:p w14:paraId="0000000${n}"><w:r><w:t>${n === 1 ? '请核对' : '同意'}</w:t></w:r></w:p></w:comment>`
const REPLIES = '<w15:commentEx w15:paraId="00000001" w15:done="0"/><w15:commentEx w15:paraId="00000002" w15:paraIdParent="00000001" w15:done="0"/>'

const FILES = [
  ['_GoBack behind a deletion', p(r('前文 ') + del(d('删掉的')) + marked(3, '_GoBack', '') + r('后文')) + users],
  ["a user's bookmark behind a deletion", p(r('前文 ') + del(d('删掉的')) + marked(3, '验收条款', '') + r('后文')) + users],
  ["a user's bookmark on the text behind a deletion", p(r('前文 ') + del(d('删掉的')) + marked(3, '验收条款', r('后文')) + r('再后')) + users],
  ['saved with copies and the original', grown(['_GoBack', ...copies]), true],
  ['saved with copies, the original gone', grown(copies), true],
  ...Object.entries(COMMENTED).map(([where, [count, inner, answered, inTable]]) => ['a comment ' + where, (inTable ? table(inner) : p(inner)) + users, false,
    { comments: Array.from({ length: count }, (_, i) => comment(i + 1)).join(''), replies: answered ? REPLIES : '' }]),
]
const read = async bytes => (await JSZip.loadAsync(bytes)).file('word/document.xml').async('string')
/** The bookmarks with the text each one holds, and the fields that point to them. */
async function marks(bytes) {
  const xml = await read(bytes), found = []
  for (const [tag, n, name] of xml.matchAll(/<w:bookmarkStart w:id="(\d+)" w:name="([^"]*)"\/>/g)) {
    const from = xml.indexOf(tag), inner = xml.slice(from, xml.indexOf(`<w:bookmarkEnd w:id="${n}"/>`, from))
    found.push(name + ': ' + [...inner.matchAll(/<w:(?:t|delText)(?: [^>]*)?>([^<]*)/g)].map(m => m[1]).join(''))
  }
  return [...found.sort(), ...[...xml.matchAll(/<w:instrText[^>]*>([^<]*)/g)].map(m => m[1].trim())]
}

/** The words, whose change each one is in, and every comment: who wrote what, on which words, in answer to which. */
async function said(bytes) {
  const zip = await JSZip.loadAsync(bytes), xml = await read(bytes), part = async name => await zip.file(`word/${name}.xml`)?.async('string') || ''
  const words = inner => [...inner.matchAll(/<w:(?:t|delText)(?: [^>]*)?>([^<]*)/g)].map(m => m[1]).join(''), changes = []
  for (const [, kind, tag, inner] of xml.matchAll(/<w:(ins|del) ([^>]*[^/])>(.*?)<\/w:\1>/gs)) {
    const by = kind + ' ' + /w:author="([^"]*)"/.exec(tag)[1], last = changes.at(-1)
    if (words(inner)) last?.by === by ? last.words += words(inner) : changes.push({ by, words: words(inner) })
  }
  const list = [...(await part('comments')).matchAll(/<w:comment (.*?)<\/w:comment>/gs)].map(([, inner]) => {
    const n = /w:id="(\d+)"/.exec(inner)[1], at = kind => xml.indexOf(`<w:commentRange${kind} w:id="${n}"/>`)
    return { by: /w:author="([^"]*)"/.exec(inner)[1], says: words(inner), on: at('Start') < 0 || at('End') < 0 ? null : words(xml.slice(at('Start'), at('End'))), marks: xml.split(`<w:commentReference w:id="${n}"/>`).length - 1, paragraph: [...inner.matchAll(/w14:paraId="(\w+)"/g)].at(-1)?.[1] }
  })
  const parents = new Map([...(await part('commentsExtended')).matchAll(/<w15:commentEx ([^>]*)>/g)].map(([, tag]) => [/paraId="(\w+)"/.exec(tag)[1], /paraIdParent="(\w+)"/.exec(tag)?.[1]]))
  return { words: words(xml), changes, comments: list.map(({ paragraph, ...rest }) => ({ ...rest, answers: list.find(other => other.paragraph && other.paragraph === parents.get(paragraph))?.says || '' })).sort((a, b) => a.says < b.says ? -1 : 1) }
}

preflight()
const server = await startServer(), browser = await launchBrowser(await loadPuppeteer()), failures = []
try {
  const page = await openEditor(browser, { clipboard: false })
  let receive
  const relay = createRelayExecutor({
    subscribe: handler => { receive = handler; return () => {} },
    send: ({ __lo, reqId, action, params: { bytes, ...params } }) => page.evaluate(async (a, q, b64) => {
      if (b64) q.bytes = Uint8Array.from(atob(b64), c => c.charCodeAt(0))
      const result = { ...await window.__loExecutor.executeCommand(a, q) }
      if (result.bytes) result.bytes = btoa(Array.from(new Uint8Array(result.bytes), c => String.fromCharCode(c)).join(''))
      return result
    }, action, params, bytes && Buffer.from(bytes).toString('base64'))
      .then(result => receive({ __lo, type: 'result', reqId, result: result.bytes ? { ...result, bytes: new Uint8Array(Buffer.from(result.bytes, 'base64')) } : result })),
  })
  const run = async (action, params) => {
    const result = await relay.executeCommand(action, params)
    assert.equal(result.success, true, action + ': ' + JSON.stringify(result).slice(0, 300))
    return result
  }
  const save = async () => (await run('export_document', { name: 'a.docx' })).bytes
  for (const [name, body, hadCopies, more] of FILES) {
    if (!name.includes(process.argv[2] || '')) continue
    let problem = '', took = []
    try {
      const source = await docx(p(r('正文第一段')) + body + p(r('最后一段')) + '<w:sectPr/>', more), given = await marks(source), none = name.startsWith('a ')
      const readOften = async (times, expected, what) => {
        for (let i = 1; i <= times; i++) {
          const from = Date.now()
          await run('get_document_text', { __agent: true })
          for (const action of ['get_review_context', 'get_completion_context']) await relay.executeCommand(action, { radius: 160 })   // they may have nothing to say here
          took.push(Date.now() - from)
          if (i < 10 || i % 10 === 0) {
            const now = await save()
            assert.deepEqual(await marks(now), expected, `${what}, ${i} times`)
            assert.deepEqual(await said(now), content, `the words, changes and comments, ${what}, ${i} times`)
          }
        }
      }
      await run('load_document', { name: 'a.docx', bytes: source })
      const opened = await save(), content = await said(source), first = await marks(opened), own = list => list.filter(mark => !mark.startsWith('_GoBack'))
      assert.deepEqual(await said(opened), content, 'the words, changes and comments, as opened')
      assert.deepEqual(own(first), own(given), "the user's bookmarks and the references to them, as opened")
      assert.equal(first.filter(mark => mark.startsWith('_GoBack:')).length, none ? 0 : 1, 'one _GoBack')
      assert.equal(first.length - own(first).length, none ? 0 : 1, 'and no copy of it')
      if (hadCopies) assert.ok(given.length > 60)
      await readOften(READS, first, 'read')
      const saved = await save()
      await run('load_document', { name: 'a.docx', bytes: saved })
      await readOften(10, first, 'opened again and read')
      const slowest = Math.max(...took.slice(-10)), before = Math.max(...took.slice(0, 10))
      assert.ok(slowest < 3 * before + 500, `no slower: ${before} ms at first, ${slowest} ms at last`)
    } catch (error) { problem = error.message }
    console.log(problem ? 'FAIL' : 'PASS', name, `(${took[0]} ms, then up to ${Math.max(...took)} ms)`)
    if (problem) { console.log(problem.slice(0, 600)); failures.push(name) }
  }
} finally { await browser.close(); server.close() }
if (failures.length) { console.error('\nFailed: ' + failures.join('; ')); process.exit(1) }
