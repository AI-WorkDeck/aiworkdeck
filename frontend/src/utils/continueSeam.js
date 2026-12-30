// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// QA N11: Continue after a dropped stream sometimes re-opens the cut-off line as a new item
// ("4. **加入买方单方" then "4. **加入买方单方解除权与终止条款**"). Prompting does not fix it, so the
// seam is trimmed: if the continuation's first line restarts the cut line (same text once
// numbering and markup are stripped), the duplicated part is dropped. QA N20: the same when it
// restarts the cut line's item from an earlier line (each earlier line identical, exact restart
// only; see RESTART_LINES). Nothing else is touched.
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

/**
 * QA N20: a cut inside a list item's explanation line, and the model restarts the whole item
 * ("6. 付款方式与节点" + its explanation up to the cut). The seam looks this many visible lines back.
 */
export const RESTART_LINES = 4

function visibleLines(text) {
  const visible = String(text || '')
    .replace(/<process\b[\s\S]*?(?:<\/process>|$)/g, '\n')
    .replace(/<tool_output\b[\s\S]*?(?:<\/tool_output>|$)/g, '\n')
  return visible.split('\n').map((l) => l.trim()).filter(Boolean)
}

/** Last non-blank line of the visible answer (process blocks and tool output removed). */
export function cutLine(text) {
  const lines = visibleLines(text)
  return lines.length ? lines[lines.length - 1] : ''
}

/** The last RESTART_LINES visible lines, newline-joined; the last one is the cut line. */
export function cutTail(text) {
  return visibleLines(text).slice(-RESTART_LINES).join('\n')
}

/**
 * X39 nightly (12-13 / 12-16, case 1): an earlier line restated with a "continued" mark ("**三、法律后果（续）**" for
 * "**三、法律后果**") before the cut line restarts. Only a trailing mark is dropped; the rest must match exactly.
 */
const CONTINUED_MARK = /(?:[（(](?:续|續|接上|cont(?:inued)?\.?)[)）])$/i
// while streaming: the rest of a line that may still become a continued mark ("（", "（续", "(cont")
const CONTINUED_PREFIX = /^[（(](?:续|續|接|接上|c|co|con|cont|cont\.|conti|contin|continu|continue|continued)?[)）]?$/i
export function withoutContinued(key) {
  return String(key || '').replace(CONTINUED_MARK, '')
}

const PENDING = -2
const NO = -1
const MARKERS_ONLY = /^[\s\-*+>#\d.、)）(（]*$/

// X39: a short, standalone continuation acknowledgement can hide an exact restart.
// Keep it unless the following text proves the same restart as a bare continuation.
const PREAMBLE = /^(?:好的[，,]\s*我(?:们)?接着(?:上一条回答|上一段)(?:的末尾|被截断的内容)继续(?:撰写)?[。:：]|以下是接续上一条回答被截断处的内容[：:])$/
const PREAMBLE_STARTS = ['好的，', '好的,', '以下是接续']
const MAX_PREAMBLE = 80

/**
 * Does `lead` restart `lines` (earlier lines exactly, the last one = the cut line as a prefix)?
 * Returns the offset in `lead` just past the repeated cut text, PENDING while streaming and still possible, or NO.
 */
function restartEnd(lines, lead, final) {
  let pos = 0
  for (let j = 0; j < lines.length; j++) {
    const last = j === lines.length - 1
    while (j > 0 && pos < lead.length && /\s/.test(lead[pos])) pos++
    const nl = lead.indexOf('\n', pos)
    const line = nl < 0 ? lead.slice(pos) : lead.slice(pos, nl)
    const k = seamKey(lines[j])
    const fk = seamKey(line)
    if (last && fk.startsWith(k)) {
      for (let i = 1; i <= line.length; i++) {
        // the cut line's own closing markup ("**") stays with the rest
        if (seamKey(line.slice(0, i)) === k) return pos + i
      }
    }
    if (!last && nl >= 0 && (fk === k || withoutContinued(fk) === k)) { pos = nl + 1; continue }
    // still streaming this line: wait while it can still become the restart (incl. a half-written "4" before its ".")
    if (!final && nl < 0 && (k.startsWith(fk) || MARKERS_ONLY.test(line) || (!last && fk.startsWith(k) && CONTINUED_PREFIX.test(fk.slice(k.length))))) return PENDING
    return NO
  }
  return NO
}

/**
 * @param {string} cut   the line the answer stopped in, optionally preceded by earlier lines (cutTail)
 * @param {string} cont  the continuation received so far
 * @param {boolean} [final=true]  false while streaming: an unfinished first line may still turn into a restart
 * @returns {{ pending: boolean, text: string }} pending = need more text to decide; text = what to append
 */
export function trimRestart(cut, cont, final = true) {
  const s = String(cont || '')
  const lines = String(cut || '').split('\n').map((l) => l.trim()).filter(Boolean)
  const lead = s.replace(/^\s+/, '')
  if (!lines.length || lead.startsWith('<')) return { pending: false, text: s }
  const cutKey = seamKey(lines[lines.length - 1])
  let pending = false
  const leads = [lead]
  const nl = lead.indexOf('\n')
  if (nl >= 0 && nl <= MAX_PREAMBLE && PREAMBLE.test(lead.slice(0, nl).trim())) {
    leads.push(lead.slice(nl + 1).replace(/^\s+/, ''))
  } else if (!final && nl < 0 && lead.length <= MAX_PREAMBLE &&
    PREAMBLE_STARTS.some((start) => start.startsWith(lead) || lead.startsWith(start))) {
    pending = true
  }
  // m = 1: the cut line itself restarted (N11); m > 1: its item restarted from an earlier line (N20)
  for (const candidate of leads) {
    if (candidate.startsWith('<')) continue
    for (let m = 1; m <= lines.length; m++) {
      const tail = lines.slice(lines.length - m)
      if (seamKey(tail[0]).length < MIN_SEAM_KEY || !cutKey) continue
      const r = restartEnd(tail, candidate, final)
      if (r === PENDING) pending = true
      else if (r >= 0) return { pending: false, text: candidate.slice(r) }
    }
  }
  return pending ? { pending: true, text: '' } : { pending: false, text: s }
}
