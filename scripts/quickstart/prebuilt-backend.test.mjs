// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#1940：quickstart 默认预构建后端包、提交号绑定、fail-closed 校验与回退、
// 包内容审计（无密钥/内部材料）与 quickstart-prebuilt.yml 工作流契约测试。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import http from 'node:http'
import {
  chmodSync,
  cpSync,
  existsSync,
  mkdirSync,
  mkdtempSync,
  readdirSync,
  readFileSync,
  rmSync,
  statSync,
  writeFileSync,
} from 'node:fs'
import { execFileSync, spawn } from 'node:child_process'
import { tmpdir } from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import {
  DEFAULT_MANIFEST_REL,
  SOURCE_COMMIT_REL,
  resolvePrebuiltBackend,
  resolveSourceCommit,
  validateDownloadUrl,
} from './prebuilt-backend.mjs'
import { auditArchiveEntries, auditJarFile, auditTarGzFile } from './check-package-contents.mjs'
import { buildManifest, packSourceTarball } from './pack-source-tarball.mjs'

const here = path.dirname(fileURLToPath(import.meta.url))
const repoRoot = path.resolve(here, '../..')
const SCRIPT = readFileSync(path.join(here, '../quickstart.sh'), 'utf8')
const DIGEST = SCRIPT.match(/^DB_DIGEST=(sha256:[0-9a-f]{64})$/m)[1]
const HUB = `pgvector/pgvector@${DIGEST}`

const sha256 = (buf) => createHash('sha256').update(buf).digest('hex')
const COMMIT_A = 'a'.repeat(40)
const COMMIT_B = 'b'.repeat(40)

async function startServer(handler) {
  const server = http.createServer(handler)
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  return { server, base: `http://127.0.0.1:${server.address().port}` }
}

function makeManifest({ commit = COMMIT_A, platform = 'macosx-arm64', sha, bytes, urls }) {
  return {
    schemaVersion: 1,
    commit,
    sha12: commit.slice(0, 12),
    version: '0.99.0',
    platforms: {
      [platform]: {
        filename: `aiworkdeck-quickstart-backend-${commit.slice(0, 12)}-${platform}.jar`,
        sha256: sha,
        bytes,
        urls,
      },
    },
  }
}

// ---- 1. prebuilt-backend.mjs 单元测试 ----

test('默认开启：无任何环境变量时自动读取随源码包清单，核对提交号与 SHA256 后落盘 0600 并复用缓存', async (t) => {
  const root = mkdtempSync(path.join(tmpdir(), 'awd-prebuilt-default-'))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  mkdirSync(path.join(root, 'scripts/quickstart'), { recursive: true })
  const stateDir = path.join(root, '.quickstart')

  const payload = Buffer.from('synthetic-prebuilt-backend-jar-default-on')
  const expected = sha256(payload)
  const requestedPaths = []
  const { server, base } = await startServer((req, res) => {
    requestedPaths.push(req.url)
    res.writeHead(200, { 'Content-Type': 'application/java-archive' })
    res.end(payload)
  })
  t.after(() => server.close())

  const plat = process.platform === 'darwin'
    ? (process.arch === 'arm64' ? 'macosx-arm64' : 'macosx-x86_64')
    : (process.arch === 'arm64' ? 'linux-arm64' : 'linux-x86_64')

  writeFileSync(path.join(root, SOURCE_COMMIT_REL), `${COMMIT_A}\n`)
  writeFileSync(
    path.join(root, DEFAULT_MANIFEST_REL),
    JSON.stringify(makeManifest({ commit: COMMIT_A, platform: plat, sha: expected, bytes: payload.length, urls: [`${base}/backend.jar`] })),
  )

  // 关键：env 完全为空，用户不设任何环境变量，预构建默认生效
  const first = await resolvePrebuiltBackend({ env: {}, directory: stateDir, repoRoot: root })
  assert.ok(first, 'default prebuilt must activate without any env vars')
  assert.equal(first.cached, false)
  assert.equal(first.commit, COMMIT_A)
  assert.equal(first.sha256, expected)
  assert.equal(first.bytes, payload.length)
  assert.equal(statSync(first.jarPath).mode & 0o777, 0o600)
  // 绝不能向桶请求 .sha256 文件自证
  assert.deepEqual(requestedPaths, ['/backend.jar'])

  const second = await resolvePrebuiltBackend({ env: {}, directory: stateDir, repoRoot: root })
  assert.equal(second.cached, true)
  assert.equal(second.jarPath, first.jarPath)
  assert.equal(requestedPaths.length, 1)
})

