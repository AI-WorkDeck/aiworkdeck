// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test, before, after } from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import path from 'node:path'
import http from 'node:http'
import { fileURLToPath } from 'node:url'
import { loadPuppeteer, CHROME, CHROME_BASE_ARGS } from './_boot.mjs'

let server, browser, puppeteer, profile, origin
const modulePath = fileURLToPath(new URL('../../src/utils/officeRecoveryDrafts.js', import.meta.url))
const launch = () => puppeteer.launch({ executablePath: CHROME, headless: true, userDataDir: profile, args: CHROME_BASE_ARGS })
async function page() {
  const page = await browser.newPage()
  await page.goto(origin)
  await page.evaluate(async () => { window.drafts = await import('/drafts.js') })
  return page
}

before(async () => {
  const temporary = process.env.TMPDIR || path.resolve('target/office-recovery-tests')
  await fs.mkdir(temporary, { recursive: true })
  profile = await fs.mkdtemp(path.join(temporary, 'office-recovery-'))
  server = http.createServer(async (request, response) => {
    if (request.url === '/drafts.js') {
      try { response.writeHead(200, { 'Content-Type': 'text/javascript' }); response.end(await fs.readFile(modulePath)) }
      catch { response.end('throw new Error("Recovery draft module is not implemented")') }
    } else { response.writeHead(200, { 'Content-Type': 'text/html' }); response.end('<!doctype html><title>Synthetic recovery test</title>') }
  })
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
  origin = `http://127.0.0.1:${server.address().port}`
  puppeteer = await loadPuppeteer()
  browser = await launch()
})

after(async () => {
  await browser?.close().catch(() => {})
  await new Promise(resolve => server?.close(resolve))
  if (profile) await fs.rm(profile, { recursive: true, force: true })
})

test('a completed draft survives closing and reopening its window', async () => {
  let p = await page()
  await p.evaluate(() => drafts.writeOfficeDraft({ key: 'window/session', scope: 'window', revision: 1,
    sourceSha256: 'original', fileName: 'contract.docx', bytes: Uint8Array.of(0, 255, 42) }))
  await p.close()
  p = await page()
  const result = await p.evaluate(async () => { const value = await drafts.readOfficeDraft('window/session'); return { ...value, bytes: [...value.bytes] } })
  assert.deepEqual(result.bytes, [0, 255, 42])
  assert.equal(result.sourceSha256, 'original')
  await p.close()
})

test('older saves and acknowledgements cannot replace or remove newer pending text', async () => {
  const p = await page()
  const result = await p.evaluate(async () => {
    await drafts.writeOfficeDraft({ key: 'ordered/session', scope: 'ordered', revision: 2, bytes: Uint8Array.of(2) })
    await drafts.writeOfficeDraft({ key: 'ordered/session', scope: 'ordered', revision: 1, bytes: Uint8Array.of(1) })
    const removedOld = await drafts.removeOfficeDraft('ordered/session', 1)
    const current = await drafts.readOfficeDraft('ordered/session')
    const removedCurrent = await drafts.removeOfficeDraft('ordered/session', 2)
    return { removedOld, bytes: [...current.bytes], removedCurrent, final: await drafts.readOfficeDraft('ordered/session') }
  })
  assert.deepEqual(result, { removedOld: false, bytes: [2], removedCurrent: true, final: null })
  await p.close()
})

test('recovery lists are separated by account and file scope', async () => {
  const p = await page()
  const result = await p.evaluate(async () => {
    await drafts.writeOfficeDraft({ key: 'account-a/file/session', scope: 'account-a/file', revision: 1, bytes: Uint8Array.of(1) })
    await drafts.writeOfficeDraft({ key: 'account-b/file/session', scope: 'account-b/file', revision: 1, bytes: Uint8Array.of(2) })
    return (await drafts.listOfficeDrafts('account-a/file')).map(value => value.key)
  })
  assert.deepEqual(result, ['account-a/file/session'])
  await p.close()
})

test('the acknowledged draft survives a killed browser process', async () => {
  const p = await page()
  await p.evaluate(() => drafts.writeOfficeDraft({ key: 'crash/session', scope: 'crash', revision: 1, bytes: Uint8Array.of(9, 8, 7) }))
  const process = browser.process()
  const exited = new Promise(resolve => process.once('exit', resolve))
  process.kill('SIGKILL')
  await exited
  browser = await launch()
  const reopened = await page()
  assert.deepEqual(await reopened.evaluate(async () => [...(await drafts.readOfficeDraft('crash/session')).bytes]), [9, 8, 7])
  await reopened.close()
})


test('the same revision cannot replace bytes already covered by an acknowledgement', async () => {
  const p = await page()
  const result = await p.evaluate(async () => {
    await drafts.writeOfficeDraft({ key: 'same-revision/session', scope: 'same-revision', revision: 1, bytes: Uint8Array.of(1) })
    const replaced = await drafts.writeOfficeDraft({ key: 'same-revision/session', scope: 'same-revision', revision: 1, bytes: Uint8Array.of(2) })
    return { replaced, bytes: [...(await drafts.readOfficeDraft('same-revision/session')).bytes] }
  })
  assert.deepEqual(result, { replaced: false, bytes: [1] })
  await p.close()
})
