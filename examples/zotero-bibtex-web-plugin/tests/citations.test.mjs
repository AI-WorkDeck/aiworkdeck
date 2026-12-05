// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Offline tests for web/citations.js: BibTeX and CSL-JSON parsing, search, formatting.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import vm from 'node:vm'

const root = join(dirname(fileURLToPath(import.meta.url)), '..')
const context = {}
vm.runInNewContext(readFileSync(join(root, 'web/citations.js'), 'utf8'), context)
const kit = context.CitationKit
const plain = (x) => JSON.parse(JSON.stringify(x))
const bib = kit.parseLibrary('refs/library.bib', readFileSync(join(root, 'tests/fixtures/library.bib'), 'utf8'))
const csl = kit.parseLibrary('zotero-export.JSON', readFileSync(join(root, 'tests/fixtures/library.csl.json'), 'utf8'))
const byId = (items, id) => items.find((x) => x.id === id)

test('BibTeX: entries, @string macros, month macros, # concatenation; @comment and malformed entries skipped', () => {
  assert.deepEqual(bib.map((x) => x.id).join('|').split('|'), ['warren1890privacy', 'mueller2021contracts', 'chen2020'])
  const warren = byId(bib, 'warren1890privacy')
  assert.equal(warren.container, 'Harvard Law Review')
  assert.equal(warren.year, '1890')
  assert.equal(warren.pages, '193–220')
  assert.equal(byId(bib, 'chen2020').title, 'Smart Contracts and Evidence')
})

test('BibTeX names: "Last, First", "First von Last", braced corporate names and LaTeX accents', () => {
  assert.deepEqual(plain(byId(bib, 'mueller2021contracts').authors), [
    { family: 'Müller', given: 'Jörg' },
    { family: 'van Beethoven', given: 'Ludwig' },
    { literal: 'Example Law Institute' }
  ])
  assert.equal(byId(bib, 'mueller2021contracts').title, 'Contract Drafting in Practice')
})

test('CSL-JSON: Zotero export fields, literal authors, raw dates; file extension picks the parser', () => {
  assert.equal(csl.length, 2)
  const a = csl[0]
  assert.equal(a.type, 'article')
  assert.equal(a.year, '2019')
  assert.equal(a.container, 'Example Law Journal')
  assert.deepEqual(plain(a.authors[1]), { family: 'Smith', given: 'Jean-Paul' })
  assert.deepEqual(plain(csl[1].authors), [{ literal: 'Example Commission' }])
  assert.equal(csl[1].year, '2022')
  assert.throws(() => kit.parseLibrary('broken.json', '{not json'))
})

test('search: plain terms match author, title or exact year; all terms must match', () => {
  const all = bib.concat(csl)
  assert.deepEqual(kit.search(all, 'brandeis').map((x) => x.id).join('|').split('|'), ['warren1890privacy'])
  assert.deepEqual(kit.search(all, 'contract').map((x) => x.id).join('|').split('|'), ['mueller2021contracts', 'chen2020', 'http://zotero.org/users/0/items/ABCD1234'])
  assert.deepEqual(kit.search(all, 'contract 2020').map((x) => x.id).join('|').split('|'), ['chen2020'])
  assert.deepEqual(kit.search(all, 'muller').map((x) => x.id).join('|').split('|'), ['mueller2021contracts'], 'accent-insensitive')
  assert.equal(kit.search(all, 'nobody').length, 0)
  assert.equal(kit.search(all, '').length, all.length)
})

test('search: author:/year:/title: prefixes restrict the field', () => {
  const all = bib.concat(csl)
  assert.deepEqual(kit.search(all, 'author:smith').map((x) => x.id).join('|').split('|'), ['http://zotero.org/users/0/items/ABCD1234'])
  assert.equal(kit.search(all, 'title:smith').length, 0)
  assert.deepEqual(kit.search(all, 'year:202').map((x) => x.id).join('|').split('|'), ['EXMPL555', 'mueller2021contracts', 'chen2020'])
  assert.deepEqual(kit.search(all, 'TITLE:privacy').map((x) => x.id).join('|').split('|'), ['warren1890privacy'])
})

test('format: in-text citations', () => {
  assert.equal(kit.format(byId(bib, 'chen2020'), 'intext'), '(Chen, 2020)')
  assert.equal(kit.format(byId(bib, 'warren1890privacy'), 'intext'), '(Warren & Brandeis, 1890)')
  assert.equal(kit.format(csl[0], 'intext'), '(Okafor et al., 2019)')
  assert.equal(kit.format(csl[1], 'intext'), '(Example Commission, 2022)')
})

test('format: APA references', () => {
  assert.equal(kit.format(byId(bib, 'warren1890privacy'), 'apa'),
    'Warren, S. D., & Brandeis, L. D. (1890). The Right to Privacy. Harvard Law Review, 4(5), 193–220. https://doi.org/10.2307/1321160')
  assert.equal(kit.format(csl[0], 'apa'),
    'Okafor, A. N., Smith, J.-P., & Tanaka, Y. (2019). Algorithmic Contracts. Example Law Journal, 12(2), 45-78. https://doi.org/10.0000/example.2019.12')
  assert.equal(kit.format(byId(bib, 'mueller2021contracts'), 'apa'),
    'Müller, J., van Beethoven, L., & Example Law Institute. (2021). Contract Drafting in Practice. Example Press.')
})

test('format: Chicago author-date references; unknown style falls back to in-text', () => {
  assert.equal(kit.format(byId(bib, 'warren1890privacy'), 'chicago'),
    'Warren, Samuel D., and Louis D. Brandeis. 1890. “The Right to Privacy.” Harvard Law Review 4 (5): 193–220. https://doi.org/10.2307/1321160')
  assert.equal(kit.format(byId(bib, 'chen2020'), 'chicago'),
    'Chen, Li. 2020. “Smart Contracts and Evidence.” Proceedings of the Example Conference on Law and Technology: 12–30. https://example.org/chen2020')
  assert.equal(kit.format(csl[1], 'chicago'), 'Example Commission. 2022. Annual Report on Digital Evidence. Example Commission.')
  assert.equal(kit.format(byId(bib, 'chen2020'), 'nope'), '(Chen, 2020)')
})
