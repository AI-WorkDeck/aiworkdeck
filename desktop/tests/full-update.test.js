// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('fs')
const path = require('path')
const os = require('os')
const http = require('http')
const crypto = require('crypto')
const { EventEmitter } = require('events')
const { prepareMac, createFullUpdate, deferWindowsLaunch, lockPath, windowsPowerShellEnv } = require('../main/services/full-update')
const { finalize, githubFirst } = require('../scripts/finalize-update-manifest')
const { buildManifest, releaseUrls } = require('../scripts/build-patch-assets')
function root(t) { const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'full-update-')); t.after(() => fs.promises.rm(dir, { recursive: true, force: true, maxRetries: 5, retryDelay: 100 })); return dir }
function get(url) { return new Promise((resolve, reject) => http.get(url, (res) => { const chunks = []; res.on('data', (b) => chunks.push(b)); res.on('end', () => resolve({ status: res.statusCode, body: Buffer.concat(chunks) })); res.on('error', reject) }).on('error', reject)) }
function commands(calls, version = '0.12.0') {
  return async (cmd, args) => {
    calls.push([cmd, args])
    if (cmd.endsWith('hdiutil') && args[0] === 'attach') fs.mkdirSync(path.join(args.at(-1), 'AI WorkDeck.app'))
    if (cmd.endsWith('plutil')) return { stdout: version }
    if (cmd.endsWith('ditto')) fs.writeFileSync(args.at(-1), 'local ZIP bytes')
    return { stdout: '' }
  }
}

test('Mac：真实回环feed仅发布已准备ZIP，收到原生downloaded后才ready，普通退出不重开', async (t) => {
  const dir = root(t), calls = [], native = new EventEmitter()
  let feed, fetched
  native.setFeedURL = ({ url }) => { feed = url }
  native.checkForUpdates = () => { (async () => {
    assert.equal((await get(new URL('/wrong', feed))).status, 404)
    const data = JSON.parse((await get(feed)).body)
    fetched = (await get(data.url)).body.toString()
    native.emit('update-downloaded')
  })().catch((e) => native.emit('error', e)) }
  let restarts = 0
  native.quitAndInstall = () => restarts++
  fs.writeFileSync(path.join(dir, 'update.dmg'), 'verified synthetic dmg')
  const updater = createFullUpdate({ platform: 'darwin', dataDir: dir, autoUpdater: native }, commands(calls))
  assert.equal(updater.isReady(), false)
  await updater.prepare(path.join(dir, 'update.dmg'), '0.12.0')
  assert.equal(fetched, 'local ZIP bytes')
  assert.equal(updater.isReady(), true)
  assert.ok(calls.some(([cmd, args]) => cmd.endsWith('hdiutil') && args[0] === 'detach'))
  assert.equal(await updater.installOnQuit(false), false)
  assert.equal(restarts, 0)
  assert.equal(await updater.installOnQuit(true), true)
  assert.equal(restarts, 1)
  assert.equal(fs.existsSync(path.join(dir, 'update.zip')), false)
  await assert.rejects(get(feed))
})

test('Mac：原生签名拒绝不ready；版本不符仍卸载DMG且不启动原生检查', async (t) => {
  const dir = root(t), native = new EventEmitter(), calls = []
  native.setFeedURL = () => {}
  native.checkForUpdates = () => native.emit('error', new Error('signature rejected'))
  const updater = createFullUpdate({ platform: 'darwin', dataDir: dir, autoUpdater: native }, commands(calls))
  await assert.rejects(updater.prepare(path.join(dir, 'update.dmg'), '0.12.0'), /signature rejected/)
  assert.equal(updater.isReady(), false)
  const otherCalls = []
  await assert.rejects(prepareMac(path.join(dir, 'update.dmg'), '0.13.0', native, commands(otherCalls)), /版本/)
  assert.ok(otherCalls.some(([cmd, args]) => cmd.endsWith('hdiutil') && args[0] === 'detach'))
  assert.ok(!otherCalls.some(([cmd]) => cmd.endsWith('ditto')))
})

