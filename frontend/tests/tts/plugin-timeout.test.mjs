// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createTtsReader } from '../../src/utils/ttsReader.js'

// dev-board#2226: the speech service stops when idle, so any reading may have to start it and load the model.
test('the voice plugin waits longer than the backend for a reading, and within the plugin channel limit', async () => {
  const calls = []
  globalThis.window = { awd: { services: { request: (...args) => { calls.push(args); return new Promise(() => {}) } } } }
  try {
    const { generateTtsAudio, getTtsVoices } = await import('../../plugin-app/voice/api.js')
    const reader = createTtsReader({ generate: generateTtsAudio, onChange() {}, onError() {} })
    reader.start({ text: '虚构文本。', voice: 'v' })
    getTtsVoices()
    const { host } = await import('../../plugin-app/voice/host.js')
    host.services.ensure() // "check again" in the panel: it starts the service as well
    const java = readFileSync(new URL('../../../backend/src/main/java/com/checkba/service/TtsService.java', import.meta.url), 'utf8')
    const backend = Number(java.match(/READ_TIMEOUT_MS = ([\d_]+)/)[1].replaceAll('_', ''))
    assert.deepEqual(calls.map(c => c[1]), ['synthesize', 'voices', 'ensure'])
    for (const [, , , options] of calls) assert.ok(options.timeoutMs > backend + 60000 && options.timeoutMs <= 300000, String(options.timeoutMs))
    assert.ok(calls[0][3].signal instanceof AbortSignal)
    reader.stop()
  } finally { delete globalThis.window }
})
