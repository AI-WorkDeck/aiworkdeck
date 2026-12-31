// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'

const require = createRequire(import.meta.url)
const core = require('../web/pitch-core.js')
const rc = require('../web/review-core.js')
const leadsCore = require('../web/leads-core.js')
const autoBid = require('../web/auto-bid.js')
const lib = JSON.parse(readFileSync(new URL('./fixtures/library-qiheng.json', import.meta.url), 'utf8'))

test('MF7: inferSearchProfile uses controlled taxonomy only and strips synthetic client/matter names from free-text fields and profile cache', () => {
  const profile = leadsCore.inferSearchProfile(lib, null, null, 'zh-CN')
  assert.ok(profile.inferredFromLibrary)
  assert.equal(profile.keywordsSource, 'auto')
  assert.deepEqual(profile.infoTypes, ['招标公告'])
  const joined = profile.keywords.join(' ')
  for (const c of lib.credentials) {
    assert.ok(!joined.includes(c.client), 'must never leak real client name: ' + c.client)
  }

  // Synthetic free-text metadata contaminated with client & matter names inside area/tags/lawyer areas/services
  const syntheticLib = {
    firm: { name: '合成所', intro: '' },
    credentials: [
      {
        id: 'c1',
        title: '星辰合成制药集团2026年重组专项案',
        client: '星辰合成制药集团有限公司',
        clientAlias: '某大型医药企业',
        area: '星辰合成制药并购重组与医药健康',
        tags: ['星辰合成制药', '宏远合成案', '合规管理', '神秘客户XYZ']
      }
    ],
    lawyers: [{ id: 'l1', name: '张合成', areas: ['星辰合成制药专属顾问', '建设工程'] }],
    qualifications: [],
    services: [{ id: 's1', title: '星辰合成服务', area: '神秘客户XYZ诉讼仲裁' }],
    quotes: []
  }
  const overview = {
    allIntakes: [
      { id: 1, clientName: '天际合成能源有限公司', title: '天际合成能源IPO案', practiceAreaLabel: '天际合成能源资本市场' }
    ]
  }
  const cachedProfile = leadsCore.buildSanitizedLibraryProfile(syntheticLib, overview, 'zh-CN')
  const inferred = leadsCore.inferSearchProfile(syntheticLib, overview, null, 'zh-CN')
  const serialized = JSON.stringify({ cachedProfile, inferred })
  for (const forbidden of ['星辰合成', '宏远合成', '神秘客户XYZ', '天际合成', '张合成']) {
    assert.ok(!serialized.includes(forbidden), 'synthetic client/matter token leaked: ' + forbidden)
  }
  // Controlled taxonomy terms ARE preserved cleanly
  assert.ok(cachedProfile.inferredAreas.includes('并购重组') || cachedProfile.inferredAreas.includes('合规管理'))
  assert.ok(inferred.keywords.includes('法律顾问'))

  // Explicit user manual keywords are distinguished from auto-inferred ones
  const saved = leadsCore.inferSearchProfile(lib, null, {
    keywords: ['国企合规', '常年法律顾问'],
    keywordsSource: 'manual',
    regions: ['北京', '上海'],
    budgetMin: 200000,
    budgetMax: 1000000
  }, 'zh-CN')
  assert.equal(saved.keywordsSource, 'manual')
  assert.deepEqual(saved.keywords, ['国企合规', '常年法律顾问'])
  assert.deepEqual(saved.regions, ['北京', '上海'])
  assert.equal(saved.budgetMin, 200000)
  assert.equal(saved.budgetMax, 1000000)
})

test('MF8: project names, default buyer, notice filename and announcement labels use 20-locale dictionary across zh-CN, zh-TW, ja-JP, and de-DE', () => {
  const lead = {
    leadId: 'T-888',
    title: 'Sample Legal Services Tender',
    buyer: 'Metro Transit Authority',
    agency: 'Public Procurement Agency',
    region: 'District A',
    industry: 'Legal',
    budget: '500000',
    announcementType: 'RFP',
    publishDate: '2026-12-20',
    deadline: '2027-01-20',
    sourceUrl: 'https://tenders.example.org/888',
    fullText: 'Official tender announcement text.'
  }

  // zh-CN
  assert.ok(leadsCore.buildProjectName(lead, 'zh-CN').startsWith('投标-'))
  assert.equal(leadsCore.defaultBuyer('zh-CN'), '招标人')
  assert.equal(leadsCore.noticeFilename('zh-CN'), '01-招标公告.md')
  assert.ok(leadsCore.formatAnnouncementMarkdown(lead, 'zh-CN').includes('## 公告正文'))

  // zh-TW (must use Traditional Chinese tokens, not Simplified zh-CN)
  assert.ok(leadsCore.buildProjectName(lead, 'zh-TW').startsWith('投標-'))
  assert.equal(leadsCore.defaultBuyer('zh-TW'), '招標人')
  assert.equal(leadsCore.noticeFilename('zh-TW'), '01-招標公告.md')
  const twMd = leadsCore.formatAnnouncementMarkdown(lead, 'zh-TW')
  assert.ok(twMd.includes('**標訊編號**：T-888'))
  assert.ok(twMd.includes('**代理機構**：Public Procurement Agency'))
  assert.ok(!twMd.includes('标讯编号'))

  // ja-JP (non-Chinese, non-English)
  assert.ok(leadsCore.buildProjectName(lead, 'ja-JP').startsWith('入札-'))
  assert.equal(leadsCore.defaultBuyer('ja-JP'), '発注機関')
  assert.equal(leadsCore.noticeFilename('ja-JP'), '01-入札公告.md')
  const jaMd = leadsCore.formatAnnouncementMarkdown(lead, 'ja-JP')
  assert.ok(jaMd.includes('**案件ID**：T-888'))
  assert.ok(jaMd.includes('## 公告本文'))
  assert.ok(!jaMd.includes('标讯编号') && !jaMd.includes('Announcement Body'))

  // de-DE (non-Chinese, non-English)
  assert.ok(leadsCore.buildProjectName(lead, 'de-DE').startsWith('Angebot - '))
  assert.equal(leadsCore.defaultBuyer('de-DE'), 'Auftraggeber')
  assert.equal(leadsCore.noticeFilename('de-DE'), '01-ausschreibung.md')
  const deMd = leadsCore.formatAnnouncementMarkdown(lead, 'de-DE')
  assert.ok(deMd.includes('**Ausschreibungs-ID**: T-888'))
  assert.ok(deMd.includes('## Bekanntmachungstext'))
  assert.ok(!deMd.includes('招标人') && !deMd.includes('Announcement Body'))
})

test('rankLeads favours matching legal leads with clear budget and upcoming deadline, and sorts expired leads last', () => {
  const now = Date.parse('2026-11-12T00:00:00Z')
  const leads = [
    {
      leadId: 'expired-match',
      title: '某国有企业常年法律顾问服务采购项目招标公告',
      buyer: '某国有投资集团',
      budget: '100万元',
      deadline: '2026-11-01',
      industry: '法律服务'
    },
    {
      leadId: 'generic-open',
      title: '办公楼物业保洁采购招标公告',
      buyer: '某机关服务中心',
      budget: '5万元',
      deadline: '2026-12-20',
      industry: '物业管理'
    },
    {
      leadId: 'strong-open',
      title: '某国有企业常年法律顾问及合规体系建设采购招标公告',
      buyer: '某省属国有资本运营公司',
      budget: '80万元',
      deadline: '2026-11-20',
      industry: '法律服务',
      summary: '聘请律师事务所提供常年法律顾问、国企合规与建设工程争议解决服务。'
    }
  ]

  const ranked = leadsCore.rankLeads(leads, lib, now)
  assert.equal(ranked[0].lead.leadId, 'strong-open')
  assert.equal(ranked[0].matchLevel, 'high')
  assert.equal(ranked[0].expired, false)
  assert.ok(ranked[0].score > ranked[1].score)
  assert.equal(ranked[1].lead.leadId, 'generic-open')
  assert.equal(ranked[2].lead.leadId, 'expired-match')
  assert.equal(ranked[2].expired, true)
  assert.equal(ranked[2].matchLevel, 'low')
})

