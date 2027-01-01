// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const path = require('path')
const fs = require('fs')
const net = require('net')
const http = require('http')
const { randomBytes, createHash } = require('crypto')
const { spawn, execFileSync } = require('child_process')
const { isPortOpen } = require('./service-manager')
const { LINK_NAME, ensureBackendLink, alignLibMtimes } = require('./backend-link')
const buildProfile = require('./build-profile')
const accessToken = require('./backend-access-token')
const { databaseCopying, databaseStopped, watchDatabaseNote } = require('./database-note')

// 打包态后端端口链（品牌的 ids.ports）：默认 5269，被占则依次降级（5269 是 IANA 注册的 XMPP
// 服务器互联口，桌面软件几乎不用；5369/5169 未注册）。dev 态保持 9696，
// 与 restart-backend.sh / e2e / CI 的既有工作流一致。
const DESKTOP_PORT_CHAIN = require('../brand').brand.ids.ports

// 端口上监听的是不是我们自己的后端：探 GET /api/admin/wizard，
// 该端点免鉴权、回环放行，返回体带 "initialized" 特征字段。
// 用于防止把陌生进程（恰好占了链上端口）误当后端复用。
// 返回 { ours, build }：build 是后端启动时经 AWD_BACKEND_BUILD 注入的 jar 指纹
// （旧后端/非桌面壳拉起的后端为空串）。
function requestBackendJson(port, route, timeoutMs, options = {}) {
  return new Promise((resolve) => {
    let timer
    let finished = false
    const finish = (value) => {
      if (finished) return
      finished = true
      clearTimeout(timer)
      req.destroy()
      resolve(value)
    }
    const { authenticate = true, json, ...requestOptions } = options
    const headers = { ...(options.headers || {}) }
    const payload = json === undefined ? null : Buffer.from(JSON.stringify(json))
    if (payload) Object.assign(headers, { 'Content-Type': 'application/json', 'Content-Length': payload.length })
    if (authenticate) headers[accessToken.TOKEN_HEADER] = accessToken.LAUNCH_TOKEN
    const req = http.request({ host: '127.0.0.1', port, path: route, method: 'GET', ...requestOptions, headers }, (res) => {
      let body = ''
      res.on('data', (chunk) => {
        body += chunk
        if (body.length > 4096) finish(null)
      })
      res.on('error', () => finish(null))
      res.on('end', () => {
        let parsed = null
        try { parsed = body ? JSON.parse(body) : null } catch (e) { /* 非 JSON 仍保留 HTTP 状态 */ }
        finish({ status: res.statusCode, body: parsed })
      })
    })
    req.on('error', () => finish(null))
    // 总墙钟超时覆盖“连上后缓慢发数据”，不能只依赖 socket idle timeout。
    timer = setTimeout(() => finish(null), timeoutMs)
    req.end(payload || undefined)
  })
}

/**
 * Request only the backend child this shell started may answer: it alone knows the control token, and nothing is
 * sent while another process could be listening on the port. Null when there is no such child right now.
 */
async function requestOwnedBackend(services, method, route, json) {
  const token = services?.getLaunch('backend')?.controlToken
  if (!token || !services.isOwned('backend') || !services.isBound('backend')) return null
  return requestBackendJson(services.ports.backend, route, 5000, {
    method, json, headers: { 'X-AWD-Backend-Control-Token': token }
  })
}

async function probeBackend(port, timeoutMs = 1500) {
  const response = await requestBackendJson(port, '/api/admin/wizard', timeoutMs)
  return { ours: !!(response?.status === 200 && typeof response.body?.initialized === 'boolean'),
    build: String(response?.body?.build || '') }
}

async function probeBackendHealth(port, timeoutMs = 5000, expectedBuild = '', legacyHealth) {
  const response = await requestBackendJson(port, '/api/desktop/health', timeoutMs)
  if (response?.status === 404 && legacyHealth) return legacyHealth()
  return !!(response?.status === 200 && response.body?.status === 'UP' &&
    (!expectedBuild || response.body.build === expectedBuild))
}

