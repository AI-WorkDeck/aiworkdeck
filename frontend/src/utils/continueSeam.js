// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// QA N11: Continue after a dropped stream sometimes re-opens the cut-off line as a new item
// ("4. **加入买方单方" then "4. **加入买方单方解除权与终止条款**"). Prompting does not fix it, so the
// seam is trimmed: if the continuation's first line restarts the cut line (same text once
// numbering and markup are stripped), the duplicated part is dropped. Nothing else is touched.
// Same rule in Java: ContinuationSeam (backend); shared cases in
// backend/src/test/resources/continue-seam-cases.json.
// Pure module (no uni / vue) so node --test can run it.

/** Shorter cut lines are too weak to call a restart. */
export const MIN_SEAM_KEY = 4

/** The line's text without tags, leading list markers, markdown emphasis or whitespace. */
export function seamKey(line) {
  // Strip tags until none are left (a nested '<<x>y>' needs two passes).
  let s = String(line || ''), prev
  do { prev = s; s = s.replace(/<[^<>\n]*>/g, '') } while (s !== prev)
  return s
    .replace(/^\s*(?:(?:[-*+>#]+|\d+[.、)]|[（(]\d+[)）])\s*)+/, '')
    // Stray < > left after tag removal are dropped too: this is a comparison key, never shown.
    .replace(/[*_`~\s<>]/g, '')
}

/** Last non-blank line of the visible answer (process blocks and tool output removed). */
export function cutLine(text) {
  const visible = String(text || '')
    .replace(/<process\b[\s\S]*?(?:<\/process>|$)/g, '\n')
    .replace(/<tool_output\b[\s\S]*?(?:<\/tool_output>|$)/g, '\n')
  const lines = visible.split('\n').map((l) => l.trim()).filter(Boolean)
  return lines.length ? lines[lines.length - 1] : ''
}

/**
 * @param {string} cut   the line the answer stopped in
 * @param {string} cont  the continuation received so far
 * @param {boolean} [final=true]  false while streaming: an unfinished first line may still turn into a restart
 * @returns {{ pending: boolean, text: string }} pending = need more text to decide; text = what to append
 */
export function trimRestart(cut, cont, final = true) {
  const k = seamKey(cut)
  const s = String(cont || '')
  if (k.length < MIN_SEAM_KEY) return { pending: false, text: s }
  const lead = s.replace(/^\s+/, '')
  if (lead.startsWith('<')) return { pending: false, text: s }
  const nl = lead.indexOf('\n')
  const first = nl < 0 ? lead : lead.slice(0, nl)
  const fk = seamKey(first)
  if (fk.startsWith(k)) {
    for (let i = 1; i <= first.length; i++) {
      if (seamKey(first.slice(0, i)) === k) {
        // the cut line's own closing markup ("**") stays with the rest
        return { pending: false, text: lead.slice(i) }
      }
    }
  }
  // still streaming the first line: wait while it can still become a restart (incl. a half-written "4" before its ".")
  if (!final && nl < 0 && (k.startsWith(fk) || /^[\s\-*+>#\d.、)）(（]*$/.test(first))) return { pending: true, text: '' }
  return { pending: false, text: s }
}
