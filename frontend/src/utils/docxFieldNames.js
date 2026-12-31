// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// The names whose numbers Writer counts wrong, given all SEQ codes of a file: it knows nothing of \s, of the bookmark
// after a name, of \h or of other formats, and takes two spellings of a name for two names. An update leaves them alone.
const COUNTED = /^\s*[Ss][Ee][Qq]\s+(?:"[^"]*"|[^\s\\"]+)(?:\s*\\(?:r\s*\d+|[nc]|\*(?:\s*(?:MERGEFORMAT(?![\s\S]*\\\*)|ARABIC|Arabic|arabic)|\s+(?:ROMAN|roman|ALPHABETIC|alphabetic)))(?![^\s\\]))*\s*$/
export function uncountedNames(codes) {
  const spellings = new Map(), names = new Set()
  for (const code of codes) {
    const written = (code.match(/^\s*SEQ\s+([^\\]*)/i)?.[1] || '').trim(), name = written.replaceAll('"', '').trim().toLowerCase()
    if (!name) continue
    if (!COUNTED.test(code) || (spellings.get(name) ?? written) !== written) names.add(name)
    spellings.set(name, written)
  }
  return [...names]
}
