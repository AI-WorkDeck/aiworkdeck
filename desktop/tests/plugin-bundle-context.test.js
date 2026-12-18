// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test')
const assert = require('node:assert/strict')
const path = require('node:path')
const { createBackendDescriptor } = require('../main/services/backend-service')

test('desktop backend receives packaged plugin source and allocated OAuth callback port', () => {
  const ctx = { packaged: true, resourcesPath: '/tmp/awd-test-resources', projectRoot: '/tmp/awd-test-project', dataDir: '/tmp/awd-test-data', ports: { backend: 19742 }, appVersion: 'dev' }
  const command = createBackendDescriptor().commands(ctx)[0]
  assert.equal(command.env.AI_PLUGINS_BUNDLED_DIR, path.join(ctx.resourcesPath, 'official-plugins'))
  assert.equal(command.env.AI_PLUGINS_OAUTH_REDIRECT_URI, 'http://localhost:19742/api/plugins/oauth/callback')
})
test('development backend resolves plugin source from project checkout', () => {
  const ctx = { packaged: false, resourcesPath: '/tmp/awd-test-resources', projectRoot: '/tmp/awd-test-project', dataDir: '/tmp/awd-test-data', ports: { backend: 19743 }, appVersion: 'dev' }
  const command = createBackendDescriptor().commands(ctx)[0]
  assert.equal(command.env.AI_PLUGINS_BUNDLED_DIR, path.join(ctx.projectRoot, 'official-plugins'))
  assert.equal(command.env.AI_PLUGINS_OAUTH_REDIRECT_URI, 'http://localhost:19743/api/plugins/oauth/callback')
})
test('packaged official-plugins filter ships manifest, web and l10n of every id the backend installs as bundled', () => {
  const fs = require('node:fs')
  const root = path.join(__dirname, '..', '..')
  const java = fs.readFileSync(path.join(root, 'backend/src/main/java/com/checkba/service/ai/PluginBundledInstaller.java'), 'utf8')
  const ids = [...java.match(/IDS = Set\.of\(([^)]*)\)/)[1].matchAll(/"([a-z0-9-]+)"/g)].map(m => m[1])
  assert.ok(ids.includes('tabular-review'))
  const resources = require('../package.json').build.extraResources
  const filter = resources.find(r => r.to === 'official-plugins').filter
  for (const id of ids) {
    for (const entry of [id + '/manifest.json', id + '/web/**', id + '/l10n/**']) assert.ok(filter.includes(entry), 'missing ' + entry)
  }
})
