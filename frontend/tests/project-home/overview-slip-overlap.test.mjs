// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 误触矩阵：请求在途时的第二种操作、界面更替的瞬间、盖在上面的菜单、选择文件。做法见 _slip-matrix.mjs（dev-board#2641）
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { loadApp, mount } from './_overview-mount.mjs'
import { settle, dateKey, NETS, COLLEAGUE, world, person, WRITERS, TASKS, LATER, FILLED, done, same, either, quiet, LEFT_NETS, count, blur } from './_slip-matrix.mjs'

const report = (bad) => assert.equal(bad.length, 0, `${bad.length} 个组合不对：\n` + bad.slice(0, 25).join('\n'))
const failure = (e) => 'threw: ' + e.stack.split('\n').slice(0, 3).join(' ')
const TAIL = (net) => (net === 'late1' ? [40000, 1000] : [9000, 250])

// ---- 请求在途时的第二种操作：两件都是有意的，都要落到该落的地方 ----
const saveField = async (me, key, value) => { me.typeInto(me.input(), value); document.activeElement.blur(); await settle() }
const openField = async (me, key) => { if (!me.header().editing) await me.click(me.home.$('.profile-edit-btn')); if (me.field(key)) await me.click(me.field(key)); me.autofocus() } // 没存成还回来的那一格本来就开着
/** 写的字：存进去了，或者没存成、还留着。没有权限时不写也不留，但要说 */
const keeps = (key, value) => ({ db, me, net }) => (db.fields[key] === value || me.holds(key, value) || (net === 'forbidden' && me.app.toasts.length) ? '' : `写的字丢了：${JSON.stringify(db.fields)}`)
const all = (...checks) => (x) => checks.map((c) => c(x)).find(Boolean) || ''
const steps = (db) => db.tasks.filter((t) => t.source === 'next_step')
const finishFirst = async (me) => { const { net } = me; me.setNet('0'); await me.click(me.next.$('.next-complete')); await me.pass(1500); return () => me.setNet(net) }
const PAIRS = [
  ['完成任务在途 → 改客户', { ...FILLED }, TASKS, async (me) => { await me.click(me.next.$('.next-complete')) }, async (me) => { await openField(me, 'client'); await saveField(me, 'client', '新客户') },
    all(keeps('client', '新客户'), ({ db, net }) => either(net, done(db), [1], [], '完成的任务'))],
  ['完成手填在途 → 改下一步', { ...FILLED, nextStep: '手填' }, LATER, async (me) => { await me.click(me.next.$('.next-complete')) }, async (me) => { await openField(me, 'nextStep'); await saveField(me, 'nextStep', '新的一句') },
    all(keeps('nextStep', '新的一句'), ({ db }) => (steps(db).length <= 1 ? '' : '重复任务'))],
  ['撤销手填在途 → 改下一步', { ...FILLED, nextStep: '手填' }, LATER, async (me) => { (await finishFirst(me))(); await me.click(me.next.$('.next-undo-btn')) }, async (me) => { await openField(me, 'nextStep'); await saveField(me, 'nextStep', '新的一句') },
    all(keeps('nextStep', '新的一句'), ({ db }) => (db.fields.nextStep || steps(db).length ? '' : '原文也丢了'))],
  ['撤销在途 → 点完成', FILLED, TASKS, async (me) => { (await finishFirst(me))(); await me.click(me.next.$('.next-undo-btn')) }, async (me) => { const el = me.next.$('.next-complete'); if (el) await me.click(el) },
    ({ db, net, gap }) => (gap === 700 && done(db).join() === '1' ? '' : either(net, done(db), [], [1], '完成的任务'))], // 隔 0.7 秒时撤销多半已经办完，那是另一次有意的完成
  ['保存客户在途 → 再改客户', FILLED, TASKS, async (me) => { await openField(me, 'client'); await saveField(me, 'client', '第一次') }, async (me) => { await openField(me, 'client'); await saveField(me, 'client', '第二次') }, keeps('client', '第二次'), ['client', '第一次']],
  ['保存下一步在途 → 再改下一步', { ...FILLED, nextStep: '旧的' }, TASKS, async (me) => { await openField(me, 'nextStep'); await saveField(me, 'nextStep', '第一次') }, async (me) => { await openField(me, 'nextStep'); await saveField(me, 'nextStep', '第二次') },
    // 第一次的结果不知道（超时、回包丢了）时最多提示一次「已被更新」，字还在；知道的话直接存成
    all(keeps('nextStep', '第二次'), ({ db, net }) => (['lost1', 'late1', 'fail', '4010', 'changed', 'forbidden'].includes(net) ? '' : same(db.fields.nextStep, '第二次', '下一步'))), ['nextStep', '第一次']],
  ['保存客户在途 → 改对方', FILLED, TASKS, async (me) => { await openField(me, 'client'); await saveField(me, 'client', '新客户') }, async (me) => { await openField(me, 'counterparty'); await saveField(me, 'counterparty', '新对方') }, all(keeps('client', '新客户'), keeps('counterparty', '新对方')), ['client', '新客户']],
  ['保存下一步在途 → 点完成（主角就是它）', { ...FILLED, nextStep: '旧的' }, LATER, async (me) => { await openField(me, 'nextStep'); await saveField(me, 'nextStep', '新的一句') }, async (me) => { await me.click(me.next.$('.next-complete')) },
    // 隔 0.7 秒时可能已经存好、也看得见新的一句了：那就是完成它
    (x) => (x.gap === 700 && x.db.fields.nextStep === '' && (x.db.old || steps(x.db).some((t) => t.title === '新的一句')) ? '' : keeps('nextStep', '新的一句')(x)), ['nextStep', '新的一句']],
  ['保存下一步在途 → 点撤销（撤的是上一句）', { ...FILLED, nextStep: '手填' }, LATER, async (me) => { const go = await finishFirst(me); await openField(me, 'nextStep'); go(); await saveField(me, 'nextStep', '新的一句') }, async (me) => { const el = me.next.$('.next-undo-btn'); if (el) await me.click(el) }, keeps('nextStep', '新的一句'), ['nextStep', '新的一句']],
]
test('误触矩阵：请求在途时的第二种操作', (ctx) => quiet(async () => {
  const bad = []
  for (const [name, fields, tasks, one, two, ok, wrote] of PAIRS) for (const host of ['workbench', 'homePage']) for (const net of NETS) for (const gap of [0, 100, 700]) {
    count()
    const w = world({ tasks: tasks(), fields, net: '0' })
    const me = await person(ctx, w, { host })
    me.net = net
    let why = ''
    try {
      w.setNet(net)
      await one(me); await me.pass(gap)
      const second = !!me.header()
      if (second) await two(me) // 没有权限时左栏可能已经收走了编辑入口；登录过期时人已经在登录页
      await me.pass(...TAIL(net))
      if (me.signedOut) await me.login()
      // 第二种操作没来得及做：第一件若是写字，那段字要还在
      why = second || net === 'forbidden' ? ok({ db: w.db, me, net, gap }) : wrote ? keeps(...wrote)({ db: w.db, me, net }) : ''
      if (!second && net !== 'forbidden' && !me.app.toasts.length) why ||= '没办成也没说'
    } catch (e) { why = net === 'forbidden' && /null/.test(e.message) ? '' : failure(e) }
    if (why) bad.push(`${name}｜${host}｜网络 ${net}｜间隔 ${gap}：${why}`)
    me.end()
  }
  report(bad)
}))

