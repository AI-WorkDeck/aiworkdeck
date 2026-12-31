// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { createTrail, parsePlace } from '../../src/pages/project-overview/firmTrail.js'

const walk = (places, clock = { t: 0 }) => {
  const trail = createTrail(() => clock.t)
  places.forEach(place => trail.visit(place))
  return trail
}

test('位置写法来回对得上，认不出的不走', () => {
  assert.deepEqual(parsePlace('a:7'), { assistantId: '7' })
  assert.deepEqual(parsePlace('p:3'), { projectId: '3' })
  assert.deepEqual(parsePlace('c:3:x:y'), { projectId: '3', conversationId: 'x:y' })
  for (const bad of ['', null, 'c:3', 'a:', 'z:1']) assert.equal(parsePlace(bad), null)
})

test('后退、前进按去过的先后走，走到头就停', () => {
  const trail = walk(['c:1:a', 'a:7', 'c:2:b'])
  assert.deepEqual(trail.state(), { back: true, forward: false })
  assert.deepEqual(trail.step(-1), { assistantId: '7' })
  trail.visit('a:7')
  assert.deepEqual(trail.state(), { back: true, forward: true })
  assert.deepEqual(trail.step(-1), { projectId: '1', conversationId: 'a' })
  trail.visit('c:1:a')
  assert.equal(trail.step(-1), null)
  assert.deepEqual(trail.state(), { back: false, forward: true })
})

test('退回去以后去了别处，原来前面的不再留', () => {
  const trail = walk(['c:1:a', 'c:1:b', 'c:1:d'])
  trail.step(-1); trail.visit('c:1:b')
  trail.visit('a:7')
  assert.deepEqual(trail.state(), { back: true, forward: false })
  assert.deepEqual(trail.step(-1), { projectId: '1', conversationId: 'b' })
})

test('换案件途中经过的新对话不算去过；过了时间没到，之后去的照常记', () => {
  const clock = { t: 0 }
  const trail = walk(['c:1:a', 'c:2:b'], clock)
  trail.step(-1)
  trail.visit('p:1'); trail.visit('c:1:a')
  assert.deepEqual(trail.state(), { back: false, forward: true })
  trail.step(1)
  clock.t = 60000
  trail.visit('a:7')
  assert.deepEqual(trail.state(), { back: true, forward: false })
})

test('新对话说了第一句才有编号，不多记一步；同一处连着报只记一次', () => {
  const trail = walk(['c:1:a', 'p:2', 'p:2', 'c:2:new'])
  assert.deepEqual(trail.step(-1), { projectId: '1', conversationId: 'a' })
  assert.equal(trail.step(-1), null)
})

test('最多记 50 处，再多从最早的去掉', () => {
  const trail = walk(Array.from({ length: 60 }, (_, i) => `a:${i + 1}`))
  let last, place
  while ((place = trail.step(-1))) last = place
  assert.deepEqual(last, { assistantId: '11' })
})
