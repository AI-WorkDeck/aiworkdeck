// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { ref, watch, nextTick, onBeforeUnmount } from 'vue'

// Observe rendered height, rather than traversing every historical token/tool result.
export function useChatReadingPosition(listRef, contentRef, onViewportChange = () => {}) {
  const followLatest = ref(true)
  let observer
  let disposed = false
  let lastTop = 0
  const element = ref => ref.value?.$el || ref.value
  const scrollToBottom = () => {
    followLatest.value = true
    nextTick(() => {
      if (disposed || !followLatest.value) return
      const list = element(listRef)
      if (list) {
        const maxScroll = Math.max(0, list.scrollHeight - list.clientHeight)
        list.scrollTop = maxScroll
        lastTop = list.scrollTop
      }
    })
  }
  // Add something below the last message without moving what is being read: do not follow this one growth.
  // Follow again only when it fits, so that the next answer is followed as before.
  const addWithoutMoving = (add) => {
    const following = followLatest.value
    followLatest.value = false
    add()
    nextTick(() => requestAnimationFrame(() => {
      const list = element(listRef)
      if (following && list && list.scrollHeight - list.clientHeight - list.scrollTop <= 1) followLatest.value = true
      onViewportChange()
    }))
  }
  const handleMessageScroll = () => {
    const list = element(listRef)
    if (!list) return
    const distance = list.scrollHeight - list.clientHeight - list.scrollTop
    // The bottom moving up (content got shorter, or the list got taller because the composer shrank
    // when the turn ended) makes the browser pull scrollTop down to the new bottom. That is not the
    // reader scrolling up: the old position is simply out of range now. Read as one, 「回到最新」 would
    // show while the view is already at the latest message (dev-board#2518).
    const clamped = distance <= 1 && list.scrollHeight - list.clientHeight < lastTop - 1
    if (list.scrollTop < lastTop - 1 && !clamped) followLatest.value = false
    else if (distance <= 48) followLatest.value = true
    lastTop = list.scrollTop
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
    if (typeof ResizeObserver !== 'undefined') {
      observer = new ResizeObserver(() => { if (followLatest.value) scrollToBottom(); onViewportChange() })
      observer.observe(list)
      observer.observe(content)
    }
    if (followLatest.value) scrollToBottom()
  }, { flush: 'post' })
  onBeforeUnmount(() => { disposed = true; observer?.disconnect() })
  return { followLatest, addWithoutMoving, handleMessageScroll, scrollToBottom, navigateToMessage, isMessageOffscreen }
}
