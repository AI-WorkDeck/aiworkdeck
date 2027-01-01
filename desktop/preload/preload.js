// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const { contextBridge, ipcRenderer } = require('electron')

// 本应用界面不用 WebRTC。页面一做 ICE 收集（setLocalDescription；阿里云验证码这类第三方脚本、
// 第三方插件都可能做），网络服务进程（<应用名> Helper）就在 0.0.0.0/:: 上绑 UDP，macOS 防火墙
// 弹「想接受传入连接」；IP 处理策略挡不住这两个通配端口（dev-board#2506 复核）。所以在每个框架的
// 页面脚本跑之前拿掉构造器。主窗口为此开了 nodeIntegrationInSubFrames：本文件也在插件 iframe 等
// 子框架里跑，只做这一步（外加拦 javascript: 孙框架，见下），桥只给主框架。浏览器面板没有 preload，用户网页的 WebRTC 不受影响。
contextBridge.executeInMainWorld({ args: [process.isMainFrame !== true], func: (subFrame) => {
  delete window.RTCPeerConnection; delete window.webkitRTCPeerConnection
  if (!subFrame) return // 主框架是本应用自己的页面，不跑第三方脚本
  // 子框架（插件 iframe、Turnstile 挑战帧）：页面脚本用 javascript: URL 起的孙框架
  // （<iframe src="javascript:...">）里 preload 不跑，新文档又有原生构造器（PR #2416 复核 #1）。
  // 这种 URL 排到下一个任务才执行，观察者的微任务先到：src 是 javascript: 的 <iframe>/<frame>
  // 直接摘下 DOM，排着的执行随之取消。尽力而为：声明式 shadow DOM（<template shadowrootmode>）里的
  // 看不到。用到的原生方法先存下，页面脚本改原型改不到这里。见 eng-infra.md「启动不在网卡上开端口」。
  try {
    const apply = Reflect.apply
    const getAttribute = Element.prototype.getAttribute
    const remove = Element.prototype.remove
    const nativeAttachShadow = Element.prototype.attachShadow
    const length = Object.getOwnPropertyDescriptor(NodeList.prototype, 'length').get
    const exec = RegExp.prototype.exec
    const observe = MutationObserver.prototype.observe
    const fragmentQuery = DocumentFragment.prototype.querySelectorAll
    // URL 解析器会去掉开头的控制字符/空格、忽略中间的 Tab/换行
    const js = new RegExp('^[\\u0000-\\u0020]*' + 'javascript:'.split('').join('[\\t\\n\\r]*'), 'i')
    const roots = []
    const sweep = () => {
      for (let r = 0; r < roots.length; r++) {
        const frames = apply(roots[r][1], roots[r][0], ['iframe[src],frame[src]'])
        for (let i = apply(length, frames, []) - 1; i >= 0; i--) {
          if (apply(exec, js, [apply(getAttribute, frames[i], ['src'])]) !== null) apply(remove, frames[i], [])
        }
      }
    }
    const mo = new MutationObserver(sweep)
    const watch = (root, query) => {
      roots[roots.length] = [root, query]
      apply(observe, mo, [root, { childList: true, subtree: true, attributes: true, attributeFilter: ['src'] }])
    }
    watch(document, Document.prototype.querySelectorAll)
    Element.prototype.attachShadow = function attachShadow(init) {
      const root = apply(nativeAttachShadow, this, [init])
      watch(root, fragmentQuery)
      return root
    }
  } catch (_) { /* 尽力而为：构造器已经拿掉 */ }
} })
const inMainFrame = process.isMainFrame === true // 拿不到时按子框架处理（不给桥）

