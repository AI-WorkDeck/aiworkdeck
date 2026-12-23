// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// For aiworkdeck-mobile. Reads sources only; the merged Info.plist and Android manifest need a real build.
import fs from 'node:fs'
import path from 'node:path'
import { importFile, literalStrings, readJson, sha } from './common.mjs'

const CODE = ['ios/Sources', 'ios/Shared', 'ios/WatchShared', 'ios/WatchSources', 'ios/LiveActivityExt', 'android/app/src/main', 'android/app/src/cn', 'android/app/src/intl', 'miniprogram', 'harmony/entry/src/main/ets']

export default async function collect(ctx) {
  const { root, resolve } = ctx
  const read = (rel) => fs.readFileSync(path.join(root, rel), 'utf8')
  const strings = {}
  for (const [key, byLocale] of Object.entries(readJson(path.join(root, 'contract/strings.json')))) {
    for (const [locale, text] of Object.entries(byLocale)) (strings[locale] ??= {})[key] = resolve(text, locale)
  }
  const { loadContract, outputs, brandOutputs, identity: brandIdentity } = await importFile(path.join(root, 'contract/tools/lib.mjs'))
  const contract = loadContract(root)
  // String tables are compared as resolved texts in strings.json. Brand.* only repeats brand.json. The colour files moved
  // from the tracked to the ignored outputs, so they are recorded by app and not by path. Header lines do not count.
  const generated = Object.fromEntries([...outputs(contract), ...(brandOutputs ? [...brandOutputs(contract)].filter(([rel]) => /^tokens\./i.test(path.basename(rel))) : [])]
    .filter(([rel]) => !/^(strings|brand)\./i.test(path.basename(rel)))
    .map(([rel, text]) => [/^tokens\./i.test(path.basename(rel)) ? `${rel.split('/')[0]}/${path.basename(rel)}` : rel, `sha256:${sha(text.split('\n').filter((l) => !l.includes('GENERATED')).join('\n'))}`]))

  const all = (rel, re) => Array.from(read(rel).matchAll(re), (m) => m[1])
  const identity = {
    'project.config.json': readJson(path.join(root, 'project.config.json')),
    ios: {
      team: all('ios/project.yml', /DEVELOPMENT_TEAM: (\S+)/g),
      bundleIds: all('ios/project.yml', /PRODUCT_BUNDLE_IDENTIFIER: (\S+)/g),
      displayNames: all('ios/project.yml', /CFBundleDisplayName: (.+)/g),
    },
    android: {
      applicationIds: all('android/app/build.gradle.kts', /applicationId = "([^"]+)"/g),
      labels: all('android/app/build.gradle.kts', /resValue\("string", "app_label", "([^"]+)"\)/g),
      wxpayAppId: all('android/app/build.gradle.kts', /DEFAULT_WXPAY_APP_ID = "([^"]*)"/g),
    },
    harmony: { bundleName: all('harmony/AppScope/app.json5', /"bundleName": "([^"]+)"/g) },
  }
  // Values that already come from the brand are read from what the build gets.
  Object.assign(identity, brandIdentity ? brandIdentity(contract) : {})
  return { 'strings.json': strings, 'strings-code.json': literalStrings(ctx, CODE, /^(?!.*\.test\.)(?!Strings\.(swift|ets)$|strings\.ts$).*\.(swift|kt|java|ts|ets)$/), 'generated.json': generated, 'identity.json': identity }
}
