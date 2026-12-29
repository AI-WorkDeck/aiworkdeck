// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, join } from 'node:path'

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..', '..', '..')
const apiSrc = readFileSync(join(ROOT, 'frontend/src/services/api.js'), 'utf8')
const paneSrc = readFileSync(join(ROOT, 'frontend/src/components/EasyVoicePane.vue'), 'utf8')
const ttsSvcSrc = readFileSync(join(ROOT, 'backend/src/main/java/com/checkba/service/TtsService.java'), 'utf8')

test('generateTtsAudio timeout exceeds backend cold-start read timeout', () => {
  const fnMatch = apiSrc.match(/export function generateTtsAudio[\s\S]*?\n\}/)
  assert.ok(fnMatch, 'generateTtsAudio must exist in api.js')
  const timeoutMatch = fnMatch[0].match(/timeout\s*:\s*(\d+)/)
  assert.ok(timeoutMatch, 'generateTtsAudio must set an explicit timeout above uni default 60s')
  const frontendTimeoutMs = Number(timeoutMatch[1])

  const backendDefault = ttsSvcSrc.match(/DEFAULT_READ_TIMEOUT_MS\s*=\s*([\d_]+)/)
  assert.ok(backendDefault, 'TtsService must declare DEFAULT_READ_TIMEOUT_MS')
  const backendTimeoutMs = Number(backendDefault[1].replaceAll('_', ''))

  assert.ok(backendTimeoutMs >= 150_000, `backend read timeout (${backendTimeoutMs}ms) must cover model cold start`)
  assert.ok(frontendTimeoutMs > backendTimeoutMs,
    `frontend timeout (${frontendTimeoutMs}ms) must exceed backend (${backendTimeoutMs}ms) so 4091 reaches the panel`)
})

test('EasyVoicePane renders 4091 local-service-busy message in panel and toast', () => {
  assert.match(paneSrc, /readingErrorText\s*:\s*''/, 'EasyVoicePane data must track readingErrorText')
  assert.match(paneSrc, /readingErrorText\s*\|\|\s*\$t\(/, 'reading-error alert must prefer readingErrorText over generic hint')
  assert.match(paneSrc, /error\.code\s*===\s*4091/, 'onError must recognize code 4091 local service busy')
  assert.match(paneSrc, /state\.status\s*===\s*'playing'[\s\S]{0,120}readingErrorText\s*=\s*''/,
    'readingErrorText must clear once playback starts')
})
