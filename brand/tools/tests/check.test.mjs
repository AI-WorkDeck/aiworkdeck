// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// check-output.mjs and check-source.mjs must find planted values, and must not cry wolf.
import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import test from 'node:test'
import zlib from 'node:zlib'
import { checkOutput, checkOutputParallel } from '../check-output.mjs'
import { compareCounts, scanSource, scopeOf } from '../check-source.mjs'
import { find7z } from '../lib/archive.mjs'
import { DEFAULT_BRAND_DIR, KIT_DIR, UPSTREAM_NOTICE, loadBrand } from '../lib/brand.mjs'
import { createScanner } from '../lib/scan.mjs'

const load = (dir) => loadBrand({ dir, env: {} })
const ACME = load(path.join(KIT_DIR, 'fixtures/acme'))
const ONESITE = load(path.join(KIT_DIR, 'fixtures/onesite'))
const DEFAULT = load(DEFAULT_BRAND_DIR)
const logo = fs.readFileSync(path.join(DEFAULT_BRAND_DIR, 'logo/mark.png'))
const key = fs.readFileSync(path.join(DEFAULT_BRAND_DIR, 'keys/update.pub.pem'), 'utf8')

function withFolder(files, fn) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'brand-check-'))
  try {
    for (const [rel, data] of Object.entries(files)) {
      fs.mkdirSync(path.dirname(path.join(dir, rel)), { recursive: true })
      fs.writeFileSync(path.join(dir, rel), data)
    }
    return fn(dir)
  } finally { fs.rmSync(dir, { recursive: true }) }
}
const check = (files, brand = ACME) => withFolder(files, (dir) => checkOutput([dir], { brand }))
const keys = (files, brand) => [...new Set(check(files, brand).found.map((h) => h.key))]

function zip(files, method = 8) {
  const local = []
  const central = []
  let offset = 0
  for (const [name, content] of Object.entries(files)) {
    const data = Buffer.from(content)
    const packed = method === 8 ? zlib.deflateRawSync(data) : data
    const head = (sig, extra) => {
      const b = Buffer.alloc(sig === 0x04034b50 ? 30 : 46)
      const o = sig === 0x04034b50 ? 0 : 2
      b.writeUInt32LE(sig, 0)
      b.writeUInt16LE(method, 8 + o)
      b.writeUInt32LE(zlib.crc32(data), 14 + o)
      b.writeUInt32LE(packed.length, 18 + o)
      b.writeUInt32LE(data.length, 22 + o)
      b.writeUInt16LE(Buffer.byteLength(name), 26 + o)
      if (extra !== undefined) b.writeUInt32LE(extra, 42)
      return Buffer.concat([b, Buffer.from(name)])
    }
    const entry = Buffer.concat([head(0x04034b50), packed])
    local.push(entry)
    central.push(head(0x02014b50, offset))
    offset += entry.length
  }
  const dir = Buffer.concat(central)
  const end = Buffer.alloc(22)
  end.writeUInt32LE(0x06054b50, 0)
  end.writeUInt16LE(central.length, 8)
  end.writeUInt16LE(central.length, 10)
  end.writeUInt32LE(dir.length, 12)
  end.writeUInt32LE(offset, 16)
  return Buffer.concat([...local, dir, end])
}
function tar(name, content) {
  const h = Buffer.alloc(512)
  h.write(name, 0)
  h.write(`${content.length.toString(8).padStart(11, '0')}\0`, 124)
  h.write('0', 156)
  h.write('ustar\0', 257)
  return Buffer.concat([h, content, Buffer.alloc(1024 + ((512 - (content.length % 512)) % 512))])
}
function asar(name, content) {
  const json = Buffer.from(JSON.stringify({ files: { dir: { files: { [name]: { size: content.length, offset: '0' } } } } }))
  const pad = (4 - (json.length % 4)) % 4
  const head = Buffer.alloc(16)
  head.writeUInt32LE(4, 0)
  head.writeUInt32LE(json.length + pad + 8, 4)
  head.writeUInt32LE(json.length + pad + 4, 8)
  head.writeUInt32LE(json.length, 12)
  return Buffer.concat([head, json, Buffer.alloc(pad), content])
}

test('a clean build of each test brand passes', () => {
  for (const brand of [ACME, ONESITE]) {
    const out = withFolder({ 'index.html': '<title>Desk</title> http://localhost:5469' }, (dir) => { fs.cpSync(brand.dir, path.join(dir, 'brand'), { recursive: true }); return checkOutput([dir], { brand }) })
    assert.deepEqual(out.found, [])
    assert.deepEqual(out.sealed, [])
    assert.ok(out.files > 10)
  }
})

