// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import assert from 'node:assert/strict'
import crypto from 'node:crypto'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { newBrand, portsFor, writeBrand } from '../new-brand.mjs'
import { validateBrand } from '../validate.mjs'

const values = { id: 'qinghe', domain: 'qinghe-law.example', nameZh: '青禾案头', nameEn: 'Qinghe Desk', companyZh: '青禾法律科技有限公司', companyEn: 'Qinghe Legal Technology Ltd' }
const make = (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'new-brand-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const dir = path.join(root, 'brand')
  return { dir, privateDir: writeBrand(dir, values) }
}

test('a new folder is a valid draft and not yet a release', (t) => {
  const { dir } = make(t)
  const draft = validateBrand(dir, { draft: true })
  assert.deepEqual(draft.errors, [])
  assert.ok(draft.todos.some((x) => x.includes('ids.ios.teamId')))
  assert.ok(draft.todos.some((x) => x.includes('logo/mark.png: is still the placeholder')))
  assert.ok(validateBrand(dir, { draft: false }).errors.length >= draft.todos.length)
})

test('the private keys stay outside the brand folder and fit the public ones', (t) => {
  const { dir, privateDir } = make(t)
  assert.ok(!privateDir.startsWith(dir + path.sep))
  for (const name of ['update', 'registry']) {
    const file = path.join(privateDir, `${name}.key`)
    assert.equal(fs.statSync(file).mode & 0o077, 0)
    const signature = crypto.sign(null, Buffer.from('x'), fs.readFileSync(file, 'utf8'))
    assert.ok(crypto.verify(null, Buffer.from('x'), fs.readFileSync(path.join(dir, 'keys', `${name}.pub.pem`), 'utf8'), signature))
  }
})

test('an existing folder is left alone, ports are stable', (t) => {
  const { dir } = make(t)
  assert.throws(() => writeBrand(dir, values), /已经存在/)
  assert.deepEqual(portsFor('qinghe'), portsFor('qinghe'))
  assert.equal(newBrand(values).sites.cn.hosts.caseLibrary, 'https://case.qinghe-law.example')
})

test('nothing of the model brand is left in the texts, and the legal texts are open items', (t) => {
  const { dir } = make(t)
  const model = JSON.parse(fs.readFileSync(new URL('../../fixtures/onesite/copy.json', import.meta.url), 'utf8')).copy
  const { copy } = JSON.parse(fs.readFileSync(path.join(dir, 'copy.json'), 'utf8'))
  for (const key of Object.keys(model).filter((k) => k !== 'sources')) assert.notDeepEqual(copy[key], model[key], key)
  const { todos } = validateBrand(dir, { draft: true })
  for (const doc of ['terms', 'privacy']) assert.ok(todos.some((x) => x.startsWith(`legal/cn/zh-CN/${doc}.md: TODO`)), doc)
  assert.ok(newBrand(values).company.registrationLabel.zh)
})

test('dark mode is one switch away, and nothing of ours is switched on or sold', (t) => {
  const { dir } = make(t)
  const file = path.join(dir, 'brand.json')
  const brand = JSON.parse(fs.readFileSync(file, 'utf8'))
  assert.equal(brand.sites.cn.legal.crossBorderConsent, false)
  for (const key of ['darkMode', 'community', 'chatRoom', 'quiz', 'membershipTiers']) assert.equal(brand.features[key], false, key)
  assert.deepEqual([brand.features.excludeServices, brand.features.excludePacks], [['pptx-service', 'mineru-service', 'kokoro-service'], ['litigation-visual']])
  brand.features.darkMode = true
  fs.writeFileSync(file, JSON.stringify(brand))
  const { errors, prices } = validateBrand(dir, { draft: true })
  assert.deepEqual(errors, [])
  assert.match(prices[0], /^nothing/)
})