// 点进子框架（插件页面等）的输入框，键却打不进去：主页面或插件页正忙时，Chromium 已把键送到这个框架，
// 却漏给它页面焦点（只有 blur、没有 focus，document.hasFocus()=false，活动元素是 <body>）。
// 不靠应用代码就能复现（dev-board#3203）。补法：对刚被点的那个输入框再 focus() 一次。
// 只管能打字的框：点它本来就是要打字；点按钮后焦点另有去处的不碰。指针一离开本框架就不再补
// （用户可能已点了别处），唯一例外是键已经送到这里——那时键盘就在本框架，补了不会抢别人的。
if (!inMainFrame) {
  const TYPED = 'input:not([type=button],[type=submit],[type=reset],[type=checkbox],[type=radio],[type=file],[type=image],[type=range],[type=color]), textarea, [contenteditable]:not([contenteditable=false])'
  let pressed = null // 最近一次点中的输入框
  let stop = 0 // 到这个时刻为止可以主动补
  const give = () => {
    if (!pressed || document.hasFocus()) return
    const now = document.activeElement
    if (!pressed.isConnected || (now && now !== document.body && now !== pressed)) return
    pressed.blur() // 它可能自认为还是活动元素，直接 focus() 会什么也不做
    pressed.focus({ preventScroll: true })
  }
  window.addEventListener('mousedown', (e) => {
    if (!e.isTrusted) return
    const hit = e.composedPath()[0]
    pressed = (hit && hit.closest && hit.closest(TYPED)) || null
    if (!pressed) return
    stop = performance.now() + 1000
    for (const ms of [0, 50, 150, 400, 900]) setTimeout(() => { if (performance.now() < stop) give() }, ms)
  }, true)
  document.addEventListener('mouseout', (e) => { if (e.isTrusted && !e.relatedTarget) stop = 0 }, true)
  window.addEventListener('keydown', (e) => { if (e.isTrusted) give() }, true)
}

// 主进程经 additionalArguments 注入的后端地址（端口是启动时实际分配的，
// 打包态默认 5269，冲突自动降级）。同步可读，供渲染层 api.js 首选。
const apiBaseArg = process.argv.find((a) => a.startsWith('--checkba-api-base='))
const apiBaseUrl = apiBaseArg ? apiBaseArg.slice('--checkba-api-base='.length) : null
// ARM 版 Windows（Mac 虚拟机）转译运行：主进程看门狗超时已放宽 8 倍（dev-board#340），
// 渲染层的等待死线要同步放宽，否则会在后端仍在正常预热时判超时（dev-board#341）
const winEmulated = process.argv.includes('--checkba-win-emulated=1')
// sandbox preload 不能直接读 os；由主进程注入物理内存，供编辑器选择预热策略。
const systemMemoryArg = process.argv.find((a) => a.startsWith('--checkba-system-memory='))
const systemMemoryBytes = systemMemoryArg ? Number(systemMemoryArg.slice('--checkba-system-memory='.length)) : NaN
const nativeDocxArg = process.argv.find((a) => a.startsWith('--checkba-native-docx-max-bytes='))
const nativeDocxMaxBytes = nativeDocxArg ? Number(nativeDocxArg.slice('--checkba-native-docx-max-bytes='.length)) : NaN

