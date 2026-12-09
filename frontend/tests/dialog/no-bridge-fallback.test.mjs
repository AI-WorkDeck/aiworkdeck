// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// When the in-app dialog (AwdDialog) can't mount — or its bridge never installs — uni.showModal /
// showActionSheet must fall back to uni's own dialog, never resolve as a cancel the user never saw.
// Business plugins (plugin-app) install the same bridge as the host.

import { test } from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { createModalInvoke, createSheetInvoke } from '../../src/utils/dialogCore.js'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const FRONTEND = path.resolve(HERE, '../..')
const read = (rel) => fs.readFileSync(path.join(FRONTEND, rel), 'utf8')
const tr = (k) => k
const flush = () => new Promise((r) => setTimeout(r, 0))

test('dialog host cannot mount: showModal lets uni show its own modal, no silent cancel', async () => {
  let shown = 0
  const calls = []
  const invoke = createModalInvoke(() => { shown++; return Promise.resolve({ confirm: false }) }, tr, () => false)
  const ret = invoke({ title: 'Delete Task', content: 'x', success: (r) => calls.push(r), complete: (r) => calls.push(r) })
  await flush()
  assert.equal(ret, true) // uni-h5 queue(): true = continue with the native modal
  assert.equal(shown, 0)
  assert.deepEqual(calls, []) // uni's own modal answers the callbacks later
})

test('dialog host cannot mount: showActionSheet falls back the same way', async () => {
  let shown = 0
  const invoke = createSheetInvoke(() => { shown++; return Promise.resolve({ tapIndex: 0 }) }, tr, () => false)
  assert.equal(invoke({ itemList: ['A', 'B'] }), true)
  await flush()
  assert.equal(shown, 0)
})

test('dialog host mounts: the bridge takes over (native modal suppressed)', async () => {
  let shown = 0
  const invoke = createModalInvoke(() => { shown++; return Promise.resolve({ confirm: true }) }, tr, () => true)
  assert.equal(invoke({ title: 'T' }), false)
  assert.equal(shown, 1)
})

test('bridge wiring: dialog.js checks the host before taking over; install failure leaves uni alone', () => {
  const src = read('src/utils/dialog.js')
  assert.match(src, /createModalInvoke\(showDialog, t, ensureHost\)/)
  assert.match(src, /createSheetInvoke\(showSheet, t, ensureHost\)/)
  // addInterceptor failure is caught, so uni's own dialogs keep working.
  assert.match(src, /try \{\s*uni\.addInterceptor\('showModal'[\s\S]*?\} catch \(e\)/)
})

test('business plugins install the bridge (plugin-app/main.js)', () => {
  const src = read('plugin-app/main.js')
  assert.match(src, /import \{ installUniDialogBridge \} from '@\/utils\/dialog\.js'/)
  assert.match(src, /installUniDialogBridge\(\)/)
})
