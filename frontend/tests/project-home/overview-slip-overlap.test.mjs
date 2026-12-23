// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 误触矩阵：请求在途时的第二种操作、界面更替的瞬间、盖在上面的菜单、选择文件。做法见 _slip-matrix.mjs（dev-board#2641）
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { loadApp, mount } from './_overview-mount.mjs'
import { settle, dateKey, NETS, world, person, WRITERS, TASKS, LATER, FILLED, done, same, either, quiet, LEFT_NETS, count } from './_slip-matrix.mjs'

// ---- 请求在途时的第二种操作：两件都是有意的，都要落到该落的地方 ----
const saveField = async (me, key, value) => { me.typeInto(me.input(), value); document.activeElement.blur(); await settle() }
const openField = async (me, key) => { if (!me.home.vm().$refs.profileHeader.editing) await me.click(me.home.$('.profile-edit-btn')); if (me.field(key)) await me.click(me.field(key)); me.autofocus() } // 没存成还回来的那一格本来就开着
const keeps = (key, value) => ({ db, me }) => (db.fields[key] === value || me.holds(key, value) ? '' : `写的字丢了：${JSON.stringify(db.fields)}`)
const all = (...checks) => (x) => checks.map((c) => c(x)).find(Boolean) || ''
const PAIRS = [
  ['完成任务在途 → 改客户', { ...FILLED }, TASKS, {}, async (me) => { await me.click(me.next.$('.next-complete')) }, async (me) => { await openField(me, 'client'); await saveField(me, 'client', '新客户') },
    all(keeps('client', '新客户'), ({ db, net }) => either(net, done(db), [1], [], '完成的任务'))],
  ['完成手填在途 → 改下一步', { ...FILLED, nextStep: '手填' }, LATER, {}, async (me) => { await me.click(me.next.$('.next-complete')) }, async (me) => { await openField(me, 'nextStep'); await saveField(me, 'nextStep', '新的一句') },
    all(keeps('nextStep', '新的一句'), ({ db }) => (db.tasks.filter((t) => t.source === 'next_step').length <= 1 ? '' : '重复任务'))],
  ['撤销手填在途 → 改下一步', { ...FILLED, nextStep: '手填' }, LATER, {}, async (me) => { me.db.net = '0'; await me.click(me.next.$('.next-complete')); await me.pass(1500); me.db.net = me.net; me.db.writes.length = 0; await me.click(me.next.$('.next-undo-btn')) }, async (me) => { await openField(me, 'nextStep'); await saveField(me, 'nextStep', '新的一句') },
    all(keeps('nextStep', '新的一句'), ({ db }) => (db.fields.nextStep ? '' : '原文也丢了'))],
  ['撤销在途 → 点完成', FILLED, TASKS, {}, async (me) => { me.db.net = '0'; await me.click(me.next.$('.next-complete')); await me.pass(1500); me.db.net = me.net; me.db.writes.length = 0; await me.click(me.next.$('.next-undo-btn')) }, async (me) => { const el = me.next.$('.next-complete'); if (el) await me.click(el) },
    ({ db, net, gap }) => (gap === 700 && done(db).join() === '1' ? '' : either(net, done(db), [], [1], '完成的任务'))], // 隔 0.7 秒时撤销多半已经办完，那是另一次有意的完成
  ['保存客户在途 → 再改客户', FILLED, TASKS, {}, async (me) => { await openField(me, 'client'); await saveField(me, 'client', '第一次') }, async (me) => { await openField(me, 'client'); await saveField(me, 'client', '第二次') }, keeps('client', '第二次')],
  ['保存下一步在途 → 再改下一步', { ...FILLED, nextStep: '旧的' }, TASKS, {}, async (me) => { await openField(me, 'nextStep'); await saveField(me, 'nextStep', '第一次') }, async (me) => { await openField(me, 'nextStep'); await saveField(me, 'nextStep', '第二次') },
    all(({ db }) => same(db.fields.nextStep, '第二次', '下一步'), ({ me }) => (me.home.$('.profile-conflict') ? '把自己上一次的改动当成了别人的' : ''))],
  ['保存客户在途 → 改对方', FILLED, TASKS, {}, async (me) => { await openField(me, 'client'); await saveField(me, 'client', '新客户') }, async (me) => { await openField(me, 'counterparty'); await saveField(me, 'counterparty', '新对方') }, all(keeps('client', '新客户'), keeps('counterparty', '新对方'))],
  ['保存下一步在途 → 点完成（主角就是它）', { ...FILLED, nextStep: '旧的' }, LATER, {}, async (me) => { await openField(me, 'nextStep'); await saveField(me, 'nextStep', '新的一句') }, async (me) => { await me.click(me.next.$('.next-complete')) },
    // 隔 0.7 秒时已经存好、也看得见新的一句了：那就是完成它
    (x) => (x.gap === 700 && x.net === '0' && x.db.fields.nextStep === '' && x.db.tasks.filter((t) => t.source === 'next_step' && t.title === '新的一句').length === (x.whole ? 1 : 0) ? '' : keeps('nextStep', '新的一句')(x))],
  ['保存下一步在途 → 点撤销（撤的是上一句）', { ...FILLED, nextStep: '手填' }, LATER, {}, async (me) => { me.db.net = '0'; await me.click(me.next.$('.next-complete')); await me.pass(1500); await openField(me, 'nextStep'); me.db.net = me.net; me.db.writes.length = 0; await saveField(me, 'nextStep', '新的一句') }, async (me) => { const el = me.next.$('.next-undo-btn'); if (el) await me.click(el) }, keeps('nextStep', '新的一句')],
]
test('误触矩阵：请求在途时的第二种操作', (ctx) => quiet(async () => {
  const bad = []
  for (const [name, fields, tasks, props, one, two, ok] of PAIRS) for (const hasClientMembers of [false, null]) for (const net of NETS) for (const gap of [0, 100, 700]) {
    count()
    const w = world({ tasks: tasks(), fields, net: '0' })
    const me = await person(ctx, w, { hasClientMembers, ...props })
    me.net = net
    let why = ''
    try {
      w.db.net = net
      await one(me); await me.pass(gap); await two(me); await me.pass(9000, 250)
      why = ok({ db: w.db, me, net, gap, whole: hasClientMembers === false })
    } catch (e) { why = 'threw: ' + e.stack.split('\n').slice(0, 3).join(' ') }
    if (why) bad.push(`${name}｜网络 ${net}｜间隔 ${gap}｜${hasClientMembers}：${why}`)
    me.end()
  }
  assert.equal(bad.length, 0, `${bad.length} 个组合不对：\n` + bad.slice(0, 25).join('\n'))
}))