test('AWD_NO_PREBUILT=1 关闭预构建开关时返回 null，不发起任何网络请求', async (t) => {
  const root = mkdtempSync(path.join(tmpdir(), 'awd-prebuilt-off-'))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  mkdirSync(path.join(root, 'scripts/quickstart'), { recursive: true })
  writeFileSync(path.join(root, SOURCE_COMMIT_REL), `${COMMIT_A}\n`)
  writeFileSync(
    path.join(root, DEFAULT_MANIFEST_REL),
    JSON.stringify(makeManifest({ commit: COMMIT_A, sha: 'a'.repeat(64), bytes: 10, urls: ['https://example.invalid/a.jar'] })),
  )
  const result = await resolvePrebuiltBackend({ env: { AWD_NO_PREBUILT: '1' }, directory: path.join(root, '.quickstart'), repoRoot: root })
  assert.equal(result, null)
})

test('清单提交号与当前源码不一致时 fail-closed 拒绝，不下载任何文件', async (t) => {
  const root = mkdtempSync(path.join(tmpdir(), 'awd-prebuilt-commit-'))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  mkdirSync(path.join(root, 'scripts/quickstart'), { recursive: true })
  let hits = 0
  const { server, base } = await startServer((req, res) => { hits++; res.writeHead(200); res.end('jar') })
  t.after(() => server.close())

  writeFileSync(path.join(root, SOURCE_COMMIT_REL), `${COMMIT_B}\n`)
  writeFileSync(
    path.join(root, DEFAULT_MANIFEST_REL),
    JSON.stringify(makeManifest({ commit: COMMIT_A, platform: 'macosx-arm64', sha: sha256(Buffer.from('jar')), bytes: 3, urls: [`${base}/a.jar`] })),
  )

  await assert.rejects(
    resolvePrebuiltBackend({
      env: { AWD_PREBUILT_PLATFORM: 'macosx-arm64' },
      directory: path.join(root, '.quickstart'),
      repoRoot: root,
    }),
    /commit mismatch/i,
  )
  assert.equal(hits, 0, '提交号不符时绝不能发起下载')
})

test('Git 仓库中 HEAD 与清单不一致时优先以 git HEAD 为准并拒绝（即使 source-commit.txt 被写旧值）', async (t) => {
  const root = mkdtempSync(path.join(tmpdir(), 'awd-prebuilt-githead-'))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  mkdirSync(path.join(root, 'scripts/quickstart'), { recursive: true })
  execFileSync('git', ['init', '-q'], { cwd: root })
  execFileSync('git', ['config', 'user.email', 'test@example.invalid'], { cwd: root })
  execFileSync('git', ['config', 'user.name', 'Test'], { cwd: root })
  writeFileSync(path.join(root, 'README.md'), 'hello\n')
  execFileSync('git', ['add', 'README.md'], { cwd: root })
  execFileSync('git', ['commit', '-q', '-m', 'init'], { cwd: root })
  const gitHead = execFileSync('git', ['rev-parse', 'HEAD'], { cwd: root, encoding: 'utf8' }).trim()

  assert.equal(resolveSourceCommit(root), gitHead)
  // 即使有人伪造了 source-commit.txt 为 COMMIT_A，git 仓下仍以 git HEAD 为准
  writeFileSync(path.join(root, SOURCE_COMMIT_REL), `${COMMIT_A}\n`)
  assert.equal(resolveSourceCommit(root), gitHead)

  writeFileSync(
    path.join(root, DEFAULT_MANIFEST_REL),
    JSON.stringify(makeManifest({ commit: COMMIT_A, platform: 'macosx-arm64', sha: 'd'.repeat(64), bytes: 10, urls: ['https://example.invalid/a.jar'] })),
  )
  await assert.rejects(
    resolvePrebuiltBackend({
      env: { AWD_PREBUILT_PLATFORM: 'macosx-arm64' },
      directory: path.join(root, '.quickstart'),
      repoRoot: root,
    }),
    /commit mismatch/i,
  )
})

