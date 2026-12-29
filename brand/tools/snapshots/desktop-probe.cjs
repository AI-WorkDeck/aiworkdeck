// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
'use strict'
// Runs desktop/main modules without Electron and prints what they say as JSON. Started by desktop.mjs.
const { EventEmitter } = require('node:events')
const fs = require('node:fs')
const Module = require('node:module')
const path = require('node:path')

const [root, home] = process.argv.slice(2).map((dir) => fs.realpathSync(dir))
const main = path.join(root, 'desktop/main')
const windows = []
let menu = null
const handlers = {}
class FakeWindow extends EventEmitter {
  constructor(options) {
    super()
    this.options = options
    this.webContents = new EventEmitter()
    this.webContents.setWindowOpenHandler = () => {}
    windows.push(this)
  }
  setMenu() {}
  loadURL(url) { this.url = url }
  isDestroyed() { return !!this.closed }
  isMinimized() { return false }
  show() {}
  focus() {}
}
const electron = {
  app: { isPackaged: true, name: 'aiworkdeck-desktop', getVersion: () => '0.0.0', getLocale: () => 'en-US', getPath: (n) => (n === 'home' ? home : path.join(home, n)), setAboutPanelOptions() {}, on() {}, whenReady: () => new Promise(() => {}) },
  BrowserWindow: FakeWindow,
  shell: {},
  dialog: { showMessageBoxSync: () => 0 },
  Menu: { buildFromTemplate: (t) => { menu = t; return t }, setApplicationMenu() {} },
  ipcMain: { on: (ch, fn) => { handlers[ch] = fn }, handle() {} },
  webContents: { getFocusedWebContents: () => null },
}
fs.mkdirSync(path.join(home, 'userData'), { recursive: true })
const load = Module._load
Module._load = (request, ...rest) => (request === 'electron' ? electron : load(request, ...rest))
console.log = () => {}

const language = require(path.join(main, 'app-language.js'))
const { initAppMenu } = require(path.join(main, 'app-menu.js'))
const { showAboutWindow } = require(path.join(main, 'about-window.js'))
const update = require(path.join(main, 'services/update-service.js'))
const { DESKTOP_PORT_CHAIN } = require(path.join(main, 'services/backend-service.js'))
const { dataDir } = require(path.join(main, 'awd-home.js'))

const parent = { isDestroyed: () => false, webContents: { send() {}, reload() {} } }
const labels = (items) => (items || []).flatMap((i) => [i.label, ...labels(Array.isArray(i.submenu) ? i.submenu : [])]).filter(Boolean)
initAppMenu(() => parent)
const strings = {}
for (const { code } of language.LOCALE_REGISTRY) {
  language.setAppLanguage(code)
  const win = showAboutWindow(parent)
  const html = decodeURIComponent(win.url.replace(/^data:[^,]*,/, ''))
  win.closed = true
  win.emit('closed')
  strings[`app/${code}`] = { aboutTitle: win.options.title, about: html.replace(/<style>[\s\S]*?<\/style>/, ''), ...Object.fromEntries(labels(menu).map((l, i) => [`menu.${i}`, l])) }
}

const pkg = require(path.join(root, 'desktop/package.json'))
// package.json "build" extends electron-builder.config.cjs: objects merge, package.json wins, like electron-builder does it.
const merge = (base, over) => (base && over && typeof base === 'object' && typeof over === 'object' && !Array.isArray(over)
  ? Object.fromEntries([...new Set([...Object.keys(base), ...Object.keys(over)])].map((k) => [k, k in over ? merge(base[k], over[k]) : base[k]]))
  : over)
const { extends: base, ...own } = pkg.build
// Keep probe-generated files inside the caller's temporary home so parallel probes never clobber each other or the checkout.
const buildOut = path.join(home, 'builder-out')
const loadBase = base ? require(path.join(root, 'desktop', base)) : null
const baseConfig = loadBase ? (typeof loadBase.loadForOutDir === 'function' ? loadBase.loadForOutDir(buildOut) : loadBase()) : null
const builder = base
  ? JSON.parse(JSON.stringify(merge(baseConfig, own)).replaceAll(JSON.stringify(root + path.sep).slice(1, -1), ''))
  : own
// electron-builder shows author.name as company and publisher in Windows; text set here it does not read
if (builder.extraMetadata) builder.extraMetadata.author = builder.extraMetadata.author?.name
const now = Date.parse('2026-12-23T00:00:00Z')
// Loading the configuration wrote the brand.json that is packaged; an installed app reads that file, not the folder.
// Fall back to the checkout path when snapshotting older commits (--against) that predate loadForOutDir.
const isolatedPackaged = path.join(buildOut, 'bundled/brand/brand.json')
const packagedFile = fs.existsSync(isolatedPackaged) ? isolatedPackaged : path.join(root, 'desktop/bundled/brand/brand.json')
const packaged = base ? (({ ids, update, keys, features }) => ({ dataDir: ids.dataDirName, ports: ids.ports, manifestUrls: update.manifestUrls, publicKey: keys.update, buildProfile: features.buildProfile }))(JSON.parse(fs.readFileSync(packagedFile, 'utf8'))) : undefined
process.stdout.write(JSON.stringify({
  strings,
  package: { name: pkg.name, productName: pkg.productName || null, description: pkg.description, author: pkg.author },
  builder,
  packaged,
  dataDir: path.relative(home, dataDir({})),
  ports: DESKTOP_PORT_CHAIN,
  update: { cn: update.manifestUrls('cn', now), intl: update.manifestUrls('intl', now), none: update.manifestUrls(null, now), publicKey: update.UPDATE_PUBKEY_PEM },
}))