test('MF4: createLeadCache keys on bidStatuses, smartSort, industries, procurementMethods/Types, provider and connectionRevision', () => {
  const cache = leadsCore.createLeadCache(15 * 60 * 1000)
  const t0 = 1_700_000_000_000
  const conn1 = { provider: 'platform-gateway:qichacha', connectionRevision: 'rev-1' }
  const conn2 = { provider: 'platform-gateway:qichacha', connectionRevision: 'rev-2' }

  const baseQ = {
    keywords: ['法律顾问'],
    regions: ['北京'],
    infoTypes: ['招标公告'],
    bidStatuses: ['招标', '招标变更', '澄清答疑'],
    industries: ['服务采购'],
    procurementMethods: ['公开招标'],
    procurementTypes: ['服务'],
    smartSort: true
  }
  cache.set(baseQ, { leads: [{ leadId: 'BASE' }], total: 1 }, t0, conn1)

  // Identical query + connection hits
  assert.equal(cache.get(baseQ, t0 + 60_000, conn1).leads[0].leadId, 'BASE')

  // Every effective filter & connection identity variation MUST miss
  assert.equal(cache.get({ ...baseQ, industries: ['工程建设'] }, t0 + 60_000, conn1), null)
  assert.equal(cache.get({ ...baseQ, procurementMethods: ['竞争性磋商'] }, t0 + 60_000, conn1), null)
  assert.equal(cache.get({ ...baseQ, procurementTypes: ['工程'] }, t0 + 60_000, conn1), null)
  assert.equal(cache.get({ ...baseQ, bidStatuses: ['中标'] }, t0 + 60_000, conn1), null)
  assert.equal(cache.get({ ...baseQ, smartSort: false }, t0 + 60_000, conn1), null)
  assert.equal(cache.get(baseQ, t0 + 60_000, conn2), null)
  assert.equal(cache.get(baseQ, t0 + 60_000, { provider: 'platform-gateway:other', connectionRevision: 'rev-1' }), null)

  // Expired after TTL misses
  assert.equal(cache.get(baseQ, t0 + 16 * 60 * 1000, conn1), null)
})

test('Phase 0B live schema alignment: normalizeQueryForMainlandSearch strips hyphens from regions, drops cursor/limit, and inferSearchProfile defaults to active bidStatuses', () => {
  const normalized = leadsCore.normalizeQueryForMainlandSearch({
    keywords: ['法律顧問', '合規管理'],
    regions: ['广东省-广州市-番禺区', '廣東省'],
    infoTypes: ['招標公告'],
    cursor: 'p2',
    limit: 50
  })
  assert.deepEqual(normalized.keywords, ['法律顾问', '合规管理'])
  assert.deepEqual(normalized.regions, ['广东省广州市番禺区', '广东省'])
  assert.deepEqual(normalized.infoTypes, ['招标公告'])
  assert.equal(normalized.cursor, undefined)
  assert.equal(normalized.limit, undefined)

  const activeDefault = leadsCore.inferSearchProfile(lib, null, null, 'zh-CN')
  assert.equal(activeDefault.includeForecast, false)
  assert.deepEqual(activeDefault.bidStatuses, ['招标', '招标变更', '澄清答疑'])
  assert.equal(activeDefault.smartSort, true)

  const withForecast = leadsCore.inferSearchProfile(lib, null, { includeForecast: true }, 'zh-CN')
  assert.equal(withForecast.includeForecast, true)
  assert.deepEqual(withForecast.bidStatuses, [])
})

test('Gateway Pivot l10n hygiene: all 20 locales have matching keys and zero MCP/Token/Gateway/409 jargon in panel.leads.*', () => {
  const l10nDir = new URL('../l10n/', import.meta.url)
  const locales = [
    'ar-SA', 'de-DE', 'el-GR', 'en-US', 'es-ES', 'fr-FR', 'hi-IN', 'id-ID', 'it-IT', 'ja-JP',
    'ko-KR', 'ms-MY', 'nl-NL', 'pt-BR', 'ru-RU', 'th-TH', 'tr-TR', 'vi-VN', 'zh-CN', 'zh-TW'
  ]
  const baseKeys = Object.keys(JSON.parse(readFileSync(new URL('zh-CN.json', l10nDir), 'utf8'))).sort()
  for (const loc of locales) {
    const dict = JSON.parse(readFileSync(new URL(loc + '.json', l10nDir), 'utf8'))
    assert.deepEqual(Object.keys(dict).sort(), baseKeys, 'locale key mismatch: ' + loc)
    assert.equal(dict['panel.leads.unconfigured'], undefined, 'removed BYO-MCP key must not exist: ' + loc)
    assert.equal(dict['panel.leads.openMcpSettings'], undefined, 'removed BYO-MCP key must not exist: ' + loc)
    for (const [k, v] of Object.entries(dict)) {
      if (k.startsWith('panel.leads.')) {
        assert.ok(!/\b(MCP|Token|Gateway|409)\b/i.test(String(v)), `forbidden jargon in ${loc} ${k}: ${v}`)
      }
    }
  }
})

test('sanitizeHttpsUrl rejects non-HTTPS, script, file, and credentialed URLs, and announcement markdown strips unsafe URLs', () => {
  assert.equal(leadsCore.sanitizeHttpsUrl('https://www.ccgp.gov.cn/cggg/123.htm'), 'https://www.ccgp.gov.cn/cggg/123.htm')
  for (const bad of [
    'http://www.ccgp.gov.cn/cggg/123.htm',
    'javascript:alert(1)',
    'file:///etc/passwd',
    'data:text/html,<script>alert(1)</script>',
    'https://user:pass@example.com/tender',
    'ftp://example.com/a.pdf',
    ''
  ]) {
    assert.equal(leadsCore.sanitizeHttpsUrl(bad), '', 'must reject: ' + bad)
  }

  const md = leadsCore.formatAnnouncementMarkdown({
    leadId: 'T-001',
    title: '常年法律顾问招标公告',
    buyer: '青川城投集团',
    sourceUrl: 'javascript:alert(1)',
    attachments: [
      { name: '招标文件.pdf', url: 'https://gov.example.cn/rfp.pdf' },
      { name: '恶意附件', url: 'http://insecure.example.cn/bad.pdf' }
    ],
    fullText: '正文内容'
  }, 'zh-CN')
  const mdLinks = Array.from(md.matchAll(/\]\(([^)]+)\)/g), (m) => m[1])
  assert.deepEqual(mdLinks, ['https://gov.example.cn/rfp.pdf'])
  assert.equal(md.includes('恶意附件'), false)
  assert.equal(md.includes('javascript:'), false)
})

