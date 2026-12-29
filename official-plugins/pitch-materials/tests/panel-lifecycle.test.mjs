// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Real panel.js boot, reload, 64 KB quota handoff, retry, Continue preservation,
// two-stage dropped-RFP edit detection (before & after reload), and account/connection cache isolation tests.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'

const WEB = new URL('../web/', import.meta.url)
const libFixture = JSON.parse(readFileSync(new URL('./fixtures/library-qiheng.json', import.meta.url), 'utf8'))

const SCRIPTS = [
  'review-core.js',
  'xlsx.js',
  'pitch-core.js',
  'panel-l10n.js',
  'leads-core.js',
  'auto-bid.js',
  'panel.js'
].map((name) => ({ name, src: readFileSync(new URL(name, WEB), 'utf8') }))

function createMiniDom() {
  class Node {
    constructor(tag) {
      this.tagName = String(tag || 'DIV').toUpperCase()
      this.children = []
      this.attrs = new Map()
      this.dataset = {}
      this.listeners = new Map()
      this.className = ''
      this.id = ''
      this.value = ''
      this.checked = false
      this.hidden = false
      this.disabled = false
      this.scrollTop = 0
      this._text = ''
      this.classList = {
        toggle: (cls, on) => {
          const set = new Set(this.className.split(/\s+/).filter(Boolean))
          if (on) set.add(cls); else set.delete(cls)
          this.className = Array.from(set).join(' ')
        }
      }
    }
    get textContent() {
      if (this.children.length) return this._text + this.children.map((c) => c.textContent).join('')
      return this._text
    }
    set textContent(v) {
      this._text = v == null ? '' : String(v)
      this.children = []
    }
    appendChild(child) {
      if (child) this.children.push(child)
      return child
    }
    setAttribute(k, v) {
      this.attrs.set(k, String(v))
      if (k === 'id') this.id = String(v)
      if (k.startsWith('data-')) {
        const camel = k.slice(5).replace(/-([a-z])/g, (_, c) => c.toUpperCase())
        this.dataset[camel] = String(v)
      }
    }
    getAttribute(k) { return this.attrs.has(k) ? this.attrs.get(k) : null }
    addEventListener(type, fn) {
      if (!this.listeners.has(type)) this.listeners.set(type, [])
      this.listeners.get(type).push(fn)
    }
    click() {
      if (this.disabled) return
      for (const fn of this.listeners.get('click') || []) fn({ preventDefault() {}, target: this })
    }
    trigger(type, ev = {}) {
      for (const fn of this.listeners.get(type) || []) fn(Object.assign({ preventDefault() {}, target: this }, ev))
    }
  }

  const byId = new Map()
  const tabs = ['leads', 'tender', 'generate', 'library'].map((tab) => {
    const b = new Node('button')
    b.setAttribute('role', 'tab')
    b.setAttribute('data-tab', tab)
    return b
  })
  for (const id of ['view', 'notice', 'confirm']) {
    const n = new Node('div')
    n.id = id
    byId.set(id, n)
  }

  const docListeners = new Map()
  const document = {
    documentElement: { lang: 'zh-CN', dir: 'ltr' },
    title: '',
    visibilityState: 'visible',
    getElementById: (id) => byId.get(id) || null,
    createElement: (tag) => new Node(tag),
    createTextNode: (txt) => { const n = new Node('#text'); n._text = String(txt); return n },
    querySelectorAll: (sel) => (sel === '.pm-tabs [role=tab]' ? tabs : []),
    addEventListener: (type, fn) => {
      if (!docListeners.has(type)) docListeners.set(type, [])
      docListeners.get(type).push(fn)
    },
    emit: (type) => { for (const fn of docListeners.get(type) || []) fn({}) }
  }

  function findAll(root, pred, out = []) {
    if (!root) return out
    if (pred(root)) out.push(root)
    for (const c of root.children || []) findAll(c, pred, out)
    return out
  }
  return { document, byId, tabs, findAll }
}

