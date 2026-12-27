// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#1940：quickstart 的失败与中断路径。docker / mvn / java / npm / curl 和灌数据脚本都用桩，quickstart.sh 本身真跑：
// - npm / Maven 任一失败，或收到 INT/TERM，都要很快以非零退出，并停掉本次起的进程树（含子孙）和本次启动的数据库容器；
// - 运行前已在跑的数据库容器不动（镜像对就复用、不对就停下），Docker 状态读不出来时不猜；数据库只按 ID 停本次启动的那个，清理有总时限；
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

// docker 桩：镜像按 local-images / pullable 判有无；容器状态在 containers（每行一个 ID）与 state-<ID>（「是否在跑 镜像ID」）里。
// 按 digest 引用的镜像 ID 都是 sha256:pinned。hang 文件里写一段参数，命中的那次调用就一直挂着（模拟 Docker 没响应）。
const DOCKER = `#!/bin/sh
echo "$* | AWD_DB_REPO=\${AWD_DB_REPO:-}" >> "$STUB/docker.log"
pat=$(cat "$STUB/hang" 2>/dev/null)
if [ -n "$pat" ]; then case "$*" in *"$pat"*) echo $$ > "$STUB/hang.pid"; exec sleep 300 ;; esac; fi
case "$1" in
  image)
    if [ "$3" = -f ]; then ref=$5; else ref=$3; fi
    grep -qxF "$ref" "$STUB/local-images" 2>/dev/null || exit 1
    if [ "$3" = -f ]; then case "$ref" in *@sha256:*) echo sha256:pinned ;; *) echo sha256:other ;; esac; fi
    exit 0 ;;
  pull) grep -qxF "$2" "$STUB/pullable" 2>/dev/null; exit $? ;;
  compose)
    case "$*" in
      *" ps "*) [ -f "$STUB/ps-fail" ] && exit 1; cat "$STUB/containers" 2>/dev/null; exit 0 ;;
      *" up "*) grep -q '^true' "$STUB"/state-* 2>/dev/null || { echo cid-new >> "$STUB/containers"; echo "true sha256:pinned" > "$STUB/state-cid-new"; }; exit 0 ;;
    esac
    exit 0 ;;
  inspect) shift 3; for c in "$@"; do echo "$c $(cat "$STUB/state-$c")"; done; exit 0 ;;
esac
exit 0
`
// 每个桩都把自己（和派生的子进程）的 PID 记下来，测试结束核对是否都已停掉
const STUBS = {
  java: `if [ "$1" = -version ]; then echo 'openjdk version "21.0.1"' >&2; exit 0; fi
echo $$ > "$STUB/java.pid"; exec sleep 60`,
  // 后端就绪后一秒退出
  javaDies: `if [ "$1" = -version ]; then echo 'openjdk version "21.0.1"' >&2; exit 0; fi
echo $$ > "$STUB/java.pid"; sleep 1; exit 1`,
  curl: 'exit 0',
  // Maven 派生一个子进程并等它：只杀 Maven 本身的话子进程会留在后台
  mvnTree: `echo $$ > "$STUB/mvn.pid"; sleep 60 & echo $! > "$STUB/mvn-child.pid"; wait`,
  mvnFail: 'sleep 1; echo "maven boom" >&2; exit 1',
  // Maven 留下一个还在跑的子进程后自己先失败退出：子进程被过继走，按进程树已找不到它
  mvnOrphan: `echo $$ > "$STUB/mvn.pid"; sh -c 'echo $$ > "$STUB/orphan.pid"; exec sleep 60' & sleep 1; echo "maven boom" >&2; exit 1`,
  npmFail: 'sleep 1; echo "npm error boom"; exit 1',
  // npm 正在跑生命周期脚本（子进程）
  npmTree: `echo $$ > "$STUB/npm.pid"; sh -c 'echo $$ > "$STUB/npm-child.pid"; exec sleep 60' & wait`,
}

