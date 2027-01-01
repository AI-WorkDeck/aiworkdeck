// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test')
const assert = require('node:assert')
const fs = require('fs')
const os = require('os')
const path = require('path')
const { createModelManager } = require('../main/services/model-manager')

// 假下载进程：向组件目录落盘字节（整体进度=已落盘字节/estBytes，不再解析
// stdout 百分比——那是单文件 tqdm，多文件会反复 0→100%），随后正常退出
const { MINERU_REQUIRED, saveInventory } = require('../main/services/model-inventory')
function fixtureCode(id) {
  return `
    const fs = require('fs'), path = require('path');
    const dir = path.join(process.cwd(), 'models', ${JSON.stringify(id.replace('-models', ''))});
    const put = (name, value) => { const file = path.join(dir, name); fs.mkdirSync(path.dirname(file), {recursive:true}); fs.writeFileSync(file, value); };
    if (${JSON.stringify(id)} === 'mineru-models') {
      const root = path.join(dir, 'pipeline');
      for (const name of ${JSON.stringify(MINERU_REQUIRED)}) put('pipeline/' + name + (name.endsWith('.onnx') ? '' : '/weights.bin'), Buffer.alloc(550));
      put('mineru.json', JSON.stringify({'models-dir':{pipeline:root}}));
    } else {
      const asr = ${JSON.stringify(id)} === 'asr-models';
      const repo = asr ? 'Systran--faster-whisper-medium' : 'hexgrad--Kokoro-82M-v1.1-zh';
      const prefix = 'hub/models--' + repo + '/';
      put(prefix + 'refs/main', 'a'.repeat(40));
      const files = asr ? ['config.json','tokenizer.json','vocabulary.json','model.bin']
        : ['config.json','kokoro-v1_1-zh.pth','voices/zf_001.pt','voices/zm_010.pt','voices/af_maple.pt','voices/bf_vale.pt'];
      for (const file of files) put(prefix + 'snapshots/' + 'a'.repeat(40) + '/' + file, file === 'vocabulary.json' ? '["!","<|endoftext|>"]' : file.endsWith('.json') ? '{}' : Buffer.alloc(550));
    }
  `
}
const FAKE_DOWNLOAD_OK = fixtureCode('mineru-models') + `setTimeout(() => process.exit(0), 300)`
// 假下载进程：挂住直到被杀
const FAKE_DOWNLOAD_HANG = `console.log('starting 1%'); setInterval(() => {}, 1000)`
// 假下载进程：直接失败
const FAKE_DOWNLOAD_FAIL = `console.error('boom'); process.exit(3)`

function tmpDataDir() {
  return fs.mkdtempSync(path.join(os.tmpdir(), 'awd-mm-'))
}

function makeManager(dataDir, script, events) {
  return createModelManager({
    dataDir,
    resourcesPath: null,
    packaged: false,
    onProgress: (e) => events.push(e),
    progressPollMs: 50, // 测试提速：整体进度轮询间隔（生产 1s）
    // 测试注入：覆盖真实的 mineru 下载命令
    spawnSpecOverride: () => ({
      cmd: process.execPath,
      args: ['-e', script],
      env: process.env,
      cwd: dataDir
    })
  })
}

function waitFor(cond, timeoutMs = 5000) {
  return new Promise((resolve, reject) => {
    const start = Date.now()
    const t = setInterval(() => {
      if (cond()) { clearInterval(t); resolve() }
      else if (Date.now() - start > timeoutMs) { clearInterval(t); reject(new Error('waitFor timeout')) }
    }, 25)
  })
}

test('status lists all registered components (mineru + kokoro + asr)', () => {
  const mm = makeManager(tmpDataDir(), FAKE_DOWNLOAD_OK, [])
  const ids = mm.status().map((c) => c.id).sort()
  assert.deepStrictEqual(ids, ['asr-models', 'kokoro-models', 'mineru-models'])
})

test('status: absent initially, installed after successful download with marker', async () => {
  const dataDir = tmpDataDir()
  const events = []
  const mm = makeManager(dataDir, FAKE_DOWNLOAD_OK, events)
  // 整体进度分母缩到测试规模：假下载落盘 550 字节 → 55%
  mm.component('mineru-models').estBytes = 1000

  assert.strictEqual(mm.isInstalled('mineru-models'), false)
  assert.strictEqual(mm.status().find((c) => c.id === 'mineru-models').state, 'absent')

  const res = await mm.download('mineru-models')
  assert.strictEqual(res.ok, true)
  assert.strictEqual(mm.status().find((c) => c.id === 'mineru-models').state, 'downloading')

  await waitFor(() => mm.isInstalled('mineru-models'))
  assert.strictEqual(mm.status().find((c) => c.id === 'mineru-models').state, 'installed')
  // 进度事件：至少一次字节级整体百分比（55%，且未到 done 前封顶 99）+ 一次 done
  assert.ok(events.some((e) => e.id === 'mineru-models' && e.percent > 0 && e.percent <= 99))
  assert.ok(events.every((e) => e.phase !== 'progress' || e.percent === undefined || e.percent <= 99))
  assert.ok(events.some((e) => e.phase === 'done'))
})

test('download twice rejects while downloading', async () => {
  const dataDir = tmpDataDir()
  const events = []
  const mm = makeManager(dataDir, FAKE_DOWNLOAD_HANG, events)
  await mm.download('mineru-models')
  await assert.rejects(() => mm.download('mineru-models'), /already/)
  await mm.cancel('mineru-models')
})

test('cancel returns state to absent without marker', async () => {
  const dataDir = tmpDataDir()
  const events = []
  const mm = makeManager(dataDir, FAKE_DOWNLOAD_HANG, events)
  await mm.download('mineru-models')
  await mm.cancel('mineru-models')
  await waitFor(() => mm.status().find((c) => c.id === 'mineru-models').state === 'absent')
  assert.strictEqual(mm.isInstalled('mineru-models'), false)
})

test('failed download emits error phase and state error', async () => {
  const dataDir = tmpDataDir()
  const events = []
  const mm = makeManager(dataDir, FAKE_DOWNLOAD_FAIL, events)
  await mm.download('mineru-models')
  await waitFor(() => events.some((e) => e.phase === 'error'))
  assert.strictEqual(mm.status().find((c) => c.id === 'mineru-models').state, 'error')
  assert.strictEqual(mm.isInstalled('mineru-models'), false)
})

test('remove clears installed state', async () => {
  const dataDir = tmpDataDir()
  const events = []
  const mm = makeManager(dataDir, FAKE_DOWNLOAD_OK, events)
  await mm.download('mineru-models')
  await waitFor(() => mm.isInstalled('mineru-models'))
  await mm.remove('mineru-models')
  assert.strictEqual(mm.isInstalled('mineru-models'), false)
  assert.strictEqual(mm.status().find((c) => c.id === 'mineru-models').state, 'absent')
})

// ── 下载源顺序（dev-board#583）：kokoro/asr 先 ModelScope，失败再回落 hf-mirror ──
// 假下载器按 source 决定成败，并把每次被调起的 source 记进 calls.log
const MS_FAIL_LINE = 'error[network]: URLError: <urlopen error boom-ms>'
const HF_FAIL_LINE = 'huggingface_hub.errors.LocalEntryNotFoundError: boom-hf'

function makeSourcedManager(dataDir, behavior, events) {
  const logFile = path.join(dataDir, 'calls.log')
  const mm = createModelManager({
    dataDir,
    resourcesPath: null,
    packaged: false,
    onProgress: (e) => events.push(e),
    progressPollMs: 50,
    spawnSpecOverride: (component, ctx, source) => {
      const mode = behavior[source] || 'fail'
      const failLine = mode === 'disk'
        ? 'error[disk]: OSError: [Errno 28] No space left on device'
        : (source === 'hf' ? HF_FAIL_LINE : MS_FAIL_LINE)
      const body = mode === 'ok'
        ? fixtureCode(component.id) + `console.log('done'); process.exit(0)`
        : mode === 'hang'
          ? `console.log('starting'); setInterval(() => {}, 1000)`
          : `console.log(${JSON.stringify(failLine)}); process.exit(1)`
      return {
        cmd: process.execPath,
        args: ['-e', `require('fs').appendFileSync(${JSON.stringify(logFile)}, ${JSON.stringify(String(source))} + '\\n'); ${body}`],
        env: process.env,
        cwd: dataDir
      }
    }
  })
  const calls = () => {
    try { return fs.readFileSync(logFile, 'utf8').split('\n').filter(Boolean) } catch (e) { return [] }
  }
  return { mm, calls }
}

