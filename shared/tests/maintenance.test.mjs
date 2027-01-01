// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { createMaintenanceMonitor, describeMaintenance, maintenanceRetryDelay, parseMaintenance } from '../maintenance.mjs'

const body = (until = null) => ({ code: 503, maintenance: { until }, message: 'x' })
const BASE = 'https://cloud.example'

test('only a 503 with a maintenance object is maintenance', () => {
  assert.deepEqual(parseMaintenance(503, body()), { until: null })
  assert.deepEqual(parseMaintenance(503, JSON.stringify(body('2027-01-03T01:40:00+08:00'))), { until: Date.UTC(2027, 0, 2, 17, 40) })
  for (const [status, data] of [[503, {}], [503, ''], [503, '<html>'], [503, { maintenance: true }], [503, { maintenance: [] }],
    [502, body()], [500, body()], [401, body()], [200, body()], [0, undefined]]) {
    assert.equal(parseMaintenance(status, data), null, status + ' ' + JSON.stringify(data))
  }
})

test('a time that cannot be read or has no time zone counts as no time', () => {
  for (const until of ['soon', '2027-01-03T01:40:00', 5, {}, '']) assert.deepEqual(parseMaintenance(503, body(until)), { until: null })
})

test('the sentence uses the reader\'s time zone and drops a time that has passed', () => {
  const until = Date.UTC(2027, 0, 2, 17, 40)
  const at = (now, locale = 'zh-CN', zone = 'Asia/Shanghai') => describeMaintenance(until, locale, now, zone)
  assert.deepEqual(at(until - 3600e3), { key: 'maintenanceAt', time: '01:40' })
  assert.deepEqual(at(until - 3 * 3600e3), { key: 'maintenanceOn', time: '1月3日 01:40' })
  assert.deepEqual(at(until - 24 * 3600e3, 'en-US'), { key: 'maintenanceOn', time: 'Jan 3, 01:40' })
  assert.deepEqual(at(until - 3600e3, 'en-US', 'UTC'), { key: 'maintenanceAt', time: '17:40' })
  assert.deepEqual(at(until), { key: 'maintenance', time: '' })
  assert.deepEqual(describeMaintenance(null, 'en-US'), { key: 'maintenance', time: '' })
})

test('the wait follows Retry-After within 30-300 s and is spread by 20%', () => {
  assert.equal(maintenanceRetryDelay(undefined, () => 0.5), 60000)
  assert.equal(maintenanceRetryDelay('garbage', () => 0.5), 60000)
  assert.equal(maintenanceRetryDelay('1', () => 0.5), 30000)
  assert.equal(maintenanceRetryDelay(9999, () => 0.5), 300000)
  assert.equal(maintenanceRetryDelay(100, () => 0), 80000)
  assert.equal(maintenanceRetryDelay(100, () => 1), 120000)
})

function harness(probe) {
  let time = 0, id = 0
  const timers = new Map(), changes = []
  const monitor = createMaintenanceMonitor({
    probe, now: () => time, random: () => 0.5, onChange: (base, state) => changes.push([base, state]),
    setTimer: (fn, ms) => { timers.set(++id, { fn, at: time + ms }); return id },
    clearTimer: (t) => timers.delete(t),
  })
  return {
    monitor, changes, timers,
    async advance(ms) {
      time += ms
      for (const [t, timer] of [...timers]) if (timer.at <= time) { timers.delete(t); timer.fn() }
      for (let i = 0; i < 5; i++) await Promise.resolve()
    },
  }
}

test('many failing requests share one probe, and any answer from the service ends it', async () => {
  let answer = { status: 503, body: body() }, probes = 0
  const h = harness(async () => { probes++; return answer })
  for (let i = 0; i < 20; i++) h.monitor.note(BASE, 503, body())
  assert.equal(h.timers.size, 1)
  assert.equal(h.changes.length, 1)
  await h.advance(60000)
  assert.equal(probes, 1)
  assert.ok(h.monitor.current(BASE))
  answer = { status: 404 }
  await h.advance(60000)
  assert.equal(h.monitor.current(BASE), null)
  assert.deepEqual(h.changes.at(-1), [BASE, null])
  assert.equal(h.timers.size, 0)
})

test('no network, 502 and 504 are not a recovery; a 401 is', async () => {
  const h = harness(async () => { throw new Error('offline') })
  h.monitor.note(BASE, 503, body())
  await h.advance(60000)
  for (const status of [0, 502, 504]) h.monitor.note(BASE, status, '')
  assert.ok(h.monitor.current(BASE))
  assert.equal(h.timers.size, 1)
  h.monitor.note(BASE, 401, {})
  assert.equal(h.monitor.current(BASE), null)
})

test('servers are tracked separately and Retry probes at once', async () => {
  const probed = []
  const h = harness(async (base) => { probed.push(base); return { status: 200 } })
  h.monitor.note(BASE, 503, body())
  h.monitor.note('https://other.example', 503, body())
  await h.monitor.retryNow(BASE)
  assert.deepEqual(probed, [BASE])
  assert.equal(h.monitor.current(BASE), null)
  assert.ok(h.monitor.current('https://other.example'))
})

test('a new time and the announced time passing both notify', async () => {
  const h = harness(async () => ({ status: 503, body: body(new Date(100000).toISOString()) }))
  h.monitor.note(BASE, 503, body())
  await h.advance(60000)
  assert.deepEqual(h.changes.at(-1), [BASE, { until: 100000 }])
  const before = h.changes.length
  await h.advance(40000)
  assert.equal(h.changes.length, before + 1)
})
