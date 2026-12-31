// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const path = require('path')
const fs = require('fs')
const { spawn, execFile: defaultExecFile } = require('child_process')

/**
 * ModelManager：本地大模型组件的状态机（absent | downloading | installed | error）。
 * 不自研下载器——spawn MinerU 官方 CLI（ModelScope/HF SDK 原生断点续传与校验），
 * 只负责：进程管理、stdout 进度解析（节流）、完成标记、删除与查询。
 *
 * createModelManager({ dataDir, resourcesPath, packaged, onProgress, spawnSpecOverride? })
 *   - onProgress({ id, phase: 'progress'|'done'|'error', percent?, message? })
 *   - spawnSpecOverride(component, ctx) → {cmd,args,env,cwd}：测试注入用
 */

const { MARKER, checkInventory, saveInventory } = require('./model-inventory')
const { isServiceExcluded } = require('./build-profile')
const { brand } = require('../brand')
const DOWNLOAD_STALL_MS = 3 * 60 * 1000
const DOWNLOAD_TOTAL_MS = 2 * 60 * 60 * 1000
const PROGRESS_POLL_MS = 1000
// 判慢（dev-board#3167，数值与后端 pack 下载 dev-board#2082 一致）：每次尝试先预热 15 秒，之后看最近 60 秒
// 新落盘的字节；还有下一次尝试可换时，低于 150 KB/s 就停掉换下一个。最后一次尝试不看下限，只看按当前速度
// 能否在总时限内下完（慢不等于坏，最后一个来源不因慢放弃，除非时限内注定下不完）。
const SLOW_WARMUP_MS = 15 * 1000
const SLOW_WINDOW_MS = 60 * 1000
const MIN_BYTES_PER_SEC = 150 * 1024
const KILL_GRACE_MS = 3000

// 停掉一个下载进程并等它真的结束（close：进程已退出且它的 stdout/stderr 已关闭）。只看 exit 不够：
// 直接子进程退出后，继承了它输出管道的孙进程仍可能在写模型目录（dev-board#3167 复核）。
// close 的监听在 spawn 时就挂上（trackClose），停的时候已经 close 过也能知道；每个进程只停一次，
// 卡住换源与取消同时到达时共用同一个等待，不重复发信号。
// 第一步：POSIX 上下载进程以独立进程组启动，SIGTERM 发给整个进程组（连同孙进程）；Windows 上 child.kill()。
// graceMs（3 秒）后仍未 close：POSIX 对进程组 SIGKILL，Windows 用 `taskkill /pid <pid> /T /F` 结束整棵进程树。
// 再等 2×graceMs 仍未 close 就不等了，结果为 false：调用方不得再起下一个来源（同一目录不能有两个写进程），
// 而是以「旧的下载进程无法停止」结束这次下载。
const closeState = new WeakMap()
const stopping = new WeakMap()
function trackClose(child) {
  if (!closeState.has(child)) {
    const state = { closed: false }
    state.promise = new Promise((resolve) => child.once('close', () => { state.closed = true; resolve() }))
    closeState.set(child, state)
  }
  return closeState.get(child)
}
function signalDownload(child, signal, platform) {
  if (platform !== 'win32' && child.pid) {
    try { process.kill(-child.pid, signal); return } catch (e) { /* no group: fall back to the child itself */ }
  }
  if (child.exitCode === null && child.signalCode === null) {
    try { child.kill(signal) } catch (e) { /* already gone */ }
  }
}
// 强杀整棵下载进程树：POSIX 发 SIGKILL 给整个进程组；Windows 用 taskkill /T /F（错误忽略）。同步发出，不等结果。
function forceKill(child, { platform = process.platform, execFile = defaultExecFile } = {}) {
  if (!child || !child.pid) return
  if (platform !== 'win32') return signalDownload(child, 'SIGKILL', platform)
  try {
    execFile('taskkill', ['/pid', String(child.pid), '/T', '/F'], { windowsHide: true }, () => { /* errors ignored */ })
  } catch (e) { /* errors ignored */ }
}
// POSIX：下载进程组里是否还有进程（不共享 stdout 的孙进程不会拖住 'close'，只能这样查）。ESRCH = 已全部退出。
function groupAlive(child, platform) {
  if (platform === 'win32' || !child.pid) return false
  try { process.kill(-child.pid, 0); return true } catch (e) { return e.code === 'EPERM' }
}
const GROUP_POLL_MS = 50
// 'close' 之后（POSIX 上还要等整个进程组退出）才算真的没了
function whenGone(child, platform) {
  return trackClose(child).promise.then(() => new Promise((resolve) => {
    if (!groupAlive(child, platform)) return resolve()
    const poll = setInterval(() => { if (!groupAlive(child, platform)) { clearInterval(poll); resolve() } }, GROUP_POLL_MS)
    if (poll.unref) poll.unref() // 停不掉的进程组可能一直在：轮询不拖住主进程退出
  }))
}
// 返回 Promise<boolean>：true = 已 close（POSIX 上整个进程组也已退出）；false = 到上限仍未退出。
// Windows 只能等 'close'：taskkill /T 之后若孙进程不共享输出、直接父进程又已退出，无法再确认它是否还在（已知限制）。
function killAndWait(child, { graceMs = KILL_GRACE_MS, platform = process.platform, execFile = defaultExecFile } = {}) {
  if (!child) return Promise.resolve(true)
  if (stopping.has(child)) return stopping.get(child)
  const state = trackClose(child)
  const done = new Promise((resolve) => {
    let finished = false, poll = null
    const end = (ok) => {
      if (finished) return
      finished = true
      clearTimeout(force); clearTimeout(giveUp); clearInterval(poll)
      resolve(ok)
    }
    const afterClose = () => {
      if (!groupAlive(child, platform)) return end(true)
      // 'close' 只说明直接子进程没了；组里还有进程时继续走 SIGKILL 这一步，并轮询到 ESRCH
      poll = setInterval(() => { if (!groupAlive(child, platform)) end(true) }, GROUP_POLL_MS)
    }
    if (!state.closed) signalDownload(child, 'SIGTERM', platform)
    else if (groupAlive(child, platform)) signalDownload(child, 'SIGTERM', platform)
    const force = setTimeout(() => {
      if (state.closed && !groupAlive(child, platform)) return
      forceKill(child, { platform, execFile })
    }, graceMs)
    const giveUp = setTimeout(() => end(false), graceMs * 3)
    state.promise.then(afterClose)
  })
  stopping.set(child, done)
  return done
}

