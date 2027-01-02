// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const path = require('path')
const fs = require('fs')
const { spawn } = require('child_process')
const { findFreePort } = require('./service-manager')
const { resolveServiceRoot, libDirFor, appDirFor, guardedPythonEnv } = require('./pysvc-runtime')
const { isServiceExcluded } = require('./build-profile')

function pyBin(ctx) {
  return process.platform === 'win32'
    ? path.join(ctx.resourcesPath, 'python', 'python.exe')
    : path.join(ctx.resourcesPath, 'python', 'bin', 'python3.11')
}

function appDir(ctx) {
  return appDirFor(ctx, 'pptx-service')
}

function libDir(ctx) {
  return libDirFor(ctx, 'pptx-service')
}

function dataDir(ctx) {
  return path.join(ctx.dataDir, 'pptx')
}

// 刻意不注入任何 AI 密钥/模型 env：模型与密钥由 Java 侧 PptxTools 在每次请求的
// model_config 里下发（供应商、key、地址、文本/图像模型），启动期注入会立刻和用户在设置页
// 改的配置对不上，且写设置的接口另需 PPTX_SETTINGS_TOKEN（本仓从不设置，等于恒 403）。
// 详见 pptx-service/UPGRADE_CHECKBA.md 的 model_config 段。
function spawnEnv(ctx) {
  const env = {
    ...process.env,
    // 包内 Python 不写 .pyc：往已签名 .app 里落 __pycache__ 会破坏签名封印（问题 91）
    PYTHONDONTWRITEBYTECODE: '1',
    ...guardedPythonEnv(ctx, libDir(ctx)),
    PPTX_DATA_DIR: dataDir(ctx),
    // banana-slides 0.4.0 起监听端口读 BACKEND_PORT（0.1 读 PORT）——两个都传，升降级均可用
    PORT: String(ctx.ports['pptx-service']),
    BACKEND_PORT: String(ctx.ports['pptx-service']),
    FLASK_ENV: 'production'
  }
  // 本地 MinerU 动态端口 + 云端兜底默认关闭（设计 §2.4 出网收口；可用 env 显式放开）
  if (ctx.ports['mineru-service']) {
    env.MINERU_LOCAL_URL = 'http://127.0.0.1:' + ctx.ports['mineru-service']
  }
  if (!env.MINERU_FORCE_CLOUD) {
    env.MINERU_FORCE_CLOUD = process.env.CHECKBA_MINERU_FORCE_CLOUD || '0'
  }
  return env
}

// alembic 迁移异步跑：spawnSync 会冻住 Electron 主进程（macOS 上系统据此判定应用
// 无响应，首启弹「强制退出」），改成 spawn + Promise 等 exit，语义不变
// （status!=0 报错、stderr 截断到 2000 字符）
function runAlembicUpgrade(ctx) {
  return new Promise((resolve, reject) => {
    const proc = spawn(pyBin(ctx), ['-m', 'alembic', '-c', path.join(appDir(ctx), 'alembic.ini'), 'upgrade', 'head'], {
      cwd: appDir(ctx),
      env: require('../awd-home').childEnv(spawnEnv(ctx), ctx.awdHome),
      stdio: ['ignore', 'ignore', 'pipe']
    })
    let stderr = ''
    proc.stderr.on('data', (d) => { stderr = (stderr + d.toString()).slice(-2000) })
    proc.once('error', reject)
    proc.once('exit', (code) => {
      if (code === 0) resolve()
      else reject(new Error(`pptx alembic migration failed: ${stderr}`))
    })
  })
}

function backendSaysInUse(ctx, packId) {
  const port = ctx.ports && ctx.ports.backend
  if (!port) return Promise.resolve(false) // no backend in this process: nothing can be using the service through it
  return new Promise((resolve) => {
    // dev-board#2446: the backend admits main-process callers only with the per-launch credential.
    const { TOKEN_HEADER, LAUNCH_TOKEN } = require('./backend-access-token')
    const headers = { [TOKEN_HEADER]: LAUNCH_TOKEN }
    const req = require('http').get({ host: '127.0.0.1', port, path: `/api/packs/${packId}/in-use`, headers, timeout: 3000 }, (res) => {
      let body = ''
      res.setEncoding('utf8')
      res.on('data', (c) => { body += c })
      res.on('end', () => { try { resolve(JSON.parse(body).inUse !== false) } catch (e) { resolve(true) } })
    })
    req.on('timeout', () => { req.destroy(); resolve(true) })
    req.on('error', () => resolve(true))
  })
}

function createPptxDescriptor() {
  return {
    name: 'pptx-service',
    eager: false, // starts on first use, stops when idle (service-ensure.js / service-idle.js, dev-board#2226)
    logName: 'pptx-service',
    // 0.38.0 起 pptx 也是可选组件（设计 §3）：runtime pack 没装就不启动，
    // AI 侧的 pptx_* 工具会发 component_required 引导下载，而不是报「稍后重试」。
    // clean 档位（企业洁净版）不含 pptx-service：旧版本装过的 pack 留在盘上也不启动（dev-board#1941）
    // dev-board#2266: the service restarts when its pack is upgraded (service-manager restartIfPackChanged)
    packRoot: (ctx) => resolveServiceRoot(ctx, 'pptx-service'),
    // dev-board#2266: the backend says whether a deck/export/conversion is running on this service; a restart onto
    // an upgraded pack waits until it is idle. Unreachable backend = treat as busy (the next check retries).
    inUse: (ctx) => backendSaysInUse(ctx, 'pptx-runtime'),
    enabled: (ctx) => !isServiceExcluded('pptx-service') && (!ctx.packaged || !!resolveServiceRoot(ctx, 'pptx-service')),
    // dev 态不 spawn（commands 返回空）：沿用现状——docker compose 起在 5001，复用检测直接 reuse
    port: async (ctx) => {
      if (process.env.CHECKBA_PPTX_PORT) return Number(process.env.CHECKBA_PPTX_PORT)
      // dev 态固定 5001（对齐 application.yml 默认值与 docker 映射）；打包态动态挑空闲端口
      return ctx.packaged ? findFreePort() : 5001
    },
    // dev-board#2226: measured on a 2-core 8 GB Windows machine, 28 s after the migration it was still importing
    startTimeoutMs: () => 90000,
    prepare: async (ctx) => {
      if (!ctx.packaged) return
      fs.mkdirSync(dataDir(ctx), { recursive: true })
      // SQLite schema 迁移（alembic.ini/migrations 随 app 源码打包；env.py 经 create_app
      // 读 PPTX_DATA_DIR，迁移与运行落同一个库）
      await runAlembicUpgrade(ctx)
    },
    commands: (ctx) => {
      if (!ctx.packaged) return [] // dev 态只做复用检测，不自行 spawn
      return [{
        cmd: pyBin(ctx),
        args: [path.join(appDir(ctx), 'app.py')],
        env: spawnEnv(ctx),
        cwd: dataDir(ctx)
      }]
    }
  }
}

module.exports = { createPptxDescriptor, backendSaysInUse }
