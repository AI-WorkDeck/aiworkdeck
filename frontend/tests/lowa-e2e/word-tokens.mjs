#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2866 real-engine regression: in languages with spaces between words, AI edits are redlined by whole
// words. Before, "Either party may" → "Seller may" was shown as "EitheSeller party may".
//
// Run:  npm run test:lowa-word-tokens        (from frontend/)
// Prerequisites and env as run.mjs (dist/zetaoffice + engine + Chrome, see _boot.mjs).
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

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
  const rows = async () => ((await exec('debug_revisions')).redlines || []).map((r) => [r.type, r.text])
  const accepted = async () => (await exec('get_document_text', { __agent: true })).paragraphs.map((x) => x.text).join('|')
  const reset = async (text) => {
    await exec('set_track_changes', { on: false })
    await exec('ui_command', { name: 'select_all' })
    await exec('replace_selection', { text })
    await exec('goto', { type: 'end' })
    await exec('set_track_changes', { on: true })
  }
  const deleted = (rs) => rs.filter((r) => r[0] === 'Delete').map((r) => r[1]).sort()
  const inserted = (rs) => rs.filter((r) => r[0] === 'Insert').map((r) => r[1]).sort()

  const same = (a, b) => JSON.stringify(a) === JSON.stringify(b.slice().sort())
  const rewrite = async (label, from, to, del, ins) => {
    console.log('== ' + label + ' ==')
    await reset(from)
    const r = await exec('modify_paragraph', { index: 0, newText: to, __agent: true })
    check('modify_paragraph succeeded', r && r.success, JSON.stringify(r))
    const rs = await rows()
    check('struck: ' + del.join(' | '), same(deleted(rs), del), JSON.stringify(rs))
    check('inserted: ' + ins.join(' | '), same(inserted(rs), ins), JSON.stringify(rs))
    check('accepted text equals the rewrite', (await accepted()) === to, await accepted())
  }

  await rewrite('1) A rewritten phrase', 'Either party may terminate this Agreement at any time.', 'Seller may terminate this Agreement at any time.',
    ['Either party'], ['Seller'])
  await rewrite('2) Single words', 'Buyer shall pay Seller within thirty (30) days.', 'Purchaser shall pay Vendor within sixty (60) days.',
    ['Buyer', 'Seller', 'thirty', '30'], ['Purchaser', 'Vendor', 'sixty', '60'])
  await rewrite('3) French accents and Cyrillic', 'Le vendeur décide. Покупатель платит.', 'Le vendeur décidera. Продавец платит.',
    ['décide', 'Покупатель'], ['décidera', 'Продавец'])
  await rewrite('4) Chinese stays by character', '甲方应于三日内付款。', '乙方应于三日内付款。', ['甲'], ['乙'])

  console.log('== 5) find_replace, native replaceAll path and the one-by-one path ==')
  await reset('The Purchaser shall pay. The Purchaser shall inspect.')
  let fr = await exec('find_replace', { findText: 'The Purchaser shall', replaceText: 'The Purchasers shall', replaceAll: true, __agent: true })
  check('two replaced', fr && fr.success && fr.replaced === 2, JSON.stringify(fr))
  let rs = await rows()
  check('whole word both times', same(deleted(rs), ['Purchaser', 'Purchaser']) && same(inserted(rs), ['Purchasers', 'Purchasers']), JSON.stringify(rs))
  await reset('Buyer shall pay Seller.')
  fr = await exec('find_replace', { findText: 'Buyer shall pay Seller', replaceText: 'Purchaser shall pay Vendor', replaceAll: true, __agent: true })
  rs = await rows()
  check('two words, nothing between them', same(deleted(rs), ['Buyer', 'Seller']) && same(inserted(rs), ['Purchaser', 'Vendor']), JSON.stringify(rs))
  check('accepted text', (await accepted()) === 'Purchaser shall pay Vendor.', await accepted())
} finally {
  await browser.close()
  server.close()
}
console.log('\n' + passed + ' passed, ' + failed + ' failed')
process.exit(failed ? 1 : 0)
