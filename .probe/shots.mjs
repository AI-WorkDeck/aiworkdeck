export default async function ({ page, out, sleep, wall, shot, spawn, execFileSync }) {
  const offset = await page.evaluate(() => [screenX, screenY]); console.log('offset', offset)
  let real = true
  const centre = (sel, text) => page.evaluate((sel, text) => { const e = [...document.querySelectorAll(sel)].find((e) => !text || e.textContent.includes(text)); if (!e) return null; const r = e.getBoundingClientRect(); return [Math.round(r.x + Math.min(r.width / 2, 90)), Math.round(r.y + r.height / 2)] }, sel, text)
  const go = async (sel, text, press = true) => { // a real pointer, moving at a calm pace
    const c = await centre(sel, text); if (!c) throw new Error('missing ' + sel + ' ' + text)
    const at = `${c[0] + offset[0]},${c[1] + offset[1]}`
    try { execFileSync('cliclick', ['-e', '130', `m:${at}`, ...(press ? ['w:90', `c:${at}`] : [])], { timeout: 15000 }) } catch (e) { console.log('cliclick', e.message); real = false; if (press) await page.mouse.click(...c) }
  }
  const glass = { Off: 1, Frosted: 1, Clear: 1 }
  const menu = () => go('.theme-btn')
  const choose = (t) => go('.theme-menu .theme-menu-item', t)
  const close = (sel) => page.evaluate((s) => document.querySelector(s)?.click(), sel)
  const set = async (theme, g) => { await page.click('.theme-btn'); await sleep(250); for (const t of [theme, g]) { if (!(await page.$('.theme-menu'))) { await page.click('.theme-btn'); await sleep(250) } await page.evaluate((t) => [...document.querySelectorAll('.theme-menu .theme-menu-item')].find((e) => e.textContent.trim() === t).click(), t); await sleep(250) } await close('.theme-menu-mask'); await sleep(1100) }
  if (!(await page.$('.sidebar-left .tree-item'))) { await page.evaluate(() => [...document.querySelectorAll('.rail-btn')].find((b) => /Files/.test(b.textContent)).click()); await sleep(1500) }
  await go('.sidebar-left .tree-item', 'Timeline'); await sleep(1500)
  await go('.sidebar-left .tree-item', 'Letter to the supplier'); await sleep(25000)
  console.log('real pointer', real)
  for (const w of ['valley.jpg', 'dunes.jpg', 'white.png', 'black.png', 'busy.png']) {
    wall(w); await sleep(1800)
    for (const theme of ['Light', 'Dark']) for (const g of ['Off', 'Frosted', 'Clear']) {
      if (g === 'Off' && w !== 'valley.jpg') continue
      await set(theme, g); shot(`${w.split('.')[0]}-${theme}-${g}`)
      if (/valley|dunes|white/.test(w) && g !== 'Off') { await page.click('.project-switcher'); await sleep(900); shot(`${w.split('.')[0]}-${theme}-${g}-menu`); await close('.switcher-mask'); await sleep(400) }
    }
  }
  const scene = async (name, w, theme) => {
    await set(theme, 'Off'); wall(w); execFileSync('cliclick', ['m:960,1040']); await sleep(2500)
    const rec = spawn('/usr/sbin/screencapture', ['-v', '-V', '21', `${out}/${name}.mov`], { stdio: 'inherit' }); const done = new Promise((r) => rec.on('exit', r)); await sleep(2200)
    await menu(); await sleep(700); await choose('Frosted'); await sleep(1700); await choose('Clear'); await sleep(1500); await close('.theme-menu-mask'); await sleep(300)
    await go('.sidebar-left .tree-item', 'Timeline'); await sleep(900)
    await go('.project-switcher'); await sleep(900); await go('.switcher-item', 'Project Overview', false); await sleep(700); await go('.switcher-item', 'Verify', false); await sleep(600); await close('.switcher-mask'); await sleep(500)
    await go('.sidebar-left .tree-item', 'Letter'); await sleep(600); execFileSync('cliclick', ['-e', '130', 'm:960,700']); await done
  }
  for (const [n, w, t] of [['a-light-valley', 'valley.jpg', 'Light'], ['b-dark-valley', 'valley.jpg', 'Dark'], ['c-light-dunes', 'dunes.jpg', 'Light'], ['d-dark-dunes', 'dunes.jpg', 'Dark']]) await scene(n, w, t)
  await set('Light', 'Frosted'); wall('valley.jpg'); await sleep(1500)
  execFileSync('/usr/bin/open', ['-a', 'Finder']); await sleep(1800); shot('unfocused'); execFileSync('/usr/bin/open', ['-a', process.argv[2].replace(/\/Contents\/.*/, '')]); await sleep(1200)
  execFileSync('cliclick', ['kd:cmd,ctrl', 't:f', 'ku:cmd,ctrl']); await sleep(3500); shot('fullscreen'); execFileSync('cliclick', ['kd:cmd,ctrl', 't:f', 'ku:cmd,ctrl']); await sleep(3500)
  execFileSync('defaults', ['write', 'com.apple.universalaccess', 'reduceTransparency', '-bool', 'true']); await sleep(2500)
  console.log('reduced =>', await page.evaluate(() => document.documentElement.getAttribute('data-glass'))); execFileSync('defaults', ['write', 'com.apple.universalaccess', 'reduceTransparency', '-bool', 'false']); await sleep(1500)
}