function createSharedBackendEnv() {
  const storageLimit = 64 * 1024
  const storesByAccount = new Map()
  const projects = new Map()
  const requestIdMap = new Map()
  let nextProjId = 100
  let nextFileId = 10

  const env = {
    storageQuotaForceFail: false,
    failArchiveOnce: false,
    failMatrixSaveAtCalls: new Set(),
    matrixSaveCallCount: 0,
    status: { available: true, mode: 'platform-gateway', provider: 'platform-gateway:qichacha', connectionRevision: 'rev-1', signedIn: true, platformGatewayEnabled: true, priceHint: '' },
    signInResult: { connected: true },
    searchLeads: [],
    detailByLead: new Map(),
    searchDelayMs: 0,
    searchHandler: null,
    aiExtractItems: [
      { kind: 'qualification', text: '依法设立的律师事务所，执业满10年', quote: '依法设立的律师事务所，执业满10年。' },
      { kind: 'scoring', text: '近三年国有企业常年法律顾问类似业绩', score: '10分', quote: '近三年国有企业常年法律顾问类似业绩每项2分，最高10分。' }
    ],
    aiMatchResults: [
      { id: 'r1', status: 'met', evidence: ['q1'], note: '具备执业满10年资质' },
      { id: 'r2', status: 'met', evidence: ['c1'], note: '具备国企法律顾问业绩' }
    ],
    calls: { openWorkspace: [], openSettings: [], signIn: [], openFile: [], search: [], archive: [], generate: [], matrixSave: [] },

    ensureProject(pid) {
      const id = String(pid)
      if (!projects.has(id)) {
        projects.set(id, { id, files: [], fileContents: {}, matrix: null, library: JSON.parse(JSON.stringify(libFixture)) })
      }
      return projects.get(id)
    },

    getStore(accountKey) {
      const k = String(accountKey || 'local')
      if (!storesByAccount.has(k)) storesByAccount.set(k, {})
      return storesByAccount.get(k)
    },

    mountPanel({ projectId = '', accountKey = 'u1', locale = 'zh-CN' } = {}) {
      const dom = createMiniDom()
      const eventHandlers = new Map()
      let currentAccount = accountKey

      const awd = {
        async ready() { return { language: locale, projectId, openProjectId: projectId, accountKey: currentAccount } },
        events: {
          on(name, fn) {
            if (!eventHandlers.has(name)) eventHandlers.set(name, [])
            eventHandlers.get(name).push(fn)
          }
        },
        storage: {
          async get(key) {
            const store = env.getStore(currentAccount)
            return Object.prototype.hasOwnProperty.call(store, key) ? store[key] : null
          },
          async set(key, value) {
            if (env.storageQuotaForceFail) throw Object.assign(new Error('quota_exceeded'), { code: 'quota_exceeded' })
            const store = env.getStore(currentAccount)
            const next = Object.assign({}, store, { [key]: value })
            const serialized = JSON.stringify(next)
            if (serialized.length > storageLimit) {
              throw Object.assign(new Error('quota_exceeded'), { code: 'quota_exceeded' })
            }
            store[key] = value
          }
        },
        async call(method, params) {
          if (method === 'projects.create') {
            const reqKey = currentAccount + ':' + (params.clientRequestId || '')
            if (params.clientRequestId && requestIdMap.has(reqKey)) {
              return { projectId: requestIdMap.get(reqKey), name: params.name, created: false }
            }
            const id = String(++nextProjId)
            env.ensureProject(id)
            if (params.clientRequestId) requestIdMap.set(reqKey, id)
            return { projectId: id, name: params.name, created: true }
          }
          if (method === 'ui.openWorkspace') {
            env.calls.openWorkspace.push(params)
            return { ok: true }
          }
          if (method === 'ui.openSettings') {
            env.calls.openSettings.push(params)
            return { ok: true }
          }
          if (method === 'ai.signIn') {
            env.calls.signIn.push(params || {})
            return env.signInResult
          }
          if (method === 'ui.openUrl') {
            return { ok: true }
          }
          if (method === 'ui.openFile') {
            env.calls.openFile.push(params.path)
            return { ok: true }
          }
          throw new Error('unexpected call: ' + method)
        },
        ui: {
          async openFile(path) { env.calls.openFile.push(path); return { ok: true } }
        },
        services: {
          async request(service, op, params) {
            if (service === 'bidLeads' && op === 'status') return Object.assign({}, env.status)
            if (service === 'bidLeads' && op === 'search') {
              env.calls.search.push({ account: currentAccount, params })
              if (env.searchHandler) return env.searchHandler(params)
              return { leads: env.searchLeads.slice(), total: env.searchLeads.length }
            }
            if (service === 'bidLeads' && op === 'detail') {
              return env.detailByLead.get(params.leadId) || null
            }
            return null
          }
        },
        lawfirm: {
          async request() { return null }
        },
        files: {
          async list() {
            if (!projectId) return []
            return env.ensureProject(projectId).files.slice()
          },
          async read(path) {
            if (!projectId) return { path, content: '' }
            const p = env.ensureProject(projectId)
            return { path, content: p.fileContents[path] || '' }
          }
        },
        ai: {
          async request(prompt, opts) {
            if (opts && opts.system && opts.system.includes('<requirements>')) {
              return JSON.stringify({ results: env.aiMatchResults })
            }
            return JSON.stringify({ tenderer: '青川城投集团', project: '常年法律顾问服务', items: env.aiExtractItems })
          }
        },
        tools: {
          async invoke(toolName, args) {
            assert.equal(toolName, 'pitch_materials_action')
            if (!projectId) return JSON.stringify({ success: false, code: 'no_project' })
            const p = env.ensureProject(projectId)
            const params = JSON.parse(args.json)
            if (args.action === 'library.get') return JSON.stringify({ success: true, data: { library: p.library } })
            if (args.action === 'matrix.get') return JSON.stringify({ success: true, data: { matrix: p.matrix } })
            if (args.action === 'matrix.save') {
              env.matrixSaveCallCount++
              if (env.failMatrixSaveAtCalls.has(env.matrixSaveCallCount)) {
                return JSON.stringify({ success: false, code: 'failed', detail: 'matrix_save_io_error' })
              }
              env.calls.matrixSave.push({ projectId, matrix: JSON.parse(JSON.stringify(params.matrix)) })
              p.matrix = JSON.parse(JSON.stringify(params.matrix))
              return JSON.stringify({ success: true, data: { saved: true } })
            }
            if (args.action === 'notice.archive') {
              env.calls.archive.push({ projectId, filename: params.filename })
              if (env.failArchiveOnce) {
                env.failArchiveOnce = false
                return JSON.stringify({ success: false, code: 'failed', detail: 'transient_io' })
              }
              const exists = p.files.find((f) => f.path === params.filename)
              if (!exists) {
                p.files.push({ id: String(++nextFileId), path: params.filename, name: params.filename, size: params.content.length, updatedAt: '2026-12-27T19:00:00' })
              }
              p.fileContents[params.filename] = params.content
              return JSON.stringify({ success: true, data: { path: params.filename, reused: !!exists } })
            }
            if (args.action === 'generate') {
              env.calls.generate.push({ projectId, kind: params.kind })
              let genPath = '投标材料/青川城投集团-常年法律顾问服务-投标书.docx'
              let n = 1
              while (p.files.some((f) => f.path === genPath)) {
                genPath = `投标材料/青川城投集团-常年法律顾问服务-投标书 (${n++}).docx`
              }
              const fileId = String(++nextFileId)
              const body = 'AUTO DRAFT #' + fileId
              p.files.push({ id: fileId, path: genPath, name: genPath.split('/').pop(), size: body.length, updatedAt: '2026-12-27T19:00:00' })
              p.fileContents[genPath] = body
              return JSON.stringify({
                success: true,
                data: { path: genPath, fileId, size: body.length, leaks: [], missingAliases: [], quote: null }
              })
            }
            throw new Error('unexpected tool action: ' + args.action)
          }
        }
      }

      const ctx = {
        window: null,
        self: null,
        document: dom.document,
        awd,
        console,
        setTimeout,
        clearTimeout,
        URL,
        Date,
        Math,
        JSON,
        Promise,
        Set,
        Map,
        Array,
        Object,
        String,
        Number,
        Boolean,
        RegExp,
        Error
      }
      ctx.window = ctx
      ctx.self = ctx
      const vmCtx = vm.createContext(ctx)
      for (const s of SCRIPTS) vm.runInContext(s.src, vmCtx, { filename: s.name })

      return {
        dom,
        awd,
        async flush(ms = 40) { await new Promise((r) => setTimeout(r, ms)) },
        async waitFor(cond, timeoutMs = 4000) {
          const deadline = Date.now() + timeoutMs
          while (Date.now() < deadline) {
            if (cond()) return
            await new Promise((r) => setTimeout(r, 20))
          }
        },
        async emitEvent(name, data) {
          if (name === 'account.changed' && data && data.accountKey) currentAccount = data.accountKey
          for (const fn of eventHandlers.get(name) || []) await fn(data)
        }
      }
    }
  }
  return env
}