async function probeBackendStartupHealth(port, timeoutMs = 5000, expectedBuild = '', legacyHealth, onCoreReadPaths) {
  const response = await requestBackendJson(port, '/api/desktop/startup-health', timeoutMs)
  // Only an explicitly absent route identifies a legacy backend. DOWN/hangs never downgrade.
  if (response?.status === 404) return legacyHealth ? legacyHealth() : probeBackendHealth(port, timeoutMs, expectedBuild)
  const healthy = !!(response?.status === 200 && response.body?.status === 'UP' &&
    ['core', 'full'].includes(response.body.phase) && (!expectedBuild || response.body.build === expectedBuild))
  if (healthy && expectedBuild && response.body.phase === 'core' &&
      require('./backend-request-gate').coreReadMatchers(response.body.coreReadPaths)) {
    onCoreReadPaths?.([...response.body.coreReadPaths], response.body.coreContentProtocol === 1 ? 1 : 0)
  }
  return healthy
}

// 复用服务也检查真实健康；只有明确 404 才识别旧版，503/超时绝不降级。
async function probeExternalBackendHealth(port) {
  // Diagnostic only: never reveal this launch's secret to an unowned listener.
  const response = await requestBackendJson(port, '/api/desktop/health', 5000, { authenticate: false })
  if (response?.status === 200 && response.body?.status === 'UP') return { healthy: true, legacy: false }
  if (response?.status === 404) {
    const wizard = await requestBackendJson(port, '/api/admin/wizard', 1500, { authenticate: false })
    return { healthy: false, legacy: wizard?.status === 200 && typeof wizard.body?.initialized === 'boolean' }
  }
  return { healthy: false, legacy: false }
}

/**
 * 当前会启动的那份 app.jar 的指纹（size-mtime）。spawn 时经 AWD_BACKEND_BUILD 注入，
 * wizard 端点原样回显；复用前对比即可识破「监听着端口的是更新前残留的陈旧后端」——
 * 2026-08-24 维护者真机就复用了 8-21 的旧后端，evidence-links 一路 404 还毫无提示
 * （dev-board#139 根因之一）。指纹取文件属性而不取版本号，是因为 overlay 补丁换
 * app.jar 不改壳版本号（AWD_APP_VERSION 会按 overlay.effectiveVersion 上报补丁版本，
 * 但同版本复装或同版本 dev jar 的变化仍靠文件指纹识别）。
 */
function backendBuildId(ctx) {
  try {
    const st = fs.statSync(jarPath(ctx))
    return `${st.size}-${Math.round(st.mtimeMs)}${homeTag(ctx)}`
  } catch (e) {
    return ''
  }
}

// 隔离实例（AWD_HOME，问题 20）的指纹后缀「@home-<摘要>」。默认实例没有后缀，格式不变。
// 不同 home 的后端读写的是不同数据目录，端口链上撞见对方的后端绝不能复用（端口分配器始终跳过已有监听器）。
function homeTag(ctx) {
  return ctx && ctx.awdHome ? '@home-' + createHash('sha256').update(String(ctx.awdHome)).digest('hex').slice(0, 12) : ''
}
// 能否真实绑定该端口（listen 后立刻释放；比 isPortOpen 的 connect 探测可靠——
// 有些占用是 bind 而不 accept）。释放到 spawn 之间存在被抢窗口，与 findFreePort 同级，可接受。
function canBind(port) {
  return new Promise((resolve) => {
    const s = net.createServer()
    s.once('error', () => resolve(false))
    s.listen(port, '127.0.0.1', () => s.close(() => resolve(true)))
  })
}

