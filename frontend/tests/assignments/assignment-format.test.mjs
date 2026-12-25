// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 交办（dev-board#2509）：列表与消息中心回报里的句子（纯函数，用真实 zh-CN / en-US 词条驱动）。
import test from 'node:test'
import assert from 'node:assert/strict'
import zh from '../../src/locales/zh-CN/assignments.js'
import en from '../../src/locales/en-US/assignments.js'
import {
  triggerSentence, formatMoney, costText, monthSpendText, shortDateTime, lastRunText,
  stateLabel, entryStateLabel, entryTriggerText, capFromInput, capToInput, formatHumanDate,
} from '../../src/utils/assignmentFormat.js'

const translator = (table) => (key, params = {}) => {
  const path = key.replace(/^assignments\./, '').split('.')
  let value = table
  for (const part of path) value = value?.[part]
  assert.equal(typeof value, 'string', `missing key ${key}`)
  return value.replace(/\{(\w+)\}/g, (_, name) => String(params[name]))
}
const t = translator(zh)
const tEn = translator(en)
const NOW = new Date(2026, 11, 18, 15, 30)

test('trigger sentence: new file, daily, and all seven weekdays (Mon = 1)', () => {
  assert.equal(triggerSentence({ type: 'NEW_FILE' }, t), '新文件进入本项目时')
  assert.equal(triggerSentence({ type: 'SCHEDULE', frequency: 'DAILY', timeOfDay: '09:00' }, t), '每天 09:00')
  const zhDays = ['周一', '周二', '周三', '周四', '周五', '周六', '周日']
  const enDays = ['Monday', 'Tuesday', 'Wednesday', 'Thursday', 'Friday', 'Saturday', 'Sunday']
  for (let day = 1; day <= 7; day++) {
    const trigger = { type: 'SCHEDULE', frequency: 'WEEKLY', dayOfWeek: day, timeOfDay: '09:00' }
    assert.equal(triggerSentence(trigger, t), `每${zhDays[day - 1]} 09:00`)
    assert.equal(triggerSentence(trigger, tEn), `Every ${enDays[day - 1]} at 09:00`)
  }
  assert.equal(triggerSentence({ type: 'SCHEDULE', frequency: 'WEEKLY', dayOfWeek: 0, timeOfDay: '09:00' }, t), '')
  assert.equal(triggerSentence(null, t), '')
})

test('money in both currencies; unknown is never shown as 0', () => {
  assert.equal(formatMoney(3, 'USD'), '$0.03')
  assert.equal(formatMoney(21, 'CNY'), '¥0.21')
  assert.equal(formatMoney(500, 'USD'), '$5.00')
  assert.equal(formatMoney(null, 'USD'), '')
  assert.equal(formatMoney(undefined, 'CNY'), '')
  assert.equal(formatMoney('abc', 'USD'), '')
})

test('cost of one run for each cost state', () => {
  assert.equal(costText({ state: 'NONE', cents: 0, currency: 'USD' }, t), '')
  assert.equal(costText({ state: 'PENDING', cents: null, currency: 'USD' }, t), '结算中')
  assert.equal(costText({ state: 'PENDING', cents: 0, currency: 'USD' }, t), '结算中')
  assert.equal(costText({ state: 'SETTLED', cents: 3, currency: 'USD' }, t), '$0.03')
  assert.equal(costText({ state: 'SETTLED', cents: 21, currency: 'CNY' }, t), '¥0.21')
  assert.equal(costText({ state: 'ESTIMATE', cents: 3, currency: 'USD' }, t), '约 $0.03')
  assert.equal(costText({ state: 'ESTIMATE', cents: 21, currency: 'CNY' }, tEn), 'About ¥0.21')
  // A settled state without an amount is not a zero.
  assert.equal(costText({ state: 'SETTLED', cents: null, currency: 'USD' }, t), '结算中')
  assert.equal(costText(null, t), '')
})

