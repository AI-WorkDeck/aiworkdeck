// eight small windows, one per macOS material, over each wallpaper
const { app, BrowserWindow, nativeTheme } = require('electron'); const { execFileSync } = require('child_process'); const path = require('path')
const M = ['under-window', 'sidebar', 'fullscreen-ui', 'hud', 'popover', 'menu', 'under-page', 'content']
const [out, walls] = process.argv.slice(-2); const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
app.whenReady().then(async () => {
  const wins = M.map((m, i) => { const w = new BrowserWindow({ x: 20 + (i % 8) * 236, y: 60, width: 228, height: 900, vibrancy: m, visualEffectState: 'active', backgroundColor: '#00000000', titleBarStyle: 'hidden' }); w.loadURL('data:text/html,' + encodeURIComponent(`<body style="margin:0;font:600 15px -apple-system;padding:60px 14px;color:light-dark(#0B1F1C,#E6EBE9);color-scheme:light dark">${m}`)); return w })
  await sleep(2500)
  for (const t of ['light', 'dark']) { nativeTheme.themeSource = t; for (const w of ['valley.jpg', 'dunes.jpg', 'white.png', 'black.png', 'busy.png']) { execFileSync('.probe/wall', [path.join(walls, w)]); await sleep(2500); execFileSync('/usr/sbin/screencapture', ['-x', path.join(out, `mat-${t}-${w.split('.')[0]}.png`)]) } }
  app.exit(0)
})
