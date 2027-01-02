// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// V01: one message when an edit did not apply, the same for typing, the toolbar, Excel, PPT and AI edits.
import test from 'node:test'
import assert from 'node:assert/strict'
import vm from 'node:vm'
import { readFileSync, readdirSync } from 'node:fs'
import { editNotAppliedNotice } from '../../src/utils/editNotApplied.js'

const read = (p) => readFileSync(new URL('../../' + p, import.meta.url), 'utf8')
const KNOWN = new Set(['editor.inputErrors.EDIT_SPANS_CELLS', 'editor.sheetErrors.SHEET_PROTECTED_CELL', 'editor.sheetErrors.SHEET_WRITE_PARTIAL'])
const i18n = (locale) => ({ t: (k) => k, te: (k) => KNOWN.has(k), locale })
const notice = (r, o, l = 'en-US') => editNotAppliedNotice(r, o, i18n(l))

test('a coded refusal gets its own reason in the UI language, from any of the worker\'s fields', () => {
  assert.deepEqual(notice({ code: 'EDIT_SPANS_CELLS', message: '选区跨越' }),
    { title: 'editor.notApplied.title', reason: 'editor.inputErrors.EDIT_SPANS_CELLS' })
  for (const f of ['errorCode', 'error', 'message']) assert.equal(notice({ [f]: 'SHEET_PROTECTED_CELL' }).reason, 'editor.sheetErrors.SHEET_PROTECTED_CELL', f)
})
test('a Chinese worker message never reaches another language, and an unknown code is never shown', () => {
  const r = { message: '移动幻灯片未达预期位置: 目标第 4 页' }
  for (const l of ['en-US', 'de-DE', 'ja-JP', 'ar-SA']) assert.equal(notice(r, {}, l).reason, 'editor.notApplied.reason', l)
  assert.equal(notice(r, {}, 'zh-CN').reason, r.message)
  const en = { message: 'cell is merged' }
  assert.equal(notice(en, {}, 'en-US').reason, en.message)
  for (const l of ['zh-CN', 'de-DE', 'ar-SA']) assert.equal(notice(en, {}, l).reason, 'editor.notApplied.reason', l)
  assert.equal(notice({ error: 'SOME_NEW_CODE' }, {}, 'zh-CN').reason, 'editor.notApplied.reason')
  assert.equal(notice(null).reason, 'editor.notApplied.reason')
  assert.equal(notice({ localReason: '空のセルがありません' }, {}, 'ja-JP').reason, '空のセルがありません')
})
test('the title does not claim "not applied" when part of the edit may be in the document', () => {
  assert.equal(notice({ message: 'timeout' }, { sure: false }).title, 'editor.notApplied.titleUnsure')
  assert.equal(notice({ error: 'SHEET_WRITE_PARTIAL' }).title, 'editor.notApplied.titleUnsure')
  assert.deepEqual(notice({ success: false, code: 'EDITOR_RESULT_TIMEOUT', outcomeUnknown: true, message: '等待编辑器结果超时' }, {}, 'zh-CN'),
    { title: 'editor.notApplied.titleUnsure', reason: 'editor.notApplied.reasonUnsure' }, 'a timeout never says "try again" without checking')
  assert.equal(notice({ message: 'index out of range' }, { source: 'ai' }).title, 'editor.notApplied.titleAi')
  assert.equal(notice({ message: 'index out of range' }, { source: 'ai' }).reason, 'editor.notApplied.reasonAi', 'AI messages are written for the model')
})
test('a table that was changed and could not be put back says what is missing, never "not applied"', () => {
  const detail = { before: '5 × 3', after: '4 × 2', lost: '会议设备' }
  const r = { success: true, code: 'TABLE_CHANGE_PARTIAL', incomplete: true, detail, error: '表格已经被改动', message: '表格已经被改动' }
  const named = { t: (k, v) => v ? k + JSON.stringify(v) : k, te: (k) => k === 'editor.inputErrors.TABLE_CHANGE_PARTIAL', locale: 'de-DE' }
  assert.deepEqual(editNotAppliedNotice(r, { source: 'ai' }, named),
    { title: 'editor.notApplied.titleUnsure', reason: 'editor.inputErrors.TABLE_CHANGE_PARTIAL' + JSON.stringify(detail) })
  const words = { t: (k, v) => v ? k + JSON.stringify(v) : k, te: (k) => k === 'editor.sheetErrors.SHEET_SORT_FAILED', locale: 'de-DE' }
  assert.equal(editNotAppliedNotice({ error: 'SHEET_SORT_FAILED', detail: 'boom' }, {}, words).reason, 'editor.sheetErrors.SHEET_SORT_FAILED{}')
  for (const l of readdirSync(new URL('../../src/locales/', import.meta.url)).filter((d) => /^[a-z]{2}-[A-Z]{2}$/.test(d))) {
    const line = /inputErrors: \{.*/.exec(read(`src/locales/${l}/editor.js`))[0]
    for (const k of ['TABLE_MERGED_CELLS', 'TABLE_CHANGE_PARTIAL']) assert.match(line, new RegExp(`"${k}": "[^"]+"`), l + ' ' + k)
    const text = /"TABLE_CHANGE_PARTIAL": "([^"]*)"/.exec(line)[1]
    for (const v of ['{before}', '{after}', '{lost}']) assert.ok(text.includes(v), l + ' ' + v)
  }
})
test('the notice is in the row above the document, first of all, "Saved" steps back, and a later edit clears it', () => {
  const vue = read('src/components/LibreOfficeEditor.vue')
  const row = vue.slice(vue.indexOf('<EditorNoticeRow'), vue.indexOf('</EditorNoticeRow>'))
  assert.equal(row.match(/class="libre-not-applied[ "]/g).length, 3, 'in the row: it neither pushes nor covers the document')
  const orders = [...read('src/components/EditorNoticeRow.vue').matchAll(/:deep\(\.([\w-]+)\) \{ order: (-?\d+)/g)].map(m => [m[1], +m[2]])
  assert.deepEqual(orders.filter(([, o]) => o <= -4), [['libre-not-applied', -4]], 'nothing comes before it')
  assert.match(vue, /if \(this\.inputError\) return this\.\$t\('editor\.notApplied\.earlierSaved'\)\n\s+return this\.\$t\('editor\.status\.'/)
  assert.match(vue, /@changed="inputError = ''; onDocModified\(\)"\n\s+@not-applied="showEditNotApplied"/)
})
test('undo with nothing left to undo is not a failed edit', () => {
  for (const f of ['src/components/LibreOfficeEditor.vue', 'src/composables/zetaOfficeImeOverlay.js']) assert.match(read(f), /if \(result\?\.undone === 0 \|\| result\?\.redone === 0\) return/, f)
})
test('the toolbar has no toast of its own for a failed Word, Excel or PPT edit', () => {
  const bar = read('src/components/EditorToolbar.vue')
  for (const m of ['runCalcOp', 'runImpressOp', 'resolveAllRevisions', 'runHouseStyle', 'after']) {
    const at = bar.search(new RegExp(`\\n    (async )?${m}\\(`)), body = bar.slice(at, bar.indexOf('\n    },\n', at))
    assert.ok(at > 0 && /showOpFailure|'not-applied'/.test(body) && !body.includes('showToast'), m)
  }
})
test('every locale has the notice, and no reason repeats what the title says', () => {
  const dir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(dir).filter((d) => /^[a-z]{2}-[A-Z]{2}$/.test(d))
  assert.equal(locales.length, 20)
  for (const l of locales) {
    const src = read(`src/locales/${l}/editor.js`)
    const block = /notApplied: \{([\s\S]*?)\n  \},/.exec(src)?.[1] || ''
    for (const k of ['title', 'titleUnsure', 'titleAi', 'reason', 'reasonUnsure', 'reasonAi', 'earlierSaved']) assert.match(block, new RegExp(`\\b${k}: ".+"`), l + ' ' + k)
  }
  assert.doesNotMatch(read('src/locales/zh-CN/editor.js'), /EDIT_SPANS_CELLS[^\n]*未做改动/)
  assert.doesNotMatch(read('src/locales/en-US/editor.js'), /EDIT_SPANS_CELLS[^\n]*nothing was changed/)
})
test('a toolbar command hands back the refusal of the cells or the shape, not a success', () => {
  const src = read('src/zetaoffice/public/office_thread.js')
  const at = src.indexOf('  ui_command(p) {'), body = src.slice(at, src.indexOf('\n  },', at) + 5)
  const run = (calc, reply) => {
    const calls = []
    const inner = (p) => { calls.push(p); return reply }
    const realm = vm.createContext({
      EXEC: { sheet_format_cells: inner, slide_format_text: inner },
      UI_COMMANDS: { bold: '.uno:Bold', italic: 'i', underline: 'u', strikeout: 's', align_left: 'l', align_justify: 'j' },
      NATIVE_UI_KEYS: {}, formatPainterOn: () => false, nativeKeyDoc: () => false, dispatchUno: () => { throw new Error('must not dispatch') },
      isCalcDoc: () => calc, isImpressDoc: () => !calc, activeCalcSelection: () => ({ range: 'A1', cell: {} }), cellFormat: () => ({}),
      activeImpressContext: () => ({ slideNumber: 1, selectedShape: {}, selectedShapeName: 'T' }), shapeCharFormat: () => ({}),
    })
    const cmd = vm.runInContext(`({${body}}).ui_command`, realm)
    return { calls, send: (name) => cmd({ name }) }
  }
  const refusal = { success: false, code: 'SHEET_PROTECTED_CELL' }
  for (const calc of [true, false]) for (const name of ['bold', 'italic', 'underline', 'strikeout', 'align_left', 'align_justify']) {
    const no = run(calc, refusal)
    assert.equal(no.send(name), refusal, `${calc ? 'Excel' : 'PPT'} ${name}`)
    assert.equal(no.calls.length, 1)
    assert.equal(run(calc, { success: true }).send(name).success, true)
  }
})