test('SHA256 不匹配时 fail-closed 拒绝，清理 .part 临时文件且不落缓存', async (t) => {
  const root = mkdtempSync(path.join(tmpdir(), 'awd-prebuilt-badsha-'))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  mkdirSync(path.join(root, 'scripts/quickstart'), { recursive: true })
  const stateDir = path.join(root, '.quickstart')
  const { server, base } = await startServer((req, res) => { res.writeHead(200); res.end('tampered-jar-bytes') })
  t.after(() => server.close())

  writeFileSync(path.join(root, SOURCE_COMMIT_REL), `${COMMIT_A}\n`)
  writeFileSync(
    path.join(root, DEFAULT_MANIFEST_REL),
    JSON.stringify(makeManifest({ commit: COMMIT_A, platform: 'macosx-arm64', sha: 'e'.repeat(64), bytes: 18, urls: [`${base}/backend.jar`] })),
  )

  await assert.rejects(
    resolvePrebuiltBackend({ env: { AWD_PREBUILT_PLATFORM: 'macosx-arm64' }, directory: stateDir, repoRoot: root }),
    /SHA256 mismatch/,
  )
  const prebuiltDir = path.join(stateDir, 'prebuilt')
  assert.deepEqual(existsSync(prebuiltDir) ? readdirSync(prebuiltDir) : [], [])
})

test('下载失败（HTTP 503）与非 HTTPS 公网 URL 均 fail-closed 拒绝', async (t) => {
  const root = mkdtempSync(path.join(tmpdir(), 'awd-prebuilt-dlfail-'))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  mkdirSync(path.join(root, 'scripts/quickstart'), { recursive: true })
  const { server, base } = await startServer((req, res) => { res.writeHead(503); res.end('unavailable') })
  t.after(() => server.close())

  writeFileSync(path.join(root, SOURCE_COMMIT_REL), `${COMMIT_A}\n`)
  writeFileSync(
    path.join(root, DEFAULT_MANIFEST_REL),
    JSON.stringify(makeManifest({ commit: COMMIT_A, platform: 'macosx-arm64', sha: 'f'.repeat(64), bytes: 10, urls: [`${base}/backend.jar`] })),
  )

  await assert.rejects(
    resolvePrebuiltBackend({ env: { AWD_PREBUILT_PLATFORM: 'macosx-arm64' }, directory: path.join(root, '.quickstart'), repoRoot: root }),
    /HTTP 503/,
  )
  assert.throws(() => validateDownloadUrl('http://example.com/a.jar'), /HTTPS required/)
  assert.throws(() => validateDownloadUrl('file:///etc/passwd'), /HTTPS required/)
  assert.equal(validateDownloadUrl('https://awd-gf-demo-image.oss-cn-beijing.aliyuncs.com/demo/quickstart/sha-0123456789ab/a.jar').protocol, 'https:')
})

test('第一个地址重定向到非 HTTPS 时被拒，但继续尝试清单里的下一个地址', async (t) => {
  const root = mkdtempSync(path.join(tmpdir(), 'awd-prebuilt-redirect-'))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  mkdirSync(path.join(root, 'scripts/quickstart'), { recursive: true })
  const body = Buffer.from('good-jar-bytes')
  const { server, base } = await startServer((req, res) => {
    if (req.url === '/first.jar') {
      res.writeHead(302, { Location: 'http://example.com/evil.jar' })
      return res.end()
    }
    res.writeHead(200)
    res.end(body)
  })
  t.after(() => server.close())

  writeFileSync(path.join(root, SOURCE_COMMIT_REL), `${COMMIT_A}\n`)
  writeFileSync(
    path.join(root, DEFAULT_MANIFEST_REL),
    JSON.stringify(makeManifest({ commit: COMMIT_A, platform: 'macosx-arm64', sha: sha256(body), bytes: body.length, urls: [`${base}/first.jar`, `${base}/second.jar`] })),
  )

  const result = await resolvePrebuiltBackend({ env: { AWD_PREBUILT_PLATFORM: 'macosx-arm64' }, directory: path.join(root, '.quickstart'), repoRoot: root })
  assert.ok(result)
  assert.equal(readFileSync(result.jarPath, 'utf8'), 'good-jar-bytes')
})

// ---- 2. quickstart.sh 端到端桩集成：默认开启、校验通过启动、sha/commit/下载失败退回且绝不启动下载 jar ----

