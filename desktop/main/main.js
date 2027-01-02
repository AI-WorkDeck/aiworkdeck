// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const path = require('path')
const { app, BrowserWindow, BrowserView, webContents, ipcMain, shell, desktopCapturer, screen, clipboard, Menu, globalShortcut, nativeTheme, powerMonitor, powerSaveBlocker, dialog } = require('electron')
const { createServiceManager } = require('./services/service-manager')
const { BackendSupervisor } = require('./services/backend-supervisor')
const { withDatabaseNote, databaseStopped } = require('./services/database-note')
const { createBackendDescriptor } = require('./services/backend-service')
const { createPptxDescriptor } = require('./services/pptx-service')
const { createMineruDescriptor } = require('./services/mineru-service')
const { createKokoroDescriptor } = require('./services/kokoro-service')
const { createAsrDescriptor } = require('./services/asr-service')
const { createModelManager } = require('./services/model-manager')
const { initLocalFileService } = require('./file-service')
const { createBrowserViewRegistry } = require('./browser-views')
const { createClipboardPoller, startChangeCounter } = require('./clipboard-watch')
const { relaunchApp } = require('./relaunch')

// 单实例锁：必须在文件最开头、任何 app.whenReady()/服务拉起逻辑之前拿。
//
// 没有这把锁时，双击启动两次会各自独立走到 whenReady() 之后的
// services.allocatePorts() → services.startEager()，两个进程都对着同一个
// 数据目录（H2 单机库）各起一套 Java 后端——真正撞上这条路径的不是
// "端口已被占用"那么简单（后面 backend-service.js 的端口链 + isOurBackend 复用探测
// 本来就处理得了这种情况），而是两种更窄的时序竞态：① 首启瞬间两个进程的
// allocateBackendPort() 几乎同时跑，各自 canBind() 探测到同一个端口"当下空闲"就都
// 选中它，等真正 spawn 时后一个才会撞见占用；② isOurBackend() 探测自家后端时用的
// 1.5s 超时，在 JVM 刚起、Spring 还在做上下文刷新、响应不过来的窗口期会被误判成
// "陌生进程占用"，进而降级到端口链下一档另起一套全新后端。requestSingleInstanceLock
// 直接把第二个进程在此拦停、退出，让它永远走不到 whenReady()，上面两种竞态都无从
// 发生——不修 allocateBackendPort/isOurBackend 本身（那是复用逻辑，另一类问题）。
// 隔离实例（AWD_HOME，问题 20）：userData 必须在拿锁之前定好——锁按 userData 判重。
require('./awd-home').applyUserData(app)
const singleInstanceLock = app.requestSingleInstanceLock()
if (!singleInstanceLock) {
  app.quit()
  return
}

// NSIS may still be replacing files after a very fast manual reopen.
if (app.isPackaged && process.platform === 'win32' && require('./services/full-update').deferWindowsLaunch(require('./awd-home').dataDir(), undefined, () => {
  const { t: langT } = require('./app-language')
  require('electron').dialog.showErrorBox(
    langT({ zh: '[[brand]] 更新仍在进行', en: '[[brand]] Update Still in Progress' }),
    langT({
      zh: '安装过程超过预期，请检查正在运行的安装程序后再打开应用。',
      en: 'Installation is taking longer than expected. Check the running installer before reopening the app.'
    })
  )
}, require('./open-paths').pathsFromArgv(process.argv))) {
  app.exit(0)
  return
}

// clean 包：拼写检查词典下载不出本机（dev-board#1941 / #2225）。必须在任何 session 创建前挂上。
require('./services/build-profile').guardSpellcheckDictionaryDownloads(app)

// BUG-28：Chromium 内置 PDF 查看器的「更多」菜单（Two page view / Annotations /
// Document properties）字符串来自 Chromium 自己那份 .pak 本地化资源，只认启动期
// 的 --lang 开关，运行期用 IPC 通知改不动它，必须在 app ready 之前设好。
// **只在落盘文件里有明确语言时才追加**：新装机没有 app-language.json，这时
// 不能调 getAppLanguage()——ready 之前 app.getLocale() 返回空串，它会猜成 en-US
// 并写进缓存，中文系统首次启动整个界面变英文（J1 复核抓到的阻断级回归）。
// 没有落盘语言就什么都不追加，Chromium 按系统语言选 .pak，与系统一致即可；
// 渲染层启动后同步过来的语言下次启动生效。
{
  const startupLang = require('./app-language').getPersistedAppLanguage()
  if (startupLang) app.commandLine.appendSwitch('lang', startupLang)
}
// PDF 查看器的墨迹批注不落盘，启动期关掉（dev-board#1969，见 chromium-features.js）
require('./chromium-features').applyChromiumSwitches(app)
// WebRTC 不在网卡上开端口，免得 macOS 防火墙弹「<应用名> Helper 想接受传入连接」（见 webrtc-policy.js）
const webrtcPolicy = require('./webrtc-policy')
webrtcPolicy.installWebRtcPolicy(app)

const DEV_SERVER_URL = process.env.CHECKBA_DEV_SERVER_URL || 'http://localhost:5173'
const IS_DEV = process.env.AIWORKDECK_DESKTOP_DEV === '1'

// 主进程自己的事件日志：<数据目录>/logs/desktop.log，JSONL 一行一条
// （格式与路径都与 update-service 的 update.log 同源，不另起一套日志体系）。
// 存在的理由是 dev-board#602：应用整体消失时，主进程这一侧一个字都没留下，
// 事后只能去翻 macOS 统一日志反推。
function logDesktopEvent(type, data) {
  const evt = { ts: new Date().toISOString(), type, ...data }
  try {
    const dir = path.join(require('./awd-home').dataDir(), 'logs')
    require('fs').mkdirSync(dir, { recursive: true })
    require('fs').appendFileSync(path.join(dir, 'desktop.log'), JSON.stringify(evt) + '\n')
  } catch (e) { /* 日志失败不阻断任何流程 */ }
}

// 主进程的全局兜底（dev-board#602）。此前 desktop/main 与 desktop/preload 全树没有任何
// uncaughtException/unhandledRejection 处理器——drawio-server.js 的注释早就自证过这条路径
// 会让整个应用无提示消失，断网时更是凭空多出大量异步错误源（更新检查、账户同步等）。
// 纪律：只记账 + console.error，**明确不退出、不弹 dialog**——断网时这类错误成片出现，
// 弹框会连环弹，退出则正是本卡要消灭的那个症状。
process.on('uncaughtException', (err) => {
  console.error('[main] uncaughtException', err)
  logDesktopEvent('uncaught-exception', {
    message: String((err && err.message) || err),
    stack: String((err && err.stack) || '')
  })
})
process.on('unhandledRejection', (reason) => {
  console.error('[main] unhandledRejection', reason)
  logDesktopEvent('unhandled-rejection', {
    message: String((reason && reason.message) || reason),
    stack: String((reason && reason.stack) || '')
  })
})

function escapeHtml(s) {
  return String(s || '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#039;')
}

let backendSupervisor = null
let backendStartupFailed = false
/** @type {BrowserWindow | null} */
let mainWindow = null
let mainWindowRecovery = null
// mac activate 可能早于异步服务启动完成；首窗统一由启动链创建。
let mainWindowStartupReady = false
// 主窗口在后端端口分配后就创建（不等后端就绪），页面先显示启动页；
// 这段时间里发往本机后端的请求由 backend-request-gate 暂扣，后端启动链结束再放行。
let backendBooting = false
let services = null
let modelManager = null
let updateService = null
let fullUpdate = null
let updateRestartRequested = false
let quitInProgress = false
// 首启进度窗的引用。0.38.0 起首启不再解压 pysvc（四个 Python 服务改走 native pack），
// 这里只剩「等本机服务起来」这一段的兜底；当前没有创建它的路径，保留是为了
// retireFirstLaunchSplash 的调用点不必跟着分支。
let firstLaunchSplash = null

// 启动链失败也必须留下可查询的终态；只有拥有 child 的管理器才允许恢复。
function configureBackendSupervision(startupFailed = false) {
  backendStartupFailed = startupFailed
  if (backendSupervisor || !services) return
  if (startupFailed && (!services.isOwned('backend') || !services.ports.backend)) return
  backendSupervisor = new BackendSupervisor(services, (snapshot, verifiedLaunch) => {
    const health = withDatabaseNote(snapshot)
    if (health.ok && verifiedLaunch) recordBackendBoot(true, verifiedLaunch)
    if (health.ok && verifiedLaunch) ownAiAccounts().backendReady().catch((e) => console.error('[own-ai]', e.code || e.name))
    logDesktopEvent('backend-health', snapshot)
    for (const window of BrowserWindow.getAllWindows()) {
      if (!window.isDestroyed()) window.webContents.send('checkba:backend-health-changed', health)
    }
  }, {
    onStartupFailure: (launch, reason) => recordBackendBoot(false, launch, reason),
    // The cloud connection may have died without a sign while the computer slept; have the backend rebuild it now.
    onResume: () => require('./services/backend-service').requestOwnedBackend(services, 'POST', '/api/desktop/resumed')
  })
  backendSupervisor.bindPowerMonitor(powerMonitor)
  if (startupFailed) backendSupervisor.publish('failed', 'startup-failed')
  backendSupervisor.start()
}

function getBackendHealth() {
  return withDatabaseNote(backendSupervisor?.getHealth() || {
    state: backendStartupFailed ? 'failed' : 'starting', ok: false, owned: false, attempts: 0,
    reason: backendStartupFailed ? 'startup-failed' : '', updatedAt: Date.now()
  })
}

// Bind the verdict to the overlay actually used by this owned launch. A background
// update may already have activated a different overlay while Spring was starting.
function recordBackendBoot(ok, launch, reason = '') {
  if (!launch?.bootOverlay || launch.bootRecorded) return { reverted: false }
  // 启动中途被退出/强杀（SIGTERM → before-quit → stopAll）：后端是我们自己停的，不是补丁坏了（问题 21）
  if (!ok && services?.closing) return { reverted: false }
  // The backend ended because the database could not be copied first: not the overlay's fault (dev-board#3130).
  if (!ok && databaseStopped({ since: launch.startedAt })) return { reverted: false }
  launch.bootRecorded = true
  try {
    const overlay = require('./services/overlay')
    const { context, current } = launch.bootOverlay
    const active = overlay.readCurrent(context)
    if (active?.version !== current?.version || JSON.stringify(active?.components) !== JSON.stringify(current?.components)) {
      return { reverted: false }
    }
    if (ok) { overlay.markBootOk(context); return { reverted: false } }
    if (!active) return { reverted: false }
    const result = overlay.noteBackendBootFailure(context)
    updateService?.logEvent(result.reverted ? 'reverted' : 'boot-failure', { message: reason })
    return result
  } catch (e) { console.error('[overlay]', e); return { reverted: false } }
}

// 增量更新（docs/INCREMENTAL_UPDATE_DESIGN.md）：overlay 上下文——三个 seam
// （backend jar / h5 / zetaoffice 壳层）与 update-service 共用
function overlayCtx() {
  return {
    packaged: app.isPackaged,
    dataDir: require('./awd-home').dataDir(),
    appVersion: app.getVersion()
  }
}

// 内嵌浏览器面板的 BrowserView 注册表（记账与生命周期见 ./browser-views.js）。
// 面板卸载只是 detach，标签关闭才 destroy——切标签不再把网页连根拔掉。
const views = createBrowserViewRegistry({
  createView: (id) => makeBrowserView(id),
  getWindow: () => mainWindow,
})

/** 每个 view 当前是否用移动端 UA（面板重新挂载时要照实回填工具栏按钮） @type {Map<string, boolean>} */
const viewMobileUA = new Map()

let clipboardWatchTimer = null
let lastClipboardText = ''

// checkba:fs-read-file 的读取授权表。渲染层可能被注入脚本控制（markdown v-html 等），
// 路径黑名单挡不住 <数据目录>/local.mv.db、~/Library、~/Documents 这些真正要害的位置，
// 因此改为只读主进程登记过的路径——登记只发生在用户自己复制文件时，渲染层无法凭空构造。
/** @type {Set<string>} */
const grantedReadPaths = new Set()

// 登记 realpath：读取时同样按 realpath 比对，符号链接指向别处也不会因为字符串不同而绕过。
function grantReadPath(p) {
  try {
    grantedReadPaths.add(require('fs').realpathSync(p))
  } catch (e) {
    // 路径不存在/不可达，不登记
  }
}

/** @type {BrowserWindow | null} */
let ocrSelectWin = null
let ocrSelectWinBound = false
let ocrEscShortcutBound = false

function emitClipboard(text, source) {
  try {
    if (clipboardCapturePaused === true) return
    // 原文照存，只用 trim() 判空：首尾空白可能是表格空列或缩进
    const t = String(text || '')
    if (!t.trim()) return
    // 同步轮询指纹：copy/cut 键监听推送过的文本，轮询 watcher 不再重复推送
    lastClipboardFingerprint = 'TXT_' + t
    if (mainWindow) {
      mainWindow.webContents.send('checkba:clipboard-copied', {
        type: 'TEXT',
        text: t,
        ts: Date.now(),
        source: source || 'system'
      })
    }
  } catch (e) {
    // ignore
  }
}

function closeOcrSelectWin() {
  if (!ocrSelectWin) return
  try {
    if (!ocrSelectWin.isDestroyed()) ocrSelectWin.close()
  } catch (e) {
    // ignore
  }
  ocrSelectWin = null
  // 解除跟随监听：否则每次截图都会叠加一个 move/resize 监听器
  if (ocrSelectWinBound && mainWindow) {
    try {
      mainWindow.removeListener('move', syncOcrSelectWinBounds)
      mainWindow.removeListener('resize', syncOcrSelectWinBounds)
    } catch (e) {
      // ignore
    }
  }
  ocrSelectWinBound = false
  // 兜底：关闭覆盖窗后解除全局 ESC（避免影响正常使用）
  try {
    if (ocrEscShortcutBound) {
      globalShortcut.unregister('Escape')
      ocrEscShortcutBound = false
    }
  } catch (e) {
    // ignore
  }
}

function restoreViewsVisibility() {
  try {
    views.restoreVisibility()
  } catch (e) {
    // ignore
  }
}

// 记录上一次剪贴板内容指纹，防止重复推送
let lastClipboardFingerprint = ''
// 首个 tick 只记指纹不推送：启动前就躺在剪贴板里的内容（尤其图片）不算“新复制”，
// 否则每次重启应用都会把同一张图再入库一次
let clipboardPrimed = false
// macOS 剪贴板变更序号读取器（dev-board#869，见 clipboard-watch.js）
let clipboardChangeCounter = null
// 用户在剪贴板面板里「暂停记录」（dev-board#1713）：持久化在 prefs，启动时不起轮询。
// 默认暂停：只有用户点过「开始记录」（存为 false）才采集（dev-board#1979）
const CLIPBOARD_PAUSED_PREF = 'clipboardCapturePaused'
// null = 还没读过 prefs（首次 startClipboardWatcher 时读）
let clipboardCapturePaused = null

function sendClipboardCopied(payload) {
  if (mainWindow) {
    mainWindow.webContents.send('checkba:clipboard-copied', { ...payload, ts: Date.now(), source: 'system' })
  }
}

const clipboardPoller = createClipboardPoller({
  clipboard,
  getChangeCount: () => (clipboardChangeCounter ? clipboardChangeCounter.get() : null),
  fingerprint: {
    get: () => lastClipboardFingerprint,
    set: (fp) => { lastClipboardFingerprint = fp },
  },
  onImage: (dataUrl) => {
    console.log('[Clipboard] Image detected, size:', dataUrl.length)
    sendClipboardCopied({ type: 'IMAGE', data: dataUrl })
  },
  // 渲染层读不了任意本地路径：只推路径，并登记读取授权，前端再经 checkba:fs-read-file 取内容
  onFile: (filePath) => {
    grantReadPath(filePath)
    sendClipboardCopied({ type: 'FILE', filePath })
  },
  onText: (text) => emitClipboard(text, 'system'),
})

