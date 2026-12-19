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

test('an upward scrollTop jump with no reader input (scroll anchoring) is re-pinned, not read as scrolling up', async () => {
  const list = fakeList()
  const handlers = {}
  list.addEventListener = (name, fn) => { handlers[name] = fn }
  list.removeEventListener = () => {}
  globalThis.ResizeObserver = class { observe() {} disconnect() {} }
  const listRef = ref(null); const contentRef = ref(null)
  const { followLatest, handleMessageScroll, scrollToBottom } = useChatReadingPosition(listRef, contentRef)
  listRef.value = list; contentRef.value = {}
  await nextTick(); await nextTick()
  scrollToBottom(); await nextTick()
  handleMessageScroll()
  // Steps fold above the viewport and a card lands in the same frame: the browser shifts scrollTop up.
  list.scrollTop = 300
  handleMessageScroll(); await nextTick()
  assert.equal(followLatest.value, true)
  assert.equal(list.scrollTop, 600, 'newest content is put back in view')
  // The same jump right after a wheel gesture is the reader scrolling up.
  handlers.wheel()
  list.scrollTop = 200
  handleMessageScroll()
  assert.equal(followLatest.value, false)
  delete globalThis.ResizeObserver
})
