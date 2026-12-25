// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Writes XML so that any text is safe: each value is encoded for the place it goes into (attribute, text or comment).
// No package is used, because the brand checks run the build scripts without npm install.

const ENTITIES = { lt: '<', gt: '>', amp: '&', quot: '"', apos: "'" }
const decode = (text) => text.replace(/&(?:#x([0-9a-f]+)|#(\d+)|(\w+));/gi, (all, hex, dec, name) => {
  if (hex || dec) return String.fromCodePoint(parseInt(hex || dec, hex ? 16 : 10))
  if (!(name in ENTITIES)) throw new Error(`unknown XML entity ${all}`)
  return ENTITIES[name]
})

function allowed(text) {
  const bad = /[^\t\n\r\u0020-\uD7FF\uE000-\uFFFD\u{10000}-\u{10FFFF}]/u.exec(text)
  if (bad) throw new Error(`XML cannot hold the character U+${bad[0].codePointAt(0).toString(16).padStart(4, '0')} in ${JSON.stringify(text)}`)
  return text
}
const encodeText = (text) => allowed(text).replace(/[&<>\r]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '\r': '&#13;' })[c])
const encodeAttribute = (text) => encodeText(text).replace(/["'\t\n]/g, (c) => ({ '"': '&quot;', "'": '&#39;', '\t': '&#9;', '\n': '&#10;' })[c])
/** A comment has no encoding: two hyphens in a row, or one at the end, are not allowed in it. */
const encodeComment = (text) => allowed(text).replace(/-(?=-)/g, '- ').replace(/-$/, '- ')

const NODE = /<\?[\s\S]*?\?>|<([\w:.-]+)((?:\s+[\w:.-]+\s*=\s*(?:"[^"<]*"|'[^'<]*'))*)\s*\/?>|<\/[\w:.-]+\s*>|([^<]+)/y

/**
 * A copy of an XML document with other values. change(value, { element, attributes }) gets every attribute value, text and
 * comment as plain text and returns the new plain text. What it does not change stays byte for byte.
 */
export function rewriteXml(xml, change) {
  let out = ''
  let element = ''
  let attributes = {}
  NODE.lastIndex = 0
  while (NODE.lastIndex < xml.length) {
    const at = NODE.lastIndex
    if (xml.startsWith('<!--', at)) {
      const end = xml.indexOf('-->', at + 4)
      if (end < 0) throw new Error(`comment without an end: ${JSON.stringify(xml.slice(at, at + 60))}`)
      const comment = xml.slice(at + 4, end)
      const value = change(comment, { element: '#comment', attributes: {} })
      out += `<!--${value === comment ? comment : encodeComment(value)}-->`
      NODE.lastIndex = end + 3
      continue
    }
    const node = NODE.exec(xml)
    if (!node) throw new Error(`not XML from here on: ${JSON.stringify(xml.slice(at, at + 60))}`)
    const [all, name, list, text] = node
    if (name) {
      element = name
      attributes = Object.fromEntries(Array.from(list.matchAll(/([\w:.-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')/g), (m) => [m[1], decode(m[2] ?? m[3])]))
      const changed = list.replace(/([\w:.-]+\s*=\s*)("[^"]*"|'[^']*')/g, (one, start, quoted) => {
        const value = decode(quoted.slice(1, -1))
        const next = change(value, { element, attributes })
        return next === value ? one : `${start}"${encodeAttribute(next)}"`
      })
      out += all.replace(list, () => changed)
    } else if (text !== undefined) {
      const value = decode(text)
      const next = change(value, { element, attributes })
      out += next === value ? text : encodeText(next)
    } else out += all
  }
  return out
}

/** One element; a child that is a string is text, one from element() is markup. */
export function element(name, attributes = {}, ...children) {
  const list = Object.entries(attributes).map(([key, value]) => ` ${key}="${encodeAttribute(String(value))}"`).join('')
  const inside = children.map((child) => (child instanceof Markup ? child.xml : encodeText(String(child)))).join('')
  return new Markup(children.length ? `<${name}${list}>${inside}</${name}>` : `<${name}${list}/>`)
}
class Markup {
  constructor(xml) { this.xml = xml }
  toString() { return this.xml }
}