test('kokoro/asr: ModelScope 成功就不走 hf 回落', async () => {
  const dataDir = tmpDataDir()
  const events = []
  const { mm, calls } = makeSourcedManager(dataDir, { modelscope: 'ok', hf: 'ok' }, events)
  await mm.download('asr-models')
  await waitFor(() => mm.isInstalled('asr-models'))
  assert.deepStrictEqual(calls(), ['modelscope'])
})

test('kokoro/asr: ModelScope 失败回落 hf-mirror，回落成功即装好', async () => {
  const dataDir = tmpDataDir()
  const events = []
  const { mm, calls } = makeSourcedManager(dataDir, { modelscope: 'fail', hf: 'ok' }, events)
  await mm.download('kokoro-models')
  await waitFor(() => mm.isInstalled('kokoro-models'))
  assert.deepStrictEqual(calls(), ['modelscope', 'hf'])
  assert.ok(!events.some((e) => e.phase === 'error'), '回落成功时不该发 error')
})

test('kokoro/asr: 两个源都失败时 message 是人话且附原始异常', async () => {
  const dataDir = tmpDataDir()
  const events = []
  const { mm, calls } = makeSourcedManager(dataDir, { modelscope: 'fail', hf: 'fail' }, events)
  await mm.download('asr-models')
  await waitFor(() => events.some((e) => e.phase === 'error'))
  assert.deepStrictEqual(calls(), ['modelscope', 'hf'])
  const st = mm.status().find((c) => c.id === 'asr-models')
  assert.strictEqual(st.state, 'error')
  assert.match(st.message, /无法连接模型下载源|Could not reach the model download sources/)
  assert.match(st.message, /ModelScope/)
  assert.doesNotMatch(st.message, /^download exited/)
  assert.ok(st.message.includes('boom-ms'), 'ModelScope 的原始异常要附上')
  assert.ok(st.message.includes('LocalEntryNotFoundError: boom-hf'), 'hf 的原始异常要附上')
  const err = events.find((e) => e.phase === 'error')
  assert.strictEqual(err.message, st.message)
})

test('磁盘满时提示空间不足而不是网络', async () => {
  const dataDir = tmpDataDir()
  const events = []
  const { mm } = makeSourcedManager(dataDir, { modelscope: 'disk', hf: 'fail' }, events)
  await mm.download('asr-models')
  await waitFor(() => events.some((e) => e.phase === 'error'))
  assert.match(mm.status().find((c) => c.id === 'asr-models').message, /磁盘空间不足|Not enough disk space/)
})

test('CHECKBA_MODEL_SOURCE=hf 强制只走 hf', async (t) => {
  const prev = process.env.CHECKBA_MODEL_SOURCE
  process.env.CHECKBA_MODEL_SOURCE = 'hf'
  t.after(() => { if (prev === undefined) delete process.env.CHECKBA_MODEL_SOURCE; else process.env.CHECKBA_MODEL_SOURCE = prev })
  const dataDir = tmpDataDir()
  const { mm, calls } = makeSourcedManager(dataDir, { modelscope: 'ok', hf: 'ok' }, [])
  await mm.download('kokoro-models')
  await waitFor(() => mm.isInstalled('kokoro-models'))
  assert.deepStrictEqual(calls(), ['hf'])
})

test('CHECKBA_MODEL_SOURCE=modelscope 失败时不回落', async (t) => {
  const prev = process.env.CHECKBA_MODEL_SOURCE
  process.env.CHECKBA_MODEL_SOURCE = 'modelscope'
  t.after(() => { if (prev === undefined) delete process.env.CHECKBA_MODEL_SOURCE; else process.env.CHECKBA_MODEL_SOURCE = prev })
  const dataDir = tmpDataDir()
  const events = []
  const { mm, calls } = makeSourcedManager(dataDir, { modelscope: 'fail', hf: 'ok' }, events)
  await mm.download('kokoro-models')
  await waitFor(() => events.some((e) => e.phase === 'error'))
  assert.deepStrictEqual(calls(), ['modelscope'])
})

test('ModelScope 下载中取消：不回落 hf、状态回 absent', async () => {
  const dataDir = tmpDataDir()
  const events = []
  const { mm, calls } = makeSourcedManager(dataDir, { modelscope: 'hang', hf: 'ok' }, events)
  await mm.download('asr-models')
  await waitFor(() => calls().length === 1)
  await mm.cancel('asr-models')
  await new Promise((r) => setTimeout(r, 400))
  assert.deepStrictEqual(calls(), ['modelscope'])
  assert.strictEqual(mm.status().find((c) => c.id === 'asr-models').state, 'absent')
})

test('mineru 仍是单一来源，一次调起', async () => {
  const dataDir = tmpDataDir()
  const { mm, calls } = makeSourcedManager(dataDir, { null: 'ok', undefined: 'ok' }, [])
  await mm.download('mineru-models')
  await waitFor(() => mm.isInstalled('mineru-models'))
  assert.strictEqual(calls().length, 1)
})

test('runtime pack 未装时，模型下载当场失败并说清要先装哪个组件', async (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'mm-nopack-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const mgr = createModelManager({
    dataDir: path.join(root, '.aiworkdeck'),
    resourcesPath: path.join(root, 'res'),
    projectRoot: path.join(root, 'repo'),
    packaged: true,
    onProgress: () => {}
  })
  await assert.rejects(() => mgr.download('kokoro-models'), /kokoro-runtime/)
})

test('completion marker without model files is repairable, not installed', async (t) => {
  const root = tmpDataDir()
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const mm = makeManager(root, FAKE_DOWNLOAD_FAIL, [])
  fs.mkdirSync(mm.dirOf('asr-models'), { recursive: true })
  fs.writeFileSync(path.join(mm.dirOf('asr-models'), '.aiworkdeck-complete'), 'old timestamp')
  assert.equal(mm.isInstalled('asr-models'), false)
  assert.equal(mm.stateOf('asr-models'), 'error')
  await mm.download('asr-models')
  await mm.cancel('asr-models')
})

test('successful exit with no model files emits error instead of done', async (t) => {
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const events = []; const mm = makeManager(root, 'process.exit(0)', events)
  await mm.download('mineru-models')
  await waitFor(() => events.some((e) => e.phase === 'error'))
  assert.equal(mm.isInstalled('mineru-models'), false)
  assert.ok(!events.some((e) => e.phase === 'done'))
})

test('saved inventory detects a missing/truncated model and repairs it without manual deletion', async (t) => {
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const mm = makeManager(root, fixtureCode('asr-models'), [])
  await mm.download('asr-models'); await waitFor(() => mm.isInstalled('asr-models'))
  const model = path.join(mm.dirOf('asr-models'), 'hub/models--Systran--faster-whisper-medium/snapshots', 'a'.repeat(40), 'model.bin')
  fs.writeFileSync(model, 'truncated')
  assert.equal(mm.isInstalled('asr-models'), false)
  assert.equal(mm.status().find((c) => c.id === 'asr-models').repairRequired, true)
  await mm.download('asr-models'); await waitFor(() => mm.isInstalled('asr-models'))
  assert.equal(fs.statSync(model).size, 550)
})