async function allocateBackendPort(ctx, candidates = DESKTOP_PORT_CHAIN) {
  // Never authenticate to or adopt an unknown listener, including a legacy backend.
  // A launch token belongs only to the child created by this shell.
  const explicit = Number(process.env.CHECKBA_BACKEND_PORT || 0)
  if (explicit) {
    if (!(await canBind(explicit))) throw new Error('Configured backend port is occupied')
    return explicit
  }
  for (const candidate of ctx.packaged ? candidates : [9696, ...candidates]) {
    if (await canBind(candidate)) return candidate
  }
  return require('./service-manager').findFreePort()
}

const BACKEND_MAIN_CLASS = 'com.checkba.CheckbaApplication'

/**
 * 后端布局解析（增量更新设计 §4.1）：
 * - 打包态新布局：resources/backend/{app.jar, lib/}——业务代码与依赖分离，
 *   补丁只换 app.jar（overlay 覆盖优先，见 overlay.js）；lib/ 只随大版本走。
 * - 打包态旧布局（backend.jar fat jar）：兼容保留，-jar 直启。
 * - dev 态：target 下的 fat jar（不走 overlay）。
 */
function backendLayout(ctx) {
  if (!ctx.packaged) {
    return { kind: 'fat', jar: path.join(ctx.projectRoot, 'backend', 'target', 'backend-0.0.1-SNAPSHOT.jar') }
  }
  const base = path.join(ctx.resourcesPath, 'backend')
  const builtinApp = path.join(base, 'app.jar')
  if (fs.existsSync(builtinApp)) {
    // overlay seam：补丁的 app.jar 覆盖内置（激活/回滚由 update-service 管理）
    let appJar = builtinApp
    try {
      const overlay = require('./overlay')
      const dir = overlay.componentDir(ctx, 'backend-app')
      if (dir && fs.existsSync(path.join(dir, 'app.jar'))) appJar = path.join(dir, 'app.jar')
    } catch (e) { /* overlay 损坏时静默回内置 */ }
    return { kind: 'split', appJar, libDir: path.join(base, 'lib') }
  }
  return { kind: 'fat', jar: path.join(base, 'backend.jar') }
}

function jarPath(ctx) {
  const layout = backendLayout(ctx)
  return layout.kind === 'split' ? layout.appJar : layout.jar
}

/** 打包时生成的依赖类 CDS 归档（POLISH D21，desktop/scripts/backend-cds.js）。 */
function cdsArchive(ctx) {
  return path.join(ctx.resourcesPath, 'backend', 'lib.jsa')
}

// dev-board#2226: JVM settings for computers with little memory. NOT on by default: an 8 GB Windows PC must first pass
// the large-document and long-conversation run (dev-board#2219); then DEFAULT_MEMORY_MODE becomes 'auto'.
// AWD_BACKEND_MEMORY_MODE = standard (no extra flags) | low (always) | auto (low on computers below 12 GB).
// low: serial collector (no G1 region tables or concurrent threads), capped heap, metaspace and code cache.
const DEFAULT_MEMORY_MODE = 'standard'
const LOW_MEMORY_ARGS = ['-Xmx768m', '-XX:+UseSerialGC', '-XX:MaxMetaspaceSize=320m', '-XX:ReservedCodeCacheSize=128m']
// Firmware and the graphics chip keep a part: a 12 GB PC reports about 11.4 GiB, an 8 GB PC about 7.8 GiB.
const LOW_MEMORY_BELOW_BYTES = 11 * 1024 ** 3
function memoryArgs(env = process.env, totalBytes = require('os').totalmem()) {
  const asked = String(env.AWD_BACKEND_MEMORY_MODE || '').trim().toLowerCase()
  const mode = ['standard', 'low', 'auto'].includes(asked) ? asked : DEFAULT_MEMORY_MODE
  return mode === 'low' || (mode === 'auto' && totalBytes < LOW_MEMORY_BELOW_BYTES) ? LOW_MEMORY_ARGS : []
}

