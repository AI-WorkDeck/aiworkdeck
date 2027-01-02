// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 编辑器上方的每一条提示，出现、换文字、消失，都不许推动文档，也不许盖住文档第一行（Word、Excel、PPT）。
// 推动一次，单击的按下和抬起就落在两处，成了拖选，接着打的字把选中的原文换掉。
//
// 真组件（uni H5 构建）、真样式，无头 Chrome；引擎页用一个文本框代替，不验证真引擎。
// 工作台页面上的提示块直接从 project-overview.vue 的源码里取，位置照它在页面里的位置放。
//
//   npm run test:lowa-notices
// Env: NOTICES_FRONTEND  换一份前端源码来跑（对着旧代码验证本用例会红）
//      NOTICES_OUT       截图与结果目录（默认系统临时目录）
//      NOTICES_SKIP_BUILD  接着用上一次的构建
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import http from 'node:http'
import { spawn } from 'node:child_process'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { baseParse } from '@vue/compiler-dom'
import { parse as parseSfc } from '@vue/compiler-sfc'
import { CHROME, loadPuppeteer } from './_boot.mjs'

const here = path.dirname(fileURLToPath(import.meta.url)), frontend = path.resolve(here, '../..')
const code = path.resolve(process.env.NOTICES_FRONTEND || frontend)
const wanted = path.resolve(process.env.NOTICES_OUT || path.join(os.tmpdir(), 'notices-do-not-move-document'))
fs.mkdirSync(wanted, { recursive: true })
const out = fs.realpathSync(wanted) // uni mounts the app only when main.js is at its real path
const root = path.join(out, 'build'), ws = path.join(root, 'ws'), src = path.join(ws, 'src'), dist = path.join(ws, 'dist')
const PORT = Number(process.env.NOTICES_PORT || 8968), ORIGIN = 'http://127.0.0.1:' + PORT
const write = (to, text) => { fs.mkdirSync(path.dirname(to), { recursive: true }); fs.writeFileSync(to, text) }
const wait = ms => new Promise(r => setTimeout(r, ms))

// ---------- the workbench's own notice blocks, cut from its source ----------
function workbenchBlocks() {
  const nodes = node => [node, ...(node.children || []).flatMap(nodes)]
  const hasClass = (node, name) => node.props?.some(p => p.name === 'class' && p.value?.content.split(' ').includes(name))
  const shownFor = (node, text) => node.props?.some(p => p.name === 'if' && p.exp?.content.includes(text))
  const page = baseParse(parseSfc(fs.readFileSync(path.join(code, 'src/pages/project-overview/project-overview.vue'), 'utf8')).descriptor.template.content).children.find(n => n.type === 1)
  const main = page.children.findIndex(n => n.type === 1 && hasClass(n, 'main-layout'))
  const tasks = page.children.map((n, i) => [n, i]).filter(([n]) => n.type === 1 && shownFor(n, 'restartPendingTasks.length'))
  const pane = nodes(page).find(n => n.type === 1 && hasClass(n, 'pane-left'))
  const bar = pane.children.findIndex(n => n.tag === 'AssistantFileBar'), next = pane.children.slice(bar + 1).find(n => n.type === 1)
  return {
    above: tasks.filter(([, i]) => i < main).map(([n]) => n.loc.source).join('\n'),
    status: nodes(page.children.find(n => n.type === 1 && hasClass(n, 'status-bar'))).filter(n => n.type === 1 && shownFor(n, 'restartPendingTasks.length')).map(n => n.loc.source).join('\n'),
    below: tasks.filter(([, i]) => i > main).map(([n]) => n.loc.source).join('\n'),
    assistant: pane.children[bar].loc.source + (next?.props.some(p => p.name === 'else-if') ? next.loc.source : ''),
  }
}

