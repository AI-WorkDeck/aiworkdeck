// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const path = require('path')
const fs = require('fs')
const { findFreePort } = require('./service-manager')
const { resolveServiceRoot, libDirFor, guardedPythonEnv } = require('./pysvc-runtime')
const { isServiceExcluded } = require('./build-profile')
const { backendSaysInUse } = require('./pptx-service')

function pyBin(ctx) {
  return process.platform === 'win32'
    ? path.join(ctx.resourcesPath, 'python', 'python.exe')
    : path.join(ctx.resourcesPath, 'python', 'bin', 'python3.11')
}

function libDir(ctx) {
  return libDirFor(ctx, 'mineru-service')
}

function modelsDir(ctx) {
  return path.join(ctx.dataDir, 'models', 'mineru')
}

function workDir(ctx) {
  return path.join(ctx.dataDir, 'mineru')
}

function spawnEnv(ctx) {
  return {
    ...process.env,
    // 包内 Python 不写 .pyc：往已签名 .app 里落 __pycache__ 会破坏签名封印（问题 91）
    PYTHONDONTWRITEBYTECODE: '1',
    ...guardedPythonEnv(ctx, libDir(ctx)),
    MINERU_DEVICE_MODE: 'cpu',
    MINERU_MODEL_SOURCE: 'modelscope',
    // 模型缓存与配置定位（前置校证 P2，与 ModelManager 下载侧完全一致）
    MODELSCOPE_CACHE: modelsDir(ctx),
    HF_HOME: path.join(modelsDir(ctx), 'hf'),
    MINERU_TOOLS_CONFIG_JSON: path.join(modelsDir(ctx), 'mineru.json')
  }
}

// modelManager 由 main.js 注入：模型未下载时不启动（组件管理页下载后再拉起）
function createMineruDescriptor(modelManager) {
  return {
    name: 'mineru-service',
    eager: false, // starts on first use, stops when idle (service-ensure.js / service-idle.js, dev-board#2226)
    logName: 'mineru-service',
    // 运行时 pack 与模型两个门都要过：模型在但 lib 不在，spawn 出去只会 ModuleNotFoundError
    // dev-board#2266: the service restarts when its pack is upgraded (service-manager restartIfPackChanged)
    packRoot: (ctx) => resolveServiceRoot(ctx, 'mineru-service'),
    // Work running in the backend on this service: no restart onto a new pack and no idle stop until it is done.
    inUse: (ctx) => backendSaysInUse(ctx, 'mineru-runtime'),
    enabled: (ctx) => !isServiceExcluded('mineru-service') && (!ctx.packaged
      || (!!resolveServiceRoot(ctx, 'mineru-service') && modelManager.isInstalled('mineru-models'))),
    port: async (ctx) => {
      if (process.env.CHECKBA_MINERU_PORT) return Number(process.env.CHECKBA_MINERU_PORT)
      // dev 态固定 8001（对齐 docker-compose 映射）；打包态动态挑空闲端口
      return ctx.packaged ? findFreePort() : 8001
    },
    // Windows: a scan leaves a worker process (about 315 MB) that outlives the service (dev-board#2226).
    // taskkill needs longer than the usual 3 s on a slow machine; if the parent were killed first, the worker would stay.
    stopTree: true,
    ...(process.platform === 'win32' ? { stopTimeoutMs: 10000 } : {}),
    // 模型加载慢（CPU 首启可达分钟级）
    startTimeoutMs: () => 180000,
    prepare: async (ctx) => {
      if (!ctx.packaged) return
      fs.mkdirSync(workDir(ctx), { recursive: true })
    },
    commands: (ctx) => {
      if (!ctx.packaged) return [] // dev 态只做复用检测（docker 起在 8001），不自行 spawn
      return [{
        cmd: pyBin(ctx),
        args: ['-m', 'mineru.cli.fast_api', '--host', '127.0.0.1', '--port', String(ctx.ports['mineru-service'])],
        env: spawnEnv(ctx),
        cwd: workDir(ctx)
      }]
    }
  }
}

module.exports = { createMineruDescriptor }
