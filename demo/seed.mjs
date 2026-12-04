#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Seeds the demo project through the public HTTP API (no database access, safe to re-run).
// Everything is fictional and the "AI" parts are pre-baked files, so no model key is needed.
// demo/seed/<lang>/story.json names the files. What it leaves behind:
//   1. the AI redline file: a DOCX with three pending tracked changes signed "AI WorkDeck" (the AI author name)
//   2. the AI report: blue anchors carry EvidenceLinks to the exact quotes in the case files
//   3. a draft that diverges from the main line on the contract, ready to be adopted/merged
// usage: node demo/seed.mjs [backendBaseUrl]   (DEMO_LANG=en|zh picks demo/seed/<lang>; SEED_ASSETS overrides the dir)
import { readFile } from 'node:fs/promises'
import { readFileSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const base = (process.argv[2] || 'http://127.0.0.1:9696').replace(/\/$/, '')
const here = path.dirname(fileURLToPath(import.meta.url))
const LANG = process.env.DEMO_LANG || 'en'
const ASSETS = process.env.SEED_ASSETS || path.join(here, 'seed', LANG)
const story = JSON.parse(readFileSync(path.join(ASSETS, 'story.json'), 'utf8'))
export const PROJECT_NAME = story.project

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
const F = story.files

// 1. files: the four case documents, the AI redline proposal, the AI report
const bytesOf = (name) => readFile(path.join(ASSETS, name))
const ids = {}
for (const key of ['contract', 'amendment', 'receipt', 'correspondence', 'redline', 'report']) {
  ids[key] = await addFile(pid, F[key], await bytesOf(F[key]))
}

// 2. evidence links: report anchor text -> exact quote in the source file (the quote is unique per file)
for (const l of story.links) {
  await api('POST', `/api/projects/${pid}/evidence-links`, {
    linkKey: l.linkKey, anchorText: l.anchorText, sectionPath: l.sectionPath, sectionTitle: l.sectionTitle,
    docFileId: ids.report, createdByKind: 'ai',
    targets: l.targets.map((t) => ({
      fileId: ids[t.file], locatorJson: JSON.stringify({ type: 'docx', quote: t.quote }),
      relation: 'supports', method: 'written_review', note: t.note,
    })),
  })
}

// 3. version history: a base version, then two diverging versions of the contract (draft vs main line)
await api('POST', `/api/projects/${pid}/version/enable`)
await endSession(pid, story.titles.base)
const draft = data(await api('POST', `/api/projects/${pid}/version/draft`, { name: story.draftName }))
await upload(ids.contract, F.contract, await bytesOf(F.contractDraft))
await endSession(pid, story.titles.draft)
await api('POST', `/api/projects/${pid}/version/switch-mainline`)
await upload(ids.contract, F.contract, await bytesOf(F.contractMain))
await endSession(pid, story.titles.main)

console.log(`seeded demo project ${pid} (${LANG}, draft ${draft?.draftId}): ${Object.keys(ids).length} files, ${story.links.length} evidence links`)
console.log(pid)