function createMockHost({
  libraryData = lib,
  files = [{ id: '1', path: '01-招标公告.md', size: 200 }, { id: '2', path: '投标模板/所内标准模板.docx', size: 1024 }],
  detailResult = null,
  detailError = null,
  sharedEntries = [],
  initialMatrix = null,
  aiExtractItems = [
    { kind: 'qualification', text: '依法设立的律师事务所，执业满10年', quote: '依法设立的律师事务所，执业满10年。' },
    { kind: 'scoring', text: '近三年国有企业常年法律顾问类似业绩', score: '10分', quote: '近三年国有企业常年法律顾问类似业绩每项2分，最高10分。' }
  ],
  aiMatchResults = [
    { id: 'r1', status: 'met', evidence: ['q1'], note: '已具备执业满10年资质' },
    { id: 'r2', status: 'met', evidence: ['c1', 'c2'], note: '提供近三年国企法律顾问业绩' }
  ],
  fileContents = {},
  storageLimitBytes = 64 * 1024
} = {}) {
  const storageObj = {}
  const projectsByRequestId = new Map()
  let nextProjectId = 100
  let persistedMatrix = initialMatrix ? JSON.parse(JSON.stringify(initialMatrix)) : null
  let nextFileId = 50
  const fileList = files.slice()
  const calls = {
    projectsCreate: [],
    openWorkspace: [],
    detail: [],
    tools: [],
    openFile: [],
    recordUse: [],
    ai: []
  }

  const host = {
    storage: {
      async get(k) { return Object.prototype.hasOwnProperty.call(storageObj, k) ? storageObj[k] : null },
      async set(k, v) {
        const next = Object.assign({}, storageObj, { [k]: v })
        const serialized = JSON.stringify(next)
        if (serialized.length > storageLimitBytes) {
          throw Object.assign(new Error('quota_exceeded'), { code: 'quota_exceeded' })
        }
        storageObj[k] = v
      }
    },
    async call(method, params) {
      if (method === 'projects.create') {
        calls.projectsCreate.push(params)
        const reqId = params.clientRequestId
        if (reqId && projectsByRequestId.has(reqId)) {
          const existing = projectsByRequestId.get(reqId)
          return { projectId: existing.projectId, name: existing.name, created: false }
        }
        const created = { projectId: String(++nextProjectId), name: params.name, created: true }
        if (reqId) projectsByRequestId.set(reqId, created)
        return created
      }
      if (method === 'ui.openWorkspace') {
        calls.openWorkspace.push(params)
        return { ok: true }
      }
      if (method === 'ui.openFile') {
        calls.openFile.push(params.path)
        return { ok: true }
      }
      throw new Error('unexpected host.call: ' + method)
    },
    services: {
      async request(service, action, params) {
        if (service === 'bidLeads' && action === 'detail') {
          calls.detail.push(params)
          if (detailError) throw detailError
          return detailResult
        }
        throw new Error('unexpected service: ' + service + '.' + action)
      }
    },
    lawfirm: {
      async request(action, params) {
        if (action === 'pitch.context') return { firmId: 1 }
        if (action === 'pitch.search') return { entries: sharedEntries }
        if (action === 'pitch.recordUse') { calls.recordUse.push(params); return { ok: true } }
        return null
      }
    },
    files: {
      async list() { return fileList.slice() },
      async read(path) { return { path, content: fileContents[path] || '' } }
    },
    ui: {
      async openFile(path) { calls.openFile.push(path); return { ok: true } }
    },
    ai: {
      async request(prompt, opts) {
        calls.ai.push({ prompt, opts })
        if (opts && opts.system && opts.system.includes('<requirements>')) {
          return JSON.stringify({ results: aiMatchResults })
        }
        return JSON.stringify({ tenderer: '青川城投集团', project: '常年法律顾问服务', items: aiExtractItems })
      }
    },
    tools: {
      async invoke(toolName, args) {
        assert.equal(toolName, 'pitch_materials_action')
        const params = JSON.parse(args.json)
        calls.tools.push({ action: args.action, params })
        if (args.action === 'notice.archive') {
          fileContents[params.filename] = params.content
          return JSON.stringify({ success: true, data: { path: params.filename, reused: false, bytes: params.content.length } })
        }
        if (args.action === 'library.get') {
          return JSON.stringify({ success: true, data: { library: libraryData } })
        }
        if (args.action === 'matrix.get') {
          return JSON.stringify({ success: true, data: { matrix: persistedMatrix } })
        }
        if (args.action === 'matrix.save') {
          persistedMatrix = JSON.parse(JSON.stringify(params.matrix))
          return JSON.stringify({ success: true, data: { saved: true } })
        }
        if (args.action === 'generate') {
          const credList = (libraryData.credentials || []).concat(params.externalCredentials || [])
          const missingAliases = (params.credentialIds || [])
            .map((id) => credList.find((c) => c.id === id))
            .filter((c) => c && !c.clientAlias)
            .map((c) => c.title)
          const genPath = '投标材料/青川城投集团-常年法律顾问服务-投标文件.docx'
          const fileId = String(++nextFileId)
          fileList.push({ id: fileId, path: genPath, name: '青川城投集团-常年法律顾问服务-投标文件.docx', size: 12345, updatedAt: '2026-12-27T19:00:00' })
          fileContents[genPath] = 'GENERATED DRAFT TEXT'
          return JSON.stringify({
            success: true,
            data: {
              path: genPath,
              fileId,
              size: 12345,
              leaks: [],
              missingAliases,
              warnings: [],
              quote: { total: '¥300,000.00' }
            }
          })
        }
        throw new Error('unexpected tool action: ' + args.action)
      }
    }
  }
  return { host, calls, storageObj, getMatrix: () => persistedMatrix, setMatrix: (m) => { persistedMatrix = JSON.parse(JSON.stringify(m)) } }
}

test('autoPrepareBid executes end-to-end with zero blocking popups, idempotent project creation, fallback alias surfacing, and remembered prefs', async () => {
  const libWithMissingAlias = JSON.parse(JSON.stringify(lib))
  libWithMissingAlias.credentials[0].clientAlias = ''

  const detail = {
    leadId: 'QCC-9001',
    title: '青川城投集团2026年度常年法律顾问采购项目',
    buyer: '青川城投集团',
    region: '四川省',
    budget: '50万元',
    deadline: '2026-12-01',
    sourceUrl: 'https://www.ccgp.gov.cn/tender/9001',
    fullText: '第三章 投标人资格要求\n1. 依法设立的律师事务所，执业满10年。\n评分标准：近三年国有企业常年法律顾问类似业绩每项2分，最高10分。'
  }
  const shared = [
    { id: 'u9', kind: 'credential', owner: '陈律师', payload: { title: '城投平台常年法律顾问', clientAlias: '某市属城投集团', area: '国企合规', year: '2025' } }
  ]
  const { host, calls, storageObj } = createMockHost({
    libraryData: libWithMissingAlias,
    detailResult: detail,
    sharedEntries: shared
  })

  const lead = {
    leadId: 'QCC-9001',
    title: '青川城投集团2026年度常年法律顾问采购项目',
    buyer: '青川城投集团',
    budget: '50万元',
    sourceUrl: 'https://www.ccgp.gov.cn/tender/9001'
  }
  const stages = []
  const res = await autoBid.autoPrepareBid({
    lead,
    host,
    core,
    rc,
    leadsCore,
    prefs: { wordTemplate: '投标模板/所内标准模板.docx', quoteId: lib.quotes[0].id },
    locale: 'zh-CN',
    accountKey: 'u42',
    onProgress: (stage) => stages.push(stage)
  })

  assert.equal(res.projectId, '101')
  assert.equal(res.projectCreated, true)
  assert.equal(calls.projectsCreate[0].clientRequestId, 'bid-lead:QCC-9001')
  assert.deepEqual(calls.openWorkspace, [{ projectId: '101' }])
  assert.equal(storageObj['acct:u42:bidLeadProjects']['QCC-9001'].projectId, '101')
  assert.equal(storageObj['acct:u42:pendingAutoBid'], null)

  assert.equal(res.noticePath, '01-招标公告.md')
  assert.equal(res.sourceUrl, 'https://www.ccgp.gov.cn/tender/9001')
  assert.equal(res.summary.met, 2)
  assert.ok(res.autoDraft && res.autoDraft.contentHash)

  const genCall = calls.tools.find((c) => c.action === 'generate')
  assert.ok(genCall)
  assert.equal(genCall.params.outward, true)
  assert.equal(genCall.params.template, '投标模板/所内标准模板.docx')
  assert.equal(genCall.params.quoteId, lib.quotes[0].id)
  assert.ok(res.generated.missingAliases.includes(libWithMissingAlias.credentials[0].title))
  assert.deepEqual(res.generated.leaks, [])
  assert.equal(res.opened, true)
  assert.ok(stages.includes('createProject') && stages.includes('archiveNotice') && stages.includes('generate'))
})

