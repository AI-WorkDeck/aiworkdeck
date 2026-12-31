// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// build-patch-assets.js — 小版本补丁产物 + 未签名 manifest（增量更新设计 §5/§9）。
//
// 在 tag 构建末尾（单个 runner）跑一次，产出：
//   <out>/patch-backend-app-<ver>.tar.gz        后端业务 jar（app.jar）
//   <out>/patch-frontend-h5-<ver>.tar.gz        h5 整包
//   <out>/patch-zetaoffice-wrapper-<ver>.tar.gz 编辑器壳层（排除 LOWA 引擎与字体）
//   <out>/manifest.json                         未签名清单，由 finalize-update-manifest.js 核对后签名
//
// 组件版本去重：与上一版 manifest 的 contentHash 相同的组件沿用旧版本号与旧
// asset URL（客户端便跳过下载）。补丁产物平台无关（业务 jar / h5 / 壳层 js
// 均不含原生二进制），mac 与 win 共用。
//
// Usage:
//   node scripts/build-patch-assets.js --version 0.11.2 \
//     --backend <app.jar> --h5 <h5 dist dir> --zeta <zetaoffice dist dir> \
//     --out <out dir> \
//     [--prev <上一版 manifest 的 URL 或本地路径>]   旁边必须有它的 .sig；首个版本不传
//
// 这一步不签名，也不接触签名私钥；签名只在发布收口那一步做。

const fs = require('fs')
const os = require('os')
const path = require('path')
const crypto = require('crypto')
const { isDeepStrictEqual } = require('util')
const { spawnSync } = require('child_process')
const https = require('https')
const http = require('http')

const { brand } = require('../main/brand')
const { parseVersion, compareVersions } = require('../main/services/overlay')
const { channelOf, isFullInstallerRelease, assertChannels } = require('./release-channel')

/**
 * Where a release file is published, one address per manifest address of the brand: a GitHub release asset, or
 * <folder>/ next to the manifest.
 */
function releaseUrls(folder, version, name) {
  return brand.update.manifestUrls.default.map((manifest) => {
    const github = GITHUB_LATEST.exec(manifest)
    return github ? `${github[1]}/releases/download/v${version}/${name}` : new URL(`${folder}/${name}`, manifest).href
  })
}
const GITHUB_LATEST = /^(https:\/\/github\.com\/[^/]+\/[^/]+)\/releases\/latest\/download\/manifest\.json$/

function releaseNotesUrl(version) {
  const github = brand.update.manifestUrls.default.map((url) => GITHUB_LATEST.exec(url)).find(Boolean)
  return github ? `${github[1]}/releases/tag/v${version}` : undefined
}

// 壳层组件排除项：LOWA 引擎与全部 CJK 字体只随大版本走（fetch-lowa-assets 烙入）。
// 字体必须按前缀排，不能只列 cjk.ttc——cjk-kai.ttf(23.6MB)/cjk-serif.otf(11.1MB)/
// cjk-fangsong.ttf(8.4MB) 曾漏网，让 v0.11.0 的壳层补丁涨到 26.9MB（业务代码仅 0.3MB）。
const zetaExcluded = (name) => name === 'lowa' || /^cjk[.-]/.test(name)

function parseArgs(argv) {
  const args = {}
  for (let i = 0; i < argv.length; i++) {
    if (argv[i].startsWith('--')) args[argv[i].slice(2)] = argv[++i]
  }
  return args
}

function fail(msg) {
  console.error(`[build-patch-assets] ${msg}`)
  process.exit(1)
}

// Windows 优先 System32 bsdtar（PATH 里的 GNU tar 会把盘符冒号当远程主机，
// 见 prepare-python-service.js / pysvc-runtime.js 同款地雷）
function tarCmd() {
  if (process.platform === 'win32') {
    const sys = process.env.SystemRoot || 'C:\\Windows'
    const bsdtar = path.join(sys, 'System32', 'tar.exe')
    if (fs.existsSync(bsdtar)) return bsdtar
    return 'tar.exe'
  }
  return 'tar'
}

function walkFiles(root, dir = root, out = []) {
  for (const en of fs.readdirSync(dir, { withFileTypes: true })) {
    const fp = path.join(dir, en.name)
    if (en.isDirectory()) walkFiles(root, fp, out)
    else if (en.isFile()) out.push(path.relative(root, fp).split(path.sep).join('/'))
  }
  return out
}

function sha256File(fp) {
  return crypto.createHash('sha256').update(fs.readFileSync(fp)).digest('hex')
}

