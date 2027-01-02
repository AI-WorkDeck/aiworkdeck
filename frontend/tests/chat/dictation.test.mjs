// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { isDictationKey, spaced, useDictation } from '../../src/composables/useDictation.js'

const settle = async () => { for (let i = 0; i < 20; i++) await new Promise(resolve => setImmediate(resolve)) }

function setup(t, { status = 'READY', texts = ['你好'], answers = [], mic } = {}) {
  const seen = { stopped: 0, sent: [], asked: [], said: [], wrote: [], installed: 0, allowed: 0, conversation: 'a' }
  let clock = 1_000_000
  t.mock.method(Date, 'now', () => clock)
  class Recorder {
    static isTypeSupported = type => type === 'audio/webm'
    constructor(stream, options) { this.mimeType = options.mimeType; this.state = 'inactive'; seen.recorder = this }
    start() { this.state = 'recording' }
    stop() { this.state = 'inactive'; this.ondataavailable({ data: new Blob(['声音']) }); this.onstop() }
  }
  const before = [globalThis.MediaRecorder, Object.getOwnPropertyDescriptor(globalThis, 'navigator')]
  globalThis.MediaRecorder = Recorder
  Object.defineProperty(globalThis, 'navigator', { configurable: true, value: { mediaDevices: { getUserMedia: mic || (async () => ({ getTracks: () => [{ stop: () => seen.stopped++ }] })) } } })
  t.after(() => { globalThis.MediaRecorder = before[0]; if (before[1]) Object.defineProperty(globalThis, 'navigator', before[1]); else delete globalThis.navigator })
  const dictation = useDictation({
    t: key => key.replace('chat.dictation', ''),
    probe: async () => ({ status }),
    transcribe: async payload => { seen.sent.push(payload); const next = texts.shift(); if (next instanceof Error) throw next; return { text: next } },
    confirm: async options => { seen.asked.push(options); return answers.shift() ?? false },
    say: text => seen.said.push(text), conversation: () => seen.conversation, insert: text => seen.wrote.push(text),
    install: () => seen.installed++, allowMic: () => seen.allowed++,
  })
  const speak = async (ms = 2000) => { dictation.toggle(); await settle(); clock += ms; dictation.toggle(); await settle() }
  return { seen, dictation, speak }
}

test('说完写进输入框，麦克风当场放开', async t => {
  const { seen, dictation, speak } = setup(t)
  await speak()
  assert.deepEqual(seen.wrote, ['你好'])
  assert.equal(seen.sent[0].format, 'webm')
  assert.equal(Buffer.from(seen.sent[0].audioBase64, 'base64').toString(), '声音')
  assert.equal(seen.stopped, 1)
  assert.equal(dictation.state.value, 'idle')
})

test('误点一下不拿去识别', async t => {
  const { seen, speak } = setup(t)
  await speak(100)
  assert.equal(seen.sent.length, 0)
  assert.equal(seen.stopped, 1)
})

test('没装本机识别时不开麦克风，点了才去装', async t => {
  const { seen, dictation } = setup(t, { status: 'MODEL_MISSING', answers: [false, true], mic: async () => assert.fail('不该开麦克风') })
  dictation.toggle(); await settle()
  assert.equal(seen.installed, 0)
  dictation.toggle(); await settle()
  assert.equal(seen.installed, 1)
  assert.equal(dictation.state.value, 'idle')
})

test('系统没允许麦克风，带去打开；没有麦克风，说一声', async t => {
  const refuse = name => async () => { throw Object.assign(new Error(name), { name }) }
  const off = setup(t, { answers: [true], mic: refuse('NotAllowedError') })
  off.dictation.toggle(); await settle()
  assert.equal(off.seen.allowed, 1)
  navigator.mediaDevices.getUserMedia = refuse('NotFoundError')
  off.dictation.toggle(); await settle()
  assert.deepEqual(off.seen.said, ['NoMic'])
})

test('没转成时录音留着，再试一次用的是同一段', async t => {
  const { seen, speak } = setup(t, { texts: [new Error('忙'), '第二次'], answers: [true] })
  await speak()
  assert.equal(seen.asked[0].content, '忙')
  assert.equal(seen.sent[0].audioBase64, seen.sent[1].audioBase64)
  assert.deepEqual(seen.wrote, ['第二次'])
})

test('说完时已经换了对话：先问，不答应就不写', async t => {
  for (const [answer, wrote] of [[false, []], [true, ['你好']]]) {
    const { seen, dictation } = setup(t, { answers: [answer] })
    dictation.toggle(); await settle()
    seen.conversation = 'b'
    Date.now.mock.mockImplementation(() => 2_000_000)
    dictation.toggle(); await settle()
    assert.equal(seen.asked[0].content, '你好')
    assert.deepEqual(seen.wrote, wrote)
    t.mock.restoreAll()
  }
})

test('什么都没听到，说一声，不写空字', async t => {
  const { seen, speak } = setup(t, { texts: ['  '] })
  await speak()
  assert.deepEqual([seen.wrote, seen.said], [[], ['Nothing']])
})

test('对话关掉时停下录音，不再识别', async t => {
  const { seen, dictation } = setup(t)
  dictation.toggle(); await settle()
  dictation.dispose(); await settle()
  assert.equal(seen.stopped, 1)
  assert.equal(seen.sent.length, 0)
})

test('接着写：中文不空格，外文空一格', () => {
  assert.equal(spaced('请看', '第二条'), '第二条')
  assert.equal(spaced('see', 'clause 2'), ' clause 2')
  assert.equal(spaced('see ', 'clause 2'), 'clause 2')
  assert.equal(spaced('', 'clause'), 'clause')
})

test('快捷键：Mac 用 ⌘E，其他用 Ctrl+E，选字途中和按住不放都不算', () => {
  const key = more => ({ key: 'e', ...more })
  assert.ok(isDictationKey(key({ metaKey: true }), true))
  assert.ok(isDictationKey(key({ ctrlKey: true }), false))
  for (const more of [{ ctrlKey: true }, { metaKey: true, shiftKey: true }, { metaKey: true, isComposing: true }, { metaKey: true, repeat: true }]) assert.ok(!isDictationKey(key(more), true))
})
