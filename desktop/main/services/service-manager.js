// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const path = require('path')
const net = require('net')
const fs = require('fs')
const { spawn, execFile } = require('child_process')
const { randomUUID } = require('node:crypto')
const { isLaunchBound, watchBackendBind } = require('./backend-bind-readiness')

function sleep(ms) {
  return new Promise((r) => setTimeout(r, ms))
}

function isPortOpen(port, host = '127.0.0.1', timeoutMs = 250) {
  return new Promise((resolve) => {
    const socket = new net.Socket()
    let done = false
    const finish = (ok) => {
      if (done) return
      done = true
      try { socket.destroy() } catch (e) { /* ignore */ }
      resolve(ok)
    }
    socket.setTimeout(timeoutMs)
    socket.once('connect', () => finish(true))
    socket.once('timeout', () => finish(false))
    socket.once('error', () => finish(false))
    socket.connect(port, host)
  })
}

// 向内核要一个空闲端口（listen 0 再立即释放）。存在"释放后被抢"的窗口，
// 概率极低且仅影响单机自用端口，可接受（见设计文档 §2.1 端口策略）
function findFreePort() {
  return new Promise((resolve, reject) => {
    const s = net.createServer()
    s.listen(0, '127.0.0.1', () => {
      const port = s.address().port
      s.close(() => resolve(port))
    })
    s.once('error', reject)
  })
}

// Windows: kill() ends only the process itself, its children stay (dev-board#2226). taskkill ends the children too.
function killTree(p) {
  const exe = path.join(process.env.SystemRoot || 'C:\\Windows', 'System32', 'taskkill.exe')
  return new Promise((resolve) => execFile(exe, ['/F', '/T', '/PID', String(p.pid)], { windowsHide: true, timeout: 15000 }, (e) => {
    if (e) try { p.kill() } catch (_) { /* already gone */ }
    resolve()
  }))
}

/**
 * 服务描述符（descriptor）契约：
 * {
 *   name: string                       // 唯一名，也是 ports 表的 key
 *   eager: boolean                     // startEager() 是否拉起
 *   logName: string                    // 打包态日志文件名（<dataDir>/logs/<logName>.log）
 *   enabled?: (ctx) => boolean         // 缺省 true；false 则 start() 返回 {ok:false, disabled:true}
 *   port: (ctx) => number|Promise<number>   // 分配端口（可读 env、可 findFreePort）
 *   verifyReuse?: (ctx, port) => Promise<boolean>  // 端口已被监听时验明是否自家服务；缺省视为是（旧语义）
 *   reallocatePort?: (ctx) => Promise<number>      // verifyReuse 失败（端口被陌生进程占）时重新分配
 *   fixedPort?: boolean               // 分配后不得漂移（后端地址已注入渲染层）
 *   health?: (ctx, port, build) => Promise<boolean> // 完整后端健康，供持续监督
 *   startupHealth?: (ctx, port, build, launch) => Promise<boolean> // 可选的首屏就绪；不代替完整健康
 *   requestStop?: (ctx, port, controlToken) => Promise<boolean> // 本次 child 的优雅退出
 *   stopTimeoutMs?: number            // SIGKILL 前宽限；后端需要覆盖 Spring graceful 时间
 *   stopTree?: boolean                // Windows：停止时连同它开的子进程一起结束
 *   startTimeoutMs: (ctx) => number
 *   started?: (launch) => void         // 进程刚拉起，可在这里接它的输出
 *   working?: () => boolean           // true 时启动不计时：还在做启动前必须做完的事；之后按 startTimeoutMs 重新计
 *   endedOnPurpose?: (launch) => boolean // 自己停下且换个 Java 也一样：不再试其他候选
 *   prepare?: (ctx) => Promise<void>   // spawn 前置（dev 构建 jar / 打包态跑 DB 迁移）
 *   commands: (ctx) => [{cmd, args, env, cwd}]           // 候选命令，按序轮试
 *   moreCommandsAfterFailure?: (ctx) => [{...}]          // 首个候选失败后追加（系统 JDK 回退）
 *   inUse?: (ctx) => Promise<boolean>  // 有任务在跑；true 时不因换 pack 重启、不因空闲停止（dev-board#2266 / #2226）
 * }
 * ctx = { packaged, appVersion, resourcesPath, dataDir, projectRoot, ports }
 */
class ServiceManager {
  constructor(ctx) {
    this.ctx = { ...ctx, ports: {} }
    this.ports = this.ctx.ports
    this.descriptors = new Map()
    this.procs = new Map()
    this.operations = new Map()
    this.healthChecks = new Map()
    this.launches = new Map()
    this.stopRequests = new Map()
    this.managed = new Set() // 曾由本管理器启动；退出后仍可恢复
    this.closing = false
    this.logStreams = new Map() // name -> 日志写入流（跟踪以便关闭，防 fd 泄漏）
  }

