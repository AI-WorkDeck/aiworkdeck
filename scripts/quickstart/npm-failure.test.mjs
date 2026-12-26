// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#1940：quickstart 的失败与中断路径。docker / mvn / java / npm / curl 和灌数据脚本都用桩，quickstart.sh 本身真跑：
// - npm / Maven 任一失败，或收到 INT/TERM，都要很快以非零退出，并停掉本次起的进程树（含子孙）和本次启动的数据库容器；
// - 运行前已在跑的数据库容器不动；
// - 数据库镜像从查找、拉取到 compose 启动都按固定 digest 引用。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { chmodSync, cpSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { spawn } from 'node:child_process'
import { tmpdir } from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const here = path.dirname(fileURLToPath(import.meta.url))
const SCRIPT = readFileSync(path.join(here, '../quickstart.sh'), 'utf8')
const DIGEST = SCRIPT.match(/^DB_DIGEST=(sha256:[0-9a-f]{64})$/m)[1]
const HUB = `pgvector/pgvector@${DIGEST}`
const alive = (pid) => { try { process.kill(pid, 0); return true } catch { return false } }
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

const DOCKER = `#!/bin/sh
echo "$* | AWD_DB_IMAGE=\${AWD_DB_IMAGE:-}" >> "$STUB/docker.log"
case "$1" in
  image) grep -qxF "$3" "$STUB/local-images" 2>/dev/null; exit $? ;;
  pull) grep -qxF "$2" "$STUB/pullable" 2>/dev/null; exit $? ;;
  compose) case "$*" in *" ps "*) cat "$STUB/running" 2>/dev/null ;; esac; exit 0 ;;
esac
exit 0
`
// 每个桩都把自己（和派生的子进程）的 PID 记下来，测试结束核对是否都已停掉
const STUBS = {
  java: `if [ "$1" = -version ]; then echo 'openjdk version "21.0.1"' >&2; exit 0; fi
echo $$ > "$STUB/java.pid"; exec sleep 60`,
  curl: 'exit 0',
  // Maven 派生一个子进程并等它：只杀 Maven 本身的话子进程会留在后台
  mvnTree: `echo $$ > "$STUB/mvn.pid"; sleep 60 & echo $! > "$STUB/mvn-child.pid"; wait`,
  mvnFail: 'sleep 1; echo "maven boom" >&2; exit 1',
  npmFail: 'sleep 1; echo "npm error boom"; exit 1',
  // npm 正在跑生命周期脚本（子进程）
  npmTree: `echo $$ > "$STUB/npm.pid"; sh -c 'echo $$ > "$STUB/npm-child.pid"; exec sleep 60' & wait`,
}

