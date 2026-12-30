// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test')
const assert = require('node:assert')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')
const { spawnSync } = require('node:child_process')
const afterPack = require('../scripts/after-pack')
const { pruneFrameworkLocales } = afterPack
const { writeFrontend, code: frontendCode } = require('../../frontend/tests/build/vue-shared-fixture.cjs')

// 安装包瘦身 dev-board#528：electronLanguages 在 mac 上只裁 Contents/Resources/*.lproj，
// 真正的语言包（Electron Framework 里的 55 个 lproj / 约 37MB）要靠 afterPack 自己删。
// 这组用例守两件事：① 只有白名单里的 lproj 留下来，其余连同字节一起消失；
// ② 非 darwin 的构建一个文件都不许动——Windows 的 locales/*.pak 归 electronLanguages 管，
// 这里再插一手只会删错东西。

const FRAMEWORK_RESOURCES = path.join(
  'Contents', 'Frameworks', 'Electron Framework.framework', 'Versions', 'A', 'Resources',
)

/** 造一份最小的 .app：五个 lproj 各放一个 locale.pak，外加一个非 lproj 的邻居。 */
function makeApp(root, productFilename = 'AI WorkDeck') {
  const resourcesDir = path.join(root, `${productFilename}.app`, FRAMEWORK_RESOURCES)
  fs.mkdirSync(resourcesDir, { recursive: true })
  const sizes = { 'en.lproj': 10, 'zh_CN.lproj': 20, 'Base.lproj': 30, 'sv.lproj': 40, 'af.lproj': 50 }
  for (const [name, size] of Object.entries(sizes)) {
    fs.mkdirSync(path.join(resourcesDir, name))
    fs.writeFileSync(path.join(resourcesDir, name, 'locale.pak'), Buffer.alloc(size, 1))
  }
  // lproj 之外的东西必须原样留下
  fs.writeFileSync(path.join(resourcesDir, 'Info.plist'), 'plist')
  fs.mkdirSync(path.join(resourcesDir, 'MainMenu.nib'))
  fs.writeFileSync(path.join(resourcesDir, 'MainMenu.nib', 'keyedobjects.nib'), 'nib')
  fs.mkdirSync(path.join(root, `${productFilename}.app`, 'Contents/Resources/jre/legal'), { recursive: true })
  writeBrand(path.join(root, `${productFilename}.app`, 'Contents/Resources'))
  writeBrand(path.join(root, 'resources'))
  writeFrontend(path.join(root, `${productFilename}.app`, 'Contents/Resources/frontend/dist/build/h5'))
  return { resourcesDir, sizes }
}

function writeBrand(resources, features = { buildProfile: 'standard' }) {
  fs.mkdirSync(resources, { recursive: true })
  fs.writeFileSync(path.join(resources, 'brand.json'), JSON.stringify({ features }))
}

function mkTmp() {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-after-pack-'))
  writeFrontend(path.join(root, 'resources/frontend/dist/build/h5'))
  return root
}

for (const platform of ['darwin', 'win32']) {
  test(`afterPack rejects a stale frontend on ${platform}`, async t => {
    const root = mkTmp()
    t.after(() => fs.rmSync(root, { recursive: true, force: true }))
    makeApp(root)
    const resources = platform === 'darwin' ? 'AI WorkDeck.app/Contents/Resources' : 'resources'
    writeFrontend(path.join(root, resources, 'frontend/dist/build/h5'), frontendCode.replace('type,true)', 'type)'))
    await assert.rejects(() => afterPack({ appOutDir: root, electronPlatformName: platform,
      packager: { appInfo: { productFilename: 'AI WorkDeck' } } }), /fourth argument true/)
  })
}

test('pruneFrameworkLocales 留白名单、删其余，返回删除清单与字节数', () => {
  const root = mkTmp()
  try {
    const { resourcesDir } = makeApp(root)
    const res = pruneFrameworkLocales(resourcesDir, ['en.lproj', 'zh_CN.lproj', 'Base.lproj'])

    assert.deepStrictEqual(res.removed.sort(), ['af.lproj', 'sv.lproj'])
    assert.strictEqual(res.keptCount, 3)
    assert.strictEqual(res.bytes, 40 + 50)

    const left = fs.readdirSync(resourcesDir).sort()
    assert.deepStrictEqual(left, [
      'Base.lproj', 'Info.plist', 'MainMenu.nib', 'en.lproj', 'zh_CN.lproj',
    ].sort())
    // 保留的 lproj 内容原封不动
    assert.strictEqual(fs.readFileSync(path.join(resourcesDir, 'en.lproj', 'locale.pak')).length, 10)
    assert.strictEqual(fs.readFileSync(path.join(resourcesDir, 'Info.plist'), 'utf8'), 'plist')
  } finally {
    fs.rmSync(root, { recursive: true, force: true })
  }
})

