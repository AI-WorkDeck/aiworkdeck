// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// C17 item 4 (lane C 0.91.2 retest): in desktop client mode the message centre still said
// 「请先连接 AI WorkDeck 账户」 above the client's project conversation and offered 新建会话 / 邀请码加入,
// which need an AI WorkDeck account the client doesn't have. Actual Vue component in Chrome, synthetic fixtures.
import test from 'node:test'
import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { readFileSync, existsSync } from 'node:fs'
import { createRequire } from 'node:module'
import zh from '../../src/locales/zh-CN/messageCenter.js'
const require = createRequire(import.meta.url), { parse, compileStyle, compileTemplate } = require('@vue/compiler-sfc'), puppeteer = require('puppeteer-core')
const executablePath = process.env.MESSAGE_BROWSER_EXECUTABLE || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'
const read = rel => readFileSync(new URL('../../src/' + rel, import.meta.url), 'utf8')
function component(file, name) {
  const d = parse(read(`components/messages/${file}.vue`)).descriptor, scope = `data-v-${name.toLowerCase()}`
  const render = compileTemplate({ source: d.template.content, filename: file, id: scope, scoped: true }).code
    .replace(/import \{([^}]+)\} from "vue"/g, (_, imports) => `const {${imports.replace(/ as /g, ': ')}} = Vue`)
    .replace('export function render', 'function render')
  return { js: `const ${name} = (() => { const options = (()=>{${d.script.content.replace(/^import .*$/gm, '').replace('export default', 'return')}})(); ${render}; return {...options, render, __scopeId: '${scope}'}; })();`, css: compileStyle({ source: d.styles[0].content, filename: file, id: scope, scoped: true }).code }
}
const child = component('MessageConversationPane', 'MessageConversationPane'), parent = component('MessageCenterPane', 'MessageCenterPane')
const targetsCode = read('utils/messageTargets.js').replace('export function', 'function')
const CONNECT = '请先连接 AI WorkDeck 账户'

// Values written into the inline <script> below: JSON, with the characters that could end the script element or
// break a JS string literal escaped (CodeQL js/bad-code-sanitization).
const UNSAFE = { '<': '\\u003C', '>': '\\u003E', '/': '\\u002F', '\u2028': '\\u2028', '\u2029': '\\u2029' }
const scriptJson = value => JSON.stringify(value).replace(/[<>/\u2028\u2029]/g, c => UNSAFE[c])

function page(role) {
  return `<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><style>body{margin:0}#app{height:100vh}${child.css}${parent.css}</style></head><body><div id="app"></div><script src="/vue.js"></script><script>
const listeners=new Map();const uni={$on:(e,f)=>{if(!listeners.has(e))listeners.set(e,new Set());listeners.get(e).add(f)},$off:(e,f)=>listeners.get(e)?.delete(f),$emit:(e)=>{for(const f of listeners.get(e)||[])f()}};
const ACCOUNT_CHANGED_EVENT='account-changed';const requireAccount=async()=>false;const messageCenterIdentity=()=>'synthetic-client';const mentionsAssistant=()=>false;
const getCurrentUser=()=>({id:3,role:${scriptJson(role)}});
const messageCenterRequest=async(action,params={},projectId)=>{const response=await fetch('/api/message-center/action',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({action,params,projectId})});const data=await response.json();if(!response.ok)throw new Error(data.message);return data};
${targetsCode}${child.js}const AssignmentEntryDetail={props:['notice','opening','canOpenAssignments'],render:()=>null};const isFailedAssignmentNotice=()=>false;const assignmentTriggerLabel=()=>'';${parent.js}
const i18n=${scriptJson(zh)};const app=Vue.createApp({render:()=>Vue.h(MessageCenterPane,{currentProjectId:9,openTarget:async()=>{},onVnodeMounted:(vn)=>{window.pane=vn.component.proxy}})});app.config.globalProperties.$t=(key,args)=>{let text=i18n[key.split('.').at(-1)]||key;for(const [k,v]of Object.entries(args||{}))text=text.replace('{'+k+'}',v);return text};window.vm=app.mount('#app');</script></body></html>`
}

async function render(t, role) {
  const conversation = { id: 'synthetic-matter', sourceId: 'dd-client', connectionId: 'c1', title: '合成案卷 · 项目沟通', type: 'GROUP', role: 'MEMBER', unreadCount: 0 }
  const html = page(role)
  const server = createServer(async (req, res) => {
    if (req.url === '/vue.js') { res.setHeader('Content-Type', 'text/javascript'); res.end(readFileSync(require.resolve('vue/dist/vue.global.js'))); return }
    if (req.url !== '/api/message-center/action') { res.setHeader('Content-Type', 'text/html; charset=utf-8'); res.end(html); return }
    let raw = ''; for await (const chunk of req) raw += chunk
    const body = JSON.parse(raw)
    res.setHeader('Content-Type', 'application/json')
    if (body.action === 'list') { res.end(JSON.stringify({ conversations: [conversation], notifications: [], counts: {}, projects: [], cloudStatus: 'unavailable', cloudError: CONNECT })); return }
    // im(...) without an AI WorkDeck account: ImGatewayService refuses every call
    res.statusCode = 400; res.end(JSON.stringify({ message: CONNECT }))
  })
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
  const browser = await puppeteer.launch({ executablePath, headless: true, defaultViewport: { width: 1100, height: 760 } })
  t.after(async () => { await browser.close(); await new Promise(resolve => server.close(resolve)) })
  const tab = await browser.newPage(), errors = []
  tab.on('pageerror', error => errors.push(error.message))
  await tab.goto(`http://127.0.0.1:${server.address().port}`)
  try {
    await tab.waitForSelector('.inbox-row', { timeout: 10000 })
    await tab.waitForFunction(() => window.pane.identityLoaded === true, { timeout: 10000 })
  } catch (e) {
    throw new Error(`${e.message}; page errors: ${JSON.stringify(errors)}; state: ${await tab.evaluate(() => JSON.stringify({ n: window.pane.conversations.length, error: window.pane.error, loading: window.pane.loading, id: window.pane.identityLoaded, cat: window.pane.category, reason: window.pane.projectReason }))}`)
  }
  return { tab, errors }
}

test('C17-4: a client in desktop client mode sees their conversation without a connect-account hint or account-only actions', { skip: !existsSync(executablePath), timeout: 30000 }, async t => {
  const { tab, errors } = await render(t, 'CLIENT')
  const text = await tab.$eval('.center-list', el => el.textContent)
  assert.doesNotMatch(text, /请先连接 AI WorkDeck 账户/)
  assert.equal(await tab.$('.list-actions'), null, '新建会话 / 邀请码加入 need an AI WorkDeck account')
  assert.match(text, /合成案卷 · 项目沟通/)
  assert.deepEqual(errors, [])
  if (process.env.MESSAGE_SCREENSHOT_DIR) await tab.screenshot({ path: process.env.MESSAGE_SCREENSHOT_DIR + '/c17-4-client-mode.png' })
})

test('C17-4: a lawyer without a connected account still gets the hint and the actions', { skip: !existsSync(executablePath), timeout: 30000 }, async t => {
  const { tab } = await render(t, 'USER')
  await tab.evaluate(() => { window.pane.conversations = window.pane.conversations.map(row => ({ ...row, sourceId: 'im' })) })
  await tab.waitForSelector('.list-actions')
  assert.match(await tab.$eval('.center-list', el => el.textContent), /请先连接 AI WorkDeck 账户/)
})
