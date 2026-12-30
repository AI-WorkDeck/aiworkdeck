// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// BUG-57：空录音 / 极短录音结束时不再自动提交云转写（平台档会预扣并结算），
// 会议留在 RECORDED，由用户确认后手动点「开始转写」。真跑一遍录音引擎，断言 finish 的 transcribe 参数。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import * as stubs from './stubs.mjs'
import { decideAutoTranscribe } from '../../src/utils/meetingRecorderStatus.js'

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

function buildModuleUrl(tag) {
  const src = readFileSync(new URL('../../src/utils/meetingRecorder.js', import.meta.url), 'utf8')
  const stubsUrl = new URL('./stubs.mjs', import.meta.url).href
  const rewritten = src
    .replace(/from 'vue'/, `from '${stubsUrl}'`)
    .replace(/from '@\/services\/api\.js'/, `from '${stubsUrl}'`)
    .replace(/from '@\/utils\/auth\.js'/, `from '${stubsUrl}'`)
    .replace(/from '@\/i18n'/, `from '${stubsUrl}'`)
    .replace(/from '@\/utils\/errorToast\.js'/, `from '${stubsUrl}'`)
    .replace(/from '@\/utils\/paidTranscribeGate\.js'/, `from '${stubsUrl}'`)
    .replace(/from '@\/utils\/meetingRecorderStatus\.js'/,
      `from '${new URL('../../src/utils/meetingRecorderStatus.js', import.meta.url).href}'`)
  const out = join(tmpdir(), `meeting-recorder-skip-${tag}-${process.pid}.mjs`)
  writeFileSync(out, rewritten, 'utf8')
  return out
}

class FakeRecorder {
  constructor() { this.state = 'recording' }
  start() {}
  stop() { this.state = 'inactive'; if (this.onstop) this.onstop() }
}
FakeRecorder.isTypeSupported = () => false

function installGlobals(amplitude) {
  Object.defineProperty(globalThis, 'navigator', {
    value: { mediaDevices: { getUserMedia: async () => ({ getTracks: () => [] }) } },
    configurable: true, writable: true,
  })
  globalThis.MediaRecorder = FakeRecorder
  class FakeCtx {
    createMediaStreamSource() { return { connect() {} } }
    createAnalyser() {
      return {
        fftSize: 0,
        frequencyBinCount: 16,
        getByteTimeDomainData(buf) { for (let i = 0; i < buf.length; i++) buf[i] = 128 + (i % 2 ? amplitude : -amplitude) },
      }
    }
    close() {}
  }
  globalThis.window = { AudioContext: FakeCtx }
}

async function recordAndStop(tag, { amplitude, seconds }) {
  installGlobals(amplitude)
  const rec = await import(buildModuleUrl(tag))
  await rec.startRecording('p1')
  await sleep(450) // 电平计 200ms 一跳，至少采两跳
  rec.recorderState.seconds = seconds
  const before = stubs.finishArgs().length
  await rec.stopRecording()
  return { rec, args: stubs.finishArgs()[before] }
}

test('判定：过短、全程无声不自动转写；拿不到电平时不猜', () => {
  assert.deepEqual(decideAutoTranscribe({ seconds: 1, peakLevel: 0.5, meterAvailable: true }),
    { transcribe: false, reason: 'too-short' })
  assert.deepEqual(decideAutoTranscribe({ seconds: 7, peakLevel: 0, meterAvailable: true }),
    { transcribe: false, reason: 'silent' })
  assert.deepEqual(decideAutoTranscribe({ seconds: 7, peakLevel: 0.3, meterAvailable: true }),
    { transcribe: true, reason: null })
  assert.deepEqual(decideAutoTranscribe({ seconds: 7, peakLevel: 0, meterAvailable: false }),
    { transcribe: true, reason: null })
})

test('7 秒全程静音：finish 带 transcribe=false，并留下跳过原因给面板', async () => {
  const { rec, args } = await recordAndStop('silent', { amplitude: 0, seconds: 7 })
  assert.equal(args.transcribe, false, 'finish 不应自动提交转写，实际参数 ' + JSON.stringify(args))
  assert.equal(args.durationMs, 7000)
  assert.equal(rec.recorderState.autoTranscribeSkipped, 'silent')
})

