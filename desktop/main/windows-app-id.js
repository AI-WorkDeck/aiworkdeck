// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Windows AppUserModelID: toasts and taskbar grouping.
//
// Must equal build.appId in desktop/package.json: the NSIS installer stamps that value on the
// shortcuts it creates (packaged package.json has no "build" block, hence the literal; a test
// keeps the two equal). Without it Electron uses "electron.app.<ProductName>" and, on the first
// notification, rewrites the Start menu shortcut to that value (0.97.2 and earlier).
const path = require('path')

const APP_ID = 'com.aiworkdeck.desktop'

// Dev runs (electron .) are skipped: there is no installed shortcut to match, and Electron
// registers one for its own generated id when a notification is first shown.
function applyAppUserModelId(app, platform = process.platform) {
  if (platform === 'win32' && app.isPackaged) app.setAppUserModelId(APP_ID)
}

// An upgrade keeps existing shortcuts as they are, so ones carrying the old generated id (or none,
// e.g. a taskbar pin made from the running window) would give a second taskbar icon. Re-stamp
// those that point at this exe. Any other explicit id is left alone.
function repairShortcutIds({ app, shell, fs = require('fs'), platform = process.platform, execPath = process.execPath, log = () => {} }) {
  if (platform !== 'win32' || !app.isPackaged) return
  const exe = execPath.toLowerCase()
  const roaming = app.getPath('appData')
  const dirs = [
    path.win32.join(roaming, 'Microsoft', 'Internet Explorer', 'Quick Launch', 'User Pinned', 'TaskBar'),
    path.win32.join(roaming, 'Microsoft', 'Windows', 'Start Menu', 'Programs'),
    app.getPath('desktop'),
  ]
  for (const dir of dirs) {
    let names
    try { names = fs.readdirSync(dir) } catch { continue }
    for (const name of names) {
      if (!name.toLowerCase().endsWith('.lnk')) continue
      const file = path.win32.join(dir, name)
      let link
      try { link = shell.readShortcutLink(file) } catch { continue }
      const id = link.appUserModelId || ''
      if (String(link.target || '').toLowerCase() !== exe) continue
      if (id && !id.startsWith('electron.app.')) continue
      let ok = false
      try { ok = shell.writeShortcutLink(file, 'update', { target: link.target, appUserModelId: APP_ID }) } catch { /* logged below */ }
      log('shortcut-app-id', { file, from: id, ok })
    }
  }
}

module.exports = { APP_ID, applyAppUserModelId, repairShortcutIds }
