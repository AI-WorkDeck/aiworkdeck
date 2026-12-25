// does a blurred menu break the see-through page, depending on how the window was created?
const { app, BrowserWindow, nativeTheme } = require('electron'); const { execFileSync } = require('child_process'); const path = require('path')
const [out, walls] = process.argv.slice(-2); const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const html = (name) => 'data:text/html,' + encodeURIComponent(`<style>html,body{margin:0;height:100%;background:var(--g,#EDF2F0)}html.on{--g:transparent}#s{position:fixed;inset:0 180px 0 0;background:#EDF2F0}html.on #s{background:color-mix(in srgb,#EDF2F0 36%,transparent)}#c{position:fixed;inset:0 0 0 180px;background:#F9FBFA}#m{display:none;position:fixed;left:60px;top:120px;width:200px;height:160px;border-radius:8px;background:rgba(249,251,250,.64);backdrop-filter:blur(14px)}.open #m{display:block}#d{position:fixed;left:20px;top:330px;width:20px;height:20px;background:#1E4D45}.open #d{animation:a .4s linear infinite alternate}@keyframes a{to{transform:translateX(280px)}}</style><div id=s><br><br>${name}</div><div id=c></div><div id=d></div><div id=m></div>`)
const V = {
  'A solid, then on': { make: { backgroundColor: '#EDF2F0' }, on: (w) => { w.setVibrancy('fullscreen-ui'); w.setBackgroundColor('#00000000') } },
  'B glass from start': { make: { backgroundColor: '#00000000', vibrancy: 'fullscreen-ui' }, on: () => {} },
  'C clear colour from start': { make: { backgroundColor: '#00000000' }, on: (w) => w.setVibrancy('fullscreen-ui') },
  'D glass, off, on': { make: { backgroundColor: '#00000000', vibrancy: 'fullscreen-ui' }, on: async (w) => { w.setVibrancy(null); w.setBackgroundColor('#EDF2F0'); await sleep(800); w.setVibrancy('fullscreen-ui'); w.setBackgroundColor('#00000000') } },
  'E transparent window': { make: { transparent: true, backgroundColor: '#00000000' }, on: (w) => w.setVibrancy('fullscreen-ui') },
}
app.whenReady().then(async () => {
  nativeTheme.themeSource = 'light'; execFileSync('.probe/wall', [path.join(walls, 'valley.jpg')])
  const wins = []
  for (const [i, [name, v]] of Object.entries(V).entries()) { const w = new BrowserWindow({ x: 10 + i * 375, y: 60, width: 365, height: 420, titleBarStyle: 'hidden', visualEffectState: 'active', ...v.make }); await w.loadURL(html(name)); wins.push([w, v]) }
  await sleep(1500); const shot = (n) => execFileSync('/usr/sbin/screencapture', ['-x', path.join(out, n + '.png')]); const js = (s) => Promise.all(wins.map(([w]) => w.webContents.executeJavaScript(s)))
  shot('v1-before'); for (const [w, v] of wins) await v.on(w); await js(`document.documentElement.classList.add('on')`); await sleep(1500); shot('v2-on')
  await js(`document.documentElement.classList.add('open')`); await sleep(2500); shot('v3-menu')
  await js(`document.documentElement.classList.remove('open')`); await sleep(1500); shot('v4-closed')
  for (const [w] of wins) { w.setSize(364, 420) } await js(`document.documentElement.classList.add('open')`); await sleep(2500); shot('v5-resized-menu')
  app.exit(0)
})
