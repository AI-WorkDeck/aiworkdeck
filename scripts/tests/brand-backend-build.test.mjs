// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Builds several brands one after the other in the same backend target, without "clean". Each time target/classes/brand and
// the jar must hold exactly the files of the current brand, in particular no prices of the brand before.
// Uses the real backend/pom.xml in a scratch copy (AWD_TEST_TMP, else the temp folder). Needs JDK 21 and Maven with a filled
// local repository, so it runs in the backend job of ci.yml.
import test from 'node:test'
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const repo = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..')
const files = (dir) => fs.readdirSync(dir, { recursive: true, withFileTypes: true }).filter((e) => e.isFile())
  .map((e) => path.relative(dir, path.join(e.parentPath, e.name)).split(path.sep).join('/')).sort()
// The files pom.xml takes from a brand folder
const packaged = (file) => /^((brand|copy|pricing)\.json|keys\/[^/]+\.pub\.pem|templates\/.*|.*\.html)$/.test(file)

test('a backend build holds the files of the current brand only', () => {
  const root = fs.mkdtempSync(path.join(process.env.AWD_TEST_TMP || os.tmpdir(), 'brand-build-'))
  const backend = path.join(root, 'backend')
  const out = path.join(backend, 'target/classes/brand')
  try {
    for (const part of ['backend/pom.xml', 'backend/src/main/resources', 'backend/src/main/brand-build', 'official-plugins/lawfirm-management', 'sdk/plugin-sdk', 'brand']) {
      fs.cpSync(path.join(repo, part), path.join(root, part), { recursive: true, preserveTimestamps: true })
    }
    const ours = path.join(root, 'brand/aiworkdeck')
    const acme = path.join(root, 'brand/fixtures/acme')
    const onesite = path.join(root, 'brand/fixtures/onesite')

    const build = (brand, step) => {
      const env = { ...process.env, AWD_BRAND_DIR: brand }
      if (brand === ours) delete env.AWD_BRAND_DIR
      execFileSync('mvn', ['-B', '-o', '-q', 'process-resources', 'jar:jar@default-jar'], { cwd: backend, env, stdio: 'pipe', shell: process.platform === 'win32' })
      const expected = files(brand).filter(packaged)
      assert.deepEqual(files(out), expected, `${step}: target/classes/brand`)
      const jar = path.join(backend, 'target', fs.readdirSync(path.join(backend, 'target')).find((f) => f.endsWith('.jar')))
      const inJar = execFileSync('jar', ['tf', jar], { encoding: 'utf8' }).split(/\r?\n/)
        .filter((f) => f.startsWith('brand/') && !f.endsWith('/')).map((f) => f.slice('brand/'.length)).sort()
      assert.deepEqual(inJar, expected, `${step}: jar`)
      assert.match(fs.readFileSync(path.join(backend, 'target/classes/brand-build.properties'), 'utf8'), new RegExp(`^ownProduct=${brand === ours}$`, 'm'), step)
      const unpacked = fs.mkdtempSync(path.join(root, 'jar-'))
      execFileSync('jar', ['xf', jar, 'brand'], { cwd: unpacked })
      for (const file of expected) {
        const source = fs.readFileSync(path.join(brand, file))
        assert.ok(source.equals(fs.readFileSync(path.join(out, file))), `${step}: ${file} is not the one of this brand`)
        assert.ok(source.equals(fs.readFileSync(path.join(unpacked, 'brand', file))), `${step}: ${file} in the jar is not the one of this brand`)
      }
    }

    assert.ok(!fs.existsSync(path.join(onesite, 'pricing.json')), 'onesite must have no prices for this test')
    build(ours, 'our own product')
    build(onesite, 'then a brand without prices')
    build(ours, 'then our own again')
    build(acme, 'then a brand with other prices')
    fs.rmSync(path.join(acme, 'pricing.json'))
    build(acme, 'then the same brand with its prices removed')
  } finally {
    fs.rmSync(root, { recursive: true, force: true })
  }
})