// 组件内容指纹：对（排序后的相对路径 + 文件 sha256）再做 sha256。
// tar.gz 字节不可复现（时间戳/顺序），跨构建判等必须基于内容而非包字节。
function contentHash(dir) {
  const files = walkFiles(dir).sort()
  const h = crypto.createHash('sha256')
  for (const rel of files) {
    h.update(rel)
    h.update('\0')
    h.update(sha256File(path.join(dir, rel)))
    h.update('\n')
  }
  return h.digest('hex')
}

function makeTar(srcDir, outFile) {
  const r = spawnSync(tarCmd(), ['-czf', outFile, '-C', srcDir, '.'], { stdio: 'inherit' })
  if (r.status !== 0) fail(`tar 打包失败: ${outFile}`)
}

function fetchBytes(url) {
  return new Promise((resolve, reject) => {
    const mod = url.startsWith('http:') ? http : https
    const req = mod.get(url, { timeout: 15000 }, (res) => {
      if (res.statusCode >= 300 && res.statusCode < 400 && res.headers.location) {
        res.resume()
        return resolve(fetchBytes(new URL(res.headers.location, url).toString()))
      }
      if (res.statusCode !== 200) {
        res.resume()
        // 带上 statusCode：调用方要靠它区分"文件不存在"(404，不重试) 与"这次没拿到"(其余，重试)
        return reject(Object.assign(new Error(`HTTP ${res.statusCode}: ${url}`), { statusCode: res.statusCode }))
      }
      const chunks = []
      res.on('data', (c) => chunks.push(c))
      res.on('end', () => resolve(Buffer.concat(chunks)))
      res.on('error', reject)
    })
    req.on('timeout', () => req.destroy(new Error('timeout')))
    req.on('error', reject)
  })
}

// 读一个文件（URL 或本地路径）。不存在立刻抛错；网络抖动、超时、5xx 重试后抛错。
async function readPrevFile(address, { attempts = 3, retryDelayMs = 2000 }) {
  let lastErr = null
  for (let i = 1; i <= attempts; i++) {
    try {
      return /^https?:/.test(address) ? await fetchBytes(address) : fs.readFileSync(address)
    } catch (e) {
      if (e.statusCode === 404 || e.code === 'ENOENT') throw new Error(`${address} 不存在（只有首个版本才没有上一版，那时不传 --prev）`)
      lastErr = e
      console.warn(`[build-patch-assets] 上一版 manifest 拉取失败（第 ${i}/${attempts} 次）: ${e.message}`)
      if (i < attempts) await new Promise((r) => setTimeout(r, retryDelayMs * i))
    }
  }
  throw new Error(`上一版 manifest 拉取失败，已重试 ${attempts} 次: ${address} — ${lastErr && lastErr.message}`)
}

// 拉取上一版 manifest，先用品牌的更新公钥验签再读内容。没传 --prev（首个版本）才返回 null；
// 清单或 .sig 不存在、签名不对、schema / 品牌 / 档位不符一律炸掉构建，没有跳过的开关。
// 原因：prev 为 null 时下面的 channels 会退成 {}，latestMajor / majorDownloadPage / telemetryUrl 也全部回落
// 默认值，生成的 manifest 只剩当前大版本一条通道；
// deploy/update-mirror-sync.sh 会把它原子替换到线上，停在旧大版本的用户从此收不到增量补丁。
// 宁可让 tag 构建红着重跑，也不能悄悄发一份残缺清单。
async function loadPrevManifest(prev, { publicKey = brand.keys.update, profile = 'standard', ...retry } = {}) {
  if (!prev) return null
  const bytes = await readPrevFile(prev, retry)
  const sig = Buffer.from((await readPrevFile(`${prev}.sig`, retry)).toString('utf8').trim(), 'base64')
  if (!crypto.verify(null, bytes, publicKey, sig)) throw new Error(`上一版 manifest 签名不对: ${prev}`)
  const m = JSON.parse(bytes.toString('utf8'))
  if (!m || m.schema !== 1) throw new Error(`上一版 manifest schema 不是 1（拿到 ${m && m.schema}）: ${prev}`)
  // 与客户端同一口径（update-service.js）：默认品牌不写 brand，标准版不写 profile
  if (m.brand ? m.brand !== brand.id : !brand.isDefault) throw new Error(`上一版 manifest 的品牌是 ${m.brand || '（没写）'}，不是 ${brand.id}: ${prev}`)
  if ((m.profile || 'standard') !== profile) throw new Error(`上一版 manifest 的档位是 ${m.profile || 'standard'}，不是 ${profile}: ${prev}`)
  return m
}

const COMPONENTS = ['backend-app', 'frontend-h5', 'zetaoffice-wrapper']

