// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The desktop shell takes its identity from the brand folder (brand/README.md).
const test = require('node:test')
const assert = require('node:assert/strict')
const { execFileSync } = require('node:child_process')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')

const { readBrand } = require('../main/brand')
const { loadBrand } = require('../../brand/tools/lib/brand.cjs')
const { builderConfig, nsisDefines } = require('../electron-builder.config.cjs')

const DESKTOP = path.join(__dirname, '..')
const ACME = path.join(DESKTOP, '../brand/fixtures/acme')

test('the default brand gives the installer exactly the identity it always had', () => {
  const dir = path.join(DESKTOP, '../brand/aiworkdeck')
  const icon = path.join(dir, 'logo/app-icon-desktop.png')
  assert.deepEqual(builderConfig(loadBrand({ dir })), {
    appId: 'com.aiworkdeck.desktop',
    productName: 'AI WorkDeck',
    copyright: 'Copyright 2026 BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED and AI WorkDeck contributors. Licensed under the GNU AGPL v3.0 or later. Source: https://github.com/AI-WorkDeck/aiworkdeck',
    extraMetadata: { name: 'aiworkdeck-desktop', description: 'AI WorkDeck', author: { name: 'AI WorkDeck contributors' } },
    mac: { icon },
    win: { icon, signtoolOptions: { sign: 'scripts/sign-win.js' } },
    dmg: { title: 'AI WorkDeck ${version}', background: path.join(dir, 'art/dmg-background.png') },
    nsis: {
      installerSidebar: path.join(dir, 'art/installer-sidebar.bmp'),
      uninstallerSidebar: path.join(dir, 'art/installer-sidebar.bmp'),
      installerHeader: path.join(dir, 'art/installer-header.bmp'),
      shortcutName: 'AI WorkDeck',
    },
  })
  assert.equal(nsisDefines(loadBrand({ dir }).brand), [
    '!define AWD_BRAND_NAME "AI WorkDeck"',
    '!define AWD_FILE_PROGID "com.aiworkdeck.desktop.Document"',
    '!define AWD_UPDATER_CACHE_DIR "aiworkdeck-desktop-updater"',
    '!define AWD_UI_TERMS_URL "https://www.aiworkdeck.com/zh/legal/terms"',
    '!define AWD_UI_PRIVACY_URL "https://www.aiworkdeck.com/zh/legal/privacy"',
    '',
  ].join('\n'))
  // package.json keeps the npm name: Electron takes the userData folder of a source run from it
  assert.equal(require('../package.json').name, 'aiworkdeck-desktop')
})

test('every checkout has the same line ends, so that a build on Windows changes no committed file', () => {
  const files = ['frontend/business-plugin-stamps/search.json', 'backend/src/main/resources/style-profiles/house-default.json']
  const out = execFileSync('git', ['check-attr', 'eol', '--', ...files], { cwd: path.join(DESKTOP, '..'), encoding: 'utf8' })
  assert.deepEqual(out.trim().split(/\r?\n/), files.map((file) => `${file}: eol: lf`))
})

test('package.json "build" extends the brand part and holds no brand value itself', () => {
  const { build } = require('../package.json')
  assert.equal(build.extends, 'electron-builder.config.cjs')
  assert.doesNotMatch(JSON.stringify(build), /ai\s?workdeck|gong fu/i)
  assert.deepEqual(build.extraResources.at(-1), { from: 'bundled/brand/brand.json', to: 'brand.json' })
})

test('another brand: no default value is left in the installer configuration', () => {
  const loaded = loadBrand({ dir: ACME })
  const config = builderConfig(loaded)
  assert.equal(config.appId, 'example.acmedesk.desktop')
  assert.equal(config.extraMetadata.name, 'acmedesk-desktop')
  assert.deepEqual(config.extraMetadata.author, { name: 'Acme Testing Ltd' })
  assert.equal(config.copyright, 'Copyright 2026 Acme Testing Ltd. Licensed under the GNU AGPL v3.0 or later.', 'no source link in this brand, so no sentence about it')
  const text = JSON.stringify(config).replaceAll(JSON.stringify(ACME).slice(1, -1), '') + nsisDefines(loaded.brand)
  assert.doesNotMatch(text, /ai\s?workdeck|gong fu/i)
})