test('stalled byte progress times out even if downloader keeps printing', async (t) => {
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const events = []; const mm = makeManager(root, "setInterval(() => console.log('still alive'), 5)", events)
  mm.stallMs = 100
  await mm.download('mineru-models')
  await waitFor(() => events.some((e) => e.phase === 'error'))
  assert.equal(mm.active.size, 0)
  // #3167：mineru 只有一个来源，卡住后先以优先 IPv4 的新进程重试一次，仍卡住才报错
  assert.match(events.find((e) => e.phase === 'error').message, /没有响应|stopped responding/)
  assert.equal(events.filter((e) => e.phase === 'error').length, 1)
})

test('total deadline stops an endlessly growing download', async (t) => {
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const events = []; const mm = makeManager(root,
    "const fs=require('fs'); setInterval(() => fs.appendFileSync('models/mineru/growing.incomplete', 'x'), 5)", events)
  mm.stallMs = 1000; mm.totalMs = 120
  await mm.download('mineru-models')
  await waitFor(() => events.some((e) => e.phase === 'error'))
  assert.equal(mm.active.size, 0)
  assert.equal(mm.isInstalled('mineru-models'), false)
})

test('spawn error and subsequent close produce one terminal event', async (t) => {
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const events = []; const mm = makeManager(root, '', events)
  mm.spawnSpecOverride = () => ({ cmd: path.join(root, 'does-not-exist'), args: [], cwd: root, env: process.env })
  await mm.download('mineru-models')
  await waitFor(() => events.some((e) => e.phase === 'error'))
  await new Promise((r) => setTimeout(r, 70))
  assert.equal(events.filter((e) => e.phase === 'error').length, 1)
  assert.equal(mm.active.size, 0)
})

test('cancel completes once before a new download can replace the job', async (t) => {
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const events = []; const mm = makeManager(root, FAKE_DOWNLOAD_HANG, events)
  await mm.download('mineru-models')
  await Promise.all([mm.cancel('mineru-models'), mm.cancel('mineru-models')])
  assert.equal(events.filter((e) => e.phase === 'cancelled').length, 1)
  mm.spawnSpecOverride = () => ({ cmd: process.execPath, args: ['-e', FAKE_DOWNLOAD_OK], cwd: root, env: process.env })
  await mm.download('mineru-models'); await waitFor(() => mm.isInstalled('mineru-models'))
  assert.equal(events.filter((e) => e.phase === 'done').length, 1)
})

test('ModelScope explicit repair validates cached hashes and safe paths with synthetic files', () => {
  const { execFileSync } = require('child_process')
  execFileSync(process.platform === 'win32' ? 'python' : 'python3', [path.join(__dirname, 'model-fetch.test.py')], { stdio: 'pipe' })
})

test('explicit repair can revalidate an installed model while ordinary downloads stay deduplicated', async (t) => {
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const events = []; const mm = makeManager(root, fixtureCode('asr-models'), events)
  await mm.download('asr-models'); await waitFor(() => mm.isInstalled('asr-models'))
  await assert.rejects(() => mm.download('asr-models'), /already installed/)
  await mm.download('asr-models', { repair: true }); await waitFor(() => mm.isInstalled('asr-models'))
  assert.equal(events.filter((e) => e.phase === 'done').length, 2)
})


test('complete legacy layouts migrate locally without spawning a downloader', () => {
  const { execFileSync } = require('child_process')
  for (const id of ['asr-models', 'kokoro-models', 'mineru-models']) {
    const root = tmpDataDir()
    execFileSync(process.execPath, ['-e', fixtureCode(id)], { cwd: root })
    const mm = makeManager(root, FAKE_DOWNLOAD_FAIL, [])
    const marker = path.join(mm.dirOf(id), '.aiworkdeck-complete')
    fs.writeFileSync(marker, '2026-10-21T01:02:03.000Z')
    assert.strictEqual(mm.isInstalled(id), true)
    assert.strictEqual(JSON.parse(fs.readFileSync(marker, 'utf8')).schema, 1)
    assert.strictEqual(mm.active.size, 0)
  }
})

test('legacy model directory symlink loop is rejected without recursive traversal', () => {
  const { execFileSync } = require('child_process')
  const root = tmpDataDir()
  execFileSync(process.execPath, ['-e', fixtureCode('mineru-models')], { cwd: root })
  const mm = makeManager(root, FAKE_DOWNLOAD_FAIL, [])
  const dir = mm.dirOf('mineru-models')
  fs.symlinkSync(path.join(dir, 'pipeline/models/Layout/PP-DocLayoutV2'), path.join(dir, 'pipeline/models/Layout/PP-DocLayoutV2/loop'), 'dir')
  fs.writeFileSync(path.join(dir, '.aiworkdeck-complete'), '2026-10-21T01:02:03.000Z')
  assert.strictEqual(mm.isInstalled('mineru-models'), false)
})

test('cancelling while the running service stops prevents a later downloader launch', async (t) => {
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const events = []; const mm = makeManager(root, FAKE_DOWNLOAD_HANG, events)
  let release
  const stopped = new Promise(resolve => { release = resolve })
  const pending = mm.download('asr-models', { beforeStart: () => stopped })
  await mm.cancel('asr-models')
  release()
  const result = await pending
  assert.equal(result.ok, false)
  assert.equal(events.filter(e => e.phase === 'cancelled').length, 1)
  assert.equal(mm.active.size, 0)
})

test('real IPC handlers retain cancellation ownership while services.stop is pending', async (t) => {
  const vm = require('node:vm')
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const events = []; const mm = makeManager(root, FAKE_DOWNLOAD_HANG, events)
  const source = fs.readFileSync(path.join(__dirname, '../main/main.js'), 'utf8')
  const start = source.indexOf("ipcMain.handle('checkba:model-download'")
  const end = source.indexOf("ipcMain.handle('checkba:model-remove'", start)
  const handlers = {}; let release
  const stopped = new Promise(resolve => { release = resolve })
  vm.runInNewContext(source.slice(start, end), {
    ipcMain: { handle: (name, fn) => { handlers[name] = fn } },
    modelManager: mm,
    COMPONENT_SERVICE: { 'asr-models': 'asr-service' },
    services: { stop: () => stopped },
  })
  const pending = handlers['checkba:model-download'](null, { id: 'asr-models', repair: true })
  assert.equal(mm.active.has('asr-models'), true)
  await handlers['checkba:model-cancel'](null, { id: 'asr-models' })
  release()
  assert.equal((await pending).cancelled, true)
  assert.equal(mm.active.size, 0)
  assert.equal(fs.existsSync(mm.dirOf('asr-models')), false, 'cancelled preparation leaves model cache untouched')
  assert.equal(events.filter(e => e.phase === 'cancelled').length, 1)
})

test('service-stop failure settles download ownership and remains retryable', async (t) => {
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const events = []; const mm = makeManager(root, FAKE_DOWNLOAD_HANG, events)
  const result = await mm.download('asr-models', { beforeStart: async () => { throw new Error('service busy') } })
  assert.equal(result.ok, false)
  assert.match(result.message, /service busy/)
  assert.equal(mm.active.size, 0)
  assert.equal(events.filter(e => e.phase === 'error').length, 1)
})

test('ASR accepts upstream text vocabulary and records the selected format; missing or malformed vocab stays unavailable', async (t) => {
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const mm = makeManager(root, fixtureCode('asr-models'), [])
  await mm.download('asr-models'); await waitFor(() => mm.isInstalled('asr-models'))
  const snapshot = path.join(mm.dirOf('asr-models'), 'hub/models--Systran--faster-whisper-medium/snapshots', 'a'.repeat(40))
  fs.unlinkSync(path.join(snapshot, 'vocabulary.json'))
  fs.writeFileSync(path.join(snapshot, 'vocabulary.txt'), '!\n<|endoftext|>\n<|startoftranscript|>\n')
  saveInventory('asr-models', mm.dirOf('asr-models'))
  assert.equal(mm.isInstalled('asr-models'), true)
  const marker = JSON.parse(fs.readFileSync(path.join(mm.dirOf('asr-models'), '.aiworkdeck-complete'), 'utf8'))
  assert.ok(marker.files.some(f => f.path.endsWith('/vocabulary.txt')))
  fs.writeFileSync(path.join(snapshot, 'vocabulary.json'), '{}')
  assert.equal(mm.isInstalled('asr-models'), false, 'malformed preferred JSON must not fall back silently')
  fs.writeFileSync(path.join(snapshot, 'vocabulary.json'), '["!"] trailing')
  assert.equal(mm.isInstalled('asr-models'), false, 'trailing content in preferred JSON must be rejected')
  fs.unlinkSync(path.join(snapshot, 'vocabulary.json'))
  fs.unlinkSync(path.join(snapshot, 'vocabulary.txt'))
  assert.equal(mm.isInstalled('asr-models'), false)
})

