// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2205：收案立案的案卷把委托客户写进 listedCompanyName，头部却一律显示
// 「上市公司：<客户>」——初创公司客户也被叫成上市公司。只有重组时代的上市公司类型
// 才用「上市公司」，其余一律中性的「客户」。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'

const src = (rel) => readFileSync(new URL('../../src/' + rel, import.meta.url), 'utf8')

// projectTypes.js 只从 @/i18n 拿 t()；换成恒等函数后按 data URL 模块加载
const typesSrc = src('config/projectTypes.js')
  .replace(/^import \{ t \} from '@\/i18n'\s*$/m, 'const t = (k) => k')
const { companyLabelKey } = await import('data:text/javascript,' + encodeURIComponent(typesSrc))

test('listed-company project types keep 上市公司', () => {
  for (const type of ['MAJOR_ASSET_RESTRUCTURING', 'PRIVATE_PLACEMENT', 'PUBLIC_PLACEMENT', 'ACQUISITION']) {
    assert.equal(companyLabelKey(type), 'workbench.listedCompanyLabel', type)
  }
})

test('every other project (filed cases, blank, unknown) says 客户', () => {
  // CORPORATE_MA = LawFirmManagementService 立案时的缺省 projectType
  for (const type of ['CORPORATE_MA', 'LITIGATION', 'BLANK', '', null, undefined]) {
    assert.equal(companyLabelKey(type), 'workbench.clientLabel', String(type))
  }
})

test('header and variable library pick the label by project type', () => {
  const overview = src('pages/project-overview/project-overview.vue')
  assert.match(overview, /companyLabelKey\(this\.project\.projectType\)/)
  assert.doesNotMatch(overview, /\$t\('workbench\.listedCompanyLabel'/)
  const vl = src('pages/variable-library/variable-library.vue')
  assert.match(vl, /\$t\(companyLabelKey\(project\.projectType\)/)
  assert.doesNotMatch(vl, /vlListedCompanyLine/)
})

test('clientLabel exists in every locale with the {name} slot', () => {
  const dir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(dir, { withFileTypes: true }).filter((d) => d.isDirectory()).map((d) => d.name)
  assert.ok(locales.length >= 20)
  for (const l of locales) {
    const wb = src(`locales/${l}/workbench.js`)
    const m = wb.match(/clientLabel"?: ["']([^"']*)["']/)
    assert.ok(m, l)
    assert.ok(m[1].includes('{name}'), l)
    assert.ok(!/上市|上場|Listed|cotée/.test(m[1]), l)
  }
  assert.match(src('locales/zh-CN/workbench.js'), /clientLabel: '客户：\{name\}'/)
  assert.match(src('locales/en-US/workbench.js'), /clientLabel: 'Client: \{name\}'/)
})