test('白名单里没有的目录不存在时不报错（Base.lproj 当前 Electron 版本里就没有）', () => {
  const root = mkTmp()
  try {
    const { resourcesDir } = makeApp(root)
    fs.rmSync(path.join(resourcesDir, 'Base.lproj'), { recursive: true })
    const res = pruneFrameworkLocales(resourcesDir, afterPack.KEEP_LPROJ)
    assert.strictEqual(res.keptCount, 2)
    assert.deepStrictEqual(res.removed.sort(), ['af.lproj', 'sv.lproj'])
  } finally {
    fs.rmSync(root, { recursive: true, force: true })
  }
})

test('Resources 目录不存在时抛错，不静默 no-op', () => {
  const root = mkTmp()
  try {
    assert.throws(
      () => pruneFrameworkLocales(path.join(root, 'nope'), ['en.lproj']),
      /Electron Framework Resources not found/,
    )
  } finally {
    fs.rmSync(root, { recursive: true, force: true })
  }
})

test('afterPack 钩子在 darwin 上裁掉多余语言包', async () => {
  const root = mkTmp()
  try {
    const { resourcesDir } = makeApp(root)
    await afterPack({
      appOutDir: root,
      electronPlatformName: 'darwin',
      packager: { appInfo: { productFilename: 'AI WorkDeck' } },
    })
    assert.deepStrictEqual(
      fs.readdirSync(resourcesDir).filter((n) => n.endsWith('.lproj')).sort(),
      ['Base.lproj', 'en.lproj', 'zh_CN.lproj'],
    )
  } finally {
    fs.rmSync(root, { recursive: true, force: true })
  }
})

test('afterPack 钩子在非 darwin 上一个文件都不动', async () => {
  const root = mkTmp()
  try {
    const { resourcesDir } = makeApp(root)
    const before = fs.readdirSync(resourcesDir).sort()
    for (const platform of ['win32', 'linux']) {
      await afterPack({
        appOutDir: root,
        electronPlatformName: platform,
        packager: { appInfo: { productFilename: 'AI WorkDeck' } },
      })
    }
    assert.deepStrictEqual(fs.readdirSync(resourcesDir).sort(), before)
    assert.strictEqual(before.filter((n) => n.endsWith('.lproj')).length, 5)
  } finally {
    fs.rmSync(root, { recursive: true, force: true })
  }
})

test('Mac afterPack makes JRE legal files owner-writable without changing bytes, executable bits or external symlinks', { skip: process.platform === 'win32' }, async () => {
  const root = mkTmp()
  try {
    makeApp(root)
    const legal = path.join(root, 'AI WorkDeck.app/Contents/Resources/jre/legal/java.xml')
    fs.mkdirSync(legal)
    const notice = path.join(legal, 'bcel.md')
    const executable = path.join(legal, 'executable-notice')
    const outside = path.join(root, 'unrelated-readonly')
    for (const file of [notice, outside]) { fs.writeFileSync(file, 'original legal notice'); fs.chmodSync(file, 0o444) }
    fs.writeFileSync(executable, 'preserve executable bits'); fs.chmodSync(executable, 0o555)
    fs.symlinkSync(outside, path.join(legal, 'linked-notice'))
    const context = { appOutDir: root, electronPlatformName: 'darwin', packager: { appInfo: { productFilename: 'AI WorkDeck' } } }
    await afterPack(context)
    assert.strictEqual(fs.statSync(notice).mode & 0o777, 0o644)
    assert.strictEqual(fs.statSync(executable).mode & 0o777, 0o755)
    assert.strictEqual(fs.statSync(outside).mode & 0o777, 0o444)
    assert.strictEqual(fs.readFileSync(notice, 'utf8'), 'original legal notice')
    assert.ok(fs.lstatSync(path.join(legal, 'linked-notice')).isSymbolicLink())
  } finally { fs.rmSync(root, { recursive: true, force: true }) }
})

