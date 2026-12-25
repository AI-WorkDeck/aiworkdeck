// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { codeMatches, flatten, importFile, list, literalStrings, sha, walk } from './common.mjs'

const HOSTS = { cn: 'https://addin.aiworkdeck.com', intl: 'https://addin.workdeck.ai/office-addin', private: 'https://addin.lawfirm.example' }

/** One real setting each; snapshot.mjs --self-test changes it and the comparison must notice. The first edit that fits is made. */
export const mutations = [
  { name: 'add-in id', edits: [['office-addin/manifest.xml', /<Id>[^<]+<\/Id>/, '<Id>00000000-0000-4000-8000-000000000000</Id>']] },
  { name: 'backend host', edits: [['office-addin/taskpane/lib/settings.js', /OFFICIAL_ADDIN_ORIGINS = .+/, "OFFICIAL_ADDIN_ORIGINS = ['https://changed.example']"]] },
  { name: 'WPS add-in name', edits: [['office-addin/scripts/build-wps.mjs', /const ADDON_NAME = .+/, "const ADDON_NAME = 'changed'"]] },
  { name: 'text', edits: [['office-addin/taskpane/locales/de-DE.js', /(legalSummary"?: ")(AI WorkDeck|\[\[brand\]\])/, '$1Changed']] },
]

export default async function collect(ctx) {
  const { root } = ctx
  const strings = {}
  // The texts as the task pane shows them: through its own dictionary and t(). No token is replaced here.
  const { registerLocaleDictionary, setLang, t } = await importFile(path.join(root, 'office-addin/taskpane/lib/i18n.js'))
  const dir = path.join(root, 'office-addin/taskpane/locales')
  for (const file of list(dir, /^[a-z]{2}-[A-Z]{2}\.js$/)) {
    const locale = file.slice(0, -3)
    const dictionary = (await importFile(path.join(dir, file))).default
    registerLocaleDictionary(locale, dictionary)
    setLang(locale)
    strings[locale] = flatten(Object.fromEntries(Object.keys(dictionary).map((k) => [k, t(k)])))
  }
  const code = literalStrings(ctx.when(codeMatches(path.join(root, 'office-addin/taskpane/lib/i18n.js'), /\bbrandDictionary\(/, /from ['"]\.\/brand\.js['"]/)), ['office-addin/wps', 'office-addin/taskpane/lib', 'office-addin/taskpane/components'], /^(?!.*\.test\.).*\.(js|vue)$/)

  const out = { 'strings.json': strings, 'strings-code.json': code }
  // The builders run in a copy, so that the tree stays clean and no finished add-in build is needed.
  const tmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'awd-snapshot-')))
  try {
    for (const e of fs.readdirSync(root)) if (!['office-addin', '.git'].includes(e)) fs.symlinkSync(path.join(root, e), path.join(tmp, e))
    fs.cpSync(path.join(root, 'office-addin'), path.join(tmp, 'office-addin'), { recursive: true, filter: (p) => !/[\\/](node_modules|dist[\w-]*)$/.test(p) })
    fs.mkdirSync(path.join(tmp, 'office-addin/dist'))
    for (const page of ['taskpane.html', 'taskpane-wps.html']) fs.writeFileSync(path.join(tmp, 'office-addin/dist', page), '')
    const run = (script, ...args) => execFileSync(process.execPath, [path.join(tmp, 'office-addin/scripts', script), ...args], { cwd: path.join(tmp, 'office-addin'), stdio: ['ignore', 'ignore', 'pipe'] })
    for (const [name, url] of Object.entries(HOSTS)) {
      run('build-manifest.mjs', '--url', url, '--out', path.join(tmp, name))
      out[`manifest-${name}.xml`] = fs.readFileSync(path.join(tmp, name, 'manifest.xml'), 'utf8')
    }
    run('build-wps.mjs', '--out', path.join(tmp, 'wps-out'))
    const wps = {}
    for (const file of walk(path.join(tmp, 'wps-out'), /./)) wps[path.relative(path.join(tmp, 'wps-out'), file).split(path.sep).join('/')] = sha(fs.readFileSync(file))
    out['wps-files.json'] = wps
    out['wps-jsplugins.xml'] = fs.readFileSync(path.join(tmp, 'wps-out/jsplugins.xml'), 'utf8')
  } finally { fs.rmSync(tmp, { recursive: true, force: true }) }

  const { resolveDefaultServerUrl } = await importFile(path.join(root, 'office-addin/taskpane/lib/settings.js'))
  out['servers.json'] = Object.fromEntries(['https://addin.aiworkdeck.com', 'https://addin.workdeck.ai', 'https://addin.lawfirm.example'].map((o) => [o, resolveDefaultServerUrl('https://built-in.example', o)]))
  return out
}