test('Windows：安装期间快开仅登记稍后启动；helper已死/损坏锁不能永久拦截', (t) => {
  const dir = root(t), file = lockPath(dir)
  fs.mkdirSync(path.dirname(file), { recursive: true })
  fs.writeFileSync(file, JSON.stringify({ helperPid: 12345 }))
  assert.equal(deferWindowsLaunch(dir, (pid) => pid === 12345), true)
  assert.ok(fs.existsSync(file + '.launch'))
  assert.equal(deferWindowsLaunch(dir, () => false), false)
  fs.writeFileSync(file, 'broken')
  assert.equal(deferWindowsLaunch(dir), false)
})

/** A release folder as the build leaves it: backend-app new in 0.12.1, the other two kept from 0.12.0. */
function releaseDir(t) {
  const dir = root(t), { privateKey, publicKey } = crypto.generateKeyPairSync('ed25519')
  const component = (name, version, text) => ({ name, version, size: text.length, sha256: crypto.createHash('sha256').update(text).digest('hex'), contentHash: text, urls: releaseUrls('assets', version, `patch-${name}-${version}.tar.gz`) })
  const kept = [component('frontend-h5', '0.12.0', 'page'), component('zetaoffice-wrapper', '0.12.0', 'editor')]
  const prev = buildManifest({ version: '0.12.0', components: [component('backend-app', '0.12.0', 'old'), ...kept], generatedAt: 'a',
    prev: { latestMajor: '0.11', telemetryUrl: 'https://telemetry.example/', channels: { 0.11: { latest: '0.11.3', components: [component('backend-app', '0.11.3', 'x')] } } } })
  const manifest = buildManifest({ version: '0.12.1', components: [component('backend-app', '0.12.1', 'jar'), ...kept], prev, generatedAt: 'b' })
  fs.mkdirSync(path.join(dir, 'patch'))
  fs.writeFileSync(path.join(dir, 'patch/patch-backend-app-0.12.1.tar.gz'), 'jar')
  const file = path.join(dir, 'patch/manifest.json')
  const write = (change = () => {}) => { const m = structuredClone(manifest); change(m); fs.writeFileSync(file, JSON.stringify(m)) }
  write()
  const run = (before = prev, options = {}) => finalize(dir, '0.12.1', privateKey.export({ type: 'pkcs8', format: 'pem' }), { prev: before, ...options })
  const refused = async (message, before) => {
    const bytes = fs.readFileSync(file)
    await assert.rejects(run(before), message)
    assert.deepEqual(fs.readFileSync(file), bytes)
    assert.deepEqual(fs.readdirSync(path.join(dir, 'patch')).filter((n) => n.endsWith('.sig') || n === 'manifest-cn.json'), [], 'nothing signed')
  }
  return { dir, file, publicKey, prev, component, write, run, refused }
}
const writeInstallers = (dir) => { for (const [name, text] of [['AI WorkDeck-0.12.1-arm64.dmg', 'synthetic dmg'], ['AI WorkDeck Setup 0.12.1.exe', 'synthetic exe']]) fs.writeFileSync(path.join(dir, name), text) }

test('发布汇总：缺任一平台拒绝，齐套后绑定真实字节哈希再签名', async (t) => {
  const { dir, file, publicKey, run, refused } = releaseDir(t)
  fs.writeFileSync(path.join(dir, 'AI WorkDeck-0.12.1-arm64.dmg'), 'synthetic dmg')
  await refused(/win32/)
  // names that only contain the version are other versions
  for (const name of ['AI WorkDeck Setup 0.12.1-acme.1.exe', 'AI WorkDeck Setup 10.12.1.exe', 'AI WorkDeck Setup 0.12.11.exe']) fs.writeFileSync(path.join(dir, name), 'other')
  await refused(/win32/)
  writeInstallers(dir)
  await run()
  assert.ok(crypto.verify(null, fs.readFileSync(file), publicKey, Buffer.from(fs.readFileSync(file + '.sig', 'utf8'), 'base64')))
  const entry = JSON.parse(fs.readFileSync(file)).channels['0.12'].installers.win32
  assert.equal(entry.size, 13)
  assert.equal(entry.sha256, crypto.createHash('sha256').update('synthetic exe').digest('hex'))
  // GitHub Release manifest (intl clients read it): GitHub first
  assert.deepEqual(entry.urls, [
    'https://github.com/AI-WorkDeck/aiworkdeck/releases/download/v0.12.1/AI.WorkDeck.Setup.0.12.1.exe',
    'https://www.aiworkdeck.com/update/desktop/installers/AI.WorkDeck.Setup.0.12.1.exe'
  ])
  // cn mirror manifest: mirror first, same entry otherwise, separately signed
  const cnFile = path.join(dir, 'patch/manifest-cn.json')
  assert.ok(crypto.verify(null, fs.readFileSync(cnFile), publicKey, Buffer.from(fs.readFileSync(cnFile + '.sig', 'utf8'), 'base64')))
  const cnEntry = JSON.parse(fs.readFileSync(cnFile)).channels['0.12'].installers.win32
  assert.deepEqual(cnEntry.urls, [...entry.urls].reverse())
  assert.equal(cnEntry.sha256, entry.sha256)
  const mac = JSON.parse(fs.readFileSync(file)).channels['0.12'].installers['darwin-arm64']
  assert.ok(mac.urls.every(url => url.endsWith('/AI.WorkDeck-0.12.1-arm64.dmg')))
})

