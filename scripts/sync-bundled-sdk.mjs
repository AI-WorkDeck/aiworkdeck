// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Writes the plugin SDK into bundled official Web plugins that do not get it from another sync script.
// The desktop and PluginBundledInstaller copy web/ as is, so the panel needs its own byte-identical copy
// (guarded by frontend/tests/plugin-sdk/sdk-parity.test.mjs). Run after every SDK change: node scripts/sync-bundled-sdk.mjs
// then bump the plugin's manifest version: PluginBundledInstaller only upgrades installed copies on a newer version.
import { copyFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import path from 'node:path'
const root = fileURLToPath(new URL('../', import.meta.url))
for (const id of ['tabular-review']) {
  copyFileSync(path.join(root, 'sdk/plugin-sdk/awd-plugin-sdk.js'), path.join(root, 'official-plugins', id, 'web', 'awd-plugin-sdk.js'))
}
