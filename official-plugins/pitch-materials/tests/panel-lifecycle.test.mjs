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
      if (k === 'disabled') this.disabled = true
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
    emit: (type, ev = {}) => { for (const fn of docListeners.get(type) || []) fn(ev) }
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
    status: { available: true, mode: 'platform-gateway', provider: 'platform-gateway:qichacha', connectionRevision: 'rev-1', signedIn: true, platformGatewayEnabled: true, priceHint: '¥0.36/次', detailPriceHint: '¥0.36/次' },
    signInResult: { connected: true },
    searchLeads: [],
    detailByLead: new Map(),
    searchDelayMs: 0,
    searchHandler: null,
    detailHandler: null,
    aiHandler: null,
    createError: null,
    generateExtra: {},
    aiExtractItems: [
      { kind: 'qualification', text: '依法设立的律师事务所，执业满10年', quote: '依法设立的律师事务所，执业满10年。' },
      { kind: 'scoring', text: '近三年国有企业常年法律顾问类似业绩', score: '10分', quote: '近三年国有企业常年法律顾问类似业绩每项2分，最高10分。' }
    ],
    aiMatchResults: [
      { id: 'r1', status: 'met', evidence: ['q1'], note: '具备执业满10年资质' },
      { id: 'r2', status: 'met', evidence: ['c1'], note: '具备国企法律顾问业绩' }
    ],
    calls: { openWorkspace: [], openSettings: [], signIn: [], openFile: [], search: [], detail: [], ai: [], archive: [], generate: [], matrixSave: [] },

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
            if (env.createError) throw env.createError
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
              env.calls.detail.push(params)
              if (env.detailHandler) return env.detailHandler(params)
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
            env.calls.ai.push(prompt)
            if (env.aiHandler) return env.aiHandler(prompt, opts)
            if (opts && opts.system && opts.system.includes('<requirements>')) {
              // 问到的每一条都答：没有预设的按「缺失」答，漏答另有专门用例
              const asked = [...prompt.matchAll(/^- id: (\S+) \|/gm)].map((m) => m[1])
              const known = new Set(env.aiMatchResults.map((r) => r.id))
              return JSON.stringify({ results: env.aiMatchResults.concat(asked.filter((id) => !known.has(id)).map((id) => ({ id, status: 'missing', evidence: [], note: '', gap: '资料库里没有对应内容' }))) })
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
              env.calls.generate.push({ projectId, kind: params.kind, params })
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
                data: Object.assign({ path: genPath, fileId, size: body.length, leaks: [], missingAliases: [], quote: null }, env.generateExtra)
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

      const view = () => dom.byId.get('view')
      const button = (label) => dom.findAll(view(), (n) => n.tagName === 'BUTTON' && n.textContent.startsWith(label))[0]
      return {
        dom,
        window: ctx,
        awd,
        text: () => view().textContent,
        button,
        // 律师看到价格后点「搜一次」：按钮是表单提交键
        submitSearch() {
          const form = dom.findAll(view(), (n) => n.tagName === 'FORM' && n.className.includes('pm-leads-bar'))[0]
          const submit = dom.findAll(form, (n) => n.tagName === 'BUTTON')[0]
          if (!submit.disabled) form.trigger('submit')
        },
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
  globalPanel.submitSearch()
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
  globalPanel2.submitSearch()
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
    status: 'pending', priceShown: '¥0.36/次', createdAt: Date.now()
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
  panel.submitSearch()
  await panel.flush(30)
  // First search is in-flight for acctA / rev-1; now sign out before it resolves!
  env.status = { available: false, mode: 'not_signed_in', provider: 'platform-gateway:qichacha', connectionRevision: 'rev-off', signedIn: false, platformGatewayEnabled: true, priceHint: '¥0.36/次', detailPriceHint: '¥0.36/次' }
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
  env.status = { available: true, mode: 'platform-gateway', provider: 'platform-gateway:qichacha', connectionRevision: 'rev-2', signedIn: true, platformGatewayEnabled: true, priceHint: '¥0.36/次', detailPriceHint: '¥0.36/次' }
  signInBtn.click()
  await panel.flush(40)
  assert.equal(env.calls.signIn.length, 1, 'clicking 连接账号 must invoke ai.signIn')
  assert.equal(env.calls.openSettings.length, 0, 'must NOT open removed MCP settings')
  assert.equal(env.calls.search.length, 1, 'signing in must not start a paid search on its own')
  panel.submitSearch()
  await panel.flush(40)
  assert.ok(panel.text().includes('新账号标讯'))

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
  inProj.submitSearch()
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
  globalP.submitSearch()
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
    status: 'pending', priceShown: '¥0.36/次', createdAt: Date.now()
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
    status: 'pending', priceShown: '¥0.36/次', createdAt: Date.now()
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
  env.status = { available: true, mode: 'platform-gateway', provider: 'platform-gateway:qichacha', connectionRevision: 'rev-101', signedIn: true, platformGatewayEnabled: true, priceHint: '¥0.36/次', detailPriceHint: '¥0.36/次' }
  env.searchLeads = [{ leadId: 'OLD-REV-1', title: '旧连接版本标讯', buyer: '旧单位' }]

  const p1 = env.mountPanel({ projectId: '', accountKey: 'u1' })
  await p1.flush(60)
  p1.submitSearch()
  await p1.flush(60)
  assert.equal(env.calls.search.length, 1)
  assert.ok(p1.dom.byId.get('view').textContent.includes('旧连接版本标讯'))
  assert.ok(env.getStore('u1')['acct:u1:bidLeadSearchCache'], 'search cache persisted under rev-101')

  // Simulate panel closed, backend connectionRevision bumps to rev-102 -> panel reopens
  env.status = { available: true, mode: 'platform-gateway', provider: 'platform-gateway:qichacha', connectionRevision: 'rev-102', signedIn: true, platformGatewayEnabled: true, priceHint: '¥0.36/次', detailPriceHint: '¥0.36/次' }
  env.searchLeads = [{ leadId: 'NEW-REV-2', title: '新连接版本标讯', buyer: '新单位' }]

  const p2 = env.mountPanel({ projectId: '', accountKey: 'u1' })
  await p2.flush(60)
  p2.submitSearch()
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
  panel.submitSearch()
  await panel.flush(40)
  // Search A is in-flight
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
  env.status = { available: true, mode: 'platform-gateway', provider: 'platform-gateway:qichacha', connectionRevision: 'rev-rtl', signedIn: true, platformGatewayEnabled: true, priceHint: '$0.0537 / search', detailPriceHint: '$0.0537 / search' }
  const pAr = env.mountPanel({ projectId: '', accountKey: 'u1', locale: 'ar-SA' })
  await pAr.flush(60)
  pAr.submitSearch()
  await pAr.flush(60)
  const viewAr = pAr.dom.byId.get('view')
  const bdis = pAr.dom.findAll(viewAr, (n) => n.tagName === 'BDI' && n.getAttribute('dir') === 'ltr')
  assert.ok(bdis.some((b) => b.textContent === '2027-01-08'), 'ar-SA deadline date must be isolated in <bdi dir="ltr">')
  assert.ok(bdis.some((b) => b.textContent === '$0.0537'), 'ar-SA priceHint must be isolated in <bdi dir="ltr">')

  const pZh = env.mountPanel({ projectId: '', accountKey: 'u1', locale: 'zh-CN' })
  await pZh.flush(60)
  pZh.submitSearch()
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
    priceHint: '¥0.36/次',
    detailPriceHint: '¥0.36/次'
  }
  env.searchHandler = () => Promise.resolve({
    leads: [
      { leadId: 'LIVE-1', title: '广东省法律服务采购项目', buyer: '某机关', region: '广东省-广州市-番禺区', deadline: '2027-02-01' }
    ],
    total: 15314
  })

  const panel = env.mountPanel({ projectId: '', accountKey: 'u1', locale: 'zh-CN' })
  await panel.flush(60)
  panel.submitSearch()
  await panel.flush(60)
  assert.equal(env.calls.search.length, 1)
  assert.deepEqual(Array.from(env.calls.search[0].params.bidStatuses), ['招标', '招标变更', '澄清答疑'])
  assert.equal(env.calls.search[0].params.smartSort, true)
  assert.equal(env.calls.search[0].params.cursor, undefined)
  assert.equal(env.calls.search[0].params.limit, undefined)

  const viewText = panel.dom.byId.get('view').textContent
  assert.ok(viewText.includes('每次搜索 ¥0.36，没有结果也计费'), 'dynamic priceHint from status must render')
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
  assert.equal(env.calls.search.length, 1, 'ticking a filter must not start a paid search')
  panel.submitSearch()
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
    items: [{ id: 'r1', kind: 'qualification', text: '执业满5年', status: 'met', evidence: ['q1'], edited: false }],
    autoDraft: { path: '投标材料/投标文件.docx', id: '1', size: 10 }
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

// ---------- dev-board#2934：付费先见价、失败要看得见 ----------

const PRICE = '¥0.36/次'
const FULL_TEXT = '依法设立的律师事务所，执业满10年。近三年国有企业常年法律顾问类似业绩每项2分，最高10分。'
const LEAD = { leadId: 'QCC-2934', title: '青川城投常年法律顾问招标公告', buyer: '青川城投集团', budget: '500000', budgetUnit: '元', deadline: '2027-01-20 09:30:00' }

async function searched(env, opts) {
  const p = env.mountPanel(Object.assign({ projectId: '', accountKey: 'u1' }, opts))
  await p.flush(50)
  p.submitSearch()
  await p.flush(50)
  return p
}

function pendingEnv(pid, extra) {
  const env = createSharedBackendEnv()
  env.ensureProject(pid)
  env.detailByLead.set(LEAD.leadId, Object.assign({}, LEAD, { fullText: FULL_TEXT }))
  env.getStore('u1')['acct:u1:pendingAutoBid'] = Object.assign({ version: 1, accountKey: 'u1', projectId: pid, lead: LEAD, status: 'pending', priceShown: PRICE, createdAt: Date.now() }, extra)
  return env
}

test('首次打开不搜索：先看到价格，点了才搜，并带上看到的价格', async () => {
  const env = createSharedBackendEnv()
  env.searchLeads = [LEAD]
  const p = env.mountPanel({ accountKey: 'u1' })
  await p.flush(60)
  assert.equal(env.calls.search.length, 0)
  assert.ok(p.button('搜一次 ¥0.36'))
  assert.ok(p.text().includes('每次搜索 ¥0.36，没有结果也计费'))
  p.submitSearch()
  await p.flush(60)
  assert.equal(env.calls.search.length, 1)
  assert.equal(env.calls.search[0].params.priceShown, PRICE)
  assert.ok(p.text().includes('读取正文 ¥0.36'))
})

test('取不到价格：不能搜索也不能准备投标，写明原因并可重新检测', async () => {
  const env = createSharedBackendEnv()
  env.searchLeads = [LEAD]
  await searched(env)
  env.status = Object.assign({}, env.status, { priceHint: '', detailPriceHint: '' })
  const p = env.mountPanel({ accountKey: 'u1' })
  await p.flush(60)
  p.submitSearch()
  await p.flush(40)
  assert.equal(env.calls.search.length, 1)
  assert.ok(p.text().includes('没有取到价格'))
  assert.equal(p.button('准备投标').disabled, true)
  env.status = Object.assign({}, env.status, { priceHint: PRICE, detailPriceHint: PRICE })
  p.button('重新检测').click()
  await p.flush(60)
  assert.equal(p.button('准备投标').disabled, false)
  assert.equal(env.calls.search.length, 1)
})

const AUTO = 'acct:u1:bidLeadAuto'
const autoBox = (p) => p.dom.findAll(p.dom.byId.get('view'), (n) => n.className === 'pm-check pm-auto-toggle')[0].children[0]
const setAuto = async (p, on) => {
  const box = autoBox(p)
  box.checked = on
  box.trigger('change', { target: box })
  await p.flush(30)
}
const openPanel = async (env) => { const p = env.mountPanel({ accountKey: 'u1' }); await p.flush(70); return p }
/** 隔一天再打开。 */
const nextDay = (env) => {
  if (env.getStore('u1')[AUTO]) env.getStore('u1')[AUTO].lastDate = '2020-01-01'
  return openPanel(env)
}

test('每天自动更新默认不勾：搜过一次、没勾，隔天打开不付费；勾选框写明每次多少钱', async () => {
  const env = createSharedBackendEnv()
  env.searchLeads = [LEAD]
  let p = await searched(env)
  assert.equal(autoBox(p).checked, false)
  assert.ok(p.text().includes('每天自动更新一次，每次 ¥0.36'), p.text())
  p = await openPanel(env)
  assert.ok(p.text().includes(LEAD.title), '当天重开直接显示上次结果')
  p = await nextDay(env)
  assert.equal(env.calls.search.length, 1)
  assert.equal(autoBox(p).checked, false)
})

test('勾上以后：勾的当天不付费，隔天只付一次；取消后不再付', async () => {
  const env = createSharedBackendEnv()
  env.searchLeads = [LEAD]
  let p = await openPanel(env)
  await setAuto(p, true)
  assert.equal(autoBox(p).checked, true)
  p = await openPanel(env)
  assert.equal(autoBox(p).checked, true)
  assert.equal(env.calls.search.length, 0, '勾的当天不自动搜')
  await nextDay(env)
  assert.equal(env.calls.search.length, 1)
  p = await openPanel(env)
  assert.equal(env.calls.search.length, 1, '同一天再打开不再付')
  await setAuto(p, false)
  p = await nextDay(env)
  assert.equal(env.calls.search.length, 1)
  assert.equal(autoBox(p).checked, false)
})

test('勾着时手动搜过，当天不再自动搜，勾选不变', async () => {
  const env = createSharedBackendEnv()
  env.searchLeads = [LEAD]
  let p = await openPanel(env)
  await setAuto(p, true)
  env.getStore('u1')[AUTO].lastDate = '2020-01-01'
  p.submitSearch()
  await p.flush(60)
  p = await openPanel(env)
  assert.equal(env.calls.search.length, 1)
  assert.equal(autoBox(p).checked, true)
})

test('价格变了自动更新就停：变回原价也不恢复，重新勾上才继续', async () => {
  const env = createSharedBackendEnv()
  env.searchLeads = [LEAD]
  await setAuto(await openPanel(env), true)
  env.status = Object.assign({}, env.status, { priceHint: '¥0.50/次' })
  let p = await nextDay(env)
  assert.equal(env.calls.search.length, 0)
  assert.equal(autoBox(p).checked, false)
  assert.ok(p.text().includes('每天自动更新一次，每次 ¥0.50'))
  env.status = Object.assign({}, env.status, { priceHint: PRICE })
  p = await nextDay(env)
  assert.equal(env.calls.search.length, 0)
  assert.equal(autoBox(p).checked, false)
  await setAuto(p, true)
  await nextDay(env)
  assert.equal(env.calls.search.length, 1)
})

test('以前被自动勾上的，更新后变回不勾、不付费', async () => {
  for (const old of [{}, { off: false }, { off: true }, { claim: 'x' }]) {
    const env = createSharedBackendEnv()
    env.searchLeads = [LEAD]
    env.getStore('u1')[AUTO] = Object.assign({ seenPrice: PRICE, lastDate: '2020-01-01' }, old)
    let p = await openPanel(env)
    assert.equal(env.calls.search.length, 0, JSON.stringify(old))
    assert.equal(autoBox(p).checked, false)
    // 之后自己点一次搜索，也不会带着旧记录重新勾上
    p.submitSearch()
    await p.flush(60)
    p = await nextDay(env)
    assert.equal(env.calls.search.length, 1)
    assert.equal(autoBox(p).checked, false)
  }
})

test('点击时价格已变：不搜索，换上新价格请律师再点', async () => {
  const env = createSharedBackendEnv()
  const p = env.mountPanel({ accountKey: 'u1' })
  await p.flush(60)
  env.status = Object.assign({}, env.status, { priceHint: '¥0.50/次' })
  p.submitSearch()
  await p.flush(60)
  assert.equal(env.calls.search.length, 0)
  assert.ok(p.button('搜一次 ¥0.50'))
  assert.ok(p.dom.byId.get('notice').textContent.includes('价格已更新'))
})

test('准备投标把看到的详情价格带到新项目', async () => {
  const env = createSharedBackendEnv()
  env.searchLeads = [LEAD]
  env.detailByLead.set(LEAD.leadId, Object.assign({}, LEAD, { fullText: FULL_TEXT }))
  const p = await searched(env)
  p.button('准备投标').click()
  await p.flush(60)
  assert.equal(env.calls.detail.length, 0)
  assert.equal(env.getStore('u1')['acct:u1:pendingAutoBid'].priceShown, PRICE)
  const p2 = env.mountPanel({ projectId: env.calls.openWorkspace[0].projectId, accountKey: 'u1' })
  await p2.waitFor(() => env.calls.generate.length)
  assert.equal(env.calls.detail[0].priceShown, PRICE)
  assert.equal(env.calls.generate[0].params.project, '青川城投常年法律顾问')
})

test('接续任务没有带价格：先显示价格等律师点，不自动读取正文', async () => {
  const env = pendingEnv('901', { priceShown: undefined })
  const p = env.mountPanel({ projectId: '901', accountKey: 'u1' })
  await p.flush(80)
  assert.equal(env.calls.detail.length, 0)
  assert.ok(p.text().includes('读取正文 ¥0.36'))
  p.button('重试准备').click()
  await p.waitFor(() => env.calls.generate.length)
  assert.equal(env.calls.detail.length, 1)
})

test('没有拿到公告正文：明说，不出稿', async () => {
  const env = pendingEnv('902')
  env.detailHandler = () => Promise.reject(Object.assign(new Error('raw'), { code: 'UPSTREAM_FAILED' }))
  const p = env.mountPanel({ projectId: '902', accountKey: 'u1' })
  await p.flush(100)
  assert.equal(env.calls.generate.length, 0)
  assert.equal(env.calls.openFile.length, 0)
  assert.ok(p.text().includes('没有拿到公告正文'))
  assert.ok(p.text().includes('标讯服务暂时繁忙'))
  assert.ok(p.button('重试准备'))
})

test('AI 没写成：面板写清缺哪几部分，不打开稿子；重试不再付一次正文费', async () => {
  const env = pendingEnv('903')
  env.aiHandler = () => Promise.reject(new Error('ai down'))
  const p = env.mountPanel({ projectId: '903', accountKey: 'u1' })
  await p.waitFor(() => p.button('重试准备'), 15000)
  assert.equal(env.calls.generate.length, 0)
  assert.equal(env.calls.openFile.length, 0)
  assert.ok(p.text().includes('招标要求没有读出来'), p.text())
  // 重新打开也还看得到原因
  const p2 = env.mountPanel({ projectId: '903', accountKey: 'u1' })
  await p2.flush(60)
  assert.ok(p2.text().includes('招标要求没有读出来'))
  assert.ok(!p2.text().includes('读取正文 ¥0.36'))
  env.aiHandler = null
  p2.button('重试准备').click()
  await p2.waitFor(() => env.calls.generate.length)
  assert.equal(env.calls.generate.length, 1)
  assert.equal(env.calls.detail.length, 1)
})

for (const [pid, sourceUrl] of [['931', ''], ['932', 'https://example.com/notice/932']]) {
  test('没写成、还没有稿子时不说“已生成初稿”，写成后才说（' + (sourceUrl ? '有' : '没有') + '原公告链接）', async () => {
    const env = pendingEnv(pid)
    const store = env.getStore('u1')
    store['acct:u1:pendingAutoBid'].lead = Object.assign({}, LEAD, { sourceUrl })
    store['acct:u1:bidLeadProjects'] = { [LEAD.leadId]: { projectId: pid, title: LEAD.title, sourceUrl, createdAt: new Date().toISOString() } }
    const showGenerate = async (panel) => { panel.dom.tabs.find((n) => n.dataset.tab === 'generate').click(); await panel.flush(20) }
    env.detailByLead.set(LEAD.leadId, Object.assign({}, LEAD, { fullText: FULL_TEXT, sourceUrl }))
    env.aiHandler = () => Promise.reject(new Error('ai down'))
    const p = env.mountPanel({ projectId: pid, accountKey: 'u1' })
    await p.waitFor(() => p.button('重试准备'), 15000)
    await p.flush(60)
    const reopened = env.mountPanel({ projectId: pid, accountKey: 'u1' })
    await reopened.flush(60)
    for (const panel of [p, reopened]) {
      await showGenerate(panel)
      assert.equal(!!panel.button('打开原公告'), !!sourceUrl)
      assert.ok(!/已按公告(正文)?生成初稿/.test(panel.text()), panel.text())
      assert.ok(panel.text().includes('把正式招标文件放进这个项目，可以自动补全评分细则。'), panel.text())
    }
    env.aiHandler = null
    reopened.button('重试准备').click()
    await reopened.waitFor(() => env.calls.generate.length)
    await reopened.flush(80)
    const after = env.mountPanel({ projectId: pid, accountKey: 'u1' })
    await after.flush(60)
    for (const panel of [reopened, after]) {
      await showGenerate(panel)
      assert.ok(/已按公告(正文)?生成初稿/.test(panel.text()), panel.text())
    }
  })
}

test('没有建成项目时只对这一条提示再点一次', async () => {
  const env = createSharedBackendEnv()
  env.searchLeads = [LEAD]
  env.createError = Object.assign(new Error('no'), { code: 'permission_denied' })
  env.getStore('u1')['acct:u1:pendingAutoBid'] = { version: 1, accountKey: 'u1', projectId: '1', lead: { leadId: 'OTHER', title: '另一条' }, status: 'failed', createdAt: 1 }
  const p = await searched(env)
  p.button('准备投标').click()
  await p.flush(60)
  assert.ok(p.text().includes('没有建成项目，请再点一次'))
  env.createError = null
  p.button('重试准备').click()
  await p.flush(60)
  assert.equal(env.getStore('u1')['acct:u1:pendingAutoBid'].lead.leadId, LEAD.leadId)
})

test('列表：金额带单位、截止到分钟；没有本所资料时不标匹配程度', async () => {
  const env = createSharedBackendEnv()
  env.searchLeads = [LEAD, Object.assign({}, LEAD, { leadId: 'B', budget: '300000', budgetUnit: '' })]
  const p = await searched(env)
  assert.ok(p.text().includes('50万元'))
  assert.ok(p.text().includes('300,000（金额单位以公告为准）'))
  assert.ok(p.text().includes('2027-01-20 09:30') && !p.text().includes('09:30:00'))
  assert.ok(p.text().includes('还没有本所资料，按通用条件找的'))
  assert.ok(!/高匹配|较匹配/.test(p.text()))
})

test('审阅条：列出缺的资料、暂用的报价、没有原公告链接', async () => {
  const env = pendingEnv('904')
  env.getStore('u1')['acct:u1:bidLeadProjects'] = { [LEAD.leadId]: { projectId: '904', title: LEAD.title, sourceUrl: '', createdAt: '2026-12-30' } }
  env.generateExtra = { missing: ['firmName', 'lawyers'], quote: { total: '¥370,800.00' } }
  const p = env.mountPanel({ projectId: '904', accountKey: 'u1' })
  await p.waitFor(() => p.text().includes('待补'))
  assert.ok(/待补：.*律所名称.*律师/.test(p.text()), p.text())
  assert.ok(p.text().includes('合计 ¥370,800.00。发出前请确认'))
  assert.ok(p.text().includes('没有原公告链接，请按标题到发布平台查找'))
  p.button('去填写').click()
  assert.ok(p.dom.byId.get('view').textContent.includes('律所信息') || p.dom.findAll(p.dom.byId.get('view'), (n) => n.id === 'firm-name').length)
})

// ---------- 复核意见与真机走查的回归（PR #2926） ----------

const noticeOf = (p) => p.dom.byId.get('notice').textContent

test('付费调用带上看价时的账户；看价后账户变了，不付费，换上新价格再点', async () => {
  const env = createSharedBackendEnv()
  env.searchLeads = [LEAD]
  const p = await searched(env)
  assert.equal(env.calls.search[0].params.connectionRevision, 'rev-1')
  p.button('准备投标').click()
  await p.flush(60)
  assert.equal(env.getStore('u1')['acct:u1:pendingAutoBid'].connectionRevision, 'rev-1')
  // 换到新项目之前账户变了：交接的仍是看价时的账户，由后端拒绝
  env.status = Object.assign({}, env.status, { connectionRevision: 'rev-2' })
  env.detailByLead.set(LEAD.leadId, Object.assign({}, LEAD, { fullText: FULL_TEXT }))
  const p2 = env.mountPanel({ projectId: env.calls.openWorkspace[0].projectId, accountKey: 'u1' })
  await p2.waitFor(() => env.calls.detail.length)
  assert.equal(env.calls.detail[0].connectionRevision, 'rev-1')

  const q = env.mountPanel({ accountKey: 'u1' })
  await q.flush(60)
  const before = env.calls.search.length
  env.status = Object.assign({}, env.status, { connectionRevision: 'rev-3' })
  q.submitSearch()
  await q.flush(60)
  assert.equal(env.calls.search.length, before)
  assert.ok(noticeOf(q).includes('价格已更新'), noticeOf(q))
  q.submitSearch()
  await q.flush(60)
  assert.equal(env.calls.search[before].params.connectionRevision, 'rev-3')
})

test('两个窗口同时打开：每日自动更新只付费一次', async () => {
  const env = createSharedBackendEnv()
  env.searchLeads = [LEAD]
  env.getStore('u1')[AUTO] = { onPrice: PRICE, lastDate: '2020-01-01' }
  const w1 = env.mountPanel({ accountKey: 'u1' })
  const w2 = env.mountPanel({ accountKey: 'u1' })
  await Promise.all([w1.flush(150), w2.flush(150)])
  assert.equal(env.calls.search.length, 1)
})

test('别的窗口已经更新过或关掉了自动更新：这个窗口不再付费', async () => {
  for (const other of [{ lastDate: 'today' }, { onPrice: '' }]) {
    const env = createSharedBackendEnv()
    env.getStore('u1')[AUTO] = { onPrice: PRICE, lastDate: '2020-01-01' }
    const p = env.mountPanel({ accountKey: 'u1' })
    const d = new Date()
    const today = [d.getFullYear(), d.getMonth() + 1, d.getDate()].join('-')
    // 面板读完设置、还没搜索时，另一窗口写入
    const orig = p.awd.services.request
    p.awd.services.request = async (s, op, params) => {
      if (op === 'status') env.getStore('u1')[AUTO] = Object.assign({ onPrice: PRICE, lastDate: '2020-01-01' }, other, other.lastDate ? { lastDate: today } : {})
      return orig(s, op, params)
    }
    await p.flush(120)
    assert.equal(env.calls.search.length, 0, JSON.stringify(other))
  }
})

test('勾选或取消没有保存成功：勾选框还原并说明', async () => {
  for (const on of [true, false]) {
    const env = createSharedBackendEnv()
    const p = await openPanel(env)
    if (!on) await setAuto(p, true)
    env.storageQuotaForceFail = true
    await setAuto(p, on)
    assert.equal(autoBox(p).checked, !on)
    assert.ok(noticeOf(p).includes('没有保存成功'), noticeOf(p))
  }
})

test('归档的公告不见了：先显示价格，再点才重新读取', async () => {
  const env = pendingEnv('911', { status: 'failed', pitchCode: 'extract_failed', noticePath: '01-招标公告.md' })
  const p = env.mountPanel({ projectId: '911', accountKey: 'u1' })
  await p.flush(80)
  assert.ok(!p.text().includes('读取正文 ¥0.36'))
  p.button('重试准备').click()
  await p.flush(100)
  assert.equal(env.calls.detail.length, 0)
  assert.ok(p.text().includes('公告文件找不到了'), p.text())
  assert.ok(p.text().includes('读取正文 ¥0.36'))
  p.button('重试准备').click()
  await p.waitFor(() => env.calls.generate.length)
  assert.equal(env.calls.detail.length, 1)
  assert.equal(env.calls.detail[0].priceShown, PRICE)
})

test('搜索时后端说价格变了：按钮上的价格跟着刷新', async () => {
  const env = createSharedBackendEnv()
  env.searchHandler = () => {
    env.status = Object.assign({}, env.status, { priceHint: '¥0.50/次' })
    return Promise.reject(Object.assign(new Error('x'), { code: 'price_not_shown' }))
  }
  const p = await searched(env)
  assert.ok(p.button('搜一次 ¥0.50'), p.text())
  assert.ok(noticeOf(p).includes('价格已更新'))
})

const matchAsk = (opts) => !!(opts && opts.system && opts.system.includes('<requirements>'))
const extracted = (env) => JSON.stringify({ tenderer: '青川城投集团', project: '常年法律顾问服务', items: env.aiExtractItems })

test('AI 对照返回空或漏条：漏的再问一次，还是漏就停下，不生成不打开', async () => {
  for (const results of [[], [{ id: 'r1', status: 'met', evidence: ['q1'] }]]) {
    const env = pendingEnv('912')
    const asked = []
    env.aiHandler = (prompt, opts) => {
      if (!matchAsk(opts)) return extracted(env)
      asked.push(prompt)
      return JSON.stringify({ results })
    }
    const p = env.mountPanel({ projectId: '912', accountKey: 'u1' })
    await p.waitFor(() => p.button('重试准备'), 15000)
    assert.equal(asked.length, 2)
    assert.equal(asked[1].includes('id: r1 '), !results.length, '第二次只问漏掉的')
    assert.ok(asked[1].includes('id: r2 '))
    assert.equal(env.calls.generate.length, 0)
    assert.equal(env.calls.openFile.length, 0)
    assert.ok(p.text().includes('没有和本所资料对照完'))
  }
})

test('漏的一条第二次补上了：照常出稿', async () => {
  const env = pendingEnv('913')
  let n = 0
  env.aiHandler = (prompt, opts) => (matchAsk(opts) ? JSON.stringify({ results: [env.aiMatchResults[n++]] }) : extracted(env))
  const p = env.mountPanel({ projectId: '913', accountKey: 'u1' })
  await p.waitFor(() => env.calls.generate.length, 8000)
  await p.flush(60)
  assert.equal(env.calls.generate.length, 1)
  assert.ok(env.ensureProject('913').matrix.items.every((it) => it.status !== 'pending'))
})

const NOTICE_URL = 'https://ctbpsp.com/#/bulletinDetail?uuid=1b2c3d'
const emptyNoticeEnv = (pid, detail) => {
  const env = pendingEnv(pid)
  env.getStore('u1')['acct:u1:bidLeadProjects'] = { [LEAD.leadId]: { projectId: pid, title: LEAD.title, sourceUrl: '', createdAt: '2026-12-30' } }
  env.detailByLead.set(LEAD.leadId, Object.assign({}, LEAD, detail))
  env.searchLeads = [LEAD]
  return env
}

test('企查查没给正文：不出稿，说清楚，给原公告链接或提示按标题查找，不再收第二次费', async () => {
  for (const [fullText, sourceUrl] of [['信息来源：' + NOTICE_URL, NOTICE_URL], ['', '']]) {
    const env = emptyNoticeEnv('914', { fullText, sourceUrl })
    const p = env.mountPanel({ projectId: '914', accountKey: 'u1' })
    await p.flush(120)
    // 重开面板、另一条标讯占用了待办记录，都还看得到同样的说明
    const p2 = env.mountPanel({ projectId: '914', accountKey: 'u1' })
    await p2.flush(80)
    env.getStore('u1')['acct:u1:pendingAutoBid'] = null
    const p3 = env.mountPanel({ projectId: '914', accountKey: 'u1' })
    await p3.flush(80)
    for (const panel of [p, p2, p3]) {
      const text = panel.text()
      assert.ok(text.includes('企查查没有给出这条公告的正文'), text)
      assert.ok(text.includes('招标文件') && text.includes('放进这个项目'), text)
      assert.ok(!text.includes('没有拿到公告正文') && !text.includes('读取正文 ¥0.36'), text)
      assert.ok(!panel.button('重试准备'))
      if (sourceUrl) assert.ok(panel.button('打开原公告'), text)
      else assert.ok(text.includes('请按标题到发布平台查找'), text)
    }
    assert.equal(env.calls.detail.length, 1)
    assert.equal(env.calls.generate.length + env.calls.archive.length + env.calls.ai.length, 0)
  }
})

test('没有正文的公告：列表里不再标价，点「继续准备」也不再收费', async () => {
  const env = emptyNoticeEnv('917', { fullText: '', sourceUrl: '' })
  await env.mountPanel({ projectId: '917', accountKey: 'u1' }).flush(120)
  assert.equal(env.calls.detail.length, 1)
  // 重开后先看到说明；律师自己点回「案源」再搜
  const p = env.mountPanel({ projectId: '917', accountKey: 'u1' })
  await p.flush(50)
  p.dom.tabs.find((b) => b.getAttribute('data-tab') === 'leads').trigger('click')
  await p.flush(50)
  p.submitSearch()
  await p.flush(50)
  assert.ok(!p.dom.findAll(p.dom.byId.get('view'), (n) => n.className === 'pm-lead-price').length, p.text())
  p.button('继续准备').click()
  await p.flush(80)
  assert.equal(env.calls.detail.length, 1)
  assert.ok(p.text().includes('企查查没有给出这条公告的正文'), p.text())
})

test('没有正文时放入招标文件：接着写出初稿，不付费，提示随之消失', async () => {
  const env = emptyNoticeEnv('918', { fullText: '', sourceUrl: '' })
  twoQuotes(env, '918')
  const p = env.mountPanel({ projectId: '918', accountKey: 'u1' })
  await p.flush(120)
  const proj = env.ensureProject('918')
  proj.files.push({ id: '950', path: '招标文件.pdf', name: '招标文件.pdf', size: 99, updatedAt: '2026-12-30T10:00:00' })
  proj.fileContents['招标文件.pdf'] = FULL_TEXT + '最高限价：20万元。投标文件应当于2027年1月20日前递交，逾期不予受理。'
  await p.emitEvent('files.changed', {})
  await p.waitFor(() => env.calls.generate.length)
  await p.flush(80)
  assert.equal(env.calls.detail.length, 1)
  assert.equal(env.calls.generate[0].params.quoteLimit, 200000)
  assert.ok(!p.text().includes('企查查没有给出'), p.text())
  assert.equal(env.getStore('u1')['acct:u1:pendingAutoBid'], null)
  const p2 = env.mountPanel({ projectId: '918', accountKey: 'u1' })
  await p2.flush(80)
  assert.ok(!p2.text().includes('企查查没有给出'), p2.text())
})

test('招标文件在面板关着时放进来：重开后点一下就接着写', async () => {
  const env = emptyNoticeEnv('919', { fullText: '', sourceUrl: '' })
  await env.mountPanel({ projectId: '919', accountKey: 'u1' }).flush(120)
  const proj = env.ensureProject('919')
  proj.files.push({ id: '951', path: '招标文件.pdf', name: '招标文件.pdf', size: 99, updatedAt: '2026-12-30T10:00:00' })
  proj.fileContents['招标文件.pdf'] = FULL_TEXT + '投标文件应当于2027年1月20日前递交，逾期不予受理。'
  const p = env.mountPanel({ projectId: '919', accountKey: 'u1' })
  await p.flush(80)
  p.button('用“招标文件.pdf”接着写').click()
  await p.waitFor(() => env.calls.generate.length)
  assert.equal(env.calls.detail.length, 1)
})

test('读过正文但没写成，中间又准备了别的标讯：回来接着写不再收费', async () => {
  const env = pendingEnv('920')
  env.aiHandler = () => Promise.reject(new Error('ai down'))
  const p = env.mountPanel({ projectId: '920', accountKey: 'u1' })
  await p.waitFor(() => p.button('重试准备'), 15000)
  assert.equal(env.calls.detail.length, 1)
  env.getStore('u1')['acct:u1:pendingAutoBid'] = null
  env.aiHandler = null
  env.searchLeads = [LEAD]
  const p2 = await searched(env, { projectId: '920' })
  assert.ok(!p2.dom.findAll(p2.dom.byId.get('view'), (n) => n.className === 'pm-lead-price').length, p2.text())
  p2.button('继续准备').click()
  await p2.waitFor(() => env.calls.generate.length)
  assert.equal(env.calls.detail.length, 1)
})

test('价格旁写明：有的公告没有正文，查了也会收费', async () => {
  const env = createSharedBackendEnv()
  env.searchLeads = [LEAD]
  const p = await searched(env)
  assert.ok(p.text().includes('有的公告没有正文，查了也会收费'), p.text())
  const q = pendingEnv('921', { priceShown: undefined }).mountPanel({ projectId: '921', accountKey: 'u1' })
  await q.flush(80)
  assert.ok(q.text().includes('有的公告没有正文，查了也会收费'), q.text())
})

const twoQuotes = (env, pid) => {
  const lib = env.ensureProject(pid).library
  const fixed = { note: '含日常咨询与合同审查。', items: [{ kind: 'fixed', label: '顾问费', amount: '412000' }] }
  lib.quotes = [Object.assign({}, lib.quotes[0], fixed, { id: 'p1', name: '常年顾问固定费' }), Object.assign({}, lib.quotes[0], { id: 'p2', name: '计时收费' })]
  return lib
}
const draftWith = async (pid, extraText, quote) => {
  const env = pendingEnv(pid, { lead: Object.assign({}, LEAD, { budget: '', budgetUnit: '' }) })
  env.detailByLead.set(LEAD.leadId, Object.assign({}, LEAD, { budget: '', budgetUnit: '', fullText: FULL_TEXT + extraText }))
  env.generateExtra = { missing: ['firmName', 'lawyers'], quote }
  const lib = twoQuotes(env, pid)
  const p = env.mountPanel({ projectId: pid, accountKey: 'u1' })
  await p.waitFor(() => p.text().includes('待补'))
  const p2 = env.mountPanel({ projectId: pid, accountKey: 'u1' })
  await p2.flush(80)
  const { default: core } = await import('../web/pitch-core.js')
  const rows = core.exportSheets(env.ensureProject(pid).matrix, lib, (k, v) => k + JSON.stringify(v || {}), 'zh-CN')[0].rows
  return { env, panels: [p, p2], notes: rows.slice(1, 4).map((r) => r.join('|')).join('\n') }
}

test('审阅提示重开面板后还在：待补、报价共几个用第几个；内部核对清单也写', async () => {
  const { panels, notes } = await draftWith('915', '最高限价（元）：400000', { total: '¥370,800.00' })
  for (const panel of panels) {
    const text = panel.text()
    assert.ok(/待补：.*律所名称.*律师/.test(text), text)
    assert.ok(text.includes('常年顾问固定费') && text.includes('共 2 个，用的是第 1 个'), text)
    assert.ok(!text.includes('超过会废标') && !text.includes('待定'), text)
  }
  assert.ok(notes.includes('panel.export.quoteFrom{"name":"常年顾问固定费"'), notes)
})

test('报价高于公告限价：限价交给成稿工具，面板和核对清单写明两个数，报价待定', async () => {
  const { env, panels, notes } = await draftWith('922', '最高限价（元）：200000', { total: '¥370,800.00', pending: true })
  assert.equal(env.calls.generate[0].params.quoteLimit, 200000)
  for (const panel of panels) {
    const text = panel.text()
    assert.ok(/公告限价 .*200,000.*按您的收费标准算出 .*370,800.*超过会废标/.test(text), text)
    assert.ok(text.includes('【待定】'), text)
    assert.ok(!text.includes('用的是第 1 个'), text)
    assert.ok(text.includes('您写的报价说明没有放进稿子'), text)
  }
  assert.ok(!/合计 ?¥370,800/.test(panels[0].text()), panels[0].text())
  assert.ok(notes.includes('panel.review.overLimit') && notes.includes('panel.review.quotePending'), notes)
  assert.ok(!notes.includes('panel.export.quoteFrom'), notes)
})

test('限价认不准：不比对、不改报价，面板和核对清单都写认不准', async () => {
  const { env, panels, notes } = await draftWith('923', '最高限价：10万元/年', { total: '¥370,800.00' })
  assert.ok(!env.calls.generate[0].params.quoteLimit)
  for (const panel of panels) assert.ok(panel.text().includes('认不准') && !panel.text().includes('超过会废标'), panel.text())
  assert.ok(notes.includes('panel.review.limitUnsure'), notes)
})

test('两个包件各有限价：不比、不改报价，两个数都写给律师看', async () => {
  const { env, panels, notes } = await draftWith('924', '本项目分两包：包1最高限价：20万元；包2最高限价：50万元。', { total: '¥370,800.00' })
  assert.ok(!env.calls.generate[0].params.quoteLimit)
  for (const panel of panels) {
    const text = panel.text()
    assert.ok(text.includes('包1最高限价：20万元') && text.includes('包2最高限价：50万元') && text.includes('认不准'), text)
    assert.ok(!text.includes('待定') && !text.includes('废标'), text)
  }
  assert.ok(notes.includes('panel.review.limitUnsure'), notes)
})

test('多个包组限价相同、报价高过它：留待定，面板和核对清单请律师核对是单包还是总价', async () => {
  const { env, panels, notes } = await draftWith('933', '本项目分为6个包组。最高限价（元）：200000。', { total: '¥370,800.00', pending: true })
  assert.equal(env.calls.generate[0].params.quoteLimit, 200000)
  for (const panel of panels) {
    const text = panel.text()
    assert.ok(/公告最高限价 .*200,000.*算出的报价 .*370,800.*高过它，请核对是单个包组的限价还是总价/.test(text), text)
    assert.ok(text.includes('【待定】') && !text.includes('认不准') && !text.includes('废标'), text)
  }
  assert.ok(notes.includes('panel.review.overShared') && notes.includes('panel.review.quotePending'), notes)
})

test('多个包组限价相同，再放进正式招标文件：同一个数照样留待定，另一个数就都列出、不比', async () => {
  for (const [pid, cap, limit, notice] of [
    ['934', '20万元', 200000, '最高限价：20万元。'], ['935', '30万元', 0, '最高限价：20万元。'],
    // 公告只写了预算，招标文件才写限价；公告说另有风险代理的，仍不比
    ['939', '20万元', 200000, '预算金额：30万元。'], ['940', '20万元', 0, '预算金额：30万元。本项目采用固定费用加风险代理。']
  ]) {
    const { env, panels } = await draftWith(pid, '本项目分为6个包组。' + notice, { total: '¥370,800.00', pending: true })
    env.generateExtra = { quote: { total: '¥370,800.00', pending: !!limit } }
    const proj = env.ensureProject(pid)
    proj.files.push({ id: '960', path: '招标文件.pdf', name: '招标文件.pdf', size: 99, updatedAt: '2026-12-30T10:00:00' })
    proj.fileContents['招标文件.pdf'] = FULL_TEXT + '最高限价：' + cap + '。投标文件应当于2027年1月20日前递交，逾期不予受理。'
    const p = panels[1]
    await p.emitEvent('files.changed', {})
    await p.waitFor(() => env.calls.generate.length > 1)
    await p.flush(80)
    assert.equal(env.calls.generate[1].params.quoteLimit || 0, limit)
    assert.equal(p.text().includes('请核对是单个包组的限价还是总价'), !!limit, p.text())
    assert.equal(p.text().includes('认不准'), !limit, p.text())
  }
})

test('没有正文的那条：付过一次，那一行马上不再写价格，改写公告没有正文', async () => {
  const env = emptyNoticeEnv('936', { fullText: '', sourceUrl: '' })
  const p = env.mountPanel({ projectId: '936', accountKey: 'u1' })
  await p.flush(120)
  p.dom.tabs[0].click()
  await p.flush(50)
  p.submitSearch()
  await p.flush(80)
  const p2 = env.mountPanel({ projectId: '936', accountKey: 'u1' })
  await p2.flush(80)
  p2.dom.tabs[0].click()
  await p2.flush(50)
  for (const panel of [p, p2]) {
    assert.ok(panel.button('继续准备'), panel.text())
    assert.ok(!panel.text().includes('读取正文 ¥0.36'), panel.text())
    // 页面上方的提示里也有这几个字，只认那一行自己的标签
    assert.ok(panel.dom.findAll(panel.dom.byId.get('view'), (n) => n.tagName === 'SPAN' && n.textContent === '公告没有正文').length, panel.text())
  }
  p.button('继续准备').click()
  await p.flush(80)
  assert.equal(env.calls.detail.length, 1)
})

test('甲项目留下的稿子记录，不带进没出过稿的乙项目；同一个项目的照旧保留', async () => {
  for (const [from, kept] of [['937', false], ['938', true]]) {
    const env = createSharedBackendEnv()
    env.ensureProject('937')
    env.ensureProject('938')
    const store = env.getStore('u1')
    store['acct:u1:pendingAutoBid'] = {
      version: 1, accountKey: 'u1', projectId: from, status: 'failed', createdAt: Date.now(),
      lead: { leadId: from === '938' ? LEAD.leadId : 'lead-other', title: '公告' },
      generatedDraft: { path: '投标材料/旧稿.docx', fileId: '999' }, autoDraft: { path: '投标材料/旧稿.docx', fileId: '999' }
    }
    store['acct:u1:bidLeadProjects'] = { [LEAD.leadId]: { projectId: '938', title: LEAD.title, sourceUrl: '', createdAt: '2026-12-30' } }
    env.detailByLead.set(LEAD.leadId, Object.assign({}, LEAD, { fullText: FULL_TEXT }))
    env.searchLeads = [LEAD]
    env.aiHandler = () => Promise.reject(new Error('ai down'))
    const p = env.mountPanel({ projectId: '938', accountKey: 'u1' })
    await p.flush(80)
    p.dom.tabs[0].click()
    await p.flush(50)
    p.submitSearch()
    await p.flush(60)
    p.button(kept ? '重试准备' : '继续准备').click()
    await p.waitFor(() => store['acct:u1:pendingAutoBid'].lastError === 'ai down' || store['acct:u1:pendingAutoBid'].pitchCode, 8000)
    await p.flush(60)
    const rec = store['acct:u1:pendingAutoBid']
    assert.equal(rec.projectId, '938')
    assert.equal(rec.status, 'failed')
    assert.equal(env.calls.generate.length, 0)
    assert.equal(!!rec.generatedDraft, kept, JSON.stringify(rec))
    assert.equal(!!rec.autoDraft, kept, JSON.stringify(rec))
  }
})

test('报价含计时收费：公告限价清楚也不比，不改报价', async () => {
  const env = pendingEnv('925', { lead: Object.assign({}, LEAD, { budget: '', budgetUnit: '' }) })
  env.detailByLead.set(LEAD.leadId, Object.assign({}, LEAD, { budget: '', budgetUnit: '', fullText: FULL_TEXT + '最高限价：20万元。' }))
  env.generateExtra = { quote: { total: '¥370,800.00' } }
  const p = env.mountPanel({ projectId: '925', accountKey: 'u1' })
  await p.waitFor(() => env.calls.generate.length)
  await p.flush(80)
  assert.ok(!env.calls.generate[0].params.quoteLimit)
  assert.ok(p.text().includes('最高限价：20万元') && p.text().includes('请您自己核对') && !p.text().includes('废标'), p.text())
})

test('公告先写了限价，正式招标文件又写另一个：两个数都列出，不比', async () => {
  const { env, panels } = await draftWith('926', '最高限价：20万元。', { total: '¥370,800.00', pending: true })
  env.generateExtra = { quote: { total: '¥370,800.00' } }
  const proj = env.ensureProject('926')
  proj.files.push({ id: '960', path: '招标文件.pdf', name: '招标文件.pdf', size: 99, updatedAt: '2026-12-30T10:00:00' })
  proj.fileContents['招标文件.pdf'] = FULL_TEXT + '最高限价：30万元。投标文件应当于2027年1月20日前递交，逾期不予受理。'
  const p = panels[1]
  await p.emitEvent('files.changed', {})
  await p.waitFor(() => env.calls.generate.length > 1)
  await p.flush(80)
  assert.ok(!env.calls.generate[1].params.quoteLimit)
  assert.ok(p.text().includes('最高限价：20万元') && p.text().includes('最高限价：30万元') && p.text().includes('认不准'), p.text())
})

test('公告正文很短：照样写初稿，面板提醒，重开后还在', async () => {
  const env = pendingEnv('927')
  env.detailByLead.set(LEAD.leadId, Object.assign({}, LEAD, { fullText: '选聘法律顾问一名，请有意向的律所本周五前送交书面材料。' }))
  const p = env.mountPanel({ projectId: '927', accountKey: 'u1' })
  await p.waitFor(() => env.calls.generate.length)
  await p.flush(80)
  const p2 = env.mountPanel({ projectId: '927', accountKey: 'u1' })
  await p2.flush(80)
  for (const panel of [p, p2]) assert.ok(panel.text().includes('这条公告正文很短'), panel.text())
})

test('接续任务没带价格：说明是还没读正文，不说价格变了', async () => {
  const env = pendingEnv('916', { priceShown: undefined })
  const p = env.mountPanel({ projectId: '916', accountKey: 'u1' })
  await p.flush(80)
  assert.ok(!p.text().includes('价格已更新'), p.text())
  assert.ok(p.text().includes('还没有读取公告正文'), p.text())
})

test('搜索失败后再搜成功：红字提示消失', async () => {
  const env = createSharedBackendEnv()
  env.searchHandler = () => Promise.reject(Object.assign(new Error('x'), { code: 'UPSTREAM_FAILED' }))
  const p = await searched(env)
  assert.ok(p.dom.byId.get('notice').textContent)
  env.searchHandler = null
  env.searchLeads = [LEAD]
  p.submitSearch()
  await p.flush(60)
  assert.ok(p.text().includes(LEAD.title))
  assert.equal(p.dom.byId.get('notice').textContent, '')
})

test('按下按钮先把焦点还给主窗口：刚点过页签也能一次建成项目', async () => {
  const env = createSharedBackendEnv()
  const p = env.mountPanel({ accountKey: 'u1' })
  await p.flush(20)
  let focused = 0
  p.window.parent = { focus: () => { focused++ } }
  const down = (inButton) => p.dom.document.emit('pointerdown', { target: { closest: (sel) => (inButton && sel === 'button' ? {} : null) } })
  down(false)
  assert.equal(focused, 0)
  down(true)
  assert.equal(focused, 1)
})

test('正文是「信息来源＋网址」：把正文里的网址当原公告链接给律师', async () => {
  const env = emptyNoticeEnv('915', { fullText: '信息来源：' + NOTICE_URL + '\n某采购平台', sourceUrl: '' })
  const p = env.mountPanel({ projectId: '915', accountKey: 'u1' })
  await p.flush(120)
  assert.ok(p.button('打开原公告'), p.text())
  // 同一句话只说一遍
  assert.equal(p.text().split('企查查没有给出这条公告的正文').length + p.dom.byId.get('notice').textContent.split('企查查没有给出这条公告的正文').length, 3)
})

test('稿子里报价写成待定时，结果卡片不再写合计金额', async () => {
  const { panels } = await draftWith('925', '最高限价（元）：200000', { total: '¥370,800.00', upper: '叁拾柒万零捌佰元整', pending: true })
  assert.ok(!panels[0].text().includes('叁拾柒万零捌佰元整'), panels[0].text())
})

test('切进新项目后没做成：上次搜到的列表还在，不用再付费搜', async () => {
  const env = emptyNoticeEnv('926', { fullText: '', sourceUrl: '' })
  env.ensureProject('927')
  await searched(env, { projectId: '927' })
  assert.equal(env.calls.search.length, 1)
  const p = env.mountPanel({ projectId: '926', accountKey: 'u1' })
  p.dom.tabs.find((n) => n.dataset.tab === 'leads').click()
  await p.flush(200)
  assert.ok(p.text().includes('企查查没有给出这条公告的正文'), p.text())
  assert.ok(p.text().includes(LEAD.buyer), p.text())
  assert.equal(env.calls.search.length, 1)
})