test('a brand without installer pictures gets the drawn ones, never those of another brand', () => {
  const config = builderConfig(loadBrand({ dir: path.join(DESKTOP, '../brand/fixtures/onesite') }))
  const drawn = path.join(DESKTOP, 'bundled/brand/art')
  assert.equal(config.dmg.background, path.join(drawn, 'dmg-background.png'))
  assert.equal(config.nsis.installerSidebar, path.join(drawn, 'installer-sidebar.bmp'))
  assert.equal(config.nsis.installerHeader, path.join(drawn, 'installer-header.bmp'))
})

// Colours are the brand's too: a default colour written into a page or window would show up in every brand.
test('the shell and the installer pages write no palette colour of the default brand', () => {
  const { light, dark } = require('../../brand/aiworkdeck/palette.json').roles
  const roles = ['bg', 'surface', 'surface-2', 'text', 'text-2', 'border', 'accent', 'accent-hover', 'accent-text', 'mint']
  const hex = new Set([light, dark].flatMap((mode) => roles.map((r) => mode[r])).filter((c) => /^#/.test(c) && !/^#(\w)\1{5}$/.test(c)))
  const forms = [...hex].flatMap((c) => [c, [1, 3, 5].map((i) => parseInt(c.slice(i, i + 2), 16)).join(',')])
  const pages = ['build/dmg-background.html', ...fs.readdirSync(path.join(DESKTOP, 'build/win')).filter((f) => f.endsWith('.html')).map((f) => `build/win/${f}`)]
  const files = [...pages, ...fs.readdirSync(path.join(DESKTOP, 'main')).filter((f) => f.endsWith('.js')).map((f) => `main/${f}`)]
  assert.ok(pages.length >= 6)
  for (const file of files) {
    const code = fs.readFileSync(path.join(DESKTOP, file), 'utf8').replace(/(\d), (?=\d)/g, '$1,').toUpperCase()
    for (const colour of forms) assert.ok(!code.includes(colour.toUpperCase()), `${file} writes ${colour}`)
  }
})

test('installer file names: ours stay as released, another brand uses ids.desktop.artifactBaseName', () => {
  const ours = builderConfig(loadBrand({ dir: path.join(DESKTOP, '../brand/aiworkdeck') }))
  // electron-builder's own names give "AI WorkDeck-0.97.2-arm64.dmg" and "AI WorkDeck Setup 0.97.2.exe" (fixtures/released-0.97.2.json)
  assert.equal(ours.dmg.artifactName, undefined)
  assert.equal(ours.nsis.artifactName, undefined)
  const onesite = builderConfig(loadBrand({ dir: path.join(DESKTOP, '../brand/fixtures/onesite') }))
  assert.equal(onesite.dmg.artifactName, 'Solo-Desk-${version}-${arch}.${ext}')
  assert.equal(onesite.nsis.artifactName, 'Solo-Desk-Setup-${version}.${ext}')
})

// The progress bar and the frame of the one-click installer are drawn by Windows, not by the pictures
test('native colours of the Windows installer: ours stay as they were, another brand has its own', () => {
  const colours = (dir) => {
    const env = { ...process.env, AWD_BRAND_DIR: dir }
    delete env.NODE_TEST_CONTEXT
    return execFileSync(process.execPath, ['--input-type=module', '-e', "import { nativeColours } from './scripts/installer-art.mjs'; console.log(nativeColours())"], { cwd: DESKTOP, env, encoding: 'utf8' }).trim().split('\n')
  }
  assert.deepEqual(colours(''), ['!define AWD_UI_BAR_BGR 0x004C7A1E', '!define AWD_UI_TRACK_BGR 0x00EEF2EC', '!define AWD_UI_FRAME_BGR 0x00DFE5DC'])
  const acme = colours(ACME)
  const { accent } = loadBrand({ dir: ACME }).palette.roles.light
  assert.equal(acme[0], `!define AWD_UI_BAR_BGR 0x00${accent.slice(5, 7)}${accent.slice(3, 5)}${accent.slice(1, 3)}`.replace(/0x\w+$/, (h) => `0x${h.slice(2).toUpperCase()}`))
  const engine = fs.readFileSync(path.join(DESKTOP, 'build/win/awd-oneclick-ui.nsh'), 'utf8')
  for (const line of acme) assert.ok(engine.includes('${' + line.split(' ')[1] + '}'), line)
  assert.doesNotMatch(engine, /0x004C7A1E|0x00EEF2EC|0x00DFE5DC/)
})

test('the installer opens the legal pages of the main site', () => {
  const { brand } = loadBrand({ dir: ACME })
  assert.match(nsisDefines({ ...brand, sites: { ...brand.sites, default: 'intl' } }), /AWD_UI_TERMS_URL "https:\/\/www\.acmedesk\.test\/en\/legal\/terms"/)
})

test('NSIS defines escape quotes and dollar signs', () => {
  const { brand } = loadBrand({ dir: ACME })
  assert.match(nsisDefines({ ...brand, name: { full: 'A "$B"' } }), /^!define AWD_BRAND_NAME "A \$\\"\$\$B\$\\""$/m)
})

test('a source run follows AWD_BRAND_DIR; an installed app reads only the copy in its resources', (t) => {
  assert.equal(readBrand({ env: {} }).id, 'aiworkdeck')
  assert.equal(readBrand({ env: { AWD_BRAND_DIR: ACME } }).id, 'acme')
  const resourcesPath = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-brand-'))
  t.after(() => fs.rmSync(resourcesPath, { recursive: true, force: true }))
  const installed = { dir: path.join(resourcesPath, 'app.asar', 'main'), resourcesPath, env: { AWD_BRAND_DIR: ACME } }
  assert.throws(() => readBrand(installed), /brand\.json/, 'never falls back to another brand')
  fs.writeFileSync(path.join(resourcesPath, 'brand.json'), '{"id":"packaged"}')
  assert.equal(readBrand(installed).id, 'packaged')
})

test('a palette colour may be written as rgb() or rgba() too', () => {
  const { channels } = require('../main/brand')
  assert.deepEqual(channels('#0B1F1C'), [11, 31, 28, 1])
  assert.deepEqual(channels('rgb(1, 2, 3)'), [1, 2, 3, 1])
  assert.deepEqual(channels('rgba(10,20,30,0.2)'), [10, 20, 30, 0.2])
})

test('a brand with a light theme only gives the shell its light colours in both modes', () => {
  const { palette, features } = readBrand({ env: { AWD_BRAND_DIR: path.join(DESKTOP, '../brand/fixtures/onesite') } })
  assert.equal(features.darkMode, false)
  assert.deepEqual(palette.dark, palette.light)
})

test('data folder and ports of a running app come from the brand', () => {
  const script = `const os = require('os'), path = require('path')
    console.log(JSON.stringify([path.relative(os.homedir(), require('./main/awd-home').dataDir({})), require('./main/services/backend-service').DESKTOP_PORT_CHAIN]))`
  const run = (dir) => {
    const env = { ...process.env, AWD_BRAND_DIR: dir }
    delete env.NODE_TEST_CONTEXT
    return JSON.parse(execFileSync(process.execPath, ['-e', script], { cwd: DESKTOP, env, encoding: 'utf8' }))
  }
  assert.deepEqual(run(''), ['.aiworkdeck', [5269, 5369, 5169]])
  assert.deepEqual(run(ACME), ['.acmedesk', [5469, 5569, 5669]])
})

/** A copy of acme with the skills given as { 'folder/file': text }. */
function withSkills(t, files) {
  const dir = path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'awd-brand-skills-')), 'acme')
  t.after(() => fs.rmSync(path.dirname(dir), { recursive: true, force: true }))
  fs.cpSync(ACME, dir, { recursive: true })
  fs.rmSync(path.join(dir, 'skills'), { recursive: true, force: true })
  for (const [name, text] of Object.entries(files)) {
    fs.mkdirSync(path.dirname(path.join(dir, 'skills', name)), { recursive: true })
    fs.writeFileSync(path.join(dir, 'skills', name), text)
  }
  return loadBrand({ dir })
}
const skillMd = (name) => `---\nname: ${name}\ndescription: A skill of this brand.\n---\n\nDo it.\n`

