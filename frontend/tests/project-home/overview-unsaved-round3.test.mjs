// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 概览各栏没存上的字（dev-board#2954）第三轮：评审 N1–N5 的复现（review-report-round2 D1–D3）。
// 真 store、真 ProfileHeader，只假网络、时钟、本机存储、弹窗与剪贴板。
import { test, mock } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { loadApp, mount, settle } from './_overview-mount.mjs'

const STORE = 'awd_profile_drafts_v1'
const src = (rel) => readFileSync(new URL('../../src/' + rel, import.meta.url), 'utf8')

function disk(seed = {}) {
  const data = { checkba_user: { id: 7 }, ...seed }
  return {
    data,
    bind() {
      Object.assign(globalThis.uni, {
        getStorageSync: (k) => (k in data ? structuredClone(data[k]) : ''),
        setStorageSync: (k, v) => { data[k] = structuredClone(v) },
        removeStorageSync: (k) => { delete data[k] },
      })
    },
  }
}
function windowOn(d, api = {}) {
  const app = loadApp({ api })
  d.bind()
  return { app, writes: app.load('components/project-home/profileWrites.js') }
}
function dialogs({ choose = true, copyOk = true } = {}) {
  const modals = [], copied = []
  globalThis.uni.showModal = (o) => { modals.push(o); setImmediate(() => (o.success || (() => {}))({ confirm: choose, cancel: !choose })) }
  globalThis.uni.setClipboardData = (o) => { copied.push(o.data); setImmediate(() => (copyOk ? o.success : o.fail || (() => {}))?.({})) }
  return { modals, copied }
}
const quotaFull = () => { globalThis.uni.setStorageSync = () => { throw new Error('QuotaExceededError') } }

/** 后端：完成下一步挂起到 finish()；保存按原值比对 */
function nextStepServer() {
  const server = { current: 'A', sent: [], finish: null }
  server.api = {
    completeProjectNextStep: () => new Promise((r) => { server.finish = () => { server.current = null; r({ data: { field: { fieldKey: 'nextStep', fieldValue: null, source: 'user' } } }) } }),
    saveProjectProfileField: async (p, k, v, e) => {
      server.sent.push({ value: v, expected: e })
      if (server.current !== e && server.current !== v) throw Object.assign(new Error('changed'), { reason: 'PROFILE_CHANGED', data: { field: { fieldKey: k, fieldValue: server.current, source: 'user' } } })
      server.current = v
      return { data: { fieldKey: k, fieldValue: v, source: 'user' } }
    },
  }
  return server
}

// ---- N1：补存与重新留存不许造出「更新的」意图 ----

test('N1a 完成在路上时触发补存：旧草稿不排在完成之后重放', async () => {
  const d = disk()
  const server = nextStepServer()
  const a = windowOn(d, server.api)
  a.writes.keepDraft(3, 'nextStep', { value: 'older draft', expected: 'A' })
  const completion = a.writes.completeNextStep(3, 'A')
  const retry = a.writes.retryDrafts(3) // 联网、面板打开、离开前都会补存
  await settle()
  server.finish()
  await completion; await retry
  assert.equal(server.current, null, '旧草稿把完成清空的那一句写回去了')
  // 之后再补存（重启）也不许发
  const b = windowOn(d, server.api)
  await b.writes.retryDrafts(3)
  assert.equal(server.current, null, '重启后旧草稿被自动重放')
  assert.equal(b.writes.peekDraft(3, 'nextStep').value, 'older draft', '草稿不能丢')
  assert.equal(b.writes.peekDraft(3, 'nextStep').conflict, true, '要标成冲突，等他选')
})

test('N1b 还回来的草稿没动过、完成在路上时关掉面板：不算新写的', async () => {
  const d = disk()
  const server = nextStepServer()
  const a = windowOn(d, server.api)
  a.writes.keepDraft(3, 'nextStep', { value: 'old offline draft', expected: 'A' })
  const h = mount(a.app.load('components/project-home/ProfileHeader.vue').default, { projectId: 3, canEdit: true, fields: [{ fieldKey: 'nextStep', fieldValue: 'A', source: 'user' }] })
  h.vm().editing = true
  h.vm().openField('nextStep')
  await settle()
  assert.equal(h.vm().untouched, true)
  const run = a.writes.completeNextStep(3, 'A')
  await settle()
  h.unmount()
  server.finish()
  await run
  assert.equal(a.writes.peekDraft(3, 'nextStep').expected, 'A', '没动过的草稿原值被跟上了完成后的空值')
  const b = windowOn(d, server.api)
  await b.writes.retryDrafts(3)
  assert.equal(server.current, null, '重启后旧草稿被自动重放，覆盖了完成')
})

// ---- N2：两个窗口同一栏各写各的，都要留下 ----

test('N2 两个窗口同一栏的草稿：两条都在本机存储里', () => {
  const d = disk()
  const a = windowOn(d), b = windowOn(d)
  a.writes.keepDraft(3, 'client', { value: 'window A text', expected: 'old' })
  b.writes.keepDraft(3, 'client', { value: 'window B text', expected: 'old' })
  const values = (d.data[STORE] || []).map(([, v]) => v.draft.value).sort()
  assert.deepEqual(values, ['window A text', 'window B text'], '同一栏只剩一个窗口的字')
  // 重启后两条都还在，离开时都点名
  const c = windowOn(d)
  assert.equal(c.writes.unsavedDrafts(3).length, 2)
})