test('发布汇总：有第二把钥匙时两份清单各多一份 .sig2；没有就只有 .sig', async (t) => {
  const next = crypto.generateKeyPairSync('ed25519')
  const plain = releaseDir(t), both = releaseDir(t)
  for (const { dir } of [plain, both]) writeInstallers(dir)
  await plain.run()
  await both.run(undefined, { signingKeyNext: next.privateKey.export({ type: 'pkcs8', format: 'pem' }) })
  for (const name of ['manifest.json', 'manifest-cn.json']) {
    assert.ok(!fs.existsSync(path.join(plain.dir, 'patch', name + '.sig2')))
    const file = path.join(both.dir, 'patch', name)
    for (const [ext, key] of [['.sig', both.publicKey], ['.sig2', next.publicKey]]) {
      assert.ok(crypto.verify(null, fs.readFileSync(file), key, Buffer.from(fs.readFileSync(file + ext, 'utf8'), 'base64')), name + ext)
    }
  }
})

test('发布汇总：没有主私钥就停，不拿第二把顶替，也不留未签名的成品', async (t) => {
  const { dir, file, prev } = releaseDir(t)
  writeInstallers(dir)
  const signingKeyNext = crypto.generateKeyPairSync('ed25519').privateKey.export({ type: 'pkcs8', format: 'pem' })
  const bytes = fs.readFileSync(file)
  for (const key of ['', undefined]) {
    for (const options of [{ prev }, { prev, signingKeyNext }]) {
      await assert.rejects(finalize(dir, '0.12.1', key, options), /signing key is missing/)
      assert.deepEqual(fs.readFileSync(file), bytes)
      assert.deepEqual(fs.readdirSync(path.join(dir, 'patch')).sort(), ['manifest.json', 'patch-backend-app-0.12.1.tar.gz'])
    }
  }
})

test('发布汇总：命令行没给上一版清单就停，不签名', (t) => {
  const { dir } = releaseDir(t)
  writeInstallers(dir)
  const key = crypto.generateKeyPairSync('ed25519').privateKey.export({ type: 'pkcs8', format: 'pem' })
  const result = require('child_process').spawnSync(process.execPath, [path.join(__dirname, '../scripts/finalize-update-manifest.js'), dir, '0.12.1'], { encoding: 'utf8', env: { ...process.env, UPDATE_SIGNING_KEY: key } })
  assert.equal(result.status, 1)
  assert.match(result.stderr, /previous manifest is missing/)
  assert.deepEqual(fs.readdirSync(path.join(dir, 'patch')).sort(), ['manifest.json', 'patch-backend-app-0.12.1.tar.gz'])
})

