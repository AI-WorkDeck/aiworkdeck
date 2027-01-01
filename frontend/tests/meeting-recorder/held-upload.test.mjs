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

const realSetTimeout = globalThis.setTimeout, realSetInterval = globalThis.setInterval
const stubsUrl = new URL('./stubs.mjs', import.meta.url).href
let server, waits, timers, recorder, built = 0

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
  stubs.resetRecordings()
  // 关掉的窗口不会停止录音，它的计时器由用例收掉
  timers = []
  globalThis.setInterval = (...args) => { const timer = realSetInterval(...args); timers.push(timer); return timer }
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
      this.responseText = JSON.stringify(server.body ?? null)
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
afterEach(() => { timers.forEach(clearInterval); globalThis.setInterval = realSetInterval; globalThis.setTimeout = realSetTimeout; stubs.setXhrError(null) })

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
  assert.equal(rec.recorderState.error, 'meeting.uploadHeldKept')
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

// ---- 没传完就关了窗口：下次打开接着传（dev-board#3198） ----
const parts = () => server.sent.map((p) => [p.offset, p.size, p.total])
const quiet = () => new Promise((r) => realSetTimeout(r, 30))
/** 录两段传上、再录两段传不上，然后窗口没了（不停止录音） */
async function closedHalfway() {
  const first = await engine()
  await first.startRecording('p1')
  record(100); record(50)
  await until(() => server.stored === 150, '前两段')
  server.answer = () => 502; server.stores = false
  record(30); record(20)
  await until(() => first.recorderState.unsent, '停下')
  stubs.resetListeners()
  server.sent = []
}

test('录到一半关了窗口：下次打开按原位置接着传完、带总大小、收尾一次，不自动转写', async () => {
  await closedHalfway()
  stubs.closeWindow()
  server.answer = () => 200; server.stores = true
  const calls = stubs.finishCallCount()
  const next = await engine()
  await next.resumeLeftTakes()
  await until(() => stubs.finishCallCount() === calls + 1, '收尾')
  assert.deepEqual(parts(), [[100, 50, undefined], [150, 30, undefined], [180, 20, '200']], '最后传上的那段再传一次，位置不变')
  assert.equal(stubs.finishArgs().at(-1).transcribe, false, '没人确认过费用，不转写')
  await until(() => stubs.recordingDisk.size === 0, '本机那份删掉')
  await next.resumeLeftTakes(); await quiet()
  assert.equal(stubs.finishCallCount(), calls + 1)
})

test('全部传上、只差收尾时关了窗口：下次只补最后一段，带总大小', async () => {
  const first = await engine()
  await first.startRecording('p1')
  record(100); record(50)
  await until(() => server.stored === 150, '传完')
  await quiet()
  stubs.resetListeners(); stubs.closeWindow(); server.sent = []
  const next = await engine(), calls = stubs.finishCallCount()
  await next.resumeLeftTakes()
  await until(() => stubs.finishCallCount() === calls + 1, '收尾')
  assert.deepEqual(parts(), [[100, 50, '150']])
})

test('停止录音时已确认转写、段没传完就关了窗口：下次传完后照确认过的提交', async () => {
  const first = await engine()
  await first.startRecording('p1')
  first.recorderState.seconds = 60
  server.answer = () => 502; server.stores = false
  record(100)
  await until(() => first.recorderState.unsent, '停下')
  await first.stopRecording()
  assert.equal(stubs.finishArgs().at(-1).transcribe, false)
  stubs.resetListeners(); stubs.closeWindow()
  server.answer = () => 200; server.stores = true
  const next = await engine(), calls = stubs.finishCallCount()
  await next.resumeLeftTakes()
  await until(() => stubs.finishCallCount() === calls + 1, '收尾')
  assert.deepEqual({ ...stubs.finishArgs().at(-1) }, { meetingId: 'm1', durationMs: 60000, transcribe: undefined })
})

test('另一个窗口正在录：不去传它的东西；它关掉以后才接手', async () => {
  await closedHalfway()
  server.answer = () => 200; server.stores = true
  const next = await engine(), calls = stubs.finishCallCount()
  await next.resumeLeftTakes(); await quiet()
  assert.equal(server.sent.length, 0)
  stubs.closeWindow()
  await until(() => stubs.finishCallCount() === calls + 1, '接手后收尾')
  assert.equal(server.stored, 200)
})

test('换了人登录：不传、不提示、不删；原来的人再登录后接着传', async () => {
  await closedHalfway()
  stubs.closeWindow()
  server.answer = () => 200; server.stores = true
  stubs.signIn(2)
  const next = await engine(), calls = stubs.finishCallCount()
  await next.resumeLeftTakes(); await quiet()
  assert.equal(server.sent.length, 0)
  assert.equal(next.recorderState.unsent, false)
  assert.equal(stubs.recordingDisk.size, 1)
  stubs.signIn(1)
  await until(() => stubs.finishCallCount() === calls + 1, '收尾')
  assert.equal(server.stored, 200)
})

test('录音文件已被删：丢掉本机那份，不再提示；代理回的 404 不算，留着', async () => {
  await closedHalfway()
  stubs.closeWindow()
  server.answer = () => 404
  let next = await engine()
  const calls = stubs.finishCallCount()
  await next.resumeLeftTakes()
  await until(() => next.recorderState.unsent, '代理的 404：留着并提示')
  assert.equal(stubs.recordingDisk.size, 1)
  stubs.resetListeners(); stubs.closeWindow()
  server.body = { code: -1 }
  next = await engine()
  await next.resumeLeftTakes()
  await until(() => stubs.recordingDisk.size === 0, '丢掉')
  assert.equal(next.recorderState.unsent, false)
  assert.equal(stubs.finishCallCount(), calls)
})

test('录音文件在回收站：留着但不提示，还原后下次接着传', async () => {
  await closedHalfway()
  stubs.closeWindow()
  server.answer = () => 409; server.body = { code: -1, reason: 'FILE_IN_RECYCLE_BIN' }
  const next = await engine(), calls = stubs.finishCallCount()
  await next.resumeLeftTakes()
  await until(() => server.sent.length === 1, '试一次')
  await quiet()
  assert.equal(server.sent.length, 1)
  assert.equal(next.recorderState.unsent, false)
  assert.equal(stubs.recordingDisk.size, 1)
  server.answer = () => 200; server.stores = true
  stubs.serverRecovered()
  await until(() => stubs.finishCallCount() === calls + 1, '还原后')
  assert.equal(server.stored, 200)
})

test('本机写不进去：照旧录和传，提示「别关闭窗口」；后来传上的不会被旧的一份盖回去', async () => {
  const first = await engine()
  await first.startRecording('p1')
  record(100)
  await until(() => server.stored === 100, '第一段')
  stubs.setDiskWritable(false)
  server.answer = () => 502; server.stores = false
  record(50)
  await until(() => first.recorderState.unsent, '停下')
  assert.equal(first.recorderState.error, 'meeting.uploadHeld')
  assert.equal(first.recorderState.unsentKept, false)
  server.answer = () => 200; server.stores = true
  await first.retryHeldUploads()
  await until(() => server.stored === 150, '补传')
  await quiet()
  stubs.resetListeners(); stubs.closeWindow(); server.sent = []
  const next = await engine()
  await next.resumeLeftTakes(); await quiet()
  assert.deepEqual(server.sent, [], '旧的第一段不再传，免得把总大小改回 100')
})