test('误触矩阵：第一次保存超时、其实已经写入，紧接着第二次保存——不丢字，最多提示一次「已被更新」', (ctx) => quiet(async () => {
  const bad = []
  for (const key of ['client', 'counterparty', 'nextStep']) for (const net of ['late1', 'lost1']) for (const gap of [0, 100, 5000, 16000]) {
    count()
    const w = world({ tasks: TASKS(), fields: { ...FILLED, nextStep: '旧的' } })
    const me = await person(ctx, w)
    await openField(me, key); w.setNet(net)
    await saveField(me, key, '第一次'); await me.pass(gap, 500)
    await openField(me, key); await saveField(me, key, '第二次'); await me.pass(45000, 1000)
    let prompts = 0
    for (; w.db.fields[key] !== '第二次' && prompts < 3; prompts++) {
      if (!me.holds(key, '第二次')) { bad.push(`${key}｜${net}｜${gap}：字丢了`); break }
      if (!me.header().editing || me.header().editingKey !== key) await openField(me, key)
      await me.pass(1300); window.HTMLElement.prototype.focus.call(me.input()); await me.press('Enter'); await me.pass(3000)
    }
    if (prompts > 1) bad.push(`${key}｜${net}｜${gap}：提示了 ${prompts} 次`)
    me.end()
  }
  report(bad)
}))