function javaLaunchArgs(ctx, javaCmd) {
  // 隔离实例（AWD_HOME，问题 20）：后端所有 数据目录 跟着落到 AWD_HOME 下。
  // macOS 上 JVM 的 user.home 取自账户记录、不认 $HOME，只能显式传。
  const home = [...(ctx.awdHome ? ['-Duser.home=' + ctx.awdHome] : []), ...memoryArgs()]
  const layout = backendLayout(ctx)
  if (layout.kind === 'fat') return [...home, '-jar', layout.jar]
  // -cp 通配符由 JVM 展开（spawn 无 shell，不会被 glob）；分隔符按平台。
  // lib/* 在前、app.jar 在后：CDS 归档只记录 lib/* 这段前缀，补丁的 app.jar
  // 接在后面不影响校验（两者没有同名类/资源，顺序不改变解析结果）。
  // 归档只配随包 JRE（同一 JVM 构建才能用）；jar 时间戳或大小对不上时 JVM
  // 打一行 [cds] 警告后照常无归档启动。
  // 用归档时 lib 走 <dataDir>/.awd-backend 这个相对前缀（backend-link.js；spec() 的 cwd
  // 就是 dataDir），与 dump 时的 class path 字符串一致；链接建不了就不带归档、走绝对路径。
  const sep = process.platform === 'win32' ? ';' : ':'
  // jar mtime 也要与 dump 时一致（Windows 安装不保留 mtime，见 backend-link.js）。
  const useCds = javaCmd && javaCmd === bundledJava(ctx) && fs.existsSync(cdsArchive(ctx)) && alignLibMtimes(layout.libDir)
  const link = useCds ? ensureBackendLink(ctx.dataDir, path.join(ctx.resourcesPath, 'backend')) : null
  const libDir = link ? path.join(LINK_NAME, 'lib') : layout.libDir
  const cds = link ? ['-XX:SharedArchiveFile=' + cdsArchive(ctx)] : []
  return [...home, ...cds, '-cp', path.join(libDir, '*') + sep + layout.appJar, BACKEND_MAIN_CLASS]
}

function bundledJava(ctx) {
  return path.join(ctx.resourcesPath, 'jre', 'bin', process.platform === 'win32' ? 'java.exe' : 'java')
}

// dev 态无 jar 时现场 mvn 打包
function buildJar(ctx) {
  return new Promise((resolve, reject) => {
    const mvnCmd = process.platform === 'win32' ? 'mvn.cmd' : 'mvn'
    const p = spawn(mvnCmd, ['-q', '-DskipTests', 'package'], {
      cwd: path.join(ctx.projectRoot, 'backend'),
      stdio: 'inherit'
    })
    p.on('exit', (code) => (code === 0 ? resolve() : reject(new Error(`mvn package failed: ${code}`))))
    p.on('error', (e) => reject(e))
  })
}

function isReleaseBuild() {
  try {
    const v = require('../../package.json').awdReleaseBuild
    return v === true || v === 'true'
  } catch (e) { return false }
}

