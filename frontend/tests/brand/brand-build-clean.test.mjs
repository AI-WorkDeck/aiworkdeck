// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// A build with another brand must change no tracked file; otherwise its owner cannot merge our next release.
// Builds all eight plugin panels in a copy of the checkout, about a minute.
import test from 'node:test'
import assert from 'node:assert/strict'
import { execFileSync, spawn } from 'node:child_process'
import { cpSync, existsSync, mkdtempSync, rmSync, symlinkSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { BUSINESS_PLUGINS, REPO } from '../../scripts/business-plugin-stamp.mjs'

test('building every plugin panel with another brand leaves git status empty', { timeout: 600000 }, async () => {
  const copy = mkdtempSync(join(tmpdir(), 'awd-brand-build-'))
  const git = (...args) => execFileSync('git', ['-c', 'core.autocrlf=false', '-c', 'user.name=t', '-c', 'user.email=t@example.com', '-c', 'commit.gpgsign=false', ...args], { cwd: copy, encoding: 'utf8', maxBuffer: 1e9 })
  try {
    const files = execFileSync('git', ['ls-files', '-z', '--cached', '--others', '--exclude-standard', '.gitignore', 'frontend', 'brand', 'sdk', 'shared', 'design', 'scripts', 'official-plugins'], { cwd: REPO, encoding: 'utf8', maxBuffer: 1e9 })
    for (const f of files.split('\0')) if (f && !f.startsWith('frontend/tests/') && existsSync(join(REPO, f))) cpSync(join(REPO, f), join(copy, f))
    symlinkSync(join(REPO, 'frontend/node_modules'), join(copy, 'frontend/node_modules'), 'junction')
    git('init', '-q'); git('add', '-A'); git('commit', '-qm', 'x')
    const before = git('status', '--porcelain')
    const build = (ids) => new Promise((done) => {
      const p = spawn(process.execPath, ['scripts/build-business-plugins.mjs', ...ids], { cwd: join(copy, 'frontend'), env: { ...process.env, AWD_BRAND_DIR: join(copy, 'brand/fixtures/acme') } })
      let log = ''
      for (const s of [p.stdout, p.stderr]) s.on('data', (d) => { log = (log + d).slice(-4000) })
      p.on('close', (code) => done({ code, log }))
    })
    const half = BUSINESS_PLUGINS.length / 2
    for (const { code, log } of await Promise.all([build(BUSINESS_PLUGINS.slice(0, half)), build(BUSINESS_PLUGINS.slice(half))])) assert.equal(code, 0, log)
    assert.equal(git('status', '--porcelain'), before)
  } finally { rmSync(copy, { recursive: true, force: true }) }
})