test('clean build never downloads the model of an excluded service, even with a leftover runtime (dev-board#1941)', async () => {
  const saved = process.env.AWD_BUILD_PROFILE
  process.env.AWD_BUILD_PROFILE = 'clean'
  try {
    const dataDir = tmpDataDir()
    const mgr = makeManager(dataDir, FAKE_DOWNLOAD_OK, [])
    await assert.rejects(mgr.download('kokoro-models'), /not included in this edition/)
    assert.equal(mgr.stateOf('kokoro-models'), 'absent')
    assert.equal(fs.existsSync(path.join(dataDir, 'models', 'kokoro', 'hub')), false)
  } finally {
    if (saved === undefined) delete process.env.AWD_BUILD_PROFILE; else process.env.AWD_BUILD_PROFILE = saved
  }
})

test('the finished-download marker is the file the backend looks for', () => {
  const { MARKER } = require('../main/services/model-inventory')
  assert.strictEqual(MARKER, '.aiworkdeck-complete')
  const java = fs.readFileSync(path.join(__dirname, '../../backend/src/main/java/com/checkba/service/pack/ModelPresence.java'), 'utf8')
  assert.match(java, /"\.aiworkdeck-complete"|text\("ids\.dataDirName"\) \+ "-complete"/)
})

// ── dev-board#3167：来源卡住或很慢时换下一个来源，而不是直接报超时 ──
// 假下载器按 (source, 是否优先 IPv4) 选行为；每次调起记一行 `source:ipv4Flag:pid` 到 calls.log。
// 行为：
//   hang  —— 不落任何字节；收到 SIGTERM 后再拖 400ms 才退出（Windows 上 SIGTERM 即 TerminateProcess）
//   crawl —— 每 20ms 落 100 字节（约 5 KB/s），永不结束
//   fast  —— 每 20ms 落 20 KB（约 1 MB/s），永不结束
//   ok    —— 先检查上一个下载进程是否还活着（记进 alive.log），再落完整模型并正常退出
//   slowstop —— 收到停止信号立刻退出，但一个占着它输出的孙进程在它退出后再留 500ms（各平台的停止都要等这段）
//
// Windows: Node puts every non-detached child in a job object that is killed when that child's parent exits
// (libuv uv_spawn, JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE). A grandchild meant to outlive the fake downloader must
// therefore be spawned detached there. On POSIX it stays non-detached, in the downloader's process group.
const OUTLIVE = process.platform === 'win32'
function makePlanManager(dataDir, pick, events, opts = {}) {
  const logFile = path.join(dataDir, 'calls.log')
  const pidFile = path.join(dataDir, 'last.pid')
  const aliveFile = path.join(dataDir, 'alive.log')
  // every process the fake starts (each downloader attempt and each grandchild) appends its PID here, for teardown
  const pidsFile = path.join(dataDir, 'pids.log')
  // slowstop grandchild: ignores SIGTERM, records its PID once that handler is in place (readiness marker),
  // and leaves 500 ms after its parent (argv[1]) is gone
  const slowStopGrandchild = `
    const fs = require('fs');
    process.on('SIGTERM', () => {});
    fs.appendFileSync(${JSON.stringify(pidsFile)}, process.pid + '\\n');
    fs.writeFileSync(${JSON.stringify(path.join(dataDir, 'slowstop.pid'))}, String(process.pid));
    const parent = Number(process.argv[1]);
    const poll = setInterval(() => { try { process.kill(parent, 0) } catch (e) { clearInterval(poll); setTimeout(() => process.exit(0), 500) } }, 20);
    setTimeout(() => process.exit(0), 10000);
  `
  const mm = createModelManager({
    dataDir,
    resourcesPath: null,
    packaged: false,
    onProgress: (e) => events.push(e),
    progressPollMs: 20,
    ...opts,
    spawnSpecOverride: (component, ctx, source) => ({
      cmd: process.execPath,
      args: ['-e', `
        const fs = require('fs'), path = require('path');
        const ipv4 = process.env.AWD_PREFER_IPV4 || '';
        fs.appendFileSync(${JSON.stringify(pidsFile)}, process.pid + '\\n');
        fs.appendFileSync(${JSON.stringify(logFile)}, ${JSON.stringify(String(source))} + ':' + ipv4 + ':' + process.pid + '\\n');
        const modes = ${JSON.stringify(pick)};
        const mode = modes[${JSON.stringify(String(source))} + ':' + ipv4] || modes[${JSON.stringify(String(source))}] || 'hang';
        const dir = path.join(process.cwd(), 'models', ${JSON.stringify(component.id.replace('-models', ''))});
        fs.mkdirSync(dir, { recursive: true });
        if (mode === 'ok') {
          let alive = false;
          try { process.kill(Number(fs.readFileSync(${JSON.stringify(pidFile)}, 'utf8')), 0); alive = true } catch (e) {}
          fs.appendFileSync(${JSON.stringify(aliveFile)}, String(alive) + '\\n');
          { ${fixtureCode(component.id)} }
          process.exit(0);
        }
        fs.writeFileSync(${JSON.stringify(pidFile)}, String(process.pid));
        process.on('SIGTERM', () => setTimeout(() => process.exit(0), 400));
        const file = path.join(dir, 'partial-' + process.pid + '.incomplete');
        if (mode === 'crawl') setInterval(() => fs.appendFileSync(file, Buffer.alloc(100)), 20);
        else if (mode === 'fast') setInterval(() => fs.appendFileSync(file, Buffer.alloc(20 * 1024)), 20);
        else if (mode === 'orphan') {
          // a grandchild inherits our stdout, so 'close' cannot fire while it lives; it ignores SIGTERM
          // and leaves on its own after 4 s (the test also stops it by its recorded PID).
          // The grandchild writes its own PID line once its SIGTERM handler is in place: that line is the
          // "set up, you may stop me now" marker (a SIGTERM before the handler would simply kill it).
          const gcPidFile = ${JSON.stringify(path.join(dataDir, 'grandchild.pid'))};
          require('child_process').spawn(process.execPath, ['-e',
            "process.on('SIGTERM', () => {}); require('fs').appendFileSync(" + JSON.stringify(${JSON.stringify(pidsFile)}) + ", process.pid + '\\\\n'); require('fs').appendFileSync(" + JSON.stringify(gcPidFile) + ", process.pid + '\\\\n'); setTimeout(() => process.exit(0), 4000); setInterval(() => {}, 1000)"],
            { stdio: ['ignore', 'inherit', 'inherit'], detached: ${OUTLIVE}, cwd: ${JSON.stringify(path.dirname(dataDir))} });
          process.removeAllListeners('SIGTERM');
          setInterval(() => {}, 1000);
        }
        else if (mode === 'slowstop') {
          require('child_process').spawn(process.execPath, ['-e', ${JSON.stringify(slowStopGrandchild)}, String(process.pid)],
            { stdio: ['ignore', 'inherit', 'inherit'], detached: ${OUTLIVE}, cwd: ${JSON.stringify(path.dirname(dataDir))} });
          process.removeAllListeners('SIGTERM');
          setInterval(() => {}, 1000);
        }
        else setInterval(() => {}, 1000);
      `],
      env: process.env,
      cwd: dataDir
    })
  })
  const read = (f) => { try { return fs.readFileSync(f, 'utf8').split('\n').filter(Boolean) } catch (e) { return [] } }
  const calls = () => read(logFile).map((l) => l.split(':').slice(0, 2).join(':'))
  const alive = () => read(aliveFile)
  return { mm, calls, alive }
}
// 测试规模的判慢参数：预热 100ms + 窗口 300ms，下限 50 KB/s（crawl≈5 KB/s 在下限之下，fast≈1 MB/s 在之上）
const FAST_JUDGE = { slowWarmupMs: 100, slowWindowMs: 300, minBytesPerSec: 50 * 1024 }