test('发布汇总：签名前逐个核对补丁，多一个、少一个、不一致都停', async (t) => {
  const { dir, prev, component, write, run, refused } = releaseDir(t)
  writeInstallers(dir)
  const patch = path.join(dir, 'patch/patch-backend-app-0.12.1.tar.gz')
  const list = (m) => m.channels['0.12'].components
  for (const [change, message] of [
    [(m) => list(m).push(component('extra', '0.12.1', 'x')), /既不是本次产出/],
    [(m) => list(m).pop(), /各一个/],
    [(m) => list(m).shift(), /不在清单里/],
    [(m) => { list(m)[0].sha256 = '0'.repeat(64) }, /和本次产出的/],
    [(m) => { list(m)[0].size++ }, /和本次产出的/],
    [(m) => { list(m)[1].sha256 = '0'.repeat(64) }, /也不在上一版里/],
    [(m) => { m.channels['0.11'].components[0].sha256 = '0'.repeat(64) }, /0\.11 通道和上一版不一致/],
    [(m) => { m.channels['0.12'].latest = '0.12.2' }, /does not match release/],
    [(m) => { m.channels['0.12'].notes = 'https://files.example/' }, /Manifest differs/],
    [(m) => { m.majorDownloadPage = 'https://files.example/' }, /Manifest differs/],
    [(m) => { m.telemetryUrl = 'https://files.example/' }, /Manifest differs/],
    [(m) => { m.latestMajor = '0.13' }, /Manifest differs/],
    [(m) => { m.added = 1 }, /Manifest differs/]
  ]) { write(change); await refused(message) }
  write()
  await refused(/0\.11 通道和上一版不一致/, null)
  for (const [name, text, message] of [['patch-extra-0.12.1.tar.gz', 'x', /不在清单里/], ['manifest.json.old', 'x', /Unexpected files/]]) {
    fs.writeFileSync(path.join(dir, 'patch', name), text)
    await refused(message)
    fs.rmSync(path.join(dir, 'patch', name))
  }
  fs.writeFileSync(patch, 'JAR')
  await refused(/和本次产出的/)
  fs.rmSync(patch)
  await refused(/既不是本次产出/)
  fs.writeFileSync(patch, 'jar')
  await run(prev)
})

