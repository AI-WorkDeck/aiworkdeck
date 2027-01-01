// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { createInputRecorder } from '../../src/utils/officeInputRecovery.js'
import { pageUrl } from '../../../shared/page-url.mjs'
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { OfficeLossDecision } from '../../src/utils/officeLossDecision.js'

const source = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const body = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  .replace(/^import OfficeNavigation .*$/m, 'const OfficeNavigation = {}')
  .replace(/^import .*$/gm, '').replace(/export default \{/, 'return {')
const deferred = () => { let resolve; const promise = new Promise(r => { resolve = r }); return { promise, resolve } }
const findings = [{ kind: 'smartArt', count: 4, fingerprint: 'a'.repeat(64) }]
const draft = { id: 'draft-one', revision: 1, sourceSha256: 'b'.repeat(64), findings,
  context: { actorId: 3, fileUid: 'stable-file', documentSession: 'open-one' } }

function vm({ inputWrite = async () => {}, choose, persist = async () => true, copy = async () => true, base = 'https://synthetic.example' } = {}) {
  const options = new Function('pageUrl', 'createInputRecorder', 'officeInputStore', 'OfficeLossDecision', 'confirmOfficeDraft', 'showDialog', 'getFileBytesUrl',
    'getCurrentUser', 'ReviewPanel', 'EditorToolbar', 'EvidenceStaleBar', 'setGlobalOverlay', body)(
    pageUrl, createInputRecorder, () => ({ write: inputWrite }), OfficeLossDecision, persist, choose, id => `${base}/api/files/${id}/download`,
    () => ({ id: 3 }), null, null, null, () => {})
  const instance = { file: { id: 7, uid: 'stable-file', name: 'contract.docx' }, projectId: 9,
    _backendSaveContext: 1, $t: (key, values) => values?.items ? `${key}: ${values.items}` : key }
  for (const [key, method] of Object.entries(options.methods)) instance[key] = method.bind(instance)
  instance.saveOfficeRecoveryCopy = copy
  instance.retrySave = async () => true
  return instance
}

test('the actual host persists bytes before a two-choice default-copy dialog', async () => {
  const events = [], choice = deferred()
  const host = vm({ persist: async record => { events.push('persist'); assert.deepEqual([...record.bytes], [1, 2]); return true },
    choose: options => { events.push('dialog'); assert.equal(options.showCancel, false); assert.equal(options.danger, false)
      assert.equal(options.confirmText, 'editor.officeRecovery.saveCopy'); assert.equal(options.secondaryText, 'editor.officeRecovery.saveAnyway')
      assert.match(options.content, /smartArt/); return choice.promise } })
  assert.equal(await host.handleOfficeContentLoss(Uint8Array.of(1, 2), draft, 1), false)
  assert.deepEqual(events, ['persist', 'dialog'])
  assert.equal(host.officeLossWaiting, true)
  choice.resolve({ confirm: true, cancel: false })
  await host._officeLossDecision.whenChoiceSettled()
  assert.deepEqual(host.officeLossConsent(), [])
})

test('a web page served from the same origin as its API still gets the choice', async () => {
  globalThis.location = { href: 'https://office.example/#/pages/project-overview/project-overview?id=9' }
  try {
    let asked = 0
    const host = vm({ base: '', choose: async () => { asked++; return { confirm: false, cancel: true } } })
    await host.handleOfficeContentLoss(Uint8Array.of(1), draft, 1)
    await host._officeLossDecision.whenChoiceSettled()
    assert.equal(asked, 1)
    assert.equal(host._officeLossDecision.durable.scope, 'https://office.example/3/9/stable-file')
  } finally { delete globalThis.location }
})

test('escape or backdrop dismissal never becomes permission to overwrite', async () => {
  const host = vm({ choose: async () => ({ confirm: false, cancel: true }) })
  await host.handleOfficeContentLoss(Uint8Array.of(1), draft, 1)
  await host._officeLossDecision.whenChoiceSettled()
  assert.deepEqual(host.officeLossConsent(), [])
  assert.equal(host.officeLossWaiting, true)
})

test('only the secondary save-anyway action permits those findings', async () => {
  const host = vm({ choose: async () => ({ confirm: false, cancel: false, secondary: true }) })
  await host.handleOfficeContentLoss(Uint8Array.of(1), draft, 1)
  await host._officeLossDecision.whenChoiceSettled()
  assert.deepEqual(host.officeLossConsent(), [findings[0].fingerprint])
})

test('a response for a previous loaded document cannot open a question in the new one', async () => {
  const host = vm({ choose: () => assert.fail('stale question'), persist: () => assert.fail('stale draft') })
  host._backendSaveContext = 2
  assert.equal(await host.handleOfficeContentLoss(Uint8Array.of(1), draft, 1), false)
  assert.equal(host._officeLossDecision, undefined)
})


test('resuming retained changes requires current input to be saved or durably retained first', async () => {
  globalThis.uni = { showLoading() {}, hideLoading() {} }
  const host = vm(), record = { projectId: 9, fileId: 7, bytes: Uint8Array.of(9), draft }
  host.canWrite = true; host.formatReadOnly = false
  host.flushSave = async () => false
  host.reloadFromBackend = () => assert.fail('unprotected current input must stay in the editor')
  assert.equal(await host.resumeOfficeRecovery(record), false)
  host.flushSave = async () => true
  host.reloadFromBackend = async () => { assert.equal(host._pendingOfficeRecovery, record); return true }
  let modified = false; host.onDocModified = () => { modified = true }
  assert.equal(await host.resumeOfficeRecovery(record), true)
  assert.equal(modified, true)
  assert.equal(host._pendingOfficeRecovery, null)
})

test('raw input events cannot cross a loaded-document context', async () => {
  const written = [], host = vm({ inputWrite: async operation => written.push(operation) })
  host.canWrite = true; host.formatReadOnly = false; host._inputRecoveryContext = 'current'
  host.recordOfficeInput({ context: 'old', kind: 'text', text: 'other file' })
  assert.equal(host._inputRecorder, undefined)
  host.recordOfficeInput({ context: 'current', kind: 'text', text: '原文' })
  await host._inputRecorder.settled()
  assert.equal(written.find(operation => operation.action === 'write').input.text, '原文')
  host.invalidateBackendSaveHint()
  host.recordOfficeInput({ context: 'current', kind: 'text', text: 'late old file' })
  assert.equal(host._inputRecorder, null)
  assert.equal(written.filter(operation => operation.action === 'write').length, 1)
})


test('the actual autosave path defers questions and an unretained export is never called kept', async () => {
  const host = vm({ choose: () => assert.fail('autosave must not open a dialog') })
  await host.handleOfficeContentLoss(Uint8Array.of(1), { ...draft, retained: false }, 1, { allowQuestion: false })
  assert.equal(host.officeDraftRetained, false)
  assert.equal(host.officeLossWaiting, true)
  assert.deepEqual(host.officeLossConsent(), [])
  assert.match(source.slice(source.indexOf('async autoSave('), source.indexOf('async autoSave(') + 4500), /allowQuestion: false/)
})


test('background flushes defer questions while an explicit manual or final flush may ask', async () => {
  const host = vm(), choices = []
  host.scheduleAutoSave = () => {}
  host.runFlush = async (final, _commitCell, _ime, allowQuestion) => { choices.push({ final, allowQuestion }); return true }
  await host.flushSave()
  await host.flushSave({ final: true })
  await host.flushSave({ allowQuestion: true })
  assert.deepEqual(choices, [{ final: false, allowQuestion: false }, { final: true, allowQuestion: true }, { final: false, allowQuestion: true }])
})

test('an explicit save during a background flush asks only when that flush did not save everything', async () => {
  for (const saved of [true, false]) {
    const host = vm(), questions = []
    let release
    host.scheduleAutoSave = () => {}
    host.runFlush = (final, _commitCell, _ime, allowQuestion) => {
      questions.push(allowQuestion)
      return allowQuestion ? Promise.resolve(true) : new Promise(r => { release = () => r(saved) })
    }
    const background = host.flushSave()
    const manual = host.flushSave({ commitCell: true, allowQuestion: true })
    await new Promise(r => setTimeout(r, 5))
    release()
    assert.equal(await background, saved)
    assert.equal(await manual, true)
    assert.deepEqual(questions, saved ? [false] : [false, true])
  }
})
