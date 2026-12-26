// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 案件信息的写入（profileWrites.js）：与后端同一套归一化、同一字段前后两次、超时，以及 0.99.0 重做前会丢字的五条路径（dev-board#2641）。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { loadApp, t } from './_overview-mount.mjs'
import { COLLEAGUE, FILLED, LATER, TASKS, blur, person, quiet, settle, world } from './_slip-matrix.mjs'

const FIXTURE = new URL('../../../fixtures/project-overview/profile-value-normalize.json', import.meta.url)
const writesOf = (api) => { const app = loadApp({ api }); return { app, ...app.load('components/project-home/profileWrites.js'), store: app.load('utils/projectOverviewStore.js') } }
const row = (fieldKey, fieldValue) => ({ data: { fieldKey, fieldValue, source: 'user' } })

test('归一化与后端同一组用例（fixtures/project-overview/profile-value-normalize.json）', () => {
  const { normalizeField } = writesOf({})
  const { cases } = JSON.parse(readFileSync(FIXTURE, 'utf8'))
  assert.ok(cases.length > 20)
  for (const c of cases) assert.equal(normalizeField(c.input), c.expected, c.name)
  assert.equal(normalizeField(undefined), null)
})

test('没有 randomUUID 的环境（http 地址打开的自建服务器）：自己拼出合法的 v4', (ctx) => {
  const { newUid } = writesOf({})
  assert.match(newUid(), /^[0-9a-f-]{36}$/)
  ctx.mock.method(globalThis.crypto, 'randomUUID'); Object.defineProperty(globalThis.crypto, 'randomUUID', { value: undefined, configurable: true })
  try {
    const got = new Set(Array.from({ length: 50 }, newUid))
    assert.equal(got.size, 50)
    for (const uid of got) assert.match(uid, /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/)
  } finally { delete globalThis.crypto.randomUUID }
})

test('同一字段连存两次：第二次等第一次回来，拿第一次存成的值作原值；不同字段、不同案卷互不等', async () => {
  const waits = []
  const { saveField } = writesOf({ saveProjectProfileField: (...a) => new Promise((ok, no) => waits.push({ a, ok: () => ok(row(a[1], a[2])), no })) })
  const one = saveField(3, 'client', '一', '旧'), two = saveField(3, 'client', '二', '旧')
  saveField(3, 'counterparty', '乙', null); saveField(4, 'client', '丙', null)
  assert.deepEqual(waits.map((w) => w.a), [[3, 'client', '一', '旧'], [3, 'counterparty', '乙', null], [4, 'client', '丙', null]], '没有前一次在途的，当下就发出')
  waits[0].ok(); await settle()
  assert.deepEqual(waits[3].a, [3, 'client', '二', '一'])
  waits[3].ok(); await settle()
  assert.deepEqual([(await one).state, (await two).state], ['saved', 'saved'])
  // 第一次没存成：第二次仍用打开时看到的
  saveField(3, 'client', '三', '二'); const four = saveField(3, 'client', '四', '二')
  waits[4].no(new Error('net')); await settle()
  assert.deepEqual(waits[5].a, [3, 'client', '四', '二'])
  waits[5].ok(); assert.equal((await four).state, 'saved')
})

test('请求一直不回来：15 秒按失败算，后面的照常；迟到的回包不把更新的内容盖回去，而是整份重取', async (ctx) => {
  ctx.mock.timers.enable({ apis: ['setTimeout', 'Date'], now: 1e12 })
  const waits = []
  let reads = 0, server = '旧'
  const { saveField, store } = writesOf({
    saveProjectProfileField: (...a) => new Promise((ok) => waits.push({ a, ok: () => ok(row(a[1], a[2])) })),
    getProjectProfile: async () => { reads++; return { data: { fields: [{ fieldKey: 'client', fieldValue: server, source: 'user' }] } } },
  })
  await store.loadOverviewPart(3, 'profile')
  const one = saveField(3, 'client', '一', '旧'), two = saveField(3, 'client', '二', '旧')
  ctx.mock.timers.tick(14999); await settle()
  assert.equal(waits.length, 1)
  ctx.mock.timers.tick(1); await settle()
  assert.equal((await one).state, 'superseded')
  waits[1].ok(); server = '二'; await settle()
  assert.equal((await two).state, 'saved')
  waits[0].ok(); await settle()
  assert.equal(reads, 2)
  assert.equal(store.profileField(3, 'client'), '二')
  ctx.mock.timers.reset()
})

