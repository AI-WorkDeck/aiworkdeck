// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#1940：npm ci 失败要当场停下报错，不能等 Maven 跑完。docker / mvn / java / npm 用桩，脚本真跑。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { chmodSync, cpSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { spawnSync } from 'node:child_process'
import { tmpdir } from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const here = path.dirname(fileURLToPath(import.meta.url))
const alive = (pid) => { try { process.kill(pid, 0); return true } catch { return false } }

test('npm ci 失败时立刻退出并停掉正在跑的 Maven', () => {
  const root = mkdtempSync(path.join(tmpdir(), 'awd-qs-'))
  try {
    for (const dir of ['scripts', 'frontend', 'backend/target', 'bin']) mkdirSync(path.join(root, dir), { recursive: true })
    cpSync(here, path.join(root, 'scripts/quickstart'), { recursive: true })
    // 换掉固定端口，本机开着开发栈也能跑
    writeFileSync(path.join(root, 'scripts/quickstart.sh'), readFileSync(path.join(here, '../quickstart.sh'), 'utf8')
      .replace(/^BACKEND_PORT=\d+/m, 'BACKEND_PORT=1').replace(/^WEB_PORT=\d+/m, 'WEB_PORT=2'))
    const pidFile = path.join(root, 'mvn.pid')
    const stubs = {
      docker: '',
      java: 'echo \'openjdk version "21.0.1"\' >&2',
      npm: 'sleep 1; echo "npm error boom"; exit 1',
      mvn: `echo $$ > "${pidFile}"; exec sleep 60`,
    }
    for (const [name, body] of Object.entries(stubs)) {
      writeFileSync(path.join(root, 'bin', name), `#!/bin/sh\n${body}\n`)
      chmodSync(path.join(root, 'bin', name), 0o755)
    }
    const started = Date.now()
    const run = spawnSync('/bin/bash', [path.join(root, 'scripts/quickstart.sh')], {
      env: { PATH: `${path.join(root, 'bin')}:${path.dirname(process.execPath)}:/usr/bin:/bin`, HOME: root, AWD_NO_OPEN: '1', AWD_DB_MIRROR: '' },
      encoding: 'utf8', timeout: 40000,
    })
    assert.equal(run.status, 1, run.stdout + run.stderr)
    assert.match(run.stderr, /npm ci failed/)
    assert.match(run.stdout, /npm error boom/)
    assert.ok(Date.now() - started < 30000, '应当在 Maven 结束前就停下')
    assert.equal(alive(Number(readFileSync(pidFile, 'utf8'))), false, 'Maven 不许留在后台')
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})