// ---------- build ----------
async function build() {
  fs.rmSync(root, { recursive: true, force: true })
  fs.mkdirSync(path.join(src, 'pages/host'), { recursive: true })
  fs.symlinkSync(path.resolve(code, '../shared'), path.join(root, 'shared'), 'dir')
  fs.symlinkSync(path.join(frontend, 'node_modules'), path.join(ws, 'node_modules'), 'dir')
  for (const d of fs.readdirSync(path.join(code, 'src'), { withFileTypes: true })) if (d.isDirectory() && d.name !== 'pages') fs.symlinkSync(path.join(code, 'src', d.name), path.join(src, d.name), 'dir')
  for (const d of fs.readdirSync(path.join(code, 'src/pages'))) fs.symlinkSync(path.join(code, 'src/pages', d), path.join(src, 'pages', d), 'dir')
  for (const f of ['src/uni.scss', 'package.json']) fs.copyFileSync(path.join(code, f), path.join(ws, f))
  write(path.join(ws, 'index.html'), '<!doctype html><html><head><meta charset="UTF-8"></head><body><div id="app"></div><script type="module" src="/src/main.js"></script></body></html>')
  write(path.join(src, 'pages.json'), JSON.stringify({ pages: [{ path: 'pages/host/index', style: { navigationStyle: 'custom' } }], globalStyle: { navigationStyle: 'custom', rpxCalcMaxDeviceWidth: 0 } }))
  write(path.join(src, 'manifest.json'), JSON.stringify({ name: 'Notices QA', appid: '__UNI__NOTICES_QA', versionName: '1.0.0', h5: { router: { mode: 'hash' } } }))
  const app = fs.readFileSync(path.join(code, 'src/App.vue'), 'utf8')
  write(path.join(src, 'App.vue'), '<script>export default {}</script>\n' + app.slice(app.indexOf('<style')))
  write(path.join(src, 'harness-setup.js'), `import { createI18n } from 'vue-i18n'
const q = new URLSearchParams(location.search), locale = q.get('locale') || 'zh-CN', messages = {}
for (const [p, m] of Object.entries(import.meta.glob('./locales/{zh-CN,en-US,ar-SA}/*.js', { eager: true }))) {
  const [, , lang, name] = p.split('/'); (messages[lang] ||= {})[name.replace('.js', '')] = m.default || m
}
const look = () => { const e = document.documentElement; e.lang = locale; e.dir = locale === 'ar-SA' ? 'rtl' : 'ltr'; e.setAttribute('data-theme', q.get('theme') || 'light') }
look(); setTimeout(look, 0)
export const i18n = createI18n({ legacy: true, locale, messages, missingWarn: false, fallbackWarn: false })`)
  const globals = { EditorNoticeRow: 'EditorNoticeRow.vue', OfficeRecoveryBar: 'OfficeRecoveryBar.vue', PendingRevisionBar: 'PendingRevisionBar.vue', AssignmentDraftBar: 'assignments/AssignmentDraftBar.vue', AssistantFileBar: 'assistants/AssistantFileBar.vue' }
  const present = Object.entries(globals).filter(([, f]) => fs.existsSync(path.join(code, 'src/components', f)))
  write(path.join(src, 'main.js'), `import { createSSRApp } from 'vue'; import App from './App.vue'; import { i18n } from './harness-setup.js';
${present.map(([n, f]) => `import ${n} from './components/${f}';`).join('\n')}
export function createApp(){const app=createSSRApp(App);app.use(i18n);${present.map(([n]) => `app.component('${n}',${n});`).join('')}return {app};}`)
  const blocks = workbenchBlocks()
  write(path.join(src, 'pages/host/index.vue'), `<template>
<view class="qa-page">
  ${blocks.above}
  <view class="qa-pane">
    ${blocks.assistant}
    <LibreOfficeEditor ref="ed" :file="activeFileLeft" :project-id="1" :can-write="true" :active="true" />
  </view>
  <view class="status-bar">${blocks.status}</view>
  ${blocks.below}
</view>
</template>
<script>
import LibreOfficeEditor from '@/components/LibreOfficeEditor.vue'
import { assistantTabMethods } from '@/pages/project-overview/assistantTab.js'
import { pendingRevisionStore } from '@/utils/pendingRevisionStore.js'
import { setSessionUser } from '@/utils/auth.js'
const NAMES = { docx: '服务合同.docx', xlsx: '付款计划.xlsx', pptx: '项目汇报.pptx' }
const { hasAssistantBar, assistantBarSpace } = assistantTabMethods
export default {
  components: { LibreOfficeEditor },
  provide: () => ({ assistantHost: { fileAction() {}, openMatterFile() {} } }),
  data() {
    const kind = new URLSearchParams(location.search).get('kind')
    return { restartPendingTasks: [], restartTasksOpen: false, restartRestoring: false, restartRecoveryFailed: false, assistants: [],
      activeFileLeft: { id: 1, uid: 'uid-1', name: NAMES[kind], fileType: kind, fileSize: 9, workspaceProjectId: 1, assistantId: 'a', savedToMatter: null } }
  },
  created() { setSessionUser({ id: 3, username: 'qa' }) },
  mounted() { window.__host = this; window.__ed = this.$refs.ed; window.__revisions = pendingRevisionStore },
  methods: {
    hasAssistantBar, ...(assistantBarSpace ? { assistantBarSpace } : {}),
    assistantById(id) { return this.assistants.find(a => a.id === id) || null },
    useLibreEditor: () => true, cancelRestartRecovery() {}, recoverRestartTask() {}, restartTaskLabel: task => '继续「' + task.conversationId + '」',
  },
}
</script>
<style lang="scss" scoped src="../project-overview/project-overview.scss"></style>
<style>
.qa-page { position: fixed; inset: 0; display: flex; flex-direction: column; background: var(--awd-bg); }
.qa-pane { position: relative; flex: 1; min-height: 0; display: flex; flex-direction: column; }
.qa-pane > .libre-editor-wrapper { flex: 1; min-height: 0; }
</style>`)
  write(path.join(ws, 'vite.config.mjs'), `import uni from '@dcloudio/vite-plugin-uni';const at=${JSON.stringify(pathToFileURL(path.resolve(code, '../brand/tools/vite-plugin-brand.mjs')).href)};const brand=(await import(at)).default;export default {root:${JSON.stringify(ws)},base:'./',plugins:[brand(),uni.default?uni.default():uni()],build:{outDir:${JSON.stringify(dist)},emptyOutDir:true,minify:false}}`)
  const log = []
  const run = spawn(process.execPath, [path.join(frontend, 'node_modules/@dcloudio/vite-plugin-uni/bin/uni.js'), 'build', '-p', 'h5', '--config', path.join(ws, 'vite.config.mjs')],
    { cwd: ws, env: { ...process.env, VITE_API_BASE_URL: ORIGIN, UNI_INPUT_DIR: src, UNI_OUTPUT_DIR: dist, UNI_PLATFORM: 'h5' }, stdio: ['ignore', 'pipe', 'pipe'] })
  run.stdout.on('data', b => log.push(b)); run.stderr.on('data', b => log.push(b))
  const exit = await new Promise((r, j) => { run.on('exit', r); run.on('error', j) })
  if (exit) throw Error('build failed\n' + log.join('').slice(-3000))
  // node_modules is a link outside the root: give its chunks names the browser can import (as in no-webgl.mjs)
  const odd = fs.readdirSync(path.join(dist, 'assets')).filter(n => n.startsWith('..-')), index = path.join(dist, 'index.html')
  if (odd.length) fs.writeFileSync(index, fs.readFileSync(index, 'utf8').replace('<head>', '<head><script type="importmap">' + JSON.stringify({ imports: Object.fromEntries(odd.map(n => [n, './assets/' + n])) }) + '</script>'))
}

