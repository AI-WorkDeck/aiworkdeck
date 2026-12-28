#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// 给本地开发后端灌入认证版演示项目（demo/seed/<lang>/story.json，全部为虚构预置示例材料，
// 含示例 AI 修订建议、依据链接与 Git 分叉草稿，非现场由 AI 生成）。
// 全程经 auth.mjs 认证并携带 X-Session-Id 走公开 HTTP 接口，不碰数据库、不恢复匿名访问；
// 同名项目已存在时跳过，可安全重复执行。
// 用法：node scripts/quickstart/seed-demo.mjs [backendBaseUrl]

import { authenticate } from './auth.mjs'
import { readFileSync } from 'node:fs'
import { readFile } from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..')
const defaultSleep = (ms) => new Promise((r) => setTimeout(r, ms))
const unwrapData = (r) => (r && r.data !== undefined ? r.data : r)

// 命令行参数优先于 DEMO_BASE 环境变量：quickstart.sh 显式传了本次后端地址，
// shell 里残留的 DEMO_BASE 不能把种子与认证打到别处
export function resolveSeedBase(argvBase, env = process.env) {
  return (argvBase || env?.DEMO_BASE || 'http://127.0.0.1:9696').replace(/\/$/, '')
}

export async function seedDemo({
  base = 'http://127.0.0.1:9696',
  lang = process.env.DEMO_LANG || 'zh',
  assetsDir = process.env.SEED_ASSETS || path.join(repoRoot, 'demo/seed', lang),
  authenticateFn = authenticate,
  fetchFn = fetch,
  sleepFn = defaultSleep,
  logFn = console.log,
} = {}) {
  const cleanBase = base.replace(/\/$/, '')
  const story = JSON.parse(readFileSync(path.join(assetsDir, 'story.json'), 'utf8'))
  const session = await authenticateFn(cleanBase)
  if (!session?.sessionId) {
    throw new Error('Quickstart seed requires an authenticated session')
  }

  async function api(method, url, body) {
    const res = await fetchFn(cleanBase + url, {
      method,
      headers: {
        'X-Session-Id': session.sessionId,
        ...(body instanceof FormData || !body ? {} : { 'Content-Type': 'application/json' }),
      },
      redirect: 'error',
      body: body instanceof FormData ? body : body ? JSON.stringify(body) : undefined,
    })
    const json = await res.json().catch(() => null)
    if (!res.ok && json?.reason !== 'VERSION_BUSY') {
      throw new Error(`${method} ${url} -> HTTP ${res.status} ${JSON.stringify(json)}`)
    }
    return json
  }

  async function upload(fileId, name, bytes) {
    for (let attempt = 1; ; attempt++) {
      const form = new FormData()
      form.append('file', new Blob([bytes]), name)
      const res = await api('POST', `/api/files/${fileId}/upload`, form)
      if (res?.code === 0) return
      // 新项目的版本库刚建好时上传会回 VERSION_BUSY，稍等重试
      if (res?.reason !== 'VERSION_BUSY' || attempt >= 40) {
        throw new Error(`上传 ${name} 失败：` + JSON.stringify(res))
      }
      await sleepFn(1000)
    }
  }

  async function addFile(projectId, name, bytes) {
    const file = await api('POST', `/api/projects/${projectId}/files/file`, {
      name,
      fileType: 'docx',
      fileSize: bytes.length,
    })
    if (!file?.id) throw new Error(`创建文件 ${name} 失败：` + JSON.stringify(file))
    await upload(file.id, name, bytes)
    return file.id
  }

  async function endSession(projectId, title) {
    const r = unwrapData(await api('POST', `/api/projects/${projectId}/version/session/end`, { title }))
    if (r?.conflict) throw new Error(`保存版本「${title}」时遇到意外冲突`)
    return r
  }

  const projects = unwrapData(await api('GET', '/api/projects/my'))
  const existing = Array.isArray(projects) && projects.find((p) => p.name === story.project)
  if (existing) {
    logFn(`演示项目「${story.project}」已存在，跳过（预置示例数据）`)
    return { projectId: existing.id, skipped: true, fileCount: 0, linkCount: 0 }
  }

  const project = await api('POST', '/api/projects', { projectType: 'BLANK', name: story.project })
  if (!project?.id) throw new Error('创建演示项目失败：' + JSON.stringify(project))
  const pid = project.id
  const F = story.files
  const bytesOf = (name) => readFile(path.join(assetsDir, name))

  // 1. 六份预置示例材料：四份案卷原件 + 预置示例 AI 修订建议 + 预置示例分析报告
  const ids = {}
  const fileKeys = ['contract', 'amendment', 'receipt', 'correspondence', 'redline', 'report']
  for (const key of fileKeys) {
    ids[key] = await addFile(pid, F[key], await bytesOf(F[key]))
  }

  // 2. 预置示例依据链接（非现场由 AI 生成）
  for (const l of story.links) {
    await api('POST', `/api/projects/${pid}/evidence-links`, {
      linkKey: l.linkKey,
      anchorText: l.anchorText,
      sectionPath: l.sectionPath,
      sectionTitle: l.sectionTitle,
      docFileId: ids.report,
      createdByKind: 'ai',
      targets: l.targets.map((t) => ({
        fileId: ids[t.file],
        locatorJson: JSON.stringify({ type: 'docx', quote: t.quote }),
        relation: 'supports',
        method: 'written_review',
        note: t.note,
      })),
    })
  }

  // 3. 预置示例版本记录与 Git 分叉草稿（主线版 vs 备选稿）
  await api('POST', `/api/projects/${pid}/version/enable`)
  await endSession(pid, story.titles.base)
  const draft = unwrapData(await api('POST', `/api/projects/${pid}/version/draft`, { name: story.draftName }))
  await upload(ids.contract, F.contract, await bytesOf(F.contractDraft))
  await endSession(pid, story.titles.draft)
  await api('POST', `/api/projects/${pid}/version/switch-mainline`)
  await upload(ids.contract, F.contract, await bytesOf(F.contractMain))
  await endSession(pid, story.titles.main)

  logFn(`已创建演示项目「${story.project}」：含 ${fileKeys.length} 份预置示例材料、${story.links.length} 条示例依据链接与 1 份示例分叉草稿（${draft?.draftId || 'draft'}；非现场由 AI 生成）`)
  return { projectId: pid, skipped: false, fileCount: fileKeys.length, linkCount: story.links.length, draftId: draft?.draftId || null }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const base = resolveSeedBase(process.argv[2], process.env)
  const result = await seedDemo({ base })
  // 最后一行输出项目 id，quickstart.sh 用它拼浏览器地址
  console.log(result.projectId)
}
