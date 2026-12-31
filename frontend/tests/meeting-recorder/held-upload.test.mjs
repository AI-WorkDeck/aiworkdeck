// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 录音分段传不上去时（dev-board#3198）：不断录、不丢段；自动再传有上限、间隔拉长；到上限后可以手动再传，
// 停止录音时也再试；补传按原位置，第一笔其实已经存上时位置也不乱。真跑引擎，只有服务器是假的。
import { test, beforeEach, afterEach } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, writeFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import * as stubs from './stubs.mjs'

const realSetTimeout = globalThis.setTimeout
const stubsUrl = new URL('./stubs.mjs', import.meta.url).href
let server, waits, recorder, built = 0

async function engine() {
  const src = readFileSync(new URL('../../src/utils/meetingRecorder.js', import.meta.url), 'utf8')
    .replace(/\/\/ #ifndef H5[\s\S]*?\/\/ #endif/g, '')
    .replace(/from '@\/utils\/meetingRecorderStatus\.js'/, `from '${new URL('../../src/utils/meetingRecorderStatus.js', import.meta.url).href}'`)
    .replace(/from '(vue|@\/[^']+)'/g, `from '${stubsUrl}'`)
  const out = join(tmpdir(), `meeting-recorder-held-${process.pid}-${++built}.mjs`)
  writeFileSync(out, src, 'utf8')
  try { return await import(out) } finally { rmSync(out) }
}

beforeEach(() => {
  waits = []
  // answer(part) → HTTP status；stores=false 表示服务器没收下
  server = { sent: [], stored: 0, answer: () => 200, stores: true }
  Object.defineProperty(globalThis, 'navigator', {
    value: { mediaDevices: { getUserMedia: async () => ({ getTracks: () => [] }) } }, configurable: true, writable: true,
  })
  globalThis.MediaRecorder = class {
    constructor() { this.state = 'recording'; recorder = this }
    start() {}
    stop() { this.state = 'inactive'; this.onstop?.() }
    static isTypeSupported() { return false }
  }
  globalThis.XMLHttpRequest = class {
    constructor() { this.h = {} }
    open() {} abort() {}
    setRequestHeader(k, v) { this.h[k] = v }
    send(blob) {
      const part = { offset: Number(this.h['X-File-Offset']), size: blob.size, total: this.h['X-File-Total-Size'] }
      server.sent.push(part)
      this.status = server.answer(part)
      if (this.status === 200 || server.stores) server.stored = Math.max(server.stored, part.offset + part.size)
      queueMicrotask(() => this.onload())
    }
  }
  // 只压缩等待，记下每次等多久；60 秒的上传超时不放行
  globalThis.setTimeout = (fn, ms, ...rest) => {
    if (ms === 60000 && server.freeze) { waits.push(ms); return 0 }
    if (ms >= 1000 && ms <= 60000) { waits.push(ms); return realSetTimeout(fn, 1, ...rest) }
    return ms > 60000 ? 0 : realSetTimeout(fn, ms, ...rest)
  }
})
afterEach(() => { globalThis.setTimeout = realSetTimeout; stubs.setXhrError(null) })

const until = async (ok, what) => {
  const end = Date.now() + 5000
  while (!ok()) { if (Date.now() > end) assert.fail('等不到：' + what); await new Promise((r) => realSetTimeout(r, 2)) }
}
const record = (size) => recorder.ondataavailable({ data: { size } })

test('录音中到上限：停下、间隔逐次拉长、继续录；手动再传按原位置把留下的段全传完', async () => {
  const rec = await engine()
  await rec.startRecording('p1')
  server.answer = () => 502; server.stores = false
  record(100)
  await until(() => rec.recorderState.unsent, '停下')
  assert.equal(rec.recorderState.error, 'meeting.uploadHeld')
  assert.equal(rec.recorderState.status, 'recording', '录音不断')
  assert.equal(server.sent.length, 10)
  const retry = waits.filter((ms) => [5000, 10000, 20000, 40000].includes(ms))
  assert.deepEqual(retry.slice(0, 4), [5000, 10000, 20000, 40000])

  record(50); record(25)
  await new Promise((r) => realSetTimeout(r, 20))
  assert.equal(server.sent.length, 10, '到上限后不再自动发')

  server.answer = () => 200; server.sent = []
  rec.retryHeldUploads()
  await until(() => server.stored === 175, '补传')
  assert.deepEqual(server.sent.map((p) => [p.offset, p.size]), [[0, 100], [100, 50], [150, 25]])
  assert.equal(rec.recorderState.unsent, false)
  assert.equal(rec.recorderState.error, '')
  const calls = stubs.finishCallCount()
  await rec.stopRecording()
  assert.equal(stubs.finishCallCount(), calls + 1)
})

test('第一笔已经存上、只是回了 502：再传仍用同一位置，后面的段接在它后面', async () => {
  const rec = await engine()
  await rec.startRecording('p1')
  let first = true
  server.answer = () => { if (!first) return 200; first = false; return 502 }
  record(100); record(40)
  await until(() => server.stored === 140, '传完')
  assert.deepEqual(server.sent.map((p) => p.offset), [0, 0, 100])
  await rec.stopRecording()
})

test('停止录音时再试一次；仍传不上就留着，恢复后自动补传，再把会议收尾一次', async () => {
  const rec = await engine()
  await rec.startRecording('p1')
  server.answer = () => 502; server.stores = false
  record(100)
  await until(() => rec.recorderState.unsent, '停下')
  const before = server.sent.length, calls = stubs.finishCallCount()
  await rec.stopRecording()
  assert.equal(server.sent.length, before + 5, '停止时再试')
  assert.equal(rec.recorderState.status, 'idle')
  assert.equal(rec.recorderState.unsent, true)
  assert.equal(stubs.finishArgs().at(-1).transcribe, false, '没传完不转写')

  server.answer = () => 200; server.sent = []
  stubs.serverRecovered()
  await until(() => stubs.finishCallCount() === calls + 2, '补传后收尾')
  assert.deepEqual(server.sent, [{ offset: 0, size: 100, total: '100' }], '最后一段带总大小')
  assert.equal(rec.recorderState.unsent, false)
  stubs.serverRecovered()
  await new Promise((r) => realSetTimeout(r, 20))
  assert.equal(stubs.finishCallCount(), calls + 2, '没有留下的段就什么都不做')
})

test('服务器维护中：录音中只等，不占次数，显示维护那句；恢复后马上接着传', async () => {
  const rec = await engine()
  await rec.startRecording('p1')
  stubs.setXhrError((xhr) => xhr.status === 503 ? Object.assign(new Error('正在维护'), { status: 503, maintenance: { until: null } }) : null)
  server.answer = () => 503; server.stores = false
  record(100)
  await until(() => server.sent.length > 30, '一直在等')
  assert.equal(rec.recorderState.unsent, false)
  assert.equal(rec.recorderState.error, '正在维护')
  server.freeze = true
  await new Promise((r) => realSetTimeout(r, 20))
  server.answer = () => 200; server.sent = []
  stubs.serverRecovered()
  await until(() => server.stored === 100, '接着传')
  assert.equal(rec.recorderState.error, '')
  await rec.stopRecording()
})