function startClipboardWatcher() {
  if (clipboardCapturePaused === null) {
    // 系统级采集须用户在剪贴板面板里明确开启（dev-board#1979）：没存过选择 = 不记录。
    try { clipboardCapturePaused = getPrefs().get(CLIPBOARD_PAUSED_PREF, true) !== false } catch (e) { clipboardCapturePaused = true }
  }
  if (clipboardWatchTimer || clipboardCapturePaused) return
  clipboardPrimed = false
  if (!clipboardChangeCounter) clipboardChangeCounter = startChangeCounter()

  // 系统级：轮询剪贴板内容变化
  clipboardWatchTimer = setInterval(async () => {
    const timer = clipboardWatchTimer
    try {
      const completed = await clipboardPoller.tick(!clipboardPrimed)
      if (completed && clipboardWatchTimer === timer) clipboardPrimed = true
    } catch (e) {
      // ignore
    }
  }, 1000)
}

function stopClipboardWatcher() {
  clipboardPoller.cancel()
  if (clipboardChangeCounter) {
    clipboardChangeCounter.stop()
    clipboardChangeCounter = null
  }
  if (!clipboardWatchTimer) return
  clearInterval(clipboardWatchTimer)
  clipboardWatchTimer = null
}

function attachCopyListener(webContents, sourceLabel) {
  if (!webContents || webContents.__checkbaCopyBound) return
  webContents.__checkbaCopyBound = true
  webContents.on('before-input-event', (_event, input) => {
    try {
      if (!input || input.type !== 'keyDown') return
      const key = (input.key || '').toLowerCase()
      const isCopy = key === 'c' && (input.control || input.meta)
      const isCut = key === 'x' && (input.control || input.meta)
      if (!isCopy && !isCut) return
      // 等系统完成 copy/cut 后再读剪贴板（避免读取到旧值）
      setTimeout(async () => {
        try {
          const text = await clipboard.readText()
          if (webContents.isDestroyed()) return
          // 同值复制也须使迟到的轮询结果失效；轮询自己的 onText 不走此入口。
          clipboardPoller.cancel()
          emitClipboard(text, sourceLabel || (isCopy ? 'copy' : 'cut'))
        } catch (e) {
          // ignore
        }
      }, 40)
    } catch (e) {
      // ignore
    }
  })
}

// 下载弹「另存为」对话框的监听器：挂在 session 上，跟 attachCopyListener 一样用
// 一个标记位去重。macOS 下关主窗口不退出应用（见下方 window-all-closed），用户可以
// 反复点 Dock 图标触发 createMainWindow() 重开窗口——mainWindow.webContents.session
// 默认走的是共享的 session.defaultSession，不去重的话每 reopen 一次就多挂一个
// will-download 监听器，永久累积、从不释放，重开够多次会打出
// MaxListenersExceededWarning，且以后每次下载都会把已经死掉的旧回调重复触发一遍。
// BUG-34：导出 PDF 的存盘对话框默认开在这份文档所在的目录——渲染层
// （LibreOfficeEditor.vue 的 exportPdf）导出前经 fs:setNextExportSource 报一次源文件
// 绝对路径，will-download 一次性消费掉，不影响其它下载（见 main/export-download.js）。
let nextExportSource = null
// 插件导出（files.download）的登记表：每次一条 { token, filename, dir }，will-download 按文件名认领，见 main/export-download.js
const expectedDownloads = []

function attachDownloadListener(session) {
  if (!session || session.__checkbaDownloadBound) return
  session.__checkbaDownloadBound = true
  session.on('will-download', (event, item, webContents) => {
    // 复敏映射（.awd-recovery）另存为落在固定目录，其它下载沿用系统默认目录。
    // 裸文件名当 defaultPath 时对话框开在「上次用过的目录」，复敏文件因此会落进
    // 无关目录（真机上是「7-常用图片」）——它是密钥材料，必须与脱敏副本分开放。
    const lang = require('./app-language')
    const recoveryPath = require('./recovery-download').recoveryDefaultPath(item.getFilename(), {
      documentsDir: (() => { try { return app.getPath('documents') } catch (e) { return '' } })(),
      language: lang.getAppLanguage()
    })
    // 一次性消费：读出来立刻清空，否则下一次跟导出无关的下载会被上一次的目录带偏。
    const sourceFilePath = nextExportSource
    nextExportSource = null
    const exportDownload = require('./export-download')
    const expected = exportDownload.claimExpectedDownload(expectedDownloads, item.getFilename())
    const downloadFolder = expected && expected.dir ? { dir: expected.dir, filename: expected.filename } : null
    let fallbackDir = null
    if (expected && !downloadFolder) {
      for (const kind of ['downloads', 'desktop']) {
        try {
          const candidate = app.getPath(kind)
          if (candidate && path.isAbsolute(candidate) && require('fs').statSync(candidate).isDirectory()) {
            fallbackDir = candidate
            break
          }
        } catch (e) { /* try next */ }
      }
    }
    // Set options for the save dialog
    item.setSaveDialogOptions({
      title: lang.t({ zh: '保存文件', en: 'Save File' }),
      // 复敏映射固定目录 > 导出源文件所在目录 > 插件导出指定目录 > 插件导出下载/桌面目录（避开项目数据室） > 裸文件名
      defaultPath: exportDownload.exportDefaultPath({ filename: item.getFilename(), recoveryPath, sourceFilePath, downloadFolder, fallbackDir })
    })
    // 存盘真正完成（或取消/失败）时告诉渲染层——导出成功提示要等这一刻，不能在
    // 对话框刚弹出时就说「已导出」。
    exportDownload.reportDownloadDone(item, webContents, expected && expected.token)
    // Note: If item.setSavePath() is NOT called, Electron implicitly shows the dialog
    // (unless global "Always ask..." is disabled, but setSaveDialogOptions helps hint it).
    // To strictly FORCE it, we would need to check existing configuration, but usually this is enough.
  })
}

// BUG-34：渲染层导出 PDF 前报一次源文件的绝对路径（fs:setNextExportSource）。目录由
// 主进程用平台的 path.dirname 取（Windows 反斜杠路径在渲染层截不对）。不是字符串一律
// 当没收到，不能把 undefined/对象拼进 path 崩主进程。
ipcMain.handle('fs:setNextExportSource', (_evt, { filePath } = {}) => {
  nextExportSource = (typeof filePath === 'string' && filePath) ? filePath : null
})

// 插件导出前报一次项目根目录与即将下载的文件名，登记这次下载并返回 token（完成回报带上它）。
// 目录只收已存在的绝对目录，否则当没收到（对话框退回系统默认目录，登记照样有效）。
// 目录由后端按项目 localRoot 解析，这里不信任、再核一次。ok 表示目录是否被采用。
ipcMain.handle('fs:setNextDownloadFolder', (_evt, { dirPath, filename } = {}) => {
  if (typeof filename !== 'string' || !filename || filename !== path.basename(filename)) return { ok: false }
  let dir = null
  if (typeof dirPath === 'string' && dirPath && path.isAbsolute(dirPath)) {
    try { if (require('fs').statSync(dirPath).isDirectory()) dir = path.resolve(dirPath) } catch (e) { dir = null }
  }
  const token = require('./export-download').expectDownload(expectedDownloads, { filename, dir })
  return { ok: !!dir, token }
})

// 存完之后的「打开 / 在访达中显示」：只认本进程记下的已完成存盘路径（export-download.js）。
ipcMain.handle('fs:actOnSavedDownload', (_evt, { action, path: filePath } = {}) => {
  return require('./export-download').actOnSavedDownload(action, filePath, { shell })
})

// 毛玻璃窗口（dev-board#2764）：能不能透、何时必须转实底都在 window-glass.js。
const windowGlass = require('./window-glass').createWindowGlass({
  platform: process.platform,
  release: require('node:os').release(),
  nativeTheme,
  powerMonitor,
  execFile: require('node:child_process').execFile,
  prefs: () => getPrefs(),
  enabled: !!require('./brand').brand.theme?.glass,
  // 取值与 the brand folder's palette.json 的 roles.light.bg / roles.dark.bg 一致。
  solidColour: () => require('./brand').brand.palette[nativeTheme.shouldUseDarkColors ? 'dark' : 'light'].bg,
  getWindow: () => mainWindow,
  onChange: (state) => {
    syncTitleBarOverlay()
    if (mainWindow && !mainWindow.isDestroyed()) mainWindow.webContents.send('checkba:glass-state', state)
  },
})

// 原生外观：把渲染层的主题 mode 写进 nativeTheme。
// 'system' 必须原样传下去而不是自己解析成 light/dark——themeSource 一旦被设成
// 非 'system'，Electron 会把**所有渲染进程**的 prefers-color-scheme 钉死成那个
// 值，渲染层的 matchMedia 就永远读不到真实系统设置了（appTheme.js 依赖它）。
function applyNativeTheme(mode) {
  // 只有浅色的品牌（features.darkMode: false）恒为浅色，也不跟随系统
  const m = require('./brand').brand.features.darkMode !== false && ['light', 'dark', 'system'].includes(mode) ? mode : 'light'
  try { nativeTheme.themeSource = m } catch (e) { /* ignore */ }
  // Windows 右上角原生窗控不归 CSS 管，得跟着主题另推一次（dev-board#865）
  syncTitleBarOverlay()
  try { return { systemDark: !!nativeTheme.shouldUseDarkColors } } catch (e) { return { systemDark: false } }
}

function readMainWindowState() {
  try { return getPrefs().get(require('./window-state').PREF_KEY, null) } catch (e) { return null }
}

function saveMainWindowState() {
  try {
    if (!mainWindow || mainWindow.isDestroyed()) return
    const ws = require('./window-state')
    getPrefs().set(ws.PREF_KEY, ws.captureWindowState(mainWindow))
  } catch (e) { /* 记不住不影响退出 */ }
}