  register(descriptor) {
    this.descriptors.set(descriptor.name, descriptor)
  }

  async allocatePorts() {
    for (const d of this.descriptors.values()) {
      // eslint-disable-next-line no-await-in-loop
      this.ports[d.name] = await d.port(this.ctx)
    }
  }

  logStreamFor(d) {
    if (!this.ctx.packaged) return null
    const dir = path.join(this.ctx.dataDir, 'logs')
    fs.mkdirSync(dir, { recursive: true })
    const stream = fs.createWriteStream(path.join(dir, d.logName + '.log'), { flags: 'a' })
    stream.on('error', (e) => console.error(`[${d.name}] log`, e.code || e.message))
    return stream
  }

  runExclusive(name, operation, action) {
    const active = this.operations.get(name)
    if (active && active.operation === operation) return active.promise
    const promise = (active ? active.promise.catch(() => {}) : Promise.resolve()).then(action)
    const entry = { operation, promise }
    this.operations.set(name, entry)
    promise.finally(() => {
      if (this.operations.get(name) === entry) this.operations.delete(name)
    }).catch(() => {})
    return promise
  }

  start(name) {
    return this.runExclusive(name, 'start', () => this._start(name))
  }

  isOwned(name) { return this.managed.has(name) }
  isBusy(name) { return this.operations.has(name) }
  getLaunch(name) { return this.launches.get(name) }
  /** A child this manager started is alive (a reused foreign instance is not ours to stop). */
  isRunning(name) {
    const p = this.procs.get(name)
    return !!p && p.exitCode == null && p.signalCode == null
  }
  isBound(name) {
    const launch = this.launches.get(name)
    return !this.closing && this.procs.get(name) === launch?.process && isLaunchBound(launch)
  }
  async checkHealth(name, launch = this.launches.get(name)) {
    const current = () => launch && this.launches.get(name) === launch &&
      this.procs.get(name) === launch.process && launch.process.exitCode == null && launch.process.signalCode == null
    if (!current()) return false
    const healthy = await (this.healthChecks.get(name)?.() || Promise.resolve(false))
    if (!current()) return false
    if (healthy) launch.fullReady = true
    return healthy
  }

