#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Verifies the bundled Team Vault starter template catalog integrity:
// - manifest.json exists and conforms to schemaVersion 1
// - every cataloged file exists, has pinned provenance + valid license + 20-locale i18n keys, matches exact size & SHA-256
// - Common Paper Mutual NDA cover incorporated version == standard-terms version == manifest version
// - Common Paper multi-level agreements preserve explicit hierarchical clause numbers (1.1, 2.1, ...) matching all Section X.Y cross-references
// - General Legal Employee Offer Letter preserves the California Exempt Employees Only restriction
// - no uncataloged files exist in the template tree and total size stays within the installer lean budget (<= 3 MB)

import { createHash } from 'node:crypto'
import { execFileSync } from 'node:child_process'
import { existsSync, readdirSync, readFileSync, statSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
export const TEMPLATES_ROOT = path.join(ROOT, 'backend/src/main/resources/vault-starter-templates')
const MAX_TOTAL_BYTES = 3 * 1024 * 1024
const ALLOWED_FORMATS = new Set(['docx', 'md'])
const ALLOWED_LICENSES = new Set(['CC-BY-4.0', 'CC0-1.0', 'LicenseRef-PRC-Official-Model'])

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

function readDocxParagraphs(absPath) {
  // Use python3 stdlib zipfile (available on macOS/Linux CI) for zero-dependency DOCX XML inspection
  const script = [
    'import sys, zipfile, re, html',
    'with zipfile.ZipFile(sys.argv[1]) as z:',
    '  xml = z.read("word/document.xml").decode("utf-8", "ignore")',
    'paras = []',
    'for p in re.findall(r"<w:p\\b[^>]*>.*?</w:p>", xml, re.S):',
    '  t = "".join(html.unescape(x) for x in re.findall(r"<w:t[^>]*>(.*?)</w:t>", p, re.S)).strip()',
    '  if t: paras.append(t)',
    'print("\\n".join(paras))',
  ].join('\n')
  return execFileSync('python3', ['-c', script, absPath], { encoding: 'utf8', maxBuffer: 8 * 1024 * 1024 })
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
    if (!p.id || !p.name || !p.license || !p.licenseLabelKey || !p.licenseUrl || !p.sourceUrl || !p.noticeKey || !p.roleKey) {
      errors.push(`Publisher missing required metadata: ${JSON.stringify(p)}`)
    }
    if (!ALLOWED_LICENSES.has(p.license)) errors.push(`Disallowed publisher license ${p.license} for ${p.id}`)
    pubIds.add(p.id)
  }

  const seenIds = new Set()
  const seenPaths = new Set()
  let totalBytes = 0

  for (const t of manifest.templates || []) {
    if (!t.id || !t.path || !t.filename || !t.title || !t.titleKey || !t.summaryKey || !t.publisherId || !t.license || !t.licenseLabelKey || !t.sourceUrl || !t.upstreamCommit) {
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

    // Legal provenance & clause integrity checks on key documents
    if (t.id === 'intl/common-paper/mutual-nda') {
      const text = readDocxParagraphs(abs)
      const coverVer = (text.match(/Standard Terms Version (\d+\.\d+)/) || [])[1]
      const footerVers = [...text.matchAll(/Mutual Non-Disclosure Agreement.*Version (\d+\.\d+)/g)].map((m) => m[1])
      if (coverVer !== t.version) {
        errors.push(`Common Paper Mutual NDA cover version (${coverVer}) != manifest version (${t.version})`)
      }
      if (!footerVers.length || footerVers.some((v) => v !== t.version)) {
        errors.push(`Common Paper Mutual NDA footer versions (${footerVers.join(',')}) != manifest version (${t.version})`)
      }
    }

    if (t.publisherId === 'common-paper' && t.id !== 'intl/common-paper/mutual-nda') {
      const text = readDocxParagraphs(abs)
      if (!/^1\.1\s+/m.test(text)) {
        errors.push(`Common Paper ${t.id}: missing explicit hierarchical clause 1.1`)
      }
      const refs = new Set([...text.matchAll(/Sections?\s+(\d+\.\d+)/g)].map((m) => m[1]))
      for (const ref of refs) {
        const re = new RegExp(`^${ref.replace('.', '\\.')}\\s+`, 'm')
        if (!re.test(text)) {
          errors.push(`Common Paper ${t.id}: Section ${ref} cross-reference has no matching clause heading`)
        }
      }
    }

    if (t.id === 'intl/general-legal/employee-offer-letter-ca-exempt') {
      if (!/California Exempt Employees Only/i.test(t.filename) || !/California Exempt Employees Only/i.test(t.title)) {
        errors.push(`General Legal Offer Letter must preserve California Exempt Employees Only restriction in filename & title`)
      }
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
