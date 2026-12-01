// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#1910：只有「当前用户自己从空白新建的 Word」装载时不开修订；其余一律照旧（worker 默认开）。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { isOwnBlankDraft, draftLoadOptions, resolveCurrentUserId } from '../../src/utils/ownBlankDraft.js'

const BLANK = '{"origin":"blank"}'

test('自己新建的空白稿：不开修订', () => {
  assert.deepEqual(draftLoadOptions({ userId: 7, metaJson: BLANK }, 7), { recordChanges: false })
  assert.deepEqual(draftLoadOptions({ userId: '7', metaJson: BLANK }, 7), { recordChanges: false })
})

test('同事建的空白稿 / 上传来的 / 别的来源元数据 / 身份未知：照旧（不传，worker 默认开）', () => {
  assert.deepEqual(draftLoadOptions({ userId: 8, metaJson: BLANK }, 7), {})
  assert.deepEqual(draftLoadOptions({ userId: 7, metaJson: null }, 7), {})
  assert.deepEqual(draftLoadOptions({ userId: 7, metaJson: '{"sourceUrl":"https://x"}' }, 7), {})
  assert.deepEqual(draftLoadOptions({ userId: 7, metaJson: 'not json' }, 7), {})
  assert.deepEqual(draftLoadOptions({ userId: 7, metaJson: BLANK }, null), {})
  assert.equal(isOwnBlankDraft(null, 7), false)
})

test('当前用户 id：缓存优先，缓存没有再问后端，都没有给 null', async () => {
  assert.equal(await resolveCurrentUserId({ readCached: () => ({ id: 3 }), fetchRemote: async () => ({ id: 9 }) }), 3)
  assert.equal(await resolveCurrentUserId({ readCached: () => null, fetchRemote: async () => ({ id: 9 }) }), 9)
  assert.equal(await resolveCurrentUserId({ readCached: () => ({}), fetchRemote: async () => { throw new Error('offline') } }), null)
})

test('LibreOfficeEditor 两条装载路径都带上这份判定', () => {
  const src = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
  const loads = src.match(/executeCommand\('load_document', \{ bytes, name, authorName[^}]*\}/g) || []
  assert.equal(loads.length, 2, loads.join('\n'))
  for (const call of loads) assert.match(call, /\.\.\.draftOptions/, call)
})