function setupQuickstartStub({ includeMvn = true } = {}) {
  const root = mkdtempSync(path.join(tmpdir(), 'awd-qs-prebuilt-'))
  for (const d of ['scripts', 'frontend/node_modules/@dcloudio/vite-plugin-uni/bin', 'backend/target', 'bin']) {
    mkdirSync(path.join(root, d), { recursive: true })
  }
  cpSync(here, path.join(root, 'scripts/quickstart'), { recursive: true })
  cpSync(path.join(here, '../../docker-compose.dev.yml'), path.join(root, 'docker-compose.dev.yml'))
  writeFileSync(
    path.join(root, 'scripts/quickstart.sh'),
    SCRIPT
      .replace(/^BACKEND_PORT=\d+/m, 'BACKEND_PORT=1')
      .replace(/^WEB_PORT=\d+/m, 'WEB_PORT=2')
      .replaceAll('/usr/libexec/java_home', '/nonexistent/java_home'),
  )
  writeFileSync(path.join(root, 'frontend/node_modules/.package-lock.json'), '{}')
  writeFileSync(path.join(root, 'frontend/node_modules/@dcloudio/vite-plugin-uni/bin/uni.js'), 'process.exit(0)')
  writeFileSync(path.join(root, 'scripts/quickstart/seed-demo.mjs'), 'console.log("ok"); console.log("1")')
  writeFileSync(
    path.join(root, 'scripts/quickstart/auth.mjs'),
    readFileSync(path.join(here, 'auth.mjs'), 'utf8').replace(
      'if (!response.ok || result.code !== 0 || result.data?.id !== session.user.id)',
      'if (false)',
    ),
  )

  const docker = `#!/bin/sh
case "$1" in
  image) [ "$3" = "${HUB}" ] || [ "$5" = "${HUB}" ] || exit 1; [ "$3" = -f ] && echo sha256:pinned; exit 0 ;;
  compose)
    case "$*" in
      *" ps "*) cat "$STUB/containers" 2>/dev/null; exit 0 ;;
      *" up "*) echo cid-new > "$STUB/containers"; echo "true sha256:pinned" > "$STUB/state-cid-new"; exit 0 ;;
    esac ;;
  inspect) shift 3; for c in "$@"; do echo "$c $(cat "$STUB/state-$c")"; done; exit 0 ;;
esac
exit 0`
  const java = `#!/bin/sh
if [ "$1" = -version ]; then echo 'openjdk version "21.0.1"' >&2; exit 0; fi
echo "$*" > "$STUB/java.args"
exit 1`
  const mvn = `#!/bin/sh
echo "$*" >> "$STUB/mvn.log"
touch "$STUB/backend/target/backend-0.jar"
exit 0`
  const stubs = { docker, java, curl: '#!/bin/sh\nexit 0', npm: '#!/bin/sh\nexit 0' }
  if (includeMvn) stubs.mvn = mvn
  for (const [name, body] of Object.entries(stubs)) {
    const fp = path.join(root, 'bin', name)
    writeFileSync(fp, `${body}\n`)
    chmodSync(fp, 0o755)
  }
  return root
}

function runQuickstart(root, extraEnv = {}) {
  return new Promise((resolve) => {
    const child = spawn('/bin/bash', [path.join(root, 'scripts/quickstart.sh')], {
      env: {
        PATH: `${path.join(root, 'bin')}:${path.dirname(process.execPath)}:/usr/bin:/bin`,
        HOME: root,
        STUB: root,
        AWD_NO_OPEN: '1',
        ...extraEnv,
      },
      stdio: ['ignore', 'pipe', 'pipe'],
    })
    let out = '', err = ''
    child.stdout.on('data', (d) => { out += d })
    child.stderr.on('data', (d) => { err += d })
    child.on('exit', (code) => resolve({ code, out, err }))
  })
}

const currentPlatform = () => (process.platform === 'darwin'
  ? (process.arch === 'arm64' ? 'macosx-arm64' : 'macosx-x86_64')
  : (process.arch === 'arm64' ? 'linux-arm64' : 'linux-x86_64'))

test('quickstart.sh 默认开启预构建：不设任何预构建环境变量，校验通过即直接启动下载的 JAR 且不跑 mvn', async (t) => {
  const root = setupQuickstartStub({ includeMvn: false })
  t.after(() => rmSync(root, { recursive: true, force: true }))
  const payload = Buffer.from('verified-fat-jar-content')
  const expected = sha256(payload)
  const { server, base } = await startServer((req, res) => { res.writeHead(200); res.end(payload) })
  t.after(() => server.close())

  writeFileSync(path.join(root, SOURCE_COMMIT_REL), `${COMMIT_A}\n`)
  writeFileSync(
    path.join(root, DEFAULT_MANIFEST_REL),
    JSON.stringify(makeManifest({ commit: COMMIT_A, platform: currentPlatform(), sha: expected, bytes: payload.length, urls: [`${base}/backend.jar`] })),
  )

  const r = await runQuickstart(root)
  assert.match(r.out, /\[quickstart\] backend_mode=prebuilt/)
  assert.match(r.out, /\[quickstart\] prebuilt_backend_seconds=/)
  assert.equal(existsSync(path.join(root, 'mvn.log')), false, '预构建命中时不得运行 mvn')
  assert.match(readFileSync(path.join(root, 'java.args'), 'utf8'), /-jar .*\.quickstart\/prebuilt\/backend-.*\.jar/)
})

