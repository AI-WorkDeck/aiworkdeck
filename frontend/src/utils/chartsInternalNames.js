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

/**
 * @param {string} text
 * @param {{ workingFile: string, check: string }} labels  localized "working notes" / "an automatic check"
 */
export function humanizeChartsInternals(text, labels) {
  if (!text) return text
  return String(text)
    .replace(WORKING_FILE, labels.workingFile)
    .replace(CHECK_CODE, labels.check)
    .replace(FILE_ID, '')
    .replace(FOLDER_REF, '')
}
