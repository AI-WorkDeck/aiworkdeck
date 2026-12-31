// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { startServer, launchBrowser, loadPuppeteer, openEditor } from './_boot.mjs'
import { decryptOoxml, encryptOoxml } from '../../src/utils/officeEncryption.js'
import { isEncryptedOoxml } from '../../src/utils/editorLoadFailure.js'
import JSZip from 'jszip'

const worker = fs.readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url))
test('real editor export keeps the original password through the production sealing path; comment metadata is measured separately', async t => {
  const server = await startServer({ patchServed: (url, bytes) => {
    if (url.endsWith('/office_thread.js')) return Buffer.from(worker.toString().replace('const EXEC = {', `const EXEC = {
      debug_office_feature_stack() {
        const before = stackSave(), features = officeModelFeatures();
        return { success: true, features, stackUsed: before - stackSave() };
      },`));
    if (/^\/assets\/editor-.*\.js$/.test(url)) return Buffer.from(bytes.toString().replace(/(['"])get_hyperlink_at_cursor\1/, '$&,"debug_office_feature_stack"'));
    return bytes;
  } })
  const browser = await launchBrowser(await loadPuppeteer())
  try {
    const page = await openEditor(browser, { clipboard: false })
    const execute = (action, params = {}) => page.evaluate((action, params) => window.__loExecutor.executeCommand(action, params), action, params)
    await t.test('repeated save evidence across body, footnotes and endnotes consumes no native stack', async () => {
      const bytes = fs.readFileSync(new URL('../../../fixtures/contracts/revision-stress-notes.docx', import.meta.url))
      const loaded = await execute('load_document', { name: 'notes.docx', bytes: [...bytes], recordChanges: false })
      assert.equal(loaded.success, true)
      // dev-board#3142: Word is not counted while the file opens or is saved, only when asked, in slices
      assert.equal('officeFeatures' in loaded, false)
      const counted = await execute('get_office_features', { editSession: loaded.editSession, editGen: loaded.editGen })
      assert.equal(counted.success, true, 'nothing after opening counts as an edit')
      assert.ok(counted.officeFeatures.revisions > 0, 'the actual model contains revisions')
      assert.equal('officeFeatures' in await execute('export_document', { name: 'notes.docx', fileType: 'docx' }), false)
      for (let i = 0; i < 20; i++) {
        const result = await execute('debug_office_feature_stack')
        assert.equal(result.success, true)
        assert.deepEqual(result.features, counted.officeFeatures, 'save evidence keeps the same counts')
        assert.equal(result.stackUsed, 0, 'caught foreign-story comparisons must not consume WASM stack')
      }
    })
    for (const name of ['flexmark-table.docx', 'case-ledger.xlsx', 'case-report.pptx']) {
      await t.test(name + ' keeps its known password after editing', async () => {
        const fileType = path.extname(name).slice(1)
        const encrypted = new Uint8Array(fs.readFileSync(new URL('fixtures/encrypted/' + name, import.meta.url)))
        const { plain, session } = await decryptOoxml(encrypted, 'awd-0414')
        assert.equal((await execute('load_document', { name, fileType, bytes: [...plain], recordChanges: false })).success, true)
        const edited = fileType === 'docx' ? await execute('insert_at_cursor', { text: 'X' })
          : fileType === 'xlsx' ? await execute('sheet_write_cells', { startCell: 'H20', rows: [['X']] })
            : await execute('slide_add_text_box', { slideNumber: 1, text: 'X' })
        assert.equal(edited.success, true)
        const result = await execute('export_document', { name, fileType }); assert.equal(result.success, true)
        const exported = Uint8Array.from(Object.values(result.bytes))
        const stored = await encryptOoxml(exported, session)
        assert.equal(isEncryptedOoxml(stored, name), true)
        assert.deepEqual((await decryptOoxml(stored, 'awd-0414')).plain, exported)
      })
    }
    await t.test('deleting a spreadsheet comment changes actual model evidence before export', async () => {
      const name = 'cell-note.xlsx'
      const bytes = fs.readFileSync(new URL('fixtures/office-review-2758/' + name, import.meta.url))
      const loaded = await execute('load_document', { name, fileType: 'xlsx', bytes: [...bytes] })
      assert.equal(loaded.success, true); assert.equal(loaded.officeFeatures.comments, 1)
      const list = await execute('sheet_get_comments')
      assert.equal((await execute('sheet_delete_comment', { cell: list.comments[0].cell })).success, true)
      const exported = await execute('export_document', { name, fileType: 'xlsx' })
      assert.equal(exported.success, true); assert.equal(exported.officeFeatures.comments, 0)
    })
    await t.test('resolved state and reply relationship survive or are named distinctly', async () => {
      const name = 'comments-thread.docx'
      const source = fs.readFileSync(new URL('fixtures/office-review-2758/' + name, import.meta.url))
      assert.equal((await execute('load_document', { name, fileType: 'docx', bytes: [...source], recordChanges: false })).success, true)
      assert.equal((await execute('insert_at_cursor', { text: 'X' })).success, true)
      const result = await execute('export_document', { name, fileType: 'docx' }); assert.equal(result.success, true)
      const exported = Uint8Array.from(Object.values(result.bytes)), zip = await JSZip.loadAsync(exported)
      const extended = await zip.file('word/commentsExtended.xml')?.async('string') || ''
      const resolved = [...extended.matchAll(/(?:\w+:)?done="(?:1|true)"/g)].length
      const replies = [...extended.matchAll(/(?:\w+:)?paraIdParent=/g)].length
      console.log('COMMENT_METADATA', JSON.stringify({ resolved, replies }))
      if (process.env.OFFICE_REVIEW_OUT) {
        fs.mkdirSync(process.env.OFFICE_REVIEW_OUT, { recursive: true })
        fs.writeFileSync(path.join(process.env.OFFICE_REVIEW_OUT, name), exported)
      }
      assert.equal(resolved, 1, 'the resolved state survives')
      assert.equal(replies, 1, 'the anchored reply relationship survives')
      const comments = await zip.file('word/comments.xml').async('string')
      assert.equal([...comments.matchAll(/<w:comment\s/g)].length, 2, 'both comment texts survive')
    })
  } finally { await browser.close(); server.closeAllConnections(); server.close() }
})
