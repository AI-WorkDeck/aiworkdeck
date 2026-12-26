// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Synthetic documents shared by the LOWA and headless Writer save regressions.
import JSZip from 'jszip'
export const W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
const R = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships'
const P = 'http://schemas.openxmlformats.org/package/2006/'
const ns = `xmlns:w="${W}" xmlns:r="${R}"`
const run = text => `<w:r><w:t xml:space="preserve">${text}</w:t></w:r>`
const field = '<w:fldSimple w:instr=" PAGE ">' + run('5') + '</w:fldSimple>'
const note = '<w:r><w:footnoteReference w:id="1"/></w:r>'
const link = text => `<w:hyperlink r:id="linka">${text}</w:hyperlink>`
const revision = (text, kind, id) => `<w:${kind} w:id="${id}" w:author="Reviewer ${id % 3}" w:date="2026-12-20T01:02:03Z">${kind === 'del' ? run(text).replaceAll('w:t', 'w:delText') : run(text)}</w:${kind}>`

export async function makeDocx(body, extras = {}) {
  const z = new JSZip()
  z.file('[Content_Types].xml', `<Types xmlns="${P}content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/>` +
    [['document', 'document.main'], ['comments', 'comments'], ['footnotes', 'footnotes']].map(([n, t]) => `<Override PartName="/word/${n}.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.${t}+xml"/>`).join('') + '</Types>')
  z.file('_rels/.rels', `<Relationships xmlns="${P}relationships"><Relationship Id="d" Type="${R}/officeDocument" Target="word/document.xml"/></Relationships>`)
  z.file('word/_rels/document.xml.rels', `<Relationships xmlns="${P}relationships"><Relationship Id="linka" Type="${R}/hyperlink" Target="https://example.invalid/contract" TargetMode="External"/>` +
    ['comments', 'footnotes'].map(n => `<Relationship Id="${n}" Type="${R}/${n}" Target="${n}.xml"/>`).join('') + '</Relationships>')
  z.file('word/document.xml', `<w:document ${ns}><w:body>${body}<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:bottom="1440" w:left="1440" w:right="1440"/></w:sectPr></w:body></w:document>`)
  const notes = [...new Set([...body.matchAll(/<w:footnoteReference w:id="(\d+)"/g)].map(m => m[1]))]
  z.file('word/footnotes.xml', `<w:footnotes ${ns}><w:footnote w:id="-1" w:type="separator"><w:p><w:r><w:separator/></w:r></w:p></w:footnote><w:footnote w:id="0" w:type="continuationSeparator"><w:p><w:r><w:continuationSeparator/></w:r></w:p></w:footnote>` + notes.map(n => `<w:footnote w:id="${n}"><w:p>${run('Synthetic footnote 合成脚注 ' + n)}</w:p></w:footnote>`).join('') + '</w:footnotes>')
  z.file('word/comments.xml', `<w:comments ${ns}><w:comment w:id="1" w:author="Comment author" w:date="2026-12-19T09:10:11Z"><w:p>${run('Synthetic comment 合成批注')}</w:p></w:comment></w:comments>`)
  for (const [name, value] of Object.entries(extras)) z.file(name, value)
  return z.generateAsync({ type: 'nodebuffer', compression: 'DEFLATE' })
}

export async function targetedCases() {
  const cases = []
  for (const [kind, atom] of [['field', field], ['note', note]]) {
    for (const [position, text, at] of [['first', atom + run(' pages'), 3], ['middle', run('Page ') + atom + run(' pages'), 8], ['last', run('Page ') + atom, 7]]) {
      cases.push({ id: `${kind}-${position}`, bytes: await makeDocx(`<w:p>${run('The ')}${link(text)}${run(' ends.')}</w:p>`), edits: [{ at, cut: 3, text: '' }] })
    }
  }
  return cases
}

export async function randomCase(seed) {
  let state = seed >>> 0, id = 10
  const random = n => { state = (Math.imul(state, 1664525) + 1013904223) >>> 0; return state % n }
  const word = (n, alphabet) => Array.from({ length: n }, () => alphabet[random(alphabet.length)]).join('')
  const atom = () => {
    const text = word(1 + random(6), 'ABCDEFGHIJK'), k = random(9)
    if (k === 0) return field
    if (k === 1) return `<w:r><w:footnoteReference w:id="${id++}"/></w:r>`
    if (k === 2) return revision(text, 'del', id++)
    if (k === 3) return revision(text, 'ins', id++)
    if (k === 4) return `<w:bookmarkStart w:id="${id}" w:name="Mark${id}"/>${run(text)}<w:bookmarkEnd w:id="${id++}"/>`
    return run(text)
  }
  const paragraphs = Array.from({ length: 1 + random(3) }, (_, index) => {
    let inner = run(word(3 + random(5), 'abcdef '))
    for (let j = 0, count = 1 + random(3); j < count; j++) {
      inner += link(Array.from({ length: 1 + random(3) }, atom).join(''))
      inner += run(word(1 + random(4), 'xyz '))
    }
    if (!index && seed % 3 === 0) inner = '<w:commentRangeStart w:id="1"/>' + inner + '<w:commentRangeEnd w:id="1"/><w:r><w:commentReference w:id="1"/></w:r>'
    return `<w:p>${inner}${run(' end.')}</w:p>`
  }).join('')
  const edits = Array.from({ length: 2 + random(4) }, () => ({ at: random(30), cut: random(4), text: random(3) ? word(1 + random(2), '0123456789') : '' }))
  return { id: 'random-' + seed, bytes: await makeDocx(paragraphs), edits }
}

export async function contract(paragraphs) {
  return makeDocx(Array.from({ length: paragraphs }, (_, i) => `<w:p>${run(`Clause ${i + 1}. The parties shall confirm each delivery in writing. Payment is due thirty days after receipt of the invoice. This is synthetic test content. `)}</w:p>`).join(''))
}