test('MF1: real panel.js handles 72,000-char announcement within 64 KB store, recovers from archive failure on retry, and resumes delayed startup (>10 min)', async () => {
  const env = createSharedBackendEnv()
  const hugeFullText = '依法设立的律师事务所，执业满10年。近三年国有企业常年法律顾问类似业绩每项2分，最高10分。' + '公告正文补充条款。'.repeat(8500)
  assert.ok(hugeFullText.length > 72000)

  const hugeLead = {
    leadId: 'QCC-HUGE-72K',
    title: '超大公告常年法律顾问采购项目',
    buyer: '青川城投集团',
    budget: '80万元',
    sourceUrl: 'https://www.ccgp.gov.cn/huge/72k',
    summary: '简短摘要',
    fullText: hugeFullText
  }
  env.searchLeads = [hugeLead]
  env.detailByLead.set(hugeLead.leadId, hugeLead)

  // Step A: Boot in global project-less view & click 「准备投标」
  const globalPanel = env.mountPanel({ projectId: '', accountKey: 'u1' })
  await globalPanel.flush(50)
  const prepareBtn = globalPanel.dom.findAll(globalPanel.dom.byId.get('view'), (n) => n.tagName === 'BUTTON' && n.textContent === '准备投标')[0]
  assert.ok(prepareBtn, 'should render 准备投标 button')
  prepareBtn.click()
  await globalPanel.flush(60)

  assert.equal(env.calls.openWorkspace.length, 1, 'should navigate after bounded handoff persisted')
  const newProjectId = env.calls.openWorkspace[0].projectId
  const pendingSaved = env.getStore('u1')['acct:u1:pendingAutoBid']
  assert.ok(pendingSaved && pendingSaved.lead, 'pendingAutoBid must be persisted before navigation')
  assert.ok(JSON.stringify(pendingSaved).length < 4096, 'pendingAutoBid must exclude 72k fullText and stay compact')
  assert.equal(pendingSaved.lead.fullText, undefined)

  // Step B: Simulate delayed startup (12 minutes old) AND a transient archive failure on first boot in target project
  pendingSaved.createdAt = Date.now() - 12 * 60 * 1000
  env.failArchiveOnce = true
  const projPanel1 = env.mountPanel({ projectId: newProjectId, accountKey: 'u1' })
  await projPanel1.flush(80)

  assert.equal(env.calls.generate.length, 0, 'failed archive must not generate')
  const failedPending = env.getStore('u1')['acct:u1:pendingAutoBid']
  assert.ok(failedPending && failedPending.status === 'failed', 'pendingAutoBid must be retained on archive failure')

  // Step C: Reload panel again -> must display retry button; clicking retry idempotently archives & generates and clears pendingAutoBid!
  const projPanel2 = env.mountPanel({ projectId: newProjectId, accountKey: 'u1' })
  await projPanel2.flush(60)
  const retryBtn = projPanel2.dom.findAll(projPanel2.dom.byId.get('view'), (n) => n.tagName === 'BUTTON' && n.textContent === '重试准备')[0]
  assert.ok(retryBtn, 'reloaded panel must surface recoverable 重试准备 button')
  retryBtn.click()
  await projPanel2.waitFor(() => env.calls.generate.length >= 1 && env.getStore('u1')['acct:u1:pendingAutoBid'] === null, 5000)

  assert.equal(env.calls.generate.length, 1, 'retry must complete draft generation')
  assert.equal(env.getStore('u1')['acct:u1:pendingAutoBid'], null, 'pendingAutoBid cleared only after success')

  // Step D: If storage persistence fails completely, must NOT navigate via ui.openWorkspace
  const openBefore = env.calls.openWorkspace.length
  env.storageQuotaForceFail = true
  const globalPanel2 = env.mountPanel({ projectId: '', accountKey: 'u2' })
  await globalPanel2.flush(50)
  const prep2 = globalPanel2.dom.findAll(globalPanel2.dom.byId.get('view'), (n) => n.tagName === 'BUTTON' && n.textContent === '准备投标')[0]
  assert.ok(prep2)
  prep2.click()
  await globalPanel2.flush(60)
  assert.equal(env.calls.openWorkspace.length, openBefore, 'must abort navigation if pending handoff cannot be persisted')
  assert.ok(globalPanel2.dom.byId.get('notice').textContent.includes('保存待办状态失败'))
})