test('#3167 a stalled first source is stopped, waited for, and the next source is tried', async (t) => {
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const events = []
  const { mm, calls, alive } = makePlanManager(root, { modelscope: 'hang', hf: 'ok' }, events, { stallMs: 150 })
  await mm.download('kokoro-models')
  await waitFor(() => mm.isInstalled('kokoro-models'), 8000)
  assert.deepStrictEqual(calls(), ['modelscope:', 'hf:'])
  assert.deepStrictEqual(alive(), ['false'], 'the stalled downloader must have exited before the next source starts')
  assert.ok(!events.some((e) => e.phase === 'error'), 'a successful fallback reports no error')
  assert.ok(events.some((e) => e.phase === 'done'))
})

test('#3167 a crawling source (data still trickling in) is treated as too slow and the next source is tried', async (t) => {
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const events = []
  const { mm, calls, alive } = makePlanManager(root, { modelscope: 'crawl', hf: 'ok' }, events, { stallMs: 60000, ...FAST_JUDGE })
  await mm.download('asr-models')
  await waitFor(() => mm.isInstalled('asr-models'), 8000)
  assert.deepStrictEqual(calls(), ['modelscope:', 'hf:'])
  assert.deepStrictEqual(alive(), ['false'])
  assert.ok(!events.some((e) => e.phase === 'error'))
})

test('#3167 a slow-but-adequate source above the floor is kept', async (t) => {
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const events = []
  const { mm, calls } = makePlanManager(root, { modelscope: 'fast', hf: 'ok' }, events, { stallMs: 60000, ...FAST_JUDGE })
  await mm.download('kokoro-models')
  await new Promise((r) => setTimeout(r, 1200))
  assert.deepStrictEqual(calls(), ['modelscope:'], 'a source moving above the floor must not be abandoned')
  assert.equal(mm.stateOf('kokoro-models'), 'downloading')
  await mm.cancel('kokoro-models')
})

test('#3167 when every source stalls: one IPv4-first retry of the first source, then an error naming every source tried', async (t) => {
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const events = []
  const { mm, calls } = makePlanManager(root, { modelscope: 'hang', hf: 'hang' }, events, { stallMs: 150 })
  await mm.download('kokoro-models')
  await waitFor(() => events.some((e) => e.phase === 'error'), 10000)
  assert.deepStrictEqual(calls(), ['modelscope:', 'hf:', 'modelscope:1'])
  assert.equal(events.filter((e) => e.phase === 'error').length, 1)
  const msg = mm.status().find((c) => c.id === 'kokoro-models').message
  assert.match(msg, /ModelScope/)
  assert.match(msg, /HuggingFace/)
  assert.match(msg, /IPv4/)
  assert.match(msg, /没有响应|stopped responding/)
  assert.equal(mm.active.size, 0)
})

test('#3167 mineru (single source): a stall retries once on a fresh process that prefers IPv4', async (t) => {
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const events = []
  const { mm, calls, alive } = makePlanManager(root, { 'null:': 'hang', 'null:1': 'ok' }, events, { stallMs: 150 })
  await mm.download('mineru-models')
  await waitFor(() => mm.isInstalled('mineru-models'), 8000)
  assert.deepStrictEqual(calls(), ['null:', 'null:1'], 'first attempt must not prefer IPv4 (IPv6-only networks), the retry must')
  assert.deepStrictEqual(alive(), ['false'])
  assert.ok(!events.some((e) => e.phase === 'error'))
})

test('#3167 mineru: the IPv4-first retry is not given a third chance', async (t) => {
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const events = []
  const { mm, calls } = makePlanManager(root, { null: 'hang' }, events, { stallMs: 150 })
  await mm.download('mineru-models')
  await waitFor(() => events.some((e) => e.phase === 'error'), 8000)
  await new Promise((r) => setTimeout(r, 300))
  assert.deepStrictEqual(calls(), ['null:', 'null:1'])
  assert.match(mm.status().find((c) => c.id === 'mineru-models').message, /IPv4/)
})

test('#3167 cancelling while a stalled source is being stopped never starts the next source', async (t) => {
  const root = tmpDataDir(); t.after(() => rmRoot(root))
  const events = []
  const { mm, calls } = makePlanManager(root, { modelscope: 'slowstop', hf: 'ok' }, events, { stallMs: 1e9 })
  const gcFile = path.join(root, 'slowstop.pid')
  t.after(() => killRecordedAndWait(path.join(root, 'pids.log')))
  await mm.download('kokoro-models')
  await stallOnceReady(mm, gcFile)
  // The stall stops the downloader. It exits at once (on Windows SIGTERM is TerminateProcess, so it cannot delay
  // its own exit), but its grandchild keeps the output open ~500 ms longer: the stop waits for that close.
  // Cancel inside that window, i.e. after the downloader is gone and before its output has closed.
  const childPid = Number(fs.readFileSync(path.join(root, 'last.pid'), 'utf8'))
  await waitFor(() => { try { process.kill(childPid, 0); return false } catch (e) { return true } }, 5000)
  assert.ok(pidAlive(gcFile), 'the cancel must land while the stop is still waiting for the old output to close')
  await mm.cancel('kokoro-models')
  await new Promise((r) => setTimeout(r, 700))
  assert.deepStrictEqual(calls(), ['modelscope:'])
  assert.equal(events.filter((e) => e.phase === 'cancelled').length, 1)
  assert.ok(!events.some((e) => e.phase === 'error'))
  assert.equal(mm.stateOf('kokoro-models'), 'absent')
})

test('#3167 the total time limit spans all sources and the error names the sources tried', async (t) => {
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const events = []
  const { mm, calls } = makePlanManager(root, { modelscope: 'hang', hf: 'fast' }, events, { stallMs: 150, totalMs: 1500, ...FAST_JUDGE })
  await mm.download('kokoro-models')
  await waitFor(() => events.some((e) => e.phase === 'error'), 8000)
  await new Promise((r) => setTimeout(r, 300))
  assert.deepStrictEqual(calls(), ['modelscope:', 'hf:'])
  assert.equal(events.filter((e) => e.phase === 'error').length, 1)
  const msg = mm.status().find((c) => c.id === 'kokoro-models').message
  assert.match(msg, /时间上限|time limit/)
  assert.match(msg, /ModelScope/)
  assert.match(msg, /HuggingFace/)
  assert.equal(mm.active.size, 0)
})

// Tests 41/42 used to depend on scheduler timing (a 150 ms stall limit racing node start-up of the next fake,
// a fixed 1.5 s sleep, an 8 s wait). Under load avg 100+ the stall could hit the crawling final attempt, or the
// crawl could dip under the time-left threshold for one short window. Now (dev-board#3167 r4):
// - no stall at all (stallMs 1e9): the first source is left for being under the floor, so stall and crawl
//   cannot be confused;
// - the floor is 1 MB/s while `crawl` writes at most ~5 KB/s (100 B per 20 ms timer; timers do not catch up
//   after starvation), so every source is at least 200x under the floor;
// - a 1 s judging window;
// - "can finish" needs only ~29 B/s (1 MB in a 10 h limit): one 100 B write per window already clears it, and
//   a window with no writes is rate 0, which is never judged;
// - "cannot finish" needs ~51 KB/s (3 GB in 60 s), at least 10x the crawl's ceiling.
const FINAL_JUDGE = { stallMs: 1e9, slowWarmupMs: 100, slowWindowMs: 1000, minBytesPerSec: 1024 * 1024 }
const lastBytes = (events) => { const p = events.filter((e) => e.phase === 'progress'); return p.length ? p[p.length - 1].bytesDownloaded : 0 }