function createMainWindow() {
  // 启动链、Dock 激活共用此入口，不能覆盖仍在使用的主窗引用（#455）。
  if (mainWindow && !mainWindow.isDestroyed()) return mainWindow
  // 后端实际端口（打包态默认 5269，冲突自动降级，见 backend-service.js 端口链）。
  // 经 additionalArguments 同步注入 preload → window.checkbaDesktop.apiBaseUrl，
  // 渲染层 api.js 优先读它，取代原先写死的 9696。
  const backendPort = (services && services.ports && services.ports.backend)
    || Number(process.env.CHECKBA_BACKEND_PORT || (app.isPackaged ? require('./brand').brand.ids.ports[0] : 9696))
  // 出生尺寸夹在显示器工作区内（dev-board#459）：工作区窄于 1400x900 的屏上，
  // 裸常量会让窗口一出生就比屏幕大，只能靠「窗口 → 缩放」救回来。
  // workAreaSize 已经扣掉菜单栏/Dock，不要再自行减。
  const workArea = screen.getPrimaryDisplay().workAreaSize
  // 记住上次的大小 / 位置 / 最大化（问题 18）；记录不在任何显示器上时退回默认尺寸
  const restored = require('./window-state').restoreWindowOptions(
    readMainWindowState(), screen.getAllDisplays(),
    { width: Math.min(1400, workArea.width), height: Math.min(900, workArea.height) })
  mainWindow = new BrowserWindow({
    ...restored.bounds,
    // Q28 / X-S10：再窄顶栏连紧凑形态都放不下（工作台开关压到语言选择上）。
    minWidth: 760,
    minHeight: 520,
    icon: require('./brand').appIconPath(),
    // 首屏白闪修复（dev-board#731）：Electron 默认白底，页面加载完成前会露出。
    // 底色与毛玻璃材质都由 window-glass.js 给。
    ...windowGlass.windowOptions(),
    // 无边框：窗口控件并进渲染层已有的 .project-header（42px），系统标题栏不再单占
    // 一条。设计见 docs/superpowers/specs/2026-08-16-desktop-chrome-and-command-menu.md。
    titleBarStyle: 'hidden',
    // mac：精确摆位，13 + 14/2 = 20 = 42px 顶栏的垂直中心。
    // 不用 hiddenInset——那个按系统默认标题栏高度摆，压不准我们的 42px。
    ...(process.platform === 'darwin' ? { trafficLightPosition: { x: 18, y: 13 } } : {}),
    // mac：窗口不是 key 时第一下真实点击也进网页。默认 false 会把这一下吞成「激活窗口」，
    // 顶栏截图按钮、框选后的「识别」都要点两下（tutorial-series#154）。其它平台忽略此项。
    acceptFirstMouse: true,
    // win：原生最小化/最大化/关闭覆盖在右上角，高度对齐顶栏
    // 配色随主题，运行中切换由 syncTitleBarOverlay 接手（dev-board#865）
    ...(process.platform === 'win32'
      ? { titleBarOverlay: titleBarOverlayFor(nativeTheme.shouldUseDarkColors) }
      : {}),
    webPreferences: {
      preload: path.join(__dirname, '../preload/preload.js'),
      additionalArguments: [
        '--checkba-api-base=http://127.0.0.1:' + backendPort,
        '--checkba-system-memory=' + require('node:os').totalmem(),
        '--checkba-native-docx-max-bytes=' + (process.platform === 'darwin' && process.env?.AWD_EDITOR_ENGINE === 'lok' ? 64 * 1024 * 1024 : 0),
        // ARM 版 Windows（Mac 虚拟机）转译运行时启动看门狗已放宽 8 倍（dev-board#340），
        // 渲染层的等待死线要跟着放大，否则前端仍按 90 秒判超时（dev-board#341）
        ...(require('./services/win-arch').isWinArmEmulated() ? ['--checkba-win-emulated=1'] : [])
      ],
      contextIsolation: true,
      nodeIntegration: false,
      // 显式写明：preload 只用 contextBridge/ipcRenderer/webUtils 与 process.argv，沙箱下可用（S26）
      sandbox: true,
      // preload 也在子框架（插件 iframe 等）里跑，只为在那里拿掉 RTCPeerConnection（防火墙弹窗，
      // dev-board#2506 复核）；preload 在子框架里做完这一步就返回，桥只给主框架。
      nodeIntegrationInSubFrames: true,
      // Enforce frame-origin isolation; local backend access is added only by the main process.
      webSecurity: true,
      // Epic #43: allow <webview> for the embedded LibreOffice editor (isolated
      // on persist:zetaoffice). Inert until a <webview> is actually rendered.
      webviewTag: true
    }
  })

  windowGlass.created()
  for (const event of ['enter-full-screen', 'leave-full-screen']) mainWindow.on(event, () => windowGlass.changed())

  // dev-board#726：Windows 上单独按 Alt（用户报的「Ctrl」大概率是相邻键口误）
  // 会把 Menu.setApplicationMenu 挂的原生「每窗口顶部菜单」弹出来盖住内容——
  // titleBarStyle:'hidden' 只是不画那条常驻的菜单栏，不代表它不会被 Alt 唤出。
  // setMenuBarVisibility(false) + setAutoHideMenuBar(false) 关掉这条路：
  // 显式设为非 auto-hide 后 Alt 不再有「按一下唤出」的语义，菜单彻底不可见，
  // 但 Menu 对象仍挂在窗口上——accelerator 是否失效只取决于各 MenuItem 的
  // registerAccelerator（Windows/Linux 默认 true，app-menu.js 未设过 false），
  // 与菜单栏可见性无关（Electron BrowserWindow 文档：
  // https://www.electronjs.org/docs/latest/api/browser-window
  // 里 setMenuBarVisibility/setAutoHideMenuBar 只描述菜单条的显示/自动隐藏，
  // 不提及会连带关闭 accelerator；MenuItem 文档的 registerAccelerator 字段
  // 才是控制加速键是否注册的开关）。mac 走系统全局菜单栏，不受影响。
  if (process.platform === 'win32') {
    try {
      mainWindow.setMenuBarVisibility(false)
      mainWindow.setAutoHideMenuBar(false)
    } catch (e) { /* ignore */ }
    // Shutdown and sign-out skip before-quit; without this the backend is killed while its database is open (dev-board#3130).
    mainWindow.on('session-end', (event) => {
      if (quitInProgress) return // the ordinary quit is already stopping it
      quitInProgress = true
      const startedAt = Date.now()
      backendSupervisor?.stop()
      const stopped = require('./services/session-end').stopBackendBlocking(services)
      logDesktopEvent('session-end', { stopped, elapsedMs: Date.now() - startedAt, reasons: event?.reasons })
      if (stopped) app.exit(0)
    })
  }

  // Schedule startup requests before navigation; authentication is installed below.
  require('./services/backend-request-gate').installBackendRequestGate(mainWindow.webContents.session, {
    getState: () => ({ port: services?.ports.backend, launch: services?.getLaunch('backend'), closing: services?.closing, booting: backendBooting })
  })

  // The network layer authenticates only the app frame and its supported resources.
  let appEntryPath = null
  require("./services/backend-access-token").installBackendTokenInjection(mainWindow.webContents.session, {
    getPort: () => services?.ports.backend,
    isBackendReady: () => services?.isBound('backend') === true,
    getMainWebContents: () => mainWindow && !mainWindow.isDestroyed() ? mainWindow.webContents : null,
    getAppContext: () => ({ appRoot: appEntryPath ? path.dirname(appEntryPath) : null, devOrigin: IS_DEV ? DEV_SERVER_URL : null })
  })

  const createdWindow = mainWindow
  // UI：直接复用现有 frontend（开发态用 dev server）
  const resolveAppEntryPath = () => {
    // Production Mode: Load from dist
    // (packaged builds carry the frontend via electron-builder extraResources)
    // 增量更新 seam：overlay 的 frontend-h5 组件整目录覆盖内置（设计 §4.2）
    let distPath = app.isPackaged
      ? path.join(process.resourcesPath, 'frontend/dist/build/h5/index.html')
      : path.join(__dirname, '../../frontend/dist/build/h5/index.html')
    if (app.isPackaged) {
      try {
        const overlayDir = require('./services/overlay').componentDir(overlayCtx(), 'frontend-h5')
        if (overlayDir && require('fs').existsSync(path.join(overlayDir, 'index.html'))) {
          distPath = path.join(overlayDir, 'index.html')
        }
      } catch (e) { /* overlay 损坏时静默回内置 */ }
    }
    return distPath
  }
  if (!IS_DEV) appEntryPath = resolveAppEntryPath()
  const loadAppEntry = () => {
    if (createdWindow.isDestroyed()) return
    if (IS_DEV) {
      return mainWindow === createdWindow ? mainWindow.loadURL(DEV_SERVER_URL) : createdWindow.loadURL(DEV_SERVER_URL)
    }
    const distPath = resolveAppEntryPath()
    appEntryPath = distPath
    return mainWindow === createdWindow ? mainWindow.loadFile(distPath) : createdWindow.loadFile(distPath)
  }

  // 主窗口渲染进程崩溃/加载失败自愈（dev-board#2502）：有界退避重载，耗尽后展示极简恢复页，
  // 绝不留永久白屏；同时向退出守卫同步渲染进程存活状态。
  const createdRecovery = require('./renderer-recovery').installRendererRecovery(createdWindow, {
    loadAppEntry,
    requestRestart: () => {
      if (typeof logDesktopEvent === 'function') {
        logDesktopEvent('restart-requested', { reason: 'renderer-recovery' })
      }
      updateRestartRequested = true
      app.quit()
    },
    isQuitting: () => quitInProgress,
    onRendererGone: () => {
      if (typeof quitHandlerSender !== 'undefined' && quitHandlerSender === createdWindow.webContents) {
        quitHandlerSender = null
      }
    },
    log: (type, data) => {
      if (typeof logDesktopEvent === 'function') logDesktopEvent(type, data)
    },
  })
  if (typeof mainWindowRecovery !== 'undefined') mainWindowRecovery = createdRecovery

  Promise.resolve(loadAppEntry()).catch(() => {})
  if (IS_DEV) {
    // 截图走查时那扇分离的 DevTools 窗恒在应用窗之上，正文区域拍不到；给个开关关掉它。
    if (!process.env.AIWORKDECK_DEV_NO_DEVTOOLS) createdWindow.webContents.openDevTools({ mode: 'detach' })
  }

  // 无边框窗口：全屏时 mac 的交通灯会隐藏，渲染层顶栏左侧那段留白必须跟着归零，
  // 否则全屏下项目名会莫名其妙缩进 88px。渲染层收在 windowChrome.js。
  // isMaximized 同理上报给 Windows：非最大化时应用边界要描边区分浅色资源管理器
  // （dev-board#722），全屏/最大化时不描边。
  const sendChromeState = () => {
    try {
      if (mainWindow && !mainWindow.isDestroyed()) {
        mainWindow.webContents.send('checkba:chrome-state', {
          fullscreen: mainWindow.isFullScreen(),
          isMaximized: mainWindow.isMaximized(),
        })
      }
    } catch (e) {
      // ignore
    }
  }
  mainWindow.on('enter-full-screen', sendChromeState)
  mainWindow.on('leave-full-screen', sendChromeState)
  mainWindow.on('maximize', sendChromeState)
  mainWindow.on('focus', () => windowGlass.readPower())
  mainWindow.on('unmaximize', sendChromeState)
  mainWindow.webContents.on('did-finish-load', sendChromeState)

  // 主窗口导航 / window.open / <webview> 白名单（S26）：主窗口带 preload 桥，只能停在应用页上。
  // - 内部协议 checkba://... => 交给渲染层打开“网核中心定位”
  // - window.open 的 http(s) => 走工作区浏览器新 tab（独立 BrowserView，无 preload）
  // - 顶层导航到 http(s)/mailto => 拦下，交给系统浏览器；其余拦下
  // 判定与测试见 navigation-guard.js / tests/navigation-guard.test.js
  const guardedContents = mainWindow.webContents
  require('./navigation-guard').installMainWindowGuards(guardedContents, {
    appRoot: IS_DEV ? null : path.dirname(appEntryPath),
    devOrigin: IS_DEV ? DEV_SERVER_URL : null,
    preloadDir: path.join(__dirname, '../preload'),
    openExternal: (url) => shell.openExternal(url),
    sendInternal: (url) => guardedContents.send('checkba:app-open-internal', { url }),
    sendOpenTab: (url) => guardedContents.send('checkba:browser-open-new-tab', { id: 'renderer', url }),
    log: (kind, detail) => console.warn('[navigation-guard]', kind, detail),
  })
  require('./editor-keys').reportEditorKeys(guardedContents,
    (guest) => guest.session === require('electron').session.fromPartition(require('./zetaoffice-session').ZETAOFFICE_PARTITION))

  // 启动时恢复用户上次手动最大化的状态（问题 18）——唯一一处打在主窗口上的几何 setter
  if (restored.maximized) mainWindow.maximize()

  let closePreparationPending = false
  const sendQuitCancelled = (payload) => {
    try {
      const wc = createdWindow.webContents
      if (wc && !wc.isDestroyed?.() && !wc.isCrashed?.()) {
        wc.send('checkba:quit-cancelled', payload)
      }
    } catch (_) { /* Renderer already gone. */ }
  }
  createdWindow.on('close', (event) => {
    saveMainWindowState()
    if (quitInProgress && !services) return
    event.preventDefault()
    if (quitInProgress || closePreparationPending) return
    if (process.platform !== 'darwin') { app.quit(); return }
    closePreparationPending = true
    prepareRendererForQuit().then(() => {
      // Cmd+Q during the confirmation adopts this same preparation for real exit.
      if (quitInProgress || createdWindow.isDestroyed()) return
      createdWindow.hide()
      sendQuitCancelled({ windowHidden: true })
    }).catch((error) => {
      if (!quitInProgress && !createdWindow.isDestroyed()) {
        sendQuitCancelled({ error: String(error.message || error) })
      }
    }).finally(() => { closePreparationPending = false })
  })
  createdWindow.on('closed', () => {
    createdRecovery.dispose()
    // 旧窗迟到的 closed 不能断开新窗的剪贴板、菜单和原生弹窗。
    if (mainWindow === createdWindow) {
      mainWindow = null
      if (typeof mainWindowRecovery !== 'undefined' && mainWindowRecovery === createdRecovery) {
        mainWindowRecovery = null
      }
    }
  })

  mainWindow.on('resize', () => views.layoutAll())
  mainWindow.on('maximize', () => views.layoutAll())
  mainWindow.on('unmaximize', () => views.layoutAll())
  // 全屏切换在 macOS 上不会总触发 resize/maximize：这里补齐，避免 BrowserView bounds 不同步
  mainWindow.on('enter-full-screen', () => {
    views.layoutAll()
    // OCR 覆盖窗跟随（全屏时 bounds 会变化）
    syncOcrSelectWinBounds()
  })
  mainWindow.on('leave-full-screen', () => {
    views.layoutAll()
    syncOcrSelectWinBounds()
  })
  // 某些情况下（弹窗/空间切换）会出现 BrowserView 未重新 attach 导致“黑屏”，focus 时兜底恢复
  mainWindow.on('focus', () => {
    restoreViewsVisibility()
  })

  // 监听渲染层内的 copy/cut（编辑器/页面内复制等），统一推送给前端入库
  attachCopyListener(mainWindow.webContents, 'renderer')

  // ⌘R 在 Writer 里是「右对齐」，整页重载会把工作台所有标签连同未落盘的改动一起
  // 关掉（dev-board#628）。菜单那一侧已经摘掉了 role 自带的加速键，这里是兜底；
  // 只挂顶层，编辑器 <webview> 的按键不经过它，理由见 reload-guard.js。
  require('./reload-guard').attachReloadGuard(mainWindow.webContents, { packaged: app.isPackaged })

  // Handle file downloads: ensure "Safe As" dialog appears
  attachDownloadListener(mainWindow.webContents.session)

  startClipboardWatcher()
}

// Windows 原生窗控（titleBarOverlay）配色（dev-board#865）。
// 最小化/最大化/关闭三颗按钮由系统画在一块覆盖层上，不吃渲染层的 CSS——主题切到
// 深色后顶栏变深，这一块若不跟着推就还是白底黑字。底色对齐顶栏 .project-header
// 的 --awd-surface，符号色对齐顶栏图标的 --awd-text-2；深色取值必须与色源
// the brand folder's palette.json 的 roles.dark 一致（主进程读不到 CSS 变量，只能是
// 字面量，desktop/tests/titlebar-overlay-theme.test.js 对拍色源）。浅色保持改造前的
// 取值不动。mac 是交通灯、没有覆盖层，一律不碰。
const TITLE_BAR_OVERLAY = {
  light: { color: '#ffffff', symbolColor: '#3c4043', height: 42 },
  dark: { color: require('./brand').brand.palette.dark.surface, symbolColor: require('./brand').brand.palette.dark['text-2'], height: 42 },
}
function titleBarOverlayFor(dark) {
  const overlay = Object.assign({}, dark ? TITLE_BAR_OVERLAY.dark : TITLE_BAR_OVERLAY.light)
  // 玻璃顶栏：窗控那一块也要透，底色由页面顶栏画
  return windowGlass.isGlass() ? { ...overlay, color: '#00000000' } : overlay
}
// 按 nativeTheme 的当前深浅刷新覆盖层。nativeTheme 是应用主题的镜像
// （applyNativeTheme 写 themeSource），'system' 态下它就是系统真话，所以这里不必
// 再认识三态。
function syncTitleBarOverlay() {
  if (process.platform !== 'win32') return
  const win = mainWindow
  if (!win || win.isDestroyed() || typeof win.setTitleBarOverlay !== 'function') return
  try { win.setTitleBarOverlay(titleBarOverlayFor(!!nativeTheme.shouldUseDarkColors)) } catch (e) { /* ignore */ }
}

function syncOcrSelectWinBounds() {
  if (!mainWindow || !ocrSelectWin) return
  try {
    const b = mainWindow.getContentBounds()
    ocrSelectWin.setBounds(b, false)
  } catch (e) {
    // ignore
  }
}

