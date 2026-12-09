// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2115 (QA N19): in the Charts conversation the model narrated pipeline internals to the lawyer
// ("scope.txt", "verdicts.json", "check_classify", "fileId=69"). The prompt asks for plain words; this is the
// display-side guard for what still slips through, like humanizeToolNames for tool codes.
// Pure module (labels passed in) so node --test can run it.

const WORKING_FILE = /\b(?:verdicts|parts|skeleton|items|scope|scope_sids|trace|state|capacity)\.(?:json|txt)\b/g
const CHECK_CODE = /\bcheck_[a-z][a-z0-9_]*\b/g
const FILE_ID = /\s*[（(]?\s*\b(?:file|folder)_?id\s*[=:：]\s*\d+\s*[)）]?/gi
// B5-2132: '(folder 152)' in the delivery note
const FOLDER_REF = /\s*[（(]\s*(?:folder|文件夹|資料夾)\s*#?\d+\s*[)）]/gi
// dev-board#2152: '奇川风 (Qichuan) mode' in an English delivery note. A style name with an optional Latin gloss in
// brackets and, before a Latin label, a trailing 'mode'/'style' (the label already says it).
const MODE_NAMES = { qichuan: /奇川[风風流]/, guizang: /[歸归][藏葬][风風流]/, lineArt: /白描/ }
// dev-board#2152: translated hints kept the word ('or report "全部" for all') and the option read 全部.
// Display only: a picked option still sends 全部, which the tools read as "all".
const ALL_QUOTED = /[「『“"]全部[」』”"]/g
const ALL_AFTER_VERB = /(\b(?:report|reply|type|say|answer|enter)\s+)全部/gi
const modePattern = re => new RegExp(re.source + String.raw`(?:\s*[（(]\s*[A-Za-z][A-Za-z\s-]*[)）])?(\s+(?:mode|style)\b)?`, 'gi')

/**
 * @param {string} text
 * @param {{ workingFile: string, check: string, all?: string, modes?: { qichuan: string, guizang: string, lineArt: string } }} labels
 *   localized "working notes" / "an automatic check", the reply for 全部 outside Chinese UIs, and the UI-language style names
 */
export function humanizeChartsInternals(text, labels) {
  if (!text) return text
  let out = String(text)
  for (const [key, re] of Object.entries(labels.modes ? MODE_NAMES : {})) {
    const label = labels.modes[key]
    const latin = /^[\x20-\x7e]+$/.test(label)
    out = out.replace(modePattern(re), (m, trailing) => label + (trailing && !latin ? trailing : ''))
  }
  if (labels.all) {
    if (out.trim() === '全部') return labels.all.charAt(0).toUpperCase() + labels.all.slice(1)
    out = out.replace(ALL_QUOTED, `"${labels.all}"`).replace(ALL_AFTER_VERB, `$1"${labels.all}"`)
  }
  return out
    .replace(WORKING_FILE, labels.workingFile)
    .replace(CHECK_CODE, labels.check)
    .replace(FILE_ID, '')
    .replace(FOLDER_REF, '')
}
