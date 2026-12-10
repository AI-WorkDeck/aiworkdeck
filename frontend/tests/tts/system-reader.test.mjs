// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Clean Enterprise Build (dev-board#1941, A3 c): no Kokoro, so the read-aloud pane speaks with the system's
// on-device voices. Network voices are never offered (nothing leaves the machine), and the pane never offers a
// Kokoro download it cannot fulfil.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createSystemSpeechReader, listSystemVoices } from '../../src/utils/ttsSystemReader.js'

function fakeSynth(voices = [
  { voiceURI: 'com.apple.voice.Tingting', name: 'Tingting', lang: 'zh-CN', localService: true },
  { voiceURI: 'Google US English', name: 'Google US English', lang: 'en-US', localService: false },
]) {
  const synth = {
    spoken: [], cancelled: 0, current: null,
    getVoices: () => voices,
    speak(u) { synth.spoken.push(u); synth.current = u },
    cancel() { synth.cancelled++; const u = synth.current; synth.current = null; u?.onerror?.({ error: 'canceled' }) },
    // test helpers: the engine starts / finishes the utterance in flight
    start() { synth.current.onstart() },
    finish() { const u = synth.current; synth.current = null; u.onend() },
  }
  return synth
}
class Utterance { constructor(text) { this.text = text } }

test('only on-device voices are offered, in the pane voice shape', async () => {
  assert.deepEqual(await listSystemVoices(fakeSynth()), [{ voiceId: 'com.apple.voice.Tingting', name: 'Tingting', gender: '', locale: 'zh-CN' }])
  assert.deepEqual(await listSystemVoices(null), [])
})

test('voices that arrive later (voiceschanged) are picked up', async () => {
  let list = []
  const listeners = {}
  const synth = { getVoices: () => list, addEventListener: (n, f) => { listeners[n] = f }, removeEventListener: () => {} }
  const pending = listSystemVoices(synth, 1000)
  list = [{ voiceURI: 'v1', name: 'V1', lang: 'en-US', localService: true }]
  listeners.voiceschanged()
  assert.equal((await pending).length, 1)
})

test('reads segment by segment with the chosen voice and rate, highlights the current one, completes', async () => {
  const synth = fakeSynth()
  const states = []
  const reader = createSystemSpeechReader({ synth, Utterance, onChange: s => states.push(s), onError: () => assert.fail('no error') })
  await reader.start({ text: '第一句话在这里。第二句话也在这里。', voice: 'com.apple.voice.Tingting', playbackRate: 1.5 })
  const segments = reader.getState().segments
  assert.ok(segments.length >= 2, JSON.stringify(segments))
  assert.equal(reader.getState().exportBuffer, null, 'playback only: never an export file')
  assert.equal(synth.spoken[0].voice.voiceURI, 'com.apple.voice.Tingting')
  assert.equal(synth.spoken[0].rate, 1.5)
  synth.start()
  assert.equal(reader.getState().status, 'playing')
  assert.equal(reader.getState().currentIndex, 0)
  for (let i = 0; i < segments.length; i++) { if (i) synth.start(); synth.finish() }
  assert.equal(reader.getState().status, 'complete')
  assert.equal(synth.spoken.length, segments.length)
})

test('pause stops the segment; resume says it again; stop resets; a cancelled utterance is not an error', async () => {
  const synth = fakeSynth()
  let errors = 0
  const reader = createSystemSpeechReader({ synth, Utterance, onChange: () => {}, onError: () => { errors++ } })
  await reader.start({ text: '第一句话在这里。第二句话也在这里。', voice: 'com.apple.voice.Tingting' })
  synth.start(); synth.finish(); synth.start()
  assert.equal(reader.getState().currentIndex, 1)
  reader.pause()
  assert.equal(reader.getState().status, 'paused')
  reader.resume()
  assert.equal(synth.spoken.at(-1).text, reader.getState().segments[1].trim())
  reader.stop()
  assert.equal(reader.getState().status, 'idle')
  assert.equal(errors, 0)
})

test('a real speech failure reports a playback error once', async () => {
  const synth = fakeSynth()
  const phases = []
  const reader = createSystemSpeechReader({ synth, Utterance, onChange: () => {}, onError: (e, phase) => phases.push(phase) })
  await reader.start({ text: '一句话就够了。', voice: 'com.apple.voice.Tingting' })
  synth.current.onerror({ error: 'synthesis-failed' })
  assert.deepEqual(phases, ['playback'])
  assert.equal(reader.getState().status, 'paused')
})

// ---- pane wiring (same harness shape as optional-components/voice-gate.test.mjs)
const source = readFileSync(new URL('../../src/components/EasyVoicePane.vue', import.meta.url), 'utf8')
const script = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  .replace(/^import\s[\s\S]*?from\s+'[^']+'\s*;?\s*$/gm, '')
const ARGS = ['host', 'ICONS', 'componentDownloads', 'AwdSelect', 'createSystemSpeechReader', 'listSystemVoices', 'createTtsReader', 'getTtsVoices', 'defaultTtsVoice']

function pane(controller, over = {}) {
  const calls = { kokoroVoices: 0 }
  const component = new Function(...ARGS, script.replace('export default', 'return'))(
    { model: { status: async () => ({ components: [] }) }, services: {} }, {}, controller, {},
    createSystemSpeechReader, listSystemVoices,
    () => ({ destroy() {}, kind: 'kokoro' }),
    async () => { calls.kokoroVoices++; return [] },
    (voices) => voices[0],
  )
  const vm = Object.assign(component.data(), component.methods, { $t: k => k, controller }, over)
  for (const [key, fn] of Object.entries(component.computed)) Object.defineProperty(vm, key, { get: () => fn.call(vm) })
  return { vm, calls }
}

test('clean build: the pane switches to system voices and never offers the Kokoro download', async () => {
  const synth = fakeSynth()
  globalThis.window = { speechSynthesis: synth, SpeechSynthesisUtterance: Utterance }
  try {
    const controller = { state: { items: [], excluded: [{ packId: 'kokoro-runtime', service: 'kokoro-service' }] }, load: async () => {} }
    const { vm } = pane(controller)
    await vm.loadModelState()
    assert.equal(vm.systemSpeech, true)
    assert.equal(vm.canDownloadModel, false)
    assert.deepEqual(vm.voices.map(v => v.voiceId), ['com.apple.voice.Tingting'])
    assert.equal(vm.selectedVoiceId, 'com.apple.voice.Tingting')
    assert.equal(vm.engineGateVisible, false)
    assert.equal(typeof vm._reader.pause, 'function')
    assert.notEqual(vm._reader.kind, 'kokoro')

    // no on-device voice at all: "not included in this edition", still no download button
    const bare = pane(controller)
    globalThis.window = { speechSynthesis: fakeSynth([]), SpeechSynthesisUtterance: Utterance }
    await bare.vm.loadModelState()
    assert.equal(bare.vm.engineGateVisible, true)
    assert.equal(bare.vm.gateMessage, 'components.notIncludedState')
    assert.equal(bare.vm.canDownloadModel, false)
  } finally {
    delete globalThis.window
  }
})

test('standard build: Kokoro path unchanged', async () => {
  const controller = { state: { items: [], excluded: [] }, load: async () => {} }
  const { vm } = pane(controller)
  await vm.loadModelState()
  assert.equal(vm.systemSpeech, false)
  assert.equal(vm.canDownloadModel, true)
})

test('the export area is hidden in system-voice mode (there is no audio file to save)', () => {
  assert.match(source, /<view v-if="!systemSpeech" class="export-area">/)
})