// ---- 按钮底下刚换了东西：紧接着的一下冲着的是原来那样东西 ----
const CHANGES = {
  弹窗打开: async (me) => { await me.click(me.next.$('.next-hero-title')) },
  弹窗关闭: async (me) => { await me.click(me.next.$('.next-hero-title')); await me.pass(2000); me.dialog.close() },
  别处加了更急的事: async (me) => { me.db.tasks.push({ id: 50, projectId: 3, title: '急', dueDate: dateKey(-3), status: 'OPEN' }); me.app.load('utils/taskStore.js').noteTasksChangedElsewhere(); await me.pass(50) },
  换项目: async (me) => { me.db.tasks.push(...TASKS().map((t) => ({ ...t, id: t.id + 100, projectId: 4, status: 'OPEN' }))); Object.assign(me.host.vm, { projectId: 4, project: { id: 4, userId: 7 } }); await me.pass(100) },
  换账号: async (me) => { me.app.changeSession(); await me.pass(100) },
  变成客户: async (me) => { me.db.members = 'refuse'; me.host.foreground(); await me.pass(50) },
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
    } catch (e) { why = failure(e) }
    if (why) bad.push(`${name}｜${gap}ms 后｜${second}：${why}`)
    me.end()
  }
  report(bad)
}))

// ---- 写到一半、或请求在途时，页面变了 ----
/** 最后一个字的 input 事件被 uni 节流掉了，只在输入框里、和失焦那一下带得出来（多行框是原生的，没有节流） */
const lastKey = (me) => { const box = me.input(); if (!box) return; if (box.tagName === 'TEXTAREA') me.typeInto(box, '新写的'); else box.value = '新写的' }
const both = ['workbench', 'homePage']
/** 名字: [在哪个宿主上, 做什么]。做完之后都回到这份案卷，再看字在不在 */
const LEAVES = {
  窗口失焦再回来: [both, async () => { document.activeElement.blur(); window.dispatchEvent(new window.Event('focus')); document.dispatchEvent(new window.Event('visibilitychange')) }],
  左栏切到别的面板: [['workbench'], async (me) => { me.host.closeLeft() }],
  左栏切走又马上回来: [['workbench'], async (me) => { me.host.closeLeft(); await settle(); me.host.openLeft() }],
  '失焦 80 毫秒后切走左栏': [['workbench'], async (me) => { await blur(); await me.pass(80); me.host.closeLeft() }],
  直接离开页面: [both, async (me) => { me.leavePage() }],
  '失焦 100 毫秒后离开页面，再进来': [both, async (me) => { await blur(); await me.pass(100); me.leavePage(); await me.pass(500); me.enter() }],
  换项目: [['workbench'], async (me) => { Object.assign(me.host.vm, { projectId: 4, project: { id: 4, userId: 7 } }) }],
  回到前台时身份查不到: [both, async (me) => { me.db.members = 'fail'; me.host.foreground(); await me.pass(200) }],
  回到前台时身份一直不回来: [both, async (me) => { me.db.members = 'hang'; me.host.foreground(); await me.pass(16000, 500) }],
  失焦时身份查不到: [both, async (me) => { me.db.members = 'fail'; await blur(); me.host.foreground() }],
  刷新到新档案: [both, async (me) => { me.home.vm().refresh(); await me.pass(100); lastKey(me); document.activeElement.blur() }],
  刷新失败: [both, async (me) => { me.db.profileFails = true; me.home.vm().refresh(); await me.pass(100); me.db.profileFails = false; lastKey(me); document.activeElement.blur() }],
  点到别的字段: [both, async (me, key) => { await me.click(me.field(key === 'client' ? 'counterparty' : 'client')) }],
  点收起: [both, async (me) => { await me.click(me.home.$('.profile-done-btn')) }],
  点标为完成: [both, async (me) => { await me.click(me.next.$('.next-complete')) }],
  点进主列的弹窗: [both, async (me) => { await me.click(me.next.$('.next-hero-title')) }],
}
test('误触矩阵：写到一半时页面变了——字要么存成，要么说一声并留着；同事的不盖掉；没有权限的不写；不写到别的项目去', (ctx) => quiet(async () => {
  const bad = []
  for (const [name, [hosts, leave]] of Object.entries(LEAVES)) for (const host of hosts) for (const key of ['client', 'counterparty', 'openedAt', 'nextStep']) for (const net of LEFT_NETS) {
    count()
    const w = world({ tasks: TASKS(), fields: { ...FILLED, nextStep: '旧的' } })
    const me = await person(ctx, w, { host })
    let why = ''
    try {
      await me.edit(key); me.typeInto(me.input(), '新写')
      if (name.startsWith('回到前台')) me.typeInto(me.input(), '新写的') // 过了节流的 100 毫秒
      else if (!name.startsWith('刷新')) lastKey(me)
      w.setNet(net)
      await leave(me, key); await settle(); await me.pass(...(net === 'late1' ? [24000, 1000] : [6000, 250]))
      if (me.signedOut) await me.login()
      const saved = w.db.fields[key] === '新写的', held = me.holds(key, '新写的')
      const told = me.app.toasts.length > 0 || !!me.home.$('.profile-conflict') || (held && me.header()?.editingKey === key)
      if (net === 'changed' && ['client', 'nextStep'].includes(key) && w.db.fields[key] !== COLLEAGUE && w.db.writes.length) why = '盖掉了同事的'
      else if (net === 'forbidden') why = saved ? '没有权限却写了' : told ? '' : '没说'
      else if (!saved && !held) why = `字丢了：${w.db.fields[key]}`
      else if (!saved && !told) why = '没存成也没说'
    } catch (e) { why = failure(e) }
    if (why) bad.push(`${name}｜${host}｜${key}｜网络 ${net}：${why}`)
    me.end()
  }
  report(bad)
}))