// 签名前核对新清单里每个补丁的来历：本版的，就是 dir 里本次产出的那个文件；其余的，和已验过签名的上一版清单
// 一字不差；三个组件各有且只有一个。多出来的、少掉的、对不上的都抛错。
function checkOrigins(manifest, { version, major, dir, prev }) {
  const { [major]: channel, ...others } = manifest.channels
  const { [major]: channelBefore, ...othersBefore } = (prev && prev.channels) || {}
  const newer = Object.values((prev && prev.channels) || {}).map((c) => c.latest).find((v) => compareVersions(v, version) >= 0)
  if (newer) throw new Error(`上一版清单里已经有 ${newer}，${version} 必须更高`)
  for (const key of new Set([...Object.keys(others), ...Object.keys(othersBefore)])) {
    if (!isDeepStrictEqual(others[key], othersBefore[key])) throw new Error(`清单里 ${key} 通道和上一版不一致`)
  }
  const files = new Set(fs.readdirSync(dir).filter((name) => /^patch-.*\.tar\.gz$/.test(name)))
  for (const c of channel.components || []) {
    const name = `patch-${c.name}-${version}.tar.gz`
    if (c.version === version && files.delete(name)) {
      const file = path.join(dir, name)
      if (c.size !== fs.statSync(file).size || c.sha256 !== sha256File(file) || !isDeepStrictEqual(c.urls, releaseUrls('assets', version, name))) throw new Error(`清单里的 ${c.name} ${c.version} 和本次产出的 ${name} 不一致`)
    } else if (!((channelBefore && channelBefore.components) || []).some((before) => isDeepStrictEqual(before, c))) {
      throw new Error(`清单里的 ${c.name} ${c.version} 既不是本次产出，也不在上一版里`)
    }
  }
  if (files.size) throw new Error(`本次产出的 ${[...files].join('、')} 不在清单里`)
  const names = (channel.components || []).map((c) => c.name).sort()
  if (!isDeepStrictEqual(names, COMPONENTS)) throw new Error(`清单的组件应当是 ${COMPONENTS.join('、')} 各一个，实际是 ${names.join('、') || '空的'}`)
}

// 清单里除组件以外的内容全部由版本号、品牌、上一版清单和这几个参数决定；收口时用同一个函数再算一遍来核对。
function buildManifest({ version, components, prev, generatedAt, profile, installed }) {
  const major = channelOf(version)
  // latestMajor 单调不降：本次发布的大版本与上一版记录取大者
  let latestMajor = major
  if (prev && prev.latestMajor) {
    const [pa, pb] = prev.latestMajor.split('.').map(Number)
    const [ma, mb] = major.split('.').map(Number)
    if (pa > ma || (pa === ma && pb > mb)) latestMajor = prev.latestMajor
  }
  return {
    schema: 1,
    ...(brand.isDefault ? {} : { brand: brand.id }),
    ...(profile ? { profile } : {}), // absent = standard, as every client reads it
    generatedAt,
    latestMajor,
    majorDownloadPage: (prev && prev.majorDownloadPage) || brand.update.majorDownloadPage,
    ...(prev && prev.telemetryUrl ? { telemetryUrl: prev.telemetryUrl } : {}),
    channels: {
      ...((prev && prev.channels) || {}),
      [major]: {
        latest: version,
        ...(installed ? { installed } : {}), // from make-update-feed.mjs, which compares it next time
        notes: releaseNotesUrl(version),
        components
      }
    }
  }
}

