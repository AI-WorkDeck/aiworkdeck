#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// 审计 quickstart 预构建后端 fat jar 与同提交源码包的内容（dev-board#1940）：
// 列出归档内所有条目，拦截任何密钥、.env、私钥、.agent/.claude/.remember 以及源码包内不应公开的 docs/ 内部材料。
//
// 依据与排除策略：
//   1. .env*（仅放行 *.env.example）：真实 .env 含 API Key / 数据库口令 / 签名凭据。
//   2. 私钥与密钥库（*.key/*.p8/*.p12/*.pfx/*.jks/*.keystore/*.pkcs12/*.kdbx/*.ovpn、SSH 私钥、
//      .secrets/、secrets.json、credentials.json、aliyun-config.json、quickstart 运行时凭据文件）：绝不得进公开包。
//   3. *.pem：仅放行白名单公钥 trial-public-key.pem 与品牌公钥目录下的 *.pub.pem（brand/<品牌>/keys/、
//      brand/fixtures/<品牌>/keys/、jar 内 BOOT-INF/classes/brand/keys/），且校验其正文包含 BEGIN PUBLIC KEY 且不含 PRIVATE KEY。
//   4. Agent / IDE / 会话与版本库元数据（.agent/、.claude/、.remember/、.cursor/、.codex/、.quickstart/、.git/）：
//      含内部 Agent 规则与本地状态，不属于用户运行源码。
//   5. 源码包内 docs/ 仅放行公开快速体验文档（docs/getting-started.md、docs/demo.md），
//      排除 docs/dev-notes/、docs/qa/、docs/handoffs/、docs/plans/、docs/superpowers/、docs/AUDIT_* 等内部材料；
//      同时排除 deploy/、experiments/、.github/。

