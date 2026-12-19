// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 贴底跟随（dev-board#2509 走查）：一轮结束时过程步骤折叠、内容变短，浏览器把 scrollTop 夹回新的底部，
// 这次滚动不是读者往上翻。原来把它当成往上翻，跟随就此关掉，紧接着出现的确认卡落在视口下方、只显示「回到最新」。
import test from 'node:test'
import assert from 'node:assert/strict'
import { ref, nextTick } from 'vue'
import { useChatReadingPosition } from '../../src/composables/useChatReadingPosition.js'

// scrollTop is clamped like a browser's: never past scrollHeight - clientHeight.
const fakeList = () => {
  let top = 0
  return {
    scrollHeight: 1000, clientHeight: 400, querySelector: () => null, getBoundingClientRect: () => ({ top: 0, bottom: 400 }),
    get scrollTop() { return top },
    set scrollTop(value) { top = Math.max(0, Math.min(value, this.scrollHeight - this.clientHeight)) },
  }
}

test('content shrinking at the bottom keeps following; scrolling up by hand stops it', async () => {
  const list = fakeList()
  const { followLatest, handleMessageScroll, scrollToBottom } = useChatReadingPosition(ref(list), ref(null))
  scrollToBottom(); await nextTick()
  assert.equal(list.scrollTop, 600)
  handleMessageScroll()
  assert.equal(followLatest.value, true)

  // The turn ends: the process steps fold up, the list gets shorter and scrollTop is clamped to the new bottom.
  list.scrollHeight = 700; list.scrollTop = list.scrollTop
  handleMessageScroll()
  assert.equal(followLatest.value, true, 'a clamp is not the reader scrolling up')

  // The reader really scrolls up.
  list.scrollTop = 120
  handleMessageScroll()
  assert.equal(followLatest.value, false)
})

// dev-board#2518：一轮结束时输入区收起（停止、排队等按钮消失），列表变高；卡片落下、回答下的按钮出现，内容也变高。
// 能滚到的最大位置变小，浏览器把 scrollTop 往下压到新的底部，内容却没有变短。
// 下面的数字取自真实 ChatInterface（无头 Chromium，360 宽）里量到的两次：确认卡落下时，和打开文件时。
test('the viewport growing at the bottom keeps following, even when the content also got taller', async () => {
  const list = fakeList()
  list.scrollHeight = 398; list.clientHeight = 301
  const { followLatest, handleMessageScroll, scrollToBottom } = useChatReadingPosition(ref(list), ref(null))
  scrollToBottom(); await nextTick()
  assert.equal(list.scrollTop, 97)

  // Turn ends: the composer shrinks (+61) and the content grows (+24); the bottom moves up from 97 to 60.
  list.scrollHeight = 422; list.clientHeight = 362; list.scrollTop = list.scrollTop
  assert.equal(list.scrollTop, 60)
  handleMessageScroll()
  assert.equal(followLatest.value, true, 'a clamp to the new bottom is not the reader scrolling up')

  // A file opens: the suggestion row goes and the 当前文档 chip comes; same content, taller list.
  list.scrollHeight = 727; list.clientHeight = 294
  scrollToBottom(); await nextTick()
  handleMessageScroll()
  assert.equal(list.scrollTop, 433)
  list.clientHeight = 328; list.scrollTop = list.scrollTop
  assert.equal(list.scrollTop, 399)
  handleMessageScroll()
  assert.equal(followLatest.value, true)

  // The reader really scrolls up afterwards.
  list.scrollTop = 120
  handleMessageScroll()
  assert.equal(followLatest.value, false)
})

test('scrolling up while the viewport grows still stops following', async () => {
  const list = fakeList()
  const { followLatest, handleMessageScroll, scrollToBottom } = useChatReadingPosition(ref(list), ref(null))
  scrollToBottom(); await nextTick()
  handleMessageScroll()
  assert.equal(list.scrollTop, 600)
  // The list gets 60 px taller in the same frame as a PageUp: the reader is not at the bottom.
  list.clientHeight = 460; list.scrollTop = 200
  handleMessageScroll()
  assert.equal(followLatest.value, false)
})
