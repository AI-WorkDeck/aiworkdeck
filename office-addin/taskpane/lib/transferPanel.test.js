// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * TransferPanel.vue 的拉取流程（dev-board#3005）：取出 <script setup> 换上假接口直接跑。
 *   node --test office-addin/taskpane/lib/transferPanel.test.js
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { computed, ref } from 'vue'

const source = fs.readFileSync(new URL('../components/TransferPanel.vue', import.meta.url), 'utf8')
const script = source.match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/import[\s\S]*?from\s+['"][^'"]+['"]\s*/g, '')
const flush = () => new Promise((resolve) => setTimeout(resolve, 5))
const FILE = { id: 'f1', name: 'a.docx', size: 22 }
const OTHER = { id: 'f2', name: 'b.docx', size: 33 }

function deferred() {
  let resolve
  const promise = new Promise((r) => { resolve = r })
  return { promise, resolve }
}

function panel(overrides = {}) {
  const pulls = []
  const saves = []
  const api = {
    computed, ref, watch: () => {}, onMounted: () => {}, defineEmits: () => {},
    defineProps: () => ({ settings: {}, projectId: '7', devices: [] }),
    t: (key) => key, errorText: (e) => e.message, transferPreset: ref(null), MAX_TRANSFER_BYTES: 1000,
    fetchQuote: async () => ({ creditsText: '0.02' }), createList: async () => 1,
    fetchTransfer: async () => ({ status: 'STAGED' }),
    createPull: async (_settings, body) => { pulls.push(body); return { id: pulls.length } },
    saveToProject: async (_settings, id) => { saves.push(id); return { name: 'a.docx', fileId: 1 } },
    createPush: async () => {}, cancelTransfer: async () => {}, newRequestId: () => 'r',
    pollUntil: async (fn) => { for (;;) { const r = await fn(); if (r) return r; await flush() } },
    fetchLocalProjectFiles: async () => [], ensureAddinDefaultProject: async () => ({ id: 9 }), toggleAttachedFile: () => {},
    ...overrides
  }
  const expose = 'return {selectPullFile,confirmPull,cancelPull,pullStage,pullBusy,pullSelectedFile,pullError}'
  return { pulls, saves, ...new Function(...Object.keys(api), `${script}\n${expose}`)(...Object.values(api)) }
}

test('正在传、正在存时再点文件或再确认都不起作用，不会发出第二笔拉取', async () => {
  const uploading = deferred()
  const saving = deferred()
  const p = panel({ fetchTransfer: () => uploading.promise, saveToProject: () => saving.promise })
  p.selectPullFile(FILE)
  await flush()
  const run = p.confirmPull()
  await flush()
  for (const [stage, next] of [['pulling', () => uploading.resolve({ status: 'STAGED' })], ['saving', () => saving.resolve({ name: 'a.docx', fileId: 1 })]]) {
    assert.equal(p.pullStage.value, stage)
    p.selectPullFile(FILE)
    p.selectPullFile(OTHER)
    await p.confirmPull()
    assert.equal(p.pullStage.value, stage)
    assert.equal(p.pullSelectedFile.value.id, FILE.id)
    assert.equal(p.pulls.length, 1)
    next()
    await flush()
  }
  await run
  assert.equal(p.pullStage.value, 'done')
  p.selectPullFile(OTHER)
  assert.equal(p.pullSelectedFile.value.id, OTHER.id)
})

test('锁住的是整组控件：电脑、项目、刷新清单、文件列表', () => {
  const pullTab = source.slice(0, source.indexOf('投送 ===='))
  assert.equal(pullTab.match(/<select [^>]*:disabled="pullBusy"/g).length, 2)
  assert.match(pullTab, /pullListStage === 'loading' \|\| pullBusy"\s+@click="fetchList"/)
  assert.match(pullTab, /:disabled="f\.size > MAX_TRANSFER_BYTES \|\| pullBusy"\s+@click="selectPullFile\(f\)"/)
})

test('同一份文件别处已经存好（DELIVERED）：照样去存，拿到同一份，不再干等', async () => {
  const p = panel({ fetchTransfer: async () => ({ status: 'DELIVERED' }) })
  p.selectPullFile(FILE)
  await flush()
  await p.confirmPull()
  assert.deepEqual(p.saves, [1])
  assert.equal(p.pullStage.value, 'done')
})

test('取消以后改拉别的文件：被取消的那一次查询回来，不改动正在进行的这一次', async () => {
  const first = deferred()
  const second = deferred()
  const p = panel({ fetchTransfer: (_settings, id) => (id === 1 ? first.promise : second.promise) })
  p.selectPullFile(FILE)
  await flush()
  const cancelled = p.confirmPull()
  await flush()
  await p.cancelPull()
  p.selectPullFile(OTHER)
  await flush()
  const running = p.confirmPull()
  await flush()
  first.resolve({ status: 'FAILED', error: 'cancelled' })
  await cancelled
  assert.equal(p.pullStage.value, 'pulling')
  assert.equal(p.pullError.value, '')
  second.resolve({ status: 'STAGED' })
  await running
  assert.deepEqual(p.saves, [2])
  assert.equal(p.pullStage.value, 'done')
})
