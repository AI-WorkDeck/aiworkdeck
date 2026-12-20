#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Verifies the bundled Team Vault starter template catalog integrity:
// - manifest.json exists and conforms to schemaVersion 1
// - every cataloged file exists, has valid publisher/license/source metadata, matches exact size & SHA-256
// - no uncataloged .docx/.md/.pdf files exist in the template tree
// - total bundled size stays within the installer lean budget (<= 3 MB)

import { createHash } from 'node:crypto'
import { existsSync, readdirSync, readFileSync, statSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
export const TEMPLATES_ROOT = path.join(ROOT, 'backend/src/main/resources/vault-starter-templates')
const MAX_TOTAL_BYTES = 3 * 1024 * 1024
const ALLOWED_FORMATS = new Set(['docx', 'md'])
const ALLOWED_LICENSES = new Set(['CC-BY-4.0', 'CC0-1.0'])

function walkFiles(dir, base = dir) {
  const out = []
  for (const name of readdirSync(dir)) {
    if (name.startsWith('.')) continue
    const full = path.join(dir, name)
    const st = statSync(full)
    if (st.isDirectory()) {
      out.push(...walkFiles(full, base))
    } else if (st.isFile()) {
      out.push(path.relative(base, full).split(path.sep).join('/'))
    }
  }
  return out
}

export function verifyStarterTemplatesCatalog(rootDir = TEMPLATES_ROOT) {
  const manifestPath = path.join(rootDir, 'manifest.json')
  const noticesPath = path.join(rootDir, 'THIRD-PARTY-NOTICES.md')
  const errors = []

  if (!existsSync(manifestPath)) return { ok: false, errors: [`Missing manifest.json at ${manifestPath}`] }
  if (!existsSync(noticesPath)) errors.push(`Missing THIRD-PARTY-NOTICES.md at ${noticesPath}`)

  const manifest = JSON.parse(readFileSync(manifestPath, 'utf8'))
  if (manifest.schemaVersion !== 1) errors.push(`Unexpected schemaVersion: ${manifest.schemaVersion}`)
  if (!Array.isArray(manifest.publishers) || manifest.publishers.length === 0) errors.push('manifest.publishers must be non-empty')
  if (!Array.isArray(manifest.templates) || manifest.templates.length === 0) errors.push('manifest.templates must be non-empty')

  const pubIds = new Set()
  for (const p of manifest.publishers || []) {
    if (!p.id || !p.name || !p.license || !p.licenseUrl || !p.sourceUrl || !p.notice) {
      errors.push(`Publisher missing required metadata: ${JSON.stringify(p)}`)
    }
    if (!ALLOWED_LICENSES.has(p.license)) errors.push(`Disallowed publisher license ${p.license} for ${p.id}`)
    pubIds.add(p.id)
  }

  const seenIds = new Set()
  const seenPaths = new Set()
  let totalBytes = 0

  for (const t of manifest.templates || []) {
    if (!t.id || !t.path || !t.filename || !t.title || !t.titleZh || !t.publisherId || !t.license || !t.sourceUrl) {
      errors.push(`Template missing required metadata: ${t && t.id}`)
      continue
    }
    if (seenIds.has(t.id)) errors.push(`Duplicate template id: ${t.id}`)
    seenIds.add(t.id)
    if (!pubIds.has(t.publisherId)) errors.push(`Unknown publisherId "${t.publisherId}" in ${t.id}`)
    if (!ALLOWED_FORMATS.has(t.format)) errors.push(`Unsupported format "${t.format}" in ${t.id}`)
    if (!ALLOWED_LICENSES.has(t.license)) errors.push(`Disallowed license "${t.license}" in ${t.id}`)
    if (t.path.includes('..') || t.path.startsWith('/') || t.path.includes('\\')) {
      errors.push(`Unsafe relative path "${t.path}" in ${t.id}`)
      continue
    }
    if (seenPaths.has(t.path)) errors.push(`Duplicate path: ${t.path}`)
    seenPaths.add(t.path)

    const abs = path.join(rootDir, t.path)
    if (!existsSync(abs)) {
      errors.push(`Cataloged file missing on disk: ${t.path}`)
      continue
    }
    const buf = readFileSync(abs)
    totalBytes += buf.length
    if (buf.length !== t.size) {
      errors.push(`Size mismatch for ${t.path}: manifest=${t.size}, disk=${buf.length}`)
    }
    const actualSha = createHash('sha256').update(buf).digest('hex')
    if (actualSha !== t.sha256) {
      errors.push(`SHA-256 mismatch for ${t.path}: manifest=${t.sha256}, disk=${actualSha}`)
    }
    if (t.format === 'docx' && (buf.length < 4 || buf[0] !== 0x50 || buf[1] !== 0x4b)) {
      errors.push(`Invalid DOCX zip signature for ${t.path}`)
    }
  }

  // Check for uncataloged files
  const allDiskFiles = walkFiles(rootDir).filter((f) => f !== 'manifest.json' && f !== 'THIRD-PARTY-NOTICES.md')
  for (const f of allDiskFiles) {
    if (!seenPaths.has(f)) errors.push(`Uncataloged file present on disk: ${f}`)
  }

  if (totalBytes > MAX_TOTAL_BYTES) {
    errors.push(`Total template bundle size ${totalBytes} exceeds budget ${MAX_TOTAL_BYTES}`)
  }

  const hasIntl = (manifest.templates || []).some((t) => t.jurisdiction === 'intl')
  const hasCn = (manifest.templates || []).some((t) => t.jurisdiction === 'cn')
  if (!hasIntl) errors.push('Catalog must include international (intl) templates')
  if (!hasCn) errors.push('Catalog must include PRC (cn) templates')

  return {
    ok: errors.length === 0,
    errors,
    count: (manifest.templates || []).length,
    totalBytes,
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const res = verifyStarterTemplatesCatalog()
  if (!res.ok) {
    console.error('Starter templates catalog verification FAILED:')
    for (const e of res.errors) console.error(' -', e)
    process.exit(1)
  }
  console.log(`Starter templates catalog OK: ${res.count} templates, ${(res.totalBytes / 1024).toFixed(1)} KB total.`)
}
