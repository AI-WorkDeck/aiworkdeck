// Q-only harness (never merged): evaluate an expression in the AWD renderer (CDP) or main process (inspector).
// usage: node cdp.mjs renderer|main <port> <expression>  -> prints JSON value
const [kind, port, expr] = process.argv.slice(2)
const list = await (await fetch(`http://127.0.0.1:${port}/json/list`)).json()
const t = kind === 'main' ? list[0] : list.find(t => t.type === 'page' && /index\.html/.test(t.url)) || list.find(t => t.type === 'page')
if (!t) { console.error('no target ' + JSON.stringify(list.map(t => t.url))); process.exit(2) }
const ws = new WebSocket(t.webSocketDebuggerUrl)
let id = 0; const pending = new Map()
const call = (method, params = {}) => new Promise((res, rej) => { const i = ++id; pending.set(i, { res, rej }); ws.send(JSON.stringify({ id: i, method, params })) })
ws.onmessage = e => { const m = JSON.parse(e.data); const p = pending.get(m.id); if (!p) return; pending.delete(m.id); m.error ? p.rej(new Error(JSON.stringify(m.error))) : p.res(m.result) }
await new Promise((r, j) => { ws.onopen = r; ws.onerror = j })
setTimeout(() => { console.error('timeout'); process.exit(3) }, 60000)
if (expr.startsWith('TYPE:')) { // focus selector then insert text key by key
  const [sel, text] = expr.slice(5).split('|')
  const f = await call('Runtime.evaluate', { expression: `(()=>{const el=document.querySelector(${JSON.stringify(sel)}); if(!el) return null; el.focus(); return {tag:el.tagName, sc:el.spellcheck, cls:String(el.className).slice(0,80)}})()`, returnByValue: true })
  if (!f.result.value) { console.log(JSON.stringify({ focused: null })); process.exit(0) }
  for (const ch of text) { await call('Input.insertText', { text: ch }); await new Promise(r => setTimeout(r, 60)) }
  console.log(JSON.stringify({ focused: f.result.value, typed: text.length })); process.exit(0)
}
const r = await call('Runtime.evaluate', { expression: expr, awaitPromise: true, returnByValue: true, includeCommandLineAPI: true })
if (r.exceptionDetails) { console.error(JSON.stringify(r.exceptionDetails)); process.exit(1) }
console.log(JSON.stringify(r.result.value)); process.exit(0)
