// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { ref, watch, nextTick, onBeforeUnmount } from 'vue'

// Observe rendered height, rather than traversing every historical token/tool result.
export function useChatReadingPosition(listRef, contentRef, onViewportChange = () => {}) {
  const followLatest = ref(true)
  let observer
  let disposed = false
  let lastTop = 0
  let lastHeight = 0
  // Scroll anchoring can move scrollTop up by itself (steps fold above the viewport while a card
  // lands in the same frame), which looks like the reader scrolling up. Only a scroll that follows real input (wheel, touch, keys, scrollbar press) counts.
  let lastInputAt = -Infinity
  let inputTracked = false
  let trackedList = null
  const INPUT_WINDOW_MS = 800
  const noteInput = () => { lastInputAt = Date.now() }
  const INPUT_EVENTS = ['wheel', 'touchstart', 'touchmove', 'pointerdown', 'keydown']
  const trackInput = list => {
    if (trackedList === list) return
    untrackInput()
    if (!list?.addEventListener) return
    INPUT_EVENTS.forEach(name => list.addEventListener(name, noteInput, { passive: true }))
    trackedList = list
    inputTracked = true
  }
  const untrackInput = () => {
    if (trackedList) INPUT_EVENTS.forEach(name => trackedList.removeEventListener(name, noteInput))
    trackedList = null
    inputTracked = false
  }
  const element = ref => ref.value?.$el || ref.value
  const scrollToBottom = () => {
    followLatest.value = true
    nextTick(() => {
      if (disposed || !followLatest.value) return
      const list = element(listRef)
      if (list) {
        list.scrollTop = list.scrollHeight
        lastTop = list.scrollTop
        lastHeight = list.scrollHeight
      }
    })
  }
  const handleMessageScroll = () => {
    const list = element(listRef)
    if (!list) return
    const distance = list.scrollHeight - list.clientHeight - list.scrollTop
    // Content that got shorter (the turn's process steps fold up when it ends) pulls scrollTop down
    // while the reader stays at the bottom. That is not the reader scrolling up; if it were read as
    // one, the confirmation card arriving next would land below the fold behind 「回到最新」.
    const clamped = list.scrollHeight < lastHeight && distance <= 1
    const byReader = !inputTracked || Date.now() - lastInputAt < INPUT_WINDOW_MS
    if (list.scrollTop < lastTop - 1 && !clamped && byReader) followLatest.value = false
    else if (distance <= 48) followLatest.value = true
    // The browser moved scrollTop up by itself (scroll anchoring when steps fold above the viewport,
    // a clamp) while the reader was following: put the newest content back in view.
    else if (followLatest.value && !byReader && list.scrollTop < lastTop - 1) scrollToBottom()
    lastTop = list.scrollTop
    lastHeight = list.scrollHeight
    onViewportChange()
  }
  // Jumping and the "is it on screen" test must resolve the same element, or the locator
  // bar can measure one card and scroll to another.
  const locate = ({ index, target = 'turn' }) => {
    const list = element(listRef)
    const row = list?.querySelector(`[data-message-index="${Number(index)}"]`)
    if (!row) return null
    const selector = target === 'answer' ? '[data-chat-answer]' : target === 'attention' ? '[data-chat-attention]' : null
    return { list, destination: (selector && row.querySelector(selector)) || row }
  }
  const navigateToMessage = ({ index, target = 'turn' }) => {
    const found = locate({ index, target })
    if (!found) return null
    followLatest.value = false
    found.list.scrollTop += found.destination.getBoundingClientRect().top - found.list.getBoundingClientRect().top - 12
    lastTop = found.list.scrollTop
    onViewportChange()
    return found.destination
  }
  // Only report "off screen" when it was actually measured: a row that has not rendered
  // yet is not proof the user lost sight of it, and claiming so flashes the bar on every
  // freshly arrived card.
  const isMessageOffscreen = ({ index, target = 'turn' }) => {
    const found = locate({ index, target })
    if (!found) return false
    const view = found.list.getBoundingClientRect()
    const rect = found.destination.getBoundingClientRect()
    return rect.top >= view.bottom || rect.bottom <= view.top
  }
  watch([listRef, contentRef], () => {
    observer?.disconnect()
    const list = element(listRef)
    const content = element(contentRef)
    if (!list || !content) return
    trackInput(list)
    if (typeof ResizeObserver !== 'undefined') {
      observer = new ResizeObserver(() => { if (followLatest.value) scrollToBottom(); onViewportChange() })
      observer.observe(list)
      observer.observe(content)
    }
    if (followLatest.value) scrollToBottom()
  }, { flush: 'post' })
  onBeforeUnmount(() => { disposed = true; observer?.disconnect(); untrackInput() })
  return { followLatest, handleMessageScroll, scrollToBottom, navigateToMessage, isMessageOffscreen }
}
