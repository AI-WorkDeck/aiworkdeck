// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The worker's officeFileExtension and IMPORT_FILTERS are checked against this policy.
export function isOfficeSaveSupported(name, fileType) {
  if (/\.(docx?|xlsx?|pptx?|rtf|txt|odt|ods|odp)$/i.test(String(name || ''))) return true
  const ext = ((String(name || '').match(/\.([A-Za-z0-9]+)$/) || [])[1] || '').toLowerCase()
  const stored = String(fileType || '').toLowerCase()
  const office = /^(wps|wpt|docx?|dotx?|docm|dotm|rtf|odt|et|ett|ets|xlsx?|xltx?|xlsm|xltm|xlsb|csv|pptx?|pptm|potx?|potm|ppsx?|ppsm|odp|ods|txt)$/
  const resolved = !office.test(ext) && /^(docx?|xlsx?|pptx?|rtf|txt|odt|ods|odp)$/.test(stored) ? stored : ext || stored || 'docx'
  return /^(docx?|xlsx?|pptx?|rtf|txt|odt|ods|odp)$/.test(resolved)
}
