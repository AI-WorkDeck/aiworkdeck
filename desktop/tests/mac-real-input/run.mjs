// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Test only (dev-board#3089).
import fs from 'node:fs'
import path from 'node:path'
import * as L from './lib.mjs'
const { R, log, sleep, until, os_, shot, sh, save } = L

async function probe() {
  R.state0 = await os_('state'); log(R.state0); shot('desktop')
  // 1. An app without any debugging port: what lands in its file can only come from the system keyboard.
  const f = path.join(process.env.RUNNER_TEMP, 'proof.txt'); fs.writeFileSync(f, '')
  sh('/usr/bin/open', ['-a', 'TextEdit', f]); await sleep(5000)
  const t = await os_('type 80 systemkeys123'); await sleep(500); shot('textedit-typed'); await os_('key 1 c'); await sleep(1500)
  R.textEdit = { front: t.front, file: fs.readFileSync(f, 'utf8').trim() }; log(R.textEdit); save()
  // 2. The app itself.
  await L.launch(); await L.openProject(L.DOCS); await L.openByCode('doc-a.docx'); shot('app-open')
  await L.watch(); const before = (await os_('state')).counters, p = await L.bodyPoint('doc-a.docx')
  const c = await os_(`clicktype ${p.x} ${p.y} 600 90 realkeys456`); await sleep(1500); shot('app-typed')
  const s = await L.seen(); const st = await os_('state')
  R.app = { front: c.front, state: st, keysCounted: st.counters.keyDown - before.keyDown, clicksCounted: st.counters.leftMouseDown - before.leftMouseDown, events: s.ev, msgs: s.msgs }
  await until(async () => (await L.disk('doc-a.docx')).includes('realkeys456'), 'autosave', 60).catch(e => { R.app.saveError = e.message })
  R.app.disk = (await L.disk('doc-a.docx')).slice(0, 200); log(R.app); save()
  R.quit = await L.quit()
  R.ok = R.state0.onConsole && !R.state0.locked && R.textEdit.file === 'systemkeys123' && R.app.front.name.includes('WorkDeck') && R.app.keysCounted === 11 && R.app.disk.includes('realkeys456')
  if (!R.ok) process.exitCode = 1
}
try {
  if (process.env.ITEMS === 'probe') await probe()
  else await (await import('./items.mjs')).default()
} catch (e) { R.error = e.stack; console.error(e); process.exitCode = 1; shot('failure') } finally {
  save(); L.osEnd(); L.killApp(); log('RESULT ' + JSON.stringify({ ok: R.ok, error: R.error }))
  setTimeout(() => process.exit(), 1500)
}