ipcMain.handle('checkba:ocr-start-selection', async (_evt, payload) => {
  if (!mainWindow) return { ok: false, message: 'window not ready' }
  const viewId = payload && payload.viewId ? String(payload.viewId) : ''
  const mode = payload && payload.mode ? String(payload.mode) : ''
  const useWindow = mode === 'window' || !viewId
  const vb = !useWindow && viewId ? views.getBounds(viewId) : null
  const view = !useWindow && viewId ? views.get(viewId) : null
  // window 模式：允许在任意内容上框选（包括两边都是文档）
  if (!useWindow && (!viewId || !vb || !view)) return { ok: false, message: 'view not found' }

  // 创建（或复用）透明覆盖窗：始终在最上层，用于框选区域（不隐藏 BrowserView）
  closeOcrSelectWin()
  const contentBounds = mainWindow.getContentBounds()
  const reqId = `ocrsel_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`
  const resultChannel = `checkba:ocr-selection-done:${reqId}`

  const { brand: { palette: { light } }, rgba } = require('./brand')
  // 提示条贴底居中，不压 macOS 左上角红绿灯；window 模式没有网页标签，文案不提「网页」（问题 67）
  const html = `<!doctype html>
<html>
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <style>
    html, body { margin:0; padding:0; width:100%; height:100%; background: transparent; cursor: crosshair; user-select:none; }
    .layer { position: fixed; inset: 0; }
    .hint { position: fixed; left: 50%; bottom: 18px; transform: translateX(-50%); white-space: nowrap; padding: 6px 10px; background: ${rgba('light', 'surface', 0.88)}; border: 1px solid ${rgba('light', 'border', 0.7)}; border-radius: 10px; font-size: 12px; color:${light['accent-text']}; }
    .shade { position: fixed; inset: 0; background: rgba(0,0,0,0.12); }
    .rect { position: fixed; border: 2px solid ${rgba('light', 'accent', 0.85)}; background: ${rgba('light', 'accent', 0.12)}; border-radius: 6px; pointer-events:none; display:none; }
  </style>
</head>
<body>
  <div class="layer">
    <div class="shade"></div>
    <div class="hint">${escapeHtml(require('./app-language').t(useWindow
      ? { zh: '拖动框选区域 · 单击或按 ESC 退出', en: 'Drag to select an area · Click or press ESC to cancel' }
      : { zh: '拖动框选网页区域 · 点击其它区域或 ESC 退出', en: 'Drag to select a web page area · Click outside or press ESC to cancel' }))}</div>
    <div id="rect" class="rect"></div>
  </div>
  <script>
    const { ipcRenderer } = require('electron');
    const ch = ${JSON.stringify(resultChannel)};
    const limitToView = ${JSON.stringify(!useWindow)};
    const viewBounds = ${JSON.stringify(useWindow ? { x: 0, y: 0, width: 0, height: 0 } : { x: vb.x, y: vb.y, width: vb.width, height: vb.height })};
    const rectEl = document.getElementById('rect');
    let down = null;
    const clamp = (v, min, max) => Math.max(min, Math.min(max, v));
    const inView = (x, y) => !limitToView || (x >= viewBounds.x && x <= (viewBounds.x + viewBounds.width) && y >= viewBounds.y && y <= (viewBounds.y + viewBounds.height));
    window.addEventListener('mousedown', (e) => {
      if (e.button !== 0) return;
      const x = e.clientX, y = e.clientY;
      // BrowserView 模式：只允许在其区域开始框选；区域外点击 = 取消退出
      // （否则透明置顶窗会吞掉所有点击，用户点底栏/侧栏毫无反应，整个 app 像假死）
      if (!inView(x, y)) {
        ipcRenderer.send(ch, { ok: false, cancelled: true });
        return;
      }
      down = { x, y };
      rectEl.style.display = 'block';
      rectEl.style.left = x + 'px';
      rectEl.style.top = y + 'px';
      rectEl.style.width = '0px';
      rectEl.style.height = '0px';
      e.preventDefault();
    }, true);
    window.addEventListener('mousemove', (e) => {
      if (!down) return;
      const x2 = limitToView ? clamp(e.clientX, viewBounds.x, viewBounds.x + viewBounds.width) : e.clientX;
      const y2 = limitToView ? clamp(e.clientY, viewBounds.y, viewBounds.y + viewBounds.height) : e.clientY;
      const left = Math.min(down.x, x2);
      const top = Math.min(down.y, y2);
      const w = Math.abs(x2 - down.x);
      const h = Math.abs(y2 - down.y);
      rectEl.style.left = left + 'px';
      rectEl.style.top = top + 'px';
      rectEl.style.width = w + 'px';
      rectEl.style.height = h + 'px';
      e.preventDefault();
    }, true);
    window.addEventListener('mouseup', (e) => {
      if (!down) return;
      const x2 = limitToView ? clamp(e.clientX, viewBounds.x, viewBounds.x + viewBounds.width) : e.clientX;
      const y2 = limitToView ? clamp(e.clientY, viewBounds.y, viewBounds.y + viewBounds.height) : e.clientY;
      const x1 = down.x, y1 = down.y;
      down = null;
      const left = Math.min(x1, x2);
      const top = Math.min(y1, y2);
      const w = Math.abs(x2 - x1);
      const h = Math.abs(y2 - y1);
      if (w < 6 || h < 6) {
        // 视为取消
        ipcRenderer.send(ch, { ok: false, cancelled: true });
        return;
      }
      ipcRenderer.send(ch, { ok: true, selection: { x1, y1, x2, y2 } });
      e.preventDefault();
    }, true);
    window.addEventListener('keydown', (e) => {
      if (e.key === 'Escape') {
        e.preventDefault();
        ipcRenderer.send(ch, { ok: false, cancelled: true });
      }
    });
  </script>
</body>
</html>`

  ocrSelectWin = new BrowserWindow({
    x: contentBounds.x,
    y: contentBounds.y,
    width: contentBounds.width,
    height: contentBounds.height,
    parent: mainWindow,
    modal: false,
    show: false,
    frame: false,
    resizable: false,
    transparent: true,
    alwaysOnTop: true,
    hasShadow: false,
    backgroundColor: '#00000000',
    skipTaskbar: true,
    webPreferences: {
      nodeIntegration: true,
      contextIsolation: false
    }
  })

  // macOS 全屏：确保覆盖窗出现在同一 Space，且不触发新建“全屏窗口”
  try {
    if (process.platform === 'darwin' && ocrSelectWin) {
      ocrSelectWin.setVisibleOnAllWorkspaces(true, { visibleOnFullScreen: true })
      ocrSelectWin.setFullScreenable(false)
      // screen-saver 层级在全屏下可能导致无法聚焦/难以关闭；这里降级为 floating，更接近 IDE 体验
      ocrSelectWin.setAlwaysOnTop(true, 'floating')
    }
  } catch (e) {
    // ignore
  }

  // 兜底：覆盖窗期间全局 Esc 强制关闭（解决“覆盖窗置顶但拿不到焦点/关不掉”）
  try {
    if (!ocrEscShortcutBound) {
      const ok = globalShortcut.register('Escape', () => {
        try {
          if (ocrSelectWin && !ocrSelectWin.isDestroyed()) {
            ocrSelectWin.close()
          }
        } catch (e) {
          // ignore
        }
      })
      ocrEscShortcutBound = !!ok
    }
  } catch (e) {
    // ignore
  }

  // 跟随主窗口变化
  if (!ocrSelectWinBound) {
    ocrSelectWinBound = true
    try {
      mainWindow.on('move', syncOcrSelectWinBounds)
      mainWindow.on('resize', syncOcrSelectWinBounds)
    } catch (e) {
      // ignore
    }
  }

  const result = await new Promise((resolve) => {
    const done = (data) => {
      try { ipcMain.removeAllListeners(resultChannel) } catch (e) { }
      resolve(data || { ok: false, cancelled: true })
      closeOcrSelectWin()
      // 框选窗 focus() 抢走了 key，关掉后 mac 不一定还给主窗口；不还的话
      // 渲染层操作条第一下点击与 ESC 都收不到（tutorial-series#154）
      try { if (mainWindow && !mainWindow.isDestroyed()) mainWindow.focus() } catch (e) { }
      // 兜底：框选窗关闭后，恢复 BrowserView 可见性（避免全屏下 onShow 未触发导致黑屏）
      try { restoreViewsVisibility() } catch (e) { }
    }
    ipcMain.once(resultChannel, (_evt2, data) => done(data))
    ocrSelectWin.on('closed', () => done({ ok: false, cancelled: true }))
    try {
      ocrSelectWin.loadURL(`data:text/html;charset=utf-8,${encodeURIComponent(html)}`)
      ocrSelectWin.once('ready-to-show', () => {
        try {
          ocrSelectWin.show()
          ocrSelectWin.focus()
        } catch (e) { }
      })
    } catch (e) {
      done({ ok: false, cancelled: true })
    }
  })

  if (!result || result.ok !== true || !result.selection) {
    return { ok: false, cancelled: true }
  }

  // 选择完成：window 模式抓整个工作区；BrowserView 模式抓网页
  try {
    let img = null
    let url = ''
    let title = ''
    if (useWindow) {
      img = await mainWindow.webContents.capturePage()
      url = ''
      title = ''
    } else {
      // 等待网页稳定（减少抓空）
      if (view.webContents && view.webContents.isLoading && view.webContents.isLoading()) {
        await new Promise(r => setTimeout(r, 120))
      }
      img = await view.webContents.capturePage()
      url = view.webContents.getURL ? String(view.webContents.getURL() || '') : ''
      title = view.webContents.getTitle ? String(view.webContents.getTitle() || '') : ''
    }
    const dataUrl = img.toDataURL()
    const payloadOut = {
      viewId,
      dataUrl,
      bounds: useWindow ? null : vb,
      selection: result.selection,
      url,
      title
    }
    // 兼容：仍然发事件（旧逻辑使用），同时把 payload 作为返回值给调用方（更稳）
    try {
      if (mainWindow) mainWindow.webContents.send('checkba:ocr-selection-result', payloadOut)
    } catch (e) {
      // ignore
    }
    return { ok: true, payload: payloadOut }
  } catch (e) {
    const msg = String(e && e.message ? e.message : e)
    try {
      if (mainWindow) mainWindow.webContents.send('checkba:ocr-selection-error', { viewId, message: msg })
    } catch (e2) {
      // ignore
    }
    return { ok: false, message: msg }
  }
})

// 新建一个浏览器面板 view 并接好全部事件。只由注册表在「这个 id 还没有 view」时调用，
// 复用旧 view 的那条路不会再进来（否则事件会重复绑定）。
function makeBrowserView(id) {
  const view = new BrowserView({
    webPreferences: {
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true
    }
  })
  // 用户浏览的网页保留 WebRTC（视频会议、在线庭审），只是不暴露局域网地址
  webrtcPolicy.applyBrowserPanelPolicy(view.webContents)

  // 许多站点会针对 Electron UA 直接断开连接（表现为 SSL handshake failed / ERR_CONNECTION_CLOSED 等）
  // 这里统一使用一个更“正常”的 Chrome UA
  try {
    const chromeUA = view.webContents.getUserAgent().replace(/\sElectron\/\S+/, '')
    view.webContents.setUserAgent(chromeUA)
  } catch (e) {
    // ignore
  }

  // 加载失败：Electron 对主帧失败的兜底是跳到 chrome-error://chromewebdata/（一个
  // 空白页），此前这里只 console.warn 一声，从没告诉渲染层——面板因此永远不知道
  // 加载失败了，表现为「无加载中、无错误、内容区一片空白」（dev-board#889）。
  // isMainFrame===false 的子资源/子 frame 失败（图片、埋点、iframe 广告等）不代表
  // 整页失败，不转发；errorCode 是否要展示、展示成哪句话交给渲染层的纯函数判断
  // （browserLoadError.js，其中 ERR_ABORTED=-3 会被过滤——重定向/用户中断的常见误报）。
  view.webContents.on('did-fail-load', (_e, errorCode, errorDescription, validatedURL, isMainFrame) => {
    // eslint-disable-next-line no-console
    console.warn(`[BrowserView] did-fail-load: code=${errorCode} desc=${errorDescription} url=${validatedURL} isMainFrame=${isMainFrame}`)
    if (isMainFrame === false) return
    try {
      if (mainWindow) {
        mainWindow.webContents.send('checkba:browser-load-error', {
          id,
          errorCode,
          errorDescription: String(errorDescription || ''),
          validatedURL: String(validatedURL || '')
        })
      }
    } catch (e) {
      // ignore
    }
  })

  // 加载中状态：与上面的失败态一起，让面板能区分「正在加载」「失败」「正常」三种
  // 状态——此前完全没有加载中提示，空白与加载中在界面上无法区分。
  view.webContents.on('did-start-loading', () => {
    try {
      if (mainWindow) mainWindow.webContents.send('checkba:browser-loading-state', { id, loading: true })
    } catch (e) {
      // ignore
    }
  })
  view.webContents.on('did-stop-loading', () => {
    try {
      if (mainWindow) mainWindow.webContents.send('checkba:browser-loading-state', { id, loading: false })
    } catch (e) {
      // ignore
    }
  })

  // 页面标题变化：同步给渲染层，用于 tab 标题展示
  view.webContents.on('page-title-updated', (event, title) => {
    try {
      if (event && typeof event.preventDefault === 'function') event.preventDefault()
      if (mainWindow) {
        mainWindow.webContents.send('checkba:browser-title-updated', {
          id,
          title: String(title || ''),
          url: view.webContents.getURL ? String(view.webContents.getURL() || '') : ''
        })
      }
    } catch (e) {
      // ignore
    }
  })

  // 页内跳转（点链接、搜索、SPA 换路由）后把当前地址回传渲染层。
  // 没有这条，标签记的还是「当初打开时那个地址」——地址栏与前进/后退按钮全是过期的，
  // 而且一旦 view 需要重建（关掉再开）就会退回默认首页，正是本次要修的丢内容现象。
  const pushUrl = () => {
    try {
      if (!mainWindow) return
      const wc = view.webContents
      mainWindow.webContents.send('checkba:browser-url-updated', {
        id,
        url: wc.getURL ? String(wc.getURL() || '') : '',
        // 标题一起带上：渲染层收到 url 变化会把标签名退成域名，纯页内跳转
        // （hash / pushState）不会再来一条 page-title-updated 把名字补回去。
        title: wc.getTitle ? String(wc.getTitle() || '') : '',
        canGoBack: wc.canGoBack ? wc.canGoBack() : false,
        canGoForward: wc.canGoForward ? wc.canGoForward() : false
      })
    } catch (e) {
      // ignore
    }
  }
  view.webContents.on('did-navigate', pushUrl)
  view.webContents.on('did-navigate-in-page', pushUrl)

  // 关键：window.open / target=_blank => 交给工作区新 tab
  view.webContents.setWindowOpenHandler(({ url }) => {
    if (mainWindow) {
      mainWindow.webContents.send('checkba:browser-open-new-tab', { id, url })
    }
    return { action: 'deny' }
  })

  // 有些站点通过导航触发新窗口，这里兜底：外部协议交给系统浏览器，其余仍在 app 内
  view.webContents.on('will-navigate', (event, url) => {
    if (!/^https?:\/\//i.test(url)) {
      event.preventDefault()
      // 只把 mailto 交给系统；file://、自定义/危险 scheme 一律阻止，不无条件 openExternal
      if (/^mailto:/i.test(url)) shell.openExternal(url)
    }
  })

  attachCopyListener(view.webContents, 'browserview')

  // 网页“选中打标记”入口：右键菜单捕获 selectionText（跨域稳定，不需要注入脚本）
  view.webContents.on('context-menu', async (_event, params) => {
    try {
      const selectionText = (params && params.selectionText ? String(params.selectionText) : '').trim()

      // 基础项（复制 / 全选，可编辑区加剪切 / 粘贴）+ 有选中文字时的「加入网核收藏」（问题 68）
      const menu = Menu.buildFromTemplate(require('./browser-context-menu').browserContextMenuTemplate(params, {
        t: require('./app-language').t,
        wc: view.webContents,
        onWebmark: async () => {
            try {
              const url = params.pageURL ? String(params.pageURL) : ''
              const title = view.webContents.getTitle ? (view.webContents.getTitle() || '') : ''
              // 证据：抓取当前网页可视内容截图（不需要屏幕录制权限）
              let imageDataUrl = ''
              try {
                const img = await view.webContents.capturePage()
                imageDataUrl = img ? img.toDataURL() : ''
              } catch (e) {
                // ignore screenshot failure (still save text+url)
              }
              if (mainWindow) {
                mainWindow.webContents.send('checkba:webmark', {
                  viewId: id,
                  url,
                  title,
                  text: selectionText,
                  ts: Date.now(),
                  imageDataUrl
                })
              }
            } catch (e) {
              // ignore
            }
        }
      }))
      // BrowserView 的 x/y 是相对 view 的；popup 需要相对 BrowserWindow 内容区坐标
      try {
        const b = views.getBounds(id) || { x: 0, y: 0 }
        const x = Math.max(0, Math.floor((b.x || 0) + (params.x || 0)))
        const y = Math.max(0, Math.floor((b.y || 0) + (params.y || 0)))
        menu.popup({ window: mainWindow, x, y })
      } catch (e) {
        menu.popup({ window: mainWindow })
      }
    } catch (e) {
      // ignore
    }
  })

  // 注入 viewport meta 标签，确保页面能感知到 Webview 宽度（User Request: 把webview的宽度传给页面）
  view.webContents.on('dom-ready', () => {
    try {
      const script = `
        (function() {
          if (!document.querySelector('meta[name="viewport"]')) {
            var meta = document.createElement('meta');
            meta.name = "viewport";
            meta.content = "width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no";
            document.head.appendChild(meta);
          }
        })();
      `;
      view.webContents.executeJavaScript(script).catch(() => { });
    } catch (e) {
      // ignore
    }
  })

  return view
}

// 面板挂载时的工具栏状态：复用旧 view 时要照它此刻的真实情况回填（地址、标题、
// 前进后退可用性、是否移动端 UA），不能让渲染层拿组件的初值去猜。
function viewState(id) {
  const view = views.get(id)
  if (!view) return {}
  const wc = view.webContents
  try {
    return {
      url: wc.getURL ? String(wc.getURL() || '') : '',
      title: wc.getTitle ? String(wc.getTitle() || '') : '',
      canGoBack: wc.canGoBack ? wc.canGoBack() : false,
      canGoForward: wc.canGoForward ? wc.canGoForward() : false,
      mobile: !!viewMobileUA.get(id)
    }
  } catch (e) {
    return {}
  }
}

ipcMain.handle('checkba:browser-create', async (_evt, payload) => {
  if (!mainWindow) return { ok: false, message: 'mainWindow not ready' }
  const id = payload && payload.id ? String(payload.id) : `web_${Date.now()}`
  let url = payload && payload.url ? String(payload.url) : 'about:blank'
  // 仅允许 http(s)/about，禁止 file:// 等本地 scheme 经内嵌浏览器读取本地文件后回读
  if (!/^(https?:|about:)/i.test(url)) url = 'about:blank'
  const { view, created } = views.ensure(id)
  views.attach(id)

  // 保活着的旧 view 一律不重新加载——重新加载就等于把用户翻到的那一页丢掉，
  // 这正是本次要修的 bug。只有新建的、或上一次压根没加载成功（停在空白）的才加载。
  const loaded = created ? '' : (view.webContents.getURL ? String(view.webContents.getURL() || '') : '')
  const needLoad = created || !loaded || loaded === 'about:blank'
  if (!needLoad) return { id, ok: true, reused: true, ...viewState(id) }

  try {
    await view.webContents.loadURL(url)
  } catch (e) {
    // 避免 loadURL 的 ERR_ABORTED 等成为未处理 rejection（与 navigate 行为一致）
    return { id, ok: false, reused: !created, code: e && e.code ? String(e.code) : '', message: e && e.message ? String(e.message) : String(e) }
  }
  return { id, ok: true, reused: !created, ...viewState(id) }
})

