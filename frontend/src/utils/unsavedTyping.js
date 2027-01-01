// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3196: is everything typed known to be in the file? The engine reports a change only after it has applied
// it, so an engine that stops on a key never reports that key. The page sees the key itself: count those.

const NO_TEXT = new Set(['ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown', 'Home', 'End', 'PageUp', 'PageDown', 'Escape', 'Shift',
  'Control', 'Alt', 'AltGraph', 'Meta', 'CapsLock', 'NumLock', 'ScrollLock', 'Fn', 'ContextMenu', 'Insert', 'PrintScreen', 'Pause'])
const NO_TEXT_SHORTCUTS = new Set(['a', 'c', 'f', 'g', 's', 'p', 'o', 'n', 'w', 't', '0', '=', '-', '+'])

// false only for keys known to leave the text alone; anything unknown counts as typing.
export function keyMayChangeText(e) {
  if (e.isComposing || e.keyCode === 229) return true // the input method takes the key
  if (NO_TEXT.has(e.key) || /^F\d+$/.test(e.key)) return false
  // Ctrl+Alt is AltGr: it types characters
  return !((e.ctrlKey || e.metaKey) && !e.altKey && NO_TEXT_SHORTCUTS.has(String(e.key).toLowerCase()))
}

/** One key, one character in the text. */
export const isCharacterKey = (e) => !e.isComposing && e.keyCode !== 229 && !e.ctrlKey && !e.metaKey && Array.from(String(e.key || '')).length === 1

// typed: keys so far. confirmed: how many of them are known to be in the file, or known to have changed nothing.
export function createTypingLedger() {
  let typed = 0, confirmed = 0
  let others = [] // the keys not confirmed yet that were not one character each: Enter, Backspace, an input method's text
  const confirm = (seq) => { confirmed = Math.max(confirmed, seq); others = others.filter(n => n > confirmed) }
  return { typed: (character) => { typed++; if (!character) others.push(typed) }, seq: () => typed, confirm, unsure: () => typed > confirmed,
    /** How many characters typed after number seq are not confirmed; -1: there are some, and they cannot be counted. */
    missingAfter(seq) {
      const from = Math.max(seq, confirmed)
      return others.some(n => n > from) ? -1 : typed - from
    } }
}
