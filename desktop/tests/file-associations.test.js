// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const config = require('../package.json').build
const script = fs.readFileSync(path.join(__dirname, '../build/win/file-associations.nsh'), 'utf8')
// The brand's defines (build/win/generated/brand.nsh) come from the builder config
const { nsisDefines } = require('../electron-builder.config.cjs')
const brandDefines = nsisDefines(require('../main/brand').brand)
const installer = fs.readFileSync(path.join(__dirname, '../build/installer.nsh'), 'utf8')

test('mac and Windows register the same supported document/image candidates without default takeover', () => {
  const mac = config.mac.fileAssociations
  const windows = [...script.matchAll(/!insertmacro AwdFileType "(\w+)"/g)].map(match => match[1])
  assert.deepEqual(mac.flatMap(x => x.ext).sort(), windows.sort())
  assert.ok(windows.includes('docx') && windows.includes('pdf'))
  assert.ok(mac.every(x => x.rank === 'Alternate'))
  assert.equal(mac.find(x => x.ext.includes('pdf')).role, 'Viewer')
  assert.equal(mac.find(x => x.ext.includes('docx')).role, 'Editor')
  // electron-builder 24's NSIS FileAssociation helper rewrites extension defaults.
  assert.equal(config.fileAssociations, undefined)
  assert.equal(config.win.fileAssociations, undefined)
  assert.match(installer, /!macro customInstall\s+!insertmacro AwdRegisterFileAssociations/)
  assert.match(installer, /!macro customUnInstall\s+!insertmacro AwdUnregisterFileAssociations/)
})

// Execute registry operations after expanding this small NSIS include's macros. This verifies
// uninstall preserves other handlers and user defaults; it does not replace a Windows smoke test.
function registryHarness() {
  const variables = { PRODUCT_FILENAME: 'AI WorkDeck' }
  for (const [, name, value] of (brandDefines + script).matchAll(/^!define (\w+) "([^"]*)"/gm)) {
    variables[name] = value.replace(/\$\{(\w+)\}/g, (_, key) => variables[key])
  }
  const macros = new Map([...script.matchAll(/^!macro (\w+)([^\n]*)\n([\s\S]*?)^!macroend/gm)]
    .map(([, name, parameters, body]) => [name, { parameters: parameters.trim().split(/\s+/).filter(Boolean), body }]))
  const registry = new Map()
  const keyValue = (key, name) => `${key}|${name}`
  const write = (key, name, value) => registry.set(keyValue(key, name), value)
  const read = (key, name) => registry.get(keyValue(key, name))
  function execute(name, args = []) {
    const macro = macros.get(name)
    assert.ok(macro, name)
    const values = { ...variables, ...Object.fromEntries(macro.parameters.map((key, i) => [key, args[i]])) }
    const expanded = macro.body.replace(/\$\{(\w+)\}/g, (_, key) => { assert.ok(key in values, key); return values[key] })
    let enabled = true
    for (const line of expanded.split('\n').map(x => x.trim()).filter(Boolean)) {
      const branch = line.match(/^!if "([^"]*)" == "([^"]*)"$/)
      if (branch) { enabled = branch[1] === branch[2]; continue }
      if (line === '!else') { enabled = !enabled; continue }
      if (line === '!endif') { enabled = true; continue }
      if (!enabled || line.startsWith(';') || line.startsWith('System::Call')) continue
      const nested = line.match(/^!insertmacro (\w+)(.*)$/)
      if (nested) { execute(nested[1], [...nested[2].matchAll(/"([^"]*)"/g)].map(x => x[1])); continue }
      const put = line.match(/^WriteRegStr HKCU "([^"]*)" "([^"]*)" (.*)$/)
      if (put) { write(put[1], put[2], put[3].slice(1, -1)); continue }
      const remove = line.match(/^DeleteRegValue HKCU "([^"]*)" "([^"]*)"$/)
      if (remove) { registry.delete(keyValue(remove[1], remove[2])); continue }
      const tree = line.match(/^DeleteRegKey (\/ifempty )?HKCU "([^"]*)"$/)
      if (tree) {
        // Bundled NSIS 3.0.4.1 /ifempty checks subkeys, NOT named values.
        // OpenWithProgids contains values, so deleting it would erase other apps.
        const hasSubkeys = [...registry.keys()].some(key => key.startsWith(tree[2] + '\\'))
        if (!tree[1] || !hasSubkeys) for (const key of registry.keys()) {
          if (key.startsWith(tree[2] + '|') || key.startsWith(tree[2] + '\\')) registry.delete(key)
        }
        continue
      }
      assert.fail(`Unrecognized NSIS operation: ${line}`)
    }
  }
  return { registry, execute, write, read }
}

