#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2866 real-engine regression: an AI edit of a word must not lose what the word holds. A whole word is
// replaced only when it is one plain piece of text; with half-word bold, a link, a footnote, a bookmark, a comment or
// someone else's revision in it, only the letters that differ are changed. Each document is edited, exported,
// reopened, all revisions accepted / rejected, exported again, and read in the DOCX itself.
//
// Run:  npm run test:lowa-word-objects        (from frontend/)
// Prerequisites and env as run.mjs (dist/zetaoffice + engine + Chrome, see _boot.mjs).
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
const R = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships'
const PKG = 'http://schemas.openxmlformats.org/package/2006/'
const run = (text, props) => '<w:r>' + (props ? '<w:rPr>' + props + '</w:rPr>' : '') + '<w:t xml:space="preserve">' + text + '</w:t></w:r>'
const mark = (inner) => '<w:bookmarkStart w:id="7" w:name="ExistingBookmark"/>' + inner + '<w:bookmarkEnd w:id="7"/>'
const comment = (inner) => '<w:commentRangeStart w:id="4"/>' + inner + '<w:commentRangeEnd w:id="4"/><w:r><w:commentReference w:id="4"/></w:r>'
const link = (inner) => '<w:hyperlink r:id="rIdLink">' + inner + '</w:hyperlink>'
const note = '<w:r><w:footnoteReference w:id="1"/></w:r>'
async function docx(body) {
  const z = new JSZip()
  const type = (f) => '<Override PartName="/word/' + f + '.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.' + (f === 'document' ? 'document.main' : f) + '+xml"/>'
  z.file('[Content_Types].xml', '<Types xmlns="' + PKG + 'content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/>' + ['document', 'comments', 'footnotes'].map(type).join('') + '</Types>')
  z.file('_rels/.rels', '<Relationships xmlns="' + PKG + 'relationships"><Relationship Id="rId1" Type="' + R + '/officeDocument" Target="word/document.xml"/></Relationships>')
  z.file('word/_rels/document.xml.rels', '<Relationships xmlns="' + PKG + 'relationships"><Relationship Id="rIdLink" Type="' + R + '/hyperlink" Target="https://example.invalid/contract" TargetMode="External"/><Relationship Id="rIdC" Type="' + R + '/comments" Target="comments.xml"/><Relationship Id="rIdF" Type="' + R + '/footnotes" Target="footnotes.xml"/></Relationships>')
  z.file('word/document.xml', '<w:document xmlns:w="' + W + '" xmlns:r="' + R + '"><w:body><w:p>' + body + '</w:p></w:body></w:document>')
  z.file('word/comments.xml', '<w:comments xmlns:w="' + W + '"><w:comment w:id="4" w:author="Original Reviewer"><w:p>' + run('Comment to retain') + '</w:p></w:comment></w:comments>')
  z.file('word/footnotes.xml', '<w:footnotes xmlns:w="' + W + '"><w:footnote w:id="1"><w:p>' + run('Footnote to retain') + '</w:p></w:footnote></w:footnotes>')
  return [...await z.generateAsync({ type: 'uint8array' })]
}
// The body as one line: *bold*, <link>, [bookmark:name …], {comment …}, ^ footnote, +inserted(author)+, -deleted(author)-
async function read(bytes) {
  const z = await JSZip.loadAsync(bytes)
  const xml = await z.file('word/document.xml').async('string')
  const names = {}
  let out = '', bold = false, inRun = false
  for (const m of xml.slice(xml.indexOf('<w:body')).matchAll(/<(\/?)([\w:]+)([^>]*?)(\/?)>([^<]*)/g)) {
    const [, close, tag, attrs, self, text] = m
    const at = (n) => (attrs.match(new RegExp('w:' + n + '="([^"]*)"')) || [])[1]
    if (tag === 'w:r') { inRun = !close; bold = false }
    else if (tag === 'w:b' && inRun) bold = !/w:val="(false|0)"/.test(attrs)
    else if ((tag === 'w:t' || tag === 'w:delText') && !close && !self) out += bold ? '*' + text + '*' : text
    else if (tag === 'w:hyperlink') out += close ? '>' : '<'
    else if (tag === 'w:bookmarkStart') { names[at('id')] = at('name'); out += '[' + at('name') + ':' }
    else if (tag === 'w:bookmarkEnd') out += ']'
    else if (tag === 'w:commentRangeStart') out += '{'
    else if (tag === 'w:commentRangeEnd') out += '}'
    else if (tag === 'w:footnoteReference') out += '^'
    else if (tag === 'w:ins') out += close ? '+' : '+' + at('author') + ':'
    else if (tag === 'w:del') out += close ? '-' : '-' + at('author') + ':'
  }
  const part = async (f) => { const p = z.file('word/' + f); return p ? p.async('string') : '' }
  return {
    body: out.replaceAll('**', ''),
    link: /Target="https:\/\/example\.invalid\/contract"/.test(await part('_rels/document.xml.rels')),
    comment: (await part('comments.xml')).includes('Comment to retain'),
    note: (await part('footnotes.xml')).includes('Footnote to retain')
  }
}

