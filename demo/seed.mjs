#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Seeds the demo project through the public HTTP API (no database access, safe to re-run).
// Everything is fictional (fixtures/evidence-demo-1076) and the "AI" parts are pre-baked files,
// so no model key is needed. What it leaves behind:
//   1. 01-购销合同-AI修订建议.docx   a DOCX with three pending tracked changes by "AI WorkDeck" (the AI author name)
//   2. AI-违约风险分析报告.docx       a report whose blue anchors carry EvidenceLinks to the case files
//   3. a draft ("备选稿") that diverges from the main line on 01-购销合同.docx, ready to be adopted/merged
// usage: node demo/seed.mjs [backendBaseUrl]   (SEED_FIXTURES / SEED_ASSETS override the input dirs)
import { readFile } from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const base = (process.argv[2] || 'http://127.0.0.1:9696').replace(/\/$/, '')
const here = path.dirname(fileURLToPath(import.meta.url))
const FIXTURES = process.env.SEED_FIXTURES || path.resolve(here, '../fixtures/evidence-demo-1076')
const ASSETS = process.env.SEED_ASSETS || path.join(here, 'seed')
export const PROJECT_NAME = '演示案件：买卖合同纠纷（AI WorkDeck 5 分钟演示）'

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

async function api(method, url, body) {
  const res = await fetch(base + url, {
    method,
    headers: body && !(body instanceof FormData) ? { 'Content-Type': 'application/json' } : {},
    body: body instanceof FormData ? body : body ? JSON.stringify(body) : undefined,
  })
  const json = await res.json().catch(() => null)
  if (!res.ok && json?.reason !== 'VERSION_BUSY') throw new Error(`${method} ${url} -> HTTP ${res.status} ${JSON.stringify(json)}`)
  return json
}
const data = (r) => (r && r.data !== undefined ? r.data : r)

async function upload(fileId, name, bytes) {
  for (let attempt = 1; ; attempt++) {
    const form = new FormData()
    form.append('file', new Blob([bytes]), name)
    const res = await api('POST', `/api/files/${fileId}/upload`, form)
    if (res?.code === 0) return
    // a freshly created repository answers VERSION_BUSY for a moment
    if (res?.reason !== 'VERSION_BUSY' || attempt >= 40) throw new Error(`upload ${name} failed: ${JSON.stringify(res)}`)
    await sleep(1000)
  }
}

async function addFile(projectId, name, bytes) {
  const f = await api('POST', `/api/projects/${projectId}/files/file`, { name, fileType: 'docx', fileSize: bytes.length })
  if (!f?.id) throw new Error(`create ${name} failed: ${JSON.stringify(f)}`)
  await upload(f.id, name, bytes)
  return f.id
}

const endSession = async (projectId, title) => {
  const r = data(await api('POST', `/api/projects/${projectId}/version/session/end`, { title }))
  if (r?.conflict) throw new Error('unexpected conflict while saving "' + title + '"')
  return r
}

const projects = data(await api('GET', '/api/projects/my'))
const existing = Array.isArray(projects) && projects.find((p) => p.name === PROJECT_NAME)
if (existing) {
  console.log(`demo project already exists (id ${existing.id}), nothing to do`)
  console.log(existing.id)
  process.exit(0)
}

const project = await api('POST', '/api/projects', { projectType: 'BLANK', name: PROJECT_NAME })
if (!project?.id) throw new Error('create project failed: ' + JSON.stringify(project))
const pid = project.id

// 1. files: the four case documents, the AI redline proposal, the AI report
const bytesOf = (dir, name) => readFile(path.join(dir, name))
const ids = {}
for (const name of ['01-购销合同.docx', '02-补充协议.docx', '03-签收单.docx', '04-沟通记录.docx']) {
  ids[name] = await addFile(pid, name, await bytesOf(FIXTURES, name))
}
for (const name of ['01-购销合同-AI修订建议.docx', 'AI-违约风险分析报告.docx']) {
  ids[name] = await addFile(pid, name, await bytesOf(ASSETS, name))
}

// 2. evidence links: report anchor text -> exact quote in the source file (the quote is unique per file)
const target = (file, quote, note) => ({
  fileId: ids[file], locatorJson: JSON.stringify({ type: 'docx', quote }), relation: 'supports', method: 'written_review', note,
})
const links = [
  { linkKey: 'EVID_DEMO_DELAY', anchorText: '卖方逾期交货 18 天', sectionPath: '一', sectionTitle: '乙方（卖方）违约事实', targets: [
    target('03-签收单.docx', '签收日期 2026 年 4 月 18 日', '实际交付日'),
    target('02-补充协议.docx', '2026 年 3 月 31 日前', '约定交付期限') ] },
  { linkKey: 'EVID_DEMO_ADMIT', anchorText: '卖方自认延迟', sectionPath: '一', sectionTitle: '乙方（卖方）违约事实', targets: [
    target('04-沟通记录.docx', '对此延迟我司表示歉意', '2026-04-10 16:22 邮件') ] },
  { linkKey: 'EVID_DEMO_PENALTY', anchorText: '逾期交货违约金按日万分之五计', sectionPath: '二', sectionTitle: '违约金', targets: [
    target('01-购销合同.docx', '每逾期一日按合同总价的万分之五', '第 8.2 条（不是 8.1）') ] },
]
for (const l of links) {
  await api('POST', `/api/projects/${pid}/evidence-links`, { ...l, docFileId: ids['AI-违约风险分析报告.docx'], createdByKind: 'ai' })
}

// 3. version history: a base version, then two diverging versions of the contract (draft vs main line)
await api('POST', `/api/projects/${pid}/version/enable`)
await endSession(pid, '初始材料：4 份虚构案卷 + AI 修订建议 + AI 风险报告')
const draft = data(await api('POST', `/api/projects/${pid}/version/draft`, { name: '备选稿：改交付期和违约金' }))
await upload(ids['01-购销合同.docx'], '01-购销合同.docx', await bytesOf(ASSETS, '01-购销合同-备选稿.docx'))
await endSession(pid, '备选稿：交付期限改为 4 月 10 日，违约金提到万分之八')
await api('POST', `/api/projects/${pid}/version/switch-mainline`)
await upload(ids['01-购销合同.docx'], '01-购销合同.docx', await bytesOf(ASSETS, '01-购销合同-主线版.docx'))
await endSession(pid, '主线：交付期限按补充协议改为 3 月 31 日')

console.log(`seeded demo project ${pid} (draft ${draft?.draftId}): ${Object.keys(ids).length} files, ${links.length} evidence links`)
console.log(pid)
