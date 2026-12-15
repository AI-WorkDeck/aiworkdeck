// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// v0.49.0 BUG-28 的真根因：mac 打包产物 Contents/Resources 下一个 *.lproj 都没有。
//
// electron-builder（app-builder-lib/out/electron/ElectronFramework.js 的
// removeUnusedLanguagesIfNeeded）拿 lproj 目录名去**精确匹配** electronLanguages：
// mac 上的目录叫 en.lproj / zh_CN.lproj，而顶层配置写的是 Windows 的 pak 名
// "en-US" / "zh-CN"，于是两个都被当成「不要的语言」删掉。macOS 按主 bundle 里的
// lproj 决定应用语言，一个都没有就退回 en——Chromium 内置 PDF 查看器的「更多」菜单
// （Two page view / Annotations / Document properties）因此在中文系统上也是英文，
// app.getLocale() 也恒为 en-US。
//
// 实测（J1 复核，dev Electron 30.5.1 复制一份改 Resources）：删光 Resources/*.lproj →
// locale en-US、PDF 菜单英文；只留 en.lproj + zh_CN.lproj → 中文系统上 locale zh-CN、
// 菜单「双页视图 / 注释 / 文档属性」。修法：mac 段单独给 electronLanguages 写 mac 的
// 目录名（平台段优先于顶层，Windows 仍按顶层的 pak 名裁）。
const test = require('node:test')
const assert = require('node:assert')
const fs = require('node:fs')
const path = require('node:path')

const PKG = JSON.parse(fs.readFileSync(path.join(__dirname, '../package.json'), 'utf8'))

/** 与 app-builder-lib 同一条裁剪规则：平台段优先、目录名精确匹配。 */
function kept(files, ext, platformLangs, topLangs) {
  const wanted = [].concat(platformLangs || topLangs || [])
  if (!wanted.length) return files
  return files.filter((f) => !f.endsWith(ext) || wanted.includes(f.slice(0, f.length - ext.length)))
}

test('金丝雀：app-builder-lib 仍按「平台段 || 顶层」取 electronLanguages，且按目录名精确匹配', () => {
  let src
  try {
    src = fs.readFileSync(require.resolve('app-builder-lib/out/electron/ElectronFramework.js'), 'utf8')
  } catch (e) {
    return // 没装 devDependencies 的环境（只跑单测）跳过；打包机上一定在
  }
  assert.match(src, /platformSpecificBuildOptions\.electronLanguages \|\| config\.electronLanguages/)
  assert.match(src, /wantedLanguages\.(includes\(language\)|filter\(wanted => isLocaleMatch\(wanted, language\)\))/)
  assert.match(src, /langFileExt: "\.lproj"/)
})

// dev-board#2202：只留 en / zh 时，日文、韩文、阿拉伯文等系统上 app.getLocale() 恒为英文，
// 「跟随系统」也就恒为 English。界面有几种语言，安装包就要留几种语言目录。
const { LOCALE_REGISTRY, matchSystemLocale } = require('../main/app-language.js')
const { KEEP_LPROJ } = require('../scripts/after-pack.js')
// 界面语言 → Chromium 的语言名（Windows 的 pak 名）；mac 目录名把连字符换成下划线，英文叫 en
const chromiumName = (code) => (['en-US', 'pt-BR', 'zh-CN', 'zh-TW'].includes(code) ? code : code.split('-')[0])
const macName = (code) => (code === 'en-US' ? 'en' : chromiumName(code).replace('-', '_'))
const CODES = LOCALE_REGISTRY.map((e) => e.code)

test('mac：20 种界面语言的 lproj 都留在 Contents/Resources 与 Electron Framework 里', () => {
  assert.strictEqual(CODES.length, 20)
  const want = CODES.map((c) => `${macName(c)}.lproj`).sort()
  const all = [...want, 'af.lproj', 'en_GB.lproj', 'app.asar']
  const out = kept(all, '.lproj', PKG.build.mac.electronLanguages, PKG.build.electronLanguages)
  assert.deepStrictEqual(out.filter((f) => f.endsWith('.lproj')).sort(), want, '其它语言照旧裁掉')
  assert.ok(out.includes('app.asar'))
  assert.deepStrictEqual(KEEP_LPROJ.filter((d) => d !== 'Base.lproj').sort(), want, 'after-pack 的保留清单要与 electronLanguages 一致')
})

test('Windows：20 种界面语言的 locales/*.pak 都留下，其它裁掉', () => {
  const want = CODES.map((c) => `${chromiumName(c)}.pak`).sort()
  const out = kept([...want, 'af.pak', 'en-GB.pak'], '.pak', PKG.build.win && PKG.build.win.electronLanguages, PKG.build.electronLanguages)
  assert.deepStrictEqual(out.sort(), want)
})

test('清单里的名字在 Electron 里真实存在（名字写错会被悄悄当成不要的语言）', () => {
  const dir = path.join(__dirname, '../node_modules/electron/dist/Electron.app/Contents/Resources')
  if (!fs.existsSync(dir)) return // 非 mac 或没装 devDependencies
  for (const l of PKG.build.mac.electronLanguages) assert.ok(fs.existsSync(path.join(dir, `${l}.lproj`)), l)
})

test('Chromium 报出的每个语言名都认得回对应的界面语言', () => {
  for (const c of CODES) assert.strictEqual(matchSystemLocale(chromiumName(c)), c)
})