test('install, reinstall and uninstall preserve the previous defaults and other Open With handlers', () => {
  const h = registryHarness()
  h.write('Software\\Classes\\.docx', '', 'Word.Document.12')
  h.write('Software\\Classes\\.pdf\\OpenWithProgids', 'AcroExch.Document', '')
  h.write('Software\\Microsoft\\Windows\\CurrentVersion\\Explorer\\FileExts\\.pdf\\UserChoice', 'ProgId', 'MSEdgePDF')
  h.write('Software\\RegisteredApplications', 'Other', 'Software\\Other\\Capabilities')
  const previous = new Map(h.registry)
  h.execute('AwdRegisterFileAssociations')
  // The real NSIS upgrade uninstalls the old version before registering again.
  h.execute('AwdUnregisterFileAssociations')
  assert.deepEqual(h.registry, previous)
  h.execute('AwdRegisterFileAssociations')
  for (const [key, value] of previous) assert.equal(h.registry.get(key), value)
  assert.equal(h.read('Software\\Classes\\.docx\\OpenWithProgids', 'com.aiworkdeck.desktop.Document'), '')
  assert.equal(h.read('Software\\AI WorkDeck\\Capabilities\\FileAssociations', '.pdf'), 'com.aiworkdeck.desktop.Document')
  assert.equal(h.read('Software\\Classes\\com.aiworkdeck.desktop.Document\\shell\\open\\command', ''), String.raw`$\"$INSTDIR\AI WorkDeck.exe$\" $\"%1$\"`)
  h.execute('AwdUnregisterFileAssociations')
  assert.deepEqual(h.registry, previous)
})

// Windows checks the repo out with CRLF line endings: every macro parse below must work on both
const crlf = (text) => text.replace(/\r?\n/g, '\r\n')
function macroLines(text, name) {
  const body = text.match(new RegExp(`!macro ${name}\\r?\\n([\\s\\S]*?)!macroend`))
  assert.ok(body, `${name} macro exists`)
  return body[1].split(/\r?\n/).map(x => x.trim()).filter(Boolean)
}

// dev-board#2388: uninstall leaves no empty "Software\AI WorkDeck" key, but never deletes one that still holds something
test('uninstall removes the empty Software\\AI WorkDeck key and keeps it when something else is inside', () => {
  for (const text of [script, crlf(script)]) {
    const lines = macroLines(text, 'AwdUnregisterFileAssociations')
    const capabilities = lines.indexOf('DeleteRegKey HKCU "${AWD_FILE_CAPABILITIES}"')
    const parent = lines.indexOf('DeleteRegKey /ifempty HKCU "Software\\${AWD_BRAND_NAME}"')
    assert.ok(capabilities >= 0 && parent > capabilities, 'the parent key goes after its Capabilities subkey, and only if empty')
  }
  const h = registryHarness()
  h.write('Software\\AI WorkDeck\\Other', 'kept', 'yes')
  h.execute('AwdRegisterFileAssociations')
  h.execute('AwdUnregisterFileAssociations')
  assert.equal(h.read('Software\\AI WorkDeck\\Other', 'kept'), 'yes', '/ifempty: a key with a subkey left in it stays')
})

// dev-board#2388: every install copies its setup (~600 MB) into the installing user's %LOCALAPPDATA%\<name>-updater
// (electron-builder switches to the current context for that copy). A real uninstall removes that folder, also from an
// all-users uninstaller, which runs in the all context; an update (the old uninstaller runs with --updated,
// ${isUpdated}) must leave it, because electron-builder copies the new setup there right after.
function uninstallFolderRemovals(isUpdated, installMode = 'CurrentUser', text = installer) {
  const dir = brandDefines.match(/^!define AWD_UPDATER_CACHE_DIR "([^"]*)"/m)[1]
  let context = installMode === 'all' ? 'all' : 'current'
  const removed = []
  const stack = []
  for (const line of macroLines(text, 'AwdRemoveUpdaterCache')) {
    if (line === '${ifNot} ${isUpdated}') { stack.push(!isUpdated); continue }
    if (line === '${if} ${isUpdated}') { stack.push(isUpdated); continue }
    if (line === '${if} $installMode == "all"') { stack.push(installMode === 'all'); continue }
    if (/^\$\{endIf\}$/i.test(line)) { stack.pop(); continue }
    if (line.startsWith(';')) continue
    const shell = line.match(/^SetShellVarContext (current|all)$/)
    if (shell) { if (stack.every(Boolean)) context = shell[1]; continue }
    const rm = line.match(/^RMDir \/r "([^"]*)"$/)
    assert.ok(rm, `Unrecognized NSIS operation: ${line}`)
    if (stack.every(Boolean)) removed.push(`${context}:` + rm[1].replace('${AWD_UPDATER_CACHE_DIR}', dir))
  }
  assert.equal(stack.length, 0, 'balanced ${if}/${endIf}')
  assert.equal(context, installMode === 'all' ? 'all' : 'current', 'the shell context is restored afterwards')
  return removed
}

test('a real uninstall removes the updater cache folder; an update leaves it', () => {
  const name = require('../package.json').name
  assert.match(installer, /!macro customUnInstall\s+!insertmacro AwdUnregisterFileAssociations\s+!insertmacro AwdRemoveUpdaterCache\s+!macroend/)
  const cache = `current:$LOCALAPPDATA\\${name.toLowerCase()}-updater`
  for (const text of [installer, crlf(installer)]) {
    assert.deepEqual(uninstallFolderRemovals(false, 'CurrentUser', text), [cache],
      'the folder electron-builder names <package name>-updater (APP_INSTALLER_STORE_FILE), in the user\'s own folder')
    assert.deepEqual(uninstallFolderRemovals(false, 'all', text), [cache], 'an all-users uninstall still clears the user\'s copy')
    assert.deepEqual(uninstallFolderRemovals(true, 'CurrentUser', text), [], 'update path: nothing removed, the new setup lives there')
    assert.deepEqual(uninstallFolderRemovals(true, 'all', text), [], 'update path, all users: nothing removed')
  }
  assert.equal(config.nsis.deleteAppDataOnUninstall, false, 'user settings in %APPDATA% stay, as before')
})