function spawnEnv(ctx) {
  const env = { ...process.env }
  // 后端再起的包内 Python 子进程（诉讼可视化等）继承它：不写 .pyc，免得破坏 .app 签名封印（问题 91）
  env.PYTHONDONTWRITEBYTECODE = '1'
  // 开发态默认 prod profile，打包态默认 desktop（H2 单机库），仍可用 env 覆盖
  if (!env.SPRING_PROFILES_ACTIVE) env.SPRING_PROFILES_ACTIVE = ctx.packaged ? 'desktop' : 'prod'
  // 端口必须以 ctx.ports.backend 为准，不能像上面 SPRING_PROFILES_ACTIVE 那样
  // "env 里已经有就不覆盖"：ServiceManager.waitStartOrExit 轮询就绪、渲染层注入的
  // apiBaseUrl，用的都是 allocateBackendPort() 已经选定并写进 ctx.ports.backend
  // 的那一个端口；如果继承自宿主 shell/环境的 SERVER_PORT（不少框架的常见环境变量
  // 名，用户从终端启动或某些托管环境里就可能已经被设过）先占了这个位置，JVM 会
  // 绑到那个不相关的端口上，而 ServiceManager 还在死等 ctx.ports.backend 那个端口
  // 开放——探测永远等不到，白等一整个 startTimeoutMs 后把明明健康的 JVM 当启动
  // 失败杀掉重试。真要强制指定端口，走的是上面 allocateBackendPort() 里专门开的
  // CHECKBA_BACKEND_PORT 口子（会正确流入 ctx.ports.backend），不需要也不该再认
  // 环境里裸的 SERVER_PORT。
  env.SERVER_PORT = String(ctx.ports.backend)
  // 官方 CI 打的发行版（package.json 经 extraMetadata 带 awdReleaseBuild）：后端据此把
  // 「允许装未签名能力包」的默认值设为关。开发态与自己从源码打的包不带这个标记。
  if (ctx.packaged && isReleaseBuild()) env.AWD_RELEASE_BUILD = 'true'
  // 构建档位（企业洁净版 = clean）：后端据此不提供 pptx/kokoro 组件并对相关功能说明「本版本不含」。
  // 标记在安装包里，环境里残留的值不能把 clean 包改回 standard。
  env.AWD_BUILD_PROFILE = buildProfile.profileName()
  if (!env.AI_PLUGINS_BUNDLED_DIR) env.AI_PLUGINS_BUNDLED_DIR = path.join(ctx.packaged ? ctx.resourcesPath : ctx.projectRoot, 'official-plugins')
  if (!env.AI_PLUGINS_OAUTH_REDIRECT_URI) env.AI_PLUGINS_OAUTH_REDIRECT_URI = `http://localhost:${ctx.ports.backend}/api/plugins/oauth/callback`
  // PDFBox 直接复用随包 LOWA 的可嵌入 TrueType 字体；用户显式配置优先。
  const pdfFont = path.join(ctx.packaged ? ctx.resourcesPath : ctx.projectRoot, 'frontend', 'dist', 'zetaoffice', 'cjk-kai.ttf')
  if (!env.EXTERNAL_PDF_EDIT_CJK_FONT_PATH && fs.existsSync(pdfFont)) env.EXTERNAL_PDF_EDIT_CJK_FONT_PATH = pdfFont
  // 其他本地服务的动态端口注入（Spring SystemEnvironmentPropertySource 将
  // external.pptx-service.base-url 解析为 EXTERNAL_PPTX_SERVICE_BASE_URL）
  if (ctx.ports['pptx-service']) {
    env.EXTERNAL_PPTX_SERVICE_BASE_URL = 'http://127.0.0.1:' + ctx.ports['pptx-service']
  }
  // 企业洁净版没有 pptx-service：本地扫描件 OCR 由后端直连 mineru-service（dev-board#1941）
  if (ctx.ports['mineru-service']) {
    env.EXTERNAL_MINERU_SERVICE_BASE_URL = 'http://127.0.0.1:' + ctx.ports['mineru-service']
  }
  // 语音合成只有本机 Kokoro 一条路；地址为空后端就报「组件未就绪」
  if (ctx.ports['kokoro-service']) {
    env.EXTERNAL_TTS_LOCAL_BASE_URL = 'http://127.0.0.1:' + ctx.ports['kokoro-service']
  }
  // 本地转写（faster-whisper）。**只注地址、不注档位**：本地档要先下 1.5GB 模型，
  // 必须由用户主动打开「录音不出本机」；像 TTS 那样打包即默认会让全新安装一开箱
  // 就转不了写（Kokoro 那边的模型只有 300MB 且组件管理里默认装）。
  if (ctx.ports['asr-service']) {
    env.EXTERNAL_ASR_LOCAL_BASE_URL = 'http://127.0.0.1:' + ctx.ports['asr-service']
  }
  // dev-board#2226: these services start on first use; the backend asks this shell for them (LocalServiceStarter.java)
  if (ctx.serviceEnsure) {
    env.AWD_SERVICE_ENSURE_URL = ctx.serviceEnsure.url
    env.AWD_SERVICE_ENSURE_TOKEN = ctx.serviceEnsure.token
  }
  // 打包态资源定位。dev 态一律不注入：后端 cwd 是 backend/，自己就能按相对路径找到
  // skills/ 与 ../litviz，注入反而会把开发中的改动指到别处去。
  if (ctx.packaged) {
    const res = ctx.resourcesPath
    // 随发行版分发的只读内置 skill 目录。打包态后端 cwd 是用户数据目录，
    // ai.skills.dir 的相对值 'skills' 会解析到 <userData>/skills（广场安装落点），
    // 内置 skill 必须另指一条只读路径过去——v0.11.1 以前没有这一条，
    // backend/skills/ 压根没进过安装包，两个内置 skill 在发行版里等于不存在。
    if (!env.AI_SKILLS_BUILTIN_DIR) {
      env.AI_SKILLS_BUILTIN_DIR = path.join(res, 'skills')
    }
    // 诉讼可视化引擎（litviz）与它要用的解释器。引擎是纯 stdlib，
    // 直接复用已经为 pysvc 打进来的那个 Python 3.11，不额外带运行时。
    // litviz 摘出安装包后（native pack，见 docs/NATIVE_PACK_DISTRIBUTION.md）
    // Resources/litviz 不一定存在，加 existsSync 守卫与 graphviz 那条对齐——
    // 目录不存在就不注入，让后端走自己的解析链（pack 目录等）。
    const litvizDir = path.join(res, 'litviz')
    if (!env.LITVIZ_DIR && fs.existsSync(litvizDir)) env.LITVIZ_DIR = litvizDir
    if (!env.AWD_PYTHON_HOME) env.AWD_PYTHON_HOME = path.join(res, 'python')
    // graphviz 只有流程图布局要用；没打进来时留空，后端会如实降级报缺。
    const gvBin = path.join(res, 'graphviz', 'bin')
    if (!env.LITVIZ_GRAPHVIZ_DIR && fs.existsSync(gvBin)) {
      env.LITVIZ_GRAPHVIZ_DIR = gvBin
    }
  }
  // 版本标注优先取当前激活的 overlay 版本（未启用 overlay 时回落壳版本号）
  if (!env.AWD_APP_VERSION) {
    let shellVersion = ctx.appVersion
    if (!shellVersion) {
      try { shellVersion = require('electron').app.getVersion() } catch (e) { /* 非 electron 环境跳过 */ }
    }
    if (shellVersion) {
      env.AWD_APP_VERSION = require('./overlay').effectiveVersion({ ...ctx, appVersion: shellVersion })
    }
  }
  // Build identity binds health probes to the child launched by this shell.
  env.AWD_BACKEND_BUILD = backendBuildId(ctx)
  env.AWD_BACKEND_ACCESS_TOKEN = accessToken.LAUNCH_TOKEN
  if (!ctx.packaged) {
    const devOrigin = new URL(process.env.CHECKBA_DEV_SERVER_URL || 'http://localhost:5173').origin
    env.SECURITY_CORS_ALLOWED_ORIGINS = [env.SECURITY_CORS_ALLOWED_ORIGINS, devOrigin].filter(Boolean).join(',')
  }
  env.AWD_BACKEND_CONTROL_TOKEN = randomBytes(32).toString('hex')
  // 后端盯住壳进程：壳崩溃后残留的 JVM 自行退出（backend ParentProcessWatchdog）
  env.AWD_PARENT_PID = String(process.pid)
  return env
}

