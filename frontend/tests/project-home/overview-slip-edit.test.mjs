// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 误触矩阵：左栏五个字段的保存与冲突提示。做法见 _slip-matrix.mjs（dev-board#2641）
import { settle, SLIPS, TASKS, FILLED, done, same, table, untouched, LEFT_NETS, LEFT } from './_slip-matrix.mjs'

// ---- 左栏保存 ----
/** 存下来的就是他写的那句，或者没存成、字还在 */
const savedAs = (key, value) => ({ db, me }) => {
  if (done(db).length) return '连带完成了任务'
  if (db.fields[key] === value) return me.holds(key, value) && me.home.vm().$refs.profileHeader.conflict !== null ? '存成了却还在提示冲突' : ''
  return me.holds(key, value) ? '' : `写的字丢了：库里是 ${JSON.stringify(db.fields[key])}`
}
for (const key of ['client', 'counterparty', 'openedAt', 'nextStep']) {
  const seed = () => ({ tasks: TASKS(), fields: { ...FILLED, nextStep: '旧的' } })
  const setup = async (me) => { await me.edit(key); me.typeInto(me.input(), '新写的') }
  table(`保存 ${key}（回车）`, {
    seed, setup, nets: LEFT_NETS, slips: LEFT.filter((s) => s.by !== 'mouse' && s.key !== ' '),
    act: (me, slip) => (slip.by === 'hold' ? me.hold('Enter', slip.ms) : me.press('Enter')),
    ok: savedAs(key, '新写的'),
  })
  table(`保存 ${key}（失焦：点到别处），第二下落在写按钮上`, {
    seed, setup, nets: LEFT_NETS, slips: SLIPS.filter((s) => s.by === 'mouse'),
    act: async (me) => { document.activeElement.blur(); await settle() },
    ok: ({ db, me }) => (db.fields[key] === '新写的' || me.holds(key, '新写的') ? '' : '写的字丢了') || (done(db).length <= 1 ? '' : '完成了不止一件'),
  })
  table(`打开 ${key} 原样离开`, {
    seed, setup: (me) => me.edit(key), nets: ['0'], slips: LEFT.filter((s) => s.by !== 'mouse'),
    act: (me, slip) => (slip.by === 'hold' ? me.hold('Enter', slip.ms) : me.press(slip.key === ' ' ? 'Enter' : 'Enter')),
    ok: untouched,
  })
}
table('选事项类型（方向键 + 回车）', {
  seed: () => ({ tasks: TASKS(), fields: { ...FILLED, matterType: '' } }), nets: LEFT_NETS, slips: LEFT.filter((s) => s.by !== 'mouse'),
  setup: async (me) => { await me.click(me.home.$('.profile-edit-btn')); await me.pass(1300); await me.press('Enter'); await me.press('ArrowDown'); await me.pass(100) },
  act: (me, slip) => (slip.by === 'hold' ? me.hold('Enter', slip.ms) : me.press(slip.key || 'Enter')),
  ok: savedAs('matterType', '资本市场证券'),
})
table('选事项类型（鼠标）', {
  seed: () => ({ tasks: TASKS(), fields: { ...FILLED, matterType: '' } }), nets: LEFT_NETS, slips: LEFT.filter((s) => s.by === 'mouse'),
  setup: async (me) => { await me.click(me.home.$('.profile-edit-btn')); await me.pass(1300); await me.click(me.home.$('.awd-select-trigger')); await me.pass(400) },
  act: (me) => me.click(me.home.$$('.awd-select-item')[2]),
  ok: savedAs('matterType', '并购交易'),
})
// 同事先改了：第一下回车只能得到提示，误触的第二下不许替他决定
table('下一步撞上同事的新内容（回车）', {
  seed: () => ({ tasks: TASKS(), fields: { ...FILLED, nextStep: '旧的' } }), nets: ['0', '300', '2000'], slips: LEFT.filter((s) => s.by !== 'mouse' && s.key !== ' '),
  setup: async (me) => { await me.edit('nextStep'); me.typeInto(me.input(), '我写的'); me.db.fields.nextStep = '同事写的' },
  act: (me, slip) => (slip.by === 'hold' ? me.hold('Enter', slip.ms) : me.press('Enter')),
  ok: ({ db, me }) => same(db.fields.nextStep, '同事写的', '下一步') || (me.holds('nextStep', '我写的') ? '' : '我写的字丢了'),
})
const conflicted = async (me) => { await me.edit('nextStep'); me.typeInto(me.input(), '我写的'); me.db.fields.nextStep = '同事写的'; await me.press('Enter'); await me.pass(1500) }
table('冲突提示上的回车（用我的）', {
  seed: () => ({ tasks: TASKS(), fields: { ...FILLED, nextStep: '旧的' } }), nets: LEFT_NETS, slips: LEFT.filter((s) => s.by !== 'mouse' && s.key !== ' '),
  setup: conflicted, act: (me, slip) => (slip.by === 'hold' ? me.hold('Enter', slip.ms) : me.press('Enter')), ok: savedAs('nextStep', '我写的'),
})
table('冲突提示上的 Esc（留新的）', {
  seed: () => ({ tasks: TASKS(), fields: { ...FILLED, nextStep: '旧的' } }), nets: ['0'], slips: LEFT.filter((s) => s.by === 'key'),
  setup: conflicted, act: (me) => me.press('Escape'), ok: ({ db }) => same([db.fields.nextStep, done(db)], ['同事写的', []], '下一步'),
})