test('有声音的正常录音照旧自动转写', async () => {
  const { rec, args } = await recordAndStop('voice', { amplitude: 40, seconds: 7 })
  assert.notEqual(args.transcribe, false)
  assert.equal(rec.recorderState.autoTranscribeSkipped, null)
})

// dev-board#968（BUG-72）：有声音的录音结束时会自动提交转写，平台档那一下就预扣 Credits。
// 提交前必须经付费确认；用户取消 → finish 带 transcribe=false，会议留在「未转写」。
test('自动转写前先经付费确认：取消则不提交，并留下 declined 给面板说明', async () => {
  stubs.setPaidConfirmResult(false)
  try {
    const before = stubs.paidConfirmArgs().length
    const { rec, args } = await recordAndStop('declined', { amplitude: 40, seconds: 7 })
    assert.equal(stubs.paidConfirmArgs().length, before + 1, '结束录音时应询问一次')
    assert.deepEqual(stubs.paidConfirmArgs()[before], { durationMs: 7000, projectId: 'p1' })
    assert.equal(args.transcribe, false, '用户取消后不应自动提交，实际参数 ' + JSON.stringify(args))
    assert.equal(rec.recorderState.autoTranscribeSkipped, 'declined')
  } finally {
    stubs.setPaidConfirmResult(true)
  }
})

// dev-board#484：录音不许送去转写时照常结束，把后端那句原因留给面板；下一场不带着上一场的原因
test('后端不许送去转写：录音照常结束，留下整句原因', async () => {
  stubs.setSendRefusal('synthetic reason')
  try {
    const { rec } = await recordAndStop('refused', { amplitude: 40, seconds: 7 })
    assert.equal(rec.recorderState.autoTranscribeSkipped, 'refused')
    assert.equal(rec.recorderState.autoTranscribeRefusal, 'synthetic reason')
    stubs.setSendRefusal('')
    await rec.startRecording('p1')
    assert.equal(rec.recorderState.autoTranscribeRefusal, '')
    await rec.stopRecording()
  } finally {
    stubs.setSendRefusal('')
  }
})

// dev-board#1888：项目开了「录音自动转写并生成笔录」，开启时已一次性确认费用——结束录音不再逐次问，直接提交
test('已开启自动转写并生成笔录：不再逐次确认，照常提交转写', async () => {
  stubs.setCreatedAutoInterview('PENDING')
  stubs.setPaidConfirmResult(false) // 即便逐次确认会被取消，也不该再问
  try {
    const before = stubs.paidConfirmArgs().length
    const { rec, args } = await recordAndStop('auto-interview', { amplitude: 40, seconds: 7 })
    assert.equal(stubs.paidConfirmArgs().length, before, '开启时已确认过，结束录音不应再问')
    assert.notEqual(args.transcribe, false, '应照常自动提交转写，实际参数 ' + JSON.stringify(args))
    assert.equal(rec.recorderState.autoInterview, false, '收尾后复位')
  } finally {
    stubs.setCreatedAutoInterview(null)
    stubs.setPaidConfirmResult(true)
  }
})

test('已开启也不为静音录音提交（不白扣费）', async () => {
  stubs.setCreatedAutoInterview('PENDING')
  try {
    const { args } = await recordAndStop('auto-interview-silent', { amplitude: 0, seconds: 7 })
    assert.equal(args.transcribe, false)
  } finally {
    stubs.setCreatedAutoInterview(null)
  }
})

test('过短 / 静音本来就不自动提交，不必再问', async () => {
  const before = stubs.paidConfirmArgs().length
  await recordAndStop('silent-noask', { amplitude: 0, seconds: 7 })
  assert.equal(stubs.paidConfirmArgs().length, before)
})

test('plugin disposal while microphone permission is pending stops the late stream before recording', async () => {
  installGlobals(0)
  let resolveMic, stopped = 0
  navigator.mediaDevices.getUserMedia = () => new Promise(resolve => { resolveMic = resolve })
  const rec = await import(buildModuleUrl('cancel-start'))
  const controller = new AbortController()
  const pending = rec.startRecording('p1', undefined, { signal: controller.signal })
  controller.abort()
  resolveMic({ getTracks: () => [{ stop() { stopped++ } }] })
  await assert.rejects(pending, { code: 'cancelled' })
  assert.equal(stopped, 1)
  assert.equal(rec.recorderState.status, 'idle')
  assert.equal(rec.recorderState.meetingId, null)
})