// 目标目录累计字节数（含子目录）：整体进度 = 已落盘字节 / estBytes。
// 下载器的 stdout 百分比是"当前单个文件"的 tqdm（MinerU 十几个模型文件会
// 反复 0→100%，真机反馈以为下载重跑了），不能当整体进度用。
function dirSize(root) {
  let total = 0
  const stack = [root]
  while (stack.length) {
    const cur = stack.pop()
    let entries
    try { entries = fs.readdirSync(cur, { withFileTypes: true }) } catch (e) { continue }
    for (const en of entries) {
      const fp = path.join(cur, en.name)
      if (en.isDirectory()) stack.push(fp)
      else if (en.isFile()) { try { total += fs.statSync(fp).size } catch (e) { /* 下载器可能正在改名/删除 */ } }
    }
  }
  return total
}

const { libDirFor, PACK_ID_BY_SERVICE } = require('./pysvc-runtime')
const { t } = require('../app-language')

function pyBin(resourcesPath) {
  return process.platform === 'win32'
    ? path.join(resourcesPath || '', 'python', 'python.exe')
    : path.join(resourcesPath || '', 'python', 'bin', 'python3.11')
}

// ModelScope 下载脚本随 main/** 打进 app.asar（package.json build.files），Python 读不了 asar；
// Electron 的 fs 能读，所以每次下载前把它拷到数据目录再交给打包 Python。
const FETCH_SCRIPT = path.join(__dirname, 'model-fetch.py')

function stagedFetchScript(ctx) {
  const dst = path.join(ctx.dataDir, 'models', '.model-fetch.py')
  const src = fs.readFileSync(FETCH_SCRIPT, 'utf8')
  let cur = null
  try { cur = fs.readFileSync(dst, 'utf8') } catch (e) { /* 首次 */ }
  if (cur !== src) {
    fs.mkdirSync(path.dirname(dst), { recursive: true })
    fs.writeFileSync(dst, src)
  }
  return dst
}

// kokoro / asr 的模型下载源（dev-board#583），按顺序尝试：
//   modelscope —— model-fetch.py 从 ModelScope 同名仓直下，落成标准 HF 缓存布局；
//   hf         —— model-fetch.py 校验 HF 元数据，huggingface_hub 逐文件下载走 hf-mirror.com。
// 为什么 ModelScope 在前：hf-mirror 只代理元数据，大文件 302 到 HF 官方 CDN
// （cas-bridge.xethub.hf.co），国内无代理网络连不上，报 LocalEntryNotFoundError。
// hf 留作回落给海外用户（ModelScope 在海外可能慢或不通）。
// CHECKBA_MODEL_SOURCE=modelscope|hf 强制单一来源（测试/排障用）。
const HF_SOURCES = ['modelscope', 'hf']
const SOURCE_LABELS = {
  modelscope: { zh: 'ModelScope', en: 'ModelScope' },
  hf: { zh: 'HuggingFace 镜像', en: 'HuggingFace mirror' }
}

