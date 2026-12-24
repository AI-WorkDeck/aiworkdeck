// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// skills/ of a brand folder (brand/README.md, "Skills").
import assert from 'node:assert/strict'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { KIT_DIR } from '../lib/brand.mjs'
import { validateBrand } from '../validate.mjs'

const ACME = path.join(KIT_DIR, 'fixtures/acme')
const EXAMPLE = fs.readFileSync(path.join(ACME, 'skills/acme-letter-check/SKILL.md'), 'utf8')

/** Errors of acme with other skills: { 'folder/file': text }; `after` may change the folder further. */
function errors(files, { after, draft = false } = {}) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'brand-skills-'))
  try {
    fs.cpSync(ACME, dir, { recursive: true })
    fs.rmSync(path.join(dir, 'skills'), { recursive: true })
    for (const [rel, text] of Object.entries(files)) {
      fs.mkdirSync(path.dirname(path.join(dir, 'skills', rel)), { recursive: true })
      fs.writeFileSync(path.join(dir, 'skills', rel), text)
    }
    after?.(path.join(dir, 'skills'))
    return validateBrand(dir, { draft }).errors.join('\n')
  } finally { fs.rmSync(dir, { recursive: true }) }
}
const named = (name, change = (t) => t) => ({ [`${name}/SKILL.md`]: change(EXAMPLE.replace('name: acme-letter-check', `name: ${name}`)) })

test('skills are optional, and a good one passes', () => {
  assert.equal(errors({}), '')
  assert.equal(errors({ ...named('one-skill'), ...named('two-skill') }), '')
  assert.equal(errors({ ...named('one-skill'), 'one-skill/references/rules.md': '# Rules', 'one-skill/LICENSE': 'MIT', 'one-skill/table-columns.yaml': 'columns: []' }), '')
  const listed = EXAMPLE.replace('languages: [zh-CN, en-US]', 'languages:\n  - "zh-CN"\n  - en-US')
  assert.equal(errors({ 'acme-letter-check/SKILL.md': listed }), '', 'a list on several lines')
  const standard = EXAMPLE.replace('version: 1.0.0\nlanguages: [zh-CN, en-US]', 'metadata:\n  version: "1.0"\n  language: en-US')
  assert.equal(errors({ 'acme-letter-check/SKILL.md': standard }), '', 'the open standard keeps them under metadata')
  assert.equal(errors({ 'acme-letter-check/SKILL.md': `\ufeff${EXAMPLE.replaceAll('\n', '\r\n')}` }), '', 'a file from Windows')
})

test('what the app needs must be there', () => {
  const bad = (change, want) => assert.match(errors(named('one-skill', change)), want)
  bad((t) => t.replace('name: one-skill', 'name: other-skill'), /skills\/one-skill\/SKILL\.md: name is "other-skill", must be the name of the folder, "one-skill"/)
  bad((t) => t.replace('name: one-skill\n', ''), /SKILL\.md: name is missing/)
  bad((t) => t.replace('version: 1.0.0\n', ''), /SKILL\.md: version is missing/)
  bad((t) => t.replace('languages: [zh-CN, en-US]\n', ''), /SKILL\.md: languages is missing/)
  bad((t) => t.replace('[zh-CN, en-US]', '[]'), /SKILL\.md: languages is missing/)
  bad((t) => t.replace('[zh-CN, en-US]', '[klingon]'), /languages: "klingon" is not one of the languages/)
  bad((t) => t.replace(/---\n\n[^]*/, '---\n'), /SKILL\.md: has no text below the header/)
  bad((t) => t.replace(/^---\n/, ''), /SKILL\.md: does not begin with a header/)
  bad((t) => t.replace('\n---\n\n#', '\n\n#'), /SKILL\.md: the header is not closed/)
  bad((t) => t.replace('description_en: Checks', 'description_en: Checks: all'), /description_en holds a colon; put the text in quotes/)
  assert.equal(errors(named('one-skill', (t) => t.replace(/description_en: .*/, 'description_en: "Checks: all"'))), '')
  bad((t) => t.replace('Read the letter', '[[brand]] reads the letter'), /holds the token \[\[brand\]\]; write the name itself/)
  assert.match(errors({ 'one-skill/readme.md': 'x' }), /skills\/one-skill\/SKILL\.md: is missing/)
  assert.match(errors({ 'note.txt': 'x' }), /skills\/note\.txt: only folders belong here/)
  for (const name of ['One_Skill', 'one--skill', 'one-', 'x', 'a'.repeat(51)]) assert.match(errors(named(name)), new RegExp(`skills/${name}: a folder name has 2 to 50 small letters, digits and single hyphens`), name)
})

test('no scripts, no programs, nothing the app would ignore', () => {
  for (const rel of ['scripts/run.sh', 'run.py', 'references/x.js', 'bin/tool', 'tool.exe', 'references/picture.png']) {
    assert.match(errors({ ...named('one-skill'), [`one-skill/${rel}`]: 'x' }), new RegExp(`skills/one-skill/${rel.replaceAll('.', '\\.')}: is not allowed`), rel)
  }
  assert.match(errors({ ...named('one-skill'), 'one-skill/skill.yml': 'id: x' }), /skill\.yml: is not allowed.*the app would read it instead of SKILL\.md/)
  assert.match(errors(named('one-skill'), { after: (d) => fs.chmodSync(path.join(d, 'one-skill/SKILL.md'), 0o755) }), /SKILL\.md: is marked as a program/)
  assert.match(errors({ ...named('one-skill'), 'one-skill/references/a.md': '#!/bin/sh\nrm x' }), /references\/a\.md: is a script/)
  assert.match(errors(named('one-skill'), { after: (d) => fs.symlinkSync('/etc/hosts', path.join(d, 'one-skill/NOTICE.md')) }), /NOTICE\.md: is a link/)
  assert.match(errors({ ...named('one-skill'), 'one-skill/references/big.md': 'x'.repeat(101 * 1024) }), /big\.md: is larger than 100 KB/)
})

test('an id of our own skills is refused', () => {
  const own = fs.readdirSync(path.join(KIT_DIR, '../backend/skills'), { withFileTypes: true }).filter((e) => e.isDirectory()).map((e) => e.name)
  assert.ok(own.length > 10)
  own.push('dpia-assessment', 'pitch-materials-workflow', 'tencent-meeting-market') // skills of the built-in plugins
  own.sort()
  assert.match(errors(Object.assign({}, ...own.map((n) => named(n)))), new RegExp(own.map((n) => `skills/${n}: .*already`).join('[^]*')))
})
