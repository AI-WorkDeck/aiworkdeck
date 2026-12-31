// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import assert from 'node:assert/strict'
import JSZip from 'jszip'

// Repairs may reorder existing runs/adjacent closes and add missing del closes.
// Every other lexical token (including author/time/kind, link attributes, field
// instructions/results, note/comment anchors and formatting) must be identical.
export async function assertRepairPreservesTokens(raw, saved) {
  const before = await JSZip.loadAsync(raw), after = await JSZip.loadAsync(saved)
  const linkRanges = xml => {
    const stack = [], ranges = []
    for (const match of xml.matchAll(/<w:hyperlink\b[^>]*>|<\/w:hyperlink>|<w:(?:t|delText|instrText|delInstrText)(?:\s[^>]*)?>[^<]*<\/w:[^>]+>|<w:(?:fldChar|footnoteReference|endnoteReference|commentReference)\b[^>]*>/g)) {
      const token = match[0]
      if (token.startsWith('<w:hyperlink')) stack.push(token)
      else if (token === '</w:hyperlink>') stack.pop()
      else ranges.push(JSON.stringify([token, stack]))
    }
    return ranges.sort()
  }
  const tokens = xml => (xml.match(/<[^>]*>|[^<]+/g) || []).filter(t => t !== '</w:del>').sort()
  assert.deepEqual(Object.keys(after.files).sort(), Object.keys(before.files).sort())
  for (const entry of Object.values(before.files)) {
    if (entry.dir) continue
    if (entry.name === 'word/document.xml') {
      const original = await entry.async('string'), repaired = await after.file(entry.name).async('string')
      assert.deepEqual(tokens(original), tokens(repaired))
      assert.deepEqual(linkRanges(original), linkRanges(repaired), 'repair must keep the hyperlink covering every text/field/note/comment token')
    }
    else assert.deepEqual(await after.file(entry.name).async('uint8array'), await entry.async('uint8array'))
  }
}