function spec(ctx, javaCmd) {
  // 打包模式：工作目录必须可写（resources 目录只读）
  const cwd = ctx.packaged ? ctx.dataDir : path.join(ctx.projectRoot, 'backend')
  if (ctx.packaged) fs.mkdirSync(cwd, { recursive: true })
  const bootOverlay = { context: { packaged: ctx.packaged, dataDir: ctx.dataDir, appVersion: ctx.appVersion, instanceId: ctx.instanceId },
    current: require('./overlay').readCurrent(ctx) }
  return { cmd: javaCmd, args: javaLaunchArgs(ctx, javaCmd), env: spawnEnv(ctx), cwd, bootOverlay }
}

// 系统 JDK 回退候选（仅打包态、仅当捆绑 JRE 启动失败时才会被用到）
// 专为捆绑 JRE 启动即崩的机器（如 SIP 关闭 + amfi 的 macOS，JDK-8326663 SIGBUS）
function systemJavaFallbacks() {
  const out = []
  const exe = process.platform === 'win32' ? 'java.exe' : 'java'
  if (process.platform === 'darwin') {
    // 经 java_home 解析本机 JDK（避开 /usr/bin/java 安装存根弹窗）
    for (const args of [['-v', '21'], []]) {
      try {
        const home = execFileSync('/usr/libexec/java_home', args, { encoding: 'utf8' }).trim()
        if (home) out.push(path.join(home, 'bin', exe))
      } catch (e) {
        // 该版本/任意 JDK 不存在，忽略
      }
    }
  } else {
    // Windows/Linux：优先 JAVA_HOME，再退 PATH
    if (process.env.JAVA_HOME) out.push(path.join(process.env.JAVA_HOME, 'bin', exe))
    out.push(exe)
  }
  return out.filter((c, i) => out.indexOf(c) === i)
}