  async _start(name) {
    if (this.closing) throw new Error('services are stopping')
    const d = this.descriptors.get(name)
    if (!d) throw new Error(`unknown service: ${name}`)
    if (d.enabled && !d.enabled(this.ctx)) return { ok: false, disabled: true }
    let port = this.ports[name]

    // 已有实例在跑：验明正身后复用（无 verifyReuse 的服务保持旧语义直接复用）
    // 'reuse' = 自家服务在听 | 'foreign' = 陌生进程占用 | 'free' = 无人监听
    const probe = async () => {
      if (!(await isPortOpen(port))) return 'free'
      if (!d.verifyReuse || (await d.verifyReuse(this.ctx, port))) return 'reuse'
      return 'foreign'
    }
    let state = await probe()
    if (state === 'foreign' && d.reallocatePort && !d.fixedPort) {
      port = await d.reallocatePort(this.ctx)
      this.ports[name] = port
      state = await probe()
    }
    if (state === 'reuse') {
      if (!this.procs.has(name)) { this.managed.delete(name); this.launches.delete(name) }
      const launch = this.launches.get(name)
      return { ok: true, reused: true, launch,
        fullReady: launch ? await this.checkHealth(name, launch) : d.health ? await d.health(this.ctx, port) : true }
    }
    if (state === 'foreign') throw new Error(`${name} port ${port} 被未知进程占用`)

    if (d.prepare) await d.prepare(this.ctx)
    const postPrepare = await probe()
    if (postPrepare === 'reuse') {
      if (!this.procs.has(name)) { this.managed.delete(name); this.launches.delete(name) }
      const launch = this.launches.get(name)
      return { ok: true, reused: true, launch,
        fullReady: launch ? await this.checkHealth(name, launch) : d.health ? await d.health(this.ctx, port) : true }
    }
    if (postPrepare === 'foreign') throw new Error(`${name} port ${port} 被未知进程占用`)
    if (this.procs.get(name)) await this._stop(name)

    let timeoutMs = d.startTimeoutMs(this.ctx)
    // Windows-on-ARM 转译环境（Mac 虚拟机等）：x64 JVM/Python 首启慢一个数量级，
    // 60 秒级看门狗会把还在预热的进程杀在半路进入杀-重试死循环（dev-board#340）。
    // 统一放大等待窗口，而不是各服务自己猜。
    if (this.ctx.winEmulated) timeoutMs *= 8
    // 关闭上一次 start 遗留的日志流，避免每次重启/崩溃-重启累积文件描述符泄漏
    const prevStream = this.logStreams.get(name)
    if (prevStream) { try { prevStream.end() } catch (e) { /* ignore */ } this.logStreams.delete(name) }
    const logStream = this.logStreamFor(d)
    if (logStream) this.logStreams.set(name, logStream)
    const candidates = [...d.commands(this.ctx)]
    let triedFallback = false

    for (let i = 0; i < candidates.length; i++) {
      if (this.closing) throw new Error('services are stopping')
      const spec = candidates[i]
      const stdio = logStream ? ['ignore', 'pipe', 'pipe'] : d.requiresBindReady ? ['ignore', 'pipe', 'inherit'] : 'inherit'
      // 隔离实例（AWD_HOME，问题 20）：子进程的 HOME / USERPROFILE 指到 AWD_HOME
      const env = require('../awd-home').childEnv(spec.env, this.ctx.awdHome)
      const generation = d.requiresBindReady ? randomUUID() : null
      if (generation) {
        env.AWD_BACKEND_LAUNCH_ID = generation
        env.AWD_BACKEND_PUBLIC_PORT = String(port)
      }
      const proc = spawn(spec.cmd, spec.args, { cwd: spec.cwd, env, stdio })
      const launch = { process: proc, startedAt: Date.now(), deadline: Date.now() + timeoutMs,
        generation, bindReady: false,
        fullReady: false, splitReadiness: !!d.startupHealth, bootOverlay: spec.bootOverlay,
        // dev-board#2266: the pack directory this process runs from; a later pack upgrade moves current.json
        packRoot: d.packRoot ? d.packRoot(this.ctx) : null }
      // Not enumerable: a launch that is logged or copied must not carry the token along.
      Object.defineProperty(launch, 'controlToken', { value: spec.env?.AWD_BACKEND_CONTROL_TOKEN })
      this.launches.set(name, launch)
      this.procs.set(name, proc)
      if (d.requiresBindReady) launch.clearBindReadiness = watchBackendBind(launch, port,
        () => this.launches.get(name) === launch && this.procs.get(name) === proc)
      d.started?.(launch)
      this.managed.add(name)
      if (d.requestStop) this.stopRequests.set(name, () => d.requestStop(this.ctx, port, spec.env?.AWD_BACKEND_CONTROL_TOKEN))
      proc.once('exit', () => { if (this.procs.get(name) === proc) this.procs.delete(name) })
      if (logStream) {
        // Without its log (the disk is full) the output must still be read: the service would block on it, and the
        // backend says there when it is ready and why it stopped.
        for (const output of [proc.stdout, proc.stderr]) {
          if (logStream.destroyed) { output.resume(); continue }
          output.pipe(logStream, { end: false })
          logStream.once('error', () => output.resume())
        }
      }

      // 捕获本次启动的指纹，后台下载激活 overlay 不应把仍运行的旧版本判死。
      const admitted = () => !d.requiresBindReady || (this.launches.get(name) === launch && this.isBound(name))
      const health = d.health ? () => admitted() ? d.health(this.ctx, port, spec.env?.AWD_BACKEND_BUILD) : false : null
      if (health) this.healthChecks.set(name, health)
      const startupHealth = d.startupHealth ? () => admitted() ? d.startupHealth(this.ctx, port, spec.env?.AWD_BACKEND_BUILD, launch) : false : health
      // 等 HTTP 就绪或进程退出；其它服务保留 TCP readiness。
      // eslint-disable-next-line no-await-in-loop
      const result = await this.waitStartOrExit(proc, port, timeoutMs, startupHealth, launch, d.working)
      if (result === 'started') {
        // A split startup probe only opens the window gate. Full readiness is confirmed
        // asynchronously by the supervisor, never awaited again on the startup path.
        const fullReady = !d.startupHealth
        launch.fullReady = fullReady
        return { ok: true, reused: false, cmd: spec.cmd, fullReady, launch }
      }
      if (result === 'timeout' || this.closing) {
        // 进程还活着但端口没起：杀掉再试下一个候选
        // eslint-disable-next-line no-await-in-loop
        await this._stop(name)
      } else {
        // 'exited'：进程已崩溃退出，丢引用即可，继续尝试下一个候选
        this.procs.delete(name)
        // 进程的最后几行输出可能比退出事件晚到
        // eslint-disable-next-line no-await-in-loop
        if (d.started && !proc.stdout?.readableEnded) await Promise.race([new Promise((r) => proc.once('close', r)), sleep(1000)])
        if (d.endedOnPurpose?.(launch)) break
      }

      if (!triedFallback && d.moreCommandsAfterFailure) {
        triedFallback = true
        for (const c of d.moreCommandsAfterFailure(this.ctx)) {
          if (!candidates.some((x) => x.cmd === c.cmd)) candidates.push(c)
        }
      }
    }
    throw new Error(`${name} failed to start on port ${port}`)
  }

