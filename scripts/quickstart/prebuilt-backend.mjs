#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// 解析、下载并校验 quickstart 预构建后端 fat jar（dev-board#1940）。
// 信任链与安全原则（fail-closed）：
//   1. 预构建默认开启（无需设置环境变量）；设 AWD_NO_PREBUILT=1 可排错关闭。
//   2. 后端包 SHA256 来自随源码包生成的 scripts/quickstart/prebuilt-backend.manifest.json
//      （或显式传入 AWD_PREBUILT_BACKEND_SHA256）；绝不从下载桶拉取同源 .sha256 自证。
//   3. 严格绑定提交号：清单里的 commit 必须与当前源码提交号一致（Git 仓以 git rev-parse HEAD 为准，
//      源码包以 scripts/quickstart/source-commit.txt 为准），否则直接拒绝、不下载、不启动。
//   4. 远程 URL 仅允许 https://（仅回环地址 127.0.0.1 / localhost / [::1] 允许 http:// 供单测）；
//      每次重定向同样校验白名单。
//   5. 流式写入 .part 临时文件（0600）边下边算 SHA256 与字节数，校验通过才原子 rename，
//      失败立即删除临时文件；复用缓存前同样重新校验 SHA256 与字节数。

import { execFileSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { createReadStream, createWriteStream, existsSync, readFileSync } from 'node:fs'
import { chmod, lstat, mkdir, readFile, realpath, rename, unlink } from 'node:fs/promises'
import http from 'node:http'
import https from 'node:https'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { protectDirectory, stateDir } from './auth.mjs'

export const DEFAULT_MANIFEST_REL = 'scripts/quickstart/prebuilt-backend.manifest.json'
export const SOURCE_COMMIT_REL = 'scripts/quickstart/source-commit.txt'

const SHA256_RE = /^[0-9a-f]{64}$/
const COMMIT_RE = /^[0-9a-f]{40}$/
const LOOPBACK_HOSTS = new Set(['127.0.0.1', 'localhost', '::1', '[::1]'])
const MAX_REDIRECTS = 5
const DEFAULT_TIMEOUT_MS = 120000
const DEFAULT_REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..')

export function detectPlatform(platform = process.platform, arch = process.arch) {
  if (platform === 'darwin' && arch === 'arm64') return 'macosx-arm64'
  if (platform === 'darwin' && arch === 'x64') return 'macosx-x86_64'
  if (platform === 'linux' && arch === 'x64') return 'linux-x86_64'
  if (platform === 'linux' && arch === 'arm64') return 'linux-arm64'
  return ''
}

export function normalizeSha256(raw) {
  const value = String(raw || '').trim().toLowerCase()
  if (!SHA256_RE.test(value)) {
    throw new Error('Prebuilt backend SHA256 must be a 64-character lowercase hex digest')
  }
  return value
}

export function normalizeCommit(raw) {
  const value = String(raw || '').trim().toLowerCase()
  if (!COMMIT_RE.test(value)) {
    throw new Error('Prebuilt backend commit must be a 40-character lowercase hex git SHA')
  }
  return value
}

export function resolveSourceCommit(repoRoot = DEFAULT_REPO_ROOT) {
  if (existsSync(path.join(repoRoot, '.git'))) {
    try {
      const head = execFileSync('git', ['-C', repoRoot, 'rev-parse', 'HEAD'], {
        encoding: 'utf8',
        stdio: ['ignore', 'pipe', 'ignore'],
      }).trim().toLowerCase()
      return COMMIT_RE.test(head) ? head : null
    } catch {
      return null
    }
  }
  const stampPath = path.join(repoRoot, SOURCE_COMMIT_REL)
  if (existsSync(stampPath)) {
    try {
      const stamped = readFileSync(stampPath, 'utf8').trim().toLowerCase()
      return COMMIT_RE.test(stamped) ? stamped : null
    } catch {
      return null
    }
  }
  return null
}

export function validateDownloadUrl(rawUrl) {
  let parsed
  try {
    parsed = new URL(rawUrl)
  } catch {
    throw new Error(`Invalid prebuilt backend URL: ${rawUrl}`)
  }
  if (parsed.protocol === 'https:') return parsed
  if (parsed.protocol === 'http:' && LOOPBACK_HOSTS.has(parsed.hostname.toLowerCase())) return parsed
  throw new Error(`Refused prebuilt backend URL protocol/host (HTTPS required): ${parsed.protocol}//${parsed.host}`)
}

export async function sha256AndSize(filePath) {
  const hash = createHash('sha256')
  let bytes = 0
  await new Promise((resolve, reject) => {
    const stream = createReadStream(filePath)
    stream.on('data', (chunk) => {
      bytes += chunk.length
      hash.update(chunk)
    })
    stream.on('end', resolve)
    stream.on('error', reject)
  })
  return { sha256: hash.digest('hex'), bytes }
}

async function verifyLocalFile(filePath, expectedSha256, expectedBytes = null) {
  const stat = await lstat(filePath)
  if (!stat.isFile()) {
    throw new Error(`Prebuilt backend path is not a regular file: ${filePath}`)
  }
  const actual = await sha256AndSize(filePath)
  if (expectedBytes !== null && actual.bytes !== expectedBytes) {
    throw new Error(`Prebuilt backend size mismatch: expected ${expectedBytes} bytes, got ${actual.bytes}`)
  }
  if (actual.sha256 !== expectedSha256) {
    throw new Error(`Prebuilt backend SHA256 mismatch: expected ${expectedSha256}, got ${actual.sha256}`)
  }
  return actual
}

function downloadToFile(rawUrl, destPath, { timeoutMs = DEFAULT_TIMEOUT_MS, redirectsLeft = MAX_REDIRECTS } = {}) {
  const parsed = validateDownloadUrl(rawUrl)
  const mod = parsed.protocol === 'http:' ? http : https
  return new Promise((resolve, reject) => {
    const req = mod.get(parsed, { timeout: timeoutMs }, (res) => {
      const code = res.statusCode || 0
      if (code >= 300 && code < 400 && res.headers.location) {
        res.resume()
        if (redirectsLeft <= 0) return reject(new Error(`Too many redirects for ${rawUrl}`))
        try {
          const nextUrl = new URL(res.headers.location, parsed).toString()
          return resolve(downloadToFile(nextUrl, destPath, { timeoutMs, redirectsLeft: redirectsLeft - 1 }))
        } catch (err) {
          return reject(err)
        }
      }
      if (code !== 200) {
        res.resume()
        return reject(new Error(`HTTP ${code} from ${parsed.origin}${parsed.pathname}`))
      }
      const hash = createHash('sha256')
      let bytes = 0
      const out = createWriteStream(destPath, { mode: 0o600 })
      let settled = false
      const fail = (err) => {
        if (settled) return
        settled = true
        res.destroy()
        out.destroy()
        reject(err)
      }
      res.on('data', (chunk) => {
        bytes += chunk.length
        hash.update(chunk)
      })
      res.on('error', fail)
      out.on('error', fail)
      out.on('finish', () => {
        if (settled) return
        settled = true
        resolve({ sha256: hash.digest('hex'), bytes })
      })
      res.pipe(out)
    })
    req.on('timeout', () => req.destroy(new Error(`Download timed out after ${timeoutMs}ms: ${parsed.origin}${parsed.pathname}`)))
    req.on('error', reject)
  })
}

async function resolveSpecFromEnv(env, repoRoot) {
  if (env.AWD_NO_PREBUILT === '1' || env.AWD_PREBUILT_BACKEND === '0') {
    return null
  }
  const localJar = (env.AWD_PREBUILT_BACKEND_JAR || '').trim()
  const rawUrls = (env.AWD_PREBUILT_BACKEND_URL || '').trim()
  const explicitManifest = (env.AWD_PREBUILT_BACKEND_MANIFEST || '').trim()
  const envSha = (env.AWD_PREBUILT_BACKEND_SHA256 || '').trim()
  const envBytes = (env.AWD_PREBUILT_BACKEND_BYTES || '').trim()
  const envCommit = (env.AWD_PREBUILT_BACKEND_COMMIT || '').trim()
  const parsedBytes = envBytes ? Number(envBytes) : null
  if (parsedBytes !== null && (!Number.isInteger(parsedBytes) || parsedBytes <= 0)) {
    throw new Error('AWD_PREBUILT_BACKEND_BYTES must be a positive integer')
  }

  const verifyCommitBinding = (expectedCommitRaw) => {
    const expectedCommit = normalizeCommit(expectedCommitRaw)
    const currentCommit = resolveSourceCommit(repoRoot)
    if (!currentCommit) {
      throw new Error(
        `Prebuilt backend commit mismatch: cannot determine current source commit (expected ${expectedCommit})`,
      )
    }
    if (expectedCommit !== currentCommit) {
      throw new Error(
        `Prebuilt backend commit mismatch: manifest is for ${expectedCommit}, current source is ${currentCommit}`,
      )
    }
    return expectedCommit
  }

  if (localJar) {
    const commit = envCommit ? verifyCommitBinding(envCommit) : null
    return {
      mode: 'local',
      localJar,
      commit,
      sha256: normalizeSha256(envSha),
      bytes: parsedBytes,
      urls: [],
    }
  }
  if (rawUrls) {
    const urls = rawUrls.split(',').map((u) => u.trim()).filter(Boolean)
    if (!urls.length) throw new Error('AWD_PREBUILT_BACKEND_URL is empty')
    for (const u of urls) validateDownloadUrl(u)
    const commit = envCommit ? verifyCommitBinding(envCommit) : null
    return {
      mode: 'remote',
      localJar: '',
      commit,
      sha256: normalizeSha256(envSha),
      bytes: parsedBytes,
      urls,
    }
  }

  const defaultManifestPath = path.join(repoRoot, DEFAULT_MANIFEST_REL)
  const manifestPath = explicitManifest || (existsSync(defaultManifestPath) ? defaultManifestPath : '')
  if (!manifestPath) return null

  const raw = JSON.parse(await readFile(manifestPath, 'utf8'))
  const commit = verifyCommitBinding(raw?.commit)
  if (raw?.sha12 && String(raw.sha12).trim().toLowerCase() !== commit.slice(0, 12)) {
    throw new Error(`Prebuilt manifest sha12 mismatch: ${raw.sha12} != ${commit.slice(0, 12)}`)
  }
  const platform = (env.AWD_PREBUILT_PLATFORM || detectPlatform()).trim()
  if (!platform) throw new Error(`Unsupported host platform for prebuilt manifest: ${process.platform}/${process.arch}`)
  const entry = raw?.platforms?.[platform]
  if (!entry) throw new Error(`Prebuilt manifest has no entry for platform ${platform}`)
  const urls = Array.isArray(entry.urls) ? entry.urls.map((u) => String(u).trim()).filter(Boolean) : []
  if (!urls.length) throw new Error(`Prebuilt manifest entry for ${platform} has no URLs`)
  for (const u of urls) validateDownloadUrl(u)
  const sha256 = normalizeSha256(envSha || entry.sha256)
  const bytes = parsedBytes !== null ? parsedBytes : (Number.isInteger(entry.bytes) && entry.bytes > 0 ? entry.bytes : null)
  return { mode: 'remote', localJar: '', commit, sha256, bytes, urls }
}

export async function resolvePrebuiltBackend({ env = process.env, directory = stateDir, repoRoot = DEFAULT_REPO_ROOT } = {}) {
  const spec = await resolveSpecFromEnv(env, repoRoot)
  if (!spec) return null

  if (spec.mode === 'local') {
    const resolved = await realpath(spec.localJar)
    const actual = await verifyLocalFile(resolved, spec.sha256, spec.bytes)
    return { jarPath: resolved, commit: spec.commit, sha256: actual.sha256, bytes: actual.bytes, source: 'local-file', cached: true }
  }

  await protectDirectory(directory)
  const cacheDir = path.join(directory, 'prebuilt')
  await mkdir(cacheDir, { recursive: true, mode: 0o700 })
  await chmod(cacheDir, 0o700)
  const tag = spec.commit ? `${spec.commit.slice(0, 12)}-${spec.sha256.slice(0, 12)}` : spec.sha256.slice(0, 12)
  const targetPath = path.join(cacheDir, `backend-${tag}.jar`)

  // Always re-verify an existing cached file before reusing it.
  try {
    const cached = await verifyLocalFile(targetPath, spec.sha256, spec.bytes)
    return { jarPath: targetPath, commit: spec.commit, sha256: cached.sha256, bytes: cached.bytes, source: 'cache', cached: true }
  } catch (err) {
    if (err.code !== 'ENOENT') {
      await unlink(targetPath).catch(() => {})
    }
  }

  const timeoutMs = Number(env.AWD_PREBUILT_BACKEND_TIMEOUT_MS || DEFAULT_TIMEOUT_MS)
  const errors = []
  for (const url of spec.urls) {
    const partPath = `${targetPath}.part.${process.pid}.${Date.now()}`
    try {
      const actual = await downloadToFile(url, partPath, { timeoutMs })
      if (spec.bytes !== null && actual.bytes !== spec.bytes) {
        throw new Error(`Size mismatch from ${url}: expected ${spec.bytes}, got ${actual.bytes}`)
      }
      if (actual.sha256 !== spec.sha256) {
        throw new Error(`SHA256 mismatch from ${url}: expected ${spec.sha256}, got ${actual.sha256}`)
      }
      await chmod(partPath, 0o600)
      await rename(partPath, targetPath)
      return { jarPath: targetPath, commit: spec.commit, sha256: actual.sha256, bytes: actual.bytes, source: url, cached: false }
    } catch (err) {
      await unlink(partPath).catch(() => {})
      errors.push(`${url}: ${err.message}`)
    }
  }
  throw new Error(`All prebuilt backend sources failed:\n  - ${errors.join('\n  - ')}`)
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  try {
    const result = await resolvePrebuiltBackend()
    if (!result) {
      process.exitCode = 10
    } else {
      const commitInfo = result.commit ? `commit=${result.commit.slice(0, 12)}, ` : ''
      console.error(
        `[quickstart] prebuilt backend verified (${commitInfo}${result.source}, ${result.bytes} bytes, sha256=${result.sha256.slice(0, 12)}…)`,
      )
      console.log(result.jarPath)
    }
  } catch (err) {
    console.error(`[quickstart] prebuilt backend error: ${err.message}`)
    process.exitCode = 1
  }
}