test('Mac JRE legal notice permits the real quarantine removal required by ShipIt', { skip: process.platform !== 'darwin' }, async () => {
  const root = mkTmp()
  try {
    makeApp(root)
    const notice = path.join(root, 'AI WorkDeck.app/Contents/Resources/jre/legal/bcel.md')
    fs.writeFileSync(notice, 'synthetic legal notice')
    const added = spawnSync('/usr/bin/xattr', ['-w', 'com.apple.quarantine', '0081;00000000;QA;', notice], { encoding: 'utf8' })
    assert.strictEqual(added.status, 0, added.stderr)
    fs.chmodSync(notice, 0o444)
    const blocked = spawnSync('/usr/bin/xattr', ['-d', 'com.apple.quarantine', notice], { encoding: 'utf8' })
    assert.notStrictEqual(blocked.status, 0)
    assert.match(blocked.stderr, /Permission denied/)
    await afterPack({ appOutDir: root, electronPlatformName: 'darwin', packager: { appInfo: { productFilename: 'AI WorkDeck' } } })
    const removed = spawnSync('/usr/bin/xattr', ['-d', 'com.apple.quarantine', notice], { encoding: 'utf8' })
    assert.strictEqual(removed.status, 0, removed.stderr)
  } finally { fs.rmSync(root, { recursive: true, force: true }) }
})

// Clean Enterprise Build (dev-board#1941): the plugins legal/licence-policy.json leaves out of the clean
// profile are removed from the bundled official-plugins; a standard build keeps every plugin.
test('clean profile and features.excludePlugins remove bundled plugins, standard keeps them', async () => {
  const policy = require('../../legal/licence-policy.json')
  assert.deepStrictEqual([...policy.profiles.clean.excludePlugins].sort(), ['dpia-workbench', 'litigation-visual'])
  for (const [features, left] of [
    [{ buildProfile: 'clean' }, ['search']],
    [{ buildProfile: 'standard' }, ['litigation-visual', 'search']],
    [{ buildProfile: 'standard', excludePlugins: ['search', 'not-bundled'] }, ['litigation-visual']],
    [{ buildProfile: 'clean', excludePlugins: ['search'] }, []],
  ]) {
    const root = mkTmp()
    try {
      const plugins = path.join(root, 'resources', 'official-plugins')
      fs.mkdirSync(path.join(root, 'resources', 'skills'), { recursive: true })
      for (const id of ['search', 'litigation-visual']) {
        fs.mkdirSync(path.join(plugins, id, 'web'), { recursive: true })
        fs.writeFileSync(path.join(plugins, id, 'manifest.json'), '{}')
      }
      writeBrand(path.join(root, 'resources'), features)
      await afterPack({
        appOutDir: root,
        electronPlatformName: 'win32',
        arch: 3, // the x64 pass also compiles windows-power on Windows
        packager: { appInfo: { productFilename: 'AI WorkDeck' } },
      })
      assert.deepStrictEqual(fs.readdirSync(plugins).sort(), left, JSON.stringify(features))
    } finally {
      fs.rmSync(root, { recursive: true, force: true })
    }
  }
})

// The real backend/skills tree, laid out the way extraResources copies it.
test('clean package has no skills/litigation-visual, the public package still does', async () => {
  const from = require('../package.json').build.extraResources.find((r) => r.to === 'skills').from
  for (const profile of ['clean', 'standard']) {
    const root = mkTmp()
    try {
      const resources = path.join(root, 'resources')
      fs.mkdirSync(path.join(resources, 'official-plugins'), { recursive: true })
      fs.cpSync(path.join(__dirname, '..', from), path.join(resources, 'skills'), { recursive: true })
      writeBrand(resources, { buildProfile: profile })
      await afterPack({
        appOutDir: root,
        electronPlatformName: 'win32',
        arch: 3, // the x64 pass also compiles windows-power on Windows
        packager: { appInfo: { productFilename: 'AI WorkDeck' } },
      })
      assert.strictEqual(fs.existsSync(path.join(resources, 'skills', 'litigation-visual')), profile === 'standard', profile)
      assert.ok(fs.existsSync(path.join(resources, 'skills', 'contract-review', 'skill.yml')), `${profile}: other skills stay`)
    } finally {
      fs.rmSync(root, { recursive: true, force: true })
    }
  }
})

test('clean profile fails loudly when the bundled plugin folder is missing', () => {
  const root = mkTmp()
  try {
    writeBrand(path.join(root, 'resources'), { buildProfile: 'clean' })
    assert.throws(() => afterPack.pruneExcludedPlugins(path.join(root, 'resources')), /official-plugins not found/)
  } finally {
    fs.rmSync(root, { recursive: true, force: true })
  }
})
