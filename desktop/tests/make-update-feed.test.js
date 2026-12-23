// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// From build results to an installed app of another brand that updates itself from the folder on the server.
const test = require('node:test')
const assert = require('node:assert/strict')
const { spawnSync, execFileSync, spawn } = require('node:child_process')
const crypto = require('node:crypto')
const fs = require('node:fs')
const http = require('node:http')
const os = require('node:os')
const path = require('node:path')

const DESKTOP = path.join(__dirname, '..')
const VERSION = '0.98.0-acme.2'

test('a licensee makes its update folder, and an older app of the brand takes the update from it', { skip: process.platform === 'win32' }, async (t) => {
  const root = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'awd-feed-')))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const key = crypto.generateKeyPairSync('ed25519')
  const pem = key.privateKey.export({ type: 'pkcs8', format: 'pem' })
  const brandDir = path.join(root, 'brand')
  fs.cpSync(path.join(DESKTOP, '../brand/fixtures/acme'), brandDir, { recursive: true })
  fs.writeFileSync(path.join(brandDir, 'keys/update.pub.pem'), key.publicKey.export({ type: 'spki', format: 'pem' }))

  const results = path.join(root, 'results')
  const parts = path.join(root, 'parts')
  for (const dir of ['desktop-macOS/acme', 'desktop-Windows/acme']) fs.mkdirSync(path.join(results, dir), { recursive: true })
  for (const dir of ['h5', 'zetaoffice']) fs.mkdirSync(path.join(parts, dir), { recursive: true })
  fs.writeFileSync(path.join(parts, 'app.jar'), 'new jar')
  fs.writeFileSync(path.join(parts, 'h5/index.html'), 'new page')
  fs.writeFileSync(path.join(parts, 'zetaoffice/editor.html'), 'editor')
  execFileSync('tar', ['-czf', path.join(results, 'desktop-macOS/acme/update-parts.tar.gz'), '-C', parts, '.'])
  fs.writeFileSync(path.join(results, `desktop-macOS/acme/Acme Desk-${VERSION}-arm64.dmg`), 'dmg')

  const out = path.join(root, 'www')
  const make = (env, ...more) => spawnSync(process.execPath, [path.join(DESKTOP, 'scripts/make-update-feed.mjs'), results, VERSION, out, ...more],
    { env: { ...process.env, AWD_BRAND_DIR: brandDir, UPDATE_SIGNING_KEY: pem, ...env }, encoding: 'utf8' })
  const other = crypto.generateKeyPairSync('ed25519').privateKey.export({ type: 'pkcs8', format: 'pem' })
  assert.match(make({ UPDATE_SIGNING_KEY: other }, '--first').stderr, /does not belong to update\.publicKey/)
  assert.match(make({}, '--first').stderr, /The Windows installer .* is not in/)
  fs.writeFileSync(path.join(results, `desktop-Windows/acme/Acme Desk Setup ${VERSION}.exe`), 'exe!')
  const made = make({}, '--first')
  assert.equal(made.status, 0, made.stderr)
  assert.match(made.stdout, /ready for https:\/\/www\.acmedesk\.example\/update\/desktop\//)
  assert.deepEqual(JSON.parse(fs.readFileSync(path.join(out, 'installers/latest.json'))), { tag: `v${VERSION}`,
    assets: [{ name: `Acme.Desk-${VERSION}-arm64.dmg`, size: 3 }, { name: `Acme.Desk.Setup.${VERSION}.exe`, size: 4 }] })

  // Every address in the signed manifest is a file in the folder
  const manifest = JSON.parse(fs.readFileSync(path.join(out, 'manifest.json')))
  assert.equal(manifest.brand, 'acme')
  const base = 'https://www.acmedesk.example/update/desktop/'
  const urls = JSON.stringify(manifest).match(/https:\/\/[^"]+\.(?:gz|dmg|exe)/g)
  assert.equal(urls.length, 5)
  for (const url of urls) {
    assert.ok(url.startsWith(base), url)
    assert.ok(fs.existsSync(path.join(out, decodeURIComponent(url.slice(base.length)))), url)
  }

  // The update service of an installed 0.98.0-acme.1; the test server stands in for the brand's host
  const server = http.createServer((req, res) => {
    const file = path.join(out, decodeURIComponent(req.url))
    if (!fs.existsSync(file)) { res.writeHead(404).end(); return }
    res.end(fs.readFileSync(file))
  })
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  t.after(() => server.close())
  const script = `
    const https = require('https'), http = require('http'), { spawnSync } = require('child_process')
    https.get = (u, o, cb) => { if (!String(u).startsWith('${base}')) throw new Error('foreign address ' + u); return http.get(String(u).replace('${base}', 'http://127.0.0.1:${server.address().port}/'), o, cb) }
    const { createUpdateService } = require('./main/services/update-service')
    const overlay = require('./main/services/overlay')
    const ctx = { packaged: true, dataDir: ${JSON.stringify(path.join(root, 'data'))}, appVersion: '0.98.0-acme.1', env: {}, argv: [] }
    const extractTar = async (a, d) => { if (spawnSync('tar', ['-xzf', a, '-C', d]).status) throw new Error('tar') }
    createUpdateService(ctx, { extractTar }).check({ interactive: true }).then((s) => console.log(JSON.stringify({ phase: s.phase, error: s.error, version: s.effectiveVersion, dir: overlay.componentDir(ctx, 'backend-app') })))`
  fs.mkdirSync(path.join(root, 'data'))
  fs.writeFileSync(path.join(root, 'data/site.json'), '{"site":"cn"}')
  const env = { ...process.env, AWD_BRAND_DIR: brandDir }
  delete env.CHECKBA_UPDATE_MANIFEST_URL
  const text = await new Promise((resolve, reject) => {
    const child = spawn(process.execPath, ['-e', script], { cwd: DESKTOP, env, stdio: ['ignore', 'pipe', 'inherit'] })
    let all = ''
    child.stdout.on('data', (d) => { all += d })
    child.on('error', reject)
    child.on('close', () => resolve(all))
  })
  const state = JSON.parse(text)
  assert.deepEqual([state.phase, state.error, state.version], ['ready', null, VERSION])
  assert.equal(fs.readFileSync(path.join(state.dir, 'app.jar'), 'utf8'), 'new jar')
})