test('MF2: re-running autoPrepareBid on an existing prepared lead preserves lawyer-edited rows and formal-RFP requirements', async () => {
  const detail = {
    leadId: 'QCC-9001',
    title: '青川城投集团2026年度常年法律顾问采购项目',
    buyer: '青川城投集团',
    sourceUrl: 'https://www.ccgp.gov.cn/tender/9001',
    fullText: '第三章 投标人资格要求\n1. 依法设立的律师事务所，执业满10年。\n评分标准：近三年国有企业常年法律顾问类似业绩每项2分，最高10分。'
  }
  const { host, getMatrix, setMatrix } = createMockHost({ detailResult: detail })
  const lead = { leadId: 'QCC-9001', title: detail.title, buyer: detail.buyer, sourceUrl: detail.sourceUrl }

  // First preparation
  const first = await autoBid.autoPrepareBid({ lead, host, core, rc, leadsCore, locale: 'zh-CN', accountKey: 'u42' })
  assert.equal(first.matrix.items.length, 2)

  // Simulate lawyer editing row r1 AND having previously merged a formal RFP requirement r_rfp
  const edited = JSON.parse(JSON.stringify(getMatrix()))
  edited.tenderPath = '正式招标文件.pdf'
  edited.items[0].status = 'missing'
  edited.items[0].gap = '律师人工标注：需补分所设立满10年证明'
  edited.items[0].note = '律师自定义备注'
  edited.items[0].evidence = ['q1']
  edited.items[0].edited = true
  edited.items.push({
    id: 'r_rfp',
    kind: 'scoring',
    text: '正式招标文件新增：拟派合伙人须具备国企常年顾问业绩',
    score: '15',
    status: 'partial',
    evidence: ['l1'],
    gap: '待补充业绩合同复印件',
    note: '',
    edited: false
  })
  setMatrix(edited)

  // Re-run autoPrepareBid on the same lead -> MUST preserve edited row AND formal RFP item & formal tenderPath!
  const second = await autoBid.autoPrepareBid({ lead, host, core, rc, leadsCore, locale: 'zh-CN', accountKey: 'u42' })
  const r1 = second.matrix.items.find((it) => it.id === 'r1')
  assert.equal(r1.edited, true)
  assert.equal(r1.status, 'missing')
  assert.equal(r1.gap, '律师人工标注：需补分所设立满10年证明')
  assert.equal(r1.note, '律师自定义备注')
  const rRfp = second.matrix.items.find((it) => it.id === 'r_rfp')
  assert.ok(rRfp, 'formal RFP requirement must not be wiped on Continue')
  assert.equal(second.matrix.tenderPath, '正式招标文件.pdf')
})

const NOTICE = { leadId: 'QCC-9002', title: '某市属企业法律服务采购招标公告', buyer: '某市属企业', fullText: '依法设立的律师事务所，执业满10年。近三年国有企业常年法律顾问类似业绩每项2分，最高10分。' }
const prepare = (host, extra) => autoBid.autoPrepareBid(Object.assign({ lead: { leadId: 'QCC-9002', title: NOTICE.title, buyer: NOTICE.buyer, summary: NOTICE.fullText }, host, core, rc, leadsCore, locale: 'zh-CN', priceShown: '¥0.36/次' }, extra))

test('没有公告正文就不出稿，也不归档只有标题的公告', async () => {
  for (const opts of [{ detailError: new Error('network timeout') }, { detailResult: null }, { detailResult: Object.assign({}, NOTICE, { fullText: '' }) }]) {
    const { host, calls } = createMockHost(opts)
    await assert.rejects(prepare(host), (e) => e.pitchCode === 'detail_missing')
    assert.equal(calls.tools.length, 0)
    assert.equal(calls.openFile.length, 0)
  }
})

test('抽取或对照没有读懂回复：重问一次，仍不行就报哪一步没成，不出稿', async () => {
  for (const [bad, code, asks] of [['extract', 'extract_failed', 2], ['match', 'match_failed', 3]]) {
    const { host, calls } = createMockHost({ detailResult: NOTICE })
    const ask = host.ai.request
    host.ai.request = async (prompt, opts) => {
      const reply = await ask(prompt, opts)
      return opts.system.includes('<requirements>') === (bad === 'match') ? '抱歉，我无法完成' : reply
    }
    await assert.rejects(prepare(host), (e) => e.pitchCode === code)
    assert.equal(calls.ai.length, asks)
    assert.ok(!calls.tools.some((c) => c.action === 'generate'))
  }
})

test('中途停止不出稿', async () => {
  const { host, calls } = createMockHost({ detailResult: NOTICE })
  await assert.rejects(prepare(host, { isCancelled: () => calls.ai.length > 0 }), (e) => e.code === 'cancelled')
  assert.ok(!calls.tools.some((c) => c.action === 'generate'))
})

test('公告里没有资格或评分要求：照常出稿，对照表留待补', async () => {
  const { host, calls } = createMockHost({ detailResult: NOTICE, aiExtractItems: [] })
  const res = await prepare(host)
  assert.equal(res.matrix.items.length, 0)
  assert.equal(calls.tools.find((c) => c.action === 'generate').params.includeMatrix, true)
})

test('标题去掉「招标公告」等字样；金额与截止时间写法', () => {
  const c = leadsCore.cleanBidTitle
  assert.equal(c('某市属企业2027年常年法律顾问招标公告'), '某市属企业2027年常年法律顾问')
  assert.equal(c('某某集团法律服务采购项目竞争性磋商公告（第二次）'), '某某集团法律服务采购项目')
  assert.equal(c('法律服务比选公告'), '法律服务')
  assert.equal(c('招标公告'), '招标公告')
  assert.equal(c('Legal Services Tender Notice'), 'Legal Services')
  assert.equal(leadsCore.formatBudget({ budget: '500000', budgetUnit: '元' }, 'zh-CN'), '50万元')
  assert.equal(leadsCore.formatBudget({ budget: '1234567', budgetUnit: '元' }, 'zh-CN'), '123.4567万元')
  assert.equal(leadsCore.formatBudget({ budget: '500000', budgetUnit: '元' }, 'en-US'), 'CNY 500,000')
  assert.equal(leadsCore.formatBudget({ budget: '500000' }, 'zh-CN'), '500,000（金额单位以公告为准）')
  assert.equal(leadsCore.formatBudget({ budget: '80万元' }, 'zh-CN'), '80万元')
  assert.equal(leadsCore.formatDeadline('2027-01-20 09:30:00'), '2027-01-20 09:30')
  assert.equal(leadsCore.formatDeadline('2027-01-20'), '2027-01-20')
  assert.equal(leadsCore.buildPendingHandoffLead({ leadId: '1', budgetUnit: '元' }).budgetUnit, '元')
})

