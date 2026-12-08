// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Fails when a committed business-plugin bundle is stale vs the frontend source it is built from
// (dev-board#2044). Fix: npm run build:plugins -- <id>, then bump official-plugins/<id>/manifest.json.
import { BUSINESS_PLUGINS, checkBundle } from './business-plugin-stamp.mjs'
const problems = BUSINESS_PLUGINS.flatMap(checkBundle)
if (problems.length) {
  console.error(problems.join('\n'))
  console.error('\nStale business-plugin bundle(s). Rebuild: cd frontend && npm run build:plugins -- <id>; bump the plugin version so installed tenants update.')
  process.exit(1)
}
console.log(`business-plugin bundles fresh: ${BUSINESS_PLUGINS.join(', ')}`)
