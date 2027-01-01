#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2183, #2212, #2247, real engine, judged on the exported docx (text, w:ins/w:del with authors, deleted
// paragraph marks, w:commentRangeStart/End and references):
//  - #2183: deleting all the text of a comment keeps the comment's range; undo gives the original file back. The range
//    also survives opening in and switching to the views that move deleted text beside the page;
//  - #2212: there, undo then redo after another reviewer's deletion must come back, with the caret at the edit;
//  - an edit made in one view and undone or redone in another comes back whole, other reviewers' deletions included;
//  - fast typing, Backspace, bold and a table cell selection give in Balloons and Margin what they give inline;
//  - #2247: Delete before a paragraph whose mark another lawyer deleted takes one paragraph mark and no text.
//
// Run:  npm run test:lowa-margin-undo-review-marks   (from frontend/). ONLY=<regex> runs some cases, OUT=<dir> keeps the files.
import { WHO, run, del, ins, para, comment, docx, plain, check, ok, select, load, saved, same, diff, keys, roundTrip, scenario, finish } from './_review-marks.mjs'

const COMMENT = docx([para(run('第一段正文。')), para(run('前文') + comment(0, run('被批注文字')) + run('后文')), para(run('第三段正文。'))], 1)
const ON_DELETED = docx([para(run('首段')), para(run('前') + comment(0, del('全删')) + run('中') + comment(1, run('半') + del('删')) + run('后')), para(run('末段'))], 2)
const PRICE = docx([para(run('买卖合同')), para(run('第一条 标的')), para(run('出卖人应交付') + del('五百') + ins('六百') + run('把约定型号的办公椅。')), para(run('第二条 价款')), para(run('买受人应付') + del('十') + ins('八') + run('万元。'))])
const TABLE = docx([para(run('表前') + del('删去') + run('文字')), `<w:tbl><w:tblPr><w:tblW w:w="6000" w:type="dxa"/></w:tblPr><w:tblGrid>${'<w:gridCol w:w="2000"/>'.repeat(3)}</w:tblGrid>${['一', '二', '三'].map((r) => `<w:tr>${['甲', '乙', '丙'].map((c) => `<w:tc><w:tcPr><w:tcW w:w="2000" w:type="dxa"/></w:tcPr>${para(run(c + r))}</w:tc>`).join('')}</w:tr>`).join('')}</w:tbl>`, para(run('表后'))])
const MARK = docx([para(run('第一段')), para(run('第二段交货')), para(run('第三段争议提交仲裁'), true), para(run('第四段自签署生效'))])

for (const view of ['balloons', 'margin', 'final', 'all']) {
  for (const [how, edit] of [['Backspace', () => keys(['Backspace'])], ['paste over', () => ok('replace_selection', { text: '甲方', clipboard: true })]]) {
    await scenario(`${view}, ${how} on all the text of a comment`, async () => {
      await load(COMMENT, view)
      await select(1, 2, 1, 7)
      const after = await roundTrip(edit)
      check('the comment keeps its range in the edited file', /\[0.*0\].*\*0/.test(after[1]), after[1])
    })
  }
  await scenario(`${view}, Backspace after another reviewer's deletion`, async () => {
    await load(PRICE, view)
    const at = (await ok('get_paragraph', { index: 2 })).text.indexOf('型号')
    await ok('select_paragraph', { index: 2 }); await ok('collapse_selection', { to: 'start' })
    for (let i = 0; i < at + 1; i++) await ok('move_cursor', { dir: 'right' })
    await roundTrip(() => keys(['Backspace']))
    await ok('insert_at_cursor', { text: '样' })
    const typed = plain(await saved('typed'))
    check('typing after redo goes where the edit was', typed[2] === '出卖人应交付六百把约定样号的办公椅。', JSON.stringify(typed))
  })
  await scenario(`${view}, Delete before a paragraph whose mark is deleted`, async () => {
    await load(MARK, view)
    await select(1, -1)
    const after = await roundTrip(() => keys(['Delete']))
    check('only the paragraph mark is deleted', after[1].startsWith('第二段交货 ¶del:') && after[2] === `第三段争议提交仲裁 ¶del:${WHO}` && after[3] === '第四段自签署生效', JSON.stringify(after))
  })
}

// What each edit gives inline is the measure for the views that show deleted text beside the page.
const inline = {}
for (const view of ['all', 'balloons', 'margin']) {
  const compare = (key, got) => { if (view === 'all') inline[key] = got; else check('same file as the inline view', !!inline[key] && same(inline[key], got), inline[key] ? diff(inline[key], got) : 'the inline case did not run') }
  await scenario(`${view}, fast typing and Backspace`, async () => {
    await load(PRICE, view)
    await select(4, -1)
    const before = await saved('before')
    await keys([...'abcdef'])
    const typed = await saved('typed')
    check('every key is in the file, in order', plain(typed)[4] === '买受人应付八万元。abcdef', typed[4])
    let undone = typed   // the engine joins typed characters into fewer undo steps
    for (let i = 0; i < 6 && !same(undone, before); i++) { await ok('undo'); undone = await saved('undone') }
    check('undo gives the original file', same(before, undone), diff(before, undone))
    await load(PRICE, view)
    await select(3, -1)
    compare('keys', await roundTrip(() => keys(Array(5).fill('Backspace')), 5))
  })
  await scenario(`${view}, bold`, async () => {
    await load(PRICE, view)
    await select(3, 0, 3, 3)
    compare('bold', await roundTrip(() => ok('ui_command', { name: 'bold' })))
  })
  await scenario(`${view}, a selection of table cells`, async () => {
    await load(TABLE, view)
    await ok('debug_mur_cells', { range: 'A1:B2' })
    compare('cells', await roundTrip(() => ok('delete_backward')))
  })
}
for (const view of ['balloons', 'margin']) await scenario(`${view}, comments on deleted text`, async () => {
  await load(ON_DELETED, 'all')
  const want = await saved('all')
  check('fixture: both comments have a range', /\[0.*0\]/.test(want[1]) && /\[1.*1\]/.test(want[1]), want[1])
  await ok('set_revision_view', { mode: view })
  const switched = await saved('switched')
  check('switching to the view keeps the file', same(want, switched), diff(want, switched))
  await load(ON_DELETED, view)
  const opened = await saved('opened')
  check('opening in the view keeps the file', same(want, opened), diff(want, opened))
})