test('a planted name, host, key and logo file are found', () => {
  assert.deepEqual(keys({ 'app.js': 'title="AI WorkDeck"' }), ['name.full'])
  assert.deepEqual(keys({ 'app.js': 'ai\u00a0workdeck AI&nbsp;Workdeck' }), ['name.full'])
  assert.deepEqual(keys({ 'app.js': 'fetch("https://new.aiworkdeck.com/api")' }), ['sites.cn.web.origin'])
  assert.deepEqual(keys({ 'app.js': 'open("//workdeck.ai/x"),go("aiworkdeck.us")' }).length, 2)
  assert.deepEqual(keys({ 'app.js': `k="${key.replace(/\n/g, '\\n')}"` }), ['keys/update.pub.pem'])
  assert.deepEqual(keys({ 'app.js': `raw="${key.split('\n')[1].slice(16)}"` }), ['keys/update.pub.pem'])
  assert.deepEqual(keys({ 'assets/x1.png': logo }), ['logo/mark.png'])
})

test('a logo inside another file is found', () => {
  assert.deepEqual(keys({ 'app.icns': Buffer.concat([Buffer.from('icns0000'), logo, Buffer.alloc(9)]) }), ['logo/mark.png'])
  for (const shift of ['', 'a', 'ab']) assert.deepEqual(keys({ 'app.js': `i="data:image/png;base64,${Buffer.concat([Buffer.from(shift), logo]).toString('base64')}"` }), ['logo/mark.png'])
})

test('UTF-16 text is found at even and odd places, in both byte orders', () => {
  const text = Buffer.from('AI WorkDeck', 'utf16le')
  assert.deepEqual(keys({ 'resources.arsc': Buffer.concat([Buffer.from([1, 0, 2, 0]), text]) }), ['name.full'])
  assert.deepEqual(keys({ 'app.exe': Buffer.concat([Buffer.from([1, 0, 2]), text, Buffer.from([0, 0, 0])]) }), ['name.full'])
  const company = Buffer.from('北京公富信息技术有限公司', 'utf16le')
  assert.deepEqual(keys({ 'app.exe': Buffer.concat([Buffer.alloc(3), company, Buffer.alloc(3)]) }), ['company.legalName.zh'])
  assert.deepEqual(keys({ 'Info.plist': Buffer.concat([Buffer.from('bplist00\0'), Buffer.from(company).swap16(), Buffer.alloc(2)]) }), ['company.legalName.zh'])
})

test('text in escaped spellings is found', () => {
  const escaped = [...'京微资易科技'].map((c) => `\\u${c.codePointAt(0).toString(16)}`).join('')
  assert.deepEqual(keys({ 'a.js': `"${escaped}"` }), ['messaging.sms.signName'])
  assert.deepEqual(keys({ 'a.js': encodeURIComponent('京微资易科技') }), ['messaging.sms.signName'])
})

test('archives inside archives are opened', () => {
  const doc = zip({ 'word/document.xml': '<w:t>AI WorkDeck</w:t>' })
  const jar = zip({ 'BOOT-INF/lib/a.jar': zip({ 'x/readme.docx': doc }) }, 0)
  const [hit] = check({ 'backend.jar': jar }).found
  assert.match(hit.file, /backend\.jar!\/BOOT-INF\/lib\/a\.jar!\/x\/readme\.docx!\/word\/document\.xml$/)
  assert.deepEqual(keys({ 'app.asar': asar('main.js', zip({ 'a.txt': 'hi@aiworkdeck.com' })) }), ['contact.supportEmail'])
  assert.deepEqual(keys({ 'r.tar.gz': zlib.gzipSync(tar('deep/a.txt', Buffer.from('com.aiworkdeck.desktop'))) }), ['ids.desktop.appId'])
  assert.deepEqual(keys({ 'app.js.br': zlib.brotliCompressSync('AI WorkDeck') }), ['name.full'])
  const pdf = Buffer.concat([Buffer.from('%PDF-1.7\n1 0 obj\n<<>>\nstream\n'), zlib.deflateSync('(AI WorkDeck) Tj'), Buffer.from('\nendstream\n')])
  assert.deepEqual(keys({ 'manual.pdf': pdf }), ['name.full'])
})