function setup({ mvn = STUBS.mvnTree, npm = STUBS.npmFail, npmInstalled = false, jar = false, seed, localImages = [HUB], pullable = [], running = '' } = {}) {
  const root = mkdtempSync(path.join(tmpdir(), 'awd-qs-'))
  for (const dir of ['scripts', 'frontend', 'backend/target', 'bin']) mkdirSync(path.join(root, dir), { recursive: true })
  cpSync(here, path.join(root, 'scripts/quickstart'), { recursive: true })
  cpSync(path.join(here, '../../docker-compose.dev.yml'), path.join(root, 'docker-compose.dev.yml'))
  // 换掉固定端口，本机开着开发栈也能跑；不让脚本经 java_home 找到真 JDK
  writeFileSync(path.join(root, 'scripts/quickstart.sh'), SCRIPT
    .replace(/^BACKEND_PORT=\d+/m, 'BACKEND_PORT=1').replace(/^WEB_PORT=\d+/m, 'WEB_PORT=2')
    .replaceAll('/usr/libexec/java_home', '/nonexistent/java_home'))
  const stubs = { docker: DOCKER.replace(/^#!\/bin\/sh\n/, ''), java: STUBS.java, curl: STUBS.curl, mvn, npm }
  for (const [name, body] of Object.entries(stubs)) {
    writeFileSync(path.join(root, 'bin', name), `#!/bin/sh\n${body}\n`)
    chmodSync(path.join(root, 'bin', name), 0o755)
  }
  if (npmInstalled) {
    mkdirSync(path.join(root, 'frontend/node_modules/@dcloudio/vite-plugin-uni/bin'), { recursive: true })
    writeFileSync(path.join(root, 'frontend/node_modules/.package-lock.json'), '{}')
    writeFileSync(path.join(root, 'frontend/node_modules/@dcloudio/vite-plugin-uni/bin/uni.js'),
      `require('fs').writeFileSync(${JSON.stringify(path.join(root, 'frontend.started'))}, String(process.pid)); setTimeout(() => {}, 60000)`)
  }
  if (jar) writeFileSync(path.join(root, 'backend/target/backend-0.jar'), '')
  if (seed) writeFileSync(path.join(root, 'scripts/quickstart/seed-demo.mjs'), seed)
  writeFileSync(path.join(root, 'local-images'), localImages.map((l) => l + '\n').join(''))
  writeFileSync(path.join(root, 'pullable'), pullable.map((l) => l + '\n').join(''))
  writeFileSync(path.join(root, 'running'), running)
  return root
}

function launch(root, env = {}) {
  const child = spawn('/bin/bash', [path.join(root, 'scripts/quickstart.sh')], {
    env: {
      PATH: `${path.join(root, 'bin')}:${path.dirname(process.execPath)}:/usr/bin:/bin`,
      HOME: root, STUB: root, AWD_NO_OPEN: '1', ...env,
    },
    stdio: ['ignore', 'pipe', 'pipe'],
  })
  let out = '', err = ''
  child.stdout.on('data', (d) => { out += d })
  child.stderr.on('data', (d) => { err += d })
  // 用 exit 而不是 close：漏杀的子孙还握着管道时 close 不会来，正是要抓的情况
  const done = new Promise((resolve) => child.on('exit', (code, signal) => resolve({ code, signal, get out() { return out }, get err() { return err } })))
  return { child, done }
}

const pidOf = (root, name) => existsSync(path.join(root, name)) ? Number(readFileSync(path.join(root, name), 'utf8')) : null
const dockerLog = (root) => existsSync(path.join(root, 'docker.log')) ? readFileSync(path.join(root, 'docker.log'), 'utf8') : ''
async function waitFor(root, name, ms = 20000) {
  for (const end = Date.now() + ms; Date.now() < end; await sleep(50)) if (pidOf(root, name)) return pidOf(root, name)
  throw new Error(`${name} 没出现`)
}
// 停进程最多 5 秒；给一点余量后核对都已不在
async function assertGone(root, names) {
  await sleep(300)
  for (const name of names) {
    const pid = pidOf(root, name)
    assert.ok(pid, `${name} 应当被启动过`)
    assert.equal(alive(pid), false, `${name}（${pid}）不许留在后台`)
  }
}
function reap(root) {
  for (const name of ['mvn.pid', 'mvn-child.pid', 'npm.pid', 'npm-child.pid', 'java.pid', 'seed.pid', 'frontend.started']) {
    const pid = pidOf(root, name)
    if (pid && alive(pid)) try { process.kill(pid, 'SIGKILL') } catch {}
  }
  rmSync(root, { recursive: true, force: true })
}
const downCalled = (root) => /^compose .* down\b/m.test(dockerLog(root))

test('npm ci 失败时立刻退出，停掉 Maven 及其子进程和本次启动的数据库', async () => {
  const root = setup({ mvn: STUBS.mvnTree, npm: STUBS.npmFail })
  try {
    const started = Date.now()
    const r = await launch(root).done
    assert.equal(r.code, 1, r.out + r.err)
    assert.match(r.err, /npm ci failed/)
    assert.match(r.out, /npm error boom/)
    assert.ok(Date.now() - started < 20000, '应当在 Maven 结束前就停下')
    await assertGone(root, ['mvn.pid', 'mvn-child.pid'])
    assert.ok(downCalled(root), '本次启动的数据库容器要停掉：\n' + dockerLog(root))
  } finally { reap(root) }
})

test('子进程不理 TERM：最多等 5 秒就 KILL，脚本照样退出', async () => {
  // trap '' TERM 会被子进程继承：Maven 和它的子进程都忽略 TERM
  const root = setup({ mvn: `trap '' TERM; ${STUBS.mvnTree}`, npm: 'sleep 1; exit 1' })
  try {
    const started = Date.now()
    const r = await launch(root).done
    assert.equal(r.code, 1, r.out + r.err)
    assert.ok(Date.now() - started < 15000, `清理要有上限，实际 ${Date.now() - started}ms`)
    await assertGone(root, ['mvn.pid', 'mvn-child.pid'])
  } finally { reap(root) }
})

test('只按 PID 发信号，不向进程组（kill 0 / 负 PID）发信号', () => {
  // kill -0 只是探活；真正发信号的是 kill -TERM / -KILL
  const kills = SCRIPT.split('\n').filter((l) => /\bkill\s+-[A-Z]/.test(l) && !/^\s*#/.test(l))
  assert.ok(kills.length >= 2)
  for (const line of kills) assert.doesNotMatch(line, /kill\s+-[A-Z]+\s+(--\s+)?(["']?-|0\b)/, line)
  assert.doesNotMatch(SCRIPT, /\bkill\s+(--\s+)?(0|-\$|"-)/)
})

test('Maven 失败时，正在跑生命周期脚本的 npm 连同子进程一起停掉', async () => {
  const root = setup({ mvn: STUBS.mvnFail, npm: STUBS.npmTree })
  try {
    const r = await launch(root).done
    assert.notEqual(r.code, 0, r.out + r.err)
    assert.match(r.err, /maven boom/)
    await assertGone(root, ['npm.pid', 'npm-child.pid'])
    assert.ok(downCalled(root), dockerLog(root))
  } finally { reap(root) }
})

test('SIGINT（Ctrl-C）在构建中：以 130 退出，进程树和数据库都停掉', async () => {
  const root = setup({ mvn: STUBS.mvnTree, npm: STUBS.npmTree })
  try {
    const { child, done } = launch(root)
    await waitFor(root, 'mvn-child.pid')
    await waitFor(root, 'npm-child.pid')
    const signalled = Date.now()
    child.kill('SIGINT')
    const r = await done
    assert.equal(r.code, 130, r.out + r.err)
    assert.ok(Date.now() - signalled < 8000, '收到信号要很快退出')
    await assertGone(root, ['mvn.pid', 'mvn-child.pid', 'npm.pid', 'npm-child.pid'])
    assert.ok(downCalled(root), dockerLog(root))
  } finally { reap(root) }
})

test('SIGTERM 在灌演示数据时：立即清理并以 143 退出，不再往下起前端', async () => {
  const seed = `import { writeFileSync } from 'node:fs'
writeFileSync(process.env.STUB + '/seed.pid', String(process.pid)); setTimeout(() => console.log('1'), 30000)`
  const root = setup({ npmInstalled: true, jar: true, seed })
  try {
    const { child, done } = launch(root, { AWD_SKIP_BUILD: '1' })
    await waitFor(root, 'seed.pid')
    const signalled = Date.now()
    child.kill('SIGTERM')
    const r = await done
    assert.equal(r.code, 143, r.out + r.err)
    assert.ok(Date.now() - signalled < 8000, '不能等灌数据自己结束才处理信号')
    await assertGone(root, ['java.pid', 'seed.pid'])
    assert.equal(existsSync(path.join(root, 'frontend.started')), false, '收到 TERM 后不许再起前端')
    assert.ok(downCalled(root), dockerLog(root))
  } finally { reap(root) }
})

test('npm ci 在后端就绪后失败：灌演示数据之前就停下', async () => {
  const seed = `import { writeFileSync } from 'node:fs'
writeFileSync(process.env.STUB + '/seed.pid', String(process.pid)); console.log('ok'); console.log('1')`
  const root = setup({ jar: true, seed, npm: 'sleep 2; echo "npm error late"; exit 1' })
  try {
    const r = await launch(root, { AWD_SKIP_BUILD: '1' }).done
    assert.equal(r.code, 1, r.out + r.err)
    assert.match(r.err, /npm ci failed/)
    assert.equal(existsSync(path.join(root, 'seed.pid')), false, 'npm 失败时不许继续改演示数据')
    await assertGone(root, ['java.pid'])
  } finally { reap(root) }
})

test('运行前已在跑的数据库容器：失败退出时不停它', async () => {
  const root = setup({ mvn: STUBS.mvnFail, npm: STUBS.npmTree, running: 'abc123\n' })
  try {
    const r = await launch(root).done
    assert.notEqual(r.code, 0)
    assert.equal(downCalled(root), false, dockerLog(root))
    await assertGone(root, ['npm.pid', 'npm-child.pid'])
  } finally { reap(root) }
})

// ---- 数据库镜像按固定 digest ----
const composeUp = (root) => dockerLog(root).split('\n').find((l) => /^compose .* up -d --wait/.test(l))
const pulls = (root) => dockerLog(root).split('\n').filter((l) => l.startsWith('pull '))

test('docker-compose.dev.yml 默认按与脚本相同的 digest 引用，没有 tag', () => {
  const compose = readFileSync(path.join(here, '../../docker-compose.dev.yml'), 'utf8')
  const image = compose.match(/^\s*image:\s*(.+)$/m)[1].trim()
  assert.equal(image, `\${AWD_DB_IMAGE:-pgvector/pgvector@${DIGEST}}`)
})

test('本机已有同 digest 的镜像：不拉取，compose 用 digest 引用启动', async () => {
  const root = setup({ mvn: STUBS.mvnFail, npmInstalled: true, localImages: [HUB] })
  try {
    await launch(root).done
    assert.deepEqual(pulls(root), [])
    assert.match(composeUp(root), new RegExp(`AWD_DB_IMAGE=${HUB.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}$`))
  } finally { reap(root) }
})

test('本机只有同名 tag（内容不符）：不使用它，按 digest 从 Docker Hub 拉', async () => {
  const root = setup({ mvn: STUBS.mvnFail, npmInstalled: true, localImages: ['pgvector/pgvector:pg16'], pullable: [HUB] })
  try {
    await launch(root).done
    assert.deepEqual(pulls(root).map((l) => l.split(' | ')[0]), [`pull ${HUB}`])
    assert.ok(composeUp(root).endsWith(`AWD_DB_IMAGE=${HUB}`), composeUp(root))
    assert.doesNotMatch(dockerLog(root), /image inspect pgvector\/pgvector:pg16/)
  } finally { reap(root) }
})

test('Docker Hub 拉不到：从镜像站按同一 digest 拉，compose 用镜像站的 digest 引用；镜像站写了 tag 也只取仓库名', async () => {
  const mirror = `registry.example/pg@${DIGEST}`
  const root = setup({ mvn: STUBS.mvnFail, npmInstalled: true, localImages: [], pullable: [mirror] })
  try {
    const r = await launch(root, { AWD_DB_MIRROR: 'registry.example/pg:pg16' }).done
    assert.deepEqual(pulls(root).map((l) => l.split(' | ')[0]), [`pull ${HUB}`, `pull ${mirror}`])
    assert.ok(composeUp(root).endsWith(`AWD_DB_IMAGE=${mirror}`), composeUp(root) + r.err)
    for (const line of pulls(root)) assert.match(line, /^pull \S+@sha256:[0-9a-f]{64} /)
  } finally { reap(root) }
})

test('镜像站回退关闭（AWD_DB_MIRROR 为空）且 Docker Hub 拉不到：停下，不按 tag 启动', async () => {
  const root = setup({ mvn: STUBS.mvnFail, npmInstalled: true, localImages: ['pgvector/pgvector:pg16'], pullable: [] })
  try {
    const r = await launch(root, { AWD_DB_MIRROR: '' }).done
    assert.equal(r.code, 1)
    assert.match(r.err, /mirror fallback is disabled/)
    assert.equal(composeUp(root), undefined, dockerLog(root))
    assert.deepEqual(pulls(root).map((l) => l.split(' | ')[0]), [`pull ${HUB}`])
  } finally { reap(root) }
})
