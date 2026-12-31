// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2420: a component that fails to start logs the full cause at error level and shows one readable sentence.
const test = require('node:test')
const assert = require('node:assert')
const { COMPONENT_START_FAILED, componentStartFailure } = require('../main/component-start-error')
const { SUPPORTED_LOCALE_CODES } = require('../main/app-language')

test('the raw traceback goes to the log, the screen gets the localized sentence', () => {
  const errors = []
  const events = []
  const e = new Error('pptx alembic migration failed: ImportError: DLL load failed while importing onnxruntime_pybind11_state')
  const msg = componentStartFailure('pptx-service', e, {
    log: { error: (line) => errors.push(line) },
    logEvent: (type, data) => events.push({ type, ...data }),
    t: (pair) => pair['en-US'],
  })
  assert.strictEqual(msg, COMPONENT_START_FAILED['en-US'])
  assert.doesNotMatch(msg, /ImportError|Traceback|onnxruntime/)
  assert.match(errors[0], /\[component-start\] pptx-service failed to start: .*onnxruntime_pybind11_state/)
  assert.strictEqual(events[0].type, 'component-start-failed')
  assert.strictEqual(events[0].level, 'error')
  assert.match(events[0].cause, /DLL load failed/)
})

test('the sentence exists in all 20 app languages', () => {
  for (const code of SUPPORTED_LOCALE_CODES) assert.ok(COMPONENT_START_FAILED[code], code)
  assert.strictEqual(Object.keys(COMPONENT_START_FAILED).length, SUPPORTED_LOCALE_CODES.length)
})

test('main.js routes every start failure path through it with the desktop.log writer', () => {
  const src = require('fs').readFileSync(require('path').join(__dirname, '..', 'main', 'main.js'), 'utf8')
  // Every ensure failure, a failed health check included, goes through onFailure (service-ensure.test.js).
  assert.match(src, /onFailure: \(name, e\) => require\('\.\/component-start-error'\)\.componentStartFailure\(name, e, \{ logEvent: logDesktopEvent \}\)/)
  assert.match(src, /logDesktopEvent\('component-start-failed', \{ level: 'error', service: name/)
  assert.doesNotMatch(src, /did not pass its HTTP startup check\. Retry or repair/, 'the zh/en-only sentence is gone')
})

test('the sentence promises nothing about the log and names each locale\'s Feedback button', async () => {
  const labels = { 'ar-SA': 'ملاحظات', 'de-DE': 'Feedback-Meldung', 'el-GR': 'Σχόλια', 'en-US': 'Feedback', 'es-ES': 'Comentarios',
    'fr-FR': 'Commentaires', 'hi-IN': 'फ़ीडबैक', 'id-ID': 'Masukan', 'it-IT': 'Segnalazioni', 'ja-JP': 'フィードバック', 'ko-KR': '피드백',
    'ms-MY': 'Maklum Balas', 'nl-NL': 'Meldingen', 'pt-BR': 'Comentários', 'ru-RU': 'Отзыв', 'th-TH': 'ข้อเสนอแนะ', 'tr-TR': 'Geri Bildirim',
    'vi-VN': 'Phản hồi', 'zh-CN': '反馈', 'zh-TW': '回饋' }
  for (const [code, label] of Object.entries(labels)) {
    assert.ok(COMPONENT_START_FAILED[code].includes(label), code + ' names ' + label)
  }
  assert.doesNotMatch(COMPONENT_START_FAILED['en-US'], /log/i)
  assert.doesNotMatch(COMPONENT_START_FAILED['zh-CN'], /日志/)
})