test('month spend against the cap', () => {
  // Round-4 Bug #6: plain lawyer-facing spend phrasing (本月已花 / 上限)
  const a = { capCents: 500, capCurrency: 'USD', spentMonth: { cents: 12, currency: 'USD', pending: false, estimate: false } }
  assert.equal(monthSpendText(a, t), '本月已花 $0.12 / 上限 $5.00')
  assert.equal(monthSpendText({ ...a, spentMonth: { ...a.spentMonth, pending: true } }, t), '本月已花约 $0.12 / 上限 $5.00')
  assert.equal(monthSpendText({ ...a, spentMonth: { ...a.spentMonth, estimate: true } }, t), '本月已花约 $0.12 / 上限 $5.00')
  assert.equal(monthSpendText({ capCents: 3000, capCurrency: 'CNY', spentMonth: { cents: 0, currency: 'CNY' } }, t), '本月已花 ¥0.00 / 上限 ¥30.00')
  assert.equal(monthSpendText({ capCents: 3000, capCurrency: 'CNY', spentMonth: { cents: null, currency: 'CNY' } }, t), '每月上限 ¥30.00')
  assert.equal(monthSpendText(a, tEn), 'Spent $0.12 / $5.00 cap this month')
  // Part of the month cannot be priced: no figure at all, never a partial sum that looks like the total
  const unknown = { ...a, spentMonth: { cents: 0, currency: 'USD', pending: true, estimate: true, unknown: true } }
  assert.equal(monthSpendText(unknown, t), '本月花费结算中 / 上限 $5.00')
  assert.equal(monthSpendText(unknown, tEn), 'Settling spend / $5.00 cap this month')
})

test('local date times from the backend parse without relying on Date string parsing (WebKit)', () => {
  // WebKit's Date parser rejects "yyyy-MM-dd HH:mm"; simulate that and check we still read it.
  const RealDate = globalThis.Date
  class WebKitDate extends RealDate {
    constructor (...args) {
      if (args.length === 1 && typeof args[0] === 'string' && / \d{2}:\d{2}/.test(args[0])) super(NaN)
      else super(...args)
    }
  }
  globalThis.Date = WebKitDate
  try {
    assert.equal(shortDateTime('2026-12-18 09:00', t, 'zh-CN', NOW), '今天 09:00')
    assert.equal(shortDateTime('2026-12-17T21:05:30', t, 'zh-CN', NOW), '昨天 21:05')
  } finally {
    globalThis.Date = RealDate
  }
})

test('short date time: today, yesterday, this year, other year', () => {
  assert.equal(shortDateTime(new Date(2026, 11, 18, 9, 0), t, 'zh-CN', NOW), '今天 09:00')
  assert.equal(shortDateTime(new Date(2026, 11, 17, 21, 5), t, 'zh-CN', NOW), '昨天 21:05')
  assert.equal(shortDateTime(new Date(2026, 11, 1, 9, 0), t, 'zh-CN', NOW), '12月1日 09:00')
  assert.equal(shortDateTime(new Date(2026, 11, 1, 9, 0), tEn, 'en-US', NOW), 'Dec 1, 09:00')
  assert.match(shortDateTime(new Date(2025, 0, 2, 9, 0), t, 'zh-CN', NOW), /^2025年1月2日 09:00$/)
  assert.equal(shortDateTime(null, t, 'zh-CN', NOW), '')
  assert.equal(shortDateTime('not a date', t, 'zh-CN', NOW), '')
})

// The phone inbox gets times in UTC; an older computer (0.97) still sends local times without a zone (read as local time).
test('a time with an offset is that instant, shown in this device\'s zone', () => {
  const zone = process.env.TZ
  try {
    for (const [tz, hour] of [['Asia/Shanghai', '09:12'], ['Europe/London', '01:12']]) {
      process.env.TZ = tz
      const now = new Date('2026-12-18T12:00:00Z')
      assert.equal(shortDateTime('2026-12-18T09:12:05+08:00', t, 'zh-CN', now), '今天 ' + hour)
      assert.equal(shortDateTime('2026-12-18T01:12:05Z', t, 'zh-CN', now), '今天 ' + hour)
      assert.equal(shortDateTime('2026-12-18T09:12:05', t, 'zh-CN', now), '今天 09:12')
    }
  } finally {
    if (zone === undefined) delete process.env.TZ
    else process.env.TZ = zone
  }
})