test('quickstart.sh 校验失败（SHA 不符）：绝不启动下载来的 JAR，退回现场构建', async (t) => {
  const root = setupQuickstartStub({ includeMvn: true })
  t.after(() => rmSync(root, { recursive: true, force: true }))
  const { server, base } = await startServer((req, res) => { res.writeHead(200); res.end('evil-tampered-jar') })
  t.after(() => server.close())

  writeFileSync(path.join(root, SOURCE_COMMIT_REL), `${COMMIT_A}\n`)
  writeFileSync(
    path.join(root, DEFAULT_MANIFEST_REL),
    JSON.stringify(makeManifest({ commit: COMMIT_A, platform: currentPlatform(), sha: '1'.repeat(64), bytes: 17, urls: [`${base}/backend.jar`] })),
  )

  const r = await runQuickstart(root)
  assert.match(r.err, /SHA256 mismatch/)
  assert.match(r.err, /falling back to local Maven build/)
  assert.match(r.out, /\[quickstart\] backend_mode=fallback-build/)
  assert.equal(existsSync(path.join(root, 'mvn.log')), true, '校验失败后必须退回现场 Maven 构建')
  const javaArgs = readFileSync(path.join(root, 'java.args'), 'utf8')
  assert.doesNotMatch(javaArgs, /-jar .*prebuilt/, '绝不能启动下载来的 prebuilt jar')
  assert.match(javaArgs, /-jar target\/backend-0\.jar/)
})

test('quickstart.sh 校验失败且关闭回退（AWD_PREBUILT_FALLBACK=0）：以非零退出，既不跑 mvn 也绝不启动下载来的 JAR', async (t) => {
  const root = setupQuickstartStub({ includeMvn: true })
  t.after(() => rmSync(root, { recursive: true, force: true }))
  const { server, base } = await startServer((req, res) => { res.writeHead(200); res.end('evil-tampered-jar') })
  t.after(() => server.close())

  writeFileSync(path.join(root, SOURCE_COMMIT_REL), `${COMMIT_A}\n`)
  writeFileSync(
    path.join(root, DEFAULT_MANIFEST_REL),
    JSON.stringify(makeManifest({ commit: COMMIT_A, platform: currentPlatform(), sha: '1'.repeat(64), bytes: 17, urls: [`${base}/backend.jar`] })),
  )

  const r = await runQuickstart(root, { AWD_PREBUILT_FALLBACK: '0' })
  assert.equal(r.code, 1)
  assert.match(r.err, /fallback is disabled/)
  assert.equal(existsSync(path.join(root, 'mvn.log')), false)
  assert.equal(existsSync(path.join(root, 'java.args')), false, '绝不能启动未通过校验的 JAR')
})

test('quickstart.sh 清单提交号不符：不下载、不启动预构建 JAR，退回现场构建', async (t) => {
  const root = setupQuickstartStub({ includeMvn: true })
  t.after(() => rmSync(root, { recursive: true, force: true }))
  let hits = 0
  const { server, base } = await startServer((req, res) => { hits++; res.writeHead(200); res.end('jar') })
  t.after(() => server.close())

  writeFileSync(path.join(root, SOURCE_COMMIT_REL), `${COMMIT_B}\n`)
  writeFileSync(
    path.join(root, DEFAULT_MANIFEST_REL),
    JSON.stringify(makeManifest({ commit: COMMIT_A, platform: currentPlatform(), sha: sha256(Buffer.from('jar')), bytes: 3, urls: [`${base}/backend.jar`] })),
  )

  const r = await runQuickstart(root)
  assert.equal(hits, 0)
  assert.match(r.err, /commit mismatch/i)
  assert.match(r.out, /\[quickstart\] backend_mode=fallback-build/)
  assert.equal(existsSync(path.join(root, 'mvn.log')), true)
  assert.match(readFileSync(path.join(root, 'java.args'), 'utf8'), /-jar target\/backend-0\.jar/)
})