test('误触矩阵：完成、撤销、勾任务在途时页面变了——请求照发，要么整件办成要么整件没办；没办成说一声；再进来还能正常存', (ctx) => quiet(async () => {
  const bad = []
  const GO = {
    '立刻离开': async (me) => { me.leavePage() },
    '100 毫秒后离开': async (me) => { await me.pass(100); me.leavePage() },
    换项目: async (me) => { if (me.host.closeLeft) Object.assign(me.host.vm, { projectId: 4, project: { id: 4, userId: 7 } }) },
    回到前台时身份查不到: async (me) => { me.db.members = 'fail'; me.host.foreground() },
  }
  for (const [name, go] of Object.entries(GO)) for (const host of both) for (const act of ['完成手填', '撤销手填', '完成任务']) for (const net of NETS) {
    count()
    const w = world({ tasks: act === '完成任务' ? TASKS() : LATER(), fields: { ...FILLED, nextStep: act === '完成任务' ? '' : '手填' } })
    const me = await person(ctx, w, { host })
    let why = ''
    try {
      if (act === '撤销手填') { await me.click(me.next.$('.next-complete')); await me.pass(1500) }
      w.setNet(net)
      await me.click(me.next.$(act === '撤销手填' ? '.next-undo-btn' : '.next-complete'))
      if (!w.db.writes.length) why = '一个请求都没发'
      await go(me); await me.pass(...TAIL(net))
      const state = JSON.stringify([w.db.fields.nextStep, steps(w.db).length, w.db.tasks.filter((t) => t.source !== 'next_step' && t.status === 'DONE').length])
      const old = net.startsWith('old')
      const want = {
        完成任务: { yes: `["${net === 'changed' ? COLLEAGUE : ''}",0,1]`, no: '["",0,0]' },
        完成手填: { yes: `["",${old ? 0 : 1},0]`, no: '["手填",0,0]' },
        撤销手填: { yes: `["手填",${old ? 1 : 0},0]`, no: '["",1,0]' },
      }[act]
      const colleague = net === 'changed' && act !== '完成任务' && w.db.fields.nextStep === COLLEAGUE
      if (state === want.no) why ||= ['fail', '4010', 'forbidden'].includes(net) ? (me.app.toasts.length ? '' : '没办成也没说') : '没办成：' + state
      else if (state !== want.yes && !colleague) why ||= state
      if (!why && net !== 'forbidden') {
        w.setNet('0'); w.db.members = 'ok'
        if (me.signedOut) await me.login(); else { me.leavePage(); me.enter(); await me.pass(1500) }
        await openField(me, 'client'); await saveField(me, 'client', '后来改的'); await me.pass(1500)
        if (w.db.fields.client !== '后来改的') why = '再进来存不进去'
      }
    } catch (e) { why = failure(e) }
    if (why) bad.push(`${name}｜${host}｜${act}｜网络 ${net}：${why}`)
    me.end()
  }
  report(bad)
}))