function createBackendDescriptor() {
  return {
    name: 'backend',
    requiresBindReady: true,
    eager: true,
    logName: 'backend',
    port: (ctx) => allocateBackendPort(ctx),
    fixedPort: true, // 注入给渲染层后不得漂移
    verifyReuse: async () => false, // Only supervise children created by this shell.
    health: (ctx, port, build) => probeBackendHealth(port, 5000, build,
      ctx.packaged ? undefined : () => probeBackend(port).then((result) => result.ours)),
    startupHealth: (ctx, port, build, launch) => probeBackendStartupHealth(port, 5000, build,
      () => probeBackendHealth(port, 5000, build,
        ctx.packaged ? undefined : () => probeBackend(port).then((result) => result.ours)),
      (paths, protocol) => { if (launch) { launch.coreReadPaths = paths; launch.coreContentProtocol = protocol } }),
    requestStop: async (_ctx, port, token) => {
      if (!token) return false
      const response = await requestBackendJson(port, '/api/desktop/shutdown', 5000, {
        method: 'POST', headers: { 'X-AWD-Backend-Control-Token': token }
      })
      return response?.status === 202
    },
    stopTimeoutMs: 45000,
    startTimeoutMs: (ctx) => (ctx.packaged ? 120000 : 60000),
    started: watchDatabaseNote,
    working: () => databaseCopying(),
    endedOnPurpose: (launch) => databaseStopped({ since: launch.startedAt }),
    prepare: async (ctx) => {
      if (fs.existsSync(jarPath(ctx))) return
      if (ctx.packaged) throw new Error(`bundled backend jar missing: ${jarPath(ctx)}`)
      await buildJar(ctx)
    },
    commands: (ctx) => [spec(ctx, ctx.packaged ? bundledJava(ctx) : (process.platform === 'win32' ? 'java.exe' : 'java'))],
    moreCommandsAfterFailure: (ctx) => (ctx.packaged ? systemJavaFallbacks().map((j) => spec(ctx, j)) : [])
  }
}

module.exports = {
  isReleaseBuild, spawnEnv, requestOwnedBackend,
  createBackendDescriptor, backendLayout, javaLaunchArgs, memoryArgs, LOW_MEMORY_ARGS,
  // Authenticated health-probe surface (backend-reuse-gate.test.js).
  probeBackend, probeBackendHealth, probeBackendStartupHealth, probeExternalBackendHealth, backendBuildId,
  // 端口链契约的可测面（port-chain-contract.test.js）
  DESKTOP_PORT_CHAIN, allocateBackendPort,
}