test('skills of the brand folder are packaged next to ours, on both systems', (t) => {
  const loaded = withSkills(t, { 'acme-lease-check/SKILL.md': skillMd('acme-lease-check').replaceAll('\n', '\r\n'), 'acme-memo/skill.yml': 'id: acme-memo\n' })
  const config = builderConfig(loaded)
  for (const { extraResources } of [config.mac, config.win]) assert.deepEqual(extraResources, [{ from: path.join(loaded.dir, 'skills'), to: 'skills', filter: ['**/*', '!**/.*'] }])
  // A list at the top, or one under mac or win in package.json, would replace the other one
  assert.equal(config.extraResources, undefined)
  const { build } = require('../package.json')
  assert.deepEqual([build.mac.extraResources, build.win.extraResources], [undefined, undefined])
  for (const files of [{}, { 'README.md': 'no skill yet' }]) assert.equal(builderConfig(withSkills(t, files)).mac.extraResources, undefined)
})

test('a brand skill never takes the place of one of ours, also not one of a plugin', (t) => {
  const refused = (files, reason) => assert.throws(() => builderConfig(withSkills(t, files)), reason)
  refused({ 'contract-review/SKILL.md': skillMd('contract-review') }, /Skill "contract-review" .*comes with the app/)
  refused({ 'contract-review/skill.yml': 'id: contract-review' }, /Skill "contract-review" .*comes with the app/)
  refused({ 'pitch-materials-workflow/SKILL.md': skillMd('pitch-materials-workflow') }, /Skill "pitch-materials-workflow" .*comes with the app/)
  refused({ 'my-review/SKILL.md': skillMd('contract-review') }, /my-review.*must be the same.*"contract-review"/)
  refused({ 'contract-review/SKILL.md': skillMd('my-review') }, /must be the same/)
  refused({ 'Contract Review/SKILL.md': skillMd('Contract Review') }, /must be the same.*"Contract Review"/)
  refused({ 'my-skill/SKILL.md': 'No header' }, /my-skill.*must be the same/)
  refused({ 'my-skill/notes.txt': 'x' }, /my-skill is no skill/)
})

