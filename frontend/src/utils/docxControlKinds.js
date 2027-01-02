// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Ordinary content controls the engine writes as plain text ones (dev-board#2775).
//
// A control without a kind in its properties may hold anything, such as the page number that WPS puts into a footer. The
// engine writes <w:text/> into the properties of those around whole paragraphs, and such a control may hold text only:
// Word does not open the file when there is a field, a drawing or another control in it. The engine keeps the ids, so on
// save the mark goes from every control whose id had none in the opened file.
import { readZipEntryText, rewriteZipPart } from './docxAppProps.js'

const STORY = /^word\/(?:document|header\d*|footer\d*|footnotes|endnotes)\.xml$/
const PROPERTIES = /<w:sdtPr(?:\s[^>]*[^/>])?>[^]*?<\/w:sdtPr>/g, ID = /<w:id\s[^>]*?w:val="([^"]*)"/, TEXT = /<w:text(?:\s[^>]*)?\/>/, IS_TEXT = /<w:text[\s/>]/
const ANY = 'control of any kind: ', PLAIN = 'control of text: '

/** For the baseline of an opened file: the ids of the controls in a part, by whether they hold text only. */
export const controlKinds = xml => [...xml.matchAll(PROPERTIES)].flatMap(([properties]) => {
  const id = ID.exec(properties)?.[1]
  return id ? [(IS_TEXT.test(properties) ? PLAIN : ANY) + id] : []
})

/** An export (`names`: all its parts) without the marks that the opened file did not have, or the very same bytes. */
export async function ordinaryControls(source, names, baseline) {
  const ids = new Set([...baseline || []].filter(n => n.startsWith(ANY)).map(n => n.slice(ANY.length)).filter(id => !baseline.has(PLAIN + id)))
  if (!ids.size) return source
  try {
    let bytes = source instanceof Uint8Array ? source : new Uint8Array(source), changed = false
    for (const name of names) {
      if (!STORY.test(name)) continue
      const xml = await readZipEntryText(bytes, name)
      if (typeof xml !== 'string' || !xml.includes('<w:text')) continue
      const next = xml.replace(PROPERTIES, properties => ids.has(ID.exec(properties)?.[1]) ? properties.replace(TEXT, '') : properties)
      if (next === xml) continue
      bytes = await rewriteZipPart(bytes, name, () => next)
      changed = true
    }
    return changed ? bytes : source
  } catch (error) {
    console.warn('[docx-controls] not checked:', error)   // the backend looks at them too
    return source
  }
}