function setup({ mvn = STUBS.mvnTree, npm = STUBS.npmFail, java = STUBS.java, npmInstalled = false, jar = false, seed, localImages = [HUB], pullable = [], containers = {}, psFail = false, hang = '' } = {}) {
  const root = mkdtempSync(path.join(tmpdir(), 'awd-qs-'))
  for (const dir of ['scripts', 'frontend', 'backend/target', 'bin']) mkdirSync(path.join(root, dir), { recursive: true })
  cpSync(here, path.join(root, 'scripts/quickstart'), { recursive: true })
  cpSync(path.join(here, '../../docker-compose.dev.yml'), path.join(root, 'docker-compose.dev.yml'))
  // 换掉固定端口，本机开着开发栈也能跑；不让脚本经 java_home 找到真 JDK
  writeFileSync(path.join(root, 'scripts/quickstart.sh'), SCRIPT
    .replace(/^BACKEND_PORT=\d+/m, 'BACKEND_PORT=1').replace(/^WEB_PORT=\d+/m, 'WEB_PORT=2')
    .replaceAll('/usr/libexec/java_home', '/nonexistent/java_home'))
  const stubs = { docker: DOCKER.replace(/^#!\/bin\/sh\n/, ''), java, curl: STUBS.curl, mvn, npm }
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
  writeFileSync(path.join(root, 'containers'), Object.keys(containers).map((c) => c + '\n').join(''))
  for (const [cid, state] of Object.entries(containers)) writeFileSync(path.join(root, `state-${cid}`), state + '\n')
  if (psFail) writeFileSync(path.join(root, 'ps-fail'), '')
  if (hang) writeFileSync(path.join(root, 'hang'), hang)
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
  // 兜底：脚本 45 秒还不退出就杀掉，让断言报失败而不是整个文件超时
  const guard = setTimeout(() => child.kill('SIGKILL'), 45000)
  const done = new Promise((resolve) => child.on('exit', (code, signal) => { clearTimeout(guard); resolve({ code, signal, get out() { return out }, get err() { return err } }) }))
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
  for (const name of ['mvn.pid', 'mvn-child.pid', 'npm.pid', 'npm-child.pid', 'java.pid', 'seed.pid', 'frontend.started', 'orphan.pid', 'hang.pid']) {
    const pid = pidOf(root, name)
    if (pid && alive(pid)) try { process.kill(pid, 'SIGKILL') } catch {}
  }
  rmSync(root, { recursive: true, force: true })
}
// 数据库容器只按 ID 停本次启动的那个；compose down / 停别的容器都不许
const stops = (root) => dockerLog(root).split('\n').filter((l) => /^(stop|rm|kill) |^compose .* (down|stop|rm)\b/.test(l)).map((l) => l.split(' | ')[0])
const stoppedOwn = (root) => assert.deepEqual(stops(root), ['stop -t 5 cid-new'], dockerLog(root))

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
    stoppedOwn(root)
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

test('只向本次创建、且刚确认仍有成员的进程组发信号；不碰脚本自己和调用方的进程组', () => {
  // kill -0 只是探活；真正发信号的只有 signal_groups 里那一处，目标是本次记下的组号
  const kills = SCRIPT.split('\n').filter((l) => /\bkill\s+"?-[A-Z$]/.test(l) && !/^\s*#/.test(l))
  assert.deepEqual(kills.map((l) => l.trim()), ['for g in "$@"; do kill "-$sig" -- "-$g" 2>/dev/null || true; done'])
  assert.doesNotMatch(SCRIPT, /\bkill\s+(-[A-Z]+\s+)?(--\s+)?0\b/)
  // 每次 signal_groups 的参数都是刚由 live_groups 取到的（往上找最近一次给 left 赋值的地方）
  const lines = SCRIPT.split('\n')
  const calls = lines.map((l, i) => [l, i]).filter(([l]) => /\bsignal_groups (TERM|KILL)/.test(l))
  assert.equal(calls.length, 2)
  for (const [line, i] of calls) {
    assert.match(line, /signal_groups (TERM|KILL) \$left$/, line)
    let j = i - 1
    while (j > 0 && !/\bleft=/.test(lines[j])) j--
    assert.match(lines[j], /left="\$\(live_groups\)"/, lines[j])
    assert.ok(i - j <= 2, `${line} 与 live_groups 之间隔太远`)
  }
  // live_groups 只从 PGIDS 里取，排除自己的组号和自己所在的组，并要求组里此刻还有进程
  const live = SCRIPT.slice(SCRIPT.indexOf('live_groups() {'), SCRIPT.indexOf('signal_groups() {'))
  assert.match(live, /for g in \$\{PGIDS\[@\]\+"\$\{PGIDS\[@\]\}"\}/)
  assert.match(live, /\[ "\$g" != "\$mine" \] && \[ "\$g" != "\$\$" \] && kill -0 -- "-\$g"/)
  // 组号只在 spawn 里登记，且是在 set -m 下起的作业（新进程组），登记后不删
  assert.deepEqual(SCRIPT.match(/PGIDS\+=\(.*\)/g), ['PGIDS+=("$LAST_PID")'])
  assert.match(SCRIPT, /set -m\n  "\$@" <\/dev\/null &\n  LAST_PID=\$!\n  set \+m\n  PGIDS\+=\("\$LAST_PID"\)/)
  assert.doesNotMatch(SCRIPT, /forget|PIDS=\(\$\{keep/)
})

test('Maven 先失败退出、留下还在跑的子进程：子进程照样被停掉', async () => {
  const root = setup({ mvn: STUBS.mvnOrphan, npm: STUBS.npmTree })
  try {
    const r = await launch(root).done
    assert.equal(r.code, 1, r.out + r.err)
    assert.match(r.err, /maven boom/)
    await assertGone(root, ['orphan.pid', 'npm.pid', 'npm-child.pid'])
    stoppedOwn(root)
  } finally { reap(root) }
})

test('Maven 失败时，正在跑生命周期脚本的 npm 连同子进程一起停掉', async () => {
  const root = setup({ mvn: STUBS.mvnFail, npm: STUBS.npmTree })
  try {
    const r = await launch(root).done
    assert.notEqual(r.code, 0, r.out + r.err)
    assert.match(r.err, /maven boom/)
    await assertGone(root, ['npm.pid', 'npm-child.pid'])
    stoppedOwn(root)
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
    stoppedOwn(root)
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
    stoppedOwn(root)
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

const composeUp = (root) => dockerLog(root).split('\n').find((l) => /^compose .* up -d --wait/.test(l))

test('运行前已在跑、镜像与固定 digest 一致的数据库容器：直接复用，不 compose up，失败退出时不停它', async () => {
  const root = setup({ mvn: STUBS.mvnFail, npm: STUBS.npmTree, containers: { 'cid-old': 'true sha256:pinned' } })
  try {
    const r = await launch(root).done
    assert.notEqual(r.code, 0)
    assert.match(r.out, /直接复用/)
    assert.equal(composeUp(root), undefined, dockerLog(root))
    assert.deepEqual(stops(root), [], dockerLog(root))
    await assertGone(root, ['npm.pid', 'npm-child.pid'])
  } finally { reap(root) }
})

test('运行前已在跑、镜像不是固定 digest 的数据库容器：不动它，停下并告诉用户怎么自己停', async () => {
  const root = setup({ mvn: STUBS.mvnTree, npmInstalled: true, containers: { 'cid-old': 'true sha256:other', 'cid-dead': 'false sha256:pinned' } })
  try {
    const r = await launch(root).done
    assert.equal(r.code, 1, r.out + r.err)
    assert.match(r.err, /docker stop cid-old/)
    assert.equal(composeUp(root), undefined, dockerLog(root))
    assert.deepEqual(stops(root), [], dockerLog(root))
    assert.equal(existsSync(path.join(root, 'mvn.pid')), false, '不该往下构建')
  } finally { reap(root) }
})

test('读不出数据库容器状态（compose ps 失败）：不猜，停下，不 compose up、不停任何容器', async () => {
  const root = setup({ mvn: STUBS.mvnTree, npmInstalled: true, psFail: true })
  try {
    const r = await launch(root).done
    assert.equal(r.code, 1, r.out + r.err)
    assert.match(r.err, /without touching any container/)
    assert.equal(composeUp(root), undefined, dockerLog(root))
    assert.deepEqual(stops(root), [], dockerLog(root))
  } finally { reap(root) }
})

test('查容器状态时 Docker 没响应：TERM 照样很快以 143 退出，挂着的 docker 也被停掉', async () => {
  const root = setup({ npmInstalled: true, hang: 'ps -a -q postgres' })
  try {
    const { child, done } = launch(root)
    await waitFor(root, 'hang.pid')
    const signalled = Date.now()
    child.kill('SIGTERM')
    const r = await done
    assert.equal(r.code, 143, r.out + r.err)
    assert.ok(Date.now() - signalled < 8000, `实际 ${Date.now() - signalled}ms`)
    await assertGone(root, ['hang.pid'])
    assert.deepEqual(stops(root), [], dockerLog(root))
  } finally { reap(root) }
})

test('停数据库容器时 Docker 没响应：清理有总时限，如实说可能还在跑并给出停止命令', async () => {
  const root = setup({ mvn: STUBS.mvnFail, npmInstalled: true, hang: 'stop -t 5' })
  try {
    const started = Date.now()
    const r = await launch(root).done
    assert.equal(r.code, 1, r.out + r.err)
    assert.ok(Date.now() - started < 35000, `实际 ${Date.now() - started}ms`)
    assert.match(r.err, /may still be running/)
    assert.match(r.err, /docker stop cid-new/)
    assert.doesNotMatch(r.out + r.err, /Stopped the database/)
    await assertGone(root, ['hang.pid'])
  } finally { reap(root) }
})

test('等前端依赖时后端退出了：当场失败，不再等 npm', async () => {
  const seed = `import { writeFileSync } from 'node:fs'
writeFileSync(process.env.STUB + '/seed.pid', String(process.pid)); console.log('1')`
  const root = setup({ jar: true, seed, java: STUBS.javaDies, npm: STUBS.npmTree })
  try {
    const started = Date.now()
    const r = await launch(root, { AWD_SKIP_BUILD: '1' }).done
    assert.equal(r.code, 1, r.out + r.err)
    assert.match(r.err, /backend failed or exited/)
    assert.ok(Date.now() - started < 15000, `实际 ${Date.now() - started}ms`)
    assert.equal(existsSync(path.join(root, 'seed.pid')), false)
    await assertGone(root, ['npm.pid', 'npm-child.pid'])
    stoppedOwn(root)
  } finally { reap(root) }
})

// ---- 数据库镜像按固定 digest ----
const pulls = (root) => dockerLog(root).split('\n').filter((l) => l.startsWith('pull '))

test('docker-compose.dev.yml 的 digest 是写死的：环境变量只能换仓库，换不了内容', () => {
  const compose = readFileSync(path.join(here, '../../docker-compose.dev.yml'), 'utf8')
  const images = [...compose.matchAll(/^\s*image:\s*(.+)$/gm)].map((m) => m[1].trim())
  assert.deepEqual(images, [`\${AWD_DB_REPO:-pgvector/pgvector}@${DIGEST}`])
  // 按 compose 的 ${VAR:-default} 规则展开：不论变量写成什么，引用都以同一个 digest 结尾、只有这一个 digest
  const expand = (env) => images[0].replace(/\$\{(\w+):-([^}]*)\}/g, (_, k, d) => env[k] || d)
  for (const repo of [undefined, '', 'm.daocloud.io/docker.io/pgvector/pgvector', 'pgvector/pgvector:pg16', 'evil/pg:latest']) {
    const ref = expand({ AWD_DB_REPO: repo })
    assert.ok(ref.endsWith(`@${DIGEST}`), ref)
    assert.equal(ref.match(/@sha256:/g).length, 1, ref)
  }
  assert.doesNotMatch(compose, /AWD_DB_IMAGE/)
  assert.doesNotMatch(SCRIPT, /AWD_DB_IMAGE/)
})

test('本机已有同 digest 的镜像：不拉取，compose 用 digest 引用启动', async () => {
  const root = setup({ mvn: STUBS.mvnFail, npmInstalled: true, localImages: [HUB] })
  try {
    await launch(root).done
    assert.deepEqual(pulls(root), [])
    assert.ok(composeUp(root).endsWith('AWD_DB_REPO=pgvector/pgvector'), composeUp(root))
  } finally { reap(root) }
})

test('本机只有同名 tag（内容不符）：不使用它，按 digest 从 Docker Hub 拉', async () => {
  const root = setup({ mvn: STUBS.mvnFail, npmInstalled: true, localImages: ['pgvector/pgvector:pg16'], pullable: [HUB] })
  try {
    await launch(root).done
    assert.deepEqual(pulls(root).map((l) => l.split(' | ')[0]), [`pull ${HUB}`])
    assert.ok(composeUp(root).endsWith('AWD_DB_REPO=pgvector/pgvector'), composeUp(root))
    assert.doesNotMatch(dockerLog(root), /image inspect pgvector\/pgvector:pg16/)
  } finally { reap(root) }
})

test('Docker Hub 拉不到：从镜像站按同一 digest 拉，compose 用镜像站的 digest 引用；镜像站写了 tag 也只取仓库名', async () => {
  const mirror = `registry.example/pg@${DIGEST}`
  const root = setup({ mvn: STUBS.mvnFail, npmInstalled: true, localImages: [], pullable: [mirror] })
  try {
    const r = await launch(root, { AWD_DB_MIRROR: 'registry.example/pg:pg16' }).done
    assert.deepEqual(pulls(root).map((l) => l.split(' | ')[0]), [`pull ${HUB}`, `pull ${mirror}`])
    assert.ok(composeUp(root).endsWith('AWD_DB_REPO=registry.example/pg'), composeUp(root) + r.err)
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