// ---------- server: the build, a text box in place of the engine page, a backend that answers what is asked ----------
const LINE = 24
// The relay messages are the ones src/zetaoffice/editor-main.js sends for the user's own mouse and keyboard, and its
// answers when it is made active or given the keyboard: until it answers, the editor keeps what is typed to itself.
const ENGINE = `<!doctype html><meta charset=utf-8><style>html,body{margin:0;height:100%}textarea{display:block;width:100%;height:100%;border:0;padding:0 8px;font:16px/${LINE}px sans-serif;box-sizing:border-box}</style>
<textarea id=t>${Array.from({ length: 60 }, (_, i) => `第${i + 1}行 甲方应于三十日内付款，逾期按日计算违约金`).join('\n')}</textarea>
<script>const send = m => parent.postMessage({ __lo: 'lo-relay', ...m }, location.origin)
for (const type of ['pointerdown', 'pointerup', 'pointercancel']) document.addEventListener(type, () => send({ type: 'pointer', down: type === 'pointerdown' }), true)
document.addEventListener('keydown', e => send({ type: 'user-input', edit: e.key.length === 1 }), true)
let active = false
addEventListener('message', ({ data: m }) => {
  if (m?.__lo !== 'lo-relay' || !['set-active', 'focus-editor'].includes(m.type)) return
  const t = document.getElementById('t'), waking = m.type === 'set-active'
  if (waking) active = !!m.active
  if (active && !(waking && m.focus === false)) { window.focus(); t.focus() }
  send({ type: waking ? 'active-ack' : 'focus-ack', epoch: m.epoch, active, focused: active && document.hasFocus() && document.activeElement === t })
})</script>`
const MIME = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript', '.css': 'text/css', '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png', '.woff2': 'font/woff2' }
const server = http.createServer((req, res) => {
  const url = decodeURIComponent(req.url.split('?')[0]), kept = new URLSearchParams(req.headers.cookie?.match(/kept=([^;]*)/)?.[1] || '')
  const json = data => { res.writeHead(200, { 'Content-Type': 'application/json' }); res.end(JSON.stringify({ code: 200, success: true, data })) }
  res.setHeader('Cache-Control', 'no-store')
  if (/\/files\/1\/original$/.test(url)) return json({ original: kept.get('original') ? { id: 'o', keptAt: '2027-01-01T02:00:00Z' } : null, currentSha256: 'now', fileUid: 'uid-1' })
  if (/\/files\/1\/office-drafts$/.test(url)) return json(Array.from({ length: Number(kept.get('drafts')) }, (_, i) => ({ id: 'd' + i, sourceSha256: 'now', savedAt: '2027-01-01T03:00:00Z', context: {} })))
  if (url.endsWith('/content/input-recovery')) return json([])
  if (url.startsWith('/zetaoffice/')) { res.writeHead(200, { 'Content-Type': MIME['.html'] }); return res.end(ENGINE) }
  if (url.startsWith('/api/')) return json(null)
  const file = path.join(dist, url === '/' ? 'index.html' : path.normalize(url))
  if (!file.startsWith(dist + path.sep) || !fs.existsSync(file)) { res.writeHead(404); return res.end() }
  res.writeHead(200, { 'Content-Type': MIME[path.extname(file)] || 'application/octet-stream' }); res.end(fs.readFileSync(file))
})

