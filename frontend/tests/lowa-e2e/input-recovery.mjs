// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import os from 'node:os'
import JSZip from 'jszip'
import { once } from 'node:events'
import { fileURLToPath } from 'node:url'
import { preflight, startServer, launchBrowser, loadPuppeteer, openEditor, ORIGIN } from './_boot.mjs'
const repo = fileURLToPath(new URL('../../../', import.meta.url))

test('confirmed Calc text survives a killed browser; submit/save and Escape clear it', { timeout: 240000 }, async () => {
  preflight()
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-input-recovery-'))
  const profile = path.join(root, 'profile'), document = path.join(root, 'Synthetic.xlsx')
  const original = fs.readFileSync(path.join(repo, 'scripts/eval/fixtures/case-ledger.xlsx'))
  fs.writeFileSync(document, original)
  const blank = path.join(root, 'blank.html'); fs.writeFileSync(blank, '<!doctype html><title>Recovery check</title>')
  const server = await startServer({ extraFiles: {
    '/input-recovery.js': path.join(repo, 'frontend/src/utils/officeInputRecovery.js'), '/recovery.html': blank,
  }, patchServed: (url, bytes) => url.endsWith('/office_thread.js')
    ? fs.readFileSync(path.join(repo, 'frontend/src/zetaoffice/public/office_thread.js')) : bytes })
  let browser
  const launch = async () => browser = await launchBrowser(await loadPuppeteer(), { args: ['--enable-unsafe-swiftshader', '--user-data-dir=' + profile] })
  const kill = async () => { const child = browser.process(), exited = once(child, 'exit'); child.kill('SIGKILL'); await exited; browser = null }
  const readAfterRestart = async () => {
    await launch()
    const page = await browser.newPage(); await page.goto(ORIGIN + '/recovery.html')
    return page
  }
  const list = page => page.evaluate(async () => (await import('/input-recovery.js')).browserInputStore('synthetic-file').list())
  try {
    await launch()
    let page = await openEditor(browser, { clipboard: false })
    await page.evaluate(async bytes => {
      const { browserInputStore, createInputRecorder } = await import('/input-recovery.js')
      window.recoveryStore = browserInputStore('synthetic-file')
      window.recorder = createInputRecorder({ write: recoveryStore.write, fileName: 'Synthetic.xlsx' })
      window.recoveryEvents = []
      window.addEventListener('message', event => {
        if (event.data?.type) recoveryEvents.push({ type: event.data.type, code: event.data.code, message: event.data.message })
        if (event.origin === location.origin && event.data?.type === 'input-recovery') recorder.event(event.data.event)
      })
      await window.__loExecutor.executeCommand('load_document', { bytes, name: 'Synthetic.xlsx', fileType: 'xlsx', inputRecoveryContext: 'test-document' })
      await window.__loExecutor.executeCommand('sheet_select_range', { range: 'A20' })
      const input = document.querySelector('[data-lo-ime]') || document.querySelector('[data-lo-ime]')
      if (!input) throw Error('IME overlay missing')
      window.recoveryInput = input
      input.dispatchEvent(new CompositionEvent('compositionstart', { bubbles: true }))
      input.dispatchEvent(new InputEvent('input', { data: 'pinyin', inputType: 'insertCompositionText', isComposing: true, bubbles: true }))
      input.dispatchEvent(new CompositionEvent('compositionend', { data: '已上屏原文𠮷🙂', bubbles: true }))
    }, [...original])
    try { await page.waitForFunction(async () => (await recoveryStore.list())[0]?.text === '已上屏原文𠮷🙂', { timeout: 30000 }) }
    catch (error) { console.log(await page.evaluate(async () => ({ events: recoveryEvents, records: await recoveryStore.list(), inputCount: document.querySelectorAll('[data-lo-ime]').length }))); throw error }
    const kept = await list(page)
    // The installed engine rejects surrogate pairs; the complete confirmed input must still survive.
    assert.equal(kept[0].text, '已上屏原文𠮷🙂')
    assert.deepEqual(fs.readFileSync(document), original)
    await kill()
    page = await readAfterRestart()
    assert.equal((await list(page))[0].text, '已上屏原文𠮷🙂')
    assert.deepEqual(fs.readFileSync(document), original)
    assert.deepEqual(await page.evaluate(async () => (await import('/input-recovery.js')).browserInputStore('another-file').list()), [])
    // Reopening restores the text as a snippet only. Explicitly dismiss that old snippet.
    await page.evaluate(async record => {
      const store = (await import('/input-recovery.js')).browserInputStore('synthetic-file')
      await store.write({ action: 'discard', sessionId: record.sessionId, entryId: record.entryId, revision: record.revision })
    }, kept[0])
    await browser.close(); browser = null
    await launch(); page = await openEditor(browser, { clipboard: false })
    await page.evaluate(async bytes => {
      const { browserInputStore, createInputRecorder } = await import('/input-recovery.js')
      window.recoveryStore = browserInputStore('synthetic-file')
      window.recorder = createInputRecorder({ write: recoveryStore.write, fileName: 'Synthetic.xlsx' })
      window.addEventListener('message', e => { if (e.origin === location.origin && e.data?.type === 'input-recovery') recorder.event(e.data.event) })
      await __loExecutor.executeCommand('load_document', { bytes, name: 'Synthetic.xlsx', fileType: 'xlsx', inputRecoveryContext: 'test-second' })
      await __loExecutor.executeCommand('sheet_select_range', { range: 'A20' })
      window.recoveryInput = document.querySelector('[data-lo-ime]')
      recoveryInput.dispatchEvent(new InputEvent('input', { data: '提交后保存', inputType: 'insertText', bubbles: true }))
    }, [...original])
    await page.waitForFunction(async () => (await recoveryStore.list()).length === 1)
    await page.waitForFunction(() => recorder.snapshot() > 0)
    const location = await list(page); assert.equal(location[0].cell, 'A20'); assert.ok(location[0].sheet)
    await page.evaluate(() => recoveryInput.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true })))
    const exported = await page.evaluate(async () => {
      const result = await __loExecutor.executeCommand('export_document', { name: 'Synthetic.xlsx', fileType: 'xlsx' })
      if (!result.success) throw Error('export failed')
      return { bytes: [...result.bytes], through: recorder.snapshot(), verify: result.verify }
    })
    assert.equal(exported.verify?.pending, undefined)
    const packageBytes = await JSZip.loadAsync(Uint8Array.from(exported.bytes))
    const strings = await packageBytes.file('xl/sharedStrings.xml').async('string')
    assert.ok(strings.includes('提交后保存'), 'submitted text must actually be in the exported workbook')
    fs.writeFileSync(document, Buffer.from(exported.bytes))
    await page.evaluate(async through => { recorder.saved(through, 'ok'); await recorder.settled() }, exported.through)
    await kill(); page = await readAfterRestart(); assert.deepEqual(await list(page), [])
    await browser.close(); browser = null
    await launch(); page = await openEditor(browser, { clipboard: false })
    await page.evaluate(async bytes => {
      const { browserInputStore, createInputRecorder } = await import('/input-recovery.js')
      window.recoveryStore = browserInputStore('synthetic-file')
      window.recorder = createInputRecorder({ write: recoveryStore.write, fileName: 'Synthetic.xlsx' })
      window.addEventListener('message', e => { if (e.origin === location.origin && e.data?.type === 'input-recovery') recorder.event(e.data.event) })
      await __loExecutor.executeCommand('load_document', { bytes, name: 'Synthetic.xlsx', fileType: 'xlsx', inputRecoveryContext: 'test-third' })
      await __loExecutor.executeCommand('sheet_select_range', { range: 'A21' })
      window.recoveryInput = document.querySelector('[data-lo-ime]')
      recoveryInput.dispatchEvent(new InputEvent('input', { data: '放弃这段', inputType: 'insertText', bubbles: true }))
    }, [...fs.readFileSync(document)])
    await page.waitForFunction(async () => (await recoveryStore.list()).length === 1)
    await page.evaluate(() => recoveryInput.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true })))
    await page.waitForFunction(async () => (await recoveryStore.list()).length === 0)
    await kill(); page = await readAfterRestart(); assert.deepEqual(await list(page), [])
  } finally {
    await browser?.close(); server.closeAllConnections(); await new Promise(resolve => server.close(resolve))
  }
})

