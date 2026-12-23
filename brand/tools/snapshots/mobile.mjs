// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// For aiworkdeck-mobile. Reads the files that the builds read: tracked ones, and the ones gen.mjs makes from the brand.
// Expected values stand in the golden files only. Nothing here may build a value from brand.json: a changed build
// setting would then go unseen. The merged Info.plist and Android manifest still need a real build.
import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import path from 'node:path'
import { importFile, literals, literalStrings, sha, walk } from './common.mjs'

const CODE = {
  ios: ['ios/Sources', 'ios/Shared', 'ios/WatchShared', 'ios/WatchSources', 'ios/LiveActivityExt'],
  android: ['android/app/src/main', 'android/app/src/cn', 'android/app/src/intl'],
  miniprogram: ['miniprogram'],
  harmony: ['harmony/entry/src/main/ets'],
}
const SOURCE = /^(?!.*\.test\.).*\.(swift|kt|java|ts|ets)$/

/** One real setting each; snapshot.mjs --self-test changes it and the comparison must notice. */
export const mutations = [
  { name: 'iOS bundle id', edits: [['ios/project.yml', /PRODUCT_BUNDLE_IDENTIFIER: \S+/, 'PRODUCT_BUNDLE_IDENTIFIER: example.changed']] },
  { name: 'iOS team', edits: [['ios/project.yml', /DEVELOPMENT_TEAM: \S+/, 'DEVELOPMENT_TEAM: CHANGED000']] },
  { name: 'iOS app name', edits: [['ios/project.yml', /CFBundleDisplayName: .+/, 'CFBundleDisplayName: Changed']] },
  { name: 'Android application id', edits: [['android/app/build.gradle.kts', /applicationId = .+/, 'applicationId = "example.changed"']] },
  { name: 'backend host', edits: [['ios/Sources/Services/Backend.swift', /https:\/\/addin\.aiworkdeck\.com/, 'https://changed.example'], ['.brand-kit/brand/aiworkdeck/brand.json', /"cloudBackend": "https:\/\/addin\.aiworkdeck\.com"/, '"cloudBackend": "https://changed.example"']] },
  { name: 'saved sign-in name', edits: [['ios/Sources/Services/Backend.swift', /"com\.aiworkdeck\.mobile\.session"/, '"example.changed.session"'], ['.brand-kit/brand/aiworkdeck/brand.json', /"keychainService": "[^"]+"/, '"keychainService": "example.changed.session"']] },
  { name: 'colour', edits: [['contract/tokens.json', /"accent": "#1E4D45"/, '"accent": "#FF0000"'], ['.brand-kit/brand/aiworkdeck/palette.json', /("L": \{[\s\S]*?"accent": )"#1E4D45"/, '$1"#FF0000"']] },
]

/** For the self-test: after a change in the brand kit or the contract the files that gen.mjs makes from it are old. */
export function prepare(root, changedFile) {
  const brandOnly = changedFile.startsWith('.brand-kit/')
  if (!brandOnly && !changedFile.startsWith('contract/')) return
  const { AWD_BRAND_DIR, ...env } = process.env
  execFileSync(process.execPath, ['contract/tools/gen.mjs', ...(brandOnly ? ['--brand'] : [])], { cwd: root, env, stdio: ['ignore', 'ignore', 'inherit'] })
}

export default async function collect(base) {
  const { root } = base
  const { loadContract, outputs, brandOutputs } = await importFile(path.join(root, 'contract/tools/lib.mjs'))
  const contract = loadContract(root)
  const made = brandOutputs ? brandOutputs(contract) : new Map()
  const ctx = base.when(!!brandOutputs)
  const { resolve } = ctx

  // Every generated file on disk must hold what the generator gives, byte by byte. Files of the brand are not in git: a
  // fresh checkout has none of them, and then the generator is asked; once some are there, all must be.
  const generatedFiles = [...outputs(contract), ...made]
  const onDisk = (rel) => (fs.existsSync(path.join(root, rel)) ? fs.readFileSync(path.join(root, rel)) : null)
  const brandWasGenerated = [...made.keys()].some((rel) => onDisk(rel))
  for (const [rel, content] of generatedFiles) {
    const now = onDisk(rel)
    if (now === null) { if (brandWasGenerated || !made.has(rel)) throw new Error(`${rel} is missing; run: node contract/tools/gen.mjs`) }
    else if (!now.equals(Buffer.from(content))) throw new Error(`${rel} is not what the generator gives for the default brand; run: node contract/tools/gen.mjs (without AWD_BRAND_DIR)`)
  }

  /** Text of a file a build reads. */
  const read = (rel) => {
    const text = onDisk(rel) ?? made.get(rel)
    if (text === undefined) throw new Error(`${rel} does not exist and is not generated`)
    return String(text)
  }
  const all = (text, re) => Array.from(text.matchAll(re), (m) => m[1])
  const settings = (text) => Object.fromEntries(Array.from(text.matchAll(/^\s*([A-Za-z_]\w*)\s*=\s*(.*?)\s*$/gm), (m) => [m[1], m[2]]))

  const strings = {}
  for (const [key, byLocale] of Object.entries(JSON.parse(read('contract/strings.json')))) {
    for (const [locale, text] of Object.entries(byLocale)) (strings[locale] ??= {})[key] = resolve(text, locale)
  }

  // String tables are compared as resolved texts in strings.json. The colour files moved from tracked to ignored outputs,
  // so they are recorded by app and not by path. Header lines do not count.
  const isTokens = (rel) => /^tokens\./i.test(path.basename(rel))
  const generated = Object.fromEntries([...outputs(contract), ...[...made].filter(([rel]) => isTokens(rel))]
    .filter(([rel]) => !/^strings\./i.test(path.basename(rel)))
    .map(([rel, text]) => [isTokens(rel) ? `${rel.split('/')[0]}/${path.basename(rel)}` : rel, `sha256:${sha(text.split('\n').filter((l) => !l.includes('GENERATED')).join('\n'))}`]))

  // iOS: project.yml, with the $(VARIABLES) of the xcconfig files that it names.
  const project = read('ios/project.yml')
  const variables = Object.assign({}, ...new Set(all(project, /^\s*(?:Debug|Release): (\S+\.xcconfig)$/gm).map((rel) => settings(read(path.posix.join('ios', rel))))))
  const expand = (v) => v.replace(/\$\((\w+)\)/g, (m, name) => variables[name] ?? m).replace(/\s+#.*$/, '').replace(/^"(.*)"$/, '$1')
  const yml = (key) => all(project, new RegExp(`^\\s*${key}: (.+)$`, 'gm')).map(expand)

  // Android: build.gradle.kts, with the values it reads through brand("...") and the generated resource.
  const gradle = read('android/app/build.gradle.kts')
  const properties = gradle.includes('generated/brand.properties') ? settings(read('android/generated/brand.properties')) : {}
  const value = (expression) => expression.replace(/brand\("(\w+)"\)/g, (m, name) => { if (properties[name] === undefined) throw new Error(`build.gradle.kts reads "${name}", which brand.properties lacks`); return JSON.stringify(properties[name]) }).split(/\s*\+\s*/).map((part) => JSON.parse(part)).join('')
  const labels = all(gradle, /resValue\("string", "app_label", (.+)\)\s*$/gm).map(value)
  if (made.has('android/generated/res/values/app_label.xml')) labels.push(...all(read('android/generated/res/values/app_label.xml'), /name="app_label"[^>]*>([^<]*)</g))

  const identity = {
    'project.config.json': JSON.parse(read('project.config.json')),
    ios: { team: yml('DEVELOPMENT_TEAM'), bundleIds: yml('PRODUCT_BUNDLE_IDENTIFIER'), companionBundleIds: yml('WKCompanionAppBundleIdentifier'), displayNames: yml('CFBundleDisplayName') },
    android: {
      applicationIds: all(gradle, /applicationId = (.+)$/gm).map(value),
      labels: labels.sort(),
      wxpayAppId: [all(gradle, /DEFAULT_WXPAY_APP_ID = ("[^"]*")/g).map(value)[0] ?? value(all(gradle, /(brand\("wxpayAppId"\))/g)[0])],
    },
    harmony: { bundleName: all(read('harmony/AppScope/app.json5'), /"bundleName": "([^"]+)"/g) },
  }

  // Addresses of ours, and the names under which a sign-in is saved, as they stand in the code of each app.
  const addresses = {}
  for (const [app, dirs] of Object.entries(CODE)) {
    const files = dirs.flatMap((d) => walk(path.join(root, d), SOURCE)).map((f) => path.relative(root, f).split(path.sep).join('/')).filter((rel) => !made.has(rel))
    const texts = [...files.map(read), ...[...made.keys()].filter((rel) => rel.startsWith(`${app}/`) && SOURCE.test(path.basename(rel)) && !rel.includes('/legal/')).map(read)]
    const found = texts.flatMap(literals).flatMap((t) => t.match(/https:\/\/[a-z0-9.-]+/g) || [])
    // Only where the name is given to the keychain: the camera code uses the same word for something else.
    for (const text of texts) found.push(...all(text, /\b(?:service|keychainService)\b[^"\n]{0,24}"(com\.[\w.-]+)"/g).map((name) => `sign-in: ${name}`))
    addresses[app] = Object.fromEntries([...new Set(found)].sort().map((a) => [a, a]))
  }
  const tables = /^(?!.*\.test\.)(?!Strings\.(swift|ets)$|strings\.ts$).*\.(swift|kt|java|ts|ets)$/
  return { 'strings.json': strings, 'strings-code.json': literalStrings(ctx, Object.values(CODE).flat(), tables), 'strings-addresses.json': addresses, 'generated.json': generated, 'identity.json': identity }
}