// ---------- in the page: every notice, switched on, changed and switched off ----------
function installNotices() {
  const ed = window.__ed, host = window.__host, writer = ed.file.fileType === 'docx', long = '这一句很长，窄的地方放不下，要换行或省略。'.repeat(8)
  const settle = ms => new Promise(r => setTimeout(r, ms))
  const quiet = { ready: true, chromeInitialized: true, docLoadFailed: false, dirty: false, saving: false, savedThisSession: false, statusKey: 'ready', localSaveReason: '',
    officeLossWaiting: false, officeLossFindings: [], authorPromptNeeded: false, engineNotice: '', engineSilent: false, engineSilentLong: false, engineWordsMissing: false, openNotice: null, openNoticeClosed: false, revisionsNotShown: false, inputError: '', diskConflictCopyName: '', textLossCopyName: '', staleItems: [] }
  const set = patch => Object.assign(ed, patch)
  const kept = async (original, drafts) => { document.cookie = `kept=original=${original}&drafts=${drafts}`; await ed.$refs.officeRecoveryBar.refresh() }
  const revision = id => ({ id, fileId: 1, source: 'mcp', createdAt: '2027-01-01T02:00:00Z', edits: [{ find: '三十日', replace: '十五日' }] })
  const draft = entry => { const bar = ed.$refs.assignmentDraftBar; if (bar) Object.assign(bar, { settled: null }, entry) }
  const stale = linkKey => ({ linkKey, text: long, link: { targets: [{ id: 't', fileId: 2 }, { id: 'u', fileId: 3 }] } })
  const loss = kinds => ({ officeLossWaiting: kinds.length > 0, officeLossFindings: kinds.map(kind => ({ kind })) })
  const shown = selector => [...document.querySelectorAll(selector)].some(el => el.offsetHeight)
  // [name, selector that must be on screen after each step but the last, steps]; the last step takes the notice away
  const notices = [
    ['save-state', '.libre-save-bar', [() => set({ dirty: true }), () => set({ saving: true }), () => set({ saving: false, statusKey: 'saveFailed' }),
      () => set({ localSaveReason: 'DOCX_INVALID_XML' }), () => set({ localSaveReason: 'TEXT_LOSS_NOT_KEPT' }), () => set({ dirty: false, localSaveReason: '', statusKey: 'ready', savedThisSession: true }), () => set({ savedThisSession: false })]],
    ['not-applied', '.libre-not-applied', [() => set({ inputError: '刚才那处改动没有写进去' }), () => set({ inputError: long }), () => set({ inputError: '' })]],
    ['disk-conflict', '.libre-disk-conflict', [() => set({ diskConflictCopyName: '服务合同（副本）.docx' }), () => set({ diskConflictCopyName: long }), () => set({ diskConflictCopyName: '' })]],
    ['text-loss', '.libre-text-loss', [() => set({ textLossCopyName: '服务合同（副本）.docx' }), () => set({ textLossCopyName: long }), () => set({ textLossCopyName: '' })]],
    ['linked-passage', '.esb', [() => set({ staleItems: [stale('k1')] }), () => set({ staleItems: [stale('k1'), stale('k2')] }), () => set({ staleItems: [] })]],
    ['loss', '.libre-office-loss', [() => set(loss(['originalStoreFull'])), () => set(loss(['originalStoreFull', 'passwordRemoved', 'inspectionFailed'])), () => set(loss([]))]],
    ['recovery', '.office-recovery', [() => kept(1, 0), () => kept(1, 3), () => kept('', 1), () => kept('', 0)]],
    ['pending-revision', '.prb', [() => { window.__revisions.byProject['1'] = [revision('r1')] }, () => { window.__revisions.byProject['1'] = [revision('r1'), revision('r2')] }, () => { window.__revisions.byProject['1'] = [] }]],
    ...(writer ? [
      ['assignment-draft', '.adb', [() => draft({ entry: { id: 5 } }), () => draft({ actionError: long }), () => draft({ entry: null, actionError: '', settled: { decision: 'IGNORED', entry: { id: 5 } } }), () => draft({ entry: null })]],
      ['author-prompt', '.libre-author-prompt', [() => set({ authorPromptNeeded: true }), () => set({ authorPromptError: long }), () => set({ authorPromptNeeded: false, authorPromptError: '' })]],
    ] : []),
    ['engine silent', '.libre-engine-silent', [() => set({ engineSilent: true }), () => set({ engineSilentLong: true }), () => set({ engineWordsMissing: true }), () => set({ engineSilent: false, engineSilentLong: false, engineWordsMissing: false })]],
    ['engine', '.libre-engine-notice', [() => set({ engineNotice: '编辑器已重新打开' }), () => set({ engineNotice: long }), () => set({ engineNotice: '' })]],
    ['open-notice', '.libre-open-notice', [() => set({ openNoticeClosed: false, openNotice: { kinds: ['comment'] } }), () => set({ openNotice: { kinds: ['text', 'revision', 'comment', 'link', 'picture', 'toc'], savedBefore: true } }),
      () => set({ openNotice: { unverified: true } }), () => set({ openNotice: null, revisionsNotShown: true }), () => set({ openNotice: null, revisionsNotShown: false })]],
    ['restart-tasks', '.restart-recovery, .status-bar .status-item', [() => { host.restartPendingTasks = [{ conversationId: 'a' }] }, () => { host.restartPendingTasks = 'abcdefghijklmnopq'.split('').map(conversationId => ({ conversationId })) }, () => { host.restartPendingTasks = [] }]],
    ['assistant', '.afb', [() => { host.assistants = [{ id: 'a', name: '合同助理' }] }, () => { host.activeFileLeft.savedToMatter = { fileId: 2, projectId: 2, projectName: '示例案件' } }, () => { host.assistants = []; host.activeFileLeft.savedToMatter = null }]],
  ]
  // two or more at a time, as on the day text was lost: a failed save brings the loss bar and the kept-copy bar together
  const each = [...notices]
  const open = async () => { for (const [, , steps] of each) await steps[0]() }
  const close = async () => { for (const [, , steps] of each) await steps.at(-1)() }
  notices.push(['all-together', '.libre-engine-notice', [open, close]])

  // every place the document has been since: one look per frame
  const watch = () => {
    const start = place(), seen = []
    let on = true
    const frame = () => { const now = place(); if (now !== (seen.at(-1) || start)) seen.push(now); if (on) requestAnimationFrame(frame) }
    frame()
    return () => { on = false; return seen }
  }
  const place = () => { const r = document.querySelector('.libre-body').getBoundingClientRect(); return [r.top, r.height].join() }
  window.__qa = {
    quiet: () => set(quiet), place, shown, watch: () => { window.__qa.stop = watch() }, open, close, step: (name, i) => notices.find(n => n[0] === name)[2].at(i)(),
    names: notices.map(n => n[0]),
    async walk() {
      const report = []
      for (const [name, selector, steps] of notices) {
        const start = place(), stop = watch(), missing = []
        for (const [i, step] of steps.entries()) { await step(); await settle(70); if (shown(selector) !== (i < steps.length - 1)) missing.push(i) }
        await settle(40)
        report.push({ name, start, moved: stop(), missing })
      }
      return report
    },
    // what the mouse would meet on the document's first line, across its whole width
    firstLine(line) {
      const box = document.querySelector('.libre-body iframe').getBoundingClientRect()
      return Array.from({ length: 19 }, (_, i) => document.elementFromPoint(box.left + box.width * (i + 1) / 20, box.top + line / 2)).filter(el => el?.tagName !== 'IFRAME').map(el => el?.className || el?.tagName)
    },
    // every button of the notices: can it be clicked where it is drawn?
    unreachable(within) {
      const all = [...document.querySelectorAll(within)].filter(el => el.offsetHeight)
      return !all.length ? ['none found: ' + within] : all.filter(el => {
        el.scrollIntoView({ block: 'nearest', inline: 'nearest' })
        const r = el.getBoundingClientRect(), hit = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2)
        return !(hit && (el === hit || el.contains(hit)))
      }).map(el => el.textContent.trim() || el.className)
    },
  }
}