test('N2 删掉一个窗口的那条，另一个窗口同一栏的不跟着没了', () => {
  const d = disk()
  const a = windowOn(d), b = windowOn(d)
  a.writes.keepDraft(3, 'client', { value: 'window A text', expected: 'old' })
  b.writes.keepDraft(3, 'client', { value: 'window B text', expected: 'old' })
  a.writes.dropDraft(3, 'client')
  const values = (d.data[STORE] || []).map(([, v]) => v.draft.value)
  assert.deepEqual(values, ['window B text'])
})

// ---- N3：无权留下的字也只在内存里时，离开、退出都要让他复制走 ----

for (const path of ['leave', 'quit']) {
  for (const copyOk of [true, false]) {
    test(`N3 无权 + 本机存储写不进：${path === 'leave' ? '离开' : '退出'}时复制${copyOk ? '成功就走' : '失败就不走'}`, async () => {
      const d = disk()
      const a = windowOn(d)
      quotaFull()
      a.writes.keepDraft(3, 'client', { value: 'refused text only in RAM', expected: 'old', refused: true })
      const { modals, copied } = dialogs({ choose: true, copyOk })
      const allowed = path === 'leave' ? await a.writes.confirmLeaveWithDrafts(3) : await a.writes.confirmQuitWithDrafts()
      assert.equal(modals.length, 1, '只在内存里的无权草稿没有问就放行了')
      assert.equal(copied.length, 1)
      assert.match(copied[0], /refused text only in RAM/)
      assert.equal(allowed, copyOk)
    })
  }
}

test('N3 无权、已经留在本机的：离开不再问', async () => {
  const d = disk()
  const a = windowOn(d)
  a.writes.keepDraft(3, 'client', { value: 'kept on disk', expected: 'old', refused: true })
  const { modals } = dialogs()
  assert.equal(await a.writes.confirmLeaveWithDrafts(3), true)
  assert.equal(modals.length, 0)
})

// ---- N4：「同意离开」只管这一次 ----

test('N4 复制后离开 → 取消选择器 → 剪贴板被换掉 → 退出：重新问、重新复制', async () => {
  const d = disk()
  const a = windowOn(d)
  quotaFull()
  a.writes.keepDraft(3, 'client', { value: 'only in clipboard', expected: 'old' })
  const first = dialogs()
  assert.equal(await a.writes.confirmLeaveWithDrafts(3), true)
  assert.equal(first.copied.length, 1)
  // 他取消了文件夹选择器，留在原处，又复制了别的
  const second = dialogs()
  assert.equal(await a.writes.confirmQuitWithDrafts(), true)
  assert.equal(second.modals.length, 1, '退出沿用了上一次操作的同意，没问')
  assert.equal(second.copied.length, 1, '退出没有重新复制，唯一一份已经被剪贴板换掉')
})

test('N4 两次独立的离开（不同 attempt）：每次都问', async () => {
  const d = disk()
  const a = windowOn(d)
  a.writes.keepDraft(3, 'client', { value: '没存上', expected: 'A' })
  const { modals } = dialogs()
  assert.equal(await a.writes.confirmLeaveWithDrafts(3), true)
  assert.equal(await a.writes.confirmLeaveWithDrafts(3), true)
  assert.equal(modals.length, 2)
})

// ---- N5：一次导航只有一个等待期限、一个决定 ----

test('N5 同一次导航的两段检查共用 3 秒与同一个决定', async () => {
  mock.timers.enable({ apis: ['setTimeout', 'Date'], now: 0 })
  try {
    const d = disk()
    const a = windowOn(d, { saveProjectProfileField: () => new Promise(() => {}) })
    a.writes.keepDraft(3, 'client', { value: 'text', expected: 'A' })
    let modals = 0
    globalThis.uni.showModal = (o) => { modals++; o.success({ confirm: true }) }
    const attempt = a.writes.leaveAttempt()
    const first = a.writes.confirmLeaveWithDrafts(3, attempt)
    await settle(); mock.timers.tick(3000); await settle()
    assert.equal(await first, true)
    let secondSettled = false
    const second = a.writes.confirmLeaveWithDrafts(3, attempt).then((v) => { secondSettled = true; return v })
    await settle()
    assert.equal(secondSettled, true, '第二段又等了一轮')
    assert.equal(await second, true)
    assert.equal(modals, 1)
    assert.equal(Date.now(), 3000)
  } finally { mock.timers.reset() }
})

test('N5 欢迎页命令把同一个 attempt 交给落盘和 leaveWorkbench，结束就丢掉', () => {
  const page = src('pages/project-overview/project-overview.vue')
  const i = page.indexOf('async runWelcomeCommand(')
  const body = page.slice(i, page.indexOf('\n    },', i))
  assert.match(body, /leaveAttempt\(\)/)
  assert.match(body, /flushBeforeLeaving\(attempt\)/)
  assert.match(body, /finally/)
  const leave = page.slice(page.indexOf('async leaveWorkbench('), page.indexOf('goAllProjects()'))
  assert.match(leave, /confirmLeaveWithDrafts\(this\.projectId, /)
  const flush = page.slice(page.indexOf('async flushBeforeLeaving('), page.indexOf('async deleteWorkspaceProject('))
  assert.match(flush, /confirmLeaveWithDrafts\(this\.projectId, attempt\)/)
})