test('quickstart.sh 下载失败（HTTP 503）：退回现场构建且不启动未校验 JAR', async (t) => {
  const root = setupQuickstartStub({ includeMvn: true })
  t.after(() => rmSync(root, { recursive: true, force: true }))
  const { server, base } = await startServer((req, res) => { res.writeHead(503); res.end('down') })
  t.after(() => server.close())

  writeFileSync(path.join(root, SOURCE_COMMIT_REL), `${COMMIT_A}\n`)
  writeFileSync(
    path.join(root, DEFAULT_MANIFEST_REL),
    JSON.stringify(makeManifest({ commit: COMMIT_A, platform: currentPlatform(), sha: '2'.repeat(64), bytes: 10, urls: [`${base}/backend.jar`] })),
  )

  const r = await runQuickstart(root)
  assert.match(r.err, /HTTP 503/)
  assert.match(r.out, /\[quickstart\] backend_mode=fallback-build/)
  assert.equal(existsSync(path.join(root, 'mvn.log')), true)
  assert.match(readFileSync(path.join(root, 'java.args'), 'utf8'), /-jar target\/backend-0\.jar/)
  assert.doesNotMatch(readFileSync(path.join(root, 'java.args'), 'utf8'), /-jar .*prebuilt/)
})

test('quickstart.sh 设 AWD_NO_PREBUILT=1 可排错关闭预构建，直接现场构建', async (t) => {
  const root = setupQuickstartStub({ includeMvn: true })
  t.after(() => rmSync(root, { recursive: true, force: true }))
  let hits = 0
  const { server, base } = await startServer((req, res) => { hits++; res.writeHead(200); res.end('jar') })
  t.after(() => server.close())

  writeFileSync(path.join(root, SOURCE_COMMIT_REL), `${COMMIT_A}\n`)
  writeFileSync(
    path.join(root, DEFAULT_MANIFEST_REL),
    JSON.stringify(makeManifest({ commit: COMMIT_A, platform: currentPlatform(), sha: sha256(Buffer.from('jar')), bytes: 3, urls: [`${base}/backend.jar`] })),
  )

  const r = await runQuickstart(root, { AWD_NO_PREBUILT: '1' })
  assert.equal(hits, 0)
  assert.match(r.out, /\[quickstart\] backend_mode=build/)
  assert.equal(existsSync(path.join(root, 'mvn.log')), true)
})

// ---- 3. 包内容审计（check-package-contents.mjs）与源码包打包测试 ----

test('包内容检查：拦截 .env、私钥、.agent/、.claude/、内部 docs/，放行公开许可与公钥', () => {
  const clean = auditArchiveEntries([
    'aiworkdeck-quickstart-aaaaaaaaaaaa/README.md',
    'aiworkdeck-quickstart-aaaaaaaaaaaa/docker-compose.dev.yml',
    'aiworkdeck-quickstart-aaaaaaaaaaaa/docs/getting-started.md',
    'aiworkdeck-quickstart-aaaaaaaaaaaa/docs/demo.md',
    'aiworkdeck-quickstart-aaaaaaaaaaaa/backend/.env.example',
    'aiworkdeck-quickstart-aaaaaaaaaaaa/frontend/.env.local.example',
    'aiworkdeck-quickstart-aaaaaaaaaaaa/frontend/.env.production.example',
    'aiworkdeck-quickstart-aaaaaaaaaaaa/backend/src/main/resources/license/trial-public-key.pem',
    'aiworkdeck-quickstart-aaaaaaaaaaaa/brand/aiworkdeck/keys/registry-2026-12-23.pub.pem',
    'aiworkdeck-quickstart-aaaaaaaaaaaa/brand/fixtures/acme/keys/trial.pub.pem',
    'aiworkdeck-quickstart-aaaaaaaaaaaa/scripts/quickstart/prebuilt-backend.manifest.json',
    'aiworkdeck-quickstart-aaaaaaaaaaaa/scripts/quickstart/source-commit.txt',
  ], {
    kind: 'source-tarball',
    readContent: (entry) => (entry.endsWith('.pem')
      ? Buffer.from('-----BEGIN PUBLIC KEY-----\nMCowBQYDK2VwAyEAtest\n-----END PUBLIC KEY-----\n')
      : null),
  })
  assert.deepEqual(clean.violations, [])

  const poisoned = auditArchiveEntries([
    'pkg/.env',
    'pkg/backend/.env.production',
    'pkg/secrets/signing.key',
    'pkg/cert.p12',
    'pkg/AuthKey.p8',
    'pkg/.agent/notes.md',
    'pkg/.claude/agents/eng-infra.md',
    'pkg/.remember/remember.md',
    'pkg/docs/dev-notes/internal.md',
    'pkg/docs/AUDIT_2026-08-20_REMAINING.md',
    'pkg/docs/qa/report.md',
    'pkg/backend/src/main/resources/license/trial-public-key.pem',
    'pkg/unknown.pem',
    'pkg/brand/aiworkdeck/keys/update.pub.pem',
    'pkg/brand/aiworkdeck/keys/update.pem',
    'pkg/brand/aiworkdeck/secret/x.pub.pem',
  ], {
    kind: 'source-tarball',
    readContent: (entry) => (entry.endsWith('.pem')
      ? Buffer.from('-----BEGIN PRIVATE KEY-----\nFAKE\n-----END PRIVATE KEY-----\n')
      : null),
  })
  // 全部 16 个问题条目都应被拦截（品牌目录下的 .pub.pem 若含私钥同样拦截；非 keys/ 目录或非 .pub.pem 不放行）
  assert.equal(new Set(poisoned.violations.map((v) => v.entry)).size, 16, JSON.stringify(poisoned.violations, null, 2))
})