ipcMain.handle('checkba:browser-navigate', async (_evt, payload) => {
  const id = payload && payload.id ? String(payload.id) : null
  const url = payload && payload.url ? String(payload.url) : null
  if (!id || !url) return { ok: false }
  if (!/^(https?:|about:)/i.test(url)) return { ok: false, message: 'blocked scheme' }
  const view = views.get(id)
  if (!view) return { ok: false }
  try {
    await view.webContents.loadURL(url)
    return { ok: true }
  } catch (e) {
    // 避免把 ERR_ABORTED 直接抛到渲染进程造成 unhandled rejection
    return {
      ok: false,
      code: e && e.code ? String(e.code) : '',
      message: e && e.message ? String(e.message) : String(e)
    }
  }
})

ipcMain.handle('checkba:browser-set-active', async (_evt, payload) => {
  const id = payload && payload.id ? String(payload.id) : null
  if (!id) return { ok: false }
  views.attach(id)
  return { ok: true }
})

// 面板卸载（切到别的标签、离开工作台）：只从窗口摘下，view 继续活着。
// 这一条与 destroy 的分工就是「切标签不丢内容」的全部要害，别改回卸载即销毁。
ipcMain.handle('checkba:browser-detach', async (_evt, payload) => {
  const id = payload && payload.id ? String(payload.id) : null
  if (!id) return { ok: false }
  return { ok: views.detach(id) }
})

ipcMain.handle('checkba:browser-set-bounds', async (_evt, payload) => {
  const id = payload && payload.id ? String(payload.id) : null
  const bounds = payload && payload.bounds ? payload.bounds : null
  if (!id || !bounds) return { ok: false }
  const b = {
    x: Math.max(0, Math.floor(bounds.x || 0)),
    y: Math.max(0, Math.floor(bounds.y || 0)),
    width: Math.max(0, Math.floor(bounds.width || 0)),
    height: Math.max(0, Math.floor(bounds.height || 0))
  }
  return { ok: views.setBounds(id, b) }
})

// 标签真正关闭时才销毁（渲染层 closeFile / 工作台页面卸载）。
ipcMain.handle('checkba:browser-destroy', async (_evt, payload) => {
  const id = payload && payload.id ? String(payload.id) : null
  if (!id) return { ok: false }
  viewMobileUA.delete(id)
  return { ok: views.destroy(id) }
})

ipcMain.handle('checkba:browser-set-views-visible', async (_evt, payload) => {
  const visible = payload && typeof payload.visible === 'boolean' ? payload.visible : true
  views.setAllVisible(visible)
  return { ok: true }
})

ipcMain.handle('checkba:browser-set-ua', async (_evt, payload) => {
  const id = payload && payload.id ? String(payload.id) : null
  const ua = payload && payload.ua ? String(payload.ua) : null
  const mobile = !!(payload && payload.mobile)
  if (!id) return { ok: false }
  const view = views.get(id)
  if (!view) return { ok: false }
  try {
    if (ua) view.webContents.setUserAgent(ua)
    viewMobileUA.set(id, mobile)
    // 自动刷新以生效
    view.webContents.reload()
    return { ok: true }
  } catch (e) {
    return { ok: false }
  }
})

// 前进/后退/刷新：走 view 自己的历史。渲染层那份 history 数组做不到这件事——
// 面板一卸载它就没了，而且它从来没驱动过 BrowserView（三个按钮在桌面端一直是死的）。
ipcMain.handle('checkba:browser-history', async (_evt, payload) => {
  const id = payload && payload.id ? String(payload.id) : null
  const action = payload && payload.action ? String(payload.action) : ''
  if (!id) return { ok: false }
  const view = views.get(id)
  if (!view) return { ok: false }
  const wc = view.webContents
  try {
    if (action === 'back') { if (!wc.canGoBack()) return { ok: false }; wc.goBack() }
    else if (action === 'forward') { if (!wc.canGoForward()) return { ok: false }; wc.goForward() }
    else if (action === 'reload') wc.reload()
    else return { ok: false, message: 'unknown action' }
    return { ok: true }
  } catch (e) {
    return { ok: false, message: String(e && e.message ? e.message : e) }
  }
})

ipcMain.handle('checkba:browser-get-snapshot', async (_evt, payload) => {
  const id = payload && payload.id ? String(payload.id) : null
  if (!id) return { ok: false, message: 'missing id' }
  const view = views.get(id)
  if (!view) return { ok: false, message: 'view not found' }
  try {
    const url = view.webContents.getURL ? (view.webContents.getURL() || '') : ''
    const title = view.webContents.getTitle ? (view.webContents.getTitle() || '') : ''
    let html = ''
    try {
      html = await view.webContents.executeJavaScript('document.documentElement ? document.documentElement.outerHTML : ""', true)
    } catch (e) {
      html = ''
    }
    return { ok: true, url, title, html: String(html || '') }
  } catch (e) {
    return { ok: false, message: String(e && e.message ? e.message : e) }
  }
})

ipcMain.handle('checkba:browser-get-bounds', async (_evt, payload) => {
  const id = payload && payload.id ? String(payload.id) : null
  if (!id) return { ok: false }
  const b = views.getBounds(id)
  if (!b) return { ok: false }
  return { ok: true, bounds: b }
})

ipcMain.handle('checkba:fs-read-file', async (_evt, payload) => {
  const p = payload && payload.path ? String(payload.path) : ''
  if (!p) return { ok: false, message: 'path empty' }
  const fs = require('fs')
  try {
    // 该接口只服务"用户复制的文件"这一条流程，路径由主进程在剪贴板事件里登记
    // （grantReadPath）。此前是敏感路径黑名单，但黑名单挡不住 <数据目录>、
    // ~/Library、~/Documents，被注入的渲染脚本可据此读走本机任意文件，故改为白名单。
    // 大小上限继续保留，避免被诱导读超大文件撑爆内存。
    let real
    try {
      real = await fs.promises.realpath(p)
    } catch (e) {
      return { ok: false, message: 'not found' }
    }
    if (!grantedReadPaths.has(real)) {
      console.warn('[checkba:fs-read-file] 拒绝未授权路径:', real)
      return { ok: false, message: 'access denied: path not granted' }
    }
    const st = await fs.promises.stat(real)
    if (!st.isFile()) return { ok: false, message: 'not a file' }
    if (st.size > 200 * 1024 * 1024) return { ok: false, message: 'file too large (>200MB)' }

    const buf = await fs.promises.readFile(real)
    return { ok: true, data: buf }
  } catch (e) {
    return { ok: false, message: String(e.message) }
  }
})

// 等待 BrowserView 导航/渲染稳定后再截图（避免 capturePage 抓到空白）
ipcMain.handle('checkba:browser-wait-ready', async (_evt, payload) => {
  const id = payload && payload.id ? String(payload.id) : null
  const timeoutMs = payload && payload.timeoutMs ? Number(payload.timeoutMs) : 1800
  if (!id) return { ok: false, message: 'missing id' }
  const view = views.get(id)
  if (!view) return { ok: false, message: 'view not found' }
  try {
    const wc = view.webContents
    if (!wc) return { ok: false, message: 'webContents not ready' }
    if (!wc.isLoading || wc.isLoading() === false) return { ok: true, ready: true }
    const start = Date.now()
    await new Promise((resolve) => {
      let timer = null
      const done = () => {
        if (timer) { clearTimeout(timer); timer = null }
        try { wc.removeListener('did-stop-loading', done) } catch (e) { }
        try { wc.removeListener('did-finish-load', done) } catch (e) { }
        resolve()
      }
      try {
        wc.once('did-stop-loading', done)
        wc.once('did-finish-load', done)
      } catch (e) {
        resolve()
      }
      timer = setTimeout(done, Math.max(200, timeoutMs))
    })
    const elapsed = Date.now() - start
    const still = wc.isLoading && wc.isLoading()
    return { ok: true, ready: !still, waitedMs: elapsed }
  } catch (e) {
    return { ok: false, message: String(e && e.message ? e.message : e) }
  }
})

ipcMain.handle('checkba:ocr-capture-screen', async () => {
  // 抓取主屏截图（用于 OCR 框选底图）：不需要浏览器授权
  const display = screen.getPrimaryDisplay()
  const size = display && display.size ? display.size : { width: 1280, height: 720 }
  const sources = await desktopCapturer.getSources({
    types: ['screen'],
    thumbnailSize: { width: size.width, height: size.height }
  })
  const src = sources && sources.length ? sources[0] : null
  if (!src || !src.thumbnail) {
    return { ok: false, message: 'capture failed' }
  }
  const dataUrl = src.thumbnail.toDataURL()
  return { ok: true, dataUrl, width: size.width, height: size.height }
})

// 全桌面截图（用户“任意位置截图”）：优先抓“鼠标所在屏幕”
// 注意：macOS 需要屏幕录制权限，否则会 Failed to get sources.
ipcMain.handle('checkba:ocr-capture-desktop', async () => {
  try {
    const cursor = screen.getCursorScreenPoint()
    const display = screen.getDisplayNearestPoint(cursor) || screen.getPrimaryDisplay()
    const size = display && display.size ? display.size : { width: 1280, height: 720 }
    const sources = await desktopCapturer.getSources({
      types: ['screen'],
      thumbnailSize: { width: size.width, height: size.height }
    })

    let chosen = null
    // 新版 Electron sources 可能带 display_id；优先匹配当前 display
    try {
      const did = display && display.id != null ? String(display.id) : ''
      chosen = sources.find((s) => String(s.display_id || '') === did) || null
    } catch (e) {
      // ignore
    }
    if (!chosen) chosen = sources && sources.length ? sources[0] : null
    if (!chosen || !chosen.thumbnail) {
      return { ok: false, message: 'Failed to get sources.' }
    }
    return { ok: true, dataUrl: chosen.thumbnail.toDataURL(), width: size.width, height: size.height }
  } catch (e) {
    return { ok: false, message: String(e && e.message ? e.message : e) }
  }
})

// 桌面端 OCR 推荐链路：抓“当前窗口/当前 BrowserView”而不是全屏抓屏（避免 macOS 屏幕录制权限）
ipcMain.handle('checkba:ocr-capture-window', async () => {
  if (!mainWindow) return { ok: false, message: 'window not ready' }
  try {
    const img = await mainWindow.webContents.capturePage()
    const dataUrl = img.toDataURL()
    return { ok: true, dataUrl }
  } catch (e) {
    return { ok: false, message: String(e && e.message ? e.message : e) }
  }
})

ipcMain.handle('checkba:ocr-capture-view', async (_evt, payload) => {
  const id = payload && payload.id ? String(payload.id) : null
  if (!id) return { ok: false, message: 'missing view id' }
  const view = views.get(id)
  if (!view) return { ok: false, message: 'view not found' }
  try {
    const img = await view.webContents.capturePage()
    const dataUrl = img.toDataURL()
    return { ok: true, dataUrl }
  } catch (e) {
    return { ok: false, message: String(e && e.message ? e.message : e) }
  }
})

ipcMain.handle('checkba:ping', async () => {
  return { ok: true, pid: process.pid }
})

// 用系统浏览器打开站外链接（解锁页的《服务条款》《隐私政策》、未绑手机号时前往官网等场景）。
// 注意：setWindowOpenHandler 只把 http(s) 转发给工作区浏览器 tab 的消费者，
// 解锁门等未加载 project-overview 的页面无人消费——必须走这条显式通道。
ipcMain.handle('checkba:shell-open-external', async (_evt, payload) => {
  const url = String((payload && payload.url) || '')
  if (!/^https?:\/\//i.test(url)) {
    return { ok: false, message: 'only http(s) urls allowed' }
  }
  try {
    await shell.openExternal(url)
    return { ok: true }
  } catch (e) {
    return { ok: false, message: String(e && e.message ? e.message : e) }
  }
})

// 工作记录的空闲判定（dev-board#1713）：主窗口是否在前台 + 系统空闲秒数。渲染层的 window blur
// 在编辑器 webview / BrowserView 获得焦点时也会触发，不能拿来判断「人离开了」。
ipcMain.handle('checkba:app-presence', () => ({
  focused: !!(mainWindow && !mainWindow.isDestroyed() && mainWindow.isFocused()),
  idleSeconds: powerMonitor.getSystemIdleTime()
}))

// 本机 MCP 服务器的 stdio 桥接命令（dev-board#1942）：设置页生成 Claude Desktop 等 stdio 客户端的配置。
ipcMain.handle('checkba:mcp-bridge-command', () => require('./mcp-bridge').mcpBridgeCommand({
  packaged: app.isPackaged,
  resourcesPath: process.resourcesPath,
  projectRoot: path.join(__dirname, '..', '..'),
  execPath: process.execPath
}))

// 桌面端：统一的“应用内确认弹窗”（不依赖 uni.showModal，且不会被 BrowserView/iframe 遮挡）
ipcMain.handle('checkba:ui-confirm', async (_evt, payload) => {
  if (!mainWindow) return { ok: false, confirmed: false, message: 'window not ready' }
  const { t: tL } = require('./app-language')
  const title = payload && payload.title ? String(payload.title) : tL({ zh: '确认', en: 'Confirm' })
  const content = payload && payload.content ? String(payload.content) : ''
  const okText = payload && payload.okText ? String(payload.okText) : tL({ zh: '确定', en: 'OK' })
  const cancelText = payload && payload.cancelText ? String(payload.cancelText) : tL({ zh: '取消', en: 'Cancel' })

  const reqId = `confirm_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`
  const resultChannel = `checkba:ui-confirm-result:${reqId}`
  const { brand: { palette: { light } }, rgba } = require('./brand')

  const html = `<!doctype html>
<html>
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <style>
    html, body { margin:0; padding:0; width:100%; height:100%; background: transparent; font-family: -apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,"Helvetica Neue",Arial,"PingFang SC","Hiragino Sans GB","Microsoft YaHei",sans-serif; }
    /* 只保留小卡片本身：不要“黑色大框/遮罩” */
    body { display:flex; align-items:center; justify-content:center; }
    .card { width: 420px; max-width: calc(100vw - 24px); background: ${rgba('light', 'surface', 0.98)}; border: 1px solid ${rgba('light', 'border', 0.95)}; border-radius: 14px; box-shadow: none; overflow: hidden; }
    .head { padding: 14px 16px 10px; font-weight: 800; font-size: 14px; color: ${light.text}; }
    .body { padding: 0 16px 14px; font-size: 13px; color: ${light['text-2']}; line-height: 1.55; white-space: pre-wrap; }
    .foot { display:flex; gap:10px; padding: 12px; justify-content:flex-end; background: ${rgba('light', 'surface-2', 0.92)}; border-top: 1px solid ${rgba('light', 'border', 0.9)}; }
    button { height: 30px; padding: 0 12px; border-radius: 10px; border: 1px solid ${rgba('light', 'border-strong', 0.55)}; background: ${light.surface}; font-size: 12px; color: ${light['accent-text']}; cursor: pointer; }
    button.primary { background: ${light.accent}; border-color: transparent; color: ${light['text-on-accent']}; }
  </style>
</head>
<body>
  <div class="card">
    <div class="head">${escapeHtml(title)}</div>
    <div class="body">${escapeHtml(content)}</div>
    <div class="foot">
      <button id="cancel">${escapeHtml(cancelText)}</button>
      <button id="ok" class="primary">${escapeHtml(okText)}</button>
    </div>
  </div>
  <script>
    const { ipcRenderer } = require('electron');
    const ch = ${JSON.stringify(resultChannel)};
    const send = (confirmed) => ipcRenderer.send(ch, { confirmed: !!confirmed });
    document.getElementById('ok').addEventListener('click', () => send(true));
    document.getElementById('cancel').addEventListener('click', () => send(false));
    window.addEventListener('keydown', (e) => {
      if (e.key === 'Escape') { e.preventDefault(); send(false); }
      if (e.key === 'Enter') { e.preventDefault(); send(true); }
    });
  </script>
</body>
</html>`

  const confirmWin = new BrowserWindow({
    width: 460,
    height: 190,
    parent: mainWindow,
    // macOS 上 modal 子窗口会自动暗化父窗口（看起来像“黑色背景遮罩”）
    // 这里改为非 modal：依靠 alwaysOnTop + focus 来获得类似效果，但不产生暗化遮罩
    modal: false,
    show: false,
    frame: false,
    resizable: false,
    transparent: true,
    alwaysOnTop: true,
    // 透明窗口在 macOS 上默认 shadow 有时会呈现“黑块残影”
    // 这里关闭系统 shadow，视觉只保留 HTML 卡片自己的 box-shadow
    hasShadow: false,
    backgroundColor: '#00000000',
    skipTaskbar: true,
    webPreferences: {
      nodeIntegration: true,
      contextIsolation: false
    }
  })

  // macOS 全屏：确保确认窗出现在同一 Space（避免创建新窗口/回到原窗口黑屏）
  try {
    if (process.platform === 'darwin' && confirmWin) {
      confirmWin.setVisibleOnAllWorkspaces(true, { visibleOnFullScreen: true })
      confirmWin.setFullScreenable(false)
      confirmWin.setAlwaysOnTop(true, 'floating')
    }
  } catch (e) {
    // ignore
  }

  const result = await new Promise((resolve) => {
    const done = (v) => {
      try { ipcMain.removeAllListeners(resultChannel) } catch (e) { }
      resolve(!!v)
      try { if (!confirmWin.isDestroyed()) confirmWin.close() } catch (e) { }
      // 兜底：确认窗关闭后恢复 BrowserView（全屏下可能触发渲染层 onHide，导致 BrowserView 被隐藏）
      try { restoreViewsVisibility() } catch (e) { }
    }
    ipcMain.once(resultChannel, (_evt2, data) => done(data && data.confirmed === true))
    confirmWin.on('closed', () => done(false))
    try {
      confirmWin.loadURL(`data:text/html;charset=utf-8,${encodeURIComponent(html)}`)
      confirmWin.once('ready-to-show', () => {
        try {
          confirmWin.center()
          confirmWin.show()
        } catch (e) {
          // ignore
        }
      })
    } catch (e) {
      done(false)
    }
  })

  return { ok: true, confirmed: result }
})

