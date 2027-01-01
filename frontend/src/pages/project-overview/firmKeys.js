// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 「事务所」布局的快捷键：哪组键算哪件事、什么时候让给正在打字的地方。零 import，单测直接载入。
const MAC = typeof navigator !== 'undefined' && /Mac/.test(navigator.platform || '')
const LETTERS = { k: 'search', n: 'new', l: 'files' }
const TYPING = 'input, textarea, select, [contenteditable="true"], [contenteditable=""], [contenteditable="plaintext-only"]'

/** 按钮提示里跟在名字后面的那几个字 */
export const keyHint = (letter, mac = MAC) => (mac ? '⌘' : 'Ctrl+') + letter

/** 这一下是事务所的哪件事：search、new、files、up、down，都不是就是空 */
export function firmKeyOf(event, mac = MAC) {
  if (!(mac ? event.metaKey && !event.ctrlKey : event.ctrlKey && !event.metaKey) || event.altKey || event.isComposing) return ''
  if (event.shiftKey) return { ArrowUp: 'up', ArrowDown: 'down' }[event.key] || ''
  // 俄文、阿拉伯文等键盘按出来的不是拉丁字母，按键位认
  const letter = /^[a-z]$/i.test(event.key) ? event.key : String(event.code || '').replace(/^Key/, '')
  return LETTERS[letter.toLowerCase()] || ''
}

/**
 * 光标所在的地方自己要用这组键。
 * 右侧文件里打字时全归文件；弹窗开着时不动后面的页面；上一条、下一条在写了字的框里是选到开头、选到结尾。
 */
export function typingKeeps(key, target, { assistant = false } = {}) {
  if ([...document.querySelectorAll('[aria-modal="true"]')].some(box => box.getClientRects().length)) return true
  const field = target?.closest?.(TYPING)
  if (!field) return false
  // 助理页也开在文件那一栏里，它的输入框不算文件
  if (!assistant && field.closest('[data-column="files"]')) return true
  return (key === 'up' || key === 'down') && !!(field.value ?? field.textContent ?? '').trim()
}