const ACROSS = docx([para(run('首') + del('他删一', '李四') + run('段落')), para(run('前文') + comment(0, run('被批注') + del('他删', '李四') + run('文字')) + run('后文')), para(run('中') + ins('他增', '张三') + run('段')), para(run('末段'))], 1)
const VIEWS = ['all', 'final', 'balloons', 'margin']
for (const from of VIEWS) for (const to of VIEWS) if (from !== to) {
  for (const [name, at, list] of [['typing', [2, 1], ['x', 'y']], ["Backspace over a comment's text", [1, 2, 1, 5], ['Backspace']]]) {
    await scenario(`${name} in ${from}, undone in ${to}`, async () => {
      await load(ACROSS, from)
      await select(...at)
      const before = await saved('before')
      await keys(list)
      const after = await saved('after')
      check('the edit is in the file', !same(before, after))
      await ok('set_revision_view', { mode: to })
      let steps = 0, now = after
      while (steps < list.length && !same(before, now)) { await ok('undo'); steps++; now = await saved('undone') }
      check('undo gives the original file', same(before, now), diff(before, now))
      for (let i = 0; i < steps; i++) await ok('redo')
      now = await saved('redone')
      check('redo gives the edited file', same(after, now), diff(after, now))
    })
  }
}
// Undone before the switch, redone after it (review of PR 2904): the entry waits on the redo stack while the view changes.
const step = async (what, kind, want) => { await ok(kind); const now = await saved(kind); check(what, same(want, now), diff(want, now)) }
for (const from of ['all', 'final']) for (const to of ['balloons', 'margin']) {
  for (const [name, at, list] of [['typing', [2, 1], ['x', 'y']], ["Backspace over a comment's text", [1, 2, 1, 5], ['Backspace']]]) {
    await scenario(`${name} in ${from}, undone there, redone in ${to}`, async () => {
      await load(ACROSS, from)
      await select(...at)
      const before = await saved('before')
      await keys(list)
      const after = await saved('after')
      check('the edit is in the file', !same(before, after))
      let steps = 0, now = after
      while (steps < list.length && !same(before, now)) { await ok('undo'); steps++; now = await saved('undone') }
      check('undo gives the original file', same(before, now), diff(before, now))
      await ok('set_revision_view', { mode: to })
      for (let i = 0; i < steps; i++) await ok('redo')
      now = await saved('redone')
      check('redo gives the edited file', same(after, now), diff(after, now))
      for (let i = 0; i < steps; i++) await ok('undo')
      now = await saved('undone-again')
      check('undo again gives the original file', same(before, now), diff(before, now))
    })
  }
  await scenario(`two edits in ${from}, both undone, one redone, then ${to}`, async () => {
    await load(ACROSS, from)
    const before = await saved('before')
    await select(2, 1); await keys(['x'])
    const first = await saved('first')
    await select(1, 2, 1, 5); await keys(['Backspace'])
    const second = await saved('second')
    check('both edits are in the file', !same(before, first) && !same(first, second))
    await step('undo in the first view takes back the second edit', 'undo', first)
    await step('undo in the first view takes back the first edit', 'undo', before)
    await step('redo in the first view brings the first edit back', 'redo', first)
    await ok('set_revision_view', { mode: to })
    await step('redo brings the second edit back', 'redo', second)
    await step('undo takes back the second edit', 'undo', first)
    await step('undo takes back the first edit', 'undo', before)
    await step('redo brings the first edit back again', 'redo', first)
    await select(3, 0, 3, 2)
    await roundTrip(() => ok('debug_mur_native', { url: '.uno:Bold' }))
    await step('undo takes back the new edit', 'undo', first)
    await step('undo takes back the first edit under it', 'undo', before)
  })
  await scenario(`typing in ${from}, undone there, then a new edit in ${to}`, async () => {
    await load(ACROSS, from)
    const before = await saved('before')
    await select(2, 1); await keys(['x'])
    await step('undo gives the original file', 'undo', before)
    await ok('set_revision_view', { mode: to })
    await select(3, 0, 3, 2)
    await roundTrip(() => ok('debug_mur_native', { url: '.uno:Bold' }))
    await step('undo takes back the new edit', 'undo', before)
  })
}
// the entry Writer's own menu records in the margin view itself, above one recorded before the switch
const ORIGINAL = ['首{del:李四|他删一}段落', '前文[0被批注{del:李四|他删}文字0]*0后文', '中{ins:张三|他增}段', '末段']
for (const view of ['balloons', 'margin']) await scenario(`${view}, Bold in Writer's own menu after typing in all`, async () => {
  await load(ACROSS, 'all')
  await select(2, 1); await keys(['x'])
  await ok('set_revision_view', { mode: view })
  await select(3, 0, 3, 2)
  await roundTrip(() => ok('debug_mur_native', { url: '.uno:Bold' }))
  await ok('undo'); await ok('undo')
  const now = await saved('undone')
  check('undoing the typing too gives the original file', same(ORIGINAL, now), diff(ORIGINAL, now))
})

await finish()