test('Windows helper：NSIS失败落日志并保留安装包，普通退出不重开', { skip: process.platform !== 'win32' }, () => {
  const result = require('child_process').spawnSync('powershell.exe', ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', path.join(__dirname, 'install-update.test.ps1')], { encoding: 'utf8', env: windowsPowerShellEnv() })
  assert.equal(result.status, 0, result.stderr || result.stdout)
})

test('发布实际接线：先checkout再下载双平台产物，签名汇总在Release之前', () => {
  const yaml = require('js-yaml')
  const workflow = yaml.load(fs.readFileSync(path.join(__dirname, '../../.github/workflows/desktop-build.yml'), 'utf8'))
  const steps = workflow.jobs.release.steps
  const checkout = steps.findIndex((s) => s.uses?.startsWith('actions/checkout'))
  const download = steps.findIndex((s) => s.uses?.startsWith('actions/download-artifact'))
  const finalize = steps.findIndex((s) => s.run?.includes('finalize-update-manifest.js'))
  const release = steps.findIndex((s) => s.uses?.startsWith('softprops/action-gh-release'))
  assert.ok(checkout >= 0 && download > checkout && finalize > download && release > finalize)
  assert.equal(steps[finalize].env.UPDATE_SIGNING_KEY, '${{ secrets.UPDATE_SIGNING_KEY }}')
  assert.equal(steps[finalize].env.UPDATE_SIGNING_KEY_NEXT, '${{ secrets.UPDATE_SIGNING_KEY_NEXT }}')
})


test('Mac安装提交异步失败：记下错误、重开并退出，不能留下无窗口单实例锁', async (t) => {
  const dir = root(t), native = new EventEmitter(), events = []
  native.setFeedURL = () => {}
  native.checkForUpdates = () => native.emit('update-downloaded')
  native.quitAndInstall = () => setImmediate(() => native.emit('error', new Error('ShipIt permission denied')))
  fs.writeFileSync(path.join(dir, 'update.dmg'), 'verified synthetic dmg')
  const app = { relaunch: () => events.push('relaunch'), exit: code => events.push(`exit:${code}`) }
  const updater = createFullUpdate({ app, platform: 'darwin', dataDir: dir, autoUpdater: native }, commands([]))
  await updater.prepare(path.join(dir, 'update.dmg'), '0.12.0')
  assert.equal(await updater.installOnQuit(true), true)
  assert.deepEqual(events, [])
  await new Promise(resolve => setImmediate(resolve))
  assert.deepEqual(events, ['relaunch', 'exit:0'])
  assert.match(updater.lastError(), /ShipIt permission denied/)
  native.emit('error', new Error('duplicate error'))
  assert.equal(events.length, 2, '同次失败不能重复发起重开')
})

test('Windows安装期间用文件关联快开：下一进程仍收到原文档', t => {
  const dir = root(t), file = lockPath(dir)
  fs.mkdirSync(path.dirname(file), { recursive: true })
  fs.writeFileSync(file, JSON.stringify({ helperPid: 12345 }))
  assert.equal(deferWindowsLaunch(dir, () => true, () => {}, ['C:\\材料\\合同.docx']), true)
  assert.deepEqual(require('../main/open-paths').readQueuedPaths(path.join(dir, 'restart-open-paths.json')), ['C:\\材料\\合同.docx'])
})


test('Windows PowerShell子进程只清除继承的模块搜索路径，保留其他环境且不修改父进程', () => {
  const env = { Path: 'runtime-bin', PSModulePath: 'PS7-modules', psMODULEpath: 'other-PS7-modules', TEMP: 'temp-dir' }
  assert.deepEqual(windowsPowerShellEnv(env), { Path: 'runtime-bin', TEMP: 'temp-dir' })
  assert.equal(env.PSModulePath, 'PS7-modules')
})

test('Windows真实PowerShell：生产环境执行hash与签名命令，并拒绝未签名安装包', { skip: process.platform !== 'win32' }, async t => {
  const dir = root(t)
  const input = path.join(dir, 'unsigned.ps1')
  fs.writeFileSync(input, "Write-Output 'installer integrity fixture'\n")
  // The initial Windows CI run reproduced inherited PS7 module failure.
  // Do not fabricate a negative module manifest: Windows may skip incompatible
  // manifests and resolve its built-in command. Verify the actual shipping path.
  const command = `$ErrorActionPreference='Stop'; $f='${input.replace(/'/g, "''")}'; @{ hash=(Get-FileHash -LiteralPath $f -Algorithm SHA256).Hash; signature=(Get-AuthenticodeSignature -LiteralPath $f).Status.ToString() } | ConvertTo-Json -Compress`
  const { spawnSync } = require('child_process')
  const good = spawnSync('powershell.exe', ['-NoProfile', '-NonInteractive', '-Command', command], { env: windowsPowerShellEnv(), encoding: 'utf8' })
  assert.equal(good.status, 0, good.stderr || good.stdout)
  const result = JSON.parse(good.stdout)
  assert.equal(result.hash.toLowerCase(), crypto.createHash('sha256').update(fs.readFileSync(input)).digest('hex'))
  assert.equal(result.signature, 'NotSigned')
  // Exercise the shipping Authenticode preflight too: it must reject unsigned
  // bytes for the signature reason, never because the cmdlet could not load.
  const updater = createFullUpdate({ platform: 'win32', dataDir: dir })
  await assert.rejects(updater.prepare(input, '0.12.0'), /Invalid installer signature/)
  assert.equal(updater.isReady(), false)
})


test('Windows helper握手超时必须确认子进程退出，再允许main退出；不删除其他helper的锁或job', async t => {
  const vm = require('node:vm')
  const source = fs.readFileSync(path.join(__dirname, '../main/services/full-update.js'), 'utf8')
  for (const replaced of [false, true]) {
    const dir = root(t), file = lockPath(dir), events = []
    fs.mkdirSync(path.dirname(file), { recursive: true })
    const input = path.join(dir, 'update.exe')
    fs.writeFileSync(input, 'verified fixture')
    let running = true
    const context = vm.createContext({ module: { exports: {} }, __dirname: path.join(__dirname, '../main/services'),
      process: { ...process, kill(pid, signal) {
        assert.equal(pid, 321)
        if (!running) throw new Error('Process exited')
        if (signal === 0) return
        events.push('kill')
        fs.writeFileSync(file, JSON.stringify({ helperPid: replaced ? 999 : pid, jobId: replaced ? 'new-job' : JSON.parse(fs.readFileSync(file + '.job')).id }))
        if (replaced) fs.writeFileSync(file + '.job', 'different helper job')
      } }, Buffer, setTimeout: (resolve, ms) => ms === 60000 ? setTimeout(resolve, ms) : setImmediate(resolve), clearTimeout,
      require(name) {
        if (name === 'child_process') return { ...require(name), spawn() {
          const launcher = new EventEmitter()
          fs.writeFileSync(`${file}.${JSON.parse(fs.readFileSync(file + '.job')).id}.pid`, '321')
          setImmediate(() => launcher.emit('exit', 0))
          return launcher
        } }
        return require(name)
      }
    })
    vm.runInContext(source, context)
    const updater = context.module.exports.createFullUpdate({ platform: 'win32', dataDir: dir }, async () => ({}))
    await updater.prepare(input, '0.12.0')
    let settled = false
    const attempt = updater.installOnQuit(false).then(() => { settled = true }, error => { settled = true; return error })
    while (!events.length) await new Promise(resolve => setImmediate(resolve))
    assert.equal(settled, false, '发kill还不够，必须等exit确认才能交还main')
    running = false
    assert.match((await attempt).message, /更新安装器未能启动/)
    assert.equal(fs.existsSync(file), replaced)
    assert.equal(fs.existsSync(file + '.job'), replaced)
    if (replaced) assert.equal(fs.readFileSync(file + '.job', 'utf8'), 'different helper job')
  }
})

test('Windows helper: slow startup handshakes before parent exits; early failure retains diagnostics', async (t) => {
  const vm = require('node:vm')
  const source = fs.readFileSync(path.join(__dirname, '../main/services/full-update.js'), 'utf8')
  for (const earlyExit of [false, true]) {
    const dir = root(t), file = lockPath(dir)
    fs.mkdirSync(path.dirname(file), { recursive: true })
    const installer = path.join(dir, 'update.exe')
    fs.writeFileSync(installer, 'verified fixture')
    let ticks = 0
    const context = vm.createContext({ module: { exports: {} }, __dirname: path.join(__dirname, '../main/services'),
      process: { ...process, kill(pid, signal) {
        assert.equal(pid, 543)
        assert.equal(signal, 0, 'Must not kill a live helper before its slow startup handshake')
        if (earlyExit) throw new Error('Process exited')
      } }, Buffer, clearTimeout,
      setTimeout(resolve, ms) {
        if (ms === 60000) return setTimeout(resolve, ms)
        ticks++
        if (ticks === 150) fs.writeFileSync(file, JSON.stringify({ helperPid: 543, jobId: JSON.parse(fs.readFileSync(file + '.job')).id }))
        return setImmediate(resolve)
      },
      require(name) {
        if (name === 'child_process') return { ...require(name), spawn() {
          const launcher = new EventEmitter()
          fs.writeFileSync(`${file}.${JSON.parse(fs.readFileSync(file + '.job')).id}.pid`, '543')
          if (earlyExit) fs.writeFileSync(file + '.stderr.log', 'helper startup fixture error')
          setImmediate(() => launcher.emit('exit', 0))
          return launcher
        } }
        return require(name)
      }
    })
    vm.runInContext(source, context)
    const updater = context.module.exports.createFullUpdate({ platform: 'win32', dataDir: dir }, async () => ({}))
    await updater.prepare(installer, '0.12.0')
    if (earlyExit) {
      await assert.rejects(updater.installOnQuit(false), /helper startup fixture error/)
      assert.equal(ticks, 0, 'An exited helper must fail without waiting for the timeout')
    } else {
      assert.equal(await updater.installOnQuit(false), false)
      assert.equal(ticks, 150, 'A startup exceeding the old ten-second bound can complete')
      assert.equal(JSON.parse(fs.readFileSync(file)).helperPid, 543)
    }
  }
})


test('Windows真实helper：生产spawn完成握手，父进程退出后继续校验并清理', { skip: process.platform !== 'win32', timeout: 120000 }, async t => {
  const dir = path.join(root(t), "中文 helper's space"), file = lockPath(dir)
  fs.mkdirSync(dir)
  const modulePath = require.resolve('../main/services/full-update')
  const parentSource = `
    const fs = require('fs'), path = require('path')
    const { createFullUpdate, lockPath } = require(process.argv[2])
    const dir = process.argv[1], file = lockPath(dir), installer = path.join(dir, 'unsigned.exe')
    fs.mkdirSync(path.dirname(file), { recursive: true })
    fs.writeFileSync(installer, 'unsigned startup fixture; must never execute')
    ;(async () => {
      // Only skip the initial signature preflight; the real helper must reject it after parent exit.
      const updater = createFullUpdate({ platform: 'win32', dataDir: dir }, async () => ({}))
      await updater.prepare(installer, '0.12.0')
      await updater.installOnQuit(false)
      if (!fs.existsSync(file) || fs.existsSync(file + '.error')) throw new Error('Helper did not wait for its live parent')
      process.stdout.write(JSON.stringify(JSON.parse(fs.readFileSync(file, 'utf8'))))
      process.exit(0)
    })().catch(error => { console.error(error); process.exit(1) })
  `
  const child = require('child_process').spawn(process.execPath, ['-e', parentSource, dir, modulePath], { stdio: ['ignore', 'pipe', 'pipe'], windowsHide: true })
  let stdout = '', stderr = ''
  child.stdout.on('data', bytes => { stdout += bytes })
  child.stderr.on('data', bytes => { stderr += bytes })
  const timer = setTimeout(() => child.kill(), 75000)
  const code = await new Promise((resolve, reject) => { child.once('error', reject); child.once('close', resolve) }).finally(() => clearTimeout(timer))
  assert.equal(code, 0, stderr)
  const { helperPid } = JSON.parse(stdout)
  assert.ok(Number.isInteger(helperPid) && helperPid > 0, 'Real helper acknowledged before parent exited')
  const end = Date.now() + 30000
  // The helper removes its lock in finally, before PowerShell exits and releases
  // redirected log handles. File disappearance alone is not process completion.
  for (;;) {
    try { process.kill(helperPid, 0) } catch (error) {
      if (error.code === 'ESRCH') break
      throw error
    }
    assert.ok(Date.now() < end, `Update helper ${helperPid} did not exit within 30 seconds`)
    await new Promise(resolve => setTimeout(resolve, 100))
  }
  assert.match(fs.readFileSync(file + '.error', 'utf8'), /Invalid installer signature/, 'Helper continued executing after its parent exited')
  assert.equal(fs.existsSync(file), false)
  assert.equal(fs.existsSync(file + '.job'), false)
})


test('Windows真实helper QA lock probe waits for complete live matching records', { skip: process.platform !== 'win32' }, () => {
  const output = require('child_process').execFileSync('powershell.exe', ['-NoProfile', '-NonInteractive', '-File', path.join(__dirname, 'upgrade-test-lock.test.ps1')], { encoding: 'utf8', env: windowsPowerShellEnv(), timeout: 15000 })
  assert.match(output, /accepted matching live records/)
})

// 问题 92：「验证并准备更新」一挂几分钟没有任何进展。准备过程按阶段（挂载 / 打包 / 校验）报出来。
test('Mac：准备过程依次报告 mount → package → verify 三个阶段', async (t) => {
  const dir = root(t), calls = [], native = new EventEmitter(), stages = []
  native.setFeedURL = () => {}
  native.checkForUpdates = () => { setImmediate(() => native.emit('update-downloaded')) }
  fs.writeFileSync(path.join(dir, 'update.dmg'), 'verified synthetic dmg')
  const updater = createFullUpdate({ platform: 'darwin', dataDir: dir, autoUpdater: native }, commands(calls))
  await updater.prepare(path.join(dir, 'update.dmg'), '0.12.0', (stage) => stages.push([stage, calls.length]))
  assert.deepEqual(stages.map(([s]) => s), ['mount', 'package', 'verify'])
  // 每个阶段在对应命令之前报出
  const idx = (pred) => calls.findIndex(pred)
  assert.equal(stages[0][1], idx(([cmd, args]) => cmd.endsWith('hdiutil') && args[0] === 'attach'))
  assert.equal(stages[1][1], idx(([cmd]) => cmd.endsWith('ditto')))
})

test('githubFirst: every urls list puts GitHub first, keeps order otherwise, changes nothing else', () => {
  const m = { schema: 1, channels: { '0.91': { latest: '0.91.2', components: [
    { name: 'frontend-h5', sha256: 'x', urls: ['https://www.aiworkdeck.com/update/desktop/assets/a.tar.gz', 'https://github.com/AI-WorkDeck/aiworkdeck/releases/download/v0.91.2/a.tar.gz'] },
    { name: 'zetaoffice-wrapper', urls: ['https://github.com/x/y', 'https://www.aiworkdeck.com/z'] }] } } }
  const g = githubFirst(m)
  assert.deepEqual(g.channels['0.91'].components[0].urls, ['https://github.com/AI-WorkDeck/aiworkdeck/releases/download/v0.91.2/a.tar.gz', 'https://www.aiworkdeck.com/update/desktop/assets/a.tar.gz'])
  assert.deepEqual(g.channels['0.91'].components[1].urls, m.channels['0.91'].components[1].urls)
  assert.equal(g.channels['0.91'].components[0].sha256, 'x')
  assert.equal(new URL(m.channels['0.91'].components[0].urls[0]).host, 'www.aiworkdeck.com', 'input not mutated')
})