function hfRepoSpec(ctx, service, repo, source) {
  const dir = path.join(ctx.dataDir, 'models', service.replace(/-service$/, ''))
  // 包内 Python 不写 .pyc：往已签名 .app 里落 __pycache__ 会破坏签名封印（问题 91）
  const base = { ...process.env, AWD_USER_AGENT: `${brand.name.ascii}-model-fetch`, PYTHONDONTWRITEBYTECODE: '1', PYTHONPATH: libDirFor(ctx, service), HF_HOME: dir }
  if (source === 'modelscope') {
    return {
      cmd: pyBin(ctx.resourcesPath),
      args: [stagedFetchScript(ctx), '--repo', repo, '--hf-home', dir],
      env: base,
      cwd: dir
    }
  }
  return {
    cmd: pyBin(ctx.resourcesPath),
    args: [stagedFetchScript(ctx), '--source', 'hf', '--repo', repo, '--hf-home', dir],
    env: {
      ...base,
      HF_ENDPOINT: process.env.CHECKBA_HF_ENDPOINT || 'https://hf-mirror.com',
      // 打包内带 hf_xet：Xet 路径绕过 HF_ENDPOINT 直连 HF 官方 CAS
      // (cas-server.xethub.hf.co)，镜像签发的凭证在那边必 401——大陆用户
      // 无梯子即挂。禁用 xet 走镜像的普通 HTTP 下载（真机 401 实证）。
      HF_HUB_DISABLE_XET: '1'
    },
    cwd: dir
  }
}

// 一次尝试给用户看的来源名。mineru 没有 sources（source 为 null），它的官方 CLI 走的也是 ModelScope。
function attemptLabel(a) {
  const base = t(SOURCE_LABELS[a.source || 'modelscope'])
  return a.preferIpv4 ? t({ zh: `${base}（优先 IPv4 重试）`, en: `${base} (IPv4-first retry)` }) : base
}

function triedLabels(attempts) {
  return attempts.map(attemptLabel).join(' / ')
}

// 所有源都失败后给用户看的话：先说原因和该怎么办，再附各源的原始异常便于排障。
// 前端会再套一层「下载失败：{msg}」（components.stateFailed），所以这里不重复「下载失败」。
const STILL_RUNNING = () => t({
  zh: '旧的下载进程无法停止，仍在运行。请重启应用后再下载。',
  en: 'The old download process could not be stopped and is still running. Restart the app before downloading again.'
})

// 卡住/太慢的原因（数值在 download() 里量好），按界面语言渲染
function reasonText(r) {
  if (r.kind === 'unstoppable') {
    // leftover：下载进程自己退出了，但它启动的进程（同一进程组）停不掉
    if (r.leftover) {
      const what = r.cause ? reasonText(r.cause) : (r.detail || t({ zh: '下载进程已结束', en: 'the download process finished' }))
      return `${what}${t({ zh: '；下载进程退出后，它启动的进程停止后仍未退出', en: '; processes it started did not exit after they were stopped' })}`
    }
    return `${reasonText(r.cause)}${t({ zh: '；停止后下载进程仍未退出', en: '; the download process did not exit after it was stopped' })}`
  }
  if (r.kind === 'stalled') return t({ zh: `${r.seconds} 秒内没有收到新数据`, en: `no new data for ${r.seconds} s` })
  if (r.kind === 'slow') {
    return t({
      zh: `速度过慢：最近 ${r.windowS} 秒平均 ${r.kbs} KB/s（下限 ${r.minKbs} KB/s）`,
      en: `too slow: ${r.kbs} KB/s over the last ${r.windowS} s (minimum ${r.minKbs} KB/s)`
    })
  }
  return t({
    zh: `速度过慢，按当前速度无法在时限内下完：${r.kbs} KB/s，约剩 ${r.mb} MB，剩余时间约 ${r.min} 分钟`,
    en: `too slow to finish in time: ${r.kbs} KB/s, about ${r.mb} MB left, ${r.min} min left`
  })
}

