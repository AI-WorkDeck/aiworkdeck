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

test('inferSearchProfile derives keywords from library and lawfirm overview without ever emitting real client names', () => {
  const profile = leadsCore.inferSearchProfile(lib, null, null, 'zh-CN')
  assert.ok(profile.inferredFromLibrary)
  assert.ok(profile.keywords.length >= 2)
  assert.deepEqual(profile.infoTypes, ['招标公告'])
  const joined = profile.keywords.join(' ')
  for (const c of lib.credentials) {
    assert.ok(!joined.includes(c.client), 'must never leak real client name: ' + c.client)
  }

  // Fallback to lawfirm overview when library is empty
  const overview = {
    allIntakes: [
      { id: 1, clientName: '机密客户甲集团有限公司', practiceAreaLabel: '建设工程' },
      { id: 2, clientName: '机密客户乙股份有限公司', practiceAreaLabel: '建设工程' },
      { id: 3, clientName: '机密客户丙科技有限公司', practiceAreaLabel: '知识产权' }
    ]
  }
  const fromOverview = leadsCore.inferSearchProfile(core.emptyLibrary(), overview, null, 'zh-CN')
  assert.ok(fromOverview.inferredFromLibrary)
  assert.ok(fromOverview.keywords.includes('建设工程'))
  assert.ok(!fromOverview.keywords.join(' ').includes('机密客户'))

  // Saved user filter preferences override defaults
  const saved = leadsCore.inferSearchProfile(lib, null, {
    keywords: ['国企合规', '常年法律顾问'],
    regions: ['北京', '上海'],
    budgetMin: 200000,
    budgetMax: 1000000
  }, 'zh-CN')
  assert.deepEqual(saved.keywords, ['国企合规', '常年法律顾问'])
  assert.deepEqual(saved.regions, ['北京', '上海'])
  assert.equal(saved.budgetMin, 200000)
  assert.equal(saved.budgetMax, 1000000)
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

test('createLeadCache avoids duplicate QCC search calls within TTL and expires afterwards', () => {
  const cache = leadsCore.createLeadCache(15 * 60 * 1000)
  let searchCalls = 0
  function queryWithCache(q, nowMs) {
    const hit = cache.get(q, nowMs)
    if (hit) return hit
    searchCalls++
    const fresh = { leads: [{ leadId: 'L' + searchCalls }], total: 1 }
    cache.set(q, fresh, nowMs)
    return fresh
  }

  const q1 = { keywords: ['法律顾问'], regions: ['北京'], infoTypes: ['招标公告'] }
  const t0 = 1_700_000_000_000
  const first = queryWithCache(q1, t0)
  const second = queryWithCache({ keywords: ['法律顾问'], regions: ['北京'], infoTypes: ['招标公告'] }, t0 + 5 * 60 * 1000)
  assert.equal(searchCalls, 1)
  assert.deepEqual(second, first)

  // Different query misses cache
  queryWithCache({ keywords: ['知识产权'], regions: ['北京'], infoTypes: ['招标公告'] }, t0 + 6 * 60 * 1000)
  assert.equal(searchCalls, 2)

  // Expired after TTL misses cache
  queryWithCache(q1, t0 + 16 * 60 * 1000)
  assert.equal(searchCalls, 3)

  // Snapshot excludes expired entries
  const snap = cache.snapshot(t0 + 16 * 60 * 1000)
  assert.equal(Object.keys(snap).length, 2)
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
  assert.ok(!md.includes('javascript:'))
  assert.ok(!md.includes('http://insecure.example.cn'))
  assert.ok(md.includes('https://gov.example.cn/rfp.pdf'))
})

function createMockHost({
  libraryData = lib,
  files = [{ path: '01-招标公告.md' }, { path: '投标模板/所内标准模板.docx' }],
  detailResult = null,
  detailError = null,
  sharedEntries = [],
  aiExtractItems = [
    { kind: 'qualification', text: '依法设立的律师事务所，执业满10年', quote: '依法设立的律师事务所，执业满10年。' },
    { kind: 'scoring', text: '近三年国有企业常年法律顾问类似业绩', score: '10分', quote: '近三年国有企业常年法律顾问类似业绩每项2分，最高10分。' }
  ],
  aiMatchResults = [
    { id: 'r1', status: 'met', evidence: ['q1'], note: '已具备执业满10年资质' },
    { id: 'r2', status: 'met', evidence: ['c1', 'c2'], note: '提供近三年国企法律顾问业绩' }
  ],
  fileContents = {}
} = {}) {
  const storageMap = new Map()
  const projectsByRequestId = new Map()
  let nextProjectId = 100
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
      async get(k) { return storageMap.has(k) ? storageMap.get(k) : null },
      async set(k, v) { storageMap.set(k, v) }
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
      async list() { return files.slice() },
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
          return JSON.stringify({ success: true, data: { path: params.filename, reused: false, bytes: params.content.length } })
        }
        if (args.action === 'library.get') {
          return JSON.stringify({ success: true, data: { library: libraryData } })
        }
        if (args.action === 'matrix.save') {
          return JSON.stringify({ success: true, data: { saved: true } })
        }
        if (args.action === 'generate') {
          const credList = (libraryData.credentials || []).concat(params.externalCredentials || [])
          const missingAliases = (params.credentialIds || [])
            .map((id) => credList.find((c) => c.id === id))
            .filter((c) => c && !c.clientAlias)
            .map((c) => c.title)
          return JSON.stringify({
            success: true,
            data: {
              path: '投标材料/青川城投集团-常年法律顾问服务-投标文件.docx',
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
  return { host, calls, storageMap }
}

test('autoPrepareBid executes end-to-end with zero blocking popups, idempotent project creation, fallback alias surfacing, and remembered prefs', async () => {
  const libWithMissingAlias = JSON.parse(JSON.stringify(lib))
  libWithMissingAlias.credentials[0].clientAlias = '' // must NOT block generation!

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
  const { host, calls, storageMap } = createMockHost({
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
    onProgress: (stage) => stages.push(stage)
  })

  // Step 1: idempotent project creation + workspace open + lead mapping
  assert.equal(res.projectId, '101')
  assert.equal(res.projectCreated, true)
  assert.equal(calls.projectsCreate[0].clientRequestId, 'bid-lead:QCC-9001')
  assert.deepEqual(calls.openWorkspace, [{ projectId: '101' }])
  assert.equal(storageMap.get('bidLeadProjects')['QCC-9001'].projectId, '101')
  assert.equal(storageMap.get('pendingAutoBid'), null) // cleared on completion

  // Step 2: archived notice
  assert.equal(res.noticePath, '01-招标公告.md')
  assert.equal(res.sourceUrl, 'https://www.ccgp.gov.cn/tender/9001')

  // Step 3 & 4: outward Word generation with remembered template/quote and NO blocking popup for missing clientAlias
  assert.equal(res.summary.met, 2)
  const genCall = calls.tools.find((c) => c.action === 'generate')
  assert.ok(genCall)
  assert.equal(genCall.params.outward, true)
  assert.equal(genCall.params.template, '投标模板/所内标准模板.docx')
  assert.equal(genCall.params.quoteId, lib.quotes[0].id)
  assert.ok(res.generated.missingAliases.includes(libWithMissingAlias.credentials[0].title))
  assert.deepEqual(res.generated.leaks, [])
  assert.equal(res.opened, true)
  assert.deepEqual(calls.openFile, ['投标材料/青川城投集团-常年法律顾问服务-投标文件.docx'])
  assert.ok(stages.includes('createProject') && stages.includes('archiveNotice') && stages.includes('generate'))

  // Repeat click with same leadId reuses existing project idempotently and falls back to 'sample' when template missing
  const repeat = await autoBid.autoPrepareBid({
    lead,
    host,
    core,
    rc,
    leadsCore,
    prefs: { wordTemplate: '投标模板/不存在的模板.docx' },
    locale: 'zh-CN'
  })
  assert.equal(repeat.projectId, '101')
  assert.equal(repeat.projectCreated, false)
  assert.equal(repeat.templateUsed, 'sample')
})

test('autoPrepareBid falls back gracefully when bidLeads.detail fails', async () => {
  const { host, calls } = createMockHost({
    detailError: new Error('network timeout')
  })
  const lead = {
    leadId: 'QCC-9002',
    title: '某市属企业法律服务采购招标公告',
    buyer: '某市属企业',
    summary: '依法设立的律师事务所，执业满10年。近三年国有企业常年法律顾问类似业绩每项2分，最高10分。',
    sourceUrl: 'https://www.ccgp.gov.cn/tender/9002'
  }
  const res = await autoBid.autoPrepareBid({
    lead,
    host,
    core,
    rc,
    leadsCore,
    locale: 'zh-CN'
  })
  assert.equal(res.noticePath, '01-招标公告.md')
  assert.ok(calls.tools.some((c) => c.action === 'generate'))
  assert.equal(res.opened, true)
})

test('two-stage dropped RFP detection ignores generated folders and announcement markdown, preserves lawyer-edited rows verbatim, and never overwrites edited drafts', async () => {
  // File detection filters properly
  assert.equal(leadsCore.isCandidateRfpFile('投标材料/投标文件.docx'), false)
  assert.equal(leadsCore.isCandidateRfpFile('投标模板/标准模板.docx'), false)
  assert.equal(leadsCore.isCandidateRfpFile('01-招标公告.md'), false)
  assert.equal(leadsCore.isCandidateRfpFile('01-tender-notice.md'), false)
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
    // Even if AI tries to overwrite r1, edited=true must prevent it!
    aiMatchResults: [
      { id: 'r1', status: 'met', evidence: ['q1'], note: 'AI 试图覆盖' },
      { id: 'r3', status: 'partial', evidence: ['l1'], gap: '需核验主办律师执业年限' }
    ]
  })

  // Case A: draft NOT manually edited -> merges matrix preserving r1, adds r3, and generates a new draft (RENAME on host side)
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

  // Case B: draft WAS manually edited -> updates matrix cleanly without calling generate automatically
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
  assert.equal(manifest.version, '0.3.0')
  assert.equal(manifest.contributes.views[0].scope, 'global')
  assert.ok(manifest.permissions.includes('project_create'))
  assert.ok(manifest.permissions.includes('network'))

  const html = readFileSync(new URL('../web/index.html', import.meta.url), 'utf8')
  assert.ok(!html.includes('panel.sub'), 'header subtitle must be removed per product-quality-bar')
})