test('包内容检查：对真实 ZIP(JAR) 与 tar.gz 产物执行检查，拦截带私钥/敏感文件的伪造包', async (t) => {
  const work = mkdtempSync(path.join(tmpdir(), 'awd-pkg-audit-'))
  t.after(() => rmSync(work, { recursive: true, force: true }))

  // 用 python3 zipfile 造一个干净 JAR 和一个混入 .env 的脏 JAR
  const cleanJar = path.join(work, 'clean.jar')
  const dirtyJar = path.join(work, 'dirty.jar')
  execFileSync('python3', ['-c', `
import zipfile, sys
with zipfile.ZipFile(sys.argv[1], 'w') as z:
    z.writestr('META-INF/MANIFEST.MF', 'Manifest-Version: 1.0\\n')
    z.writestr('BOOT-INF/classes/application.yml', 'server:\\n  port: 9696\\n')
    z.writestr('BOOT-INF/classes/license/trial-public-key.pem', '-----BEGIN PUBLIC KEY-----\\nABC\\n-----END PUBLIC KEY-----\\n')
    z.writestr('BOOT-INF/classes/brand/keys/update.pub.pem', '-----BEGIN PUBLIC KEY-----\\nABC\\n-----END PUBLIC KEY-----\\n')
with zipfile.ZipFile(sys.argv[2], 'w') as z:
    z.writestr('BOOT-INF/classes/.env', 'SECRET=1\\n')
    z.writestr('BOOT-INF/classes/private.key', '-----BEGIN PRIVATE KEY-----\\n')
    z.writestr('BOOT-INF/classes/brand/keys/registry.pub.pem', '-----BEGIN PRIVATE KEY-----\\nX\\n')
`, cleanJar, dirtyJar])

  const cleanRes = auditJarFile(cleanJar)
  assert.equal(cleanRes.ok, true, JSON.stringify(cleanRes.violations))
  assert.equal(cleanRes.entryCount, 4)

  const dirtyRes = auditJarFile(dirtyJar)
  assert.equal(dirtyRes.ok, false)
  assert.equal(dirtyRes.violations.length, 3)

  // 用 packSourceTarball 在临时 git 仓上实打一份源码包并过审
  const fakeRepo = path.join(work, 'repo')
  mkdirSync(path.join(fakeRepo, 'scripts/quickstart'), { recursive: true })
  mkdirSync(path.join(fakeRepo, 'docs/dev-notes'), { recursive: true })
  mkdirSync(path.join(fakeRepo, '.claude/agents'), { recursive: true })
  mkdirSync(path.join(fakeRepo, 'desktop'), { recursive: true })
  writeFileSync(path.join(fakeRepo, 'desktop/package.json'), JSON.stringify({ version: '0.99.0' }))
  writeFileSync(path.join(fakeRepo, 'docs/getting-started.md'), '# Getting started\n')
  writeFileSync(path.join(fakeRepo, 'docs/demo.md'), '# Demo\n')
  writeFileSync(path.join(fakeRepo, 'docs/dev-notes/secret-internal.md'), 'internal\n')
  writeFileSync(path.join(fakeRepo, '.claude/agents/eng-infra.md'), 'agent\n')
  writeFileSync(path.join(fakeRepo, 'README.md'), '# README\n')
  execFileSync('git', ['init', '-q'], { cwd: fakeRepo })
  execFileSync('git', ['config', 'user.email', 'test@example.invalid'], { cwd: fakeRepo })
  execFileSync('git', ['config', 'user.name', 'Test'], { cwd: fakeRepo })
  execFileSync('git', ['add', '.'], { cwd: fakeRepo })
  execFileSync('git', ['commit', '-q', '-m', 'init'], { cwd: fakeRepo })
  const head = execFileSync('git', ['rev-parse', 'HEAD'], { cwd: fakeRepo, encoding: 'utf8' }).trim()
  const sha12 = head.slice(0, 12)

  const jarsDir = path.join(work, 'jars')
  mkdirSync(jarsDir, { recursive: true })
  for (const plat of ['macosx-arm64', 'macosx-x86_64', 'linux-x86_64', 'linux-arm64']) {
    cpSync(cleanJar, path.join(jarsDir, `aiworkdeck-quickstart-backend-${sha12}-${plat}.jar`))
  }
  const outDir = path.join(work, 'out')
  const built = packSourceTarball({ repoRoot: fakeRepo, jarsDir, outDir })
  assert.equal(built.commit, head)
  assert.equal(built.manifest.commit, head)
  assert.deepEqual(Object.keys(built.manifest.platforms).sort(), ['linux-arm64', 'linux-x86_64', 'macosx-arm64', 'macosx-x86_64'])
  const tarAudit = auditTarGzFile(built.tarballPath)
  assert.equal(tarAudit.ok, true, JSON.stringify(tarAudit.violations))
  assert.ok(tarAudit.entries.includes('scripts/quickstart/prebuilt-backend.manifest.json'))
  assert.ok(tarAudit.entries.includes('scripts/quickstart/source-commit.txt'))
  assert.ok(tarAudit.entries.includes('docs/getting-started.md'))
  assert.equal(tarAudit.entries.some((e) => e.includes('dev-notes')), false)
  assert.equal(tarAudit.entries.some((e) => e.includes('.claude/')), false)
})