  // 等服务端口就绪或进程退出，返回 'started' | 'exited' | 'timeout'
  waitStartOrExit(proc, port, timeoutMs, health = null, launch = { deadline: Date.now() + timeoutMs }, working = null) {
    return new Promise((resolve) => {
      let settled = false
      const finish = (v) => {
        if (settled) return
        settled = true
        resolve(v)
      }
      proc.once('exit', () => finish('exited'))
      proc.once('error', () => finish('exited'))
      const poll = async () => {
        while (!settled && Date.now() < launch.deadline) {
          if (working?.()) launch.deadline = Date.now() + timeoutMs
          // eslint-disable-next-line no-await-in-loop
          if (this.closing || proc.exitCode != null || proc.signalCode != null) return finish('exited')
          const ready = await (health ? health() : isPortOpen(port))
          if (!settled && ready) return finish('started')
          // eslint-disable-next-line no-await-in-loop
          await sleep(200)
        }
        finish('timeout')
      }
      poll().catch(() => finish('timeout'))
    })
  }

  // 并行拉起所有 eager 服务。端口已在 allocatePorts 统一分配好，服务之间没有
  // "谁先监听"的启动时序依赖（pptx 只是把 mineru 端口写进环境变量，不要求 mineru
  // 已经监听），逐个 await 纯粹是白白把首启时间叠加起来。单个服务失败互不影响，
  // 语义与原来串行版本一致：results 里每个 name 各自 {ok, error}。
  // 首屏已单独启动后端时排除它，避免后台组件启动再次探测/重启后端。
  async startEager(excludedNames = []) {
    const results = {}
    const eagerNames = [...this.descriptors.values()].filter((d) => d.eager && !excludedNames.includes(d.name)).map((d) => d.name)
    await Promise.all(eagerNames.map(async (name) => {
      try {
        results[name] = await this.start(name)
      } catch (e) {
        results[name] = { ok: false, error: String(e && e.message ? e.message : e) }
      }
    }))
    return results
  }

  stop(name, opts) {
    return this.runExclusive(name, 'stop', () => this._stop(name, opts))
  }

  async _stop(name, opts = {}) {
    const p = this.procs.get(name)
    const launch = this.launches.get(name)
    const canRequestStop = !this.descriptors.get(name)?.requiresBindReady || (launch?.process === p && isLaunchBound(launch))
    launch?.clearBindReadiness?.()
    if (launch) launch.bindReady = false
    if (!p) return { ok: true }
    if (p.exitCode != null || p.signalCode != null) { this.procs.delete(name); return { ok: true } }
    return new Promise((resolve, reject) => {
      let finished = false
      let killTimer = null
      let exitTimer = null
      let tree = null
      const done = () => {
        if (finished) return
        finished = true
        // 进程已经退了就把强杀定时器撤掉：原来这个 setTimeout 从不取消，每停一次服务
        // 就留一个 3 秒的悬挂句柄（退出路径上还会把事件循环多吊住 3 秒）
        if (killTimer) { clearTimeout(killTimer); killTimer = null }
        if (exitTimer) clearTimeout(exitTimer)
        if (this.procs.get(name) === p) this.procs.delete(name)
        Promise.resolve(tree).then(() => resolve({ ok: true }))
      }
      p.once('exit', done)
      const terminate = () => {
        if (finished) return
        if (process.platform === 'win32' && this.descriptors.get(name)?.stopTree) { tree = killTree(p); return }
        try { p.kill('SIGTERM') } catch (e) { p.removeListener('exit', done); reject(e) }
      }
      const requestStop = canRequestStop ? this.stopRequests.get(name) : null
      if (requestStop) {
        // Windows SIGTERM 等价于强杀；先通过拥有者令牌请 Spring 优雅关闭。
        Promise.resolve().then(requestStop).catch(() => false).then((accepted) => {
          if (!accepted && process.platform !== 'win32') terminate()
        })
      } else terminate()
      // 后端必须给事务和文件写入留下退出宽限；强杀后仍等 exit，不能与新 JVM 重叠。
      // SIGTERM 信号退出可传入 maxGraceMs 压紧宽限，避免自动化/系统关闭卡满 45s。
      const baseGraceMs = this.descriptors.get(name)?.stopTimeoutMs || 3000
      const maxGraceMs = Number(opts && opts.maxGraceMs)
      const graceMs = Number.isFinite(maxGraceMs) && maxGraceMs > 0 ? Math.min(baseGraceMs, maxGraceMs) : baseGraceMs
      const sigkillWaitMs = Number.isFinite(maxGraceMs) && maxGraceMs > 0 ? Math.min(1000, maxGraceMs) : 3000
      killTimer = setTimeout(() => {
        try { p.kill('SIGKILL') } catch (e) { /* ignore */ }
        if (!finished) exitTimer = setTimeout(() => {
          p.removeListener('exit', done)
          reject(new Error(`${name} did not exit after SIGKILL`))
        }, sigkillWaitMs)
      }, graceMs)
    })
  }