function humanDownloadError(attempts) {
  const disk = attempts.some((a) => /error\[disk\]|No space left|Errno 28|ENOSPC/i.test(a.detail))
  const labels = triedLabels(attempts)
  const slow = attempts.every((a) => a.slow)
  const runtime = attempts.some((a) => /ModuleNotFoundError|ImportError|DLL load failed|WinError 193/i.test(a.detail))
  const checksum = attempts.some((a) => /error\[checksum\]|ChecksumError/i.test(a.detail))
  const permission = attempts.some((a) => /PermissionError|EACCES|Errno 13/i.test(a.detail))
  const unstoppable = attempts.some((a) => a.reason && a.reason.kind === 'unstoppable')
  const head = unstoppable
    ? t({
      zh: `旧的下载进程无法停止。为避免两个进程同时写入模型目录，没有再换其他下载源（已试：${labels}）。请重启应用后重试。`,
      en: `The old download process could not be stopped. To keep two processes from writing the model folder at once, no other source was tried (tried: ${labels}). Restart the app and try again.`
    })
    : runtime
    ? t({ zh: '模型下载组件无法加载，请修复对应的运行时组件后重试。', en: 'The model downloader could not load. Repair its runtime component and retry.' })
    : checksum
      ? t({ zh: '模型下载内容校验失败，请重新下载。', en: 'Model download integrity verification failed. Please retry.' })
      : permission
        ? t({ zh: '无法写入模型目录，请检查文件访问权限后重试。', en: 'Cannot write to the model directory. Check file permissions and retry.' })
        : disk
    ? t({ zh: '磁盘空间不足，请清理出空间后重试。', en: 'Not enough disk space. Free up some space and try again.' })
    : slow
    ? t({
      zh: `模型下载源速度过慢或没有响应（已试：${labels}），已停止下载。请检查网络后重试。`,
      en: `The model download sources were too slow or stopped responding (tried: ${labels}). Download stopped; check your network and try again.`
    })
    : t({
      zh: `无法连接模型下载源（${labels}），请检查网络后重试。`,
      en: `Could not reach the model download sources (${labels}). Check your network and try again.`
    })
  const details = attempts.map((a) => `${a.source || 'modelscope'}${a.preferIpv4 ? '+ipv4' : ''}: ${(a.reason ? reasonText(a.reason) : a.detail).slice(0, 220)}`).join('; ')
  return `${head}${t({ zh: '原始错误：', en: ' Details: ' })}${details}`
}

const MINERU_LAUNCH = [
  'import os, runpy',
  "if os.environ.get('AWD_PREFER_IPV4') == '1': runpy.run_path(os.environ['AWD_MODEL_FETCH'])['prefer_ipv4_if_requested']()",
  'from mineru.cli.models_download import download_models; download_models()'
].join('\n')

// 组件注册表：MinerU pipeline 模型 + Kokoro 语音模型 + 本地转写模型
//
// name 写成 { zh, en } 对，由 status() 用 app-language 的 t() 取值——**必须在 status() 里取，
// 不能在这张表上取**：模块加载发生在渲染层把语言同步过来之前，那样会把语言冻死在首启猜测上。
// 这个 name 一路出现在 admin「组件管理」列表、下载/删除确认文案里，英文界面下不能是中文。
//
// sizeHint 只写数值与单位、**不带任何语言**（不要写「约」）：它会被塞进
// admin 的下载/删除确认文案与语音面板的按钮里，那些串是双语的，
// 「约」写在这里就会原样出现在英文界面上。修饰词归各处的 i18n 串。
const COMPONENTS = [
  {
    id: 'mineru-models',
    // 下载器本身跑在该服务的 venv 里（modelscope / huggingface_hub 都在 lib/ 下），
    // 所以下模型之前必须先装它的 runtime pack（download() 的守卫查这一项）
    runtimeService: 'mineru-service',
    name: { zh: '扫描件 OCR 模型（MinerU）', en: 'Scanned-document OCR Model (MinerU)' },
    sizeHint: '3 GB',
    estBytes: 3.0 * 1024 * 1024 * 1024, // 整体进度分母（估计值，进度封顶 99% 直到进程成功退出）
    // 模型根目录（相对 dataDir）
    dir: (ctx) => path.join(ctx.dataDir, 'models', 'mineru'),
    // 官方下载 CLI（前置校证 P1/P2，见 phase2 计划）
    spawnSpec: (ctx) => {
      const dir = path.join(ctx.dataDir, 'models', 'mineru')
      return {
        cmd: pyBin(ctx.resourcesPath),
        args: [
          // 卡住后的那次重试（AWD_PREFER_IPV4=1）借 model-fetch.py 的同一实现把 IPv4 地址排前（dev-board#3167）
          '-c', MINERU_LAUNCH,
          '-s', 'modelscope', '-m', 'pipeline'
        ],
        env: {
          ...process.env,
          AWD_MODEL_FETCH: stagedFetchScript(ctx),
          PYTHONDONTWRITEBYTECODE: '1',
          PYTHONPATH: libDirFor(ctx, 'mineru-service'),
          MINERU_MODEL_SOURCE: 'modelscope',
          MODELSCOPE_CACHE: dir,
          HF_HOME: path.join(dir, 'hf'),
          MINERU_TOOLS_CONFIG_JSON: path.join(dir, 'mineru.json')
        },
        cwd: dir
      }
    }
  },
  {
    id: 'kokoro-models',
    runtimeService: 'kokoro-service',
    name: { zh: '语音合成模型（Kokoro）', en: 'Speech Synthesis Model (Kokoro)' },
    // 全仓实测约 376MB（含 100 个音色文件与 samples）；写小了进度会在 80% 处提前封顶 99%
    sizeHint: '380 MB',
    estBytes: 380 * 1024 * 1024,
    dir: (ctx) => path.join(ctx.dataDir, 'models', 'kokoro'),
    // 先 ModelScope 再 hf-mirror（见 HF_SOURCES）；两条路都落标准 HF 缓存，运行侧 HF_HOME 与此一致
    sources: HF_SOURCES,
    spawnSpec: (ctx, source) => hfRepoSpec(ctx, 'kokoro-service', 'hexgrad/Kokoro-82M-v1.1-zh', source)
  },
  {
    id: 'asr-models',
    runtimeService: 'asr-service',
    name: { zh: '本地转写模型（Whisper medium）', en: 'On-device Transcription Model (Whisper medium)' },
    sizeHint: '1.5 GB',
    estBytes: 1.5 * 1024 * 1024 * 1024,
    dir: (ctx) => path.join(ctx.dataDir, 'models', 'asr'),
    // 与 kokoro 同样先 ModelScope 再 hf-mirror；运行侧 HF_HOME 与此一致。
    // 模型不进安装包：1.5GB 会让安装包体积翻几倍，而只有开了「录音不出本机」的用户才需要它。
    sources: HF_SOURCES,
    spawnSpec: (ctx, source) => hfRepoSpec(ctx, 'asr-service', 'Systran/faster-whisper-medium', source)
  }
]