// 桥只给主框架（插件 iframe 等子框架里本文件只拿掉 RTCPeerConnection，见上）
if (inMainFrame) contextBridge.exposeInMainWorld('checkbaDesktop', {
  apiBaseUrl,
  winEmulated,
  systemMemory: {
    totalBytes: Number.isSafeInteger(systemMemoryBytes) && systemMemoryBytes > 0 ? systemMemoryBytes : null,
    // dev-board#2218: live sample for the adaptive engine budget. Electron reports KB; on Windows `free` is
    // available physical memory and swapTotal/swapFree are the commit limit and the commit still available.
    sample: () => {
      try {
        const m = process.getSystemMemoryInfo()
        const kb = (v) => (Number.isFinite(v) && v >= 0 ? v * 1024 : null)
        const limit = process.platform === 'win32' ? kb(m.swapTotal) : null
        const free = process.platform === 'win32' ? kb(m.swapFree) : null
        return {
          availableBytes: kb(m.free),
          commitLimitBytes: limit,
          commitUsedBytes: limit != null && free != null ? limit - free : null,
        }
      } catch (_) {
        return null
      }
    },
  },
  // 窗口外壳：无边框窗口下渲染层要自己让出交通灯/窗口控件的位置，
  // 得知道跑在哪个平台、以及此刻是不是全屏（全屏时交通灯隐藏）。
  chrome: {
    platform: process.platform,
    onState: (handler) => {
      const listener = (_evt, data) => handler && handler(data)
      ipcRenderer.on('checkba:chrome-state', listener)
      return () => ipcRenderer.removeListener('checkba:chrome-state', listener)
    }
  },
  app: {
    onOpenInternal: (handler) => {
      const listener = (_evt, data) => handler && handler(data)
      ipcRenderer.on('checkba:app-open-internal', listener)
      return () => ipcRenderer.removeListener('checkba:app-open-internal', listener)
    },
    confirm: (payload) => ipcRenderer.invoke('checkba:ui-confirm', payload),
    // 工作记录空闲判定：{ focused, idleSeconds }
    getPresence: () => ipcRenderer.invoke('checkba:app-presence')
  },
  // 本机 MCP 服务器的 stdio 桥接命令：{ command, args, env }（应用自带的 Electron 以 Node 方式运行）
  mcp: {
    bridgeCommand: () => ipcRenderer.invoke('checkba:mcp-bridge-command')
  },
  browser: {
    create: (payload) => ipcRenderer.invoke('checkba:browser-create', payload),
    navigate: (payload) => ipcRenderer.invoke('checkba:browser-navigate', payload),
    setActive: (payload) => ipcRenderer.invoke('checkba:browser-set-active', payload),
    setBounds: (payload) => ipcRenderer.invoke('checkba:browser-set-bounds', payload),
    setViewsVisible: (payload) => ipcRenderer.invoke('checkba:browser-set-views-visible', payload),
    // detach = 面板卸载（切标签），view 保活；destroy = 标签真的关了
    detach: (payload) => ipcRenderer.invoke('checkba:browser-detach', payload),
    destroy: (payload) => ipcRenderer.invoke('checkba:browser-destroy', payload),
    history: (payload) => ipcRenderer.invoke('checkba:browser-history', payload),
    getBounds: (payload) => ipcRenderer.invoke('checkba:browser-get-bounds', payload),
    waitReady: (payload) => ipcRenderer.invoke('checkba:browser-wait-ready', payload),
    onOpenNewTab: (handler) => {
      const listener = (_evt, data) => handler && handler(data)
      ipcRenderer.on('checkba:browser-open-new-tab', listener)
      return () => ipcRenderer.removeListener('checkba:browser-open-new-tab', listener)
    },
    onWebMark: (handler) => {
      const listener = (_evt, data) => handler && handler(data)
      ipcRenderer.on('checkba:webmark', listener)
      return () => ipcRenderer.removeListener('checkba:webmark', listener)
    },
    onTitleUpdated: (handler) => {
      const listener = (_evt, data) => handler && handler(data)
      ipcRenderer.on('checkba:browser-title-updated', listener)
      return () => ipcRenderer.removeListener('checkba:browser-title-updated', listener)
    },
    // 页内跳转后的当前地址（点链接、搜索、SPA 换路由）——标签靠它才不会停在打开时那一页
    onUrlUpdated: (handler) => {
      const listener = (_evt, data) => handler && handler(data)
      ipcRenderer.on('checkba:browser-url-updated', listener)
      return () => ipcRenderer.removeListener('checkba:browser-url-updated', listener)
    },
    // 加载失败（dev-board#889）：DNS 解析失败/连接超时/证书错误等，主进程按
    // errorCode 原样转发，文案映射交给渲染层
    onLoadError: (handler) => {
      const listener = (_evt, data) => handler && handler(data)
      ipcRenderer.on('checkba:browser-load-error', listener)
      return () => ipcRenderer.removeListener('checkba:browser-load-error', listener)
    },
    // 加载中状态，用于跟失败态、正常态区分开
    onLoadingChange: (handler) => {
      const listener = (_evt, data) => handler && handler(data)
      ipcRenderer.on('checkba:browser-loading-state', listener)
      return () => ipcRenderer.removeListener('checkba:browser-loading-state', listener)
    },
    getSnapshot: (payload) => ipcRenderer.invoke('checkba:browser-get-snapshot', payload),
    setUA: (payload) => ipcRenderer.invoke('checkba:browser-set-ua', payload)
  }
  ,
  ocr: {
    startSelection: (payload) => ipcRenderer.invoke('checkba:ocr-start-selection', payload),
    onSelectionResult: (handler) => {
      const listener = (_evt, data) => handler && handler(data)
      ipcRenderer.on('checkba:ocr-selection-result', listener)
      return () => ipcRenderer.removeListener('checkba:ocr-selection-result', listener)
    },
    onSelectionError: (handler) => {
      const listener = (_evt, data) => handler && handler(data)
      ipcRenderer.on('checkba:ocr-selection-error', listener)
      return () => ipcRenderer.removeListener('checkba:ocr-selection-error', listener)
    },
    captureScreen: async (options) => {
      const viewId = options && options.viewId ? String(options.viewId) : ''
      const mode = options && options.mode ? String(options.mode) : ''
      // 优先抓当前 BrowserView/窗口（不需要 macOS 屏幕录制权限）
      try {
        if (mode === 'window') {
          return await ipcRenderer.invoke('checkba:ocr-capture-window')
        }
        // 用户要求“全桌面任意位置截图”：显式走 desktopCapturer（需要系统屏幕录制权限）
        if (mode === 'desktop') {
          return await ipcRenderer.invoke('checkba:ocr-capture-desktop')
        }
        if (viewId) {
          const resp = await ipcRenderer.invoke('checkba:ocr-capture-view', { id: viewId })
          if (resp && resp.ok) return resp
        }
        const win = await ipcRenderer.invoke('checkba:ocr-capture-window')
        if (win && win.ok) return win
        // 再兜底：旧 handler（全屏抓屏）
        return await ipcRenderer.invoke('checkba:ocr-capture-screen')
      } catch (e) {
        const msg = String(e && e.message ? e.message : e)
        // eslint-disable-next-line no-console
        console.warn('[checkbaDesktop] ocr capture via main failed', msg)
        // 注：desktopCapturer 是主进程模块，在（sandbox 的）preload 中为 undefined，直接调用只会抛
        // TypeError 掩盖真实错误。截图统一走上面的主进程 IPC，这里如实返回失败。
        return { ok: false, message: msg }
      }
    }
  },
  clipboard: {
    onCopied: (handler) => {
      const listener = (_evt, data) => handler && handler(data)
      ipcRenderer.on('checkba:clipboard-copied', listener)
      return () => ipcRenderer.removeListener('checkba:clipboard-copied', listener)
    },
    // 「暂停记录」：{ ok, paused }
    getPaused: () => ipcRenderer.invoke('checkba:clipboard-get-paused'),
    setPaused: (paused) => ipcRenderer.invoke('checkba:clipboard-set-paused', { paused: !!paused })
  },
  backend: {
    getHealth: () => ipcRenderer.invoke('checkba:backend-health'),
    onHealthChanged: (handler) => {
      const listener = (_event, health) => handler(health)
      ipcRenderer.on('checkba:backend-health-changed', listener)
      return () => ipcRenderer.removeListener('checkba:backend-health-changed', listener)
    },
    restart: () => ipcRenderer.invoke('checkba:backend-restart'),
    onStatus: (handler) => {
      const listener = (_evt, data) => handler && handler(data)
      ipcRenderer.on('checkba:backend-status', listener)
      return () => ipcRenderer.removeListener('checkba:backend-status', listener)
    }
  },
  // 组件管理（本地模型下载/状态，Phase 2）：状态查询 + 下载/取消/删除 + 进度订阅
  model: {
    status: () => ipcRenderer.invoke('checkba:model-status'),
    download: (id, options) => ipcRenderer.invoke('checkba:model-download', { id, repair: options?.repair === true }),
    cancel: (id) => ipcRenderer.invoke('checkba:model-cancel', { id }),
    remove: (id) => ipcRenderer.invoke('checkba:model-remove', { id }),
    onProgress: (handler) => {
      const listener = (_evt, data) => handler && handler(data)
      ipcRenderer.on('checkba:model-progress', listener)
      return () => ipcRenderer.removeListener('checkba:model-progress', listener)
    }
  },
  services: {
    ensure: (name) => ipcRenderer.invoke('checkba:service-ensure', { name })
  },
  // 本机偏好（落 <数据目录>/prefs.json）。只做 KV 转发，键名与语义在渲染层。
  prefs: {
    get: (key) => ipcRenderer.invoke('checkba:prefs-get', { key }),
    set: (key, value) => ipcRenderer.invoke('checkba:prefs-set', { key, value })
  },
  // 应用内增量更新（docs/INCREMENTAL_UPDATE_DESIGN.md）：小版本补丁自动下载、
  // 重启生效；完整版本验签准备后退出安装。onEvent 返回退订函数——页面栈多实例
  // 场景务必用活跃实例指针消费（见剪贴板去重地雷，PR#151）。
  lifecycle: {
    onPrepareQuit: (handler) => {
      const listener = async (_event, { requestId }) => {
        let result
        try {
          result = await handler({ reportStage: (stage) => ipcRenderer.invoke('checkba:quit-stage', { requestId, stage }) })
        } catch (e) { result = { ok: false, error: String(e?.message || e) } }
        return ipcRenderer.invoke('checkba:quit-prepared', { requestId, ...result })
      }
      ipcRenderer.on('checkba:prepare-quit', listener)
      ipcRenderer.send('checkba:quit-handler-ready')
      return () => ipcRenderer.removeListener('checkba:prepare-quit', listener)
    },
    onQuitCancelled: (handler) => {
      const listener = (_event, data) => handler && handler(data)
      ipcRenderer.on('checkba:quit-cancelled', listener)
      return () => ipcRenderer.removeListener('checkba:quit-cancelled', listener)
    },
    cancelQuit: () => ipcRenderer.invoke('checkba:cancel-quit')
  },
  update: {
    status: () => ipcRenderer.invoke('checkba:update-status'),
    check: () => ipcRenderer.invoke('checkba:update-check'),
    restart: () => ipcRenderer.invoke('checkba:update-restart'),
    onEvent: (handler) => {
      const listener = (_evt, data) => handler && handler(data)
      ipcRenderer.on('checkba:update-event', listener)
      return () => ipcRenderer.removeListener('checkba:update-event', listener)
    }
  },
  utils: {
    readFile: (path) => ipcRenderer.invoke('checkba:fs-read-file', { path })
  },
  // 用系统浏览器打开站外链接（仅 http(s)，主进程侧再校验一次）。
  // 解锁页等未加载工作区浏览器的场景依赖它——window.open 会被
  // setWindowOpenHandler 转成无人消费的事件而静默失效。
  shell: {
    openExternal: (url) => ipcRenderer.invoke('checkba:shell-open-external', { url }),
    // 帮助菜单「查看日志」。路径由主进程固定为 <数据目录>/logs，不接受传参。
    revealLogs: () => ipcRenderer.invoke('checkba:reveal-logs'),
    // Help menu on Windows: the About window
    showAbout: () => ipcRenderer.invoke('checkba:show-about')
  },
  fs: {
    // 注：readFile/writeFile 曾暴露任意路径读/写（渲染进程零调用，属死暴露，其中任意写可覆盖
    // ~/.zshrc 等实现代码执行），已移除以缩小攻击面。唯一在用的文件读取走 utils.readFile
    // （checkba:fs-read-file，只放行主进程登记过的剪贴板文件路径，另有大小上限）。
    showOpenDialog: (options) => ipcRenderer.invoke('fs:showOpenDialog', options),
    // 在 Finder/资源管理器里高亮一个已有路径（IDE 化项目「在 Finder 中显示」）
    showItemInFolder: (path) => ipcRenderer.invoke('fs:showItemInFolder', { path }),
    // 「发送…」：macOS 唤起系统分享面板（微信/邮件/隔空投送），Windows 退化为剪贴板粘贴
    // （dev-board#382）。返回 { ok, mode: 'share-sheet' | 'clipboard', reason? }。
    shareFile: (path) => ipcRenderer.invoke('fs:shareFile', { path }),
    // 原生文件拖出（dev-board#1288）：在 dragstart 中把本机物理路径交给 webContents.startDrag，
    // 拖到微信聊天窗口 / Finder / 资源管理器可直接发出或落盘。
    startDrag: (path) => {
      const paths = Array.isArray(path) ? path : [path]
      if (!paths.length || paths.some(p => typeof p !== 'string' || !p)) return { ok: false, reason: 'bad-path' }
      return ipcRenderer.invoke('fs:startDrag', { paths })
    },
    // 回收站「彻底删除」把后端报回的物理路径送进系统废纸篓（dev-board#1051）。
    // 返回 { ok, results: [{ path, ok, missing?, reason? }] }；ok 为假时渲染层不清行。
    trashItems: (paths) => ipcRenderer.invoke('fs:trashItems', { paths }),
    // BUG-34：导出 PDF 前报一次源文件的绝对路径，存盘对话框默认展开到它所在的目录
    // （而不是系统「上次用过的目录」）。一次性消费，见 main/export-download.js。
    setNextExportSource: (filePath) => ipcRenderer.invoke('fs:setNextExportSource', { filePath }),
    // 插件导出（files.download）：存盘对话框默认开在项目文件夹。只作用于文件名相同的下一次下载。
    setNextDownloadFolder: (dirPath, filename) => ipcRenderer.invoke('fs:setNextDownloadFolder', { dirPath, filename }),
    // 存完后「打开 / 在访达中显示」：action 为 'open' | 'reveal'，path 只认主进程记下的已完成存盘路径。
    actOnSavedDownload: (action, path) => ipcRenderer.invoke('fs:actOnSavedDownload', { action, path }),
    // BUG-34：下载项结束（completed / cancelled / interrupted）的回报，导出成功提示等它。
    // 载荷 { filename, savePath, state }；返回退订函数。
    onDownloadDone: (handler) => {
      const listener = (_evt, data) => handler && handler(data)
      ipcRenderer.on('checkba:download-done', listener)
      return () => ipcRenderer.removeListener('checkba:download-done', listener)
    },
    stageDroppedFile: (file) => ipcRenderer.invoke('fs:stageDroppedFile', file),
    // Cache archive-entry bytes for native file export; callers cannot choose a disk path.
    cacheArchiveEntry: (file) => ipcRenderer.invoke('fs:cacheArchiveEntry', file),
    releaseDroppedFile: (token) => ipcRenderer.invoke('fs:releaseDroppedFile', token),
    // 拖放的 File 对象 → 绝对路径（Electron 32 起 File.path 移除，webUtils 是正途）
    getPathForFile: (file) => {
      try {
        const { webUtils } = require('electron')
        if (webUtils && webUtils.getPathForFile) return webUtils.getPathForFile(file)
      } catch (e) { /* fall through */ }
      return (file && file.path) || ''
    }
  },
  // 应用菜单：动作订阅（点了哪条命令）与整棵菜单树的下发。
  // 菜单结构、文案、enabled/checked 全部由渲染层决定（frontend/src/utils/appMenuBridge.js），
  // 主进程只把 JSON 渲染成 NSMenu；原先单推「最近打开」的 checkba:recent-projects
  // 已并入 setState，不再单开一条通道。
  menu: {
    onAction: (handler) => {
      const listener = (_evt, data) => handler && handler(data)
      ipcRenderer.on('checkba:menu-action', listener)
      return () => ipcRenderer.removeListener('checkba:menu-action', listener)
    },
    // 工作台挂载并可接文件后 ready；每条成功或已展示错误后 ack，不能提前确认。
    openPathsReady: () => ipcRenderer.send('checkba:open-paths-ready'),
    ackOpenPath: (requestId) => ipcRenderer.send('checkba:open-path-ack', requestId),
    setState: (payload) => ipcRenderer.send('checkba:menu-state', payload)
  },
  // 应用语言（zh-CN/en-US）：渲染层是权威源，启动与切换时推给主进程
  // （菜单/原生对话框文案随之重建，见 desktop/main/app-language.js）。
  appLanguage: {
    set: (lang) => ipcRenderer.send('checkba:app-language', lang)
  },
  // test builds: how many keys reached each part of the editor (dev-board#3203)
  editorKeys: {
    log: (data) => ipcRenderer.send('checkba:editor-keys', data)
  },
  // 外观主题（light/dark/system）：渲染层是权威源，推给主进程去设 nativeTheme，
  // 原生标题栏/交通灯/右键菜单随之一致（dev-board#218/#223）。
  // 回执带上系统当前是否深色——system 态下渲染层的 matchMedia 可能还没同步。
  theme: {
    set: (mode) => ipcRenderer.invoke('checkba:set-theme', mode)
  },
  // 毛玻璃（off/frosted/clear）：回执与推送都是 { window, blocked }，见 main/window-glass.js
  glass: {
    set: (mode) => ipcRenderer.invoke('checkba:set-glass', mode),
    onState: (handler) => {
      const listener = (_evt, state) => handler && handler(state)
      ipcRenderer.on('checkba:glass-state', listener)
      return () => ipcRenderer.removeListener('checkba:glass-state', listener)
    }
  },
  // Epic #43: embedded LibreOffice editor <webview> wiring. getEditor() returns
  // { url, preload, partition } for the host to mount the webview.
  // （onOpenEmbed / ⌘⇧O 覆盖层已移除：内联编辑器就是产品默认。）
  zetaoffice: {
    nativeDocxMaxBytes: Number.isSafeInteger(nativeDocxMaxBytes) && nativeDocxMaxBytes > 0 ? nativeDocxMaxBytes : null,
    getEditor: (options) => ipcRenderer.invoke('checkba:zetaoffice-editor', options),
    // a key was pressed in the editor page with this webContents id; which key is not said
    onEditorKey: (handler) => {
      const listener = (_evt, id) => handler(id)
      ipcRenderer.on('checkba:editor-key', listener)
      return () => ipcRenderer.removeListener('checkba:editor-key', listener)
    },
    nativeRequest: (sessionId, action, params) => ipcRenderer.invoke('checkba:native-editor-request', sessionId, action, params),
    nativeClose: (sessionId) => ipcRenderer.invoke('checkba:native-editor-close', sessionId),
    onNativeEvent: (sessionId, callback) => {
      const listener = (_event, message) => { if (message?.sessionId === sessionId) callback(message.event) }
      ipcRenderer.on('checkba:native-editor-event', listener)
      return () => ipcRenderer.removeListener('checkba:native-editor-event', listener)
    }
  },
  // 编辑器本机字体（仅桌面）：list({refresh}) → { platform, fonts, enabledBytes,
  // maxRecommendedBytes }；setEnabled(ids) → { ok, enabledBytes, count }。
  // 保存后对新打开的文档生效（字体在引擎启动时注入）。
  systemFonts: {
    list: (opts) => ipcRenderer.invoke('checkba:system-fonts-list', opts),
    setEnabled: (ids) => ipcRenderer.invoke('checkba:system-fonts-set', ids)
  },
  // 内嵌 draw.io 编辑器（诉讼可视化出的 .drawio 是唯一可继续编辑的版本）。
  // getEditor() 返回 { available, kind, origin, url }；available=false 表示这次
  // 构建没烙 draw.io 资源，调用点应退回下载。
  drawio: {
    getEditor: () => ipcRenderer.invoke('checkba:drawio-editor')
  },
  // 国际站人机验证托管页挂 <webview> 用（dev-board#863）：getConfig() 返回 { preload }。
  captchaEmbed: {
    getConfig: () => ipcRenderer.invoke('checkba:captcha-embed')
  },
  // The user's own AI accounts (dev-board#2863). A saved key can be replaced or removed, never read back.
  // status() -> { ok, accounts: { deepseek: { saved, problem? }, ... }, legacy: 'none'|'moved'|'kept' } or { ok: false, code }
  ownAi: {
    status: () => ipcRenderer.invoke('checkba:own-ai-status'),
    save: (provider, { apiKey, baseUrl } = {}) => ipcRenderer.invoke('checkba:own-ai-save', { provider, apiKey, baseUrl }),
    clear: (provider) => ipcRenderer.invoke('checkba:own-ai-clear', { provider })
  },
  // Keep this computer awake (dev-board#1918): apply a changed setting now -> { mode, active }, active = really held
  keepAwake: {
    refresh: () => ipcRenderer.invoke('checkba:keep-awake-refresh')
  },
  // macOS 系统权限引导与拖拽授权浮窗（dev-board#1433）：
  // 排查完全磁盘访问（微信沙盒容器拖入必需）、屏幕录制、麦克风、辅助功能，
  // 打开对应系统设置页并弹出可原生拖出 <应用名>.app 的悬浮小窗。
  permissions: {
    getStatus: () => ipcRenderer.invoke('checkba:permissions-status'),
    request: (id, opts) => ipcRenderer.invoke('checkba:permissions-request', { id, ...(opts && typeof opts === 'object' ? opts : {}) }),
    openSettings: (id, opts) => ipcRenderer.invoke('checkba:permissions-open-settings', { id, ...(opts && typeof opts === 'object' ? opts : {}) }),
    startAppDrag: () => ipcRenderer.invoke('checkba:permissions-start-app-drag'),
    closeHelper: () => ipcRenderer.invoke('checkba:permissions-close-helper'),
    onUpdated: (handler) => {
      const listener = (_evt, data) => handler && handler(data)
      ipcRenderer.on('checkba:permissions-updated', listener)
      return () => ipcRenderer.removeListener('checkba:permissions-updated', listener)
    }
  }
})