test('a container that cannot be opened fails, it is not skipped', () => {
  const kinds = (files) => check(files).sealed.map((s) => s.kind.replace(/; 7-Zip .*/, ''))
  assert.deepEqual(kinds({ 'app-64.7z': Buffer.from('377abcaf271c0004', 'hex') }), ['7z'])
  assert.deepEqual(kinds({ 'a.dmg': Buffer.concat([Buffer.alloc(100), Buffer.from('koly'), Buffer.alloc(508)]) }), ['dmg'])
  assert.deepEqual(kinds({ 'setup.exe': Buffer.concat([Buffer.from('MZ'), Buffer.alloc(510), Buffer.alloc(4), Buffer.from('efbeadde', 'hex'), Buffer.from('NullsoftInst')]) }), ['NSIS installer'])
  assert.match(kinds({ 'broken.jar': Buffer.from('504b030400000000', 'hex') })[0], /damaged/)
})

test('7-Zip opens what we cannot, also one inside the other', { skip: !find7z() && '7-Zip is not installed' }, () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'brand-7z-'))
  try {
    const pack = (name, ...files) => { assert.equal(spawnSync(find7z(), ['a', path.join(dir, name), ...files], { cwd: dir }).status, 0); return fs.readFileSync(path.join(dir, name)) }
    fs.writeFileSync(path.join(dir, 'AIWorkDeck-notes.txt'), 'support: hi@aiworkdeck.com '.repeat(50))
    pack('inner.7z', 'AIWorkDeck-notes.txt')
    const { found, sealed } = check({ 'setup.7z': pack('setup.7z', 'inner.7z') })
    assert.deepEqual(sealed, [])
    assert.ok(found.some((h) => h.encoding === 'file name' && h.file.endsWith('setup.7z!/inner.7z!/AIWorkDeck-notes.txt')), 'the name of a packed file')
    assert.ok(found.some((h) => h.key.startsWith('contact') || h.text.includes('hi@aiworkdeck.com')), 'its text')
    fs.writeFileSync(path.join(dir, 'clean.txt'), 'nothing')
    const clean = check({ 'clean.7z': pack('clean.7z', 'clean.txt') })
    assert.deepEqual([clean.found, clean.sealed], [[], []])
  } finally { fs.rmSync(dir, { recursive: true, force: true }) }
})

test('the record of the engine download and the notice of the original project are accepted, and only those', () => {
  const engine = 'https://www.aiworkdeck.com/lowa-engine/r8/'
  assert.deepEqual(keys({ 'zetaoffice/lowa/.source.json': `{"base":"${engine}"}`, 'build-win-x64.json': `{ "engine": "${engine}" }` }), [])
  assert.notDeepEqual(keys({ 'zetaoffice/lowa/.source.json': '{"base":"https://www.aiworkdeck.com/other/"}' }), [])
  assert.notDeepEqual(keys({ 'app.js': `load("${engine}")` }), [])
  assert.deepEqual(keys({ 'notice.html': `<p>${UPSTREAM_NOTICE}</p>`, 'notice.js': JSON.stringify({ upstreamNotice: UPSTREAM_NOTICE }) }), [])
  assert.notDeepEqual(keys({ 'about.html': '<p>Copyright 2026 北京公富信息技术有限公司</p>' }), [])
  assert.notDeepEqual(keys({ 'about.html': '<p>AI WorkDeck contributors</p>' }), [])
})

test('the AI author of old documents is accepted as a constant of the two classes that compare with it', () => {
  // A string constant of a Java class: a tag, the length in two bytes, the text.
  const constant = (text) => Buffer.concat([Buffer.from([1, 0, Buffer.byteLength(text)]), Buffer.from(text), Buffer.from([1, 0, 1, 0x78])])
  const at = 'backend/app.jar/com/checkba/service/ai'
  for (const name of ['EditStateLedger', 'AgentOrchestrator']) {
    assert.deepEqual(keys({ [`${at}/${name}.class`]: constant('AI WorkDeck') }), [], name)
    assert.deepEqual(keys({ [`${at}/${name}.class`]: constant('You are AI WorkDeck') }), ['name.full'], `a prompt in ${name}`)
    assert.deepEqual(keys({ [`${at}/${name}.class`]: constant('AI WorkDeck helps') }), ['name.full'], `a sentence in ${name}`)
  }
  assert.deepEqual(keys({ [`${at}/Other.class`]: constant('AI WorkDeck') }), ['name.full'])
})

