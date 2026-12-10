// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The highest y at which content under `el` is still visible: every ancestor that clips
// (overflow other than visible) cuts it, and so does the viewport. The nearest clipping
// ancestor alone is not enough: a message partly scrolled out of the chat has its own
// overflow:hidden wrapper starting far above the scroller (QA 0.94.1, patrol 1202-1550).
export function visibleTop(el, styleOf = getComputedStyle) {
  let top = 0
  for (let node = el?.parentElement; node; node = node.parentElement) {
    const { overflowY } = styleOf(node)
    if (overflowY && overflowY !== 'visible') top = Math.max(top, node.getBoundingClientRect().top)
  }
  return top
}

// Where a floating menu goes, in viewport (position: fixed) coordinates. It opens above its trigger
// when that fits under `bound` (visibleTop of the trigger), else below; it never runs past the window.
// Fixed, because an absolute menu is clipped by the answer's own overflow:hidden wrapper whichever
// way it opens: flipped down under a trigger at the top of the chat it showed a 12px sliver (QA #2140).
export function menuPosition({ trigger, left, height, bound, viewportHeight, gap = 2 }) {
  const above = trigger.top - gap - height
  const below = above < bound
  const top = below ? Math.min(trigger.bottom + gap, viewportHeight - height - 4) : above
  return { top: Math.max(0, top), left, below }
}