const B = '<w:b/>'
const old = '<w:ins w:id="5" w:author="Original Reviewer" w:date="2026-12-20T10:00:00Z">' + run('e') + '</w:ins>'
// [name, body, from, to, body as loaded, after accept all, after reject all (the loaded one unless given), whole words struck]
const CASES = [
  ['half-word bold', run('Buy', B) + run('er pays.'), 'Buyer', 'Buyers', '*Buy*er pays.', '*Buy*ers pays.'],
  ['link on half a word', link(run('Buy')) + run('er pays.'), 'Buyer', 'Buyers', '<Buy>er pays.', '<Buy>ers pays.'],
  ['bookmark on half a word', run('Buy') + mark(run('er')) + run(' pays.'), 'Buyer', 'Buyers', 'Buy[ExistingBookmark:er] pays.', 'Buy[ExistingBookmark:er]s pays.'],
  ['comment on half a word', run('Buy') + comment(run('er')) + run(' pays.'), 'Buyer', 'Buyers', 'Buy{er} pays.', 'Buy{ers} pays.'],
  ['footnote in the word', run('Buy') + note + run('er pays.'), 'er pays', 'ers pays', 'Buy^er pays.', 'Buy^ers pays.'],
  ["someone else's revision in the word", run('Buy') + old + run('r pays.'), 'Buyer', 'Buyers', 'Buy+Original Reviewer:e+r pays.', 'Buyers pays.', 'Buyr pays.'],
  // The object only touches the word
  ['bookmark on the whole word', mark(run('Buyer')) + run(' pays.'), 'Buyer', 'Boyer', '[ExistingBookmark:Buyer] pays.', '[ExistingBookmark:Boyer] pays.'],
  ['comment on the whole word', comment(run('Buyer')) + run(' pays.'), 'Buyer', 'Boyer', '{Buyer} pays.', '{Boyer} pays.'],
  ['link on the whole word', link(run('Buyer')) + run(' pays.'), 'Buyer', 'Boyer', '<Buyer> pays.', '<Boyer> pays.'],
  ['footnote behind the word', run('The Buyer') + note + run(' pays.'), 'Buyer', 'Boyer', 'The Buyer^ pays.', 'The Boyer^ pays.'],
  ['word right behind a comment', comment(run('The ')) + run('Buyer pays.'), 'Buyer', 'Cuyer', '{The }Buyer pays.', '{The }Cuyer pays.'],
  ['bookmark at a place before the word', run('The ') + mark('') + run('Buyer pays.'), 'Buyer', 'Boyer', 'The [ExistingBookmark:]Buyer pays.', 'The [ExistingBookmark:]Boyer pays.'],
  ['bookmark at the end of the paragraph', run('The Buyer') + mark(''), 'Buyer', 'Boyer', 'The Buyer[ExistingBookmark:]', 'The Boyer[ExistingBookmark:]'],
  ['comment that ends with the paragraph', run('The ') + comment(run('Buyer')), 'Buyer', 'Boyer', 'The {Buyer}', 'The {Boyer}'],
  // Plain words are still changed whole, also next to such a word and inside a longer bold or linked text
  ['plain word', run('The Buyer pays.'), 'Buyer', 'Boyer', 'The Buyer pays.', 'The Boyer pays.', null, ['Buyer']],
  ['plain word inside bold text', run('The Buyer pays.', B), 'Buyer', 'Boyer', '*The Buyer pays.*', '*The Boyer pays.*', null, ['Buyer']],
  ['plain word inside a link', link(run('The Buyer pays')) + run('.'), 'Buyer', 'Boyer', '<The Buyer pays>.', '<The Boyer pays>.', null, ['Buyer']],
  ['plain word behind a comment', comment(run('Paid')) + run(' by the Buyer now.'), 'Buyer', 'Boyer', '{Paid} by the Buyer now.', '{Paid} by the Boyer now.', null, ['Buyer']],
  ['plain word in a sentence with a footnote', run('Paid') + note + run(' by the Buyer now.'), 'Buyer', 'Boyer', 'Paid^ by the Buyer now.', 'Paid^ by the Boyer now.', null, ['Buyer']]
]