// 组件 → 对应本地服务（下载完成自动拉起、「启用」按钮、删除前停服 都查这张表）
const PYTHON_SERVICES = Object.keys(require('./services/pysvc-runtime').PACK_ID_BY_SERVICE)
const COMPONENT_SERVICE = {
  'mineru-models': 'mineru-service',
  'kokoro-models': 'kokoro-service',
  // asr-service 没模型也照常跑（就绪探测要能分清「服务没起」与「模型没下」），
  // 这条映射在这里是为了另外两个用途：删模型前先停服务、状态页标「运行中」
  'asr-models': 'asr-service'
}

// firstLaunchSplash 收尾：绑到主窗口 ready-to-show，避免进度窗与主窗口两个
// 窗口叠加闪烁；兜个超时兜底，防止极端情况下 ready-to-show 迟迟不来把它卡住。
function retireFirstLaunchSplash() {
  const splash = firstLaunchSplash
  firstLaunchSplash = null
  if (!splash || splash.isDestroyed()) return
  const destroy = () => { try { if (!splash.isDestroyed()) splash.destroy() } catch (e) { /* ignore */ } }
  if (mainWindow) {
    mainWindow.once('ready-to-show', destroy)
    setTimeout(destroy, 5000)
  } else {
    destroy()
  }
}

// dev-board#2226: the four Python services start on first use and stop after a quiet period.
let idleStopper = null
const ensureService = require('./services/service-ensure').createServiceEnsurer({
  services: () => services,
  // dev-board#2420: full cause to the desktop log at error level; one readable sentence to the screen
  onFailure: (name, e) => require('./component-start-error').componentStartFailure(name, e, { logEvent: logDesktopEvent }),
  onUse: (name) => { if (idleStopper && PYTHON_SERVICES.includes(name)) idleStopper.touch(name) },
})

/** Before the backend starts: it gets the address where it can ask for a service (spawnEnv reads ctx.serviceEnsure). */
async function prepareOnDemandServices(mgr) {
  // Development runs these services in Docker or by hand; there is nothing to start or stop.
  if (!mgr.ctx.packaged) return
  const { createIdleStopper, CHECK_INTERVAL_MS } = require('./services/service-idle')
  idleStopper = createIdleStopper({ services: mgr })
  setInterval(() => { if (!quitInProgress) idleStopper.tick() }, CHECK_INTERVAL_MS).unref()
  try {
    mgr.ctx.serviceEnsure = await require('./services/service-ensure').startEnsureServer(ensureService)
  } catch (e) {
    logDesktopEvent('service-ensure-unavailable', { level: 'error', cause: String(e && e.stack ? e.stack : e).slice(0, 8000) })
  }
}

function createServices() {
  // 打包模式下 jar/JRE/python 从 resourcesPath 解析（Epic #18 T2），数据落 <数据目录>；
  // 四个 Python 服务的 lib/app 落 <数据目录>/packs/<service>-runtime/<version>/（设计 §3.2）
  const dataDir = require('./awd-home').dataDir()
  const projectRoot = path.join(__dirname, '..', '..')
  if (!modelManager) {
    modelManager = createModelManager({
      dataDir,
      awdHome: require('./awd-home').awdHome(),
      resourcesPath: process.resourcesPath,
      projectRoot,
      packaged: app.isPackaged,
      onProgress: (evt) => {
        try {
          if (mainWindow) mainWindow.webContents.send('checkba:model-progress', evt)
        } catch (e) { /* ignore */ }
        // 模型就绪后自动拉起对应本地服务（组件页无需再点「启用」）
        const svc = COMPONENT_SERVICE[evt.id]
        if (evt.phase === 'done' && svc && services) {
          services.start(svc).catch((e) => console.error(`[${svc}]`, e))
        }
      }
    })
  }
  const mgr = createServiceManager({
    projectRoot,
    packaged: app.isPackaged,
    appVersion: app.getVersion(),
    resourcesPath: process.resourcesPath,
    dataDir,
    // 隔离实例（问题 20）：后端 -Duser.home、子进程 HOME、后端复用按 home 区分
    awdHome: require('./awd-home').awdHome(),
    // overlay 启动失败计数按实例区分（问题 21）：userData 就是实例身份（单实例锁也按它判重）
    instanceId: app.getPath('userData'),
    // ARM 版 Windows（Mac 虚拟机）上 x64 转译运行，服务启动看门狗要放宽（dev-board#340）
    winEmulated: require('./services/win-arch').isWinArmEmulated()
  })
  mgr.register(createBackendDescriptor())
  mgr.register(createPptxDescriptor())
  mgr.register(createMineruDescriptor(modelManager))
  mgr.register(createKokoroDescriptor(modelManager))
  mgr.register(createAsrDescriptor())
  return mgr
}

// 组件管理（模型下载/状态）与服务按需拉起的 IPC 面
ipcMain.handle('checkba:model-status', async () => {
  if (!modelManager) return { components: [] }
  const components = modelManager.status()
  // 「运行中」标注：对应服务端口是否有监听
  const { checkServiceHealth } = require('./services/pysvc-runtime')
  for (const c of components) {
    const svc = COMPONENT_SERVICE[c.id]
    if (svc && services && services.ports[svc]) {
      c.serviceRunning = await checkServiceHealth(svc, services.ports[svc])
      c.serviceName = svc
    }
  }
  return { components }
})
ipcMain.handle('checkba:model-download', async (_evt, payload) => {
  if (!modelManager) return { ok: false, message: require('./app-language').t({ zh: 'model manager 未就绪', en: 'model manager not ready' }) }
  const id = payload && payload.id
  const repair = payload?.repair === true
  const svc = COMPONENT_SERVICE[id]
  return modelManager.download(id, { repair, beforeStart: async () => {
    if (svc && services && (repair || !modelManager.isInstalled(id))) await services.stop(svc)
  } })
})
ipcMain.handle('checkba:model-cancel', async (_evt, payload) => {
  if (!modelManager) return { ok: false, message: require('./app-language').t({ zh: 'model manager 未就绪', en: 'model manager not ready' }) }
  return modelManager.cancel(payload && payload.id)
})
ipcMain.handle('checkba:model-remove', async (_evt, payload) => {
  if (!modelManager) return { ok: false, message: require('./app-language').t({ zh: 'model manager 未就绪', en: 'model manager not ready' }) }
  // 先停服务再删模型，避免删除运行中文件
  const svc = payload && COMPONENT_SERVICE[payload.id]
  if (svc && services) {
    try { await services.stop(svc) } catch (e) { /* ignore */ }
  }
  return modelManager.remove(payload && payload.id)
})
// A person clicked something that needs the component: never held back by an earlier failed start.
ipcMain.handle('checkba:service-ensure', (_evt, payload) => ensureService(payload && payload.name, { manual: true }))

// 本机偏好（<数据目录>/prefs.json）。目前只有「可选组件面板提示过没有」一个键，
// 键名与取值由渲染层决定，主进程只负责落盘。
let prefs = null
function getPrefs() {
  if (!prefs) {
    prefs = require('./services/prefs').createPrefs({ dataDir: require('./awd-home').dataDir() })
  }
  return prefs
}
ipcMain.handle('checkba:prefs-get', async (_evt, payload) => {
  try {
    return { ok: true, value: getPrefs().get(payload && payload.key, null) }
  } catch (e) {
    return { ok: false, message: String(e && e.message ? e.message : e) }
  }
})
ipcMain.handle('checkba:prefs-set', async (_evt, payload) => {
  try {
    getPrefs().set(payload && payload.key, payload && payload.value)
    return { ok: true }
  } catch (e) {
    return { ok: false, message: String(e && e.message ? e.message : e) }
  }
})

// The user's own AI accounts (dev-board#2863): encrypted on this computer, handed to our backend child in memory.
let ownAi = null
function ownAiAccounts() {
  if (!ownAi) {
    const { createOwnAiAccounts, systemSecretStore } = require('./own-ai/accounts')
    const { requestOwnedBackend } = require('./services/backend-service')
    ownAi = createOwnAiAccounts({
      dir: path.join(require('./awd-home').dataDir(), 'credentials'),
      secretStore: systemSecretStore(),
      control: (method, route, body) => requestOwnedBackend(services, method, route, body)
    })
  }
  return ownAi
}
require('./own-ai/accounts').registerOwnAiIpc(ipcMain, ownAiAccounts,
  (event) => !!mainWindow && event.senderFrame === mainWindow.webContents.mainFrame)

// Keep this computer awake for remote access (dev-board#1918): off unless the owner chose otherwise in Settings.
let keepAwake = null
function startKeepAwake() {
  const { createKeepAwake, registerKeepAwakeIpc, ROUTE } = require('./keep-awake')
  const { requestOwnedBackend } = require('./services/backend-service')
  keepAwake = createKeepAwake({
    ask: async () => {
      const response = await requestOwnedBackend(services, 'GET', ROUTE)
      return response?.status === 200 ? response.body : null
    },
    reason: `${require('./brand').brand.name.full} remote access`,
    powerMonitor, powerSaveBlocker
  })
  registerKeepAwakeIpc(ipcMain, keepAwake,
    (event) => !!mainWindow && event.senderFrame === mainWindow.webContents.mainFrame)
}
app.whenReady().then(startKeepAwake)

// 剪贴板「暂停记录」（dev-board#1713）：停掉系统轮询 + 应用内 copy 推送，并落 prefs
ipcMain.handle('checkba:clipboard-get-paused', () => ({ ok: true, paused: clipboardCapturePaused === true }))
ipcMain.handle('checkba:clipboard-set-paused', (_evt, payload) => {
  clipboardCapturePaused = !!(payload && payload.paused)
  try { getPrefs().set(CLIPBOARD_PAUSED_PREF, clipboardCapturePaused) } catch (e) { /* ignore */ }
  if (clipboardCapturePaused) stopClipboardWatcher()
  else startClipboardWatcher()
  return { ok: true, paused: clipboardCapturePaused }
})

// 应用内更新 IPC 面（增量更新 P1）：状态查询 / 手动检查 / 重启生效。
// 版本口径：appVersion = 壳（安装包）版本，effectiveVersion = 补丁生效版本。
// 帮助菜单「查看日志」：在访达/资源管理器里高亮日志目录。
// 路径固定为 <数据目录>/logs（与 service-manager / update-service 同源），
// 不接受渲染层传路径——那等于把任意目录揭示给渲染层。
ipcMain.handle('checkba:reveal-logs', async () => {
  try {
    const dir = path.join(require('./awd-home').dataDir(), 'logs')
    if (!require('fs').existsSync(dir)) return { ok: false, message: require('./app-language').t({ zh: '日志目录尚未生成', en: 'Log directory has not been created yet' }) }
    shell.showItemInFolder(path.join(dir, '.'))
    return { ok: true, path: dir }
  } catch (e) {
    return { ok: false, message: String((e && e.message) || e) }
  }
})
// Windows draws its own menu bar in the page; the native one, which has this entry, is hidden there
ipcMain.handle('checkba:show-about', () => { require('./about-window').showAboutWindow(mainWindow) })
ipcMain.handle('checkba:update-status', async () => {
  if (!updateService) {
    return { phase: 'idle', appVersion: app.getVersion(), effectiveVersion: app.getVersion(), disabled: true }
  }
  return updateService.getState()
})
ipcMain.handle('checkba:update-check', async () => {
  if (!updateService) return { phase: 'error', error: require('./app-language').t({ zh: 'update service 未就绪', en: 'update service not ready' }) }
  return updateService.check({ interactive: true }) // the indicator's Retry: a failed check must be shown
})
ipcMain.handle('checkba:update-restart', async () => {
  // 补丁已在下载完成时原子激活（overlay.activate），重启后三个 seam 自然读到新版本
  // 问题 7：重启入口逐个记原因，事后能从 desktop.log 分清是谁触发的重启
  logDesktopEvent('restart-requested', { reason: 'update-restart', phase: updateService?.getState?.().phase || null, fullUpdateReady: !!fullUpdate?.isReady?.() })
  updateRestartRequested = true
  app.quit()
  return { ok: true }
})

// Epic #43: tell the renderer where to load the embedded LibreOffice editor
// <webview>. Lazily installs COOP/COEP on the persist:zetaoffice partition and
// starts the shared same-origin server (so LOWA/page are isolated) on first ask,
// then returns the URL + the webview preload path + the partition. Dormant until
// the renderer (LibreOfficeEditor.vue) requests it.
let nativeEditorManager = null
ipcMain.handle('checkba:zetaoffice-editor', async (event, options) => {
  // Only a named DOCX within the native byte limit opts into this slice. Generic spares and the
  // comparison/merge callers require the complete WASM command service; their
  // later document type is not known when this handler is called.
  if (process.platform === 'darwin' && process.env.AWD_EDITOR_ENGINE === 'lok'
      && typeof options?.readOnly === 'boolean' && /\.docx$/i.test(options.name || '')
      && Number.isSafeInteger(options.size) && options.size >= 0 && options.size <= 64 * 1024 * 1024) {
    nativeEditorManager ||= require('./native/editor-ipc').createNativeEditorManager({
      root: path.join(app.getPath('temp'), `${require('./brand').brand.id}-native-editors`),
      configFile: process.env.AWD_NATIVE_EDITOR_CONFIG,
    })
    return nativeEditorManager.open(event.sender, options)
  }
  const { installZetaOfficeIsolation, ZETAOFFICE_PARTITION } = require('./zetaoffice-session')
  const { startEditorServer, editorUrl } = require('./zetaoffice-server')
  installZetaOfficeIsolation(ZETAOFFICE_PARTITION)
  const { origin } = await startEditorServer()
  return {
    // LO 画布 UI 语言跟随应用语言；只影响新建的编辑器实例（保活池里已 boot 的
    // 实例保持原语言，重启应用后全量生效）。
    monacoUrl: origin + '/monaco-diff/index.html',
    url: editorUrl(origin, { uilang: (typeof require('./app-language').getLowaUiLang === 'function' ? require('./app-language').getLowaUiLang() : require('./app-language').getAppLanguage()), applang: require('./app-language').getAppLanguage() }),
    preload: require('url').pathToFileURL(path.join(__dirname, '../preload/zetaoffice-webview-preload.js')).href,
    partition: ZETAOFFICE_PARTITION,
  }
})
ipcMain.handle('checkba:native-editor-request', (event, sessionId, action, params) => {
  if (!nativeEditorManager) throw Error('Native editor is not enabled')
  return nativeEditorManager.request(event.sender, sessionId, action, params)
})
ipcMain.handle('checkba:native-editor-close', (event, sessionId) => {
  if (!nativeEditorManager) throw Error('Native editor is not enabled')
  return nativeEditorManager.close(event.sender, sessionId)
})

