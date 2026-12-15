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

test('main.js routes the service-ensure failure through it with the desktop.log writer', () => {
  const src = require('fs').readFileSync(require('path').join(__dirname, '..', 'main', 'main.js'), 'utf8')
  assert.match(src, /componentStartFailure\(payload && payload\.name, e, \{ logEvent: logDesktopEvent \}\)/)
})