preflight()
const puppeteer = await loadPuppeteer()
const server = await startServer({})
let passed = 0, failed = 0
function check(label, cond, detail) {
  if (cond) { passed++; console.log('  PASS ' + label) }
  else { failed++; console.log('  FAIL ' + label + (detail ? '  [' + detail + ']' : '')) }
}
const browser = await launchBrowser(puppeteer)
try {
  const page = await openEditor(browser, { clipboard: false })
  const exec = (a, p) => page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2 || {}), a, p)
  const load = async (bytes) => { const r = await exec('load_document', { name: 'word.docx', bytes }); if (r.kind !== 'writer') throw new Error(JSON.stringify(r)) }
  const save = async () => { const r = await exec('export_document', { name: 'word.docx' }); if (!r.bytes) throw new Error(JSON.stringify(r)); return Array.isArray(r.bytes) ? r.bytes : Object.values(r.bytes) }
  const text = async () => (await exec('get_document_text', { __agent: true })).paragraphs[0].text
  for (const way of ['modify_paragraph', 'find_replace']) {
    for (const [name, body, from, to, loaded, accepted, rejected, struck] of CASES) {
      console.log('== ' + way + ': ' + name + ' ==')
      await load(await docx(body))
      const before = await read(await save())
      check('loaded', before.body === loaded, before.body)
      const was = await text()
      await exec('set_track_changes', { on: true })
      const r = way === 'modify_paragraph'
        ? await exec(way, { index: 0, newText: was.replace(from, to), __agent: true })
        : await exec(way, { findText: from, replaceText: to, replaceAll: true, __agent: true })
      check('edited', r && r.success && (await text()) === was.replace(from, to), JSON.stringify(r) + ' ' + (await text()))
      if (struck) {
        const del = ((await exec('debug_revisions')).redlines || []).filter((x) => x.type === 'Delete').map((x) => x.text)
        check('whole word struck', JSON.stringify(del) === JSON.stringify(struck), JSON.stringify(del))
      }
      const edited = await save()
      for (const [action, want] of [['accept', accepted], ['reject', rejected || loaded]]) {
        // A revision inside a link loses the link behind it when the engine saves a DOCX (dev-board#2881, also without
        // this change), so those are resolved in the document as edited, not reopened.
        const inLink = /whole word|inside a link/.test(name) && body.startsWith(link('').slice(0, 12))
        if (!inLink) await load(edited)
        else if (action === 'reject') {
          await load(await docx(body))
          await exec('set_track_changes', { on: true })
          await exec('modify_paragraph', { index: 0, newText: was.replace(from, to), __agent: true })
        }
        await exec('resolve_all_revisions', { action })
        const after = await read(await save())
        if (inLink) after.body = after.body.replaceAll('><', '') // one link, saved in pieces
        check(action + ' all: ' + want, after.body === want, after.body)
        check(action + ' all: link, comment and note still there', ['link', 'comment', 'note'].every((k) => after[k] === before[k]), JSON.stringify([before, after]))
      }
    }
  }
} finally {
  await browser.close()
  server.close()
}
console.log('\n' + passed + ' passed, ' + failed + ' failed')
process.exit(failed ? 1 : 0)
