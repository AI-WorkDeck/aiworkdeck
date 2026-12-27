// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const { APP_ID, applyAppUserModelId, repairShortcutIds } = require('../main/windows-app-id')

const read = (file) => fs.readFileSync(path.join(__dirname, '..', file), 'utf8')
const { build } = JSON.parse(read('package.json'))

test('the runtime id is the one the NSIS installer writes on its shortcuts', () => {
  assert.equal(APP_ID, build.appId)
  // nothing may give the installer a different id than the top-level appId
  assert.equal(build.win?.appId, undefined)
  assert.equal(build.nsis?.guid, undefined)
  assert.doesNotMatch(read('../.github/workflows/desktop-build.yml'), /-c\.(win\.)?appId/)
  const template = read('node_modules/app-builder-lib/templates/nsis/include/installer.nsh')
  const stamps = template.match(/WinShell::SetLnkAUMI .*/g)
  assert.ok(stamps.length > 0)
  for (const line of stamps) assert.match(line, /"\$\{APP_ID\}"/)
  assert.match(read('node_modules/app-builder-lib/out/targets/nsis/NsisTarget.js'), /APP_ID: appInfo\.id,/)
})

test('the id is set on packaged Windows only', () => {
  const calls = (platform, isPackaged) => {
    const ids = []
    applyAppUserModelId({ isPackaged, setAppUserModelId: (id) => ids.push(id) }, platform)
    return ids
  }
  assert.deepEqual(calls('win32', true), [build.appId])
  assert.deepEqual(calls('win32', false), [])
  assert.deepEqual(calls('darwin', true), [])
})

test('main.js sets the id before any window or notification, and repairs shortcuts when ready', () => {
  const main = read('main/main.js')
  const set = main.indexOf('windowsAppId.applyAppUserModelId(app)')
  assert.ok(set > 0)
  for (const later of ['new BrowserWindow(', 'showErrorBox(', '\napp.whenReady()', 'new Notification(']) {
    assert.ok(set < main.indexOf(later), later)
  }
  assert.match(main, /app\.whenReady\(\)\.then\(\(\) => \{\r?\n {2}windowsAppId\.repairShortcutIds\(/)
})

const exe = 'C:\\Users\\u\\AppData\\Local\\Programs\\AI WorkDeck\\AI WorkDeck.exe'

function repair(links, { platform = 'win32', isPackaged = true } = {}) {
  const writes = []
  repairShortcutIds({
    app: { isPackaged, getPath: (name) => `C:\\${name}` },
    platform,
    execPath: exe,
    fs: { readdirSync: (dir) => (dir.endsWith('TaskBar') ? Object.keys(links) : []) },
    shell: {
      readShortcutLink: (file) => links[path.win32.basename(file)],
      writeShortcutLink: (file, operation, options) => {
        writes.push([path.win32.basename(file), operation, options.appUserModelId])
        return true
      },
    },
  })
  return writes
}

test('pins left by 0.97.2 get the installer id; other shortcuts stay as they are', () => {
  const links = {
    'generated.lnk': { target: exe, appUserModelId: 'electron.app.AI WorkDeck' },
    'none.lnk': { target: exe.toLowerCase(), appUserModelId: '' },
    'good.lnk': { target: exe, appUserModelId: APP_ID },
    'custom.lnk': { target: exe, appUserModelId: 'my.own.id' },
    'other-app.lnk': { target: 'C:\\x\\other.exe', appUserModelId: '' },
  }
  assert.deepEqual(repair(links), [
    ['generated.lnk', 'update', APP_ID],
    ['none.lnk', 'update', APP_ID],
  ])
  assert.deepEqual(repair(links, { platform: 'darwin' }), [])
  assert.deepEqual(repair(links, { isPackaged: false }), [])
})