for (const shutdown of ['close', 'kill']) {
  test(`three committed cells are saved and the fourth input survives ${shutdown}`, { timeout: 120000 }, async () => {
    preflight()
    const root = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-committed-input-'))
    const profile = path.join(root, 'profile'), document = path.join(root, 'Synthetic.xlsx')
    const original = fs.readFileSync(path.join(repo, 'scripts/eval/fixtures/case-ledger.xlsx'))
    fs.writeFileSync(document, original)
    const server = await startServer({ extraFiles: {
      '/input-recovery.js': path.join(repo, 'frontend/src/utils/officeInputRecovery.js'),
    }, patchServed: (url, bytes) => url.endsWith('/office_thread.js')
      ? fs.readFileSync(path.join(repo, 'frontend/src/zetaoffice/public/office_thread.js')) : bytes })
    let browser
    const launch = async () => browser = await launchBrowser(await loadPuppeteer(), { args: ['--enable-unsafe-swiftshader', '--user-data-dir=' + profile] })
    try {
      await launch()
      let page = await openEditor(browser, { clipboard: false })
      await page.evaluate(async bytes => {
        const { browserInputStore, createInputRecorder } = await import('/input-recovery.js')
        window.recoveryStore = browserInputStore('four-cells')
        window.recorder = createInputRecorder({ write: recoveryStore.write, fileName: 'Synthetic.xlsx' })
        window.addEventListener('message', e => { if (e.origin === location.origin && e.data?.type === 'input-recovery') recorder.event(e.data.event) })
        await __loExecutor.executeCommand('load_document', { bytes, name: 'Synthetic.xlsx', fileType: 'xlsx', inputRecoveryContext: 'four-cells' })
      }, [...original])
      const values = ['第一格已确认', '第二格已确认', '第三格已确认', '第四格未按回车']
      for (let i = 0; i < values.length; i++) {
        await page.evaluate(async ({ row, text }) => {
          await __loExecutor.executeCommand('sheet_select_range', { range: 'A' + row })
          document.querySelector('[data-lo-ime]').dispatchEvent(new InputEvent('input', { data: text, inputType: 'insertText', bubbles: true }))
        }, { row: 20 + i, text: values[i] })
        await page.waitForFunction(async text => (await recoveryStore.list()).some(r => r.text === text) && recorder.snapshot() > 0, {}, values[i])
        if (i < 3) {
          await page.evaluate(() => document.querySelector('[data-lo-ime]').dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true })))
          await page.evaluate(() => __loExecutor.executeCommand('get_doc_kind', { settle: true }))
        }
      }
      const exported = await page.evaluate(async () => {
        const result = await __loExecutor.executeCommand('export_document', { name: 'Synthetic.xlsx', fileType: 'xlsx', saveSnapshotId: 1 })
        if (!result.success) throw Error('export failed')
        return { bytes: [...result.bytes], through: recorder.snapshot(), verify: result.verify }
      })
      assert.equal(exported.verify?.pending, true, 'fourth cell must still be unsubmitted at export')
      // Test-host publication; backend/host tests cover the real upload and guards separately.
      fs.writeFileSync(document, Buffer.from(exported.bytes))
      await page.evaluate(async through => { recorder.saved(through, 'pending'); await recorder.settled() }, exported.through)
      if (shutdown === 'kill') {
        const child = browser.process(), exited = once(child, 'exit'); child.kill('SIGKILL'); await exited
      } else await browser.close()
      browser = null
      await launch(); page = await openEditor(browser, { clipboard: false })
      const reopened = await page.evaluate(async bytes => {
        const records = await (await import('/input-recovery.js')).browserInputStore('four-cells').list()
        await __loExecutor.executeCommand('load_document', { bytes, name: 'Synthetic.xlsx', fileType: 'xlsx' })
        const cells = await __loExecutor.executeCommand('sheet_read_range', { range: 'A20:A23' })
        return { records, cells }
      }, [...fs.readFileSync(document)])
      assert.equal(reopened.cells.success, true)
      assert.deepEqual(reopened.cells.rows.slice(0, 3).map(row => row[0]), values.slice(0, 3))
      assert.equal(reopened.cells.rows[3][0], '', 'fourth text is not yet in the source workbook')
      assert.ok(reopened.records.some(record => record.text === values[3]), 'fourth text remains available to the recovery bar')
    } finally {
      await browser?.close(); server.closeAllConnections(); await new Promise(resolve => server.close(resolve))
    }
  })
}