// ---- 按钮底下刚换了东西：紧接着的一下冲着的是原来那样东西 ----
const CHANGES = {
  弹窗打开: async (me) => { await me.click(me.next.$('.next-hero-title')) },
  弹窗关闭: async (me) => { await me.click(me.next.$('.next-hero-title')); await me.pass(2000); me.dialog.close() },
  别处加了更急的事: async (me) => { me.db.tasks.push({ id: 50, projectId: 3, title: '急', dueDate: dateKey(-3), status: 'OPEN' }); me.app.load('utils/taskStore.js').noteTasksChangedElsewhere(); await me.pass(50) },
  换项目: async (me) => { me.db.tasks.push(...TASKS().map((t) => ({ ...t, id: t.id + 100, projectId: 4, status: 'OPEN' }))); me.next.state.projectId = 4; me.home.state.projectId = 4; await me.pass(100) },
  变成客户: async (me) => { for (const p of [me.next, me.home]) Object.assign(p.state, { isClient: true, canEdit: false }) },
  失去写权限: async (me) => { for (const p of [me.next, me.home]) p.state.canEdit = false },
  撤销条消失: async (me) => { await me.click(me.next.$('.next-complete')); await me.pass(6000); while (me.next.$('.next-undo')) await me.pass(50); me.db.writes.length = 0 },
}
test('误触矩阵：界面更替的一瞬间', (ctx) => quiet(async () => {
  const bad = []
  for (const [name, change] of Object.entries(CHANGES)) for (const gap of [0, 80, 300, 450]) for (const second of ['Enter', ' ', ...WRITERS]) {
    count()
    const w = world({ tasks: TASKS(), fields: { ...FILLED, nextStep: '手填' } })
    const me = await person(ctx, w)
    window.HTMLElement.prototype.focus.call(me.next.$('.next-complete'))
    let why = ''
    try {
      await change(me); await settle(); await me.pass(gap)
      if (second.length > 5) { const el = me.next.$(second); if (el) await me.click(el) } else await me.press(second)
      await me.pass(3000)
      why = w.db.writes.length ? '写了：' + w.db.writes.join() : me.dialogSaves.length ? '弹窗存了一遍' : ''
    } catch (e) { why = 'threw: ' + e.stack.split('\n').slice(0, 3).join(' ') }
    if (why) bad.push(`${name}｜${gap}ms 后｜${second}：${why}`)
    me.end()
  }
  assert.equal(bad.length, 0, `${bad.length} 个组合不对：\n` + bad.slice(0, 25).join('\n'))
}))