  // 并行停所有服务。各服务之间没有停止顺序依赖（端口、数据目录都各管各的），
  // 逐个 await 只是把每个服务最坏 3 秒的强杀兜底线性叠加起来：退出时后端一个人
  // 装死就够让「⌘Q 到应用消失」拖成 6 秒，用户看着一个还能点的窗口，最后整个应用
  // 在同一瞬间消失——观感与闪退不可区分（dev-board#602）。
  async stopAll(opts) {
    this.closing = true
    await Promise.all([...new Set([...this.procs.keys(), ...this.operations.keys()])].map((name) => this.stop(name, opts)))
    // 退出/全停时关闭所有日志流，释放 fd
    for (const [, s] of this.logStreams) { try { s.end() } catch (e) { /* ignore */ } }
    this.logStreams.clear()
    return { ok: true }
  }

  // Round-9 P1: SIGTERM 硬超时兜底（<5s）触发时同步向仍存活的子进程发 SIGKILL，绝不留孤儿 JVM 进程。
  forceKillAll() {
    this.closing = true
    for (const [, p] of this.procs) {
      if (p && p.exitCode == null && p.signalCode == null) {
        try { p.kill('SIGKILL') } catch (e) { /* ignore */ }
      }
    }
    for (const [, s] of this.logStreams) { try { s.end() } catch (e) { /* ignore */ } }
    this.logStreams.clear()
  }

  /**
   * dev-board#2266: a pack install or upgrade switches the pack's current.json, but a running service keeps
   * the old code until it is restarted. Restart a running service whose pack directory changed since launch.
   * @returns {Promise<{restarted: boolean}>}
   */
  async restartIfPackChanged(name) {
    const d = this.descriptors.get(name)
    const launch = this.launches.get(name)
    const proc = this.procs.get(name)
    if (!d || !d.packRoot || !launch || !proc || proc !== launch.process || this.closing || this.isBusy(name)) {
      return { restarted: false }
    }
    if (proc.exitCode != null || proc.signalCode != null) return { restarted: false }
    const now = d.packRoot(this.ctx)
    if (!now || now === launch.packRoot) return { restarted: false }
    // A deck being generated (or any job the backend reports) would be killed: try again on the next check.
    if (d.inUse) {
      let busy = true
      try { busy = await d.inUse(this.ctx) } catch (e) { busy = true }
      if (busy) return { restarted: false, deferred: true }
    }
    await this.restart(name)
    return { restarted: true }
  }

  /**
   * dev-board#2226: stop a service nobody has used for a while (service-idle.js). The in-use question is asked inside
   * the exclusive operation: a caller counts itself in use first and asks for the service second, so either this sees
   * the caller, or the caller's start is queued behind the stop and brings the service back.
   * @param stillIdle () => boolean  re-checked after waiting for the operation and the answer
   */
  async stopIfIdle(name, stillIdle = () => true) {
    if (this.closing || this.isBusy(name) || !this.isRunning(name)) return { stopped: false }
    const d = this.descriptors.get(name)
    return this.runExclusive(name, 'idle-stop', async () => {
      let busy
      try { busy = d.inUse ? await d.inUse(this.ctx) : false } catch (e) { busy = true }
      if (busy) return { stopped: false, busy: true }
      if (this.closing || !stillIdle()) return { stopped: false }
      await this._stop(name)
      return { stopped: true }
    })
  }

  restart(name) {
    return this.runExclusive(name, 'restart', async () => {
      if (this.closing) throw new Error('services are stopping')
      await this._stop(name)
      return this._start(name)
    })
  }
}

function createServiceManager(ctx) {
  return new ServiceManager(ctx)
}

module.exports = { createServiceManager, ServiceManager, isPortOpen, findFreePort }