// 本次下载要依次尝试的来源；没有 sources 的组件（mineru）只有一次、source 为 null
function sourcesFor(c) {
  if (!c.sources) return [null]
  const forced = process.env.CHECKBA_MODEL_SOURCE
  return forced && c.sources.includes(forced) ? [forced] : c.sources
}

class ModelManager {
  constructor(opts) {
    this.ctx = {
      dataDir: opts.dataDir,
      awdHome: opts.awdHome || null,
      resourcesPath: opts.resourcesPath,
      projectRoot: opts.projectRoot || null,
      packaged: !!opts.packaged
    }
    this.onProgress = opts.onProgress || (() => {})
    this.spawnSpecOverride = opts.spawnSpecOverride || null
    this.progressPollMs = opts.progressPollMs || PROGRESS_POLL_MS
    this.stallMs = opts.stallMs ?? DOWNLOAD_STALL_MS
    this.totalMs = opts.totalMs ?? DOWNLOAD_TOTAL_MS
    this.slowWarmupMs = opts.slowWarmupMs ?? SLOW_WARMUP_MS
    this.slowWindowMs = opts.slowWindowMs ?? SLOW_WINDOW_MS
    this.minBytesPerSec = opts.minBytesPerSec ?? MIN_BYTES_PER_SEC
    this.killOpts = {
      graceMs: opts.killGraceMs ?? KILL_GRACE_MS,
      platform: opts.platform || process.platform,
      execFile: opts.execFile || defaultExecFile
    }
    this.lingering = new Map() // id -> 停不掉的旧下载进程；它 close 之前不许再下载同一个模型
    this.active = new Map() // id -> download job (including cancellation/termination)
    this.errors = new Map() // id -> last error message
  }

  component(id) {
    const c = COMPONENTS.find((x) => x.id === id)
    if (!c) throw new Error(`unknown component: ${id}`)
    return c
  }

  dirOf(id) {
    return this.component(id).dir(this.ctx)
  }

  isInstalled(id) {
    return checkInventory(id, this.dirOf(id)).installed
  }

  stateOf(id) {
    if (this.active.has(id)) return 'downloading'
    if (this.isInstalled(id)) return 'installed'
    if (this.errors.has(id) || checkInventory(id, this.dirOf(id)).invalid) return 'error'
    return 'absent'
  }

  status() {
    return COMPONENTS.map((c) => ({
      id: c.id,
      // 每次调用都重新取语言：切语言不重启主进程，缓存下来会一直报旧语言的名字
      name: t(c.name),
      sizeHint: c.sizeHint,
      state: this.stateOf(c.id),
      repairRequired: checkInventory(c.id, this.dirOf(c.id)).invalid,
      validation: 'structure-and-size',
      message: this.errors.get(c.id) || (checkInventory(c.id, this.dirOf(c.id)).invalid
        ? t({ zh: '模型需要校验，请选择校验并修复；可复用的下载文件会保留。', en: 'Model verification is needed. Verify and repair to reuse valid cached downloads.' }) : null)
    }))
  }

