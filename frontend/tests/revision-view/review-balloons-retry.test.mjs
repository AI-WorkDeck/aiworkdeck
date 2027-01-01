// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#1903：一次 get_review_layout 读失败（多半是排在长 AI 命令后面超时）原来只挂出
// 「审阅更新失败」、再也不读，直到用户编辑或滚动。现在按 1/2/4/8 秒退避自动重读，成功即清掉提示。
// 单独一次失败不提示：0.99.0 关掉 AI 面板、编辑区变宽的瞬间读失败一次，提示闪了约 1 秒就自己好了。
import test from 'node:test'
import assert from 'node:assert/strict'
import { JSDOM } from 'jsdom'
import { attachReviewBalloons } from '../../src/composables/zetaOfficeReviewBalloons.js'

const wait = ms => new Promise(r => setTimeout(r, ms))
const ok = { success: true, available: true, items: [], pages: [], pending: 0, unread: 0, view: { left: 0, top: 0, right: 100, bottom: 100 } }

test('a failed layout read retries with backoff and clears the failure notice by itself', async () => {
  const dom = new JSDOM('<!doctype html><body><canvas id="qtcanvas"></canvas></body>', { pretendToBeVisual: true })
  const canvas = dom.window.document.getElementById('qtcanvas')
  let failures = 2
  const reads = []
  const balloons = attachReviewBalloons({
    canvas, locale: 'zh', transport: { send() {} },
    execute: async (action) => {
      if (action !== 'get_review_layout') return { success: true }
      reads.push(Date.now())
      if (failures > 0) { failures--; return { success: false, message: 'timeout' } }
      return ok
    },
  })
  const notice = () => {
    const n = dom.window.document.querySelector('.awd-rb-notice')
    return n && !n.hidden ? n.textContent : ''
  }
  await wait(200)
  assert.equal(reads.length, 1)
  assert.equal(notice(), '', '第一次读失败先不提示：约 1 秒后会自动重读，多半就好了')

  await wait(1300)
  assert.equal(reads.length, 2, '约 1 秒后自动重读一次，不等用户操作')
  assert.match(notice(), /审阅更新失败/, '重读仍失败才显示提示')
  await wait(2300)
  assert.equal(reads.length, 3, '再约 2 秒后第二次重读')
  assert.equal(notice(), '', '重读成功后提示自行消失')
  await wait(1500)
  assert.equal(reads.length, 3, '成功之后不再轮询')
  balloons.destroy()
  dom.window.close()
})

test('a single failed layout read recovers without showing a failure notice', async () => {
  const dom = new JSDOM('<!doctype html><body><canvas id="qtcanvas"></canvas></body>', { pretendToBeVisual: true })
  const document = dom.window.document
  let reads = 0
  const balloons = attachReviewBalloons({
    canvas: document.getElementById('qtcanvas'), locale: 'zh', transport: { send() {} },
    execute: async (action) => {
      if (action !== 'get_review_layout') return { success: true }
      if (++reads === 1) throw new Error('Document viewport unavailable')
      return ok
    },
  })
  const seen = new Set()
  const until = Date.now() + 1600
  while (Date.now() < until) {
    const n = document.querySelector('.awd-rb-notice')
    seen.add(n && !n.hidden ? n.textContent : '')
    await wait(20)
  }
  assert.equal(reads, 2, '失败后自动重读一次')
  assert.deepEqual([...seen], [''], '全程没有提示')
  balloons.destroy()
  dom.window.close()
})
