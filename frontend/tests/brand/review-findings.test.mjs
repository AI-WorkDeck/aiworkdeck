// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'

const REPO = fileURLToPath(new URL('../../../', import.meta.url))
const read = (rel) => readFileSync(REPO + rel, 'utf8')
/** Evaluates an expression with the frontend modules built for a brand ('' = the default brand). */
const inBrand = (brand, code) => {
  const out = spawnSync(process.execPath, ['--no-warnings', '--input-type=module', '-e', `${code}`], { cwd: REPO, encoding: 'utf8', env: { ...process.env, AWD_BRAND_DIR: brand ? REPO + brand : '' } })
  assert.equal(out.status, 0, out.stderr)
  return JSON.parse(out.stdout)
}
const BRANDS = ['', 'brand/fixtures/acme', 'brand/fixtures/onesite']

test('AI changes are recognised in documents of an older version and of another brand; people are not (review 1)', () => {
  for (const brand of BRANDS) {
    const kinds = inBrand(brand, `
      import { AI_AUTHOR, authorKind } from './frontend/src/utils/reviewGrouping.js'
      const k = (author, listed) => authorKind(author, '陆知微', listed)
      console.log(JSON.stringify([k(AI_AUTHOR), k('AI WorkDeck'), k('Acme AI', ['Acme AI']), k('独站 AI', ['Acme AI', '独站 AI']), k('Codex · MCP'), k('陆知微'), k('王律师', ['Acme AI']), k('Acme Person', ['Acme AI']), k('')]))`)
    assert.deepEqual(kinds, ['ai', 'ai', 'ai', 'ai', 'ai', 'me', 'other', 'other', 'other'], brand)
  }
  const card = inBrand('brand/fixtures/acme', `
    import { revisionHoverCard } from './frontend/src/composables/zetaOfficeReviewHover.js'
    const labels = { meName: '{name} (me)', unknown: '?', other: 'o' }
    const c = (author, self, listed) => revisionHoverCard({ data: { author } }, self, 'zh', labels, listed).author
    console.log(JSON.stringify([c('AI WorkDeck', 'AI WorkDeck'), c('Solo AI', 'Solo AI', ['Solo AI']), c('Lu', 'Lu')]))`)
  assert.deepEqual(card, ['AI WorkDeck', 'Solo AI', 'Lu (me)'])
  const panel = read('frontend/src/components/ReviewPanel.vue')
  assert.match(panel, /this\.aiAuthors = rv\.aiAuthors/)
  assert.match(panel, /groupRevisions\(this\.revisions, \{[^}]*aiAuthors: this\.aiAuthors/)
  assert.match(panel, /authorKind\(c\.author, this\.selfAuthor, this\.aiAuthors\)/)
})

test('the sign-in panel lists the sources of copy.json and never a key; the second line shows in its language (review 10)', () => {
  const [own, acme] = ['', 'brand/fixtures/acme'].map((b) => inBrand(b, `
    import { SIGN_IN_SOURCES, secondLine } from './frontend/src/config/brand.js'
    console.log(JSON.stringify({ sources: SIGN_IN_SOURCES, line: [secondLine('zh-CN'), secondLine('en-US')] }))`))
  assert.equal(own.sources.length, 10)
  assert.deepEqual(own.sources[2], { key: 'chat', tone: 'bamboo', intlKey: 'chatIntl' })
  assert.deepEqual(own.line, ['', ''])
  assert.ok(acme.sources.every((s) => !s.intlKey && s.tone))
  assert.deepEqual(acme.line, ['虚构的测试品牌', ''])
  assert.match(read('frontend/src/components/BrandShowcase.vue'), /SIGN_IN_SOURCES\.map/)
})

test('the engine paints the frame in the colours of the brand, the default ones to the digit (review 11)', () => {
  const code = `import { EDITOR_COLOURS } from './frontend/src/config/brand.js'; console.log(JSON.stringify(EDITOR_COLOURS))`
  const defaults = { lightCanvas: 0xDEE6E1, darkCanvas: 0x101413, darkPaper: 0x1C2221, darkFrame: 0x151A19, darkBorder: 0x36403D }
  assert.deepEqual(inBrand('', code), defaults)
  assert.deepEqual(inBrand('brand/fixtures/acme', code).lightCanvas, 0xE5E3EA)
  const worker = read('frontend/src/zetaoffice/public/office_thread.js')
  const used = new Function('self', worker.match(/const EDITOR_COLOURS = [\s\S]*?;\n/)[0] + 'return EDITOR_COLOURS')
  assert.deepEqual(used({}), defaults)
  assert.equal(used({ __awdEditorColours: { lightCanvas: 1 } }).lightCanvas, 1)
  assert.match(read('frontend/src/composables/zetaOfficeBoot.js'), /self\.__awdEditorColours = /)
})

test('the letters that stand for a missing app icon are still AW (review 6)', () => {
  const source = read('frontend/src/components/PermissionOnboardingModal.vue').match(/initials\(\) \{\s*return ([\s\S]*?)\n    \}/)[1]
  const initials = (name) => new Function(`return ${source.replaceAll('this.$t(\'common.productName\')', JSON.stringify(name))}`)()
  assert.equal(initials('AI WorkDeck'), 'AW')
  assert.equal(initials('顶点案头'), '顶')
})

test('the noted AI names are read once per document, and a missing property is never read (that crashes the next export)', () => {
  const worker = readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
  const code = worker.slice(worker.indexOf("const AI_AUTHOR = "), worker.indexOf('let currentRedlineAuthor'))
  const open = (properties, { other = true, authors = ['Acme AI'], commentAuthors = [] } = {}) => {
    const calls = { read: 0, live: 0 }
    const handle = (o) => { calls.live++; return o }
    const bag = {
      getPropertySetInfo: () => handle({ hasPropertyByName: (n) => n in properties }),
      getPropertyValue(n) { calls.read++; assert.ok(n in properties, `${n} read although it is missing`); return properties[n] },
      setPropertyValue(n, v) { assert.ok(n in properties); properties[n] = v },
      addProperty(n, _flags, v) { assert.ok(!(n in properties)); properties[n] = v },
    }
    const rows = (list, item) => handle({ createEnumeration() { let i = 0; return handle({ hasMoreElements: () => i < list.length, nextElement: () => handle(item(list[i++])) }) } })
    const xModel = {
      getDocumentProperties: () => handle({ getUserDefinedProperties: () => handle(bag) }),
      getRedlines: () => rows(authors, (a) => ({ getPropertyValue: () => a })),
      getTextFields: () => rows([null, ...commentAuthors], (a) => ({ supportsService: () => a !== null, getPropertyValue: () => a })),
    }
    const api = new Function('self', 'xModel', 'isWriterDoc', 'releaseUno', 'log', 'errStr', `${code}; return { aiAuthorNames, noteAiAuthor }`)(
      { __awdAiAuthor: 'Acme AI', __awdNoteAiAuthor: other }, xModel, () => true, (...o) => { calls.live -= o.filter(Boolean).length }, assert.fail, String)
    return { ...api, calls, properties }
  }
  const fresh = open({})
  assert.deepEqual(fresh.aiAuthorNames(), ['Acme AI']); fresh.aiAuthorNames()
  assert.deepEqual(fresh.calls, { read: 0, live: 0 })
  fresh.noteAiAuthor()
  assert.deepEqual([fresh.properties, fresh.calls.live], [{ awd_ai_author: 'Acme AI' }, 0])
  const known = open({ awd_ai_author: 'Solo AI' })
  assert.deepEqual(known.aiAuthorNames(), ['Acme AI', 'Solo AI'])
  known.noteAiAuthor()
  assert.equal(known.properties.awd_ai_author, 'Acme AI\nSolo AI')
  const own = open({}, { other: false }); own.noteAiAuthor()
  assert.deepEqual(own.properties, {})
  const human = open({}, { authors: ['王律师'], commentAuthors: ['王律师'] }); human.noteAiAuthor()
  assert.deepEqual([human.properties, human.calls.live], [{}, 0])
  const many = Array(1200).fill('王律师')
  for (const late of [{ authors: [...many, 'Acme AI'] }, { authors: many, commentAuthors: [...many, 'Acme AI'] }]) {
    const doc = open({}, late); doc.noteAiAuthor()
    assert.deepEqual([doc.properties, doc.calls.live], [{ awd_ai_author: 'Acme AI' }, 0], 'the number of changes before it does not matter')
  }
})
