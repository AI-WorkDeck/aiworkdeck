// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const { app, BrowserWindow, shell } = require('electron')
const { t, getAppLanguage } = require('./app-language')
const overlay = require('./services/overlay')
const { brand, brandText, paletteCss } = require('./brand')
const defaultNotices = require('./legal-notices.json')

// Another brand names only its own company, and the original project in upstreamNotice, word for word (brand/README.md)
const legalNotices = brand.isDefault ? defaultNotices : {
  copyright: Object.fromEntries(Object.keys(defaultNotices.copyright).map((locale) => [locale, '© 2026 [[company]]'])),
}

// 品牌没有给出源码地址时，这些链接和指向它们的商标告示都不显示
const SOURCE_URL = brand.source && brand.source.url
const LEGAL_URLS = SOURCE_URL ? [SOURCE_URL, `${SOURCE_URL}/blob/master/LICENSE`, ...(brand.isDefault ? [`${SOURCE_URL}/blob/master/legal/TRADEMARKS.md`] : [])] : []
const licenceLine = (brand.source && brand.source.noticeText) || {
  zh: '本软件依 GNU Affero General Public License v3.0 或更高版本发布，不提供任何担保。',
  en: 'Released under the GNU AGPL v3.0 or later, with ABSOLUTELY NO WARRANTY.',
}
const COLOURS = ['text', 'text-2', 'surface', 'border', 'accent-text']
let aboutWindow = null

const escapeHtml = (value) => String(value).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c])

// 显示补丁生效版本（与 main.js overlayCtx 同一口径）；与壳（安装包）版本不同时一并写出（问题 79）
function versionText() {
  const appVersion = app.getVersion()
  let effective = appVersion
  try {
    effective = overlay.effectiveVersion({ packaged: app.isPackaged, dataDir: require('./awd-home').dataDir(), appVersion })
  } catch (_) { /* 读不到 overlay 时按壳版本显示 */ }
  if (effective === appVersion) return appVersion
  return t({ zh: `${effective}（安装包 ${appVersion}）`, en: `${effective} (installer ${appVersion})` })
}

// macOS 原生 About 的 copyright 高度固定，不能承载完整双语许可告示。
// 使用无脚本的本地页面；正文自然换行、滚动，不依赖主工作台是否加载成功。
function aboutHtml() {
  const englishNotice = (key) => {
    const english = brandText(legalNotices[key]['en-US'], 'en-US')
    if (t(legalNotices[key]) === english) return ''
    return `<span class="english" lang="en">${escapeHtml(english)}</span>`
  }
  const { secondLine } = brand.name.locales[getAppLanguage()] || {}
  return `<!doctype html><html lang="${getAppLanguage()}"><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">
<meta name="color-scheme" content="light dark"><title>${escapeHtml(t({ zh: '关于 [[brand]]', en: 'About [[brand]]' }))}</title>
<style>
:root { ${paletteCss('light', COLOURS)} }
* { box-sizing: border-box; }
body { margin: 0; padding: 32px; font: 14px/1.65 -apple-system, BlinkMacSystemFont, 'Segoe UI', sans-serif; color: var(--awd-text); background: var(--awd-surface); overflow-wrap: anywhere; }
header { margin-bottom: 26px; }
h1 { margin: 0; font-size: 26px; letter-spacing: -.5px; }
p { margin: 0 0 16px; }
.version { color: var(--awd-text-2); margin: 4px 0 0; }
.second-line { color: var(--awd-text-2); margin: 2px 0 0; }
.english { display: block; color: var(--awd-text-2); margin-top: 4px; }
nav { display: flex; flex-wrap: wrap; gap: 8px 18px; padding: 18px 0; margin: 4px 0 18px; border-top: 1px solid var(--awd-border); border-bottom: 1px solid var(--awd-border); }
a { color: var(--awd-accent-text); text-underline-offset: 3px; }
a:focus-visible { outline: 2px solid currentColor; outline-offset: 4px; }
@media (prefers-color-scheme: dark) { :root { ${paletteCss('dark', COLOURS)} } }
</style></head><body><header><h1>${escapeHtml(t({ zh: '[[brand]]', en: '[[brand]]' }))}</h1>${secondLine ? `<p class="second-line">${escapeHtml(secondLine)}</p>` : ''}<p class="version">${t({ zh: '版本', en: 'Version' })} ${escapeHtml(versionText())}</p></header>
<main>
<p>${escapeHtml(t(legalNotices.copyright))}${englishNotice('copyright')}</p>
<p>${escapeHtml(licenceLine.zh)}<span class="english" lang="en">${escapeHtml(licenceLine.en)}</span></p>
${LEGAL_URLS.length ? `<nav aria-label="${t({ zh: '源代码与法律声明', en: 'Source code and legal notices' })}">
<a href="${LEGAL_URLS[0]}" target="_blank" rel="noreferrer">源代码 / Source code</a>
<a href="${LEGAL_URLS[1]}" target="_blank" rel="noreferrer">许可证全文 / Full license</a>
${LEGAL_URLS[2] ? `<a href="${LEGAL_URLS[2]}" target="_blank" rel="noreferrer">商标说明 / Trademark notice</a>
` : ''}</nav>` : ''}
${!brand.isDefault && brand.upstreamNotice ? `<p lang="en">${escapeHtml(brand.upstreamNotice)}</p>
` : ''}${LEGAL_URLS.length && legalNotices.trademark ? `<p>${escapeHtml(t(legalNotices.trademark))}${englishNotice('trademark')}</p>` : ''}
</main></body></html>`
}

function showAboutWindow(parent) {
  // 主窗口 getter 在退出准备期间返回 null，不再新建窗口打断退出。
  if (!parent || parent.isDestroyed()) return
  if (aboutWindow && !aboutWindow.isDestroyed()) {
    if (aboutWindow.isMinimized()) aboutWindow.restore()
    aboutWindow.show()
    aboutWindow.focus()
    return aboutWindow
  }
  const win = new BrowserWindow({
    title: t({ zh: '关于 [[brand]]', en: 'About [[brand]]' }),
    parent, width: 560, height: 620, minWidth: 380, minHeight: 360,
    show: false, minimizable: false, maximizable: false, autoHideMenuBar: true,
    webPreferences: { nodeIntegration: false, contextIsolation: true, sandbox: true },
  })
  aboutWindow = win
  win.setMenu(null)
  win.on('closed', () => { aboutWindow = null })
  win.once('ready-to-show', () => win.show())
  const openLegalLink = (url) => {
    if (LEGAL_URLS.includes(url)) shell.openExternal(url).catch((error) => console.warn('[about] open link failed:', error.message))
  }
  win.webContents.setWindowOpenHandler(({ url }) => {
    openLegalLink(url)
    return { action: 'deny' }
  })
  win.webContents.on('will-navigate', (event, url) => {
    event.preventDefault()
    openLegalLink(url)
  })
  win.webContents.on('before-input-event', (event, input) => {
    if (input.type === 'keyDown' && (input.key === 'Escape' || (input.key.toLowerCase() === 'w' && (input.meta || input.control)))) {
      event.preventDefault()
      win.close()
    }
  })
  win.loadURL(`data:text/html;charset=utf-8,${encodeURIComponent(aboutHtml())}`)
  return win
}

module.exports = { showAboutWindow }