test('没有命中本所词条的标讯不标匹配程度', () => {
  const one = (l) => leadsCore.scoreLead({ title: '某企业常年法律顾问', budget: '100万元', deadline: '2027-01-05' }, l, Date.parse('2026-12-30'))
  assert.equal(one({}).matchLevel, 'low')
  assert.deepEqual(one({ inferredAreas: ['常年法律顾问'] }).matchedTerms, ['常年法律顾问'])
})

test('标了匹配程度的排在没标的前面；本所做过的角色也算依据', () => {
  const now = Date.parse('2026-12-30')
  const own = { credentials: [{ title: '某集团诉讼', area: '诉讼', role: '常年法律顾问' }] }
  const ranked = leadsCore.rankLeads([
    { leadId: 'plain', title: '债券发行专项法律服务招标公告', budget: '500万元', deadline: '2027-01-05' },
    { leadId: 'hit', title: '行政诉讼代理服务公告', budget: '', deadline: '' }
  ], { credentials: [{ title: '债券发行专项法律服务', area: '诉讼' }] }, now)
  assert.deepEqual(ranked.map((r) => r.lead.leadId), ['hit', 'plain'])
  assert.deepEqual(leadsCore.scoreLead({ title: '某公司2027年度常年法律顾问采购公告' }, own, now).matchedTerms, ['常年法律顾问'])
})

test('two-stage dropped RFP detection ignores generated folders and localized announcement markdown, preserves lawyer-edited rows verbatim, and never overwrites edited drafts', async () => {
  assert.equal(leadsCore.isCandidateRfpFile('投标材料/投标文件.docx'), false)
  assert.equal(leadsCore.isCandidateRfpFile('投标模板/标准模板.docx'), false)
  assert.equal(leadsCore.isCandidateRfpFile('01-招标公告.md'), false)
  assert.equal(leadsCore.isCandidateRfpFile('01-tender-notice.md'), false)
  assert.equal(leadsCore.isCandidateRfpFile('01-入札公告.md'), false)
  assert.equal(leadsCore.isCandidateRfpFile('正式招标文件.pdf'), true)
  assert.equal(leadsCore.isCandidateRfpFile('附件/招标文件-评分细则.docx'), true)

  const detected = leadsCore.detectNewTenderFiles(
    [
      { path: '01-招标公告.md' },
      { path: '投标材料/初稿.docx' },
      { path: '已知文件.pdf' },
      { path: '正式招标文件.pdf' }
    ],
    ['01-招标公告.md', '已知文件.pdf'],
    '01-招标公告.md'
  )
  assert.deepEqual(detected.map((f) => f.path), ['正式招标文件.pdf'])

  const existingMatrix = {
    version: 1,
    tenderPath: '01-招标公告.md',
    tenderer: '青川城投集团',
    project: '常年法律顾问服务',
    items: [
      {
        id: 'r1',
        kind: 'qualification',
        text: '依法设立的律师事务所，执业满10年',
        status: 'missing',
        evidence: [],
        gap: '律师手工批注：需补分所设立证明',
        note: '保留律师意见',
        edited: true
      },
      {
        id: 'r2',
        kind: 'scoring',
        text: '近三年国有企业常年法律顾问类似业绩',
        score: '10',
        status: 'met',
        evidence: ['c1'],
        edited: false
      }
    ]
  }

  const rfpText = '第三章 资格与评分\n1. 依法设立的律师事务所，执业满10年。\n2. 拟派主办律师须具15年以上执业经验，否则作废标处理。\n3. 评分标准：近三年国有企业常年法律顾问类似业绩每项2分，最高10分。'
  const { host, calls } = createMockHost({
    fileContents: { '正式招标文件.pdf': rfpText },
    aiExtractItems: [
      { kind: 'qualification', text: '依法设立的律师事务所，执业满10年', quote: '依法设立的律师事务所，执业满10年。' },
      { kind: 'qualification', text: '拟派主办律师须具15年以上执业经验，否则作废标处理', quote: '拟派主办律师须具15年以上执业经验，否则作废标处理。' },
      { kind: 'scoring', text: '近三年国有企业常年法律顾问类似业绩', score: '10分', quote: '近三年国有企业常年法律顾问类似业绩每项2分，最高10分。' }
    ],
    aiMatchResults: [
      { id: 'r1', status: 'met', evidence: ['q1'], note: 'AI 试图覆盖' },
      { id: 'r3', status: 'partial', evidence: ['l1'], gap: '需核验主办律师执业年限' }
    ]
  })

  const resAuto = await autoBid.handleDroppedRfp({
    newFilePath: '正式招标文件.pdf',
    host,
    core,
    rc,
    leadsCore,
    library: lib,
    existingMatrix,
    locale: 'zh-CN',
    draftManuallyEdited: false
  })
  assert.equal(resAuto.addedCount, 1)
  assert.equal(resAuto.preservedEditedCount, 1)
  const r1 = resAuto.matrix.items.find((it) => it.id === 'r1')
  assert.equal(r1.status, 'missing')
  assert.equal(r1.gap, '律师手工批注：需补分所设立证明')
  assert.equal(r1.note, '保留律师意见')
  assert.equal(r1.edited, true)
  const r3 = resAuto.matrix.items.find((it) => it.id === 'r3')
  assert.ok(r3 && r3.isNew === true)
  assert.equal(r3.status, 'partial')
  assert.ok(resAuto.regenerated && resAuto.regenerated.path)
  assert.equal(resAuto.needsManualUpdateOffer, false)

  const genCountBefore = calls.tools.filter((c) => c.action === 'generate').length
  const resManual = await autoBid.handleDroppedRfp({
    newFilePath: '正式招标文件.pdf',
    host,
    core,
    rc,
    leadsCore,
    library: lib,
    existingMatrix,
    locale: 'zh-CN',
    draftManuallyEdited: true
  })
  assert.equal(calls.tools.filter((c) => c.action === 'generate').length, genCountBefore)
  assert.equal(resManual.regenerated, null)
  assert.equal(resManual.needsManualUpdateOffer, true)
})

test('manifest keeps pitch-materials id, global scope, project_create permission, and UI stays clean of decorative subtitle', () => {
  const manifest = JSON.parse(readFileSync(new URL('../manifest.json', import.meta.url), 'utf8'))
  assert.equal(manifest.id, 'pitch-materials')
  assert.equal(manifest.version, '0.3.1')
  assert.equal(manifest.contributes.views[0].scope, 'global')
  assert.ok(manifest.permissions.includes('project_create'))
  assert.ok(manifest.permissions.includes('network'))

  const html = readFileSync(new URL('../web/index.html', import.meta.url), 'utf8')
  assert.ok(!html.includes('panel.sub'), 'header subtitle must be removed per product-quality-bar')
})

test('UI-QA P1 (zh-TW): default and inferred keywords use Traditional Chinese with zero Simplified chars, and normalizeQueryForMainlandSearch maps to Simplified for QCC', () => {
  const simplifiedChars = /[顾规设国业产资诉劳税联标]/
  const defaultTw = leadsCore.inferSearchProfile(core.emptyLibrary(), null, null, 'zh-TW')
  assert.deepEqual(defaultTw.keywords, ['法律顧問', '法律服務'])
  assert.deepEqual(defaultTw.infoTypes, ['招標公告'])
  assert.ok(!simplifiedChars.test(defaultTw.keywords.join('') + defaultTw.infoTypes.join('')))

  const inferredTw = leadsCore.inferSearchProfile(lib, null, null, 'zh-TW')
  assert.ok(inferredTw.inferredFromLibrary)
  assert.ok(!simplifiedChars.test(inferredTw.keywords.join('')), 'zh-TW inferred keywords must not contain Simplified Chinese: ' + inferredTw.keywords.join(','))
  assert.ok(!simplifiedChars.test(inferredTw.infoTypes.join('')))

  const mainland = leadsCore.normalizeQueryForMainlandSearch({
    keywords: ['法律顧問', '合規管理', '建設工程', '國企合規'],
    infoTypes: ['招標公告'],
    regions: ['廣東省']
  })
  assert.deepEqual(mainland.keywords, ['法律顾问', '合规管理', '建设工程', '国企合规'])
  assert.deepEqual(mainland.infoTypes, ['招标公告'])
  assert.deepEqual(mainland.regions, ['广东省'])
})