test('#3167 the final (IPv4-first) attempt is judged against the time left, not the floor', async (t) => {
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  // crawl: far under the 1 MB/s floor, but 1 MB in the ~10 h left is reachable → keep going on the last attempt
  const events = []
  const { mm, calls } = makePlanManager(root, { 'null:': 'crawl', 'null:1': 'crawl' }, events, { totalMs: 10 * 3600 * 1000, ...FINAL_JUDGE })
  mm.component('mineru-models').estBytes = 1024 * 1024
  t.after(() => { mm.component('mineru-models').estBytes = 3.0 * 1024 * 1024 * 1024 })
  await mm.download('mineru-models')
  await waitFor(() => calls().length === 2, 60000) // the first source is left for being under the floor
  assert.deepStrictEqual(calls(), ['null:', 'null:1'])
  // let the final attempt write well past several full judging windows with real data, then look again
  const begun = Date.now(), from = lastBytes(events)
  await waitFor(() => lastBytes(events) >= from + 8 * 1024 && Date.now() - begun >= 3 * (FINAL_JUDGE.slowWarmupMs + FINAL_JUDGE.slowWindowMs), 60000)
  assert.equal(mm.stateOf('mineru-models'), 'downloading', 'a slow last attempt that can still finish in time is not abandoned')
  assert.deepStrictEqual(calls(), ['null:', 'null:1'])
  assert.equal(events.filter((e) => e.phase === 'error').length, 0)
  await mm.cancel('mineru-models')
})

test('#3167 the final attempt is stopped early when it cannot finish before the time limit', async (t) => {
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const events = []
  const { mm, calls } = makePlanManager(root, { 'null:': 'crawl', 'null:1': 'crawl' }, events, { totalMs: 60000, ...FINAL_JUDGE })
  await mm.download('mineru-models') // estBytes 3 GB at ≤ ~5 KB/s cannot finish in 60 s
  await waitFor(() => events.some((e) => e.phase === 'error'), 50000) // stays inside the 60 s total limit
  assert.deepStrictEqual(calls(), ['null:', 'null:1'])
  const msg = mm.status().find((c) => c.id === 'mineru-models').message
  assert.match(msg, /too slow to finish in time/, 'the final attempt is stopped by the time-left check, not the floor or the total limit')
  assert.doesNotMatch(msg, /no new data|time limit and was stopped/)
  assert.equal(mm.active.size, 0)
})

test('#3167 the mineru launcher prefers IPv4 only when the retry asks for it', async (t) => {
  const { execFileSync } = require('child_process')
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const fake = path.join(root, 'fakelib', 'mineru', 'cli')
  fs.mkdirSync(fake, { recursive: true })
  fs.writeFileSync(path.join(root, 'fakelib', 'mineru', '__init__.py'), '')
  fs.writeFileSync(path.join(fake, '__init__.py'), '')
  fs.writeFileSync(path.join(fake, 'models_download.py'),
    'import socket\ndef download_models():\n    print("gai=" + socket.getaddrinfo.__name__)\n')
  const mm = makeManager(root, FAKE_DOWNLOAD_OK, [])
  const spec = mm.component('mineru-models').spawnSpec(mm.ctx, null)
  const python = process.platform === 'win32' ? 'python' : 'python3'
  const run = (extra) => execFileSync(python, spec.args, {
    cwd: root, env: { ...spec.env, PYTHONPATH: path.join(root, 'fakelib'), ...extra }, encoding: 'utf8'
  }).trim()
  assert.equal(run({}), 'gai=getaddrinfo')
  assert.equal(run({ AWD_PREFER_IPV4: '1' }), 'gai=_ipv4_first')
})

// ---- dev-board#3167 review round 2 ----

test('#3167 the next source starts only after the old process closes, even when a grandchild holding its output outlives it', async (t) => {
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const order = path.join(root, 'order.log')
  const events = []
  const mm = createModelManager({
    dataDir: root, resourcesPath: null, packaged: false,
    onProgress: (e) => events.push(e), progressPollMs: 20, stallMs: 700,
    spawnSpecOverride: (component, ctx, source) => {
      const grandchild = `
        const fs = require('fs'), path = require('path');
        const log = (s) => fs.appendFileSync(${JSON.stringify(order)}, s + '\\n');
        const dir = path.join(process.cwd(), 'models', 'kokoro');
        const leave = () => { fs.appendFileSync(path.join(dir, 'late.incomplete'), 'x'); log('grandchild-exit'); process.exit(0) };
        process.on('SIGTERM', () => setTimeout(leave, 300));
        setTimeout(leave, 2500);
        setInterval(() => {}, 1000);
      `
      const code = source === 'modelscope'
        ? `
          const fs = require('fs'), path = require('path'), { spawn } = require('child_process');
          fs.mkdirSync(path.join(process.cwd(), 'models', 'kokoro'), { recursive: true });
          spawn(process.execPath, ['-e', ${JSON.stringify(grandchild)}], { stdio: ['ignore', 'inherit', 'inherit'], detached: ${OUTLIVE} });
          fs.appendFileSync(${JSON.stringify(order)}, 'child-exit\\n');
          process.exit(0);
        `
        : `
          require('fs').appendFileSync(${JSON.stringify(order)}, 'next-source-start\\n');
          { ${fixtureCode(component.id)} }
          process.exit(0);
        `
      return { cmd: process.execPath, args: ['-e', code], env: process.env, cwd: root }
    }
  })
  await mm.download('kokoro-models')
  await waitFor(() => events.some((e) => e.phase === 'done' || e.phase === 'error'), 8000)
  const seen = fs.readFileSync(order, 'utf8').split('\n').filter(Boolean)
  // the direct child is gone long before the stall limit (700 ms); only its grandchild still holds the output
  assert.deepStrictEqual(seen, ['child-exit', 'grandchild-exit', 'next-source-start'],
    'the next source must wait for the old one to close (all of its output holders gone)')
  assert.ok(events.some((e) => e.phase === 'done'))
})

test('#3167 no data at all is left to the stall timer: no switch before it, and the reason says stalled', async (t) => {
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const events = []
  // the slow-source judge would have a full window after 400 ms; the stall limit is 1500 ms
  const { mm, calls } = makePlanManager(root, { 'null:': 'hang', 'null:1': 'hang' }, events, { stallMs: 1500, ...FAST_JUDGE })
  await mm.download('mineru-models')
  await new Promise((r) => setTimeout(r, 1000))
  assert.deepStrictEqual(calls(), ['null:'], 'a source sending nothing is not switched before the stall limit')
  await waitFor(() => events.some((e) => e.phase === 'error'), 8000)
  assert.deepStrictEqual(calls(), ['null:', 'null:1'])
  const msg = events.find((e) => e.phase === 'error').message
  assert.match(msg, /no new data for/)
  assert.doesNotMatch(msg, /too slow:|too slow to finish/)
})

function withLanguage(t, lang) {
  const appLanguage = require('../main/app-language')
  const prev = appLanguage.getAppLanguage()
  appLanguage.setAppLanguage(lang)
  t.after(() => appLanguage.setAppLanguage(prev))
}

test('#3167 stall reasons in the error are in the app language (zh and en)', async (t) => {
  for (const [lang, want, unwanted] of [['zh-CN', /秒内没有收到新数据/, /no new data|too slow|stalled/], ['en-US', /no new data for \d+ s/, /秒/]]) {
    const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
    withLanguage(t, lang)
    const events = []
    const { mm } = makePlanManager(root, { 'null:': 'hang', 'null:1': 'hang' }, events, { stallMs: 150 })
    await mm.download('mineru-models')
    await waitFor(() => events.some((e) => e.phase === 'error'), 8000)
    const msg = events.find((e) => e.phase === 'error').message
    assert.match(msg, want, `${lang}: ${msg}`)
    assert.doesNotMatch(msg, unwanted, `${lang}: ${msg}`)
  }
})