// ---------- run ----------
if (!process.env.NOTICES_SKIP_BUILD) await build()
await new Promise(r => server.listen(PORT, '127.0.0.1', r))
const puppeteer = await loadPuppeteer()
const browser = await puppeteer.launch({ executablePath: CHROME, headless: true, args: ['--no-sandbox', '--use-mock-keychain', '--password-store=basic', '--no-first-run'] })
const failures = []
const check = (ok, text) => { console.log((ok ? 'ok      ' : 'FAILED  ') + text); if (!ok) failures.push(text) }
async function openEditor(kind, { width = 1280, height = 800, query = '' } = {}) {
  const page = await browser.newPage()
  page.on('pageerror', e => check(false, kind + ' page error: ' + e.message))
  // Vue writes an error of an update to the console and goes on: the notices then stay as they were (the stand-in
  // backend does not have every file the page asks for, that one is no error of the page)
  page.on('console', m => { if (m.type() === 'error' && !m.text().startsWith('Failed to load resource')) check(false, kind + ' console error: ' + m.text().slice(0, 300)) })
  await page.setViewport({ width, height })
  await page.goto(`${ORIGIN}/?kind=${kind}${query}#/pages/host/index`)
  await page.waitForSelector('.libre-body iframe')
  await page.evaluate(installNotices)
  await page.evaluate(() => window.__qa.quiet())
  await wait(600)
  await page.evaluate(() => window.__qa.close())
  await wait(200)
  const frame = await (await page.$('.libre-body iframe')).contentFrame()
  await frame.waitForSelector('#t')
  return { page, frame }
}
const text = frame => frame.evaluate(() => { const t = document.getElementById('t'); return { selected: t.value.slice(t.selectionStart, t.selectionEnd), length: t.value.length } })
/** Press on a line of the document, change the notices while the button is down, release without moving, type a letter. */
async function clickWhile(page, frame, change) {
  const box = await (await page.$('.libre-body iframe')).boundingBox()
  await page.mouse.move(box.x + 120, box.y + LINE * 8.5)
  await page.mouse.down(); await change(); await wait(70)
  await page.mouse.move(box.x + 120, box.y + LINE * 8.5); await page.mouse.up()
  const before = await text(frame); await page.keyboard.type('X'); const after = await text(frame)
  return { selected: before.selected, lost: before.length + 1 - after.length }
}
/** What a letter typed now does: 'typed' when it went in at the caret, which was put behind the third letter of a line. */
async function typeAfter(page, frame, act) {
  const box = await (await page.$('.libre-body iframe')).boundingBox()
  await page.mouse.click(box.x + 120, box.y + box.height - LINE * 4); await wait(600)
  const at = await frame.evaluate(() => { const t = document.getElementById('t'); t.setSelectionRange(3, 3); return t.value.length })
  try { await act() } catch (e) { return e.message }
  await wait(150) // nobody types sooner after a click
  await page.keyboard.type('Z'); await wait(60)
  return frame.evaluate((before, t = document.getElementById('t')) => t.value.length === before + 1 && t.value[3] === 'Z' && t.selectionStart === 4 ? 'typed' : t.value.length === before ? 'the letter is lost' : 'the letter went elsewhere', at)
}

