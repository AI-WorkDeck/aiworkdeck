// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Texts only. The properties and constants are recorded by backend/src/test/java/com/checkba/brand/BrandSnapshotTest.java
// into golden/backend/properties.json, because they need Spring.
import fs from 'node:fs'
import path from 'node:path'
import { literalStrings, walk } from './common.mjs'

/** One real setting each; snapshot.mjs --self-test changes it and the comparison must notice. The first edit that fits is made. */
export const mutations = [
  { name: 'text', edits: [['backend/src/main/resources/i18n/local-access.json', /AI WorkDeck|\[\[brand\]\]/, 'Changed']] },
  { name: 'text in Java', edits: [['backend/src/main/java/com/checkba/controller/DdClientConnectionController.java', /("[^"\n]*)(AI WorkDeck|\[\[brand\]\])/, '$1Changed']] },
]

export default async function collect(all) {
  // Tokens count as replaced only when LangText, through which every text goes, replaces them.
  const langText = path.join(all.root, 'backend/src/main/java/com/checkba/service/LangText.java')
  const ctx = all.when(fs.existsSync(langText) && fs.readFileSync(langText, 'utf8').includes('BrandConfig'))
  const strings = {}
  for (const dir of ['i18n', 'prompts', 'static', 'plugin-dev'].map((d) => `backend/src/main/resources/${d}`).concat('backend/skills')) {
    for (const file of walk(path.join(ctx.root, dir), /\.(json|md|html|js|css|ya?ml|ts)$/)) {
      // Line by line: a prompt or page has no keys. The number in front keeps equal lines apart.
      const lines = fs.readFileSync(file, 'utf8').split('\n').map((l) => ctx.resolveByText(l))
      const seen = {}
      strings[path.relative(ctx.root, file).split(path.sep).join('/')] = Object.fromEntries(lines.map((l) => l.trim()).filter(Boolean).map((l) => { seen[l] = (seen[l] || 0) + 1; return [`${seen[l]} ${l.slice(0, 40)}`, l] }))
    }
  }
  return { 'strings.json': strings, 'strings-code.json': literalStrings(ctx, ['backend/src/main/java'], /\.java$/) }
}