test('等前一次的时候换了账号：后一次不再发出，也不留字', async () => {
  const waits = []
  const { app, saveField, peekDraft } = writesOf({ saveProjectProfileField: (...a) => new Promise((ok) => waits.push({ a, ok: () => ok(row(a[1], a[2])) })) })
  saveField(3, 'client', '一', null); const two = saveField(3, 'client', '二', null)
  app.changeSession(); waits[0].ok(); await settle()
  assert.equal((await two).state, 'gone')
  assert.equal(waits.length, 1)
  assert.equal(peekDraft(3, 'client'), undefined)
})

test('留着的字：存成了更新的就清掉；换账号清掉；在途时退出，失败也不留、不说', async () => {
  let no
  const { app, saveField, keepDraft, peekDraft } = writesOf({ saveProjectProfileField: (pid, key, value) => (value === '坏' ? new Promise((_, reject) => { no = () => reject(Object.assign(new Error('x'), { code: 4010 })) }) : Promise.resolve(row(key, value))) })
  const draft = { value: '旧字', expected: null, changed: false }
  keepDraft(3, 'client', draft); keepDraft(4, 'client', draft)
  await saveField(3, 'client', '新的', null)
  assert.deepEqual([peekDraft(3, 'client'), peekDraft(4, 'client')], [undefined, draft], '更早留下的旧字不再还给他')
  const pending = saveField(3, 'client', '坏', null)
  app.changeSession(); no()
  assert.equal((await pending).state, 'gone')
  assert.equal(peekDraft(4, 'client'), undefined)
})

// ---- 上一轮预检找到的五条丢字路径。两个真宿主 ----
const both = ['workbench', 'homePage']
const writing = async (ctx, host, key = 'nextStep') => {
  const w = world({ tasks: TASKS(), fields: { ...FILLED, nextStep: '旧的' } })
  const me = await person(ctx, w, { host })
  await me.edit(key); me.typeInto(me.input(), '我写的')
  return { w, me }
}
const five = (name, run) => test('丢字路径 ' + name, (ctx) => quiet(() => run(ctx)))

five('1：保存下一步时身份查不到（断网、16 秒不回）——写入不等身份，照常存成', async (ctx) => {
  for (const host of both) for (const members of ['fail', 'hang']) {
    const { w, me } = await writing(ctx, host)
    w.db.members = members; await blur(); me.host.foreground(); await me.pass(17000, 500)
    assert.equal(w.db.fields.nextStep, '我写的', host + members)
    me.end()
  }
  // 正在打字时回到前台、身份查不到：编辑收起，但说一声，字留着；身份回来之后再打开还给他
  for (const host of both) {
    const { w, me } = await writing(ctx, host)
    w.db.members = 'fail'; me.host.foreground(); await me.pass(500)
    assert.deepEqual([w.db.fields.nextStep, me.app.toasts], ['旧的', ['保存失败']])
    w.db.members = 'ok'; me.host.foreground(); await me.pass(1000)
    await me.edit('nextStep')
    assert.equal(me.input().value, '我写的', host)
    me.end()
  }
})