test('MF3: real panel.js auto-regenerates on dropped RFP when auto-draft is untouched (before & after reload), and prompts without regenerating when lawyer edited the draft', async () => {
  const env = createSharedBackendEnv()
  const lead = {
    leadId: 'QCC-MF3',
    title: '青川城投常年法律顾问项目',
    buyer: '青川城投集团',
    sourceUrl: 'https://www.ccgp.gov.cn/mf3',
    fullText: '依法设立的律师事务所，执业满10年。近三年国有企业常年法律顾问类似业绩每项2分，最高10分。'
  }
  env.detailByLead.set(lead.leadId, lead)
  const pid = '501'
  env.ensureProject(pid)
  env.getStore('u1')['acct:u1:pendingAutoBid'] = {
    version: 1, accountKey: 'u1', projectId: pid,
    lead: { leadId: lead.leadId, title: lead.title, buyer: lead.buyer, sourceUrl: lead.sourceUrl },
    status: 'pending', createdAt: Date.now()
  }

  // Case 1 (before reload): untouched initial draft -> drop formal PDF -> auto-generates 2nd draft via RENAME!
  const panel1 = env.mountPanel({ projectId: pid, accountKey: 'u1' })
  await panel1.flush(80)
  assert.equal(env.calls.generate.length, 1)
  const proj = env.ensureProject(pid)
  assert.ok(proj.matrix.autoDraft && proj.matrix.autoDraft.contentHash, 'autoDraft signature persisted inside matrix')

  const rfpBody = '第三章 资格与评分\n1. 依法设立的律师事务所，执业满10年。\n2. 新增废标项：拟派主办律师须具15年以上执业经验。'
  proj.files.push({ id: '900', path: '正式招标文件.pdf', name: '正式招标文件.pdf', size: rfpBody.length, updatedAt: '2026-12-27T19:05:00' })
  proj.fileContents['正式招标文件.pdf'] = rfpBody
  env.aiExtractItems = [
    { kind: 'qualification', text: '依法设立的律师事务所，执业满10年', quote: '依法设立的律师事务所，执业满10年。' },
    { kind: 'qualification', text: '拟派主办律师须具15年以上执业经验', quote: '新增废标项：拟派主办律师须具15年以上执业经验。' }
  ]
  await panel1.emitEvent('files.changed', {})
  await panel1.flush(80)
  assert.equal(env.calls.generate.length, 2, 'untouched auto-draft before reload must auto-regenerate on dropped RFP')

  // Case 2 (after reload, still untouched): drop addendum PDF -> auto-generates 3rd draft!
  const panelReloadUntouched = env.mountPanel({ projectId: pid, accountKey: 'u1' })
  await panelReloadUntouched.flush(60)
  proj.files.push({ id: '901', path: '补充答疑文件.pdf', name: '补充答疑文件.pdf', size: rfpBody.length, updatedAt: '2026-12-27T19:06:00' })
  proj.fileContents['补充答疑文件.pdf'] = rfpBody
  await panelReloadUntouched.emitEvent('files.changed', {})
  await panelReloadUntouched.flush(80)
  assert.equal(env.calls.generate.length, 3, 'untouched auto-draft after reload must still auto-regenerate')

  // Case 3 (after lawyer edits the latest draft, both before AND after reload): must NOT auto-regenerate, shows explicit update button!
  const latestDraftPath = proj.matrix.autoDraft.path
  const latestDraftFile = proj.files.find((f) => f.path === latestDraftPath)
  latestDraftFile.size += 512
  latestDraftFile.updatedAt = '2026-12-27T19:15:00'
  proj.fileContents[latestDraftPath] = 'LAWYER MANUALLY EDITED THIS DRAFT'

  const panelReloadEdited = env.mountPanel({ projectId: pid, accountKey: 'u1' })
  await panelReloadEdited.flush(60)
  proj.files.push({ id: '902', path: '最终澄清文件.pdf', name: '最终澄清文件.pdf', size: rfpBody.length, updatedAt: '2026-12-27T19:20:00' })
  proj.fileContents['最终澄清文件.pdf'] = rfpBody
  await panelReloadEdited.emitEvent('files.changed', {})
  await panelReloadEdited.flush(80)
  assert.equal(env.calls.generate.length, 3, 'edited draft must NOT auto-regenerate')
  const updateBtn = panelReloadEdited.dom.findAll(panelReloadEdited.dom.byId.get('view'), (n) => n.tagName === 'BUTTON' && n.textContent === '按新招标文件更新标书')[0]
  assert.ok(updateBtn, 'edited draft must show explicit one-click update button')

  // Minor 4 + UI-QA P1: concise source button remains, stale draftFromNotice disappears once formal RFP is loaded,
  // and manual-edit notice explicitly explains draft was not overwritten!
  const openSourceBtn = panelReloadEdited.dom.findAll(panelReloadEdited.dom.byId.get('view'), (n) => n.tagName === 'BUTTON' && n.textContent === '打开原公告')[0]
  assert.ok(openSourceBtn, 'review bar should render concise 打开原公告 button')
  const staleNote = panelReloadEdited.dom.findAll(panelReloadEdited.dom.byId.get('view'), (n) => n.className && n.className.includes('pm-rfp-source-note'))
  assert.equal(staleNote.length, 0, 'stale draftFromNotice copy must disappear once formal RFP is loaded')
  assert.ok(panelReloadEdited.dom.byId.get('notice').textContent.includes('原稿已有修改未覆盖'), 'manual-edit drop must state draft was preserved')
})