// 编辑器本机字体（desktop/main/system-fonts.js）：设置面板列出/保存启用集；
// 编辑器页经 zetaoffice-server 的 /sysfonts/* 在引擎启动前取字体。纯本地，无外发。
ipcMain.handle('checkba:system-fonts-list', (e, opts) => require('./system-fonts').listSystemFonts(opts || {}))
ipcMain.handle('checkba:system-fonts-set', (e, ids) => require('./system-fonts').setEnabledFonts(ids))

// 内嵌 draw.io：告诉渲染层去哪里加载编辑器 <iframe>。首次询问时才起静态服务。
// 与 zetaoffice 不同，这里不需要分区也不需要 COOP/COEP——draw.io 是纯 DOM 应用。
// 资源没烙进这次构建时返回 { available:false }，渲染层据此退回「下载后用其他程序打开」，
// 而不是挂一个永远转圈的 iframe。
ipcMain.handle('checkba:drawio-editor', async () => {
  const { startDrawioServer, drawioUrl, isAvailable, PACK_ID } = require('./drawio-server')
  // packId 供渲染层在 unavailable 分支引导安装原生资源包（广场「litigation-visual」）；
  // 不改变 available:false 本身的既有语义，desktop/tests/drawio-server.test.js 钉着它。
  if (!(await isAvailable())) return { available: false, packId: PACK_ID }
  const { origin } = await startDrawioServer()
  return { available: true, kind: 'iframe', origin, url: drawioUrl(origin) }
})

// 国际站人机验证托管页（官网 /captcha-embed）改挂在 <webview> 里（dev-board#863）：
// 主窗口 webSecurity=false，在这里面嵌的 Cloudflare Turnstile 挑战帧会被 Chromium
// 以「bad IPC message, reason 1」杀掉渲染进程、控件卡死（300030），永远拿不到 token。
// webview 是独立的 guest WebContents，web security 默认开着。渲染层只需要知道消息桥
// preload 的路径；老壳没有这条 IPC 时渲染层退回 iframe（行为同修复前）。
ipcMain.handle('checkba:captcha-embed', async () => ({
  preload: require('url').pathToFileURL(path.join(__dirname, '../preload/captcha-webview-preload.js')).href,
}))

// 应用语言：渲染层是权威源（uni storage + 后端 system_setting），启动与切换时
// send 过来；app-language.js 持久化并通知订阅方（应用菜单重建等）。
ipcMain.on('checkba:app-language', (_evt, lang) => {
  try { require('./app-language').setAppLanguage(String(lang || '')) } catch (e) { /* ignore */ }
})

// Test builds: key counts of the editor go to desktop.log (dev-board#3203).
ipcMain.on('checkba:editor-keys', (_evt, data) => {
  const keys = require('./editor-key-counts').editorKeyCounts(data)
  if (keys) logDesktopEvent('editor-keys', keys)
})

// 外观主题：渲染层是权威源，这里只把它写进 nativeTheme 并回报系统当前深浅
// （system 态下渲染层拿不准——见 applyNativeTheme 的注释）。
ipcMain.handle('checkba:set-glass', (_evt, mode) => {
  const state = windowGlass.set(String(mode || 'off'))
  syncTitleBarOverlay()
  return state
})
ipcMain.handle('checkba:set-theme', (_evt, mode) => applyNativeTheme(String(mode || 'light')))

// 系统文件打开请求由主进程排队，直到工作台明确 ready；每条处理后 ack 再发下一条。
// Windows 启动 argv / second-instance 与 macOS open-file 共用同一条交付链。
const openPaths = require('./open-paths').installOpenPaths({
  app, ipcMain,
  queueFile: path.join(require('./awd-home').dataDir(), 'restart-open-paths.json'),
  isQuitting: () => quitInProgress,
  requestRelaunch: () => {
    logDesktopEvent('restart-requested', { reason: 'open-paths', detail: 'file open arrived during quit' })
    updateRestartRequested = true
  },
  getWindow: () => mainWindow,
  focusWindow: () => {
    if ((!mainWindow || mainWindow.isDestroyed()) && mainWindowStartupReady) createMainWindow()
    if (mainWindow && !mainWindow.isDestroyed()) {
      if (mainWindow.isMinimized()) mainWindow.restore()
      mainWindow.show()
      mainWindow.focus()
    }
  },
})

app.whenReady().then(() => {
  // 原生外观必须与应用主题一致（dev-board#218 → #223）。
  // 不显式设的话原生层跟随系统：系统开深色而应用是浅色时，窗口失焦后 macOS
  // 按深色规则绘制交通灯，落在浅色顶栏上等于隐形（实测失活态偏离背景像素数
  // 为 0，整组按钮凭空消失）。启动先按浅色（渲染层未上报前的安全默认，也是
  // 主题设置的出厂值），随后由渲染层经 checkba:set-theme 推来真实主题。
  applyNativeTheme('light')
  // 「跟随系统」时用户在系统设置里切深浅，渲染层靠 matchMedia 跟上，原生窗控靠这里
  try { nativeTheme.on('updated', () => syncTitleBarOverlay()) } catch (e) { /* ignore */ }
  try { windowGlass.watch() } catch (e) { /* ignore */ }
  initLocalFileService()
  try {
    require('./permissions-service').initPermissionsService({
      ipcMain,
      getMainWindow: () => (quitInProgress ? null : mainWindow),
    })
  } catch (e) {
    console.error('[permissions-service]', e)
  }
  // IDE 化应用菜单（File 全套 + 最近打开；动作发回渲染层处理）
  try {
    require('./app-menu').initAppMenu(() => quitInProgress ? null : mainWindow, { destroyAllBrowserViews: () => views.destroyAll() })
  } catch (e) {
    console.error('[app-menu]', e)
  }
  // Epic #43: experimental "LibreOffice 验证" window — dedicated, isolated, does
  // NOT touch the document flow. Global shortcut is the only entry; the module is
  // require()'d lazily on press, so it stays dormant until used.
  try {
    globalShortcut.register('CommandOrControl+Shift+L', () => {
      require('./zetaoffice-verify')
        .openZetaOfficeVerifyWindow()
        .catch((e) => console.error('[zeta-verify]', e))
    })
    // （已移除）⌘⇧O 实验覆盖层：嵌入式编辑器已是产品默认内联编辑器，覆盖层
    // 只会在文档上凭空盖一条开发工具栏（用户报告）。独立验证窗 ⌘⇧L 保留。
  } catch (e) { /* ignore */ }
  // 增量更新：清理非本大版本的 overlay 残留（全量升级后安装器不会替我们清）
  try { require('./services/overlay').cleanupStaleMajors(overlayCtx()) } catch (e) { console.error('[overlay]', e) }
  // 端口一分配好就建主窗口：页面（启动页）与 Java 后端并行加载，用户不再对着空白干等；
  // 后端没起来之前，发给它的请求由 backend-request-gate 暂扣（backendBooting）。
  // 四个 Python 服务不在启动时拉起：第一次用到才启动（service-ensure.js），空闲后停掉（service-idle.js）。
  Promise.resolve()
    .then(() => {
      services = createServices()
      return services.allocatePorts()
    })
    .then(() => prepareOnDemandServices(services))
    .then(() => {
      backendBooting = true
      mainWindowStartupReady = true
      createMainWindow()
      retireFirstLaunchSplash()
    })
    .then(() => services.start('backend').then(
      (backend) => ({ backend }),
      (e) => ({ backend: { ok: false, error: String(e && e.message ? e.message : e) } })
    ))
    .then(async (results) => {
      // 增量更新自愈（设计 §6）：overlay 生效时后端起不来 → 记账，连续 2 次
      // 自动回滚到上一版本/内置并当场重试一次；启动健康则清零计数并清理旧版本
      try {
        const b0 = results.backend
        if (b0 && b0.ok && b0.fullReady !== false) {
          recordBackendBoot(true, b0.launch)
        } else if (!b0?.ok) {
          const { reverted } = recordBackendBoot(false, services?.getLaunch?.('backend'), b0 && b0.error)
          if (reverted) {
            console.error('[overlay] 后端连续启动失败，已回滚补丁并重试')
            results.backend = await services.restart('backend').catch((e) => ({ ok: false, error: String(e && e.message ? e.message : e) }))
            if (results.backend.ok && results.backend.fullReady !== false) recordBackendBoot(true, results.backend.launch)
            // 早建的主窗口载的是补丁版前端；回滚后换一扇载回滚版前端的新窗口，前后端版本一致。
            // destroy() 不触发 close（不走退出确认）；先建新窗再销毁旧窗，不会出现「无窗口」退出。
            if (!quitInProgress) {
              const stale = mainWindow
              mainWindow = null
              createMainWindow()
              if (stale && !stale.isDestroyed()) stale.destroy()
            }
          }
        }
      } catch (e) { console.error('[overlay]', e) }
      backendBooting = false
      configureBackendSupervision(results.backend?.ok === false)
      if ((!mainWindow || mainWindow.isDestroyed()) && !quitInProgress) createMainWindow()
      const startupServices = services
      const startOptional = () => {
        // 退出期间页面可能才加载完；不要把已停止的组件重新拉起。
        if (quitInProgress || startupServices.closing) return
        startupServices.startEager(['backend']).then((optionalResults) => {
          for (const [name, result] of Object.entries(optionalResults)) {
            if (!result.ok && !result.disabled) {
              console.error(`[${name}]`, result.error || 'failed to start')
              // dev-board#2420: eager-start failures reach desktop.log at error level too (same record as service-ensure)
              const cause = result.error && result.error.stack ? result.error.stack : String(result.error || 'failed to start')
              logDesktopEvent('component-start-failed', { level: 'error', service: name, cause: cause.slice(0, 8000) })
            }
          }
        }).catch((e) => console.error('[startup] optional services failed', e))
        // dev-board#2266: the backend upgrades packs in the background (45 s after start, then daily); a running
        // service only picks the new version up on restart, so check each minute and restart it when it moved.
        setInterval(() => {
          if (quitInProgress || startupServices.closing) return
          for (const name of Object.keys(require('./services/pysvc-runtime').PACK_ID_BY_SERVICE)) {
            startupServices.restartIfPackChanged(name)
              .then((r) => { if (r.restarted) console.log(`[${name}] restarted on its upgraded component`) })
              .catch((e) => console.error(`[${name}] restart after component upgrade failed`, e))
          }
        }, 60_000).unref()
      }
      if (mainWindow && !mainWindow.isDestroyed() && mainWindow.webContents.isLoading()) mainWindow.webContents.once('did-finish-load', startOptional)
      else startOptional()
      // 应用内更新检查（P1）：启动 2 分钟后静默首查，之后每 6 小时一次
      try {
        const { createUpdateService } = require('./services/update-service')
        const { extractTar } = require('./services/pysvc-runtime')
        fullUpdate = require('./services/full-update').createFullUpdate({
          app,
          autoUpdater: require('electron').autoUpdater,
          dataDir: overlayCtx().dataDir,
          relaunch: () => relaunchApp(app, { log: logDesktopEvent }),
        })
        updateService = createUpdateService(overlayCtx(), {
          initialError: fullUpdate.lastError(),
          prepareInstaller: (file, version, onStage) => fullUpdate.prepare(file, version, onStage),
          extractTar,
          onEvent: (evt) => {
            try { if (mainWindow) mainWindow.webContents.send('checkba:update-event', evt) } catch (e) { /* ignore */ }
            // 非模态系统通知：补丁就绪 / 新大版本（设置页没开着也能看到）
            try {
              const { Notification } = require('electron')
              const { t: tL } = require('./app-language')
              if (evt.type === 'ready' && Notification.isSupported()) {
                new Notification({
                  title: tL({ zh: '[[brand]] 更新已就绪', en: '[[brand]] Update Ready' }),
                  body: tL({
                    zh: `新版本 ${evt.version} 已下载完成，重启应用后生效。`,
                    en: `Version ${evt.version} has been downloaded. Restart the app to apply it.`,
                  })
                }).show()
              } else if (evt.type === 'major-available' && Notification.isSupported()) {
                new Notification({
                  title: tL({ zh: '[[brand]] 新版本发布', en: 'New [[brand]] Release' }),
                  body: tL({
                    zh: `大版本 ${evt.major} 已发布，请前往官网下载完整安装包。`,
                    en: `Major version ${evt.major} is available. Download the full installer from the website.`,
                  })
                }).show()
              }
            } catch (e) { /* ignore */ }
          }
        })
        updateService.start()
      } catch (e) { console.error('[update]', e) }
      const b = results.backend
      if (b && !b.ok) {
        // 后端失败也允许打开 UI（方便你调试），但会提示错误
        try {
          if (mainWindow) {
            mainWindow.webContents.send('checkba:backend-status', { ok: false, message: b.error || 'backend failed' })
          }
        } catch (err) {
          // ignore
        }
      }
    })
    .catch((err) => {
      // 端口分配/启动链失败也要建出主窗口并提示，避免 app 起来却无窗口无提示（静默失败）
      console.error('[startup] service init failed', err)
      backendBooting = false
      configureBackendSupervision(true)
      mainWindowStartupReady = true
      try { createMainWindow() } catch (e) { /* ignore */ }
      retireFirstLaunchSplash()
      try {
        if (mainWindow) mainWindow.webContents.send('checkba:backend-status', { ok: false, message: String(err && err.message ? err.message : err) })
      } catch (e) { /* ignore */ }
    })
})