import { execFileSync } from 'node:child_process'
import { readdirSync, readFileSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { inflateRawSync } from 'node:zlib'

export const ALLOWED_PUBLIC_PEMS = new Set([
  'backend/src/main/resources/license/trial-public-key.pem',
  'BOOT-INF/classes/license/trial-public-key.pem',
])

// 品牌公钥（brand/<品牌>/keys/*.pub.pem，换品牌构建复制进 jar 的 BOOT-INF/classes/brand/keys/）。
export const BRAND_PUBLIC_PEM = /^(?:BOOT-INF\/classes\/brand|brand\/(?:fixtures\/)?[a-z0-9-]+)\/keys\/[A-Za-z0-9._-]+\.pub\.pem$/

export function isAllowedPublicPem(rel) {
  return ALLOWED_PUBLIC_PEMS.has(rel) || BRAND_PUBLIC_PEM.test(rel)
}

export const ALLOWED_TARBALL_DOCS = new Set([
  'docs/getting-started.md',
  'docs/demo.md',
])

const FORBIDDEN_COMMON_RULES = [
  {
    id: 'env-file',
    reason: 'real .env file may contain secrets (only .env*.example templates are allowed)',
    match: (rel) => /(^|\/)\.env($|\.)/i.test(rel) && !/\.example$/i.test(rel),
  },
  {
    id: 'private-key-ext',
    reason: 'private key, certificate store, or vault file',
    match: (rel) => /\.(key|p8|p12|pfx|jks|keystore|pkcs12|kdbx|ovpn)$/i.test(rel),
  },
  {
    id: 'ssh-key',
    reason: 'SSH key file',
    match: (rel) => /(^|\/)(id_rsa|id_dsa|id_ecdsa|id_ed25519)(\.pub)?$/i.test(rel),
  },
  {
    id: 'credential-file',
    reason: 'secret/credential or runtime auth file',
    match: (rel) => /(^|\/)(\.secrets?(\/|$)|secrets?\.json$|credentials\.json$|aliyun-config\.json$|AuthKey[^/]*\.p8$|account\.json$|session\.json$|database\.env$|admin\.env$)/i.test(rel),
  },
  {
    id: 'agent-or-runtime-dir',
    reason: 'internal agent, IDE, git, or quickstart runtime directory',
    match: (rel) => /(^|\/)\.(agent|claude|remember|cursor|codex|quickstart|git)(\/|$)/i.test(rel),
  },
]

const FORBIDDEN_TARBALL_ONLY_RULES = [
  {
    id: 'internal-docs',
    reason: 'internal docs/ material is excluded from public quickstart source tarballs (only docs/getting-started.md and docs/demo.md are allowed)',
    match: (rel) => rel.startsWith('docs/') && !rel.endsWith('/') && !ALLOWED_TARBALL_DOCS.has(rel),
  },
  {
    id: 'internal-ops-tree',
    reason: 'deployment, workflow, or experimental directory is excluded from quickstart source tarballs',
    match: (rel) => /^(deploy|experiments|\.github)\//.test(rel),
  },
]

function normalizeEntry(raw, kind) {
  let clean = String(raw || '').replace(/\\/g, '/').replace(/^\.\//, '')
  if (kind === 'source-tarball') {
    const slash = clean.indexOf('/')
    if (slash > 0) clean = clean.slice(slash + 1)
  }
  return clean
}

export function auditArchiveEntries(entries, { kind = 'jar', readContent = null } = {}) {
  const violations = []
  const normalizedList = []
  for (const rawEntry of entries) {
    if (!rawEntry || rawEntry.endsWith('/')) continue
    const rel = normalizeEntry(rawEntry, kind)
    if (!rel) continue
    normalizedList.push(rel)

    for (const rule of FORBIDDEN_COMMON_RULES) {
      if (rule.match(rel)) {
        violations.push({ entry: rawEntry, relative: rel, rule: rule.id, reason: rule.reason })
      }
    }
    if (kind === 'source-tarball') {
      for (const rule of FORBIDDEN_TARBALL_ONLY_RULES) {
        if (rule.match(rel)) {
          violations.push({ entry: rawEntry, relative: rel, rule: rule.id, reason: rule.reason })
        }
      }
    }
    if (/\.pem$/i.test(rel)) {
      if (!isAllowedPublicPem(rel)) {
        violations.push({
          entry: rawEntry,
          relative: rel,
          rule: 'unapproved-pem',
          reason: 'only allowlisted public keys (trial-public-key.pem, brand keys/*.pub.pem) may appear in packages',
        })
      } else if (typeof readContent === 'function') {
        const buf = readContent(rawEntry)
        const text = buf ? buf.toString('utf8') : ''
        if (/PRIVATE KEY/i.test(text) || !/-----BEGIN PUBLIC KEY-----/.test(text)) {
          violations.push({
            entry: rawEntry,
            relative: rel,
            rule: 'pem-contains-private-key',
            reason: 'allowlisted .pem must be a public key and must never contain PRIVATE KEY material',
          })
        }
      }
    }
  }
  return { ok: violations.length === 0, entryCount: normalizedList.length, entries: normalizedList, violations }
}

// Pure-JS ZIP Central Directory parser (no external unzip/jar binary required; works on macOS & Linux).
export function listZipEntries(zipPath) {
  const buf = readFileSync(zipPath)
  let eocd = -1
  for (let i = buf.length - 22; i >= Math.max(0, buf.length - 22 - 65536); i--) {
    if (buf.readUInt32LE(i) === 0x06054b50) {
      eocd = i
      break
    }
  }
  if (eocd < 0) throw new Error(`Invalid ZIP/JAR archive (EOCD not found): ${zipPath}`)

  let entryCount = buf.readUInt16LE(eocd + 10)
  let cdOffset = buf.readUInt32LE(eocd + 16)
  // Support ZIP64 End of Central Directory Locator for large fat JARs (>65535 entries or >4GB).
  if (entryCount === 0xffff || cdOffset === 0xffffffff) {
    const locOff = eocd - 20
    if (locOff >= 0 && buf.readUInt32LE(locOff) === 0x07064b50) {
      const z64Off = Number(buf.readBigUInt64LE(locOff + 8))
      if (buf.readUInt32LE(z64Off) === 0x06064b50) {
        entryCount = Number(buf.readBigUInt64LE(z64Off + 32))
        cdOffset = Number(buf.readBigUInt64LE(z64Off + 48))
      }
    }
  }

  const records = new Map()
  const names = []
  let off = cdOffset
  for (let i = 0; i < entryCount; i++) {
    if (off + 46 > buf.length || buf.readUInt32LE(off) !== 0x02014b50) {
      throw new Error(`Corrupt ZIP central directory at offset ${off} in ${zipPath}`)
    }
    const method = buf.readUInt16LE(off + 10)
    const compSize = buf.readUInt32LE(off + 20)
    const nameLen = buf.readUInt16LE(off + 28)
    const extraLen = buf.readUInt16LE(off + 30)
    const commentLen = buf.readUInt16LE(off + 32)
    const localHeaderOff = buf.readUInt32LE(off + 42)
    const name = buf.toString('utf8', off + 46, off + 46 + nameLen)
    names.push(name)
    records.set(name, { method, compSize, localHeaderOff })
    off += 46 + nameLen + extraLen + commentLen
  }

  const readEntry = (name) => {
    const rec = records.get(name)
    if (!rec) return null
    const lo = rec.localHeaderOff
    if (buf.readUInt32LE(lo) !== 0x04034b50) throw new Error(`Corrupt ZIP local header for ${name}`)
    const lNameLen = buf.readUInt16LE(lo + 26)
    const lExtraLen = buf.readUInt16LE(lo + 28)
    const dataStart = lo + 30 + lNameLen + lExtraLen
    const slice = buf.subarray(dataStart, dataStart + rec.compSize)
    if (rec.method === 0) return Buffer.from(slice)
    if (rec.method === 8) return inflateRawSync(slice)
    throw new Error(`Unsupported ZIP compression method ${rec.method} for ${name}`)
  }

  return { names, readEntry }
}

export function auditJarFile(jarPath) {
  const { names, readEntry } = listZipEntries(jarPath)
  return { file: jarPath, ...auditArchiveEntries(names, { kind: 'jar', readContent: readEntry }) }
}

export function auditTarGzFile(tarPath) {
  const out = execFileSync('tar', ['-tzf', tarPath], { encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 })
  const names = out.split('\n').filter(Boolean)
  const readContent = (entry) => execFileSync('tar', ['-xOzf', tarPath, entry], { maxBuffer: 1024 * 1024 })
  return { file: tarPath, ...auditArchiveEntries(names, { kind: 'source-tarball', readContent }) }
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const args = process.argv.slice(2)
  const jars = []
  const tars = []
  let verbose = false
  for (let i = 0; i < args.length; i++) {
    const a = args[i]
    if (a === '--jar' && args[i + 1]) jars.push(args[++i])
    else if (a === '--jars-dir' && args[i + 1]) {
      const dir = args[++i]
      for (const f of readdirSync(dir)) {
        if (f.endsWith('.jar')) jars.push(path.join(dir, f))
      }
    } else if (a === '--tar' && args[i + 1]) tars.push(args[++i])
    else if (a === '--verbose') verbose = true
    else {
      console.error(`Unknown argument: ${a}`)
      process.exit(2)
    }
  }
  if (!jars.length && !tars.length) {
    console.error('Usage: check-package-contents.mjs [--jar <file>] [--jars-dir <dir>] [--tar <file>] [--verbose]')
    process.exit(2)
  }

  let failed = false
  for (const jar of jars.sort()) {
    const res = auditJarFile(jar)
    console.log(`[package-audit] JAR ${path.basename(jar)}: ${res.entryCount} entries, ${res.violations.length} violations`)
    if (verbose) for (const e of res.entries) console.log(`  ${e}`)
    if (!res.ok) {
      failed = true
      for (const v of res.violations) console.error(`  FAIL [${v.rule}] ${v.entry}: ${v.reason}`)
    }
  }
  for (const tar of tars.sort()) {
    const res = auditTarGzFile(tar)
    console.log(`[package-audit] TAR ${path.basename(tar)}: ${res.entryCount} entries, ${res.violations.length} violations`)
    if (verbose) for (const e of res.entries) console.log(`  ${e}`)
    if (!res.ok) {
      failed = true
      for (const v of res.violations) console.error(`  FAIL [${v.rule}] ${v.entry}: ${v.reason}`)
    }
  }
  if (failed) process.exit(1)
}