// ---- 没存成的字 ----
test('误触矩阵：留着的旧字，点开看一眼就离开不写；同事已经改了就摆出两边，也不写；动过或按回车才写', (ctx) => quiet(async () => {
  const bad = []
  for (const host of both) for (const key of ['client', 'counterparty', 'openedAt', 'nextStep']) for (const net of ['fail', 'lost1', '4010']) for (const colleague of [false, true]) for (const then of ['看一眼', '动过', '回车']) {
    count()
    const w = world({ tasks: TASKS(), fields: { ...FILLED, nextStep: '旧的' } })
    const me = await person(ctx, w, { host })
    let why = ''
    try {
      const other = key === 'client' ? 'counterparty' : 'client'
      await me.edit(key); me.typeInto(me.input(), '我写的'); w.setNet(net)
      await me.click(me.field(other)); await me.pass(1500) // 点进别的字段：失焦保存，没存成
      if (net === '4010') { if (me.signedOut) await me.login(); else throw new Error('没去登录页') }
      if (colleague) Object.assign(w.db, { fields: { ...w.db.fields, [key]: COLLEAGUE }, source: { ...w.db.source, [key]: 'user' } })
      me.home.vm().refresh(); await me.pass(300)
      if (!me.header().editing) { await me.click(me.home.$('.profile-edit-btn')); await me.pass(300) }
      const now = w.db.fields[key]
      w.setNet('0')
      await me.click(me.field(key)); await me.pass(1300)
      const landed = now === '我写的' // 其实存进去了：打开看到的就是它
      if (me.input().value !== '我写的') why = '没还给他：' + me.input().value
      if (!!me.home.$('.profile-conflict') !== colleague) why ||= '提示不对'
      if (then === '动过') me.typeInto(me.input(), '再改过的')
      if (then === '回车') { window.HTMLElement.prototype.focus.call(me.input()); await me.press('Enter') } else await blur()
      await me.pass(1500)
      const want = then === '看一眼' ? now : then === '回车' ? '我写的' : colleague ? COLLEAGUE : '再改过的'
      why ||= same(w.db.fields[key], want, '库里')
      if (then === '看一眼' && w.db.writes.length) why ||= '写了'
      if (landed && then === '回车' && w.db.writes.length) why ||= '没变也写了'
    } catch (e) { why = failure(e) }
    if (why) bad.push(`${host}｜${key}｜${net}｜同事${colleague ? '改了' : '没改'}｜${then}：${why}`)
    me.end()
  }
  report(bad)
}))

test('没存成的字：换账号、退出就清掉；身份成了客户时不显示', (ctx) => quiet(async () => {
  for (const host of both) for (const how of ['换账号', '变成客户']) {
    const w = world({ tasks: TASKS(), fields: { ...FILLED, nextStep: '旧的' } })
    const me = await person(ctx, w, { host })
    await me.edit('nextStep'); me.typeInto(me.input(), '内部安排'); w.setNet('fail')
    await blur(); await me.pass(1500)
    assert.ok(me.holds('nextStep', '内部安排'))
    if (how === '换账号') me.switchTo({ id: 8, role: 'USER' }); else { w.db.members = 'refuse'; me.host.foreground() }
    await me.pass(1500)
    assert.doesNotMatch(me.home.vm() ? me.home.vm().$el.innerHTML : '', /内部安排/, host + how)
    if (how === '换账号') {
      assert.equal(me.writes().peekDraft(3, 'nextStep'), undefined)
      me.switchTo({ id: 7, role: 'USER' })
      assert.equal(me.writes().peekDraft(3, 'nextStep'), undefined, '再换回来也没有了')
    }
    me.end()
  }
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
    me.next.vm().$el.getBoundingClientRect = () => ({ left: 300, right: 900, top: 50, bottom: 800 })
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
    me.host.vm.leftFiles = [{ id: 1 }]; await me.pass(500)
    document.body.dispatchEvent(new window.MouseEvent('click', { bubbles: true, detail: 1 })) // 点最后一个标签的 ×
    me.host.vm.leftFiles = []
    await me.pass(gap)
    const el = me.next.$(second)
    if (el) { el.dispatchEvent(new window.MouseEvent('click', { bubbles: true, cancelable: true, detail: 1 })); await me.pass(3000) }
    if (w.db.writes.length) bad.push(`关掉标签｜${gap}ms 后｜${second}：写了 ${w.db.writes.join()}`)
    me.end()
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
