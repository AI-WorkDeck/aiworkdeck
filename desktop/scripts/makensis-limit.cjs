// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// electron-builder stops makensis after 4 minutes and has no setting for it; a slow GitHub runner needs longer
// (dev-board#2619). build-app.sh and desktop-build.yml load this file first and give makensis 30 minutes.
const util = require('builder-util')
const run = util.spawnAndWriteWithOutput
if (typeof run !== 'function') throw new Error('builder-util has no spawnAndWriteWithOutput any more: check how electron-builder starts makensis')
util.spawnAndWriteWithOutput = (...args) => {
  const { setTimeout } = globalThis
  globalThis.setTimeout = (callback, ms, ...rest) => setTimeout(callback, ms === 4 * 60 * 1000 ? 30 * 60 * 1000 : ms, ...rest)
  try { return run(...args) } finally { globalThis.setTimeout = setTimeout } // it sets its timer before it returns
}