test('MF4 + Gateway Pivot: account switch & sign-out invalidate cache, discard late responses, and not_signed_in triggers ai.signIn without MCP settings', async () => {
  const env = createSharedBackendEnv()
  let resolveSlowSearch
  let searchCount = 0
  env.searchHandler = () => {
    searchCount++
    if (searchCount === 1) {
      return new Promise((resolve) => { resolveSlowSearch = resolve })
    }
    return Promise.resolve({ leads: [{ leadId: 'FRESH-2', title: '新账号标讯', buyer: '新采购人' }], total: 1 })
  }

  const panel = env.mountPanel({ projectId: '', accountKey: 'acctA' })
  await panel.flush(30)
  // First search is in-flight for acctA / rev-1; now sign out before it resolves!
  env.status = { available: false, mode: 'not_signed_in', provider: 'platform-gateway:qichacha', connectionRevision: 'rev-off', signedIn: false, platformGatewayEnabled: true, priceHint: '' }
  await panel.emitEvent('settings.changed', {})
  await panel.flush(30)

  // Late response from obsolete rev-1 arrives -> MUST be discarded!
  resolveSlowSearch({ leads: [{ leadId: 'STALE-1', title: '过时旧标讯', buyer: '旧采购人' }], total: 1 })
  await panel.flush(30)
  const viewText = panel.dom.byId.get('view').textContent
  assert.ok(!viewText.includes('过时旧标讯'), 'late response from obsolete connection generation must be discarded')
  assert.ok(!viewText.includes('MCP'), 'not_signed_in state must NEVER mention MCP')

  // Gateway Pivot: not_signed_in state provides direct 「连接账号」 CTA calling ai.signIn
  const signInBtn = panel.dom.findAll(panel.dom.byId.get('view'), (n) => n.tagName === 'BUTTON' && n.textContent === '连接账号')[0]
  assert.ok(signInBtn, 'not_signed_in state must render 连接账号 CTA')
  env.status = { available: true, mode: 'platform-gateway', provider: 'platform-gateway:qichacha', connectionRevision: 'rev-2', signedIn: true, platformGatewayEnabled: true, priceHint: '¥0.36/次' }
  signInBtn.click()
  await panel.flush(40)
  assert.equal(env.calls.signIn.length, 1, 'clicking 连接账号 must invoke ai.signIn')
  assert.equal(env.calls.openSettings.length, 0, 'must NOT open removed MCP settings')
  assert.ok(panel.dom.byId.get('view').textContent.includes('新账号标讯'), 'successful sign-in should refresh leads automatically')

  // Switch account -> acctB must not see acctA's cache/state
  await panel.emitEvent('account.changed', { accountKey: 'acctB' })
  await panel.flush(40)
  assert.equal(env.getStore('acctB')['acct:acctA:bidLeadSearchCache'], undefined)
})

test('MF2 (real panel.js): clicking 继续准备 opens existing preparation without overwriting lawyer-edited matrix rows', async () => {
  const env = createSharedBackendEnv()
  const lead = { leadId: 'QCC-CONT-1', title: '城投常年顾问', buyer: '青川城投集团', sourceUrl: 'https://www.ccgp.gov.cn/cont1' }
  env.searchLeads = [lead]
  const pid = '601'
  const proj = env.ensureProject(pid)
  proj.matrix = {
    version: 1,
    tenderPath: '正式招标文件.pdf',
    tenderer: '青川城投集团',
    project: '城投常年顾问',
    items: [
      { id: 'r1', kind: 'qualification', text: '执业满10年', status: 'missing', evidence: [], gap: '律师批注：必须保留', note: '自定义备注', edited: true },
      { id: 'r_rfp', kind: 'scoring', text: '正式招标文件评分项', score: '20', status: 'met', evidence: ['c1'], edited: false }
    ]
  }
  env.getStore('u1')['acct:u1:bidLeadProjects'] = {
    'QCC-CONT-1': { projectId: pid, title: lead.title, sourceUrl: lead.sourceUrl, createdAt: new Date().toISOString() }
  }

  // Case A: Clicking 「继续准备」 from inside the same project switches cleanly without saving/overwriting matrix
  const inProj = env.mountPanel({ projectId: pid, accountKey: 'u1' })
  await inProj.flush(50)
  // Switch to leads tab and click 继续准备
  inProj.dom.tabs[0].click()
  await inProj.flush(50)
  const contBtn = inProj.dom.findAll(inProj.dom.byId.get('view'), (n) => n.tagName === 'BUTTON' && n.textContent === '继续准备')[0]
  assert.ok(contBtn, 'must show 继续准备 for already-mapped lead')
  const savesBefore = env.calls.matrixSave.length
  contBtn.click()
  await inProj.flush(50)
  assert.equal(env.calls.matrixSave.length, savesBefore, '继续准备 must not overwrite persisted matrix')
  assert.equal(proj.matrix.items.find((i) => i.id === 'r1').gap, '律师批注：必须保留')
  assert.ok(proj.matrix.items.find((i) => i.id === 'r_rfp'))

  // Case B: Clicking 「继续准备」 from global view opens workspace directly without queueing a destructive pendingAutoBid
  const globalP = env.mountPanel({ projectId: '', accountKey: 'u1' })
  await globalP.flush(50)
  const contGlobal = globalP.dom.findAll(globalP.dom.byId.get('view'), (n) => n.tagName === 'BUTTON' && n.textContent === '继续准备')[0]
  assert.ok(contGlobal)
  contGlobal.click()
  await globalP.flush(50)
  assert.equal(env.calls.openWorkspace.at(-1).projectId, pid)
  assert.equal(env.getStore('u1')['acct:u1:pendingAutoBid'], undefined)
})

