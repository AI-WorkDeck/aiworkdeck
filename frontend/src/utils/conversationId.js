// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Client-minted conversation ids (dev-board#2095). conv-<ms> collided when two
// conversations started in the same millisecond (two lawyers on a shared case
// server, or two windows) and mixed their history. Keep the conv- prefix; old
// conv-<ms> ids stay valid because nothing parses the part after it.
export function newConversationId() {
  const c = globalThis.crypto
  if (c && typeof c.randomUUID === 'function') return 'conv-' + c.randomUUID()
  // No randomUUID (older webviews / mini-program runtimes): time plus 64 random bits.
  let random = ''
  if (c && typeof c.getRandomValues === 'function') {
    random = Array.from(c.getRandomValues(new Uint8Array(8)), b => b.toString(16).padStart(2, '0')).join('')
  } else {
    random = Math.random().toString(36).slice(2, 10) + Math.random().toString(36).slice(2, 10)
  }
  return `conv-${Date.now()}-${random}`
}
