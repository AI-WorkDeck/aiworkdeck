// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Every official plugin, packed for three brands by brand_zip.py, the last step of every build.sh.
import test from 'node:test'
import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const repo = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..')
const plugins = path.join(repo, 'official-plugins')
const fixture = (name) => path.join(repo, 'brand/fixtures', name)
const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-brand-zip-'))
test.after(() => fs.rmSync(tmp, { recursive: true, force: true }))

const python = (code, ...args) => spawnSync('python3', ['-I', '-c', code, ...args], { encoding: 'utf8', maxBuffer: 1 << 28 })
const ZIP = `
import sys, zipfile, pathlib
root, out = pathlib.Path(sys.argv[1]), sys.argv[2]
with zipfile.ZipFile(out, 'w') as z:
    for f in sorted(root.rglob('*')):
        n = f.relative_to(root).as_posix()
        if f.is_file() and (n == 'manifest.json' or n.split('/')[0] in ('web', 'l10n', 'skill', 'themes') or n == 'runtime/adapter.mjs'): z.write(f, n)
    if len(sys.argv) > 3:
        with zipfile.ZipFile(out + '.jar', 'w') as j: j.writestr('A.class', 'x')
        z.write(out + '.jar', 'plugin.jar')
`
const READ = `
import sys, zipfile, io, json
z = zipfile.ZipFile(sys.argv[1]); out = {}
for n in z.namelist():
    if n.endswith('.jar'):
        j = zipfile.ZipFile(io.BytesIO(z.read(n)))
        for m in j.namelist(): out[n + '!' + m] = j.read(m).decode('utf-8', 'replace')
    elif n.endswith(('.json', '.md', '.yml', '.mjs', '.html', '.js')): out[n] = z.read(n).decode('utf-8')
print(json.dumps(out))
`
let count = 0
/** { status, stderr, files } of one plugin packed for a brand folder. */
function pack(id, brandDir, jar = false) {
  const zip = path.join(tmp, `${count += 1}.zip`)
  const made = python(ZIP, path.join(plugins, id), zip, ...(jar ? ['jar'] : []))
  assert.equal(made.status, 0, made.stderr)
  const run = spawnSync('python3', [path.join(plugins, 'brand_zip.py'), zip], { encoding: 'utf8', env: { ...process.env, AWD_BRAND_DIR: brandDir || '' } })
  const left = fs.existsSync(zip)
  return { status: run.status, stderr: run.stderr, left, zip, files: run.status === 0 ? JSON.parse(python(READ, zip).stdout) : null }
}
const TOKEN = /\[\[(brand|company|support|web|source|data|desktop)[.:\]]/
const ids = fs.readdirSync(plugins).filter((d) => fs.existsSync(path.join(plugins, d, 'manifest.json')))

for (const brand of ['', 'acme', 'onesite']) {
  test(`every plugin can be packed for ${brand || 'the default brand'}`, () => {
    const locales = JSON.parse(fs.readFileSync(path.join(brand ? fixture(brand) : path.join(repo, 'brand/aiworkdeck'), 'brand.json'), 'utf8')).features.locales
    for (const id of ids) {
      const { status, stderr, files, left } = pack(id, brand && fixture(brand))
      if (id === 'aifirm-partner' && brand) {
        assert.notEqual(status, 0)
        assert.match(stderr, /needs a firm portal.*firmPortals/)
        assert.equal(left, false, 'no unfinished package is left')
        continue
      }
      assert.equal(status, 0, `${id}: ${stderr}`)
      for (const [name, text] of Object.entries(files)) {
        if (name === 'manifest.json' || name.startsWith('l10n/') || name.startsWith('skill/')) assert.doesNotMatch(text, TOKEN, `${id} ${name}`)
        if (name.startsWith('l10n/')) assert.ok(locales.includes(path.basename(name, '.json')), `${id} ${name}`)
      }
      if (brand) assert.doesNotMatch(files['manifest.json'], /AI ?WorkDeck/, id)
    }
  })
}

// The app accepts BrandConfig.firmPortalHosts(); BrandSitesTest has the same cases.
test('the partner plugin talks to the first portal of the sites that are on, the default site first', () => {
  const portal = (change) => {
    const dir = fs.mkdtempSync(path.join(tmp, 'brand-'))
    fs.cpSync(fixture('acme'), dir, { recursive: true })
    const file = path.join(dir, 'brand.json')
    const brand = JSON.parse(fs.readFileSync(file, 'utf8'))
    change(brand.sites)
    fs.writeFileSync(file, JSON.stringify(brand))
    const { files, stderr, left } = pack('aifirm-partner', dir)
    if (!files) assert.equal(left, false)
    return files ? JSON.parse(files['manifest.json']).contributes.connections.map((c) => c.baseUrl) : stderr
  }
  const [cn, intl] = [['portal.acmedesk.example/all'], ['portal.acmedesk.test/all']]
  assert.deepEqual(portal((s) => { s.cn.hosts.firmPortals = cn }), ['https://portal.acmedesk.example'])
  assert.deepEqual(portal((s) => { s.intl.hosts.firmPortals = intl }), ['https://portal.acmedesk.test'])
  assert.deepEqual(portal((s) => { s.default = 'intl'; s.cn.hosts.firmPortals = cn; s.intl.hosts.firmPortals = intl }), ['https://portal.acmedesk.test'])
  assert.match(portal((s) => { s.default = 'intl'; s.cn.enabled = false; s.cn.hosts.firmPortals = cn }), /needs a firm portal/)
  const ours = JSON.parse(pack('aifirm-partner').files['manifest.json'])
  assert.deepEqual(ours.contributes.connections.map((c) => c.baseUrl), ['https://ai-firm.aiworkdeck.com'])
})

test('apps before 0.98 find the name and the data folder in the JAR', () => {
  assert.equal(pack('tencent-meeting', '', true).files['plugin.jar!awd-host.properties'], 'name=AI WorkDeck\ndataDir=.aiworkdeck\n')
  assert.equal(pack('tencent-meeting', fixture('acme'), true).files['plugin.jar!awd-host.properties'], 'name=顶点案头\ndataDir=.acmedesk\n')
})

test('a name with quotes keeps the skill files and the script of a package valid', () => {
  const dir = fs.mkdtempSync(path.join(tmp, 'brand-'))
  fs.cpSync(fixture('acme'), dir, { recursive: true })
  const file = path.join(dir, 'brand.json')
  const brand = JSON.parse(fs.readFileSync(file, 'utf8'))
  brand.name.locales['zh-CN'].full = 'O\'Neil "&" `${x}` \\'
  fs.writeFileSync(file, JSON.stringify(brand))
  assert.match(pack('tencent-meeting', dir).files['skill/skill.yml'], /^author: "O'Neil \\"&\\" `\$\{x\}` \\\\"$/m)
  const script = path.join(tmp, 'adapter.mjs')
  fs.writeFileSync(script, pack('dpia-workbench', dir).files['runtime/adapter.mjs'])
  assert.equal(spawnSync(process.execPath, ['--check', script]).status, 0)
  assert.match(fs.readFileSync(script, 'utf8'), /正在 O\\x27Neil \\x22&\\x22 \\x60\\x24\{x\}\\x60 \\x5c 的 DPIA/)
})

test('panels find the names and the logo mark of the brand in the package', async () => {
  const window = {}
  new Function('window', pack('clipboard', fixture('acme')).files['web/awd-brand.js'])(window)
  assert.equal(window.AWD_PACKAGED_BRAND['en-US'].brand, 'Acme Desk')
  const { markDataUrl } = await import('../../../brand/tools/vite-plugin-brand.mjs')
  if (markDataUrl) assert.match(window.AWD_PACKAGED_BRAND.mark, /^data:image\//)
})

test('a finished package is refused and kept', () => {
  const { zip } = pack('voice')
  const again = spawnSync('python3', [path.join(plugins, 'brand_zip.py'), zip], { encoding: 'utf8' })
  assert.match(again.stderr, /already has a brand/)
  assert.ok(fs.existsSync(zip))
})