test('误触矩阵：写到一半时界面更替——字不丢，也不写到别的项目去', (ctx) => quiet(async () => {
  const bad = []
  /** 最后一个字的 input 事件被 uni 节流掉了，只在输入框里、和失焦那一下带得出来（多行框是原生的，没有节流） */
  const lastKey = (me) => { const box = me.input(); if (!box) return; if (box.tagName === 'TEXTAREA') me.typeInto(box, '新写的'); else box.value = '新写的' }
  const LEAVES = {
    窗口失焦再回来: async (me) => { document.activeElement.blur(); window.dispatchEvent(new window.Event('focus')); document.dispatchEvent(new window.Event('visibilitychange')) },
    左栏收起: async (me) => { me.home.unmount() },
    刷新到新档案: async (me) => { me.home.vm().refresh(); await me.pass(100); lastKey(me); document.activeElement.blur() },
    刷新失败: async (me) => { me.db.profileFails = true; me.home.vm().refresh(); await me.pass(100); me.db.profileFails = false; lastKey(me); document.activeElement.blur() },
    点到别的字段: async (me, key) => { await me.click(me.field(key === 'client' ? 'counterparty' : 'client')) },
    点收起: async (me) => { await me.click(me.home.$('.profile-done-btn')) },
    点标为完成: async (me) => { await me.click(me.next.$('.next-complete')) },
    点进主列的弹窗: async (me) => { await me.click(me.next.$('.next-hero-title')) },
  }
  for (const [name, leave] of Object.entries(LEAVES)) for (const key of ['client', 'counterparty', 'openedAt', 'nextStep']) for (const net of LEFT_NETS) {
    count()
    const w = world({ tasks: TASKS(), fields: { ...FILLED, nextStep: '旧的' } })
    const me = await person(ctx, w)
    let why = ''
    try {
      await me.edit(key); me.typeInto(me.input(), '新写')
      if (!name.startsWith('刷新')) lastKey(me)
      w.db.net = net
      await leave(me, key); await settle(); await me.pass(6000, 250)
      const gone = name === '左栏收起' && net === 'fail' // 面板都没了，只能靠提示告诉他没存成
      why = w.db.fields[key] === '新写的' || (name !== '左栏收起' && me.holds(key, '新写的')) || (gone && me.app.toasts.includes('保存失败')) ? '' : `字丢了：${w.db.fields[key]}`
    } catch (e) { why = 'threw: ' + e.stack.split('\n').slice(0, 3).join(' ') }
    if (why) bad.push(`${name}｜${key}｜网络 ${net}：${why}`)
    me.end()
  }
  assert.equal(bad.length, 0, `${bad.length} 个组合不对：\n` + bad.slice(0, 25).join('\n'))
}))

// ---- 盖在主列上面的东西：第一下把它关掉，第二下落在底下 ----
test('误触矩阵：双击新建文档菜单、遮罩、别处的菜单与对话框，第二下不落到底下的按钮上；关掉标签露出来的也一样', (ctx) => quiet(async () => {
  const bad = []
  const LAYERS = {
    菜单项: '<div class="layer" role="menu"><button></button></div>',
    遮罩: '<div class="layer"><button></button></div>',
    对话框: '<div class="layer" role="dialog"><button></button></div>',
  }
  for (const [name, html] of Object.entries(LAYERS)) for (const gap of [0, 80, 300, 550]) for (const second of ['Enter', ' ', ...WRITERS]) {
    count()
    const w = world({ tasks: TASKS(), fields: { ...FILLED, nextStep: '手填' } })
    const me = await person(ctx, w)
    me.next.$('.project-next-pane').getBoundingClientRect = () => ({ left: 300, right: 900, top: 50, bottom: 800 })
    document.body.insertAdjacentHTML('beforeend', html)
    const layer = document.body.lastElementChild, item = layer.querySelector('button')
    item.addEventListener('click', () => { layer.remove(); window.HTMLElement.prototype.focus.call(me.next.$('.next-complete')) })
    item.dispatchEvent(new window.MouseEvent('click', { bubbles: true, detail: 1, ...(name === '遮罩' ? { clientX: 400, clientY: 200 } : {}) })) // 菜单与对话框里用回车选的没有坐标，按角色认
    await me.pass(gap)
    if (second.length > 5) { const el = me.next.$(second); if (el) await me.click(el) } else await me.press(second)
    await me.pass(3000)
    if (w.db.writes.length) bad.push(`${name}｜${gap}ms 后｜${second}：写了 ${w.db.writes.join()}`)
    me.end()
  }
  for (const gap of [80, 300]) for (const second of WRITERS) {
    count()
    const w = world({ tasks: TASKS(), fields: { ...FILLED, nextStep: '手填' } })
    const me = await person(ctx, w)
    me.next.unmount()
    document.body.dispatchEvent(new window.MouseEvent('click', { bubbles: true, detail: 1 })) // 点最后一个标签的 ×
    const again = mount(me.app.load('components/project-home/ProjectNextPane.vue').default, { projectId: 3, userId: 1, canEdit: true, isClient: false, accessReady: true, hasClientMembers: false })
    await me.pass(gap)
    const el = again.$(second)
    if (el) { el.dispatchEvent(new window.MouseEvent('click', { bubbles: true, cancelable: true, detail: 1 })); await me.pass(3000) }
    if (w.db.writes.length) bad.push(`关掉标签｜${gap}ms 后｜${second}：写了 ${w.db.writes.join()}`)
    again.unmount(); me.next = { unmount() {} }; me.home.unmount(); me.home = { unmount() {} }; me.end()
  }
  assert.equal(bad.length, 0, `${bad.length} 个组合不对：\n` + bad.slice(0, 25).join('\n'))
}))