test('the planned time of an entry reads the same with and without an offset', () => {
  const zone = process.env.TZ
  try {
    process.env.TZ = 'Asia/Shanghai'
    const now = new Date('2026-12-18T12:00:00Z')
    const plain = entryTriggerText({ type: 'SCHEDULE', scheduledFor: '2026-12-18 09:00' }, t, 'zh-CN', now)
    assert.match(plain, /今天 09:00/)
    assert.equal(entryTriggerText({ type: 'SCHEDULE', scheduledFor: '2026-12-18T09:00:00+08:00' }, t, 'zh-CN', now), plain)
    process.env.TZ = 'Europe/London'
    assert.match(entryTriggerText({ type: 'SCHEDULE', scheduledFor: '2026-12-18T09:00:00+08:00' }, t, 'zh-CN', now), /今天 01:00/)
  } finally {
    if (zone === undefined) delete process.env.TZ
    else process.env.TZ = zone
  }
})

test('a UTC time shows in this browser\'s zone, on the right day', () => {
  const zone = process.env.TZ
  try {
    const now = new Date('2026-12-18T12:00:00Z')
    for (const [tz, shown] of [['Asia/Shanghai', '今天 09:00'], ['America/Los_Angeles', '昨天 17:00']]) {
      process.env.TZ = tz
      assert.equal(shortDateTime('2026-12-18T01:00:00Z', t, 'zh-CN', now), shown)
      assert.equal(entryTriggerText({ type: 'SCHEDULE', scheduledFor: '2026-12-18T01:00:00Z' }, t, 'zh-CN', now), '计划于 ' + shown)
      // A plain date is not an instant: the same day everywhere
      assert.equal(formatHumanDate('2027-01-15', 'zh-CN'), '2027 年 1 月 15 日')
    }
  } finally {
    if (zone === undefined) delete process.env.TZ
    else process.env.TZ = zone
  }
})

test('last run: never, running, succeeded, failed', () => {
  assert.deepEqual(lastRunText(null, t, 'zh-CN', NOW), { text: '还没运行过', failed: false })
  assert.deepEqual(lastRunText({ status: 'RUNNING' }, t, 'zh-CN', NOW), { text: '正在运行', failed: false })
  assert.deepEqual(lastRunText({ status: 'QUEUED' }, t, 'zh-CN', NOW), { text: '正在运行', failed: false })
  assert.deepEqual(lastRunText({ status: 'SUCCEEDED', finishedAt: new Date(2026, 11, 10, 9, 0).toISOString() }, t, 'zh-CN', NOW), { text: '上次 12月10日 09:00 · 已完成', failed: false })
  assert.deepEqual(lastRunText({ status: 'SUCCEEDED', decision: 'ACCEPTED', finishedAt: new Date(2026, 11, 10, 9, 0).toISOString() }, t, 'zh-CN', NOW), { text: '上次 12月10日 09:00 · 已接受', failed: false })
  assert.deepEqual(lastRunText({ status: 'FAILED', finishedAt: new Date(2026, 11, 18, 9, 0).toISOString() }, t, 'zh-CN', NOW), { text: '上次 今天 09:00 · 未完成', failed: true })
  assert.deepEqual(lastRunText({ status: 'FAILED', finishedAt: null }, t, 'zh-CN', NOW), { text: '上次没有完成', failed: true })
})

