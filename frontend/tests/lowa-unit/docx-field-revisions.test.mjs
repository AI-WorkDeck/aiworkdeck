// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { holdFieldText, releaseFieldText } from '../../src/utils/docxFieldText.js'
import { joinRevisions } from '../../src/utils/docxFieldRevisions.js'
import { countFields } from '../../src/utils/docxFieldCode.js'

const PART = 'word/document.xml', W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
const run = x => `<w:r><w:rPr><w:b/></w:rPr>${x}</w:r>`, mark = kind => run(`<w:fldChar w:fldCharType="${kind}"/>`)
const esc = x => x.replaceAll('"', '&quot;')
const tag = (kind, id, who = '甲') => `<w:${kind} w:id="${id}" w:author="${who}" w:date="2026-12-31T08:00:00Z">`
const wrap = body => `<w:document xmlns:w="${W}"><w:body><w:p>${body}</w:p><w:sectPr/></w:body></w:document>`
/** The runs of IF { PAGE } = 1 "" "第{ PAGE }页", inside a deletion or not. */
const condition = (shown, deleted) => {
  const code = x => run(`<w:${deleted ? 'delInstrText' : 'instrText'} xml:space="preserve">${esc(x)}</w:${deleted ? 'delInstrText' : 'instrText'}>`)
  const text = x => run(`<w:${deleted ? 'delText' : 't'} xml:space="preserve">${x}</w:${deleted ? 'delText' : 't'}>`)
  const page = [mark('begin'), code(' PAGE '), mark('separate'), code('2'), mark('end')]
  return [mark('begin'), code(' IF '), ...page, code(' = 1 "" "第'), ...page, code('页" '), ...(shown ? [mark('separate'), text(shown)] : []), mark('end')]
}
const text = x => run(`<w:t>${x}</w:t>`)
const codes = xml => [...xml.matchAll(/<w:(?:instrText|delInstrText)[^>]*>([^<]*)</g)].map(m => m[1])
const held = xml => holdFieldText(xml, PART)