async function main() {
  const args = parseArgs(process.argv.slice(2))
  for (const k of ['version', 'backend', 'h5', 'zeta', 'out']) {
    if (!args[k]) fail(`缺少 --${k}`)
  }
  if (!brand.update.enabled) fail(`brand "${brand.id}" has update.enabled false: its apps never ask for updates`)
  const version = args.version
  const m = parseVersion(version)
  if (!m) fail(`版本号不合法: ${version}`)
  // Normally X.Y; a registered full-installer release (release-channel.js) goes into a newer channel
  const major = channelOf(version)
  if (isFullInstallerRelease(version)) console.log(`[build-patch-assets] ${version} ships as a full installer in channel ${major}`)

  // Reject stale/copied frontend output before producing any patch.
  require('../../frontend/scripts/check-vue-shared.cjs').checkVueSharedDist(path.resolve(args.h5))

  const outDir = path.resolve(args.out)
  fs.rmSync(outDir, { recursive: true, force: true })
  fs.mkdirSync(outDir, { recursive: true })

  // --- 组装三个组件的暂存目录 ------------------------------------------------
  const work = fs.mkdtempSync(path.join(os.tmpdir(), 'patch-assets-'))
  const stage = {}

  // backend-app：单文件 app.jar
  if (!fs.existsSync(args.backend)) fail(`app.jar 不存在: ${args.backend}`)
  stage['backend-app'] = path.join(work, 'backend-app')
  fs.mkdirSync(stage['backend-app'], { recursive: true })
  fs.copyFileSync(args.backend, path.join(stage['backend-app'], 'app.jar'))

  // frontend-h5：整目录
  if (!fs.existsSync(path.join(args.h5, 'index.html'))) fail(`h5 目录不完整（缺 index.html）: ${args.h5}`)
  stage['frontend-h5'] = path.resolve(args.h5)

  // zetaoffice-wrapper：壳层文件（排除引擎）
  stage['zetaoffice-wrapper'] = path.join(work, 'zetaoffice-wrapper')
  fs.mkdirSync(stage['zetaoffice-wrapper'], { recursive: true })
  for (const en of fs.readdirSync(args.zeta, { withFileTypes: true })) {
    if (zetaExcluded(en.name)) continue
    fs.cpSync(path.join(args.zeta, en.name), path.join(stage['zetaoffice-wrapper'], en.name), { recursive: true })
  }

  // --- 与上一版 manifest 做内容级去重 ---------------------------------------
  const prev = await loadPrevManifest(args.prev, { profile: args.profile })
  const prevComponents = new Map()
  if (prev && prev.channels && prev.channels[major]) {
    for (const c of prev.channels[major].components || []) prevComponents.set(c.name, c)
  }

  const components = []
  for (const [name, dir] of Object.entries(stage)) {
    const hash = contentHash(dir)
    const prevComp = prevComponents.get(name)
    if (prevComp && prevComp.contentHash === hash) {
      console.log(`[build-patch-assets] ${name} 内容未变，沿用 ${prevComp.version}`)
      components.push(prevComp)
      continue
    }
    const assetName = `patch-${name}-${version}.tar.gz`
    const assetPath = path.join(outDir, assetName)
    makeTar(dir, assetPath)
    const st = fs.statSync(assetPath)
    components.push({
      name,
      version,
      sha256: sha256File(assetPath),
      size: st.size,
      contentHash: hash,
      urls: releaseUrls('assets', version, assetName)
    })
    console.log(`[build-patch-assets] ${name} -> ${assetName} (${(st.size / 1048576).toFixed(1)}MB)`)
  }

  // --- 体积自检 --------------------------------------------------------------
  // 补丁的全部意义就是小。任何一次"大文件漏进排除规则"（v0.11.0 的 LOWA 引擎与
  // CJK 字体）都会静默把补丁涨成几十 MB，用户侧只会表现为"更新有点慢"而不会
  // 报错——所以在产出时就炸，别等用户发现。
  // backend-app sits at 10.6MB in 0.97.0 (organic growth from 0.95.1's 7.999MB and 0.96.0's 8.87MB), so 10 caught normal growth.
  // 15 still catches a stray large file (LOWA engine, CJK fonts add tens of MB).
  const MAX_COMPONENT_MB = 15
  const oversized = components.filter((c) => c.size > MAX_COMPONENT_MB * 1048576)
  if (oversized.length && !process.env.ALLOW_LARGE_PATCH) {
    console.error('[build-patch-assets] 补丁组件体积异常（多半是大文件漏进了排除规则）：')
    for (const c of oversized) console.error(`  ${c.name}: ${(c.size / 1048576).toFixed(1)}MB > ${MAX_COMPONENT_MB}MB`)
    fail('确认体积合理后可用 ALLOW_LARGE_PATCH=1 放行')
  }

  // --- 生成 manifest（未签名）------------------------------------------------
  const manifest = buildManifest({ version, components, prev, generatedAt: new Date().toISOString(), profile: args.profile, installed: args.installed && JSON.parse(args.installed) })
  assertChannels(manifest)
  const manifestBytes = Buffer.from(JSON.stringify(manifest, null, 2))
  checkOrigins(JSON.parse(manifestBytes), { version, major, dir: outDir, prev })
  fs.writeFileSync(path.join(outDir, 'manifest.json'), manifestBytes)
  fs.rmSync(work, { recursive: true, force: true })
  console.log(`[build-patch-assets] done: ${outDir}`)
}

// CLI 入口只在直接执行本文件时跑；被 require() 当模块用时（单测）只取函数。
if (require.main === module) {
  main().catch((e) => fail(e.stack || String(e)))
}

module.exports = { zetaExcluded, loadPrevManifest, checkOrigins, buildManifest, releaseUrls, releaseNotesUrl }