test('B1: requirement matrix.save failure and final autoDraft signature save failure retain pendingAutoBid and retry without duplicating DOCX', async () => {
  // Part A: first matrix.save (requirements) fails -> pendingAutoBid retained -> reload & retry succeeds
  const envA = createSharedBackendEnv()
  const leadA = {
    leadId: 'QCC-B1A',
    title: '城投常年法律顾问A',
    buyer: '青川城投集团',
    sourceUrl: 'https://www.ccgp.gov.cn/b1a',
    fullText: '依法设立的律师事务所，执业满10年。近三年国有企业常年法律顾问类似业绩每项2分，最高10分。'
  }
  envA.detailByLead.set(leadA.leadId, leadA)
  envA.ensureProject('701')
  envA.getStore('u1')['acct:u1:pendingAutoBid'] = {
    version: 1, accountKey: 'u1', projectId: '701',
    lead: { leadId: leadA.leadId, title: leadA.title, buyer: leadA.buyer, sourceUrl: leadA.sourceUrl },
    status: 'pending', createdAt: Date.now()
  }
  envA.failMatrixSaveAtCalls.add(1) // fail requirements matrix.save

  const pA1 = envA.mountPanel({ projectId: '701', accountKey: 'u1' })
  await pA1.flush(100)
  assert.equal(envA.calls.generate.length, 0, 'failed requirements matrix.save must not proceed to generate')
  assert.equal(envA.getStore('u1')['acct:u1:pendingAutoBid'].status, 'failed')

  const pA2 = envA.mountPanel({ projectId: '701', accountKey: 'u1' })
  await pA2.flush(60)
  const retryA = pA2.dom.findAll(pA2.dom.byId.get('view'), (n) => n.tagName === 'BUTTON' && n.textContent === '重试准备')[0]
  assert.ok(retryA, 'reloaded panel must show retry button after requirements matrix.save failure')
  retryA.click()
  await pA2.waitFor(() => envA.calls.generate.length === 1 && envA.getStore('u1')['acct:u1:pendingAutoBid'] === null, 3000)
  assert.equal(envA.calls.generate.length, 1)
  assert.equal(envA.getStore('u1')['acct:u1:pendingAutoBid'], null)
  assert.ok(envA.ensureProject('701').matrix.autoDraft && envA.ensureProject('701').matrix.autoDraft.contentHash)

  // Part B: requirements matrix.save succeeds (#1), generate creates 1 DOCX, final autoDraft matrix.save (#2) fails!
  // Pending job retains generatedDraft -> reload & retry persists autoDraft WITHOUT generating a 2nd DOCX!
  const envB = createSharedBackendEnv()
  const leadB = {
    leadId: 'QCC-B1B',
    title: '城投常年法律顾问B',
    buyer: '青川城投集团',
    sourceUrl: 'https://www.ccgp.gov.cn/b1b',
    fullText: '依法设立的律师事务所，执业满10年。近三年国有企业常年法律顾问类似业绩每项2分，最高10分。'
  }
  envB.detailByLead.set(leadB.leadId, leadB)
  envB.ensureProject('702')
  envB.getStore('u1')['acct:u1:pendingAutoBid'] = {
    version: 1, accountKey: 'u1', projectId: '702',
    lead: { leadId: leadB.leadId, title: leadB.title, buyer: leadB.buyer, sourceUrl: leadB.sourceUrl },
    status: 'pending', createdAt: Date.now()
  }
  envB.failMatrixSaveAtCalls.add(2) // fail ONLY final autoDraft signature save

  const pB1 = envB.mountPanel({ projectId: '702', accountKey: 'u1' })
  await pB1.flush(120)
  assert.equal(envB.calls.generate.length, 1, 'initial DOCX was generated')
  const failedB = envB.getStore('u1')['acct:u1:pendingAutoBid']
  assert.ok(failedB && failedB.status === 'failed', 'pendingAutoBid must stay persisted when autoDraft save fails')
  assert.ok(failedB.generatedDraft && failedB.generatedDraft.path, 'pendingAutoBid must remember already-generated DOCX')
  assert.equal(envB.ensureProject('702').matrix.autoDraft, undefined, 'autoDraft was not persisted yet')

  // Reload & click retry -> MUST persist autoDraft and MUST NOT call generate a second time!
  const pB2 = envB.mountPanel({ projectId: '702', accountKey: 'u1' })
  await pB2.flush(60)
  const retryB = pB2.dom.findAll(pB2.dom.byId.get('view'), (n) => n.tagName === 'BUTTON' && n.textContent === '重试准备')[0]
  assert.ok(retryB, 'reloaded panel must offer retry for failed autoDraft signature save')
  retryB.click()
  await pB2.waitFor(() => envB.getStore('u1')['acct:u1:pendingAutoBid'] === null, 3000)
  assert.equal(envB.calls.generate.length, 1, 'retry must reuse already-generated DOCX and NEVER generate a duplicate')
  assert.equal(envB.getStore('u1')['acct:u1:pendingAutoBid'], null)
  assert.ok(envB.ensureProject('702').matrix.autoDraft && envB.ensureProject('702').matrix.autoDraft.path === failedB.generatedDraft.path)

  // Part C: dropped-RFP signature save fails -> surfaces retry bar and retry persists signature without duplicating DOCX
  const projB = envB.ensureProject('702')
  const rfpBody = '第三章 资格与评分\n1. 依法设立的律师事务所，执业满10年。\n2. 新增废标项：拟派主办律师须具15年以上执业经验。'
  projB.files.push({ id: '950', path: '正式招标文件.pdf', name: '正式招标文件.pdf', size: rfpBody.length, updatedAt: '2026-12-27T19:30:00' })
  projB.fileContents['正式招标文件.pdf'] = rfpBody
  // Next two matrix.save calls: (#5) merged matrix succeeds, (#6) autoDraft signature fails!
  envB.failMatrixSaveAtCalls.add(envB.matrixSaveCallCount + 2)
  await pB2.emitEvent('files.changed', {})
  await pB2.flush(120)
  assert.equal(envB.calls.generate.length, 2, 'dropped RFP generated 1 new draft before signature save failed')
  const retryRfp = pB2.dom.findAll(pB2.dom.byId.get('view'), (n) => n.tagName === 'BUTTON' && n.textContent === '重试准备')[0]
  assert.ok(retryRfp, 'failed dropped-RFP signature save must render recoverable retry bar')
  retryRfp.click()
  await pB2.flush(120)
  assert.equal(envB.calls.generate.length, 2, 'dropped-RFP retry must reuse generated draft without creating duplicate DOCX')
  assert.ok(projB.matrix.autoDraft && projB.matrix.autoDraft.path.includes('(1).docx'))
})

test('B2: reopening panel after backend connectionRevision bump ignores persisted search cache from previous revision', async () => {
  const env = createSharedBackendEnv()
  env.status = { available: true, mode: 'platform-gateway', provider: 'platform-gateway:qichacha', connectionRevision: 'rev-101', signedIn: true, platformGatewayEnabled: true, priceHint: '' }
  env.searchLeads = [{ leadId: 'OLD-REV-1', title: '旧连接版本标讯', buyer: '旧单位' }]

  const p1 = env.mountPanel({ projectId: '', accountKey: 'u1' })
  await p1.flush(60)
  assert.equal(env.calls.search.length, 1)
  assert.ok(p1.dom.byId.get('view').textContent.includes('旧连接版本标讯'))
  assert.ok(env.getStore('u1')['acct:u1:bidLeadSearchCache'], 'search cache persisted under rev-101')

  // Simulate panel closed, backend connectionRevision bumps to rev-102 -> panel reopens
  env.status = { available: true, mode: 'platform-gateway', provider: 'platform-gateway:qichacha', connectionRevision: 'rev-102', signedIn: true, platformGatewayEnabled: true, priceHint: '' }
  env.searchLeads = [{ leadId: 'NEW-REV-2', title: '新连接版本标讯', buyer: '新单位' }]

  const p2 = env.mountPanel({ projectId: '', accountKey: 'u1' })
  await p2.flush(60)
  assert.equal(env.calls.search.length, 2, 'reopened panel with new connectionRevision must NOT reuse stale persisted cache')
  const viewText = p2.dom.byId.get('view').textContent
  assert.ok(viewText.includes('新连接版本标讯'))
  assert.ok(!viewText.includes('旧连接版本标讯'))
})