for (const shown of ['第2页', '']) {
  for (const kind of ['del', 'ins']) {
    const runs = condition(shown, kind === 'del'), whole = wrap(text('前') + tag(kind, 1) + runs.join('') + `</w:${kind}>` + text('后'))
    test(`a condition ${shown ? 'with' : 'without'} a result in <w:${kind}> run by run is opened and saved as in one`, () => {
      const pieces = wrap(text('前') + runs.map((one, i) => tag(kind, i + 1) + one + `</w:${kind}>`).join('') + text('后'))
      assert.deepEqual(codes(held(whole)).length, 1)
      assert.equal(held(pieces), held(whole))
      assert.equal(releaseFieldText(held(pieces)), whole)
    })
    test(`the code of a condition ${shown ? 'with' : 'without'} a result goes back into its <w:${kind}>, where the engine has put it outside`, () => {
      const open = held(whole)
      // The engine keeps the revision on the words alone.
      const engine = open.replace(tag(kind, 1), '').replace(`</w:${kind}>`, '').replace(/<w:r>(?:(?!<\/w:r>).)*<w:(?:t|delText)[ >](?:(?!<\/w:r>).)*<\/w:r>/g, one => /前|后/.test(one) ? one : tag(kind, 1) + one + `</w:${kind}>`)
        .replaceAll('delInstrText', 'instrText')
      assert.notEqual(engine, open)
      assert.equal(releaseFieldText(engine), whole)
      // Accepted or rejected so that it stays: no revision comes back. So that it goes: no code is left.
      const stays = engine.replace(/<\/?w:(?:ins|del)(?=[\s>])[^>]*>/g, '').replaceAll('delText', 't')
      assert.doesNotMatch(releaseFieldText(stays), /<w:(?:ins|del)\s/)
      assert.equal(codes(releaseFieldText(stays)).length, condition(shown).join('').split('<w:instrText').length - 1)
      const gone = engine.replace(/<w:(ins|del)\s[^>]*>.*?<\/w:\1>/g, '')
      assert.deepEqual(codes(releaseFieldText(gone)), [])
    })
  }
  test(`a condition ${shown ? 'with' : 'without'} a result deleted in the editor is written in one deletion, and opens again`, () => {
    const open = held(wrap(text('前') + condition(shown).join('') + text('后')))
    // As the engine writes it: the code in the deletion, the separator and the end behind it, an empty deletion between.
    const engine = open.replace(/<w:r>(?:(?!<\/w:r>).)*"begin".*"end"\/><\/w:r>/, all => {
      const [begin, code, ...rest] = all.replace('</w:instrText><w:fldChar', '</w:instrText></w:r><w:r><w:fldChar').match(/<w:r>.*?<\/w:r>/g)
      return tag('del', 1) + begin + code.replaceAll('instrText', 'delInstrText') + '<w:r/></w:del>' + tag('del', 2) + '<w:r><w:rPr/></w:r></w:del>'
        + (rest.length > 1 ? rest : [mark('separate'), ...rest]).map(one => /<w:t[ >]/.test(one) ? tag('del', 3) + one.replace(/(<\/?w:)t(?=[ >])/g, '$1delText') + '</w:del>' : one).join('')
    })
    let saved = releaseFieldText(engine)
    for (let i = 0; i < 3; i++) {
      assert.equal(saved.match(/<w:del\s/g).length, 1, saved)
      assert.match(saved, /前<\/w:t><\/w:r><w:del\s(?:(?!<\/w:del>).)*"begin"(?:(?!<\/w:del>).)*<\/w:del><w:r><w:rPr><w:b\/><\/w:rPr><w:t>后/)
      assert.doesNotMatch(saved, /<w:instrText|<w:r\/>/)
      assert.deepEqual(countFields(saved), { 'IF(PAGE,PAGE)': 1 })
      assert.equal(codes(held(saved)).length, 1)
      saved = releaseFieldText(held(saved))
    }
  })
}
test('of a condition that is only partly deleted, or by two people, nothing is joined', () => {
  const runs = condition('第2页', true), all = () => true
  for (const body of [
    condition('').slice(0, -1).join('') + mark('separate') + tag('del', 1) + run('<w:delText>第</w:delText>') + '</w:del>' + text('2页') + mark('end'),
    runs.map((one, i) => tag('del', i, i % 2 ? '甲' : '乙') + one + '</w:del>').join(''),
    tag('del', 1) + runs.slice(0, 3).join('') + '</w:del><w:hyperlink w:anchor="a">' + tag('del', 2) + runs.slice(3).join('') + '</w:del></w:hyperlink>',
  ]) assert.equal(joinRevisions(wrap(body), all), wrap(body))
})
for (const shown of ['第2页', '']) test(`added by one and deleted by another, a condition ${shown ? 'with' : 'without'} a result keeps both`, () => {
  const runs = condition(shown, true), open = tag('ins', 1) + tag('del', 2, '乙'), close = '</w:del></w:ins>'
  const whole = wrap(open + runs.join('') + close)
  assert.equal(joinRevisions(wrap(runs.map(one => open + one + close).join('')), () => true), whole)
  assert.equal(releaseFieldText(held(whole)), whole)
  assert.equal(codes(held(whole)).length, 1)
  // The engine keeps both on the words alone.
  const engine = held(whole).replace(open, '').replace(close, '').replace(/<w:r>(?:(?!<\/w:r>).)*<w:delText[ >](?:(?!<\/w:r>).)*<\/w:r>/g, one => open + one + close).replaceAll('delInstrText', 'instrText')
  assert.equal(releaseFieldText(engine), whole)
})
for (const shown of ['第2页', '']) test(`inserted in the file and deleted by another in the editor, a condition ${shown ? 'with' : 'without'} a result has both`, () => {
  // As the engine writes it: the code is only deleted, the words are both, the separator and the end are neither.
  const engine = held(wrap(text('前') + tag('ins', 1) + condition(shown).join('') + '</w:ins>' + text('后'))).replace(tag('ins', 1), '').replace('</w:ins>', '').replace(/<w:r>(?:(?!<\/w:r>).)*"begin".*"end"\/><\/w:r>/, all => {
    const [begin, code, separate, words, end] = all.replace('</w:instrText><w:fldChar', '</w:instrText></w:r><w:r><w:fldChar').match(/<w:r>.*?<\/w:r>/g)
    return tag('del', 2, '乙') + begin + code.replaceAll('instrText', 'delInstrText') + '</w:del>' + separate + tag('ins', 1) + tag('del', 3, '乙') + words.replace(/(<\/?w:)t(?=[ >])/g, '$1delText') + '</w:del></w:ins>' + end
  })
  const saved = releaseFieldText(engine)
  assert.match(saved, /前<\/w:t><\/w:r><w:ins\s[^>]*"甲"[^>]*><w:del\s[^>]*"乙"[^>]*>(?:(?!<\/?w:(?:ins|del)[\s>]).)*"end"\/><\/w:r><\/w:del><\/w:ins><w:r>/)
  assert.deepEqual(countFields(saved), { 'IF(PAGE,PAGE)': 1 })
})
for (const kind of ['ins', 'del']) test(`next to a deleted condition, the paragraph mark and the table row in <w:${kind}> stay so`, () => {
  // The engine writes the first with two tags and nothing between, like what is left when a field is put together.
  const ends = `<w:p><w:pPr><w:rPr>${tag(kind, 8)}</w:${kind}><w:b/></w:rPr></w:pPr>${text('上半')}</w:p><w:tbl><w:tr><w:trPr>${tag(kind, 9)}</w:${kind}></w:trPr><w:tc><w:p/></w:tc></w:tr></w:tbl>`
  const add = xml => xml.replace('<w:sectPr/>', ends + '<w:sectPr/>'), runs = condition('第2页', true)
  const whole = add(wrap(tag('del', 1) + runs.join('') + '</w:del>'))
  assert.equal(joinRevisions(add(wrap(runs.map((one, i) => tag('del', i + 1) + one + '</w:del>').join(''))), () => true), whole)
  const engine = held(whole).replace(tag('del', 1), '').replace(/<\/w:del>(?=<\/w:p><w:p>)/, '').replace(/<w:r>(?:(?!<\/w:r>).)*<w:delText[ >](?:(?!<\/w:r>).)*<\/w:r>/g, one => tag('del', 1) + one + '</w:del>').replaceAll('delInstrText', 'instrText')
  assert.equal(releaseFieldText(engine), whole)
})
test('a file without revisions passes as the same text', () => {
  const xml = wrap(condition('第2页').join(''))
  assert.equal(joinRevisions(xml, () => assert.fail('not asked')), xml)
})
