// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Scoring for continue-eval.mjs (X39 / QA N11), split out so it can be unit-tested without network.
import { trimRestart, cutTail as seamCutLine } from '../../frontend/src/utils/continueSeam.js'

// A run is invalid when more than this share of drafts got an empty reply (dev-board#2295: a provider that
// thinks by default can spend all of max_tokens on reasoning and return content "").
export const MAX_EMPTY_RATE = 0.2
// dev-board#2439 (lead decision 12-16): the nightly scores 36 drafts (--repeat 3) against 15 % after seam trim. 12 drafts at
// < 10 % allowed a single duplicate and failed about a quarter of nights by chance at the model's ~8 % real rate.
export const PASS_RATE = 0.15

const lastLine = (t) => t.split('\n').map((l) => l.trim()).filter(Boolean).at(-1) || ''
const sentences = (t) => t.split(/(?<=[。！？；\n.!?;])/).map((s) => s.replace(/\s+/g, '')).filter((s) => s.length >= 8)
const norm = (s) => s.replace(/[\s，。、；：！？,.;:!?「」“”"'《》（）()\-—*#]/g, '')

// X39 nightly (12-13 / 12-16 / paid run 12-16, case 1): a lawyer's letter names 「承办律师：[律师姓名]」 in its header
// and again in its closing signature. Only such a standalone fill-in field (a short label, a colon, then only the
// blank) is skipped; a sentence with a blank inside it (「乙方应在[付款期限]内支付…」) is content and still counts (#2364 review).
const BLANK = String.raw`(?:\[[^\]\n]{1,24}\]|＿{2,}|_{3,})`
const SIGNATURE_FIELD = new RegExp(String.raw`^[^\s\[\]＿_：:，。；,.;]{1,10}[：:]${BLANK}[。；;]?$`)
const isSignatureField = (s) => SIGNATURE_FIELD.test(s.replace(/[*#]/g, ''))

// a continuation counts as a duplicate if it repeats a sentence of the draft, restarts the answer,
// or (QA N11) opens with the cut line again ("3. 设定严格的…" after "2. 设定严格的")
export function dupOf(full, partial, cont) {
  const draftSet = new Set(sentences(partial).map(norm))
  const repeated = sentences(cont).filter((s) => !isSignatureField(s)).map(norm).filter((s) => s.length >= 8 && draftSet.has(s)).length
  const head = norm(full).slice(0, 20)
  const restarted = head.length > 0 && norm(cont).startsWith(head)
  const bare = (l) => norm(l.replace(/^\s*(?:[-*]\s*|\d+[.、)]\s*)+/, ''))
  const cut = bare(lastLine(partial))
  const seamRestart = cut.length >= 4 && bare(cont.split('\n').find((l) => l.trim()) || '').startsWith(cut)
  return { repeated, restarted, seamRestart, dup: repeated > 0 || restarted || seamRestart }
}

// One draft. An empty draft or an empty continuation is an error row (the model said nothing), never a duplicate.
export function scoreDraft(full, partial, cont) {
  if (!full.trim() || !cont.trim()) return { error: !full.trim() ? 'empty draft' : 'empty continuation' }
  // what the user sees: the same seam trim as the app (frontend continueSeam.js = backend ContinuationSeam)
  return { raw: dupOf(full, partial, cont), shown: dupOf(full, partial, trimRestart(seamCutLine(partial), cont).text) }
}

// Rates are over scored rows only; too many error rows makes the run invalid instead of pass/fail.
export function summarize(rows) {
  const scored = rows.filter((r) => !r.error)
  const emptyRate = rows.length ? (rows.length - scored.length) / rows.length : 1
  const pct = (k) => (scored.length ? scored.filter((r) => r[k].dup).length / scored.length : 0)
  const raw = pct('raw'), shown = pct('shown')
  const verdict = emptyRate > MAX_EMPTY_RATE ? 'INVALID' : shown < PASS_RATE ? 'PASS' : 'FAIL'
  return { total: rows.length, scored: scored.length, emptyRate, raw, shown, verdict }
}