test('B3: out-of-order concurrent searchLeads responses never let older filter A overwrite newer filter B (and normal order works)', async () => {
  const env = createSharedBackendEnv()
  const deferred = []
  env.searchHandler = (params) => new Promise((resolve) => {
    deferred.push({ keywords: (params.keywords || []).join(','), resolve })
  })

  const panel = env.mountPanel({ projectId: '', accountKey: 'u1' })
  await panel.flush(40)
  // Initial boot search A is in-flight
  assert.equal(deferred.length, 1)

  // While A is still pending, user edits filter to B ("建设工程") and submits!
  const view = panel.dom.byId.get('view')
  const kwInput = panel.dom.findAll(view, (n) => n.tagName === 'INPUT' && n.className.includes('pm-kw'))[0]
  const form = panel.dom.findAll(view, (n) => n.tagName === 'FORM' && n.className.includes('pm-leads-bar'))[0]
  assert.ok(kwInput && form)
  kwInput.value = '建设工程'
  kwInput.trigger('input', { target: kwInput })
  form.trigger('submit')
  await panel.flush(40)
  assert.equal(deferred.length, 2, 'second search B should be in-flight')

  // Resolve B FIRST -> visible list shows B
  deferred[1].resolve({ leads: [{ leadId: 'LEAD-B', title: '建设工程专项招标B', buyer: '建工集团' }], total: 1 })
  await panel.flush(30)
  assert.ok(panel.dom.byId.get('view').textContent.includes('建设工程专项招标B'))

  // Now resolve older A LAST -> MUST be discarded and MUST NOT overwrite B!
  deferred[0].resolve({ leads: [{ leadId: 'LEAD-A', title: '旧查询法律顾问A', buyer: '旧集团' }], total: 1 })
  await panel.flush(30)
  const afterStale = panel.dom.byId.get('view').textContent
  assert.ok(afterStale.includes('建设工程专项招标B'), 'newer filter B must remain displayed')
  assert.ok(!afterStale.includes('旧查询法律顾问A'), 'older filter A late response must NOT overwrite B')

  // Normal order: submit C, resolve C -> visible list updates cleanly to C
  const view2 = panel.dom.byId.get('view')
  const kwInput2 = panel.dom.findAll(view2, (n) => n.tagName === 'INPUT' && n.className.includes('pm-kw'))[0]
  const form2 = panel.dom.findAll(view2, (n) => n.tagName === 'FORM' && n.className.includes('pm-leads-bar'))[0]
  kwInput2.value = '知识产权'
  kwInput2.trigger('input', { target: kwInput2 })
  form2.trigger('submit')
  await panel.flush(40)
  assert.equal(deferred.length, 3)
  deferred[2].resolve({ leads: [{ leadId: 'LEAD-C', title: '知识产权专项招标C', buyer: '科技集团' }], total: 1 })
  await panel.flush(30)
  assert.ok(panel.dom.byId.get('view').textContent.includes('知识产权专项招标C'))
})

test('UI-QA P1/P2/Polish (real panel.js): tender tab deduplicates summary/export with pending badge, RTL deadline isolates LTR bdi, and Continue uses secondary button style', async () => {
  const env = createSharedBackendEnv()
  const pid = '801'
  const proj = env.ensureProject(pid)
  proj.matrix = {
    version: 1,
    tenderPath: '正式招标文件.pdf',
    tenderer: '青川城投集团',
    project: '常年法律顾问',
    items: [
      { id: 'r1', kind: 'qualification', text: '执业满10年', status: 'met', evidence: ['q1'], edited: false },
      { id: 'r2', kind: 'scoring', text: '待核验项', score: '5', status: 'pending', evidence: [], edited: false }
    ]
  }
  env.getStore('u1')['acct:u1:bidLeadProjects'] = {
    'L-CONT': { projectId: pid, title: '已开工标讯', sourceUrl: 'https://www.ccgp.gov.cn/l-cont', createdAt: new Date().toISOString() }
  }
  env.searchLeads = [
    { leadId: 'L-CONT', title: '已开工标讯', buyer: '甲集团', deadline: '2027-01-08' },
    { leadId: 'L-NEW', title: '新案源标讯', buyer: '乙集团', deadline: '2027-01-12' }
  ]

  // Tender tab deduplication & pending badge
  const pTender = env.mountPanel({ projectId: pid, accountKey: 'u1', locale: 'zh-CN' })
  await pTender.flush(60)
  const viewT = pTender.dom.byId.get('view')
  const exportBtns = pTender.dom.findAll(viewT, (n) => n.tagName === 'BUTTON' && n.textContent === '导出 Excel')
  assert.equal(exportBtns.length, 1, 'tender tab must not duplicate 导出 Excel button when review bar is present')
  const summaryBoxes = pTender.dom.findAll(viewT, (n) => n.id === 'matrix-summary')
  assert.equal(summaryBoxes.length, 1, 'tender tab must render only one #matrix-summary')
  assert.ok(viewT.textContent.includes('待对照 1'), 'review bar must include 待对照 badge when pending > 0')

  // Leads tab: Continue uses secondary button, Prepare uses primary button; RTL ar-SA wraps deadline & price in <bdi dir="ltr">
  env.status = { available: true, mode: 'platform-gateway', provider: 'platform-gateway:qichacha', connectionRevision: 'rev-rtl', signedIn: true, platformGatewayEnabled: true, priceHint: '$0.0537 / search' }
  const pAr = env.mountPanel({ projectId: '', accountKey: 'u1', locale: 'ar-SA' })
  await pAr.flush(60)
  const viewAr = pAr.dom.byId.get('view')
  const bdis = pAr.dom.findAll(viewAr, (n) => n.tagName === 'BDI' && n.getAttribute('dir') === 'ltr')
  assert.ok(bdis.some((b) => b.textContent === '2027-01-08'), 'ar-SA deadline date must be isolated in <bdi dir="ltr">')
  assert.ok(bdis.some((b) => b.textContent === '$0.0537 / search'), 'ar-SA priceHint must be isolated in <bdi dir="ltr">')

  const pZh = env.mountPanel({ projectId: '', accountKey: 'u1', locale: 'zh-CN' })
  await pZh.flush(60)
  const viewZh = pZh.dom.byId.get('view')
  const contBtn = pZh.dom.findAll(viewZh, (n) => n.tagName === 'BUTTON' && n.textContent === '继续准备')[0]
  const prepBtn = pZh.dom.findAll(viewZh, (n) => n.tagName === 'BUTTON' && n.textContent === '准备投标')[0]
  assert.ok(contBtn && prepBtn)
  assert.ok(!contBtn.className.includes('awd-btn-primary'), '继续准备 should use secondary button styling')
  assert.ok(prepBtn.className.includes('awd-btn-primary'), '准备投标 should use primary button styling')
})