test('#3167 slow-source reasons in the error are in the app language (zh and en)', async (t) => {
  const cases = [
    ['zh-CN', [/速度过慢：最近 \d+ 秒平均 [\d.]+ KB\/s（下限 \d+ KB\/s）/, /按当前速度无法在时限内下完/], /too slow|KB\/s over/],
    ['en-US', [/too slow: [\d.]+ KB\/s over the last \d+ s \(minimum \d+ KB\/s\)/, /too slow to finish in time/], /速度|秒/]
  ]
  for (const [lang, wants, unwanted] of cases) {
    const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
    withLanguage(t, lang)
    const events = []
    const { mm } = makePlanManager(root, { 'null:': 'crawl', 'null:1': 'crawl' }, events, { stallMs: 60000, totalMs: 60000, ...FAST_JUDGE })
    await mm.download('mineru-models') // 3 GB at ~5 KB/s: first attempt too slow, IPv4 retry cannot finish in time
    await waitFor(() => events.some((e) => e.phase === 'error'), 8000)
    const msg = events.find((e) => e.phase === 'error').message
    for (const want of wants) assert.match(msg, want, `${lang}: ${msg}`)
    assert.doesNotMatch(msg, unwanted, `${lang}: ${msg}`)
  }
})

// ---- dev-board#3167 review round 3: Windows, and a process that never closes ----

// The stall limit starts out huge and drops only once the fake downloader says it is set up. Otherwise a slow
// node start under load lets the stall fire first, and SIGTERM kills the fake before it has made its grandchild
// (that is why the taskkill test once timed out in a full run, dev-board#3167 r4).
async function stallOnceReady(mm, readyFile, stallMs = 50) {
  await waitFor(() => fs.existsSync(readyFile), 8000)
  // only the current source stalls; the next one gets its normal timer back, so a slow node start is not taken for a stall
  const spawnSpec = mm.spawnSpecOverride
  mm.spawnSpecOverride = (...args) => { mm.stallMs = 1e9; mm.spawnSpecOverride = spawnSpec; return spawnSpec(...args) }
  mm.stallMs = stallMs
}
const linesOf = (file) => { try { return fs.readFileSync(file, 'utf8').split('\n').filter(Boolean) } catch (e) { return [] } }
const killRecorded = (file) => { for (const pid of linesOf(file)) { try { process.kill(Number(pid), 'SIGKILL') } catch (e) { /* already gone */ } } }
// Cleanup before the temp root is deleted: kill every recorded process and wait (bounded) until each one has exited.
// t.after hooks run in reverse order of registration, so this hook (registered after the root's rmSync) finishes
// before the rmSync starts. If a process outlives the wait, fail and name it.
// On Windows, process.kill(pid, 0) reports a process gone as soon as its exit code is set (libuv uv__kill:
// GetExitCodeProcess != STILL_ACTIVE). TerminateProcess is asynchronous, so the process may still be tearing down
// and holding its working directory open. That is why the grandchildren run outside the temp root and the root
// is removed with rmRoot (bounded retries) rather than a single rmSync.
const pidRunning = (pid) => { try { process.kill(pid, 0); return true } catch (e) { return e.code === 'EPERM' } }
async function killRecordedAndWait(...files) {
  const pids = [...new Set(files.flatMap(linesOf).map(Number).filter((pid) => pid > 0))]
  for (const pid of pids) if (pidRunning(pid)) { try { process.kill(pid, 'SIGKILL') } catch (e) { /* already gone */ } }
  try { await waitFor(() => !pids.some(pidRunning), 5000) } catch (e) {
    throw new Error(`recorded processes still running after kill: ${pids.filter(pidRunning).join(', ')}`)
  }
}
const rmRoot = (root) => fs.rmSync(root, { recursive: true, force: true, maxRetries: 10, retryDelay: 100 })

function orphanManager(t, root, events, extra = {}) {
  const taskkills = []
  const fakeExecFile = (cmd, args, options, cb) => { taskkills.push({ cmd, args, options }); if (cb) setImmediate(() => cb(new Error('stub'))) }
  const made = makePlanManager(root, { modelscope: 'orphan', hf: 'ok' }, events,
    { stallMs: 1e9, killGraceMs: 200, platform: 'win32', execFile: fakeExecFile, ...extra })
  const gcFile = path.join(root, 'grandchild.pid')
  // the stub taskkill kills nothing: every downloader and grandchild it started must be stopped here
  t.after(() => killRecordedAndWait(path.join(root, 'pids.log')))
  return { ...made, taskkills, gcFile }
}

test('#3167 on Windows, a source that will not close gets a taskkill /pid <pid> /T /F call (command only; the stub kills nothing)', async (t) => {
  const root = tmpDataDir(); t.after(() => rmRoot(root))
  const events = []
  const { mm, taskkills, gcFile } = orphanManager(t, root, events)
  await mm.download('kokoro-models')
  await stallOnceReady(mm, gcFile)
  await waitFor(() => taskkills.length > 0, 8000)
  const childPid = Number(fs.readFileSync(path.join(root, 'last.pid'), 'utf8'))
  assert.equal(taskkills[0].cmd, 'taskkill')
  assert.deepStrictEqual(taskkills[0].args, ['/pid', String(childPid), '/T', '/F'])
  assert.equal(taskkills[0].options.windowsHide, true)
  await waitFor(() => events.some((e) => e.phase === 'error'), 8000)
})

test('#3167 when the old process never closes, the wait ends at the limit, no next source starts, and the error says so (zh and en)', async (t) => {
  for (const [lang, want] of [['zh-CN', /旧的下载进程无法停止/], ['en-US', /old download process could not be stopped/]]) {
    const root = tmpDataDir(); t.after(() => rmRoot(root))
    withLanguage(t, lang)
    const events = []
    const { mm, calls, gcFile } = orphanManager(t, root, events)
    await mm.download('kokoro-models')
    await stallOnceReady(mm, gcFile)
    const begun = Date.now()
    await waitFor(() => events.some((e) => e.phase === 'error'), 3000) // well before the grandchild leaves at 4 s
    assert.ok(Date.now() - begun < 3000, 'the wait has an upper limit')
    await new Promise((r) => setTimeout(r, 300))
    assert.deepStrictEqual(calls(), ['modelscope:'], 'no second writer: the next source is not started')
    const msg = events.find((e) => e.phase === 'error').message
    assert.match(msg, want, `${lang}: ${msg}`)
    assert.equal(events.filter((e) => e.phase === 'error').length, 1)
    await assert.rejects(mm.download('kokoro-models'), want, 'a new download of the same model waits until the old process is gone')
    // once the old process finally closes, the same model can be downloaded again
    killRecorded(gcFile)
    await waitFor(() => !mm.lingering.has('kokoro-models'), 3000)
    mm.stallMs = 1e9
    await mm.download('kokoro-models')
    await waitFor(() => calls().length === 2, 8000)
    assert.deepStrictEqual(calls(), ['modelscope:', 'modelscope:'])
    await waitFor(() => linesOf(gcFile).length >= 2, 8000)
    killRecorded(gcFile)
    await mm.cancel('kokoro-models')
  }
})

// ---- dev-board#3167 review round 4: a grandchild without our stdio, and quitting the app ----

