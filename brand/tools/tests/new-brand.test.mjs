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

test('dark mode is one switch: the colours are there and readable', (t) => {
  const { dir } = make(t)
  const file = path.join(dir, 'brand.json')
  const brand = JSON.parse(fs.readFileSync(file, 'utf8'))
  brand.features.darkMode = true
  fs.writeFileSync(file, JSON.stringify(brand))
  assert.deepEqual(validateBrand(dir, { draft: true }).errors, [])
  const { light, dark } = JSON.parse(fs.readFileSync(path.join(dir, 'palette.json'), 'utf8')).roles
  assert.deepEqual(Object.keys(dark).sort(), Object.keys(light).sort())
  const lum = (hex) => [1, 3, 5].map((i) => parseInt(hex.slice(i, i + 2), 16) / 255).map((v) => (v <= 0.04045 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4)).reduce((sum, v, i) => sum + v * [0.2126, 0.7152, 0.0722][i], 0)
  const ratio = (a, b) => { const [x, y] = [lum(a), lum(b)].sort((m, n) => n - m); return (x + 0.05) / (y + 0.05) }
  for (const role of ['text', 'text-2', 'text-3', 'accent-text', 'gold-text', 'danger-text', 'warning-text', 'info-text']) {
    for (const ground of ['bg', 'surface', 'surface-2', 'surface-3']) assert.ok(ratio(dark[role], dark[ground]) >= 4.5, `${role} on ${ground}`)
  }
  for (const accent of ['accent', 'accent-hover']) assert.ok(ratio(dark['text-on-accent'], dark[accent]) >= 4.5, accent)
})