test('electron-builder.config writes brand.json atomically and isolates test outputs via loadForOutDir (dev-board#3013)', async (t) => {
  const { spawn } = require('node:child_process')
  const outDir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-brand-atomic-'))
  t.after(() => fs.rmSync(outDir, { recursive: true, force: true }))
  const target = path.join(outDir, 'bundled/brand/brand.json')
  const env = { ...process.env, AWD_BRAND_DIR: '' }
  delete env.AWD_BRAND_BUILD_OUT_DIR
  delete env.NODE_TEST_CONTEXT
  // Seed the target file before concurrent writers and readers start
  execFileSync(process.execPath, ['-e', "require('./electron-builder.config.cjs').loadForOutDir(process.argv[1])", outDir], { cwd: DESKTOP, env })
  assert.equal(JSON.parse(fs.readFileSync(target, 'utf8')).id, 'aiworkdeck')

  const runWorker = (code, args = [], procEnv = env) => new Promise((resolve, reject) => {
    const child = spawn(process.execPath, ['-e', code, ...args], { cwd: DESKTOP, env: procEnv, stdio: ['ignore', 'pipe', 'pipe'] })
    let out = '', err = ''
    child.stdout.on('data', (d) => { out += d })
    child.stderr.on('data', (d) => { err += d })
    child.on('error', reject)
    child.on('close', (code) => resolve({ code, out, err }))
  })
  const writerCode = "const cfg = require('./electron-builder.config.cjs'); for (let i = 0; i < 40; i++) cfg.loadForOutDir(process.argv[1]);"
  // Windows refuses to replace a file while any process has it open. Readers that never let go blocked the writers past
  // their last retry, so each one lets go between two reads, and reads for as long as the writers write.
  const written = path.join(outDir, 'written')
  const readerCode = `
    const fs = require('node:fs');
    const [file, written] = ${JSON.stringify([target, written])};
    const rest = new Int32Array(new SharedArrayBuffer(4));
    let reads = 0;
    while (!fs.existsSync(written)) {
      let text;
      try { text = fs.readFileSync(file, 'utf8') } catch (err) {
        // While a file is being replaced, Windows can refuse to open it or call it missing for a moment (up to 0.27 s
        // measured). The test is about half-written content, so try again; the count below makes sure enough was read.
        if (process.platform !== 'win32' || err.syscall !== 'open' || !['ENOENT', 'EPERM'].includes(err.code)) throw err;
      }
      if (text !== undefined) {
        const parsed = JSON.parse(text);
        if (parsed.id !== 'aiworkdeck') throw new Error('unexpected brand id: ' + parsed.id);
        reads++;
      }
      Atomics.wait(rest, 0, 0, 1);
    }
    if (reads < 5) throw new Error('only ' + reads + ' reads while the file was being replaced');
  `
  const readers = [runWorker(readerCode), runWorker(readerCode)]
  const writers = await Promise.all([runWorker(writerCode, [outDir]), runWorker(writerCode, [outDir])])
  fs.writeFileSync(written, '')
  for (const res of [...writers, ...await Promise.all(readers)]) assert.equal(res.code, 0, res.err || res.out)
  assert.equal(JSON.parse(fs.readFileSync(target, 'utf8')).id, 'aiworkdeck')
  // No stray temporary files left next to brand.json or brand.nsh
  assert.deepEqual(fs.readdirSync(path.join(outDir, 'bundled/brand')), ['brand.json'])
  assert.deepEqual(fs.readdirSync(path.join(outDir, 'build/win/generated')), ['brand.nsh'])

  // Parallel probes of different brands isolate their outputs instead of clobbering each other
  const acmeHome = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-brand-probe-'))
  const defaultOut = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-brand-default-'))
  t.after(() => {
    fs.rmSync(acmeHome, { recursive: true, force: true })
    fs.rmSync(defaultOut, { recursive: true, force: true })
  })
  const runProc = (args, procEnv) => new Promise((resolve, reject) => {
    const child = spawn(process.execPath, args, { cwd: DESKTOP, env: procEnv, stdio: ['ignore', 'pipe', 'pipe'] })
    let out = '', err = ''
    child.stdout.on('data', (d) => { out += d })
    child.stderr.on('data', (d) => { err += d })
    child.on('error', reject)
    child.on('close', (code) => resolve({ code, out, err }))
  })
  const probe = path.join(DESKTOP, '../brand/tools/snapshots/desktop-probe.cjs')
  const [acmeRes, defRes] = await Promise.all([
    runProc([probe, path.join(DESKTOP, '..'), acmeHome], { ...env, AWD_BRAND_DIR: ACME }),
    runWorker("require('./electron-builder.config.cjs').loadForOutDir(process.argv[1])", [defaultOut], { ...env, AWD_BRAND_DIR: '' }),
  ])
  assert.equal(acmeRes.code, 0, acmeRes.err)
  assert.equal(defRes.code, 0, defRes.err)
  assert.equal(JSON.parse(acmeRes.out).packaged.dataDir, '.acmedesk')
  assert.equal(JSON.parse(fs.readFileSync(path.join(defaultOut, 'bundled/brand/brand.json'), 'utf8')).id, 'aiworkdeck')
})

