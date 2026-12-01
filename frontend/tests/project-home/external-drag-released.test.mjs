// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#916：极小距离误拖时主进程发现左键已抬起，拒绝开原生拖拽会话（reason 'released'）。
// 那其实是一次手抖的点击：清掉拖拽态，但不弹「拖出失败」。两处调用方用同一判据。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { join, dirname } from 'node:path'
import { fileURLToPath } from 'node:url'
import { startExternalFileDrag } from '../../src/utils/fileLocalDrag.js'

const SRC = join(dirname(fileURLToPath(import.meta.url)), '../../src')

test('released 时清理拖拽态（HTML 拖拽已取消，不清就留着接收层）', async () => {
  let cleaned = 0
  const win = { addEventListener() {}, removeEventListener() {} }
  const res = await startExternalFileDrag({ id: 1, localPath: '/tmp/a.docx' }, {
    fs: { startDrag: () => Promise.resolve({ ok: false, reason: 'released' }) },
    event: { preventDefault() {} }, win, onCleanup: () => { cleaned++ },
  })
  assert.equal(res.reason, 'released')
  assert.equal(cleaned, 1)
})

test('资源管理器与暂存区：released 与 unsupported 一样不弹「拖出失败」', () => {
  for (const f of ['components/FileTree.vue', 'components/FileStagingArea.vue']) {
    assert.match(readFileSync(join(SRC, f), 'utf8'),
      /res\?\.ok === false && res\.reason !== 'unsupported' && res\.reason !== 'released'\)/, f)
  }
})
