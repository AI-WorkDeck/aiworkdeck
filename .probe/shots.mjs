import fs from 'node:fs'
export default async function ({ page, out, sleep, wall, shot, spawn, execFileSync }) {
  const pick = async (n) => { // entry n of the appearance menu
    await page.click('.theme-btn'); await sleep(250)
    const items = await page.$$('.theme-menu .theme-menu-item'); await items[n].click(); await sleep(150)
    if (await page.$('.theme-menu-mask')) await page.evaluate(() => document.querySelector('.theme-menu-mask').click())
    await sleep(500)
  }
  const row = async (text) => { const h = await page.evaluateHandle((t) => [...document.querySelectorAll('.sidebar-left .tree-item')].find((e) => e.textContent.includes(t)), text); await h.asElement().click(); await sleep(1200) }
  console.log('diag', JSON.stringify(await page.evaluate(async () => ({ bridge: !!window.checkbaDesktop?.glass, set: await window.checkbaDesktop?.glass?.set('frosted'), media: ['(prefers-reduced-transparency: reduce)', '(prefers-contrast: more)', '(forced-colors: active)', '(prefers-reduced-motion: reduce)'].map((q) => matchMedia(q).matches), size: [innerWidth, innerHeight, devicePixelRatio] }))))
  await page.click('.theme-btn'); await sleep(400); shot('02-appearance'); console.log('items', await page.evaluate(() => [...document.querySelectorAll('.theme-menu .theme-menu-item')].map((e) => e.textContent.trim()).join('|')))
  await page.evaluate(() => document.querySelector('.theme-menu-mask').click()); await sleep(300)
  if (!(await page.$('.sidebar-left .tree-item'))) { await page.evaluate(() => [...document.querySelectorAll('.rail-btn')].find((b) => /Files/.test(b.textContent)).click()); await sleep(1500) }
  await row('Timeline').catch((e) => console.log(e.message))
  const state = () => page.evaluate(() => [document.documentElement.getAttribute('data-theme'), document.documentElement.getAttribute('data-glass'), document.documentElement.hasAttribute('data-glass-window')].join(' '))
  for (const w of ['valley.jpg', 'dunes.jpg', 'white.png', 'black.png', 'busy.png']) {
    wall(w); await sleep(1500)
    for (const [t, theme] of [[0, 'light'], [1, 'dark']]) {
      await pick(t)
      for (const [g, glass] of [[3, 'off'], [4, 'frosted'], [5, 'clear']]) {
        if (glass === 'off' && w !== 'valley.jpg') continue
        await pick(g); console.log(w, theme, glass, '=>', await state()); await sleep(400)
        shot(`${w.split('.')[0]}-${theme}-${glass}`)
        if (w === 'valley.jpg' || w === 'dunes.jpg') { await page.click('.project-switcher'); await sleep(500); shot(`${w.split('.')[0]}-${theme}-${glass}-menu`); await page.evaluate(() => document.querySelector('.switcher-mask')?.click()); await sleep(200) }
      }
    }
  }
  // without focus, and full screen
  await pick(0); await pick(4); wall('valley.jpg'); await sleep(800)
  try { execFileSync('/usr/bin/open', ['-a', 'Finder']); await sleep(1500); shot('unfocused-light'); execFileSync('/usr/bin/open', ['-a', process.argv[2].replace(/\/Contents\/.*/, '')]); await sleep(1000) } catch (e) { console.log(e.message) }
  try {
    const cdp = await page.createCDPSession(); const { windowId } = await cdp.send('Browser.getWindowForTarget')
    await cdp.send('Browser.setWindowBounds', { windowId, bounds: { windowState: 'fullscreen' } }); await sleep(3000); shot('fullscreen-light')
    await cdp.send('Browser.setWindowBounds', { windowId, bounds: { windowState: 'normal' } }); await sleep(3000)
  } catch (e) { console.log('fullscreen', e.message) }
  // a short movie, to learn whether the runner can record
  await pick(0); await pick(4); wall('valley.jpg'); await sleep(1500)
  const rec = spawn('/usr/sbin/screencapture', ['-v', '-V', '8', `${out}/try.mov`], { stdio: 'inherit' })
  const done = new Promise((r) => rec.on('exit', r)); await sleep(2000)
  await page.click('.project-switcher'); await sleep(1500); await page.evaluate(() => document.querySelector('.switcher-mask').click()); await sleep(800); await pick(5); await done
  try { console.log(execFileSync('defaults', ['write', 'com.apple.universalaccess', 'reduceTransparency', '-bool', 'true']).toString()) } catch (e) { console.log('no access to reduceTransparency', e.message) }
  await sleep(2500); console.log('reduced =>', await state()); shot('reduced-transparency')
}
