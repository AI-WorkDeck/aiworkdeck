// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3142: a save no longer counts the revisions. The host asks for the count only after the server found some
// missing, and tells what the user removed from what the export lost. The real component's save path runs here against a
// small engine (a model with revisions and an edit generation) and a small server (compares each file with the last one).
import { test, afterEach } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import * as barriers from '../../src/utils/checkpointSaveBarrier.js'

const source = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const body = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  .replace(/^import OfficeNavigation .*$/m, 'const OfficeNavigation = {}')
  .replace(/^import .*$/gm, '').replace(/export default \{/, 'return {')
const vms = []
afterEach(() => { for (const vm of vms.splice(0)) for (const t of ['_saveTimer', '_saveRetryTimer', '_slowSaveTimer', '_officeCountTimer']) clearTimeout(vm[t]) })

let nextId = 3142000
// model: what the editor holds; lose: revisions the export drops although the model has them. `ins` of them are insertions,
// the rest deletions. table: marks of paragraph ends before a table and of rows, which the model does not hold and the
// export puts back; settled: those of them that went with their change.
function setup({ revisions = 5, comments = 0, ins = 0, table = 0, kind = 'writer' } = {}) {
  const w = { model: { revisions, comments, ins }, disk: { ins, del: revisions - ins + table, comments }, settled: 0, lose: 0, gen: 1, log: [], asked: [], sent: [], onCount: null }
  w.features = () => {
    const { ins, ...counts } = w.model
    return kind === 'writer' ? { ...counts, ins, del: counts.revisions - ins } : counts
  }
  const edit = change => { Object.assign(w.model, change); w.gen++; w.vm.dirty = true }
  const executor = { executeCommand: async (action, p) => {
    w.log.push(action)
    if (action === 'get_office_features') {
      const at = w.gen
      if (p.editSession && p.editGen !== at) return { success: false, code: 'REVIEW_READ_SUPERSEDED' }
      const officeFeatures = w.unknown ? null : w.features()
      const stop = w.onCount && await w.onCount(p)
      if (stop) return { success: false, code: 'REVIEW_READ_SUPERSEDED' }
      return { success: true, officeFeatures, editSession: 's', editGen: at }
    }
    if (action !== 'export_document') return { success: true }
    const res = { success: true, bytes: [1], editSession: 's', editGen: w.gen }
    w.exported = { ins: w.model.ins, del: Math.max(0, w.model.revisions - w.model.ins + table - w.settled - w.lose), comments: w.model.comments }
    if (w.settled) res.settledRevisions = w.settled
    const c = p.officeCountedAt
    if (kind !== 'writer' || (c && c.editGen !== w.gen)) { res.officeFeatures = w.features(); if (c) w.log.push('counted in export') }
    if (p.saveSnapshotId) w.vm.onSaveSnapshot({ saveSnapshotId: p.saveSnapshotId })
    return res
  } }
  const timers = []
  const wait = (fn, ms) => { if (ms === 500) { timers.push(fn); return 0 } return setTimeout(fn, ms) }
  const options = new Function(...Object.keys(barriers), 'ReviewPanel', 'EditorToolbar', 'EvidenceStaleBar', 'getFileWriteUrl',
    'stampApplication', 'documentStampApplication', 'uni', 'setTimeout', body)(...Object.values(barriers),
    null, null, null, id => '/upload/' + id, async b => b, async () => null, { $emit() {} }, wait)
  const vm = w.vm = { ready: true, projectId: 1, file: { id: nextId++, name: 'a.docx', fileType: 'docx' }, statusKey: 'ready', docKind: kind,
    dirty: true, saving: false, $t: k => k, executor }
  for (const [k, fn] of Object.entries(options.methods)) vm[k] = fn.bind(vm)
  Object.assign(vm, { appendLog() {}, scheduleAnchorCheck() {}, noteViewPosition() {}, scheduleAutoSave() {}, scheduleProvenanceReload() {},
    handleOfficeContentLoss: async (_bytes, draft) => { w.asked.push(draft.findings); vm.officeLossWaiting = true; return false },
    uploadBytes: async (_url, _u8, _name, intent) => {
      w.sent.push(intent)
      if (w.consent) { w.disk = w.exported; return }
      const less = k => Math.max(0, w.disk[k] - w.exported[k])
      const findings = [['revisions', less('ins') + less('del')], ['comments', less('comments')]].map(([kind, n]) => ({ kind, count: n - (intent[kind] || 0) })).filter(f => f.count > 0)
      if (findings.length) throw Object.assign(new Error('HTTP 422'), { status: 422, saveNotPublished: true, officeDraft: { id: 'd', findings } })
      w.disk = w.exported
    } })
  vms.push(vm)
  // what the idle timer after opening or saving does
  const idle = async () => { while (timers.length) { timers.shift()(); await new Promise(r => setImmediate(r)) } }
  const opened = async () => { vm._officeSettled = 0; vm.countOfficeBaseline({ editSession: 's', editGen: w.gen }); await idle(); w.log.length = 0 }
  return Object.assign(w, { edit, idle, opened })
}
const counts = w => w.log.filter(a => a === 'get_office_features').length

test('an ordinary save does not count; the count follows when the editor is idle', async () => {
  const w = setup(); await w.opened()
  assert.deepEqual(w.vm._officeModelBaseline, { revisions: 5, comments: 0, ins: 0, del: 5 })
  w.edit({ revisions: 6 })
  assert.equal(await w.vm.flushSave(), true)
  assert.deepEqual(w.log.filter(a => /count|feature|export/.test(a)), ['export_document'])
  await w.idle()
  assert.equal(counts(w), 1); assert.deepEqual(w.vm._officeModelBaseline, { revisions: 6, comments: 0, ins: 0, del: 6 })
})

for (const [what, before, after, intent] of [
  ['accepting or rejecting revisions', { revisions: 5 }, { revisions: 2 }, { revisions: 3 }],
  ['deleting comments', { revisions: 5, comments: 3 }, { comments: 1 }, { comments: 2 }],
]) {
  test(what + ' is not taken for a loss: counted after the refusal, then saved without a question', async () => {
    const w = setup(before); await w.opened()
    w.edit(after)
    assert.equal(await w.vm.flushSave(), true)
    assert.deepEqual(w.sent, [{}, intent]); assert.deepEqual(w.asked, [])
    assert.equal(counts(w), 1); assert.equal(w.vm.dirty, false)
    assert.ok(!w.log.includes('counted in export'), 'the sliced count is used, the export does not count again')
    assert.deepEqual(w.disk, w.exported); assert.deepEqual(w.vm._officeModelBaseline, w.features())
  })
}

test('revisions the export lost are still stopped, also when the user removed others at the same time', async () => {
  for (const [removed, left, uploads] of [[0, 2, 1], [1, 2, 2]]) {
    const w = setup(); await w.opened()
    w.edit({ revisions: 5 - removed }); w.lose = 2
    assert.equal(await w.vm.flushSave(), false)
    assert.equal(counts(w), 1, 'the editor was asked what it holds')
    assert.equal(w.sent.length, uploads); assert.equal(w.asked.length, 1)
    assert.equal(w.asked[0][0].count, left, 'only what the user removed is allowed for')
    assert.equal(w.disk.del, 5); assert.equal(w.vm.dirty, true)
  }
})

test('a whole paragraph settled is not taken for a loss, in the text and right before a table', async () => {
  // its words and its end; before a table only the words are in the model, and the export tells of the end
  for (const [change, settled] of [[{ revisions: 3 }, 0], [{ revisions: 4 }, 1], [{ revisions: 5 }, 1]]) {
    const w = setup({ table: 1 }); await w.opened()
    w.edit(change); w.settled = settled
    assert.equal(await w.vm.flushSave(), true)
    assert.deepEqual(w.sent, [{}, { revisions: 5 - change.revisions + settled }]); assert.deepEqual(w.asked, [])
    await w.idle()
    // The same mark is allowed for once: the export goes on telling of it, compared with the opened file.
    w.edit({}); w.lose = 1
    assert.equal(await w.vm.flushSave(), false)
    assert.equal(w.asked[0][0].count, 1)
  }
})

test('a paragraph end the export lost is stopped, also when another paragraph was settled at the same time', async () => {
  const w = setup({ table: 2 }); await w.opened()
  w.edit({ revisions: 4 }); w.settled = 1; w.lose = 1
  assert.equal(await w.vm.flushSave(), false)
  assert.deepEqual(w.sent[1], { revisions: 2 }); assert.equal(w.asked[0][0].count, 1)
})

test('words typed as a change do not hide that a deletion was settled', async () => {
  const w = setup(); await w.opened()
  w.edit({ revisions: 5, ins: 2 }) // two deletions fewer, two insertions more
  assert.equal(await w.vm.flushSave(), true)
  assert.deepEqual(w.sent, [{}, { revisions: 2 }]); assert.deepEqual(w.asked, [])
})

test('edited before the count after opening finished: the baseline is unknown, a refusal asks', async () => {
  const w = setup()
  w.vm.countOfficeBaseline({ editSession: 's', editGen: w.gen })
  w.edit({ revisions: 2 }); await w.idle()
  assert.equal(w.vm._officeModelBaseline ?? null, null)
  assert.equal(await w.vm.flushSave(), false)
  assert.equal(w.asked.length, 1); assert.deepEqual(w.sent, [{}])
})

test('typing on while the editor counts: the repeated export counts for its own bytes', async () => {
  const w = setup(); await w.opened()
  w.edit({ revisions: 4 })
  let n = 0
  w.onCount = () => { if (!n++) w.edit({ revisions: 1 }) } // the count says 4, the bytes sent hold 1
  assert.equal(await w.vm.flushSave(), true)
  assert.deepEqual(w.sent, [{}, { revisions: 4 }]); assert.ok(w.log.includes('counted in export')); assert.deepEqual(w.asked, [])
  const v = setup(); await v.opened()
  v.edit({ revisions: 4 }); v.onCount = p => !p.editSession // never still: superseded
  assert.equal(await v.vm.flushSave(), true)
  assert.deepEqual(v.sent, [{}, { revisions: 1 }]); assert.ok(v.log.includes('counted in export'))
})

test('an editor that cannot tell is no evidence of a removal', async () => {
  for (const fail of [w => { w.unknown = true }, w => { w.onCount = () => { throw new Error('timeout') } }]) {
    const w = setup(); await w.opened()
    w.edit({ revisions: 2 }); fail(w)
    assert.equal(await w.vm.flushSave(), false)
    assert.equal(w.asked.length, 1); assert.deepEqual(w.sent, [{}])
  }
})

test('after the user saved a loss anyway the old number does not let the next one through', async () => {
  const w = setup(); await w.opened()
  w.edit({}); w.lose = 2
  assert.equal(await w.vm.flushSave(), false)
  w.consent = true
  assert.equal(await w.vm.retrySave(), true)
  assert.equal(w.vm._officeModelBaseline, null)
  await w.idle()
  assert.deepEqual(w.vm._officeModelBaseline, w.features())
})

test('a repeat that is stopped leaves the document unsaved', async () => {
  const w = setup(); await w.opened()
  w.edit({ revisions: 2 })
  w.onCount = () => { barriers.beginCheckpointSaveBarrier(1, w.vm.file.id, 'restore') }
  assert.equal(await w.vm.flushSave(), false)
  barriers.endCheckpointSaveBarrier(1, w.vm.file.id, 'restore')
  assert.equal(w.sent.length, 1); assert.equal(w.vm.dirty, true)
})

test('a late count belongs to the file and save it was asked for', async () => {
  const w = setup(); await w.opened()
  let release
  w.onCount = () => new Promise(r => { release = r })
  w.vm.countOfficeBaseline({ editSession: 's', editGen: w.gen })
  const idle = w.idle(); await new Promise(r => setImmediate(r))
  w.vm.invalidateBackendSaveHint(); release(); await idle; await new Promise(r => setImmediate(r))
  assert.equal(w.vm._officeModelBaseline, null)
})

test('Excel and PPT keep counting in the export and need no second request', async () => {
  const w = setup({ revisions: 0, comments: 3, kind: 'calc' })
  w.vm._officeModelBaseline = { revisions: 0, comments: 3 }
  w.edit({ comments: 1 })
  assert.equal(await w.vm.flushSave(), true)
  assert.deepEqual(w.sent, [{ comments: 2 }]); assert.equal(counts(w), 0)
  assert.deepEqual(w.vm._officeModelBaseline, { revisions: 0, comments: 1 })
})

test('an earlier upload refused when sent again is dropped, and this save sends its own bytes', async () => {
  const w = setup(); await w.opened()
  w.edit({ revisions: 2 })
  const pending = w.vm._localContentPending = { fileId: w.vm.file.id, projectId: 1, saveContext: 0, operationId: 'op',
    generation: barriers.documentCheckpointGeneration(1, w.vm.file.id) }
  w.vm.uploadPendingLocalContent = async p => { assert.equal(p, pending); throw Object.assign(new Error('HTTP 422'), { saveNotPublished: true, officeDraft: { findings: [{ kind: 'revisions', count: 3 }] } }) }
  assert.equal(await w.vm.flushSave(), true)
  assert.equal(w.vm._localContentPending, null); assert.deepEqual(w.sent, [{}, { revisions: 3 }])
})