test('Gateway Pivot (real panel.js): active bidStatuses default, forecast toggle, hyphen-stripped regions, top-20 cap, dynamic priceHint, Gateway errors, and empty sourceUrl review bar', async () => {
  const env = createSharedBackendEnv()
  env.status = {
    available: true,
    mode: 'platform-gateway',
    provider: 'platform-gateway:qichacha',
    connectionRevision: 'rev-gw-1',
    signedIn: true,
    platformGatewayEnabled: true,
    priceHint: '¥0.36/次'
  }
  env.searchHandler = () => Promise.resolve({
    leads: [
      { leadId: 'LIVE-1', title: '广东省法律服务采购项目', buyer: '某机关', region: '广东省-广州市-番禺区', deadline: '2027-02-01' }
    ],
    total: 15314
  })

  const panel = env.mountPanel({ projectId: '', accountKey: 'u1', locale: 'zh-CN' })
  await panel.flush(60)
  assert.equal(env.calls.search.length, 1)
  assert.deepEqual(Array.from(env.calls.search[0].params.bidStatuses), ['招标', '招标变更', '澄清答疑'])
  assert.equal(env.calls.search[0].params.smartSort, true)
  assert.equal(env.calls.search[0].params.cursor, undefined)
  assert.equal(env.calls.search[0].params.limit, undefined)

  const viewText = panel.dom.byId.get('view').textContent
  assert.ok(viewText.includes('参考单价：¥0.36/次'), 'dynamic priceHint from status must render')
  assert.ok(viewText.includes('已展示最相关的前 1 条（共 15314 条）'), 'top-N cap notice must render when total > shown')

  // Region with hyphens + toggling includeForecast
  const view = panel.dom.byId.get('view')
  const rgInput = panel.dom.findAll(view, (n) => n.tagName === 'INPUT' && n.className.includes('pm-region'))[0]
  const forecastBox = panel.dom.findAll(view, (n) => n.tagName === 'INPUT' && n.getAttribute('type') === 'checkbox')[0]
  assert.ok(rgInput && forecastBox)
  rgInput.value = '广东省-广州市-番禺区'
  rgInput.trigger('input', { target: rgInput })
  forecastBox.checked = true
  forecastBox.trigger('change', { target: forecastBox })
  await panel.flush(60)
  assert.equal(env.calls.search.length, 2)
  assert.deepEqual(Array.from(env.calls.search[1].params.regions), ['广东省广州市番禺区'])
  assert.deepEqual(Array.from(env.calls.search[1].params.infoTypes), ['招标公告'])
  assert.equal(env.calls.search[1].params.bidStatuses, undefined)

  // Gateway structured NO_CREDITS error renders friendly human message with zero jargon
  env.searchHandler = () => Promise.reject(Object.assign(new Error('raw 409'), { code: 'NO_CREDITS' }))
  const form = panel.dom.findAll(panel.dom.byId.get('view'), (n) => n.tagName === 'FORM' && n.className.includes('pm-leads-bar'))[0]
  form.trigger('submit')
  await panel.flush(50)
  const noticeText = panel.dom.byId.get('notice').textContent
  assert.ok(noticeText.includes('余额不足'), 'NO_CREDITS must show human recharge copy')
  assert.ok(!/\b(409|Gateway|MCP|Token)\b/i.test(noticeText))

  // Empty sourceUrl (live QCC detail has no sourceUrl): review bar renders non-link dropRfpHint without broken button
  const pid = '810'
  const proj = env.ensureProject(pid)
  proj.matrix = {
    version: 1,
    tenderPath: '01-招标公告.md',
    tenderer: '某采购人',
    project: '法律服务项目',
    items: [{ id: 'r1', kind: 'qualification', text: '执业满5年', status: 'met', evidence: ['q1'], edited: false }]
  }
  env.getStore('u1')['acct:u1:bidLeadProjects'] = {
    'LIVE-1': { projectId: pid, title: '法律服务项目', sourceUrl: '', createdAt: new Date().toISOString() }
  }
  const pNoUrl = env.mountPanel({ projectId: pid, accountKey: 'u1', locale: 'zh-CN' })
  await pNoUrl.flush(60)
  const noUrlView = pNoUrl.dom.byId.get('view')
  const openSrcBtns = pNoUrl.dom.findAll(noUrlView, (n) => n.tagName === 'BUTTON' && n.textContent === '打开原公告')
  assert.equal(openSrcBtns.length, 0, 'empty sourceUrl must NOT render broken 打开原公告 button')
  assert.ok(noUrlView.textContent.includes('已按公告正文生成初稿'), 'empty sourceUrl notice project must render dropRfpHint')
})
