#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2212 (review of PR #2897), real engine, judged on the exported docx. A replace of more than 50 hits gives
// the event loop back every 30, with its undo group open. What the user does meanwhile (typing, Backspace, paste, bold,
// undo, accepting a revision) must give the file it gives after the replace, where the user's caret is, as an undo step
// of its own; a save in between must hold every revision and comment.
//
// Run:  npm run test:lowa-sliced-replace-interleave   (from frontend/). ONLY=<regex> runs some cases, OUT=<dir> keeps the files.
import { WHO, run, del, ins, para, comment, docx, plain, check, ok, exec, together, select, load, saved, readFile, same, diff, scenario, finish } from './_review-marks.mjs'

const HITS = 100
const FILE = docx([
  para(run('前言') + del('旧约') + ins('新约') + run('为准。')),
  para(run('用户在此处写字。')),
  ...Array.from({ length: HITS }, (_, i) => para(run(`第${i + 1}条 甲方应付款`) + (i % 10 === 0 ? del('原注') + ins('新注') : '') + (i % 25 === 0 ? comment(i / 25, run('有批注')) : '') + run('完。'))),
], HITS / 25)
// 甲→乙 and 付→收: two separate differences, so the hits are replaced one by one, in batches
const REPLACE = ['find_replace', { findText: '甲方应付款', replaceText: '乙方应收款', replaceAll: true }]
const others = (paras) => (paras.join('\n').match(new RegExp(`\\{(del|ins):${WHO}\\|[^}]*\\}|\\[\\d|\\d\\]|\\*\\d`, 'g')) || []).join(' ')
const replaced = (paras) => plain(paras).filter((p) => p.includes('乙方应收款')).length
const caret = () => select(1, 4)
const good = (label, results) => check(label, results.every((r) => r && r.success !== false), JSON.stringify(results.map((r) => r && r.message)))

const COMMANDS = [
  ['typing', [['insert_at_cursor', { text: '甲' }], ['insert_at_cursor', { text: '乙' }]]],
  ['Backspace', [['delete_backward', {}]]],
  ['paste', [['replace_selection', { text: '粘贴', clipboard: true }]]],
  ['bold', [['format_selection', { bold: true }]], () => select(1, 2, 1, 5)],
  ['accept', [['resolve_revision', { index: 0, action: 'accept' }]]],
]
for (const view of ['all', 'balloons', 'margin', 'final']) {
  for (const [name, commands, place = caret] of COMMANDS) {
    await scenario(`${view}, ${name} during a long replace`, async () => {
      await load(FILE, view)
      const original = await saved('original')
      // what the same steps give one after the other
      await ok(...REPLACE); const onlyReplaced = await saved('only-replaced')
      check('every hit is replaced', replaced(onlyReplaced) === HITS, String(replaced(onlyReplaced)))
      await place(); for (const c of commands) await ok(...c)
      const want = await saved('one-after-the-other')
      // One command can be more than one undo step (bold in the inline views: one for each script, and the last of them
      // changes nothing readFile shows). So count back to the original file; the replace is the last step of all.
      let steps = -1, left = want
      while (!same(original, left) && steps < 6) { await ok('undo'); steps++; left = await saved('one-step-less') }
      check('one after the other, undo gets back to the original file', same(original, left), diff(original, left))
      await load(FILE, view); await place()
      good('every command answers', await together([REPLACE, ...commands]))
      const got = await saved('together')
      check('same file as one after the other', same(want, got), diff(want, got))
      for (let i = 0; i < steps; i++) await ok('undo')
      const undone = await saved('undone')
      check('undo takes back the user\'s edit and nothing of the replace', same(onlyReplaced, undone), diff(onlyReplaced, undone))
      await ok('undo')
      const back = await saved('undone-replace')
      check('one more undo gives the original file', same(original, back), diff(original, back))
    })
  }
  for (const [how, undo] of [['undo', ['undo', {}]], ['undo from the context menu', ['debug_mur_native', { url: '.uno:Undo' }]]]) {
    await scenario(`${view}, ${how} during a long replace`, async () => {
      await load(FILE, view); await caret()
      await ok('insert_at_cursor', { text: '先写' })
      const typed = await saved('typed')
      good('every command answers', await together([REPLACE, undo]))
      const got = await saved('undone')
      check('the replace is undone, the text typed before it stays', same(typed, got), diff(typed, got))
    })
  }
  await scenario(`${view}, a save during a long replace`, async () => {
    await load(FILE, view); await caret()
    const original = await saved('original')
    const [r, mid, typed] = await together([REPLACE, ['export_document', { name: 'mid.docx' }], ['insert_at_cursor', { text: '字' }]])
    good('every command answers', [r, mid, typed])
    const between = readFile(mid.bytes), end = await saved('end')
    check('the save came between two batches', replaced(between) > 0 && replaced(between) < HITS, String(replaced(between)))
    check('it holds every revision and comment of the other lawyer', others(between) === others(original), `${others(original)} / ${others(between)}`)
    check('it holds a tracked deletion for each hit replaced so far', (between.join('\n').match(/\{del:(?!审阅人)[^|]*\|甲\}/g) || []).length === replaced(between), between[2])
    check('the replace goes on to the end', replaced(end) === HITS, String(replaced(end)))
    check('and keeps every revision and comment', others(end) === others(original), others(end))
    await ok('undo'); await ok('undo')
    const back = await saved('undone')
    check('two undo give the original file', same(original, back), diff(original, back))
  })
}
await finish()