test('real packaging fails fast if AWD_BRAND_BUILD_OUT_DIR is set instead of packaging a stale brand (dev-board#3013)', async (t) => {
  const { spawnSync } = require('node:child_process')
  const { build } = require('../package.json')
  const { from } = build.extraResources.find((r) => r.to === 'brand.json')
  // Run against an isolated project copy so parallel test processes never touch the shared checkout
  const repoRoot = path.join(DESKTOP, '..')
  const sandboxRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-brand-pack-sandbox-'))
  const sandboxDesktop = path.join(sandboxRoot, 'desktop')
  const redirectDir = path.join(sandboxRoot, 'redirect')
  const packOut = path.join(sandboxRoot, 'pack-out')
  fs.mkdirSync(sandboxDesktop, { recursive: true })
  fs.mkdirSync(redirectDir, { recursive: true })
  fs.mkdirSync(packOut, { recursive: true })
  t.after(() => fs.promises.rm(sandboxRoot, { recursive: true, force: true, maxRetries: 5, retryDelay: 50 }))

  for (const dir of ['brand', 'backend', 'official-plugins']) {
    fs.symlinkSync(path.join(repoRoot, dir), path.join(sandboxRoot, dir), 'junction')
  }
  for (const dir of ['main', 'node_modules', 'scripts']) {
    fs.symlinkSync(path.join(DESKTOP, dir), path.join(sandboxDesktop, dir), 'junction')
  }
  for (const file of ['package.json', 'electron-builder.config.cjs']) {
    fs.copyFileSync(path.join(DESKTOP, file), path.join(sandboxDesktop, file))
  }

  const stdBrandFile = path.join(sandboxDesktop, from)
  const stdNshFile = path.join(sandboxDesktop, 'build/win/generated/brand.nsh')
  const baseEnv = { ...process.env }
  for (const key of ['AWD_BRAND_DIR', 'AWD_BRAND_BUILD_OUT_DIR', 'BUILD_PROFILE', 'AWD_BUILD_PROFILE', 'CLEAN_UPDATE_MANIFEST_URL', 'NODE_TEST_CONTEXT']) delete baseEnv[key]

  // 1. Seed the sandbox's standard packaging directory with a stale third-party brand (acme)
  execFileSync(process.execPath, ['-e', "require('./electron-builder.config.cjs')()"], { cwd: sandboxDesktop, env: { ...baseEnv, AWD_BRAND_DIR: ACME } })
  assert.equal(JSON.parse(fs.readFileSync(stdBrandFile, 'utf8')).id, 'acme')

  // 2. Real electron-builder CLI entry with non-empty AWD_BRAND_BUILD_OUT_DIR must fail immediately
  const cli = require.resolve('electron-builder/cli.js')
  const res = spawnSync(process.execPath, [cli, '--dir', `-c.directories.output=${packOut}`], {
    cwd: sandboxDesktop,
    env: { ...baseEnv, AWD_BRAND_DIR: '', AWD_BRAND_BUILD_OUT_DIR: redirectDir, CSC_IDENTITY_AUTO_DISCOVERY: 'false' },
    encoding: 'utf8',
  })
  assert.notEqual(res.status, 0, 'electron-builder must reject non-empty AWD_BRAND_BUILD_OUT_DIR')
  assert.match(`${res.stdout}\n${res.stderr}`, /AWD_BRAND_BUILD_OUT_DIR/)
  assert.match(`${res.stdout}\n${res.stderr}`, /bundled\/brand\/brand\.json/)
  assert.equal(fs.existsSync(path.join(redirectDir, 'bundled/brand/brand.json')), false, 'must fail before writing redirected output')
  assert.deepEqual(fs.readdirSync(packOut), [], 'must not produce any packaged output')

  // 3. Even a redirected config from loadForOutDir refuses beforePack if handed to electron-builder
  const redirectedCfg = require(path.join(sandboxDesktop, 'electron-builder.config.cjs')).loadForOutDir(redirectDir)
  assert.throws(() => redirectedCfg.beforePack(), /redirected brand output/)

  // 4. Empty string / unset AWD_BRAND_BUILD_OUT_DIR uses the standard directory and replaces stale acme
  execFileSync(process.execPath, ['-e', "require('./electron-builder.config.cjs')()"], { cwd: sandboxDesktop, env: { ...baseEnv, AWD_BRAND_DIR: '', AWD_BRAND_BUILD_OUT_DIR: '' } })
  const refreshed = JSON.parse(fs.readFileSync(stdBrandFile, 'utf8'))
  assert.equal(refreshed.id, 'aiworkdeck')
  assert.equal(refreshed.ids.dataDirName, '.aiworkdeck')
  assert.deepEqual(refreshed.ids.ports, [5269, 5369, 5169])
  assert.match(fs.readFileSync(stdNshFile, 'utf8'), /AWD_BRAND_NAME "AI WorkDeck"/)
})