five('2：失焦后马上切走左栏——照常存成；失败就说一声，回来再打开还给他', async (ctx) => {
  for (const net of ['300', '2000', 'fail']) {
    const { w, me } = await writing(ctx, 'workbench')
    w.setNet(net); await blur(); await me.pass(80); me.host.closeLeft(); await me.pass(5000)
    if (net !== 'fail') assert.equal(w.db.fields.nextStep, '我写的')
    else {
      assert.deepEqual([w.db.fields.nextStep, me.app.toasts], ['旧的', ['保存失败']])
      me.host.openLeft(); await me.pass(500); await me.edit('nextStep')
      assert.equal(me.input().value, '我写的')
    }
    me.end()
  }
})

five('3：保存、完成在途时离开页面，再进同一案卷——请求已经发出，再改客户能正常存', async (ctx) => {
  for (const host of both) {
    const { w, me } = await writing(ctx, host)
    w.setNet('300'); await blur(); await me.pass(100); me.leavePage(); await me.pass(1000)
    assert.equal(w.db.fields.nextStep, '我写的')
    me.enter(); await me.pass(1500); await me.edit('client'); me.typeInto(me.input(), '新客户'); await blur(); await me.pass(1000)
    assert.equal(w.db.fields.client, '新客户', host)
    me.end()
    const v = world({ tasks: LATER(), fields: { ...FILLED, nextStep: '手填' }, net: '300' })
    const you = await person(ctx, v, { host })
    await you.click(you.next.$('.next-complete'))
    assert.deepEqual(v.db.writes, ['complete'], '按下去就发出')
    you.leavePage(); await you.pass(1000)
    assert.equal(v.db.fields.nextStep, '')
    you.end()
  }
})

five('4：没存成的旧字，同事已经改过，点开看一眼就失焦——不写，库里还是同事的', async (ctx) => {
  for (const host of both) for (const key of ['nextStep', 'client']) for (const net of ['fail', 'lost1']) {
    const { w, me } = await writing(ctx, host, key)
    w.setNet(net); await me.click(me.field('counterparty')); await me.pass(1000)
    w.db.fields[key] = COLLEAGUE; me.home.vm().refresh(); await me.pass(500); w.setNet('0')
    await me.click(me.field(key)); await me.pass(1300); await blur(); await me.pass(1000)
    assert.deepEqual([w.db.fields[key], w.db.writes], [COLLEAGUE, []], host + key + net)
    assert.equal(me.home.$('.profile-conflict-text').textContent, COLLEAGUE)
    assert.equal(me.input().value, '我写的')
    me.end()
  }
})

five('5：撞上同事的新内容而左栏已经切走（在途时、提示正摆着时）——说一声，回来打开两边都在', async (ctx) => {
  for (const wait of [10, 100, 1500]) {
    const { w, me } = await writing(ctx, 'workbench')
    w.setNet('changed'); await blur(); await me.pass(wait); me.host.closeLeft(); await me.pass(3000)
    assert.deepEqual([w.db.fields.nextStep, me.app.toasts], [COLLEAGUE, ['保存失败']], String(wait))
    me.host.openLeft(); await me.pass(1500); await me.edit('nextStep')
    assert.equal(me.input().value, '我写的')
    assert.equal(me.home.$('.profile-conflict-text').textContent, COLLEAGUE)
    me.end()
  }
})

test('没存成时说的话：超时说「保存失败」，不把 timeout 原样给他看，也不照搬「文件较大时可以拆成几份」；断网等说得清原因的照旧', () => {
  const { saveErrorText } = loadApp({ real: ['utils/errorToast.js'] }).load('components/project-home/profileWrites.js')
  assert.equal(saveErrorText(new Error('timeout')), '保存失败')
  assert.equal(saveErrorText({ errMsg: 'request:fail timeout' }), '保存失败')
  assert.equal(saveErrorText({ errMsg: 'request:fail' }), t('errors.offline'))
  assert.equal(saveErrorText(Object.assign(new Error('无权修改该项目'), { code: 1, reason: 'FORBIDDEN' })), '无权修改该项目')
})
