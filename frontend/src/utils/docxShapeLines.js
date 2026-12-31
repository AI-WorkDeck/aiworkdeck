// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Lines of drawn shapes in a Word file, for utils/docxEngineShape.js. A line without a width is 0.75 pt in Word, but the
// engine takes it for 0 and writes that, which Word leaves out of a PDF: such lines get their width before opening.
// The leader of an old callout (VML) is given as x, y in 1/21600 of the box; the engine writes the same numbers into the
// new form, which wants y, x in 1/100000: they are turned into those in the export.
// Some groups come out with sizes no drawing can have, and Word may not open the file at all: see oversizedOf.

const ATTRIBUTES = '(?:"[^"]*"|\'[^\']*\'|[^>"\'])*'
const FALLBACK = '<mc:Fallback(?=[\\s>])[^]*?</mc:Fallback>|'
const SHAPE = 'line|rect|roundrect|shape|oval|polyline|arc|curve'
const attr = (tag, name) => { const m = tag.match(new RegExp('\\s' + name + '\\s*=\\s*(?:"([^"]*)"|\'([^\']*)\')')); return m ? m[1] ?? m[2] : undefined }
const off = value => value === 'f' || value === 'false'

/** The shape types of a part, by id. */
const typesOf = xml => new Map([...xml.matchAll(new RegExp('<v:shapetype\\s' + ATTRIBUTES + '>', 'g'))].map(([tag]) => [attr(tag, 'id'), tag]))
const typeOf = (types, tag) => types.get((attr(tag, 'type') || '').replace(/^#/, '')) || ''

/** The width a file gives to old shapes that name none; `kind`: w:shapeDefaults, or w:hdrShapeDefaults for headers and footers. */
export function usualWeight(settings, kind) {
  const defaults = settings?.match(new RegExp('<' + kind + '>[^]*?</' + kind + '>'))?.[0] || ''
  return attr(defaults.match(new RegExp('<v:stroke\\s' + ATTRIBUTES + '>'))?.[0] || '', 'weight') || '.75pt'
}

/** The part with the width written out for every line that is drawn without one. */
export function widenLines(xml, weight = '.75pt') {
  if (new RegExp('<v:(?:' + SHAPE + ')\\s').test(xml)) {
    const types = typesOf(xml)
    xml = xml.replace(new RegExp(FALLBACK + '<v:(' + SHAPE + ')(\\s' + ATTRIBUTES + '>)', 'g'), (tag, name, rest, at) => {
      if (!name) return tag
      const type = typeOf(types, tag), inside = tag.endsWith('/>') ? '' : xml.slice(at + tag.length).split('</v:' + name + '>', 1)[0].split('<w:txbxContent', 1)[0]
      const stroked = attr(tag, 'stroked') ?? attr(type, 'stroked')
      if (off(stroked) || (attr(tag, 'strokeweight') ?? attr(type, 'strokeweight')) !== undefined) return tag
      if (attr(tag, 'o:hr') || inside.includes('<v:imagedata') && attr(tag, 'stroked') === undefined || new RegExp('<v:stroke' + ATTRIBUTES + '\\sweight\\s*=').test(inside)) return tag
      return `<v:${name} strokeweight="${weight}"${rest}`
    })
  }
  if (!new RegExp('<a:ln(?:>|\\s(?!' + ATTRIBUTES + '\\bw\\s*=))').test(xml)) return xml
  // One that refers to a line of the theme has its width from there.
  return xml.replace(new RegExp(FALLBACK + '<(wps:wsp|wps:cxnSp|pic:pic)(?=[\\s>])[^]*?</\\1>', 'g'), (shape, name) => !name || /<a:lnRef\s[^>]*idx="0*[1-9]/.test(shape) ? shape
    : shape.replace(/<a:ln(?=[\s>])([^>]*)>(?=\s*<a:(?:solid|grad|patt)Fill[\s>])/, (tag, rest) => attr(tag, 'w') === undefined ? `<a:ln w="9525"${rest}>` : tag))
}

// The one kind of old callout the engine gives the new form without counting its numbers anew, and those it puts for the
// ones a file leaves out.
const CALLOUT = '180', USUAL = [-1800, 24500, -1800, 4000]
const POINTS = /(<a:prstGeom\s[^>]*prst="borderCallout1"[^>]*>\s*<a:avLst>)([^]*?)(<\/a:avLst>)/g
const valuesOf = list => [...list.matchAll(/<a:gd\s[^>]*fmla="val (-?\d+)"/g)].map(m => +m[1])

/** Adds the leaders of the part's old callouts to `leaders`: the numbers they are given in. */
export function leadersOf(xml, leaders = []) {
  if (!xml.includes('<v:shape')) return leaders
  const types = typesOf(xml)
  for (const [tag, name] of xml.matchAll(new RegExp(FALLBACK + '<v:(shape)\\s' + ATTRIBUTES + '>', 'g'))) {
    if (!name) continue
    const type = typeOf(types, tag), kind = attr(type, 'o:spt') || attr(tag, 'type')?.match(/^#_x0000_t(\d+)$/)?.[1] || ''
    if (kind !== CALLOUT) continue
    const own = (attr(tag, 'adj') || '').split(',')
    leaders.push(USUAL.map((value, i) => Number((own[i] || '').trim() || value)))
  }
  return leaders
}
/** The export with the leaders that still have those numbers as the new form counts them; a leader somebody moved has others. */
export function turnLeaders(xml, leaders) {
  return xml.replace(POINTS, (all, open, list, close) => {
    const values = valuesOf(list)
    if (values.length !== 4 || !leaders.some(leader => values.every((value, i) => value === leader[i]))) return all
    let i = 0
    return open + list.replace(/(fmla="val )-?\d+"/g, (gd, head) => { const value = values[i % 2 ? i - 1 : i + 1]; i++; return head + Math.round(value / 0.216) + '"' }) + close
  })
}

const LARGEST = 0x7fffffff, UNITS = { pt: 12700, in: 914400, cm: 360000, mm: 36000, px: 9525 }

/** The sizes of drawings, in either form, that are more than Word can take, as they are written. */
export function oversizedOf(xml) {
  const found = []
  if (/\d{10}/.test(xml)) {
    for (const [tag] of xml.matchAll(/<(?:wp:extent|a:ext|a:chExt)\s[^>]*>/g)) for (const [, value] of tag.matchAll(/\sc[xy]="(-?\d{10,})"/g)) if (Math.abs(value) >= LARGEST) found.push(value)
  }
  if (xml.includes('<v:')) {
    for (const [, value, unit] of xml.matchAll(/[";\s](?:width|height):\s*(-?\d{4,}(?:\.\d+)?)(pt|in|cm|mm|px)/g)) if (Math.abs(value) * UNITS[unit] >= LARGEST) found.push(value + unit)
  }
  return found
}
