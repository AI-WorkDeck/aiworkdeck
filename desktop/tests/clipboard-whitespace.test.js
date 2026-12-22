// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 剪贴板历史原文照存：首尾的制表符/空格是表格的空列与缩进，不能被 trim 掉；trim() 只用来判空。
// 三处入口都要守住：主进程轮询（clipboard-watch.js）、copy/cut 键推送（main.js emitClipboard）、
// 前端记录（clipboardBridge.js recordClipboardOnce）。只改一处，产品里照样丢列。
const test = require('node:test')
const assert = require('node:assert')
const fs = require('node:fs')
const path = require('node:path')
const { createClipboardPoller } = require('../main/clipboard-watch')

function textBoard() {
  const board = { text: 'start' }
  let fp = ''
  const pushed = []
  const poller = createClipboardPoller({
    platform: 'win32',
    clipboard: { read: async () => [{ types: ['text/plain'], getType: async () => new Blob([board.text]) }] },
    fingerprint: { get: () => fp, set: (v) => { fp = v } },
    onImage() {}, onFile() {}, onText: (t) => pushed.push(t),
  })
  return { board, pushed, poller }
}

test('轮询：表格行首尾空列与缩进原样推送，只差首尾空白的第二次复制也会记录', async () => {
  const { board, pushed, poller } = textBoard()
  await poller.tick(true)
  board.text = '\t甲\t乙\t'; await poller.tick(false)
  board.text = '甲\t乙'; await poller.tick(false)
  board.text = '甲\t乙'; await poller.tick(false)
  board.text = '    缩进的第一行\n第二行'; await poller.tick(false)
  assert.deepStrictEqual(pushed, ['\t甲\t乙\t', '甲\t乙', '    缩进的第一行\n第二行'])
})

test('轮询：纯空白仍然不记录', async () => {
  const { board, pushed, poller } = textBoard()
  await poller.tick(true)
  board.text = '   \n\t'; await poller.tick(false)
  assert.deepStrictEqual(pushed, [])
})

test('main.js emitClipboard 与 clipboardBridge 不再在保存前 trim 原文', () => {
  const main = fs.readFileSync(path.join(__dirname, '../main/main.js'), 'utf8')
  const emit = main.slice(main.indexOf('function emitClipboard('), main.indexOf('function emitClipboard(') + 900)
  assert.match(emit, /const t = String\(text \|\| ''\)\s*\n/)
  assert.match(emit, /if \(!t\.trim\(\)\) return/)
  const bridge = fs.readFileSync(path.join(__dirname, '../../frontend/src/pages/project-overview/clipboardBridge.js'), 'utf8')
  const normal = bridge.slice(bridge.indexOf('// 2. Normal Text Logic'), bridge.indexOf('saveClipboardText(t)'))
  assert.ok(normal.length > 0)
  assert.doesNotMatch(normal, /\)\.trim\(\)\s*$/m, 'Normal Text Logic must not store a trimmed copy')
  assert.doesNotMatch(normal, /=\s*\((rawText|latest) \|\| ''\)\.trim\(\)/)
  assert.match(normal, /if \(!t\.trim\(\)\) return null/)
})