// Acknowledgement comes only from the main renderer, after task suspension and
// dirty editors have been saved. An old/stale window cannot authorize exit.
// Dead/crashed/gone/recovery renderers bypass silently; live but unresponsive or
// slow-to-ack renderers prompt the user (Quit Now vs Wait) so unsaved work is
// never silently discarded and the user is never trapped.
const QUIT_IPC_ACK_TIMEOUT_MS = 5000
const QUIT_SAVE_TIMEOUT_MS = 60000
let quitPreparation = null
let quitHandlerSender = null
function logQuitGuardBypass(reason, extra = {}) {
  if (typeof logDesktopEvent === 'function') {
    logDesktopEvent('quit-guard-bypassed', { reason, ...extra })
  }
}
function getDeadRendererQuitBypassReason(win, sender) {
  if (!win || win.isDestroyed?.()) return 'window-destroyed'
  if (!sender || sender.isDestroyed?.()) return 'webcontents-destroyed'
  if (typeof sender.isCrashed === 'function' && sender.isCrashed()) return 'renderer-crashed'
  if (typeof mainWindowRecovery !== 'undefined' && mainWindowRecovery?.getQuitBypassReason) {
    const recoveryReason = mainWindowRecovery.getQuitBypassReason()
    if (recoveryReason) return recoveryReason
  }
  return null
}
async function confirmForceQuitWhenUnresponsive(win, reason, signal) {
  const deadReason = getDeadRendererQuitBypassReason(win, win?.webContents)
  if (deadReason) return { force: true, reason: deadReason }
  const nativeDialog = typeof dialog !== 'undefined' ? dialog : null
  if (!nativeDialog || typeof nativeDialog.showMessageBox !== 'function') {
    return { force: false, reason }
  }
  const tL = (pair) => {
    try { return require('./app-language').t(pair) }
    catch (_) { return pair.en || pair.zh || '' }
  }
  const opts = {
    type: 'warning',
    message: tL({ zh: '页面暂时没有响应', en: 'Page is not responding' }),
    detail: tL({
      zh: '可以继续等待保存完成，或立即退出（未保存的改动可能会丢失）。',
      en: 'Wait for saving to finish, or quit now (unsaved changes may be lost).',
    }),
    buttons: [
      tL({ zh: '立即退出', en: 'Quit Now' }),
      tL({ zh: '继续等待', en: 'Wait' }),
    ],
    defaultId: 1,
    cancelId: 1,
    ...(signal ? { signal } : {}),
  }
  try {
    // On macOS, a sheet attached to a hidden window (after red-X close) can be invisible.
    const visibleParent = win && !win.isDestroyed?.() && (typeof win.isVisible !== 'function' || win.isVisible()) ? win : null
    const { response } = visibleParent
      ? await nativeDialog.showMessageBox(visibleParent, opts)
      : await nativeDialog.showMessageBox(opts)
    return { force: response === 0, reason: response === 0 ? `user-forced-${reason}` : reason }
  } catch (_) {
    return { force: false, reason }
  }
}
ipcMain.on('checkba:quit-handler-ready', (event) => {
  if (event.sender === mainWindow?.webContents) quitHandlerSender = event.sender
})
ipcMain.handle('checkba:quit-prepared', (event, data = {}) => {
  if (quitPreparation && event.sender === mainWindow?.webContents && data.requestId === quitPreparation.id) {
    data.ok === true ? quitPreparation.resolve() : quitPreparation.reject(new Error(data.error || '退出前保存未完成'))
  }
})
ipcMain.handle('checkba:cancel-quit', (event) => {
  if (event.sender === mainWindow?.webContents) quitPreparation?.reject(new Error('已取消退出'))
})
ipcMain.handle('checkba:quit-stage', (event, data = {}) => {
  if (!quitPreparation || quitPreparation.settled || event.sender !== mainWindow?.webContents
      || data.requestId !== quitPreparation.id) return false
  if (!['pausing', 'saving', 'confirming'].includes(data.stage)) return false
  quitPreparation.setStage(data.stage)
  return true
})
async function prepareRendererForQuit() {
  if (quitPreparation) return quitPreparation.promise
  if (!mainWindow || mainWindow.isDestroyed()) return
  const win = mainWindow
  const sender = win.webContents
  const bypassReason = getDeadRendererQuitBypassReason(win, sender)
  if (bypassReason) {
    logQuitGuardBypass(bypassReason)
    return
  }
  if (typeof mainWindowRecovery !== 'undefined' && mainWindowRecovery?.isUnresponsive?.()) {
    const decision = await confirmForceQuitWhenUnresponsive(win, 'unresponsive')
    if (decision.force) {
      logQuitGuardBypass(decision.reason)
      return
    }
    throw new Error('已取消退出')
  }
  if (quitHandlerSender !== sender) {
    if (typeof mainWindowRecovery !== 'undefined' && mainWindowRecovery?.isReadyHandlerStale?.()) {
      logQuitGuardBypass('quit-handler-missing')
      return
    }
    throw new Error('工作台尚未准备好退出，请稍后重试')
  }
  const preparation = { id: require('crypto').randomUUID(), settled: false }
  let timer
  let currentStage = 'awaiting-ack'
  let ackTimedOut = false
  let promptOpen = false
  let promptController = null
  const dismissPrompt = () => {
    try { promptController?.abort() } catch (_) { /* ignore */ }
    promptController = null
  }
  const promptOnce = (reason) => {
    if (preparation.settled || promptOpen) return
    promptOpen = true
    promptController = typeof AbortController === 'function' ? new AbortController() : null
    confirmForceQuitWhenUnresponsive(win, reason, promptController?.signal).then((decision) => {
      promptOpen = false
      promptController = null
      if (preparation.settled) return
      if (decision.force) {
        logQuitGuardBypass(decision.reason)
        preparation.resolve()
        return
      }
      // On Wait: preserve untimed confirming stage; otherwise ensure the 60s save deadline is armed
      // whenever the initial ack timer already fired or a save stage is active.
      if (currentStage !== 'confirming' && (ackTimedOut || currentStage !== 'awaiting-ack')) {
        preparation.armSaveTimeout()
      }
    }).catch(() => {
      promptOpen = false
      promptController = null
      if (!preparation.settled && currentStage !== 'confirming' && (ackTimedOut || currentStage !== 'awaiting-ack')) {
        preparation.armSaveTimeout()
      }
    })
  }
  preparation.promise = new Promise((resolve, reject) => {
    const finish = (error) => {
      if (preparation.settled) return
      preparation.settled = true
      clearTimeout(timer)
      dismissPrompt()
      error ? reject(error) : resolve()
    }
    preparation.resolve = () => finish()
    preparation.reject = finish
    preparation.armSaveTimeout = () => {
      clearTimeout(timer)
      timer = setTimeout(() => finish(new Error('任务或文档仍在保存，已取消退出')), QUIT_SAVE_TIMEOUT_MS)
    }
    preparation.armAckTimeout = () => {
      clearTimeout(timer)
      timer = setTimeout(() => {
        if (preparation.settled) return
        ackTimedOut = true
        const deadReason = getDeadRendererQuitBypassReason(win, sender)
        if (deadReason) {
          logQuitGuardBypass(deadReason, { afterAckTimeoutMs: QUIT_IPC_ACK_TIMEOUT_MS })
          finish()
          return
        }
        promptOnce('ack-timeout')
      }, QUIT_IPC_ACK_TIMEOUT_MS)
    }
    preparation.setStage = (stage) => {
      currentStage = stage
      clearTimeout(timer)
      if (stage !== 'confirming') preparation.armSaveTimeout()
    }
  })
  quitPreparation = preparation
  preparation.armAckTimeout()
  const bypassOnLoss = (reason) => () => {
    if (quitHandlerSender === sender) quitHandlerSender = null
    logQuitGuardBypass(reason)
    preparation.resolve()
  }
  const onDestroyed = bypassOnLoss('renderer-destroyed-during-quit')
  const onGone = bypassOnLoss('renderer-gone-during-quit')
  const onUnresponsive = () => promptOnce('unresponsive-during-quit')
  const onResponsive = () => dismissPrompt()
  sender.once('destroyed', onDestroyed)
  sender.once('render-process-gone', onGone)
  win.on?.('unresponsive', onUnresponsive)
  win.on?.('responsive', onResponsive)
  try {
    try { sender.send('checkba:prepare-quit', { requestId: preparation.id }) }
    catch (error) {
      logQuitGuardBypass('ipc-send-failed', { message: String(error?.message || error) })
      preparation.resolve()
    }
    await preparation.promise
  } finally {
    dismissPrompt()
    sender.removeListener('destroyed', onDestroyed)
    sender.removeListener('render-process-gone', onGone)
    win.removeListener?.('unresponsive', onUnresponsive)
    win.removeListener?.('responsive', onResponsive)
    if (quitPreparation === preparation) quitPreparation = null
  }
}

app.on('window-all-closed', () => {
  if (process.platform !== 'darwin') app.quit()
})

app.on('activate', () => {
  if (quitInProgress) {
    logDesktopEvent('restart-requested', { reason: 'activate-during-quit', detail: 'Dock/app activated while quitting' })
    updateRestartRequested = true
    return
  }
  if (mainWindow && !mainWindow.isDestroyed()) {
    mainWindow.show()
    mainWindow.focus()
    if (typeof mainWindowRecovery !== 'undefined') mainWindowRecovery?.ensureHealthyOnActivate?.()
  }
  else if (mainWindowStartupReady && BrowserWindow.getAllWindows().length === 0) createMainWindow()
})

// 后端有 45s 事务/文件退出宽限，再给强杀确认与队列清理留时间。
const QUIT_STOP_TIMEOUT_MS = 55000
// Round-8 / Round-9 P1：收到 SIGTERM 时跳过渲染层交互弹窗（如 ProjectExitDialog / 60s 保存等待），
// 主动销毁打开的 .docx WASM <webview> 与窗口，优雅停掉受管子进程，并挂 unref 的硬退出兜底计时器（4.8s），
// 确保即使 Chromium/WASM 销毁阶段卡死，也能在 <5s 内干净退出且不留孤儿进程。
const SIGNAL_QUIT_GRACE_MS = 2800
const SIGNAL_QUIT_STOP_TIMEOUT_MS = 4000
const SIGNAL_QUIT_HARD_EXIT_MS = 4800
let signalQuitReason = null
let signalHardExitTimer = null

function hideAllWindowsForQuit() {
  try {
    for (const w of BrowserWindow.getAllWindows()) {
      try { if (!w.isDestroyed()) w.hide() } catch (e) { /* ignore */ }
    }
  } catch (e) { /* ignore */ }
}

function destroyAllWindowsAndWebContentsForSignalQuit() {
  try {
    if (typeof webContents !== 'undefined' && typeof webContents.getAllWebContents === 'function') {
      for (const wc of webContents.getAllWebContents()) {
        try { if (wc && !wc.isDestroyed?.() && typeof wc.destroy === 'function') wc.destroy() } catch (e) { /* ignore */ }
      }
    }
  } catch (e) { /* ignore */ }
  try {
    for (const w of BrowserWindow.getAllWindows()) {
      try { if (!w.isDestroyed() && typeof w.destroy === 'function') w.destroy() } catch (e) { /* ignore */ }
    }
  } catch (e) { /* ignore */ }
}

function armSignalHardExitTimer(signal) {
  if (signalHardExitTimer) return
  signalHardExitTimer = setTimeout(() => {
    try { services?.forceKillAll?.() } catch (_) { /* ignore */ }
    try { modelManager?.killAllActive?.() } catch (_) { /* ignore */ }
    try { destroyAllWindowsAndWebContentsForSignalQuit() } catch (_) { /* ignore */ }
    logDesktopEvent('quit-signal-hard-exit', { pid: process.pid, signal, afterMs: SIGNAL_QUIT_HARD_EXIT_MS })
    if (typeof process !== 'undefined' && typeof process.exit === 'function') process.exit(0)
  }, SIGNAL_QUIT_HARD_EXIT_MS)
  if (signalHardExitTimer && typeof signalHardExitTimer.unref === 'function') signalHardExitTimer.unref()
}

app.on('before-quit', async (e) => {
  if (!services) { quitInProgress = true; return }
  if (quitInProgress && services) { e.preventDefault(); return }
  // 尽量在退出时停止我们启动的本地服务进程
  if (services) {
    try {
      e.preventDefault()
      quitInProgress = true
      if (!signalQuitReason) {
        try { await prepareRendererForQuit() } catch (err) {
          if (!signalQuitReason) {
            updateRestartRequested = false
            quitInProgress = false
            try { mainWindow?.webContents.send('checkba:quit-cancelled', { error: String(err.message || err) }) } catch (_) { /* Renderer already gone. */ }
            logDesktopEvent('quit-cancelled', { message: String(err.message || err) })
            openPaths.resume()
            return
          }
        }
      }
    } catch (err) {
      // ignore
    }
    await finishServicesShutdownAndExit()
  }
})

async function finishServicesShutdownAndExit({ signal = null } = {}) {
  const quitStartedAt = Date.now()
  try {
    // ① 先记账：下次再出现「应用自己消失了」，能直接从 desktop.log 读出退出起点与耗时，
    //    不用再去反推 macOS 统一日志（dev-board#602 那次就是这么查的）。
    logDesktopEvent('quit-begin', signal ? { pid: process.pid, signal } : { pid: process.pid })
    saveMainWindowState()
    backendSupervisor?.stop()
    keepAwake?.dispose()
    // ② 立刻把窗口藏掉。preventDefault 之后停服务要好几秒，原来这段时间里窗口
    //    完全可用、还能建 SSE 发新请求，然后整个应用在同一瞬间消失——用户看到的
    //    就是「闪退」。先 hide 才是 Mac 应用按 ⌘Q 的正常观感：窗口立刻消失，
    //    收尾在后台进行。
    hideAllWindowsForQuit()
    const isSignal = !!(signal || signalQuitReason)
    if (isSignal) {
      armSignalHardExitTimer(signal || signalQuitReason)
      destroyAllWindowsAndWebContentsForSignalQuit()
    }
    if (nativeEditorManager) {
      try {
        await (isSignal
          ? Promise.race([nativeEditorManager.closeAll(), new Promise((r) => setTimeout(r, 800))])
          : nativeEditorManager.closeAll())
      } catch (error) { logDesktopEvent('native-editor-stop-error', { message: String(error.message || error) }) }
    }
    // 先终止进行中的模型下载子进程，否则退出时它们会变孤儿继续占用资源
    if (modelManager) modelManager.killAllActive()
    // ③ 停服务带总墙钟上限：到点就走，不再无限等；SIGTERM 走紧边界 (<5s) 确保不留孤儿进程
    const stopOpts = isSignal ? { maxGraceMs: SIGNAL_QUIT_GRACE_MS } : undefined
    const stopTimeoutMs = isSignal ? SIGNAL_QUIT_STOP_TIMEOUT_MS : QUIT_STOP_TIMEOUT_MS
    if (services) {
      await Promise.race([
        services.stopAll(stopOpts),
        new Promise((r) => setTimeout(r, stopTimeoutMs)),
      ])
    }
  } catch (err) {
    // ignore
  }
  logDesktopEvent('quit-stopped', { elapsedMs: Date.now() - quitStartedAt })
  services = null
  stopClipboardWatcher()
  logDesktopEvent('quit-end', { elapsedMs: Date.now() - quitStartedAt })
  updateService?.stop()
  try {
    if (!signalQuitReason && fullUpdate?.isReady()) {
      const restart = updateRestartRequested
      if (await fullUpdate.installOnQuit(restart)) return
      // A second launch can arrive while the Windows helper is starting.
      // The successor will see its lock and ask it to reopen after installation.
      if (!restart && updateRestartRequested) relaunchApp(app, { log: logDesktopEvent })
    } else if (!signalQuitReason && updateRestartRequested) relaunchApp(app, { log: logDesktopEvent })
  } catch (err) {
    logDesktopEvent('update-install-error', { message: String(err.message || err) })
    if (!signalQuitReason && updateRestartRequested) relaunchApp(app, { log: logDesktopEvent })
  }
  app.exit(0)
}

function handleTerminationSignal(signal) {
  const reason = `signal-${signal}`
  if (!signalQuitReason) signalQuitReason = reason
  if (typeof logQuitGuardBypass === 'function') logQuitGuardBypass(reason)
  armSignalHardExitTimer(signal)
  if (typeof quitPreparation !== 'undefined' && quitPreparation && !quitPreparation.settled) {
    try { quitPreparation.resolve() } catch (_) { /* ignore */ }
  }
  if (!services) {
    quitInProgress = true
    destroyAllWindowsAndWebContentsForSignalQuit()
    app.exit(0)
    return
  }
  if (quitInProgress) {
    destroyAllWindowsAndWebContentsForSignalQuit()
    return
  }
  quitInProgress = true
  finishServicesShutdownAndExit({ signal })
}

if (typeof process !== 'undefined' && typeof process.on === 'function') {
  process.on('SIGTERM', () => handleTerminationSignal('SIGTERM'))
}

ipcMain.handle('checkba:backend-restart', async () => {
  if (!backendSupervisor) return { ok: false, error: backendStartupFailed ? 'backend startup failed; reopen the application' : 'backend is still starting' }
  const result = { ...await backendSupervisor.recover() }
  delete result.launch
  return result
})
ipcMain.handle('checkba:backend-health', getBackendHealth)
