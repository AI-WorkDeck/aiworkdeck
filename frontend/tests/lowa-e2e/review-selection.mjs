#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2182, #2257, real engine, judged on the exported docx, each edit undone and redone in one step:
//  - #2182: with changes not recorded, an edit that removes all the text of a comment removes the comment, as in Word.
//    A comment that keeps some text (another reviewer's hidden deletion included) stays, and so does every comment when
//    the edit is recorded (the AI's edits are);
//  - #2257: Accept or Reject on a selection over several changes resolves them all and nothing outside. Final view
//    leaves the deletions it hides and says how many.
//
// Run:  npm run test:lowa-review-selection   (from frontend/). ONLY=<regex> runs some cases, OUT=<dir> keeps the files.
import { WHO, run, del, ins, para, comment, docx, check, ok, select, load, saved, same, diff, keys, roundTrip, scenario, finish } from './_review-marks.mjs'

const table = (rows) => `<w:tbl><w:tblPr><w:tblW w:w="6000" w:type="dxa"/></w:tblPr><w:tblGrid>${'<w:gridCol w:w="3000"/>'.repeat(2)}</w:tblGrid>${rows.map((r) => `<w:tr>${r.map((c) => `<w:tc><w:tcPr><w:tcW w:w="3000" w:type="dxa"/></w:tcPr>${para(c)}</w:tc>`).join('')}</w:tr>`).join('')}</w:tbl>`
const COMMENTS = docx([para(run('首段')), para(run('前文') + comment(0, run('被批注文字')) + run('后文')), para(run('头') + comment(1, run('半删') + del('他删')) + run('尾')), para(run('末段'))], 2)
const CHANGES = docx([para(run('前') + ins('甲增', '张三') + run('一') + del('乙删', '李四') + run('二') + ins('丙增', '王五') + run('三') + ins('外部', '赵六')), para(run('末段'))])
const IN_TABLE = docx([para(run('表前') + ins('前增', '张三') + run('一')), table([[run('A') + ins('甲增', '李四'), run('B') + del('乙删', '王五')], [run('C') + ins('丙增', '张三'), run('D')]]), para(run('二') + del('后删', '李四') + run('三')), para(run('末') + ins('外部', '赵六'))])
// the second comment as the engine writes it: its end inside the deletion, its number the position in the file
const second = (n, t = '半删') => `头[${n}${t}{del:${WHO}|他删${n}]*${n}}尾`
const is = (got, want) => check('the file is as expected', same(want, got), diff(want, got))

for (const view of ['all', 'final', 'balloons', 'margin']) {
  for (const [how, edit, left] of [
    ['Backspace', () => keys(['Backspace']), ''], ['typing', () => keys(['x']), 'x'],
    ['paste', () => ok('replace_selection', { text: '甲方', clipboard: true }), '甲方'], ['cut', () => ok('delete_selection'), ''],
    ["Cut in Writer's own menu", () => ok('debug_mur_native', { url: '.uno:Cut' }), ''],
    ["Paste in Writer's own menu", () => ok('debug_mur_native', { url: '.uno:Paste' }), '段']]) {
    await scenario(`${view}, not recorded, ${how} over all the text of a comment`, async () => {
      await load(COMMENTS, view, false)
      if (how.startsWith('Paste')) { await select(0, 1, 0, 2); await ok('debug_mur_native', { url: '.uno:Copy' }) }
      await select(1, 2, 1, 7)
      is(await roundTrip(edit), ['首段', `前文${left}后文`, second(0), '末段'])
    })
  }
  for (const name of ['Cut', 'Paste']) await scenario(`${view}, recorded, ${name} in Writer's own menu over all the text of a comment`, async () => {
    await load(COMMENTS, view)
    await select(0, 1, 0, 2); await ok('debug_mur_native', { url: '.uno:Copy' })
    await select(1, 2, 1, 7)
    const after = await roundTrip(() => ok('debug_mur_native', { url: `.uno:${name}` }))
    check('the comment keeps its range in the file', /\[0.*0\].*\*0/.test(after[1]), after[1])
  })
  await scenario(`${view}, not recorded, Backspace over part of a comment's text`, async () => {
    await load(COMMENTS, view, false)
    await select(1, 2, 1, 5)
    is(await roundTrip(() => keys(['Backspace'])), ['首段', '前文[0文字0]*0后文', second(1), '末段'])
  })
  await scenario(`${view}, not recorded, Backspace over the text beside another reviewer's deletion in a comment`, async () => {
    await load(COMMENTS, view, false)
    await select(2, 1, 2, 3)
    is(await roundTrip(() => keys(['Backspace'])), ['首段', '前文[0被批注文字0]*0后文', second(1, ''), '末段'])
  })
  await scenario(`${view}, the AI deletes all the text of a comment`, async () => {
    await load(COMMENTS, view, false)
    await select(1, 2, 1, 7)
    const after = await roundTrip(() => ok('delete_selection', { __agent: true }))
    check('the deletion is recorded and the comment keeps its range', /^前文\[0\{del:[^|]*\|被批注文字\}?0\]/.test(after[1]) && after[1].includes('*0'), after[1])
  })

  const beside = view === 'balloons' || view === 'margin'   // these views take deleted text out of the body
  for (const action of ['accept', 'reject']) {
    const keep = (who, t) => `{del:${who}|${t}}`
    const added = (t) => (action === 'accept' ? t : ''), struck = (who, t) => (view === 'final' ? keep(who, t) : action === 'accept' ? '' : t)
    const press = (hidden) => async () => {
      const r = await ok('resolve_revision_at_cursor', { action })
      check('the hidden deletions left are counted', (r.hiddenSkipped || 0) === (view === 'final' ? hidden : 0), JSON.stringify(r).slice(0, 200))
    }
    await scenario(`${view}, ${action} a selection over three reviewers' changes`, async () => {
      await load(CHANGES, view)
      await select(0, 1, 0, beside ? 7 : 9)
      is(await roundTrip(press(1)), [`前${added('甲增')}一${struck('李四', '乙删')}二${added('丙增')}三{ins:赵六|外部}`, '末段'])
    })
    await scenario(`${view}, ${action} a selection over a whole table`, async () => {
      await load(IN_TABLE, view)
      await select(0, 0, 1, -1)
      is(await roundTrip(press(2)), [`表前${added('前增')}一`, `A${added('甲增')}`, `B${struck('王五', '乙删')}`, `C${added('丙增')}`, 'D', `二${struck('李四', '后删')}三`, '末{ins:赵六|外部}'])
    })
    await scenario(`${view}, ${action} selected table cells`, async () => {
      await load(IN_TABLE, view)
      await ok('debug_mur_cells', { range: 'A1:A2' })
      is(await roundTrip(press(0)), ['表前{ins:张三|前增}一', `A${added('甲增')}`, `B${keep('王五', '乙删')}`, `C${added('丙增')}`, 'D', `二${keep('李四', '后删')}三`, '末{ins:赵六|外部}'])
    })
  }
}

await finish()