test('UI-QA P0/P1/P2/Polish CSS contracts: dark-safe retry bar tokens, single-line narrow tabs, ltr date isolation, budget flex, no double top divider', () => {
  const css = readFileSync(new URL('../web/panel.css', import.meta.url), 'utf8')
  assert.ok(!css.includes('--awd-warning-bg'), 'must not use nonexistent --awd-warning-bg token')
  assert.ok(!css.includes('--awd-warning-border'), 'must not use nonexistent --awd-warning-border token')
  assert.match(css, /\.pm-retry-bar\s*\{[^}]*--awd-warning-soft[^}]*--awd-border[^}]*--awd-warning[^}]*--awd-warning-text/)
  assert.match(css, /\.pm-tabs\s*\{[^}]*overflow-x:\s*auto/)
  assert.match(css, /\.pm-tabs button[^{]*\{[^}]*white-space:\s*nowrap/)
  assert.match(css, /\.pm-leads-bar \.pm-budget\s*\{[^}]*flex:\s*1 1 120px/)
  assert.match(css, /\.pm-header\s*\{[^}]*border-bottom:\s*0/)
  assert.match(css, /\.pm-ltr\s*\{[^}]*direction:\s*ltr;[^}]*unicode-bidi:\s*isolate/)
  assert.match(css, /\.pm-check input\[type="checkbox"\]\s*\{[^}]*accent-color:\s*var\(--awd-accent/)
})

test('公告里的最高限价与预算：认单位，先看限价，几处不同就不比', () => {
  const c = (s) => { const hit = leadsCore.priceCeiling(s); return hit && [hit.amount, hit.kind, hit.unsure] }
  assert.deepEqual(c('预算金额（元）：200000 最高限价（元）：180000 采购需求：查看'), [180000, 'cap', false])
  assert.deepEqual(c('- **预算金额**：50万元'), [500000, 'budget', false])
  assert.deepEqual(c('采购预算：￥1,200,000.00'), [1200000, 'budget', false])
  assert.deepEqual(c('最高限价：人民币贰拾万元整（¥200000）'), [200000, 'cap', false])
  assert.deepEqual(c('预算（万元）：20'), [200000, 'budget', false])
  assert.deepEqual(c('2027年度采购预算：20万元'), [200000, 'budget', false])
  const two = leadsCore.priceCeiling('一包最高限价：10万元；二包最高限价：30万元')
  assert.deepEqual([two.amount, two.unsure, two.found], [0, true, ['一包最高限价：10万元', '二包最高限价：30万元']])
  assert.equal(c('投标保证金2万元'), null)
  assert.equal(c('不设最高限价。标书费500元'), null)
  assert.equal(c(''), null)
})

test('限价认不准就说认不准：按年、按小时、单价、多年、比例、没写单位、只有大写、单位前后不一', () => {
  for (const s of ['最高投标限价为人民币 35.5 万元/年', '年度预算20万元', '最高限价：每小时2000元', '单价最高限价：500元', '最高限价60万元（三年）',
    '最高限价60万元/3年', '最高限价：基准价的95%，投标保证金2万元', '预算金额：200000', '最高限价：人民币贰拾万元整', '最高限价（万元）：200000元',
    '最高限价为2027年1月起每年10万元', '预算金额：10万元-20万元']) {
    const hit = leadsCore.priceCeiling(s)
    assert.ok(hit && hit.unsure === true && !hit.amount, s + ' → ' + JSON.stringify(hit))
  }
  // 限价认不准时不退回去拿预算比，两个数都原样列出
  const both = leadsCore.priceCeiling('最高限价：10万元/年。预算金额：30万元')
  assert.deepEqual([both.amount, both.kind, both.unsure, both.found], [0, 'cap', true, ['最高限价：10万元/年', '预算金额：30万元']])
})

const zhText = JSON.parse(readFileSync(new URL('../l10n/zh-CN.json', import.meta.url), 'utf8'))
const say = (key, vars) => String(zhText[key] || key).replace(/\{(\w+)\}/g, (_, k) => (vars && vars[k] != null ? String(vars[k]) : ''))
const warn = (notice, total, extra) => {
  const c = leadsCore.priceCeiling(notice)
  return core.quoteWarnings(Object.assign({
    quoteTotal: total, ceiling: c.amount, ceilingKind: c.kind, ceilingUnsure: c.unsure, ceilingFound: c.found
  }, extra)).map(([k, v]) => say(k, v)).join('\n')
}

test('限价只在一个数、单位和口径都清楚时才比；其余一律列出原文，请律师自己核对', () => {
  for (const [notice, listed] of [
    ['本项目分两包：包1最高限价：20万元；包2最高限价：50万元。', ['包1最高限价：20万元', '包2最高限价：50万元']],
    ['最高限价：包1：20万元；包2：50万元。', ['20万元', '50万元']],
    ['最高限价：\n包1：20万元\n包2：50万元\n', ['20万元', '50万元']],
    ['各包最高限价如下，包1：20万元，包2：50万元。', ['20万元', '50万元']],
    ['最高限价：20万元；包2：50万元。', ['20万元', '50万元']],
    ['本项目分为3个标段，最高限价：20万元。', ['20万元']],
    ['最高限价：20万元。另文写明最高限价：30万元。', ['20万元', '30万元']],
    ['预算金额：20万元；最高限价：按收费标准下浮20%（费率报价）。', ['预算金额：20万元', '下浮20%']],
    ['预算金额：20万元；最高限价：详见附件。', ['预算金额：20万元', '详见附件']],
    ['最高限价单位万元：300000元。', ['300000元']],
    ['最高限价：30万元（30000元）。', ['30万元（30000元）']],
    ['最高限价：人民币贰拾万元整（¥300000）。', ['¥300000']],
    ['最高限价：单案不超过2万元。', ['单案不超过2万元']],
    ['最高限价：固定费用20万元+风险代理5%。', ['固定费用20万元+风险代理5%']],
    ['最高限价：20万元。本项目采用固定费用加风险代理。', ['20万元']],
    ['最高限价：20万元，按年计。', ['20万元']],
    ['最高限价：20万元、50万元。', ['20万元、50万元']],
    ['最高限价：20万美元。', ['20万美元']],
    ['最高限价：20万元（不含税）。', ['20万元（不含税）']],
    ['最高限价：20万元，其中专项服务5万元。', ['20万元']],
    ['最高限价（元/年）：200000', ['200000']],
    ['三年服务期最高限价：60万元', ['三年服务期最高限价：60万元']],
    ['最高限价：20万元;50万元', ['20万元;50万元']],
    ['最高限价：20万元\n50万元', ['20万元 50万元']],
    ['最高限价：20万元，超出部分按小时计费', ['超出部分按小时计费']],
    ['最高限价：200千元', ['200千元']],
    ['包 1 最高限价 20 万元；包 2 最高限价 50 万元', ['包 1 最高限价 20 万元', '包 2 最高限价 50 万元']]
  ]) {
    const c = leadsCore.priceCeiling(notice)
    assert.deepEqual([c.amount, c.unsure], [0, true], notice + JSON.stringify(c))
    const text = warn(notice, '¥600,000.00')
    listed.forEach((x) => assert.ok(text.includes(x), notice + ' → ' + text))
    assert.ok(text.includes('这几个价格认不准，请您自己核对'), text)
    assert.ok(!/废标|待定/.test(text), text)
  }
})