test('#3167 POSIX: a grandchild that does not share our output is stopped before the next source starts', { skip: process.platform === 'win32' && 'POSIX process groups' }, async (t) => {
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const order = path.join(root, 'order.log')
  const gcFile = path.join(root, 'grandchild.pid')
  t.after(() => killRecordedAndWait(gcFile))
  const events = []
  const mm = createModelManager({
    dataDir: root, resourcesPath: null, packaged: false,
    onProgress: (e) => events.push(e), progressPollMs: 20, stallMs: 1e9, killGraceMs: 200,
    spawnSpecOverride: (component, ctx, source) => {
      // the grandchild records its PID only after its SIGTERM handler is in place (that is the readiness marker)
      const grandchild = `process.on('SIGTERM', () => {}); require('fs').appendFileSync(process.argv[1], process.pid + '\\n'); setTimeout(() => process.exit(0), 5000); setInterval(() => {}, 1000)`
      const code = source === 'modelscope'
        ? `
          const fs = require('fs'), path = require('path'), { spawn } = require('child_process');
          fs.mkdirSync(path.join(process.cwd(), 'models', 'kokoro'), { recursive: true });
          spawn(process.execPath, ['-e', ${JSON.stringify(grandchild)}, ${JSON.stringify(gcFile)}], { stdio: 'ignore' });
          setInterval(() => {}, 1000);
        `
        : `
          const fs = require('fs');
          let alive = false;
          try { process.kill(Number(fs.readFileSync(${JSON.stringify(gcFile)}, 'utf8')), 0); alive = true } catch (e) {}
          fs.appendFileSync(${JSON.stringify(order)}, 'next-source-start;grandchild-alive=' + alive + '\\n');
          { ${fixtureCode(component.id)} }
          process.exit(0);
        `
      return { cmd: process.execPath, args: ['-e', code], env: process.env, cwd: root }
    }
  })
  await mm.download('kokoro-models')
  await stallOnceReady(mm, gcFile)
  await waitFor(() => events.some((e) => e.phase === 'done' || e.phase === 'error'), 8000)
  assert.deepStrictEqual(linesOf(order), ['next-source-start;grandchild-alive=false'], JSON.stringify(events.filter((e) => e.phase !== 'downloading')))
  assert.ok(events.some((e) => e.phase === 'done'))
})

test('#3167 quitting the app kills a downloader that ignores SIGTERM at once, so a download after restart never runs beside it', { skip: process.platform === 'win32' && 'POSIX signals; Windows quit uses taskkill' }, async (t) => {
  const { spawn } = require('child_process')
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const order = path.join(root, 'order.log')
  const oldPidFile = path.join(root, 'old.pid')
  t.after(() => killRecordedAndWait(oldPidFile))
  const managerPath = path.resolve(__dirname, '../main/services/model-manager.js')
  const downloader = `
    const fs = require('fs'), path = require('path');
    fs.mkdirSync(path.join(process.cwd(), 'models', 'kokoro'), { recursive: true });
    process.on('SIGTERM', () => {});
    fs.writeFileSync(${JSON.stringify(oldPidFile)}, String(process.pid));
    setTimeout(() => process.exit(0), 5000);
    setInterval(() => {}, 1000);
  `
  const app = `
    const fs = require('fs');
    const { createModelManager } = require(${JSON.stringify(managerPath)});
    const mm = createModelManager({
      dataDir: ${JSON.stringify(root)}, resourcesPath: null, packaged: false, progressPollMs: 20, stallMs: 1e9,
      spawnSpecOverride: () => ({ cmd: process.execPath, args: ['-e', ${JSON.stringify(downloader)}], env: process.env, cwd: ${JSON.stringify(root)} })
    });
    (async () => {
      await mm.download('kokoro-models');
      while (!fs.existsSync(${JSON.stringify(oldPidFile)})) await new Promise((r) => setTimeout(r, 20));
      mm.killAllActive();
      process.exit(0); // the app quits right away; it does not wait for the grace period
    })();
  `
  const quit = spawn(process.execPath, ['-e', app], { stdio: 'ignore' })
  await new Promise((resolve, reject) => { quit.on('error', reject); quit.on('exit', resolve) })
  const events = []
  const mm = createModelManager({
    dataDir: root, resourcesPath: null, packaged: false, onProgress: (e) => events.push(e), progressPollMs: 20,
    spawnSpecOverride: () => ({
      cmd: process.execPath,
      args: ['-e', `
        const fs = require('fs');
        let alive = false;
        try { process.kill(Number(fs.readFileSync(${JSON.stringify(oldPidFile)}, 'utf8')), 0); alive = true } catch (e) {}
        fs.appendFileSync(${JSON.stringify(order)}, 'new-source-start;old-alive=' + alive + '\\n');
        process.exit(3);
      `],
      env: process.env,
      cwd: root
    })
  })
  await mm.download('kokoro-models')
  await waitFor(() => events.some((e) => e.phase === 'error'), 8000)
  assert.equal(linesOf(order)[0], 'new-source-start;old-alive=false')
})

// ---- dev-board#3167 review round 5: the downloader exits on its own while a grandchild without our output lives ----

// The first source starts a grandchild with stdio 'ignore' that ignores SIGTERM, waits until that grandchild is set
// up (it records its PID after installing the handler), then exits with `exitCode` by itself. Nothing is stalled.
function naturalCloseManager(t, root, exitCode, events, onEvent) {
  const order = path.join(root, 'order.log')
  const gcFile = path.join(root, 'grandchild.pid')
  t.after(() => killRecordedAndWait(gcFile))
  const grandchild = `process.on('SIGTERM', () => {}); require('fs').appendFileSync(process.argv[1], process.pid + '\\n'); setTimeout(() => process.exit(0), 5000); setInterval(() => {}, 1000)`
  const mm = createModelManager({
    dataDir: root, resourcesPath: null, packaged: false,
    onProgress: (e) => { events.push(e); if (onEvent) onEvent(e) }, progressPollMs: 20, stallMs: 1e9, killGraceMs: 200,
    spawnSpecOverride: (component, ctx, source) => {
      const code = source === 'modelscope'
        ? `
          const fs = require('fs'), path = require('path'), { spawn } = require('child_process');
          fs.mkdirSync(path.join(process.cwd(), 'models', 'kokoro'), { recursive: true });
          spawn(process.execPath, ['-e', ${JSON.stringify(grandchild)}, ${JSON.stringify(gcFile)}], { stdio: 'ignore' });
          const ready = setInterval(() => {
            if (!fs.existsSync(${JSON.stringify(gcFile)})) return
            clearInterval(ready);
            ${exitCode === 0 ? `{ ${fixtureCode(component.id)} }` : ''}
            process.exit(${exitCode});
          }, 20);
        `
        : `
          const fs = require('fs');
          let alive = false;
          try { process.kill(Number(fs.readFileSync(${JSON.stringify(gcFile)}, 'utf8')), 0); alive = true } catch (e) {}
          fs.appendFileSync(${JSON.stringify(order)}, 'next-source-start;grandchild-alive=' + alive + '\\n');
          { ${fixtureCode(component.id)} }
          process.exit(0);
        `
      return { cmd: process.execPath, args: ['-e', code], env: process.env, cwd: root }
    }
  })
  return { mm, order, gcFile }
}
const pidAlive = (file) => { try { process.kill(Number(linesOf(file)[0]), 0); return true } catch (e) { return false } }

test('#3167 POSIX: a source that exits 1 while its ignored-stdio grandchild lives does not start the next source until the grandchild is gone', { skip: process.platform === 'win32' && 'POSIX process groups' }, async (t) => {
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const events = []
  const { mm, order } = naturalCloseManager(t, root, 1, events)
  await mm.download('kokoro-models')
  await waitFor(() => events.some((e) => e.phase === 'done' || e.phase === 'error'), 20000)
  assert.deepStrictEqual(linesOf(order), ['next-source-start;grandchild-alive=false'])
  assert.ok(events.some((e) => e.phase === 'done'))
})

test('#3167 POSIX: a source that exits 0 while its ignored-stdio grandchild lives is not reported done until the grandchild is gone', { skip: process.platform === 'win32' && 'POSIX process groups' }, async (t) => {
  const root = tmpDataDir(); t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const events = []
  let aliveAtDone = null
  const gcFile = path.join(root, 'grandchild.pid')
  const { mm, order } = naturalCloseManager(t, root, 0, events, (e) => { if (e.phase === 'done') aliveAtDone = pidAlive(gcFile) })
  await mm.download('kokoro-models')
  await waitFor(() => events.some((e) => e.phase === 'done' || e.phase === 'error'), 20000)
  assert.ok(events.some((e) => e.phase === 'done'), JSON.stringify(events.filter((e) => e.phase !== 'progress')))
  assert.equal(aliveAtDone, false, 'the grandchild was still alive when the download was reported done')
  assert.deepStrictEqual(linesOf(order), [], 'no second source on success')
  assert.ok(mm.isInstalled('kokoro-models'))
})