test('误触矩阵：「选择文件」连按只开一个选择框、同一批文件只导一遍；没选、选择框出错之后还能再点', (ctx) => quiet(async () => {
  for (const wait of [0, 100, 1000, 3000]) for (const gap of [50, 150, 400, 700, 1000]) for (const result of ['选了', '取消', '出错']) {
    count()
    ctx.mock.timers.enable({ apis: ['setTimeout', 'Date'], now: 1e12 })
    let opened = 0, open = 0, most = 0
    const imported = []
    const host = { fs: { showOpenDialog: async () => {
      opened++; most = Math.max(most, ++open)
      await new Promise((r) => setTimeout(r, wait)); open--
      if (result === '出错') throw new Error('dialog')
      return result === '取消' ? { canceled: true } : { canceled: false, filePaths: ['/a.docx'] }
    } } }
    const { chooseAndImportFiles } = loadApp({ api: { importLocalFile: async (pid, path) => { imported.push(path) } }, host }).load('utils/projectImport.js')
    const press = () => chooseAndImportFiles(3).catch(() => {})
    press(); ctx.mock.timers.tick(gap); await settle(); press()
    for (let i = 0; i < 80; i++) { ctx.mock.timers.tick(100); await settle() }
    const twice = wait <= gap // 第一个选择框已经关了：第二下是另一次有意的打开
    assert.deepEqual([most, opened, imported.length], [1, twice ? 2 : 1, result === '选了' ? (twice ? 2 : 1) : 0], `${wait}/${gap}/${result}`)
    ctx.mock.timers.reset()
  }
}))

test('误触矩阵：任务弹窗里「保存」连点、连按、双击——只建一件；没存成还能再存', (ctx) => quiet(async () => {
  for (const net of [0, 300, 2000, 'fail']) for (const gap of [50, 150, 400, 700, 1000]) for (const by of ['click', 'keydown']) {
    count()
    ctx.mock.timers.enable({ apis: ['setTimeout', 'Date'], now: 1e12 })
    const made = []
    let calls = 0
    const app = loadApp({ api: { createTask: async (body) => {
      calls++
      await new Promise((r) => setTimeout(r, net === 'fail' ? 100 : net))
      if (net === 'fail' && calls === 1) throw new Error('network')
      made.push(body.title)
      return { data: { id: made.length, status: 'OPEN', ...body } }
    }, getProjectFiles: async () => [], getProjectMembers: async () => ({ data: [] }) },
    real: ['components/calendar/TaskDialog.vue'], blank: ['components/AwdSelect.vue', 'components/AwdDatePicker.vue', 'components/AwdSwitch.vue', 'components/FilePickerDialog.vue', 'components/calendar/MentionInput.vue'] })
    const box = mount(app.load('components/calendar/TaskDialog.vue').default, { visible: false, task: null, projectId: 3, projectName: 'A' }, { close: () => { box.state.visible = false } })
    box.state.visible = true; await settle()
    Object.assign(box.vm().form, { title: '新任务', dueDate: dateKey(1) }); await settle()
    const press = async () => {
      const el = box.$('.td-btn-primary')
      if (el) el.dispatchEvent(by === 'click' ? new window.MouseEvent('click', { bubbles: true }) : new window.KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true }))
      await settle()
    }
    await press(); ctx.mock.timers.tick(gap); await settle(); await press()
    for (let i = 0; i < 30; i++) { ctx.mock.timers.tick(100); await settle() }
    assert.deepEqual(made, net === 'fail' && gap < 100 ? [] : ['新任务'], `${net}/${gap}/${by}`)
    box.unmount(); ctx.mock.timers.reset()
  }
}))