try {
  // one change at a time on a page just opened, the way notices come in use: each is there while it applies, and the
  // details open, close and keep up with what comes and goes
  for (const kind of ['docx', 'xlsx', 'pptx']) {
    const { page } = await openEditor(kind), wrong = []
    const look = async what => {
      await wait(120)
      const bad = await page.evaluate(() => {
        const ed = window.__ed, row = ed.$refs.noticeRow, due = { '.libre-not-applied:not(.libre-disk-conflict):not(.libre-text-loss)': ed.inputError, '.libre-disk-conflict': ed.diskConflictCopyName, '.libre-text-loss': ed.textLossCopyName, '.libre-office-loss': ed.officeLossWaiting, '.libre-engine-notice:not(.libre-open-notice)': ed.engineNotice }
        return Object.keys(due).filter(q => window.__qa.shown(q) !== !!due[q]).concat(row && row.open !== !!document.querySelector('.enr-body.is-panel') ? ['details'] : [])
      })
      if (bad.length) wrong.push(what + ': ' + bad)
    }
    const steps = [['not-applied', 0], ['not-applied', -1], ['disk-conflict', 0], ['disk-conflict', -1], ['text-loss', 0], ['engine', 0], ['engine', 1], ['disk-conflict', 0], ['not-applied', 0], 'details', ['loss', 1], ['text-loss', -1], 'details', ['engine', -1], ['loss', -1], ['not-applied', 1]]
    for (const step of steps) {
      if (step === 'details') await page.evaluate(() => document.querySelector('.enr-toggle')?.click())
      else await page.evaluate((n, i) => window.__qa.step(n, i), ...step)
      await look(String(step))
    }
    check(!wrong.length, `${kind}: notices coming and going one by one are each on screen while they apply` + (wrong.length ? `, wrong ${wrong.length} times: ${wrong.slice(0, 6).join('; ')}` : ''))
    await page.close()
  }

  for (const kind of ['docx', 'xlsx', 'pptx']) {
    const { page, frame } = await openEditor(kind)
    await page.screenshot({ path: path.join(out, kind + '-quiet.png') })
    for (const { name, start, moved, missing } of await page.evaluate(() => window.__qa.walk())) {
      check(!moved.length, `${kind} ${name}: the document stays where it is` + (moved.length ? `, top and height ${start} -> ${moved.join(' -> ')}` : ''))
      check(!missing.length, `${kind} ${name}: the notice is on screen while it applies, gone after` + (missing.length ? `, wrong at step ${missing}` : ''))
    }

    // how the one line looks: a button has its whole frame, and only a notice sets the row apart from the toolbar
    for (const width of [1280, 520]) {
      await page.setViewport({ width, height: 800 }); await wait(150)
      const row = await (await page.$('.libre-notice-row')).boundingBox()
      const pixels = async y => Buffer.from(await page.screenshot({ clip: { x: 2, y, width: 4, height: 1 } })).toString('base64')
      const line = async () => await pixels(row.y - 1) !== await pixels(row.y + 4)
      check(!await line(), `${kind} at ${width}: without a notice there is no line between the toolbar and the row`)
      const look = async name => {
        await wait(150)
        const cut = await page.evaluate(() => {
          const row = document.querySelector('.libre-notice-row').getBoundingClientRect()
          return [...document.querySelectorAll('.enr-body button, .enr-body uni-button, .enr-body .libre-author-prompt-btn, .enr-body .esb-btn')].map(el => [el.textContent.trim(), el.getBoundingClientRect()])
            .filter(([, r]) => r.height && r.top < row.bottom - 1 && r.bottom > row.top && (r.top < row.top + 1 || r.bottom > row.bottom - 2)).map(([text, r]) => `${text} ${r.top - row.top} to ${r.bottom - row.top}`)
        })
        check(!cut.length, `${kind} at ${width} ${name}: every button on the line has its whole frame` + (cut.length ? ', not: ' + cut.join('; ') : ''))
        await page.screenshot({ path: path.join(out, `${kind}-line-${name}-${width}.png`), clip: { x: 0, y: row.y - 40, width, height: 100 } })
      }
      for (const name of await page.evaluate(() => window.__qa.names.filter(n => !['all-together', 'restart-tasks', 'assistant'].includes(n)))) {
        await page.evaluate(n => window.__qa.step(n, 0), name); await look(name)
        if (name === 'not-applied') check(await line(), `${kind} at ${width}: with a notice the line is there`)
        if (name === 'recovery') {
          await page.evaluate(() => { window.__ed.$refs.officeRecoveryBar.originalCollapsed = true }); await look('recovery-folded')
          await page.evaluate(() => { window.__ed.$refs.officeRecoveryBar.originalCollapsed = false })
        }
        await page.evaluate(n => window.__qa.step(n, -1), name)
      }
      await wait(100); await page.screenshot({ path: path.join(out, `${kind}-line-none-${width}.png`), clip: { x: 0, y: row.y - 40, width, height: 100 } })
    }
    await page.setViewport({ width: 1280, height: 800 })

    // closed by hand, with the notice's own button
    for (const [name, selector] of [['not-applied', '.libre-not-applied'], ['engine', '.libre-engine-notice'], ['open-notice', '.libre-open-notice']]) {
      await page.evaluate(n => window.__qa.step(n, 0), name); await wait(100)
      await page.evaluate(() => window.__qa.watch())
      const button = await page.$(selector + ' uni-button'); await button?.click(); await wait(100)
      const moved = await page.evaluate(() => window.__qa.stop())
      check(!moved.length && !await page.evaluate(s => window.__qa.shown(s), selector), `${kind} ${name}: its close button takes it away and the document stays where it is` + (moved.length ? `, moved to ${moved.join(' -> ')}` : '') + (button ? '' : ', it has none'))
      await page.evaluate(n => window.__qa.step(n, -1), name)
    }

    // where the edits went is readable on the single line, whatever else the open-time check has to say
    for (const width of [520, 1280]) {
      await page.setViewport({ width, height: 800 })
      for (const [name, i] of [['open-notice', 0], ['open-notice', 1], ['text-loss', 0]]) await page.evaluate((n, at) => window.__qa.step(n, at), name, i)
      await wait(150)
      const line = await page.evaluate(() => { const row = document.querySelector('.libre-body').getBoundingClientRect(); return [...new Set(Array.from({ length: 19 }, (_, i) => document.elementFromPoint(row.left + row.width * (i + 1) / 20, row.top - 14)?.closest('uni-text')?.textContent || ''))].join('') })
      check(!!line?.includes('（副本）.docx'), `${kind} at ${width}: the copy the edits went to is named on the single line, got ${JSON.stringify(line?.slice(0, 60))}`)
      await page.screenshot({ path: path.join(out, `${kind}-copy-${width}.png`) })
      await page.evaluate(() => window.__qa.close()); await wait(100)
    }

    // three things that can be true at once: each is there, counted, and the edit that was not made comes first
    for (const width of [520, 1280]) {
      await page.setViewport({ width, height: 800 })
      for (const name of ['text-loss', 'disk-conflict', 'not-applied']) await page.evaluate(n => window.__qa.step(n, 0), name)
      await wait(150)
      const three = await page.evaluate(() => {
        const row = document.querySelector('.libre-body').getBoundingClientRect(), all = [...document.querySelectorAll('.libre-not-applied')].filter(el => el.offsetHeight)
        return { all: all.length, toggle: document.querySelector('.enr-toggle')?.textContent.trim(), first: document.elementFromPoint(row.left + row.width * 0.3, row.top - 14)?.closest('.libre-not-applied')?.textContent }
      })
      check(three.all === 3 && /3/.test(three.toggle) && three.first?.includes('刚才那处改动没有写进去'), `${kind} at ${width}: not made, saved to a copy and text at risk are all there, ${JSON.stringify(three)}`)
      await page.evaluate(() => window.__qa.close()); await wait(100)
    }

    // the click itself: pressed while a notice comes, changes, goes
    for (const name of ['not-applied', 'loss', 'recovery', 'engine', 'engine silent', 'restart-tasks', 'all-together']) {
      const last = name === 'all-together' ? [0, -1] : [0, 1, -1]
      for (const i of last) {
        const r = await clickWhile(page, frame, () => page.evaluate((n, at) => window.__qa.step(n, at), name, i))
        check(!r.selected && !r.lost, `${kind} ${name} ${['appears', 'changes'][i] || 'goes'} under a plain click: nothing selected, nothing replaced` + (r.selected ? `, selected ${JSON.stringify(r.selected.slice(0, 30))}, ${r.lost} letters lost` : ''))
      }
    }

    // a minute without an answer: that the file can be closed and opened again can be read, whole or after "details"
    for (const width of [1280, 760, 520]) {
      await page.setViewport({ width, height: 800 })
      const read = await page.evaluate(async () => {
        window.__qa.quiet(); Object.assign(window.__ed, { engineSilent: true, engineSilentLong: true }); await new Promise(r => setTimeout(r, 150))
        const start = window.__qa.place(), last = () => { const el = document.querySelector('.libre-engine-silent'), walk = document.createTreeWalker(el, NodeFilter.SHOW_TEXT); let node, n; while ((n = walk.nextNode())) if (n.data.trim()) node = n
          const range = document.createRange(); range.setStart(node, node.data.length - 2); range.setEnd(node, node.data.length - 1); const r = range.getBoundingClientRect(); return el.contains(document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2)) }
        const closed = last(), more = document.querySelector('.enr-toggle'); if (!closed) more?.click(); await new Promise(r => setTimeout(r, 150))
        const open = last(); if (!closed) more?.click(); return { closed, open, moved: window.__qa.place() !== start }
      })
      check(read.open && !read.moved && (width < 1280 || read.closed), `${kind} at ${width}: a minute without an answer, the end of the notice can be read ${JSON.stringify(read)}`)
      await page.screenshot({ path: path.join(out, `${kind}-silent-minute-${width}.png`) })
    }

    // the editor is not responding, and one more: both are on the line, each readable
    for (const width of [1280, 760]) {
      await page.setViewport({ width, height: 800 })
      for (const [name, selector, patch] of [['not applied', '.libre-not-applied', { inputError: '刚才那处改动没有写进去' }], ['reopened', '.libre-engine-notice', { engineNotice: '编辑器已重新打开' }], ['saved to a copy', '.libre-disk-conflict', { diskConflictCopyName: '合同（副本）.docx' }]]) {
        const seen = await page.evaluate(async (other, notice) => {
          window.__qa.quiet(); Object.assign(window.__ed, { engineSilent: true }, notice); await new Promise(r => setTimeout(r, 150))
          const row = document.querySelector('.enr-body').getBoundingClientRect()
          return ['.libre-engine-silent', other].map(s => { const el = document.querySelector(s), r = el.getBoundingClientRect(); return r.top >= row.top - 1 && r.bottom <= row.bottom + 1 && el.contains(document.elementFromPoint(r.left + 30, r.top + r.height / 2)) ? Math.round(r.width) : 0 })
        }, selector, patch)
        check(seen.every(w => w > 150), `${kind} at ${width}: "not responding" and "${name}" are both on screen, widths ${seen}`)
        await page.screenshot({ path: path.join(out, `${kind}-silent-and-${name.replaceAll(' ', '-')}-${width}.png`) })
      }
    }
    // with every notice up these two stay the ones on the line; where they do not fit side by side, the edit that was not
    // applied has the line and the state says "not responding"
    for (const width of [1280, 520]) {
      await page.setViewport({ width, height: 800 }); await page.evaluate(() => { window.__qa.quiet(); window.__qa.open() }); await wait(200)
      const seen = await page.evaluate(() => { const body = document.querySelector('.enr-body'), row = body.getBoundingClientRect()
        return { row: row.width, on: [...body.children].filter(el => { const r = el.getBoundingClientRect(); return r.height && r.top < row.bottom - 1 && r.bottom > row.top + 1 }).map(el => ({ is: /engine-silent/.test(el.className) ? 'not responding' : /disk-conflict|text-loss/.test(el.className) ? 'copy' : /not-applied/.test(el.className) ? 'not applied' : el.className, left: el.getBoundingClientRect().left, width: el.getBoundingClientRect().width })) } })
      const shown = seen.on.sort((a, b) => a.left - b.left).map(x => x.is), want = width === 1280 ? ['not applied', 'not responding'] : ['not applied']
      check(String(shown) === String(want) && seen.on.every(x => x.width >= Math.min(259, seen.row - 1)), `${kind} at ${width}: every notice up, the line shows ${JSON.stringify(seen)}`)
      await page.screenshot({ path: path.join(out, `${kind}-silent-and-all-${width}.png`) })
      if (width === 520) {
        const told = await page.evaluate(async () => {
          const label = document.querySelector('.libre-save-label'); window.__ed.engineWaiting = true; await new Promise(r => setTimeout(r, 100))
          const range = document.createRange(), node = document.createTreeWalker(label, NodeFilter.SHOW_TEXT).nextNode(); range.setStart(node, 0); range.setEnd(node, 7)
          const read = range.toString(), fits = range.getBoundingClientRect().right <= label.getBoundingClientRect().right + 1; window.__ed.engineWaiting = false
          return { read, fits }
        })
        check(told.read === '编辑器没有反应' && told.fits, `${kind} at ${width}: beside the edit that was not applied the state says it is not responding, without opening the details ${JSON.stringify(told)}`)
      }
    }
    await page.evaluate(() => window.__qa.quiet()); await page.setViewport({ width: 1280, height: 800 }); await wait(150)

    // everything at once: the first line of the document is still free
    await page.evaluate(() => window.__qa.open()); await wait(200)
    const first = await page.evaluate(() => { const row = document.querySelector('.enr')?.getBoundingClientRect(); return row && document.elementFromPoint(row.left + row.width * 0.2, row.top + row.height / 2)?.closest('.libre-not-applied')?.textContent })
    check(!!first?.includes('刚才那处改动没有写进去'), `${kind}: with every notice up, the line shows the edit that was not made, got ${JSON.stringify(first)}`)
    check(await page.evaluate(() => window.__qa.shown('.libre-disk-conflict')), `${kind}: the edit that was not made does not hide that the save went to a copy`)
    const covered = await page.evaluate(line => window.__qa.firstLine(line), LINE)
    check(!covered.length, `${kind}: with every notice up, none of them covers the first line` + (covered.length ? ', covered by ' + [...new Set(covered)] : ''))
    await page.screenshot({ path: path.join(out, kind + '-all.png') })

    if (await page.$('.enr-toggle')) {
      const isOpen = () => page.evaluate(() => !!document.querySelector('.enr-body.is-panel'))
      const box = await (await page.$('.libre-body iframe')).boundingBox(), clickDocument = () => page.mouse.click(box.x + 120, box.y + box.height - LINE * 4)
      const before = await page.evaluate(() => window.__qa.place())
      await page.click('.enr-toggle'); await wait(100)
      check(await isOpen(), `${kind}: the list of notices opens when asked for`)
      const stuck = await page.evaluate(() => window.__qa.unreachable('.enr-body button, .enr-body uni-button, .enr-body .prb-link, .enr-body .libre-author-prompt-btn, .enr-body .prb-btn, .enr-body .esb-btn, .enr-body .esb-link'))
      check(!stuck.length, `${kind}: every button in the list can be clicked` + (stuck.length ? ', not: ' + stuck : ''))
      await page.screenshot({ path: path.join(out, kind + '-open.png') })
      await clickDocument(); check(await isOpen(), `${kind}: the list stays still for the second half of a double click`)
      await wait(650); check(!await isOpen(), `${kind}: the list closes after a click in the document`)
      await page.click('.enr-toggle'); await wait(50)
      await page.evaluate(() => document.querySelector('.libre-body iframe').contentWindow.document.getElementById('t').focus())
      await page.keyboard.type('Y'); await wait(50)
      check(!await isOpen(), `${kind}: the list closes as soon as something is typed`)
      await clickDocument(); await page.click('.enr-toggle'); await wait(650)
      check(await isOpen(), `${kind}: asked for right after a click in the document, the list opens and stays`)
      await page.click('.enr-toggle'); await wait(50)
      check(before === await page.evaluate(() => window.__qa.place()), `${kind}: opening and closing the list does not move the document`)
    }

    // a button of the notices pressed with the mouse: what is typed next goes on in the document, and the list makes way
    for (const width of [1280, 520]) {
      await page.setViewport({ width, height: 800 })
      await page.evaluate(() => window.__qa.close()); await page.evaluate(() => { window.__qa.quiet(); return window.__qa.open() })
      await page.evaluate(() => { window.__ed.retrySave = () => window.__retried++; Object.assign(window.__ed, { dirty: true, statusKey: 'saveFailed' }) }); await wait(150)
      const toggle = await page.$('.enr-toggle'), isOpen = () => page.evaluate(() => !!document.querySelector('.enr-body.is-panel'))
      const typed = async (what, act) => { const r = await typeAfter(page, frame, act); check(r === 'typed' && !(toggle && await isOpen()), `${kind} at ${width}: typing right after ${what} goes on at the caret, with the list out of the way, got: ${r}`) }
      if (toggle) {
        await typed('opening the details', () => page.click('.enr-toggle'))
        await typed('closing the details again', async () => { await page.click('.enr-toggle'); await page.click('.enr-toggle') })
        await typed('opening the details and clicking in the document', async () => {
          await page.click('.enr-toggle'); await wait(100)
          const box = await (await page.$('.libre-body iframe')).boundingBox(); await page.mouse.click(box.x + 120, box.y + box.height - LINE * 4); await wait(50)
          await frame.evaluate(() => document.getElementById('t').setSelectionRange(3, 3))
        })
        await typed('opening the details and closing a notice there', async () => { await page.click('.enr-toggle'); await page.click('.libre-disk-conflict uni-button') })
      }
      await typed('closing the notice on the line', () => page.click('.libre-not-applied:not(.libre-disk-conflict):not(.libre-text-loss) uni-button'))
      await typed('Retry', () => page.click('.libre-save-retry'))
      if (toggle) {
        await page.focus('.enr-toggle'); await page.keyboard.press('Enter'); await wait(50)
        check(await isOpen() && await page.evaluate(() => document.activeElement.className === 'enr-toggle'), `${kind} at ${width}: opened with the keyboard, the button keeps the keyboard`)
        if (kind === 'docx') {
          await page.click('.libre-author-prompt-input'); await page.keyboard.type('ab')
          check(await page.waitForFunction(() => window.__ed.authorPromptInput === 'ab', { timeout: 2000 }).then(() => true, () => false), `${kind} at ${width}: the name asked for can still be typed`)
          await page.evaluate(() => { window.__ed.authorPromptInput = '' })
        }
        await page.evaluate(() => window.__ed.$refs.noticeRow.documentInput({ type: 'user-input', edit: true }))
      }
    }
    await page.evaluate(() => window.__qa.close()); await page.evaluate(() => window.__qa.open())

    // a save that failed stays readable and its Retry works, with every notice up, in a narrow pane too
    for (const width of [1280, 520]) {
      await page.setViewport({ width, height: 800 })
      const retry = await page.evaluate(async () => {
        window.__retried = 0; window.__ed.retrySave = () => window.__retried++
        Object.assign(window.__ed, { dirty: true, statusKey: 'saveFailed' }); await new Promise(r => setTimeout(r, 150))
        return { label: document.querySelector('.libre-save-label')?.offsetWidth, unreachable: window.__qa.unreachable('.libre-save-retry') }
      })
      check(retry.label > 20 && !retry.unreachable.length, `${kind} at ${width}: a failed save says so and Retry can be clicked ${JSON.stringify(retry)}`)
      await page.screenshot({ path: path.join(out, `${kind}-failed-${width}.png`) })
      await page.evaluate(() => Object.assign(window.__ed, { dirty: false, statusKey: 'ready' }))
    }
    await page.close()
  }
  for (const [name, query] of [['dark', '&theme=dark'], ['ar', '&locale=ar-SA'], ['en', '&locale=en-US']]) {
    const { page } = await openEditor('docx', { width: 900, height: 600, query })
    await page.evaluate(() => window.__qa.open()); await wait(200)
    await page.screenshot({ path: path.join(out, `look-${name}.png`) })
    if (await page.$('.enr-toggle')) { await page.click('.enr-toggle'); await wait(100); await page.screenshot({ path: path.join(out, `look-${name}-open.png`) }) }
    await page.close()
  }
} finally {
  await browser.close(); server.close()
}
console.log(failures.length ? `${failures.length} FAILED` : 'ALL PASS')
process.exit(failures.length ? 1 : 0)