test('分了多个包组、最高限价都是同一个数：给出这个数去比，报价高过它就请律师核对口径', () => {
  // 盘山县那条真实公告的写法：各包组限价相同，后面还跟着“1+1+1”的服务期
  const real = '本项目分为6个包组。预算金额 ：20万元\n包组编号：006\n预算金额（元）：200000\n最高限价（元）：200000\n采购需求：查看\n合同履行期限：本项目采取“1+1+1”模式，一次性采购。'
  const flat = '本项目分为6个包组 包组编号：006 预算金额（元）：200000 最高限价（元）：200000 采购需求：查看 合同履行期限：本项目采取“1+1+1”模式，一次性采购'
  for (const notice of [real, flat, '本项目分为3个标段，最高限价：20万元。', '本项目分两包：包1最高限价：20万元；包2最高限价：20万元。']) {
    const c = leadsCore.priceCeiling(notice)
    assert.deepEqual([c.shared, c.amount, c.unsure], [200000, 0, true], notice + JSON.stringify(c))
    assert.equal(warn(notice, '¥370,800.00', { ceilingShared: c.shared }),
      '公告最高限价 ¥200,000.00，算出的报价 ¥370,800.00 高过它，请核对是单个包组的限价还是总价。')
    // 没高过、或报价含计时：照旧列出原文
    for (const extra of [{ quoteTotal: '¥200,000.00' }, { quoteLoose: true }]) {
      assert.ok(warn(notice, '¥370,800.00', Object.assign({ ceilingShared: c.shared }, extra)).includes('认不准'), notice)
    }
  }
})

test('全角逗号、全角数字、全角小数点：金额照样读全，不会把 200，000 读成 200', () => {
  for (const [price, yuan] of [
    ['（元）：200，000', 200000], ['（元）：２００，０００', 200000], ['（元）：200，000.00', 200000], ['（元）：２００，０００．００', 200000],
    ['：200，000元', 200000], ['：1，200，000元', 1200000], ['（万元）：20，000', 200000000], ['：２０．５万元', 205000],
    ['（元）：200000，2027年1月开标', 200000], ['（元）：200000，100分制评分', 200000]
  ]) {
    const one = leadsCore.priceCeiling('最高限价' + price + '。')
    assert.deepEqual([one.amount, one.unsure], [yuan, false], price + JSON.stringify(one))
    const many = leadsCore.priceCeiling('本项目分为3个包组。最高限价' + price + '。')
    assert.deepEqual([many.shared, many.amount], [yuan, 0], price + JSON.stringify(many))
  }
  // 逗号后面多了空格，分不清是不是同一个数：不给数，原文整段列出
  for (const price of ['200， 000', '200, 000']) {
    const c = leadsCore.priceCeiling('最高限价（元）：' + price + '。')
    assert.deepEqual([c.amount, c.same, c.unsure], [0, 0, true], price + JSON.stringify(c))
    assert.ok(c.found[0].includes('000'), c.found[0])
  }
})

test('逗号后面又跟着数字：要么读对，要么提示认不准，不会读成别的数，也不会没有提示', () => {
  const check = (price, right, sure) => {
    for (const lead of ['', '本项目分为3个包组。']) {
      const notice = `${lead}最高限价${price}。`
      const c = leadsCore.priceCeiling(notice)
      assert.ok(c, notice + ' → 没有提示')
      const read = c.amount || c.shared
      assert.ok(read === right || (read === 0 && c.unsure), notice + JSON.stringify(c))
      assert.ok(c.unsure ? warn(notice, '¥370,800.00').includes('认不准') : read === right, notice + JSON.stringify(c))
      if (sure !== undefined) assert.equal(read, sure ? right : 0, notice + JSON.stringify(c))
      // 认不准时把原来的写法整段列出来
      if (!read) assert.ok(c.found.join('').includes(price.replace(/^.*?：/, '')), notice + JSON.stringify(c))
    }
  }
  // 复核报告里的 9 个（多包组那个由上面的 lead 覆盖）
  check('（元）：200,000，180日历天', 200000, true)
  check('（万元）：20，180日历天', 200000)
  check('（万元）：20，365天服务期', 200000)
  check('（万元）：20，100分制评分', 200000)
  check('（元）：200，000，100分', 200000)
  check('（元）：200,000，180 天内完成', 200000, true)
  check('（元）：200,000，100 分制评分', 200000, true)
  check('（万元）：20，180 天内完成', 200000)
  // 小问题里的 5 个：都认不准
  for (const n of ['200 ，000', '200 ， 000', '20，0000', '2000，000', '200，00']) check('（元）：' + n, NaN, false)
  // 全角半角混写、半角逗号当分句用、位数不对
  for (const n of ['1，200,000元', '1,200，000', '200,000，000元', '200,000,180日历天', '200,000,180 天内完成', '200,000,100名律师', '200,000,180 平方米', '200000,100分制评分', '20,0000', '200,00']) check('（元）：' + n, NaN, false)
  check('（万元）：20,180日历天', NaN, false)
  check('（万元）：20,180 天内完成', NaN, false)
  // 平常的半角写法照旧读对
  for (const n of ['200,000', '200,000.00元', '200,000 采购需求：查看', '200,000 项目地点：某市', '200,000（大写：贰拾万元整）', '200,000, 180日历天', '200000， 2027年1月开标']) check('（元）：' + n, 200000, true)
})

test('“包组1”“第2包组”也认作包组：各包限价不同就都列出，相同就请律师核对口径', () => {
  for (const [a, b] of [['包组1', '包组2'], ['包组一', '包组二'], ['包组 1', '包组 2'], ['第1包组', '第2包组']]) {
    for (const second of ['：50万元', '最高限价：50万元']) {
      const notice = `${a}最高限价：20万元；${b}${second}。`
      const c = leadsCore.priceCeiling(notice)
      assert.deepEqual([c.amount, c.shared, c.unsure], [0, 0, true], notice + JSON.stringify(c))
      assert.ok(c.found.join('；').includes('50万元'), notice + JSON.stringify(c))
    }
    const same = leadsCore.priceCeiling(`${a}最高限价：20万元；${b}最高限价：20万元。`)
    assert.deepEqual([same.amount, same.shared], [0, 200000], a + JSON.stringify(same))
  }
})

test('分了多个包组，但限价不同、口径不清或只有预算：不给数，不替律师定', () => {
  for (const notice of [
    '本项目分两包：包1最高限价：20万元；包2最高限价：50万元。',
    '最高限价：20万元；包2：50万元。',
    '本项目分为3个标段，最高限价：20万元/年。',
    '本项目分为3个标段，最高限价：20万元。最高限价：详见附件。',
    '本项目分为3个标段，最高限价：20万元。本项目采用固定费用加风险代理。',
    '本项目分为3个标段，最高限价：20万元+风险代理5%。',
    '本项目分为3个标段，最高限价：20万元，其中专项服务5万元。',
    '本项目分为3个标段，预算金额：20万元。',
    '最高限价：20万元。本项目采取“1+1+1”模式。'
  ]) {
    const c = leadsCore.priceCeiling(notice)
    assert.ok(!c.shared, notice + JSON.stringify(c))
  }
})