// ---- 4. CI workflow 静态契约测试 ----

test('quickstart-prebuilt.yml：ubuntu 四平台 fat jar + 同提交源码包，只传 artifact，无新密钥/无 OSS 上传/不碰 v* 与 clean', () => {
  const wfPath = path.join(repoRoot, '.github/workflows/quickstart-prebuilt.yml')
  const raw = readFileSync(wfPath, 'utf8')

  assert.match(raw, /SPDX-License-Identifier: AGPL-3\.0-or-later/)
  assert.match(raw, /^permissions:\n  contents: read$/m)
  assert.doesNotMatch(raw, /^\s+tags:/m, '不在 v* 标签上触发')
  assert.doesNotMatch(raw, /BUILD_PROFILE|clean/i, '不碰 BUILD_PROFILE=clean')
  assert.doesNotMatch(raw, /secrets\./, 'CI 里不加任何新密钥')
  assert.doesNotMatch(raw, /ossutil|aliyun|action-gh-release/, 'CI 里不上传 OSS 或发 Release')
  assert.doesNotMatch(raw, /cache:\s*maven/, '不许用 setup-java cache: maven（dev-board#1816）')
  assert.doesNotMatch(raw, /actions\/cache(\/save)?@/, '不许在非 warm job 里写 ~/.m2 缓存')

  const buildSection = raw.slice(raw.indexOf('  build-backend:'), raw.indexOf('  package-source:'))
  assert.match(buildSection, /runs-on: ubuntu-24\.04/)
  for (const plat of ['macosx-arm64', 'macosx-x86_64', 'linux-x86_64', 'linux-arm64']) {
    assert.match(buildSection, new RegExp(`- ${plat}\\b`), `缺少平台 ${plat}`)
  }
  assert.match(buildSection, /uses: \.\/\.github\/actions\/maven-setup/)
  assert.match(buildSection, /uses: actions\/upload-artifact@[0-9a-f]{40} # v7\./)

  const pkgSection = raw.slice(raw.indexOf('  package-source:'))
  assert.match(pkgSection, /needs: \[build-backend\]/)
  assert.match(pkgSection, /runs-on: ubuntu-24\.04/)
  assert.match(pkgSection, /pack-source-tarball\.mjs/)
  assert.match(pkgSection, /check-package-contents\.mjs/)
  assert.match(pkgSection, /uses: actions\/upload-artifact@[0-9a-f]{40} # v7\./)
})
