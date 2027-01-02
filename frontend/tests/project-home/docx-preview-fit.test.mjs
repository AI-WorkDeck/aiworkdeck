// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test, mock } from 'node:test'
import assert from 'node:assert/strict'
import { pageScale, fitDocxPreview } from '../../src/composables/docxPreviewFit.js'

const A4 = 794
function preview(width, pages = [816]) {
  const wrapper = { style: { zoom: '' }, querySelectorAll: () => pages.map((offsetWidth) => ({ offsetWidth })) }
  return { offsetWidth: width, wrapper, querySelector: () => wrapper }
}

test('只缩不放：窄窗格按页宽收，和引擎的 70% 一致；宽窗格保持原大', () => {
  assert.equal(Math.round(pageScale(611, 816) * 100), 70)
  assert.equal(pageScale(1200, A4), 1)
  assert.equal(pageScale(0, A4), 1)
  assert.equal(pageScale(611, 0), 1)
})

test('窗格变宽变窄时跟着变；制表位排版那一刻是原大；同一个窗格只盯一次', () => {
  mock.timers.enable({ apis: ['setTimeout'] })
  const watching = []
  globalThis.ResizeObserver = class { constructor(fn) { this.fn = fn } observe(host) { watching.push([host, this.fn]) } }
  try {
    const host = preview(611, [816, A4])
    let atTabStops
    setTimeout(() => { atTabStops = host.wrapper.style.zoom }, 500) // docx-preview 自己先定的时
    fitDocxPreview(host)
    assert.equal(Number(host.wrapper.style.zoom).toFixed(2), '0.70')
    mock.timers.tick(500)
    assert.equal(atTabStops, '')
    assert.equal(Number(host.wrapper.style.zoom).toFixed(2), '0.70')

    host.offsetWidth = 1000
    watching[0][1]()
    assert.equal(host.wrapper.style.zoom, '')
    host.offsetWidth = 0 // 藏起来时不动
    watching[0][1]()
    assert.equal(host.wrapper.style.zoom, '')

    fitDocxPreview(host)
    assert.equal(watching.length, 1)
  } finally {
    delete globalThis.ResizeObserver
    mock.timers.reset()
  }
})