test('values at the border of two read blocks are found once', () => {
  const big = Buffer.alloc(8 * 1024 * 1024 + 100, 0x61)
  big.write(' AI WorkDeck ', 8 * 1024 * 1024 - 6)
  assert.equal(check({ 'big.txt': big }).found.length, 1)
})

test('file and folder names count, once per name', () => {
  assert.deepEqual(check({ 'AI WorkDeck.app/a.txt': 'x', 'AI WorkDeck.app/b.txt': 'y' }).found.map((h) => h.encoding), ['file name'])
})

test('other IDs, ports and the data folder are found', () => {
  for (const [text, want] of [
    ['x=[5269, 5369, 5169]', 'ids.ports'], ['http://127.0.0.1:5369/mcp', 'ids.ports.1'], ['${user.home}/.aiworkdeck/logs', 'ids.dataDirName'],
    ['appid: wx67b9a7d0449be0b4', 'ids.miniprogram.appId'], ['name:"aiworkdeck"', 'ids.office.wpsAddinName'], ['AIWorkDeck/1.0', 'name.ascii'],
    ['Ihr workdeck.ai-Konto.', 'sites.intl.web.origin'], ['een aiworkdeck.com-account', 'sites.cn.web.origin'], ['im Ordner .aiworkdeck-Daten', 'ids.dataDirName'],
    ['github.com/AI-WorkDeck/other-repo', 'source.url'], ['AI-WorkDeck-0.98.0.dmg', 'ids.desktop.artifactBaseName'], ['律师的 IDE', 'copy.tagline.zh'],
  ]) assert.deepEqual(keys({ 'a.txt': text }), [want], text)
})

test('names that only look alike are left alone', () => {
  const free = ['aiworkdeck.com.evil.test', 'workdeck.ai-foo.example', 'https://aiworkdeck.com-login.evil.test/x', 'myaiworkdeck.com', 'color:#5269aa;id=15269', 'x.aiworkdeck.local', '办公 富文本', 'Gong Funding', 'SMS_4836550110', 'com.checkba.App']
  for (const text of free) assert.deepEqual(keys({ 'a.txt': text }), [], text)
  const { deliberate } = JSON.parse(fs.readFileSync(path.join(KIT_DIR, 'allow/source-allow.json'), 'utf8'))
  const { scanText } = createScanner(DEFAULT)
  for (const { example } of deliberate) assert.deepEqual(scanText(example), [], example)
})

test('a value that the built brand has itself is allowed', () => {
  const brand = structuredClone(ACME)
  brand.brand.source = { url: DEFAULT.brand.source.url }
  const files = { 'about.html': 'https://github.com/AI-WorkDeck/aiworkdeck' }
  assert.deepEqual(keys(files), ['source.url'])
  assert.deepEqual(keys(files, brand), [])
  assert.deepEqual(keys({ 'about.html': 'AI WorkDeck' }, brand), ['name.full'])
})

test('attribution and the Kotlin namespace pass, the application id does not', () => {
  assert.deepEqual(keys({ 'LICENSE.txt': 'AI WorkDeck', 'web/THIRD-PARTY-NOTICES.txt': 'AI WorkDeck', 'a.js': '/* SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors */x()' }), [])
  const long = '/* SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 (BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED) and AI WorkDeck contributors'
  assert.deepEqual(keys({ 'office_thread.js': long }), [])
  assert.deepEqual(keys({ 'office_thread.js': `${long}\nAUTHOR = 'AI WorkDeck'` }), ['name.full'])
  assert.deepEqual(keys({ 'public/web/UPSTREAM.md': 'AI WorkDeck', 'public/web/editor/UPSTREAM.md': 'AI WorkDeck' }), [])
  assert.deepEqual(keys({ 'public/web/editor/notes.md': 'AI WorkDeck' }), ['name.full'])
  assert.deepEqual(keys({ 'public/web/source.zip': zip({ 'a.js': 'AI WorkDeck' }) }), [])
  assert.deepEqual(keys({ 'public/other/source.zip': zip({ 'a.js': 'AI WorkDeck' }) }), ['name.full'])
  const skill = 'skills/legal-news-review/skill.yml'
  assert.deepEqual(keys({ [skill]: 'credits: https://github.com/AI-WorkDeck/aiworkdeck/pull/1628' }), [])
  assert.deepEqual(keys({ [skill]: 'author_url: https://github.com/AI-WorkDeck/aiworkdeck' }), ['source.url'], 'the author link is not the credit')
  assert.deepEqual(keys({ 'mcp-stdio-bridge/bridge.mjs': 'AI WorkDeck http://localhost:5269' }).sort(), ['ids.ports.0', 'name.full'])
  assert.deepEqual(keys({ 'app/classes2.dex': 'com.aiworkdeck.mobile.data.Catalog$Companion' }), [])
  assert.deepEqual(keys({ 'app/classes2.dex': 'com.aiworkdeck.mobile.cn' }), ['ids.ios.bundleId'])
  assert.deepEqual(keys({ 'app/classes2.dex': '\x20Lcom.aiworkdeck.mobile.App xcom.aiworkdeck.mobile.App' }), [])
  assert.deepEqual(keys({ 'app/AndroidManifest.xml': Buffer.from('com.aiworkdeck.mobile.MainActivity', 'utf16le') }), [])
  assert.deepEqual(keys({ 'app/AndroidManifest.xml': Buffer.from('com.aiworkdeck.mobile', 'utf16le') }), ['ids.android.applicationIdIntl'])
  assert.deepEqual(keys({ 'app/AndroidManifest.xml': 'com.aiworkdeck.mobile.preview' }), ['ids.android.applicationIdIntl'])
  assert.deepEqual(keys({ 'app/AndroidManifest.xml': 'com.aiworkdeck.mobile.cn/com.aiworkdeck.mobile.App' }), ['ids.ios.bundleId'], 'a class name does not excuse the id next to it')
  assert.deepEqual(keys({ 'app/strings.xml': 'com.aiworkdeck.mobile.data' }), ['ids.android.applicationIdIntl'])
})