test('同一个限价写了几遍、带大写、后面接别的内容，仍算一个', () => {
  for (const notice of ['最高限价：20万元。\n三、最高限价（元）：200000 采购需求：查看', '最高限价：20万元整（大写：贰拾万元整）。', '最高限价\n20万元\n', '最高限价：20 万 元', '最高限价：２０万元', '本项目预算30万元，最高限价20万元。',
    '最高限价：20万元，投标保证金2万元。', '| 最高限价 | 20万元 |', '采购标段3最高限价：200000.00元', '不设最高限价。最高投标限价：20万元',
    '投标报价超过最高限价的，按无效投标处理。最高限价：20万元。']) {
    const c = leadsCore.priceCeiling(notice)
    assert.deepEqual([c.amount, c.kind, c.unsure], [200000, 'cap', false], notice + JSON.stringify(c))
    // 列出的原文再读一遍，结论不变
    assert.equal(leadsCore.priceCeiling(c.found.join('\n')).amount, 200000)
  }
  for (const notice of ['采购预算编号：2027-001', '预算单位：某市水务局', '超过最高限价的，按无效投标处理']) assert.equal(leadsCore.priceCeiling(notice), null, notice)
})

test('数字来自预算的，任何提示都只叫预算', () => {
  for (const [notice, total] of [['预算金额：30万元/年。', '¥370,800.00'], ['预算金额：30万元。', '¥370,800.00']]) {
    const text = warn(notice, total, { quotePending: true })
    assert.ok(text.includes('预算') && !text.includes('限价'), text)
  }
})

test('报价待定：写明报价说明没有放进稿子；内部核对清单也写', () => {
  const review = { quoteName: '固定费', quoteTotal: '¥370,800.00', quotePending: true, ceiling: 200000, ceilingKind: 'cap', ceilingUnsure: false, ceilingFound: ['最高限价：20万元'] }
  assert.ok(warn('最高限价：20万元。', '¥370,800.00', { quotePending: true }).includes('您写的报价说明没有放进稿子'))
  const rows = core.exportSheets({ items: [], draftReview: review }, {}, say, 'zh-CN')[0].rows.map((x) => x[2]).join('\n')
  assert.ok(rows.includes('您写的报价说明没有放进稿子'), rows)
})

test('报价不是固定总价就不比：计时、风险代理、另行计费', () => {
  const fixed = { name: '常年顾问固定费', note: '含日常咨询与合同审查。', items: [{ kind: 'fixed', label: '顾问费', amount: '300000' }] }
  assert.equal(core.isFixedQuote(fixed), true)
  assert.equal(core.isFixedQuote(Object.assign({}, fixed, { note: '另收回款金额5%的风险代理费。' })), false)
  assert.equal(core.isFixedQuote(Object.assign({}, fixed, { note: '专项事务另行计费。' })), false)
  assert.equal(core.isFixedQuote(Object.assign({}, fixed, { items: fixed.items.concat([{ kind: 'hourly', label: '专项', title: '合伙人', hours: '40' }]) })), false)
  assert.equal(core.isFixedQuote(null), false)
  const text = warn('最高限价：20万元。', '¥370,800.00', { quoteLoose: true })
  assert.ok(text.includes('最高限价：20万元') && text.includes('请您自己核对') && !text.includes('废标'), text)
})

test('公告正文：只有空的、只有网址或指路话的才拦；拿不准的放行，并提醒正文很短', () => {
  const title = '某市常年法律顾问招标公告'
  for (const s of ['', '   ', 'https://www.ccgp.gov.cn/cggg/123.htm', '信息来源：https://www.ccgp.gov.cn/cggg/123.htm', title + '\n详见附件《招标文件.pdf》',
    '详情请点击 https://example.gov.cn/notice/1 查看原文', 'Please see the official portal for full notice details.', '请登录 www.example.gov.cn 下载招标文件。']) {
    assert.equal(leadsCore.hasNoticeBody(s, title), false, s)
  }
  for (const s of ['招常年法律顾问，预算15万元，2027年1月10日截止。', '招聘专项律师，要求执业满5年。', '服务范围：提供日常合同审核与诉讼代理。',
    '某市水务局拟公开选聘2027年常年法律顾问，提供日常法律咨询、合同审核及行政复议代理服务，请有意向的律师事务所于本周五前送交书面材料。',
    '选聘律所提供常年法律顾问服务，预算20万元详见附件，投标截止2027年1月15日请登录平台下载标书。',
    '本公司拟聘请一家律师事务所担任年度法律顾问，要求成立满五年、专职律师十名以上，负责合同审查与诉讼代理，有意者请于一月二十日前提交方案。',
    'https://www.ccgp.gov.cn/1.htm，选聘律师事务所一家']) {
    assert.equal(leadsCore.hasNoticeBody(s, '选聘公告'), true, s)
    assert.equal(leadsCore.isShortNotice(s, '选聘公告'), true, s)
  }
  assert.equal(leadsCore.isShortNotice('提供日常法律咨询、合同审核及行政复议代理服务。'.repeat(20), title), false)
  const rows = core.exportSheets({ items: [], draftReview: { shortNotice: true } }, {}, say, 'zh-CN')[0].rows.map((x) => x[2]).join('\n')
  assert.ok(rows.includes('这条公告正文很短'), rows)
})

test('有没有公告正文看内容不看长短：只有网址、标题、指路话的不算，很短但有内容的算', () => {
  const title = '安徽建工建设投资集团有限公司建工建投2026-2027年度企业常年法律顾问采购标段3采购公告'
  const url = 'https://ctbpsp.com/#/bulletinDetail?uuid=4b48c7b0-aaf3-4782-b56c-a5faa71c7abf&inpvalue=&dataSource=0&tenderAgency='
  for (const s of ['', '信息来源：' + url, title + ' 信息来源：' + url, title + '\n发布时间：2026-12-30 22:25\n来源：全国公共资源交易平台\n查看原文：' + url,
    '详见附件。', '资格要求、评分标准详见招标文件，具体内容请点击查看原文，附件：资格审查文件.docx']) {
    assert.equal(leadsCore.hasNoticeBody(s, title), false, s)
  }
  for (const s of ['选聘法律顾问一名，预算5万元。', '律师须执业满5年。', '服务期限：两年', '2027年1月5日17时报名截止。', 'Official tender announcement text.']) {
    assert.equal(leadsCore.hasNoticeBody(s, '法律顾问选聘公告'), true, s)
  }
})

test('服务方案先看项目名称：法律顾问项目不因条款里的常见字选成建设工程方案', () => {
  const services = [
    { id: 's1', title: '常年法律顾问服务方案', area: '常年顾问', content: '日常咨询、合同审查。' },
    { id: 's2', title: '建设工程全过程法律服务', area: '建设工程', content: '协助完成招标投标合规审查、合同体系设计；竣工验收、结算审计、工程款支付。' }
  ]
  const items = [{ id: 'r1', kind: 'qualification', text: '招标投标合规审查，合同签订后按验收、结算、支付流程付款；完成项目工程款支付审计', status: 'met', evidence: ['s2'] }]
  const pick = (title, list = items) => core.recommend({ services }, { items: list }, title).services
  assert.deepEqual(pick('某县党政机关法律顾问选聘项目'), ['s1'])
  assert.deepEqual(pick('某大桥建设工程专项法律服务'), ['s2'])
  assert.deepEqual(pick('某单位选聘公告'), ['s2']) // 名称看不出来，才看条款
})

test('关键词先后不同算同一次搜索：在新项目里也能看到刚付过费的结果', () => {
  const cache = leadsCore.createLeadCache(15 * 60 * 1000)
  cache.set({ keywords: ['法律顾问', '国企合规'] }, 'hit', 1000)
  assert.equal(cache.get({ keywords: ['国企合规', '法律顾问'] }, 1001), 'hit')
  assert.equal(cache.get({ keywords: ['国企合规'] }, 1001), null)
})
