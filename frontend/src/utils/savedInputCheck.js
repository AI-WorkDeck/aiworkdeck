// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// #2657: after an export the engine says what the place typed into last holds (export_document `verify`: the slide's
// shape texts, or a cell's value). This looks for it in the exported bytes, so a save is never reported done while the
// latest input is missing from what was written. Fails open (true) only when the bytes cannot be read at all.
import { readZipEntryText } from './docxAppProps.js'

function decodeXml(s) {
  return s.replace(/&(lt|gt|amp|quot|apos|#\d+|#x[0-9a-f]+);/gi, (m, e) => {
    const k = e.toLowerCase()
    if (k === 'lt') return '<'
    if (k === 'gt') return '>'
    if (k === 'amp') return '&'
    if (k === 'quot') return '"'
    if (k === 'apos') return "'"
    const n = k[1] === 'x' ? parseInt(k.slice(2), 16) : parseInt(k.slice(1), 10)
    return Number.isFinite(n) ? String.fromCodePoint(n) : m
  })
}
const squash = (s) => String(s).replace(/\s+/g, '')
// Slide numbers, dates and other field text read differently in the model ("3") and the file ("‹#›"): only text with
// a letter or ideograph in it is looked for.
const hasWords = (s) => /[\p{L}]/u.test(s)

function rawRuns(xml, tag) {
  const out = []
  const re = new RegExp('<' + tag + '(?:\\s[^>]*)?>([\\s\\S]*?)</' + tag + '>', 'g')
  let m
  while ((m = re.exec(xml))) out.push(m[1])
  return out
}
const textRuns = (xml, tag) => rawRuns(xml, tag).map(decodeXml)

/** @returns {Promise<boolean|null>} true: found; false: missing; null: nothing to check or the bytes are unreadable */
export async function exportHasLatestInput(bytes, verify) {
  if (!verify || !bytes) return null
  if (verify.kind === 'impress') {
    const xml = await readZipEntryText(bytes, 'ppt/slides/slide' + (verify.slide + 1) + '.xml')
    if (xml == null) return null
    const inFile = squash(textRuns(xml, 'a:t').join(''))
    const wanted = (verify.texts || []).map(squash).filter(hasWords)
    if (!wanted.length) return null
    return wanted.every((t) => inFile.includes(t))
  }
  if (verify.kind === 'calc') {
    const xml = await readZipEntryText(bytes, 'xl/worksheets/sheet' + (verify.sheet + 1) + '.xml')
    if (xml == null) return null
    const m = new RegExp('<c\\s[^>]*\\br="' + verify.cell + '"[^>]*?(/>|>([\\s\\S]*?)</c>)').exec(xml)
    const head = m ? m[0].slice(0, m[0].indexOf('>') + 1) : ''
    const body = m && m[2] ? m[2] : ''
    const type = (/\bt="([^"]*)"/.exec(head) || [])[1] || 'n'
    const v = (/<v>([\s\S]*?)<\/v>/.exec(body) || [])[1]
    if (typeof verify.value === 'number') {
      if (v == null || (type !== 'n' && type !== 'b')) return false
      return Math.abs(Number(v) - verify.value) <= 1e-9 * Math.max(1, Math.abs(verify.value))
    }
    if (typeof verify.text === 'string') {
      let got = null
      if (type === 's' && v != null) {
        const shared = await readZipEntryText(bytes, 'xl/sharedStrings.xml')
        if (shared == null) return null
        const si = rawRuns(shared, 'si')[Number(v)]
        got = si == null ? null : textRuns(si, 't').join('')
      } else if (type === 'inlineStr') got = textRuns(body, 't').join('')
      else if (type === 'str' && v != null) got = decodeXml(v)
      return got != null && squash(got) === squash(verify.text)
    }
  }
  return null
}
