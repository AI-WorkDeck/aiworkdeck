// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// zeta.js keeps the members of each UNO interface after reading them once (dev-board#3159). A proxy must carry the
// same members, in the same order and equally writable, as one built by reading everything through type reflection.
//   LOWA_ENGINE_DIR=<engine> node tests/lowa-e2e/proxy-members.mjs
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

preflight()
const DEBUG = `
  debug_proxy_members() {
    const shape = p => [p, p.$precise].map(o => Object.getOwnPropertyNames(o).filter(n => n !== '$precise').map(n => {
      const d = Object.getOwnPropertyDescriptor(o, n); return n + (d.get ? (d.set ? ':rw' : ':ro') : typeof d.value === 'function' ? '()' : ':v') }).join(' '));
    const make = { model: () => xModel.getCurrentController().getModel(), controller: () => xModel.getCurrentController(), window: () => xModel.getCurrentController().getFrame().getContainerWindow(),
      text: () => xModel.getText(), cursor: () => xModel.getText().createTextCursor(), bookmarks: () => xModel.getBookmarks(), undo: () => xModel.getUndoManager(), styles: () => xModel.getStyleFamilies(),
      enumeration: () => xModel.getText().createEnumeration(), paragraph: () => xModel.getText().createEnumeration().nextElement(), field: () => xModel.getTextFields().createEnumeration().nextElement(),
      redline: () => xModel.getRedlines().createEnumeration().nextElement(), broadcaster: () => context.getServiceManager() };
    const out = {};
    for (const k in make) { globalThis.__awdNoCache = true; const read = shape(make[k]()); globalThis.__awdNoCache = false; make[k](); const t = performance.now(), again = shape(make[k]()); out[k] = { read, again, ms: performance.now() - t }; }
    return { success: true, out };
  },
`
const patchServed = (url, content) => {
  let s = content.toString('utf8')
  const swap = (from, to) => { assert.ok(s.includes(from), url + ': anchor missing: ' + from); s = s.split(from).join(to) }
  if (url === '/office_thread.js') swap('const EXEC = {', 'const EXEC = {\n' + DEBUG)
  // Reference: with __awdNoCache every type is read again for every proxy.
  else if (url === '/zeta.js') swap('        const types = typeprov.getTypes();\n        typeprov.delete();\n        for', '        if (globalThis.__awdNoCache) for (const k of [...interfaces.keys()]) if (k !== \'com.sun.star.uno.XInterface\') interfaces.delete(k);\n        const types = typeprov.getTypes();\n        typeprov.delete();\n        for')
  else if (/^\/assets\/editor-.*\.js$/.test(url)) s = s.replace(/(['"`])get_hyperlink_at_cursor\1/, "$1get_hyperlink_at_cursor$1,$1debug_proxy_members$1")
  else return content
  return Buffer.from(s, 'utf8')
}
const W = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"', zip = new JSZip()
zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>')
zip.file('_rels/.rels', '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="r" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>')
zip.file('word/document.xml', `<w:document ${W}><w:body><w:p><w:bookmarkStart w:id="1" w:name="_Ref1"/><w:r><w:t>one</w:t></w:r><w:bookmarkEnd w:id="1"/><w:ins w:id="2" w:author="A" w:date="2026-01-01T00:00:00Z"><w:r><w:t>two</w:t></w:r></w:ins></w:p><w:p><w:r><w:fldChar w:fldCharType="begin"/></w:r><w:r><w:instrText> REF _Ref1 \\h </w:instrText></w:r><w:r><w:fldChar w:fldCharType="separate"/></w:r><w:r><w:t>one</w:t></w:r><w:r><w:fldChar w:fldCharType="end"/></w:r></w:p></w:body></w:document>`)
const bytes = [...await zip.generateAsync({ type: 'uint8array' })]

const server = await startServer({ patchServed }), browser = await launchBrowser(await loadPuppeteer())
try {
  const page = await openEditor(browser, { clipboard: false })
  const exec = (a, p = {}) => page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), a, p)
  assert.equal((await exec('load_document', { name: 'a.docx', bytes })).success, true)
  const r = await exec('debug_proxy_members')
  assert.equal(r.success, true, JSON.stringify(r))
  for (const [name, { read, again, ms }] of Object.entries(r.out)) {
    assert.ok(read[0].split(' ').length > 3, name + ': no members')
    assert.deepEqual(again, read, name)
    console.log('PASS', name, read[0].split(' ').length, 'members,', ms.toFixed(1), 'ms')
  }
  if (process.env.DUMP) (await import('node:fs')).writeFileSync(process.env.DUMP, JSON.stringify(Object.fromEntries(Object.entries(r.out).map(([k, v]) => [k, v.read])), null, 1))
} finally { await browser.close(); server.close() }