  async download(id, { repair = false, beforeStart } = {}) {
    const c = this.component(id)
    // 洁净版（dev-board#1941）：被拿掉的服务的模型一律不下载，哪怕数据目录里残留着标准版装过的运行时。
    if (c.runtimeService && isServiceExcluded(c.runtimeService)) {
      throw new Error(`${id} is not included in this edition`)
    }
    // 模型下载器本身就跑在这个服务的 venv 里（modelscope / huggingface_hub 都在 lib/ 下）：
    // 运行时 pack 没装的话，spawn 出去只会 ModuleNotFoundError，用户看到的是一句看不懂的
    // 报错而不是「先装组件」。这里当场说清楚（面板据此先装 pack 再下模型）。
    if (this.ctx.packaged && c.runtimeService && !libDirFor(this.ctx, c.runtimeService)) {
      throw new Error(`${PACK_ID_BY_SERVICE[c.runtimeService]} 未安装：模型下载要用该组件的 Python 运行时`)
    }
    if (this.active.has(id)) throw new Error(`${id} already downloading`)
    if (this.lingering.has(id)) throw new Error(STILL_RUNNING())
    if (!repair && this.isInstalled(id)) throw new Error(`${id} already installed`)
    this.errors.delete(id)

    const dir = this.dirOf(id)
    // 尝试计划：每个来源一次；任一次因卡住/太慢被停掉后，计划末尾补一次「第一个卡住的来源、新进程、优先 IPv4」
    // 的重试（只补一次）。mineru 只有一个来源，等于「卡住就换个新连接重试一次」。
    const plan = sourcesFor(c).map((source) => ({ source, preferIpv4: false }))
    let ipv4RetryAdded = false
    const attempts = [] // 失败过的尝试：{ source, preferIpv4, detail, raw, slow }

    // A job owns all attempts and timers. Old child events cannot finish a newer retry.
    const job = { child: null, stopped: false, finish: null, stop: null }
    this.active.set(id, job)
    let lastLine = ''
    let lastSize = dirSize(dir)
    let lastChange = Date.now()
    const started = Date.now()
    let current = null // 当前尝试：{ idx, started, gained, samples, abandoned }
    const finish = (phase, message) => {
      if (job.stopped) return
      job.stopped = true
      clearInterval(poller)
      if (this.active.get(id) === job) this.active.delete(id)
      if (phase === 'error') this.errors.set(id, message)
      this.onProgress({ id, phase, message })
    }
    job.finish = finish
    // Wait for close before releasing the job: no new writer may race the old downloader.
    job.stop = (phase, message) => {
      if (job.stopPromise) return job.stopPromise
      const child = job.child
      job.stopPromise = killAndWait(child, this.killOpts).then((closed) => {
        if (closed) { finish(phase, message); return { ok: true } }
        keepLingering(child)
        finish('error', STILL_RUNNING())
        return { ok: false, message: STILL_RUNNING() }
      })
      return job.stopPromise
    }
    const ended = () => job.stopped || !!job.stopPromise
    // 停不掉的旧进程：记下来，它真的 close 之前同一个模型不能再开下载
    const keepLingering = (child) => {
      this.lingering.set(id, child)
      whenGone(child, this.killOpts.platform).then(() => { if (this.lingering.get(id) === child) this.lingering.delete(id) })
    }

    // 最近 slowWindowMs 内本次尝试新落盘的字节速率（B/s）；样本不够一个完整窗口时返回 null
    const windowRate = (att, now) => {
      if (now - att.started < this.slowWarmupMs + this.slowWindowMs) return null
      let base = null
      for (const s of att.samples) { if (s.t <= now - this.slowWindowMs) base = s; else break }
      if (!base || now === base.t) return null
      return (att.gained - base.gained) / ((now - base.t) / 1000)
    }
    // 本次尝试是否「太慢」：返回结构化原因（humanDownloadError 按界面语言渲染），或 null。
    // 整个窗口一个字节都没来不算「慢」，交给停滞计时（stallMs）判，原因才会是「没有新数据」；
    // 这里只判「有数据但在涓流」（dev-board#3167 复核）。
    const tooSlow = (att, now, size) => {
      const rate = windowRate(att, now)
      if (rate === null || rate <= 0) return null
      const kbs = (rate / 1024).toFixed(1)
      if (!plan[att.idx].preferIpv4) {
        return rate < this.minBytesPerSec
          ? { kind: 'slow', kbs, windowS: Math.round(this.slowWindowMs / 1000), minKbs: Math.round(this.minBytesPerSec / 1024) }
          : null
      }
      // 最后一次尝试：只在按当前速度注定赶不上总时限时才停
      const remaining = Math.max(0, (c.estBytes || 0) - size)
      const timeLeft = Math.max(0, this.totalMs - (now - started)) / 1000
      return rate * timeLeft < remaining
        ? { kind: 'deadline', kbs, mb: Math.round(remaining / 1048576), min: Math.round(timeLeft / 60) }
        : null
    }

    const poller = setInterval(() => {
      if (ended()) return
      const now = Date.now()
      const size = dirSize(dir)
      if (size !== lastSize) {
        if (current && size > lastSize) current.gained += size - lastSize
        lastSize = size; lastChange = now
      }
      if (now - started >= this.totalMs) {
        // attempts[i] 与 plan[i] 一一对应，已开始的尝试（含正在进行或正在停的这次）就是 plan 的前缀
        const tried = plan.slice(0, (current ? current.idx : -1) + 1)
        job.stop('error', t({
          zh: `模型下载超出时间上限仍未完成，已停止下载（已试：${triedLabels(tried)}）。请检查网络后重试。`,
          en: `Model download did not finish within the time limit and was stopped (tried: ${triedLabels(tried)}). Check your network and try again.`
        }))
        return
      }
      if (current && !current.abandoned) {
        current.samples.push({ t: now, gained: current.gained })
        while (current.samples.length > 2 && current.samples[1].t <= now - this.slowWindowMs) current.samples.shift()
        if (now - lastChange >= this.stallMs) {
          abandon(current, { kind: 'stalled', seconds: Math.round((now - lastChange) / 1000) })
          return
        }
        const slow = tooSlow(current, now, size)
        if (slow) { abandon(current, slow); return }
      }
      const percent = c.estBytes > 0 ? Math.min(99, Math.round(size / c.estBytes * 100)) : undefined
      this.onProgress({ id, phase: 'progress', percent, bytesDownloaded: size, message: lastLine.slice(0, 200) })
    }, this.progressPollMs)

    // 一次尝试失败（进程自己退出，或被判卡住/太慢而停掉）之后：有下一次就接着试，没有才报错
    // reason：被判卡住/太慢时的结构化原因（此时 raw/line 为空，展示时按界面语言渲染）
    const settleFailure = (idx, raw, line, reason = null) => {
      if (ended()) return
      const { source, preferIpv4 } = plan[idx]
      const slow = !!reason
      attempts.push({ source, preferIpv4, raw, detail: line || raw, slow, reason })
      if (slow && !ipv4RetryAdded) {
        ipv4RetryAdded = true
        const first = attempts.find((a) => a.slow)
        plan.push({ source: first.source, preferIpv4: true })
      }
      if (idx + 1 < plan.length) return runAttempt(idx + 1)
      finish('error', attempts.length === 1 && source === null ? raw.slice(0, 500) : humanDownloadError(attempts))
    }
    // 卡住/太慢：停掉这个来源的进程，等它真的退出，再换下一次尝试
    const abandon = (att, reason) => {
      att.abandoned = true
      const child = job.child
      killAndWait(child, this.killOpts).then((closed) => {
        if (ended() || job.child !== child) return
        if (closed) return settleFailure(att.idx, '', '', reason)
        // 旧进程停不掉：不换下一个来源（同一目录不能有两个写进程），这次下载到此为止
        keepLingering(child)
        const { source, preferIpv4 } = plan[att.idx]
        attempts.push({ source, preferIpv4, raw: '', detail: '', slow: true, reason: { kind: 'unstoppable', cause: reason } })
        finish('error', humanDownloadError(attempts))
      })
    }
    const runAttempt = (idx) => {
      let child
      current = { idx, started: Date.now(), gained: 0, samples: [], abandoned: false }
      lastChange = Date.now()
      try {
        const { source, preferIpv4 } = plan[idx]
        const spec = this.spawnSpecOverride ? this.spawnSpecOverride(c, this.ctx, source) : c.spawnSpec(this.ctx, source)
        const env = preferIpv4 ? { ...spec.env, AWD_PREFER_IPV4: '1' } : spec.env
        child = spawn(spec.cmd, spec.args, {
          cwd: spec.cwd,
          env: require('../awd-home').childEnv(env, this.ctx.awdHome),
          stdio: ['ignore', 'pipe', 'pipe'],
          // POSIX：独立进程组，停的时候连孙进程一起停（killAndWait）；Windows 上 detached 会另开控制台窗口，不用
          detached: this.killOpts.platform !== 'win32'
        })
        trackClose(child)
      } catch (e) { settleFailure(idx, String(e.message || e)); return }
      job.child = child
      const att = current
      let error = ''
      let errLine = ''
      lastLine = ''
      const hook = (stream) => {
        let buf = ''
        const line = (value) => {
          if (!value.trim() || job.child !== child || job.stopped) return
          lastLine = value.trim()
          if (/^(error\[\w+\]:|[\w.]+(Error|Exception)\b)/.test(lastLine)) errLine = lastLine
        }
        stream.on('data', (d) => {
          const parts = (buf + d.toString()).split(/[\r\n]+/)
          buf = parts.pop().slice(-2000)
          parts.forEach(line)
        })
        stream.on('end', () => line(buf))
      }
      hook(child.stdout)
      hook(child.stderr)
      child.once('error', (e) => { error = String(e.message || e) })
      child.once('close', (code, signal) => {
        if (ended() || job.child !== child || att.abandoned) return
        // 'close' 只说明直接子进程（及共享其输出的进程）没了。POSIX 上组里若还有进程（如 stdio:'ignore' 的孙进程），
        // 先走与停滞相同的有界停止（SIGTERM → SIGKILL → 3×宽限上限），确认整组没了才换源或收尾；
        // 停不掉就不换源、不报成功（它可能还在写目录），按「旧的下载进程无法停止」结束并记入 lingering。
        if (!groupAlive(child, this.killOpts.platform)) return settleClosed(code, signal)
        att.abandoned = true // 不再按停滞/过慢判这次尝试
        killAndWait(child, this.killOpts).then((gone) => {
          if (ended() || job.child !== child) return
          if (gone) return settleClosed(code, signal)
          keepLingering(child)
          const { source, preferIpv4 } = plan[idx]
          const failed = !(code === 0 && !error)
          attempts.push({ source, preferIpv4, raw: '', detail: '', slow: true,
            reason: { kind: 'unstoppable', leftover: true, detail: failed ? (errLine || lastLine || error || `download exited ${code ?? signal}`) : '' } })
          finish('error', humanDownloadError(attempts))
        })
      })
      const settleClosed = (code, signal) => {
        if (code === 0 && !error) {
          try { saveInventory(id, dir) } catch (e) {
            finish('error', t({ zh: '下载进程已结束，但模型文件不完整。请重新下载以修复。',
              en: 'Download finished but model files are incomplete. Download again to repair.' }))
            return
          }
          finish('done')
        } else settleFailure(idx, error || `download exited ${code ?? signal}: ${lastLine}`, errLine || lastLine)
      }
    }
    try {
      if (beforeStart) await beforeStart()
      if (job.stopped) return { ok: false, cancelled: true, message: t({ zh: '已取消下载', en: 'Download cancelled' }) }
      fs.mkdirSync(dir, { recursive: true })
      fs.rmSync(path.join(dir, MARKER), { force: true })
      if (id === 'mineru-models') {
        // MinerU skips whole configured directories even when a child weight was removed.
        // Explicit repair must let its downloader inspect the cache again, retaining other settings.
        const configPath = path.join(dir, 'mineru.json')
        try {
          const config = JSON.parse(fs.readFileSync(configPath, 'utf8'))
          if (config['models-dir']) delete config['models-dir'].pipeline
          fs.writeFileSync(configPath, JSON.stringify(config))
        } catch (e) {
          if (e.code !== 'ENOENT') {
            // Keep an unreadable/invalid configuration for diagnosis; the downloader creates a fresh one.
            fs.renameSync(configPath, configPath + '.repair-backup')
          }
        }
      }
      runAttempt(0)
      return { ok: true }
    } catch (e) {
      const message = String(e.message || e)
      finish('error', message)
      return { ok: false, message }
    }
  }

  async cancel(id) {
    const job = this.active.get(id)
    if (!job) return { ok: true }
    this.errors.delete(id)
    return job.stop('cancelled', t({ zh: '已取消下载', en: 'Download cancelled' }))
  }

  /** Stop all writers on exit; keep ownership until their streams close. */
  // 应用退出时调用：不等宽限期，先同步强杀全部在下和停不掉的旧下载进程树（POSIX 整组 SIGKILL，Windows taskkill /T /F），
  // 否则进程马上退出，忽略 SIGTERM 的下载进程会留下来，重启后与新下载同时写同一个目录。
  killAllActive() {
    for (const job of this.active.values()) if (job && job.child) forceKill(job.child, this.killOpts)
    for (const child of this.lingering.values()) forceKill(child, this.killOpts)
    for (const [id] of this.active) this.cancel(id).catch(() => {})
  }

  async remove(id) {
    if (this.active.has(id)) await this.cancel(id)
    fs.rmSync(this.dirOf(id), { recursive: true, force: true })
    this.errors.delete(id)
    return { ok: true }
  }
}

function createModelManager(opts) {
  return new ModelManager(opts)
}

module.exports = { createModelManager, ModelManager }
