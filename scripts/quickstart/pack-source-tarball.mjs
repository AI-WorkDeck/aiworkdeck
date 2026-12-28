#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// 从当前 Git 提交打包 quickstart 源码包（tar.gz），并将同提交四平台预构建后端 fat jar 的
// SHA256 清单（prebuilt-backend.manifest.json）与提交号标记（source-commit.txt）生成进源码包，
// 随后执行包内容安全审计（dev-board#1940）。
//
// 信任链理由：
//   后端包 SHA256 无法在提交前写死进 Git（写入本身会改变 Git 提交号），因此由 CI 在同一提交的
//   workflow 中先构建四平台 fat jar，再将清单与提交号标记一起写入源码包；最终由交付负责人把源码包
//   的整体 SHA256 写入 GitHub 指南，形成「GitHub 指南 → 源码包 SHA256 → 源码包内清单 → 后端包 SHA256」
//   的单向信任链，杜绝只信 OSS 同桶 .sha256 的风险。

import { execFileSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, statSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { ALLOWED_TARBALL_DOCS, auditJarFile, auditTarGzFile } from './check-package-contents.mjs'
import { DEFAULT_MANIFEST_REL, SOURCE_COMMIT_REL } from './prebuilt-backend.mjs'

export const PLATFORMS = ['macosx-arm64', 'macosx-x86_64', 'linux-x86_64', 'linux-arm64']
export const DEFAULT_OSS_BASE_URL = 'https://awd-gf-demo-image.oss-cn-beijing.aliyuncs.com/demo/quickstart'

const EXCLUDED_TOP_DIRS = ['.agent', '.claude', '.remember', '.cursor', '.codex', '.quickstart', '.github', 'deploy', 'experiments']

function sha256File(filePath) {
  const hash = createHash('sha256')
  hash.update(readFileSync(filePath))
  return { sha256: hash.digest('hex'), bytes: statSync(filePath).size }
}

export function buildManifest({ commit, version, jarsDir, ossBaseUrl = DEFAULT_OSS_BASE_URL }) {
  const sha12 = commit.slice(0, 12)
  const cleanBase = ossBaseUrl.replace(/\/+$/, '')
  const platforms = {}
  for (const plat of PLATFORMS) {
    const filename = `aiworkdeck-quickstart-backend-${sha12}-${plat}.jar`
    const jarPath = path.join(jarsDir, filename)
    if (!existsSync(jarPath)) {
      throw new Error(`Missing platform backend JAR: ${jarPath}`)
    }
    const { sha256, bytes } = sha256File(jarPath)
    platforms[plat] = {
      filename,
      sha256,
      bytes,
      urls: [`${cleanBase}/sha-${sha12}/${filename}`],
    }
  }
  return {
    schemaVersion: 1,
    commit,
    sha12,
    version,
    ossPrefix: `${cleanBase}/sha-${sha12}/`,
    platforms,
  }
}

function pruneExcludedPaths(treeRoot) {
  for (const dir of EXCLUDED_TOP_DIRS) {
    rmSync(path.join(treeRoot, dir), { recursive: true, force: true })
  }
  const docsDir = path.join(treeRoot, 'docs')
  if (existsSync(docsDir)) {
    const pruneDocs = (current, relPrefix) => {
      for (const entry of readdirSync(current, { withFileTypes: true })) {
        const rel = `${relPrefix}/${entry.name}`
        const full = path.join(current, entry.name)
        if (entry.isDirectory()) {
          pruneDocs(full, rel)
          if (readdirSync(full).length === 0) rmSync(full, { recursive: true, force: true })
        } else if (!ALLOWED_TARBALL_DOCS.has(rel)) {
          rmSync(full, { force: true })
        }
      }
    }
    pruneDocs(docsDir, 'docs')
  }
}

export function packSourceTarball({
  repoRoot,
  jarsDir,
  outDir,
  ossBaseUrl = DEFAULT_OSS_BASE_URL,
  auditJars = true,
} = {}) {
  const commit = execFileSync('git', ['-C', repoRoot, 'rev-parse', 'HEAD'], { encoding: 'utf8' }).trim().toLowerCase()
  const sha12 = commit.slice(0, 12)
  const desktopPkg = JSON.parse(readFileSync(path.join(repoRoot, 'desktop/package.json'), 'utf8'))
  const version = String(desktopPkg.version || '0.0.0')

  const manifest = buildManifest({ commit, version, jarsDir, ossBaseUrl })

  if (auditJars) {
    for (const plat of PLATFORMS) {
      const jarPath = path.join(jarsDir, manifest.platforms[plat].filename)
      const res = auditJarFile(jarPath)
      if (!res.ok) {
        throw new Error(`JAR audit failed for ${jarPath}:\n${JSON.stringify(res.violations, null, 2)}`)
      }
    }
  }

  mkdirSync(outDir, { recursive: true })
  const stageParent = mkdtempSync(path.join(tmpdir(), 'awd-src-stage-'))
  const topDirName = `aiworkdeck-quickstart-${sha12}`
  const stageRoot = path.join(stageParent, topDirName)
  mkdirSync(stageRoot, { recursive: true })

  try {
    const archiveTar = path.join(stageParent, 'head.tar')
    execFileSync('git', ['-C', repoRoot, 'archive', '--format=tar', '-o', archiveTar, 'HEAD'])
    execFileSync('tar', ['-xf', archiveTar, '-C', stageRoot])
    rmSync(archiveTar, { force: true })

    pruneExcludedPaths(stageRoot)

    // Preserve the pinned LOWA engine URL from desktop-build.yml before .github/ is gone
    // so demo/tools/lowa-pin.sh and quickstart editor verification work inside release tarballs.
    const lowaPinScript = path.join(repoRoot, 'demo/tools/lowa-pin.sh')
    if (existsSync(lowaPinScript)) {
      const pinnedLowaUrl = execFileSync('/bin/bash', [lowaPinScript], { encoding: 'utf8' }).trim()
      if (pinnedLowaUrl) {
        const pinDest = path.join(stageRoot, 'scripts/quickstart/lowa-pin.txt')
        mkdirSync(path.dirname(pinDest), { recursive: true })
        writeFileSync(pinDest, `${pinnedLowaUrl}\n`, 'utf8')
      }
    }

    const manifestDest = path.join(stageRoot, DEFAULT_MANIFEST_REL)
    const commitDest = path.join(stageRoot, SOURCE_COMMIT_REL)
    mkdirSync(path.dirname(manifestDest), { recursive: true })
    writeFileSync(commitDest, `${commit}\n`, 'utf8')
    writeFileSync(manifestDest, `${JSON.stringify(manifest, null, 2)}\n`, 'utf8')

    const tarballName = `aiworkdeck-quickstart-src-${sha12}.tar.gz`
    const tarballPath = path.join(outDir, tarballName)
    execFileSync('tar', ['-czf', tarballPath, '-C', stageParent, topDirName], {
      env: { ...process.env, COPYFILE_DISABLE: '1' },
    })

    const tarAudit = auditTarGzFile(tarballPath)
    if (!tarAudit.ok) {
      rmSync(tarballPath, { force: true })
      throw new Error(`Source tarball audit failed:\n${JSON.stringify(tarAudit.violations, null, 2)}`)
    }

    const { sha256: tarballSha256, bytes: tarballBytes } = sha256File(tarballPath)
    writeFileSync(`${tarballPath}.sha256`, `${tarballSha256}  ${tarballName}\n`, 'utf8')
    writeFileSync(path.join(outDir, 'prebuilt-backend.manifest.json'), `${JSON.stringify(manifest, null, 2)}\n`, 'utf8')
    writeFileSync(
      path.join(outDir, 'build-meta.json'),
      `${JSON.stringify({ commit, sha12, version, tarball: { filename: tarballName, sha256: tarballSha256, bytes: tarballBytes }, platforms: manifest.platforms }, null, 2)}\n`,
      'utf8',
    )

    return { commit, sha12, version, manifest, tarballPath, tarballName, tarballSha256, tarballBytes, tarAudit }
  } finally {
    rmSync(stageParent, { recursive: true, force: true })
  }
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const args = process.argv.slice(2)
  let repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..')
  let jarsDir = ''
  let outDir = ''
  let ossBaseUrl = DEFAULT_OSS_BASE_URL
  for (let i = 0; i < args.length; i++) {
    const a = args[i]
    if (a === '--repo' && args[i + 1]) repoRoot = path.resolve(args[++i])
    else if (a === '--jars-dir' && args[i + 1]) jarsDir = path.resolve(args[++i])
    else if (a === '--out-dir' && args[i + 1]) outDir = path.resolve(args[++i])
    else if (a === '--oss-base-url' && args[i + 1]) ossBaseUrl = args[++i]
    else {
      console.error(`Unknown argument: ${a}`)
      process.exit(2)
    }
  }
  if (!jarsDir || !outDir) {
    console.error('Usage: pack-source-tarball.mjs --jars-dir <dir> --out-dir <dir> [--repo <dir>] [--oss-base-url <url>]')
    process.exit(2)
  }
  const res = packSourceTarball({ repoRoot, jarsDir, outDir, ossBaseUrl })
  console.log(`[pack-source] commit=${res.commit} version=${res.version}`)
  console.log(`[pack-source] tarball=${res.tarballName} bytes=${res.tarballBytes} sha256=${res.tarballSha256}`)
  console.log(`[pack-source] entries=${res.tarAudit.entryCount} violations=0`)
}