test('the search over several threads finds the same', () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'brand-check-'))
  for (let i = 0; i < 9; i += 1) fs.writeFileSync(path.join(dir, `f${i}.txt`), i % 2 ? 'AI WorkDeck' : 'clean')
  fs.writeFileSync(path.join(dir, 'x.7z'), Buffer.from('377abcaf271c0004', 'hex'))
  const one = checkOutput([dir], { brand: ACME })
  return checkOutputParallel([dir], { brand: ACME }, 3).then((many) => {
    const plain = (o) => ({ ...o, found: o.found.map((h) => h.file).sort() })
    assert.equal(many.found.length, 4)
    assert.deepEqual(plain(many), plain(one))
  }).finally(() => fs.rmSync(dir, { recursive: true }))
})

test('the command fails on a hit, passes on a clean folder and refuses nonsense', () => withFolder({ 'bad/a.js': 'AI WorkDeck', 'good/a.js': 'Acme Desk', 'empty/x/.keep': '' }, (dir) => {
  const run = (...args) => spawnSync(process.execPath, [path.join(KIT_DIR, 'tools/check-output.mjs'), ...args], { encoding: 'utf8', env: { PATH: process.env.PATH } })
  const bad = run('--brand', ACME.dir, path.join(dir, 'bad'))
  assert.equal(bad.status, 1)
  assert.match(bad.stderr, /FAIL {2}bad\/a\.js: AI WorkDeck {3}\(name\.full in the default brand\)/)
  assert.equal(run('--brand', ACME.dir, path.join(dir, 'good')).status, 0)
  assert.equal(run('--brand', ACME.dir).status, 2)
  assert.equal(run('--brand', ACME.dir, path.join(dir, 'missing')).status, 2)
  assert.notEqual(run(path.join(dir, 'good')).status, 0, 'the default brand is not a brand to check')
}))

// ---- source

const scan = (files) => withFolder(files, (dir) => scanSource(dir, ['desktop', 'frontend', 'repo-other'], { repo: 'main', files: Object.keys(files) }))

test('source: hits are counted per file and scope, allowed paths are not', () => {
  const { counts } = scan({
    'desktop/a.js': "const n = 'AI WorkDeck' // https://www.aiworkdeck.com", 'desktop/tests/a.test.js': 'AI WorkDeck', 'frontend/logo.png': logo, 'backend/b.java': 'AI WorkDeck',
    'docs/x.md': 'AI WorkDeck', 'brand-kit.lock': '{"repo":"https://github.com/AI-WorkDeck/aiworkdeck"}', 'tools/t.mjs': `// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors\nx`, 'examples/s.docx': zip({ 'word/document.xml': 'AI WorkDeck' }),
  })
  assert.deepEqual(counts, { desktop: { 'desktop/a.js': 2 }, frontend: { 'frontend/logo.png': 1 }, 'repo-other': { 'examples/s.docx': 1 } })
  assert.equal(scopeOf('official-plugins/x/manifest.json'), 'plugins')
  assert.equal(scopeOf('lib/a.ts', 'website'), 'website')
})

