// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 剪贴板与文件暂存区对所有人免费不限量（dev-board#2827）：应用里不再有「解锁」提示，
// 也不再有购买这两项的入口；词条里也不许留下会被重新用起来的旧话。
import test from 'node:test'
import assert from 'node:assert/strict'
import { existsSync, readdirSync, readFileSync } from 'node:fs'
import { join, dirname } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { parse, compileTemplate } from '@vue/compiler-sfc'

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '../..')

function sources(dir) {
  return readdirSync(join(ROOT, dir), { withFileTypes: true }).flatMap((entry) => {
    const path = dir + '/' + entry.name
    if (entry.isDirectory()) return path === 'src/locales' ? [] : sources(path)
    return /\.(vue|js)$/.test(entry.name) ? [path] : []
  })
}
const files = [...sources('src'), ...sources('plugin-app')].map((path) => [path, readFileSync(join(ROOT, path), 'utf8')])

test('没有解锁提示组件，也没有任何地方引用它', () => {
  for (const path of ['src/components/UnlockHint.vue', 'plugin-app/clipboard/UnlockHint.vue']) {
    assert.equal(existsSync(join(ROOT, path)), false, path)
  }
  assert.deepEqual(files.filter(([, s]) => /UnlockHint/.test(s)).map(([p]) => p), [])
})

test('没有购买剪贴板 / 暂存区的入口，也不再问用量上限', () => {
  const banned = /purchase-sku|purchaseFeatureSku|feature:(?:clipboard|stage)\.unlimited|stage\/usage|getStageUsage|quotaExceeded|(?:CLIPBOARD|STAGE)_UNLIMITED/
  assert.deepEqual(files.filter(([, s]) => banned.test(s)).map(([p]) => p), [])
})

test('更改存储位置的按钮对所有人都在，不看权益', () => {
  const admin = files.find(([p]) => p === 'src/components/admin/AdminPane.vue')[1]
  const button = admin.match(/<button(?:(?!<\/button>)[\s\S])*?onChangeStorageLocation[\s\S]*?<\/button>/)[0]
  assert.doesNotMatch(button, /v-if/)
})

test('暂存区模板不再有用量条，仍能编译', () => {
  const staging = files.find(([p]) => p === 'src/components/FileStagingArea.vue')[1]
  const { descriptor, errors } = parse(staging)
  assert.deepEqual(errors, [])
  assert.deepEqual(compileTemplate({ source: descriptor.template.content, filename: 's', id: 's' }).errors, [])
  assert.doesNotMatch(staging, /quota/i)
})

test('20 种语言里都没有解锁 / 用量上限的旧词条', async () => {
  const gone = {
    onboarding: ['hint'], panels: ['cpUnlockHint'], admin: ['unlockHintStorage'], common: ['freeQuotaExceeded'],
    files: ['quotaText', 'quotaTightHint'], workbenchOps: ['stagingFullTitle', 'subscribeProBtn'],
  }
  const locales = readdirSync(join(ROOT, 'src/locales'), { withFileTypes: true }).filter((d) => d.isDirectory() && /^[a-z]{2}-[A-Z]{2}$/.test(d.name))
  assert.equal(locales.length, 20)
  for (const { name } of locales) for (const [ns, keys] of Object.entries(gone)) {
    const dict = (await import(pathToFileURL(join(ROOT, 'src/locales', name, ns + '.js')))).default
    for (const key of keys) assert.equal(key in dict, false, `${name}/${ns}.${key}`)
  }
})
