// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 巡检 1202-2130：批量复制与「移动到…」弹出同一个只写「选择文件夹」的框，看不出是复制还是移动；
// 状态栏英文「2 file changed」缺复数。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const src = readFileSync(new URL('../../src/components/FileTree.vue', import.meta.url), 'utf8')
const head = src.indexOf('    folderSelectorTitle() {')
const body = src.slice(head + '    folderSelectorTitle() {'.length, src.indexOf('\n    },\n', head))
const title = new Function(body)
const vm = (pendingBatchAction, extra = {}) => ({
  pendingBatchAction, contextActionIds: null, normalizedCheckedIds: () => [1, 2],
  $t: (k, p) => (p ? `${k}${JSON.stringify(p)}` : k), ...extra,
})

test('the folder dialog says whether it copies or moves, and how many', () => {
  assert.equal(title.call(vm('copy')), 'fileTree.copyToTitle{"count":2}')
  assert.equal(title.call(vm('move', { contextActionIds: [9] })), 'fileTree.moveToTitle{"count":1}')
  assert.equal(title.call(vm(null)), 'fileTree.selectFolder')
  assert.match(src, /<text class="awd-dialog-title">\{\{ folderSelectorTitle \}\}<\/text>/)
})

test('English "N files changed since the last version" has a plural form and says what it counts', async () => {
  const { default: version } = await import('../../src/locales/en-US/version.js')
  assert.deepEqual(version.pendingFileCount.split(' | '), ['{count} file changed since the last version', '{count} files changed since the last version'])
})