test('source: a brand-ok comment leaves out its own line and is listed', () => {
  const { counts, exempt } = scan({ 'desktop/a.js': "a = 'AI WorkDeck' // brand-ok: old files carry it\nb = 'AI WorkDeck'" })
  assert.equal(counts.desktop['desktop/a.js'], 1)
  assert.deepEqual(exempt.map((e) => e.reason), ['old files carry it'])
})

test('source: a count may go down and never up; without a baseline it must be zero', () => {
  assert.equal(compareCounts({ a: 2 }, { a: 2 }).more.length, 0)
  assert.equal(compareCounts({ a: 3 }, { a: 2 }).more.length, 1)
  assert.equal(compareCounts({ a: 1 }, { a: 2 }).fewer.length, 1)
  assert.equal(compareCounts({ b: 1 }, { a: 2 }).more.length, 1)
  assert.equal(compareCounts({ a: 1 }).more.length, 1)
})

test('source: grammar forms are found as tokens and written out, an unknown form is an error', () => {
  const found = scan({ 'frontend/src/locales/tr-TR/a.js': "'[[brand:loc]]' \"AI WorkDeck'i aç\"", 'frontend/src/locales/ko-KR/a.js': 'AI WorkDeck은', 'frontend/src/locales/de-DE/a.js': 'AI-WorkDeck-Konto', 'frontend/src/locales/fr-FR/a.js': 'AI-WorkDeck' })
  assert.deepEqual(Object.fromEntries(Object.entries(found.forms).map(([k, v]) => [k, [...v].sort()])), { 'tr-TR': ['acc', 'loc'], 'ko-KR': ['topic'], 'de-DE': ['comp'] })
  assert.match(scan({ 'frontend/src/locales/tr-TR/a.js': '[[brand:voc]]' }).formErrors[0], /no form "voc" for tr-TR/)
  assert.match(scan({ 'frontend/src/locales/de-DE/a.js': '[[brand:loc]]' }).formErrors[0], /no form "loc" for de-DE/)
})

test('source: the command names a new value in this repo', () => withFolder({ 'official-plugins/x/a.js': 'AI WorkDeck' }, (dir) => {
  for (const args of [['init', '-q'], ['add', '-A']]) spawnSync('git', args, { cwd: dir })
  const run = spawnSync(process.execPath, [path.join(KIT_DIR, 'tools/check-source.mjs'), '--root', dir, '--scope', 'plugins'], { encoding: 'utf8' })
  assert.equal(run.status, 1)
  assert.match(run.stderr, /FAIL {2}official-plugins\/x\/a\.js: 1 value\(s\) of the default brand, 0 allowed/)
}))

test('our fonts may say who changed them, as their licence asks, and nothing else in these files passes', () => {
  const record = 'Modified version of Noto Sans SC 2.004 (SIL Open Font License 1.1) by AI WorkDeck, dev-board#2231: only the vertical'
  const utf16 = (text) => Buffer.from(text, 'utf16le').swap16()
  const places = (text) => Buffer.concat([Buffer.from('ttcf\0\0'), Buffer.from(text), Buffer.from('\0\0'), utf16(text)])
  const hits = (file, data) => check({ [`zetaoffice/${file}`]: data }).found.map((h) => h.text)
  for (const file of ['cjk-sans-faces.ttc', 'cjk-serif-faces.ttc', 'cjk-sans-faces-a6365cb49407.ttc']) {
    assert.deepEqual(hits(file, places(record.replace('Sans', file.includes('serif') ? 'Serif' : 'Sans'))), [])
    for (const other of ['AI WorkDeck', 'Font of AI WorkDeck', 'made by AI WorkDeck', `${record.split(' by ')[0]} by https://www.aiworkdeck.com`]) assert.notEqual(hits(file, places(other)).length, 0, other)
    assert.notEqual(hits(file, places(`${record}. AI WorkDeck`)).length, 0, 'the record does not excuse a second name')
  }
  assert.deepEqual(hits('cjk-metric-fonts-NOTICE.txt', 'Modification (AI WorkDeck, dev-board#2231): only'), [])
  assert.notEqual(hits('cjk-metric-fonts-NOTICE.txt', 'AI WorkDeck').length, 0)
  for (const file of ['cjk-ui.js', 'cjk.ttc', 'cjk-kai.ttf']) assert.notEqual(hits(file, places(record)).length, 0, file)
})