test('state label for each paused reason', () => {
  assert.equal(stateLabel({ state: 'ACTIVE', pausedReason: null }, t), '启用中')
  assert.equal(stateLabel({ state: 'PAUSED', pausedReason: 'USER' }, t), '已暂停')
  assert.equal(stateLabel({ state: 'PAUSED', pausedReason: null }, t), '已暂停')
  assert.equal(stateLabel({ state: 'PAUSED', pausedReason: 'CAP' }, t), '已暂停：本月上限已到')
  assert.equal(stateLabel({ state: 'PAUSED', pausedReason: 'NO_BALANCE' }, t), '已暂停：AI 额度已用完')
  assert.equal(stateLabel({ state: 'PAUSED', pausedReason: 'NOT_SIGNED_IN' }, t), '已暂停：需要登录')
  assert.equal(stateLabel({ state: 'PAUSED', pausedReason: 'COST_UNKNOWN' }, t), '已暂停：费用暂未确认，约一小时内自动恢复，也可现在恢复')
  assert.equal(stateLabel({ state: 'PAUSED', pausedReason: 'CAP' }, tEn), 'Paused: monthly limit reached')
})

test('entry state chip', () => {
  assert.deepEqual(entryStateLabel({ status: 'SUCCEEDED', decision: 'PENDING' }, t), { text: '待处理', tone: 'pending' })
  assert.deepEqual(entryStateLabel({ status: 'FAILED', decision: 'PENDING' }, t), { text: '没有完成', tone: 'danger' })
  assert.deepEqual(entryStateLabel({ status: 'SUCCEEDED', decision: 'ACCEPTED' }, t), { text: '已接受', tone: 'done' })
  assert.deepEqual(entryStateLabel({ status: 'FAILED', decision: 'IGNORED' }, t), { text: '已忽略', tone: 'muted' })
})

test('entry trigger: one file, several files, scheduled time', () => {
  assert.equal(entryTriggerText({ type: 'NEW_FILE', files: [{ id: 1, name: '答辩状.docx' }] }, t, 'zh-CN', NOW), '答辩状.docx')
  assert.equal(entryTriggerText({ type: 'NEW_FILE', files: [{ id: 1, name: '答辩状.docx' }, { id: 2, name: '证据.pdf' }, { id: 3, name: 'b.pdf' }] }, t, 'zh-CN', NOW), '答辩状.docx 和另外 2 个文件')
  assert.equal(entryTriggerText({ type: 'NEW_FILE', files: [{ id: 1, name: 'a.docx' }, { id: 2, name: 'b.pdf' }] }, tEn, 'en-US', NOW), 'a.docx and 1 more')
  // The backend sends scheduledFor as "yyyy-MM-dd HH:mm" (AssignmentEngine MINUTE format), not ISO
  assert.equal(entryTriggerText({ type: 'SCHEDULE', files: [], scheduledFor: '2026-12-18 09:00' }, t, 'zh-CN', NOW), '计划于 今天 09:00')
  assert.equal(entryTriggerText({ type: 'SCHEDULE', files: [], scheduledFor: '2026-12-01 09:00' }, t, 'zh-CN', NOW), '计划于 12月1日 09:00')
  assert.equal(entryTriggerText({ type: 'NEW_FILE', files: [] }, t, 'zh-CN', NOW), '新文件进入本项目时')
})

test('monthly cap input round trip', () => {
  assert.equal(capFromInput('5'), 500)
  assert.equal(capFromInput(' 2.5 '), 250)
  assert.equal(capFromInput('12.34'), 1234)
  assert.equal(capFromInput('0'), null)
  assert.equal(capFromInput('-1'), null)
  assert.equal(capFromInput('1.234'), null)
  assert.equal(capFromInput(''), null)
  assert.equal(capFromInput('abc'), null)
  assert.equal(capToInput(500), '5')
  assert.equal(capToInput(250), '2.5')
  assert.equal(capToInput(1234), '12.34')
  assert.equal(capToInput(null), '')
})

test('zh-CN and en-US carry the same keys', () => {
  const keys = (obj, prefix = '') => Object.entries(obj).flatMap(([k, v]) => (typeof v === 'string' ? [prefix + k] : keys(v, prefix + k + '.'))).sort()
  assert.deepEqual(keys(en), keys(zh))
})
