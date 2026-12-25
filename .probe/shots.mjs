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
  if (!(await page.$('.sidebar-left .tree-item'))) { await page.evaluate(() => [...document.querySelectorAll('.rail-btn')].find((b) => /文件|资源/.test(b.textContent)).click()); await sleep(1500) }
  await go('.sidebar-left .tree-item', '时间线'); await sleep(1500)
  await go('.sidebar-left .tree-item', '违约金'); await sleep(25000)
  await page.evaluate(() => [...document.querySelectorAll('.libre-editor-wrapper *')].filter((e) => !e.children.length && /^(暂不|以后再说|暂时不|稍后)/.test(e.textContent.trim())).forEach((e) => e.click())); await sleep(800)
  console.log('real pointer', real)
  for (const w of ['valley.jpg', 'dunes.jpg', 'white.png', 'black.png', 'busy.png']) {
    wall(w); await sleep(1800)
    for (const theme of ['浅色', '深色']) for (const g of ['关闭', '磨砂', '通透']) {
      if (g === '关闭' && w !== 'valley.jpg') continue
      await set(theme, g); shot(`${w.split('.')[0]}-${{ 浅色: 'light', 深色: 'dark' }[theme]}-${{ 关闭: 'off', 磨砂: 'frosted', 通透: 'clear' }[g]}`)
      if (/valley|dunes|white/.test(w) && g !== '关闭') { await page.click('.project-switcher'); await sleep(900); shot(`${w.split('.')[0]}-${{ 浅色: 'light', 深色: 'dark' }[theme]}-${{ 关闭: 'off', 磨砂: 'frosted', 通透: 'clear' }[g]}-menu`); await close('.switcher-mask'); await sleep(400) }
    }
  }
  // every kind of menu, filmed while it opens
  const film = async (name, theme, open, shut) => {
    await set(theme, '通透'); wall('valley.jpg'); await sleep(1200)
    execFileSync('cliclick', ['m:1500,700']); await sleep(500); const rec = spawn('/usr/sbin/screencapture', ['-v', '-V', '4', `${out}/open-${theme === '浅色' ? 'light' : 'dark'}-${name}.mov`], { stdio: 'inherit' }); const done = new Promise((r) => rec.on('exit', r)); await sleep(2200)
    try { await open() } catch (e) { console.log('film', name, e.message) } await done; shot(`open-${theme === '浅色' ? 'light' : 'dark'}-${name}`); try { await shut() } catch (e) { console.log('shut', name, e.message) } await sleep(400)
  }
  for (const skin of ['暮光', '极光', '水墨', 'Twilight', 'Aurora', 'Ink']) {
    await page.click('.theme-btn'); await sleep(300); const ok = await page.evaluate((t) => { const e = [...document.querySelectorAll('.theme-skin-item')].find((e) => e.textContent.includes(t)); if (e) e.click(); return !!e }, skin); await close('.theme-menu-mask'); if (!ok) continue
    for (const theme of ['浅色', '深色']) { await set(theme, '通透'); await page.click('.project-switcher'); await sleep(700); shot(`skin-${skin}-${theme === '浅色' ? 'light' : 'dark'}`); await close('.switcher-mask'); await sleep(200) }
  }
  await page.click('.theme-btn'); await sleep(300); await page.evaluate(() => document.querySelectorAll('.theme-skin-item')[0].click()); await close('.theme-menu-mask'); await sleep(500)
  for (const theme of ['浅色', '深色']) {
    if (theme === '浅色') console.log('page', JSON.stringify(await page.evaluate(() => document.querySelector('.header-lang-picker')?.outerHTML.slice(0, 200))))
    await film('project', theme, () => page.click('.project-switcher'), () => close('.switcher-mask'))
    await film('appearance', theme, () => page.click('.theme-btn'), () => close('.theme-menu-mask'))
    await film('language', theme, () => page.click('.header-lang-picker .awd-lang-trigger'), () => page.click('.header-lang-picker .awd-lang-trigger'))
    await film('context', theme, async () => { const c = await centre('.sidebar-left .tree-item', '客户摘要'); await page.mouse.click(...c, { button: 'right' }) }, () => page.keyboard.press('Escape'))
    await page.mouse.click(700, 500); await sleep(300)
    await film('dialog', theme, async () => { const c = await centre('.sidebar-left .tree-item', '客户摘要'); await page.mouse.click(...c, { button: 'right' }); await sleep(250); await page.evaluate(() => [...document.querySelectorAll('.context-menu-item')].find((e) => /重命名/.test(e.textContent)).click()) }, () => page.keyboard.press('Escape'))
  }
  const scene = async (name, w, theme) => {
    await set(theme, '关闭'); wall(w); execFileSync('cliclick', ['m:960,1040']); await sleep(2500)
    const rec = spawn('/usr/sbin/screencapture', ['-v', '-V', '20', `${out}/${name}.mov`], { stdio: 'inherit' }); const done = new Promise((r) => rec.on('exit', r)); await sleep(2200)
    await menu(); await sleep(700); await choose('磨砂'); await sleep(1700); await choose('通透'); await sleep(1500); await close('.theme-menu-mask'); await sleep(300)
    await go('.sidebar-left .tree-item', '时间线'); await sleep(900)
    await go('.project-switcher'); await sleep(900); await go('.switcher-item', '项目概览', false); await sleep(700); await go('.switcher-item', '核验', false); await sleep(600); await close('.switcher-mask'); await sleep(500)
    await go('.sidebar-left .tree-item', '违约金'); await sleep(600); execFileSync('cliclick', ['-e', '130', 'm:960,700']); await done
  }
  for (const [n, w, t] of [['a-light-valley', 'valley.jpg', '浅色'], ['b-dark-valley', 'valley.jpg', '深色'], ['c-light-dunes', 'dunes.jpg', '浅色'], ['d-dark-dunes', 'dunes.jpg', '深色']]) await scene(n, w, t)
  await set('浅色', '磨砂'); wall('valley.jpg'); await sleep(1500)
  execFileSync('/usr/bin/open', ['-a', 'Finder']); await sleep(1800); shot('unfocused'); execFileSync('/usr/bin/open', ['-a', process.argv[2].replace(/\/Contents\/.*/, '')]); await sleep(1200)
  execFileSync('cliclick', ['kd:cmd,ctrl', 't:f', 'ku:cmd,ctrl']); await sleep(3500); shot('fullscreen'); execFileSync('cliclick', ['kd:cmd,ctrl', 't:f', 'ku:cmd,ctrl']); await sleep(3500)
  execFileSync('defaults', ['write', 'com.apple.universalaccess', 'reduceTransparency', '-bool', 'true']); await sleep(2500)
  console.log('reduced =>', await page.evaluate(() => document.documentElement.getAttribute('data-glass'))); execFileSync('defaults', ['write', 'com.apple.universalaccess', 'reduceTransparency', '-bool', 'false']); await sleep(1500)
}
