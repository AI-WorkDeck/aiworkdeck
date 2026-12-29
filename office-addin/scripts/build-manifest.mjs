#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * 生产部署产物生成器（仅用 node 内置模块，无新依赖）：
 * 1. 把 manifest.xml 模板里的开发态 URL（https://localhost:3000）整体替换为部署地址，
 *    并按品牌（AWD_BRAND_DIR，缺省为默认品牌）填入产品名、加载项 id 与图标；
 * 2. 若 dist/ 存在（先跑 npm run build），把 dist 整体拷入输出目录，得到可直接
 *    上传托管的完整目录（页面 + 图标 + manifest）；
 * 3. --china：世纪互联（21Vianet）运营的中国版 Microsoft 365 环境要求 office.js
 *    从其专属 CDN 加载，替换输出目录中 taskpane.html 的 office.js 地址。
 *    dev 流程不受影响（源文件 taskpane.html 始终指向全球版 CDN）。
 * 4. 官网地址（SupportUrl / GetStarted.LearnMoreUrl）按托管地址的 host 派生：
 *    brand.json 里 hosts.cloudBackend 是这个 host 的站点。这两个链接会出现在 Office 的加载项信息面板里，
 *    是用户直接点得到的位置——国际站的插件挂着国内中文站是品牌串台（2026-08-29 实测）。
 *
 * 用法：
 *   node scripts/build-manifest.mjs [--url https://addin.yourfirm.com] [--china]
 *                                   [--brand-url https://yourfirm.com] [--out dist-deploy]
 *   不给 --url（或环境变量 ADDIN_BASE_URL）就用品牌默认站点的 <hosts.cloudBackend>/office-addin。
 *   开发态清单：--url https://localhost:3000 --out dist-dev
 *
 * 校验：npx office-addin-manifest validate <out>/manifest.xml
 */
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { enabledSites, resolveTokens, tokenValues } from '../../brand/tools/lib/brand.mjs'
import { loaded } from '../brand.mjs'
import { rewriteXml } from '../xml.mjs'

const DEV_BASE_URL = 'https://localhost:3000'
const GLOBAL_OFFICE_JS = 'https://appsforoffice.microsoft.com/lib/1/hosted/office.js'
const CHINA_OFFICE_JS = 'https://appsforoffice.cdn.partner.office365.cn/appsforoffice/lib/1/hosted/office.js'

const rootDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')

/**
 * Pure manifest renderer shared by `build-manifest.mjs` and desktop build bundling
 * (`desktop/scripts/prepare-office-addin-manifests.mjs`).
 */
export function renderManifestXml({ manifestSrc, loaded: brandLoaded = loaded, baseUrl, brandUrl = '' }) {
  const sites = enabledSites(brandLoaded).map((id) => brandLoaded.brand.sites[id])
  const webByAddinHost = Object.fromEntries(sites.map((site) => [new URL(site.hosts.cloudBackend).host, site.web.origin]))
  const defaultWeb = sites[0].web.origin

  const normalizedBase = String(baseUrl || `${sites[0].hosts.cloudBackend}/office-addin`).trim().replace(/\/+$/, '')
  if (!/^https:\/\/[^\s/]+/.test(normalizedBase)) {
    throw new Error(`部署地址必须是 https origin（Office 只加载 https 任务窗格页面）：${normalizedBase}`)
  }

  const addinHost = new URL(normalizedBase).host
  const webUrl = String(brandUrl || webByAddinHost[addinHost] || '').trim().replace(/\/+$/, '')
  if (webUrl && !/^https:\/\/[^\s/]+/.test(webUrl)) {
    throw new Error(`官网地址必须是 https origin：${webUrl}`)
  }

  if (!manifestSrc.includes(DEV_BASE_URL)) {
    throw new Error(`manifest.xml 中未找到开发态地址 ${DEV_BASE_URL}，模板可能已被改动`)
  }
  const addinOrigin = new URL(normalizedBase).origin
  const values = { '{{addinId}}': brandLoaded.brand.ids.office.addinId, '{{webOrigin}}': webUrl || defaultWeb }
  let appDomains = 0
  const xml = rewriteXml(manifestSrc, (value, { element, attributes }) => {
    // AppDomain 只能是 origin（scheme + host），不能带路径：Partner Center 的包校验对
    // 带路径的地址直接报 "Invalid Manifest AppDomain Urls"（2026-09-16 提交实测）
    if (element === 'AppDomain' && value.trim() === DEV_BASE_URL) {
      appDomains += 1
      return addinOrigin
    }
    const filled = value.replaceAll(DEV_BASE_URL, () => normalizedBase).replace(/\{\{\w+\}\}/g, (key) => {
      if (!(key in values)) throw new Error(`manifest.xml 里的 ${key} 没有对应的品牌值`)
      return values[key]
    })
    // 每个 Override 用它自己语言的产品名，其余位置用清单的 DefaultLocale（zh-CN）
    return resolveTokens(filled, tokenValues(brandLoaded, attributes.Locale || 'zh-CN'))
  })
  if (appDomains !== 1) throw new Error(`AppDomain 未收口为 origin：期望一处 ${addinOrigin}`)

  return {
    xml,
    baseUrl: normalizedBase,
    webUrl: webUrl || defaultWeb,
    knownHost: Boolean(webUrl),
    addinHost,
    defaultWeb,
  }
}

function parseArgs(argv) {
  const args = { url: process.env.ADDIN_BASE_URL || '', china: false, out: 'dist-deploy', brandUrl: '' }
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i]
    if (a === '--url') args.url = argv[++i] || ''
    else if (a === '--china') args.china = true
    else if (a === '--brand-url') args.brandUrl = argv[++i] || ''
    else if (a === '--out') args.out = argv[++i] || args.out
    else if (a === '--help' || a === '-h') args.help = true
    else {
      console.error(`未知参数：${a}`)
      args.help = true
    }
  }
  return args
}

function fail(message) {
  console.error(`[build-manifest] ${message}`)
  process.exit(1)
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const args = parseArgs(process.argv.slice(2))
  if (args.help) {
    console.log('用法：node scripts/build-manifest.mjs [--url https://addin.yourfirm.com] [--china] [--out dist-deploy]')
    process.exit(args.help === true && process.argv.length > 2 ? 1 : 0)
  }

  const outDir = path.resolve(rootDir, args.out)
  fs.mkdirSync(outDir, { recursive: true })

  // 1. manifest：由 rewriteXml 逐个值改写并按所在位置编码，产品名与地址里有什么字符都仍是合法 XML
  const manifestSrc = fs.readFileSync(path.join(rootDir, 'manifest.xml'), 'utf8')
  let rendered
  try {
    rendered = renderManifestXml({ manifestSrc, loaded, baseUrl: args.url, brandUrl: args.brandUrl })
  } catch (err) {
    fail(err.message)
  }
  if (!rendered.knownHost) {
    console.warn(`[build-manifest] 警告：${rendered.addinHost} 不是品牌的插件主站，SupportUrl/LearnMoreUrl 用 ${rendered.defaultWeb}（需要的话用 --brand-url 指定）`)
  }

  fs.writeFileSync(path.join(outDir, 'manifest.xml'), rendered.xml)
  console.log(`[build-manifest] manifest.xml -> ${path.relative(rootDir, outDir)}/manifest.xml（品牌: ${loaded.id}，URL: ${rendered.baseUrl}，官网: ${rendered.webUrl}）`)

  // 2. dist：拷入输出目录，得到完整可托管产物
  const distDir = path.join(rootDir, 'dist')
  if (fs.existsSync(path.join(distDir, 'taskpane.html'))) {
    fs.cpSync(distDir, outDir, { recursive: true })
    console.log(`[build-manifest] dist/ 已拷入 ${path.relative(rootDir, outDir)}/`)
  } else {
    console.warn('[build-manifest] 警告：dist/taskpane.html 不存在（未跑 npm run build？），仅生成 manifest')
  }

  // 3. 世纪互联变体：替换输出目录中 taskpane.html 的 office.js CDN
  if (args.china) {
    const pagePath = path.join(outDir, 'taskpane.html')
    if (!fs.existsSync(pagePath)) {
      fail('--china 需要输出目录中存在 taskpane.html（先跑 npm run build）')
    }
    const page = fs.readFileSync(pagePath, 'utf8')
    if (!page.includes(GLOBAL_OFFICE_JS)) {
      fail('taskpane.html 中未找到全球版 office.js CDN 地址，模板可能已被改动')
    }
    fs.writeFileSync(pagePath, page.split(GLOBAL_OFFICE_JS).join(CHINA_OFFICE_JS))
    console.log('[build-manifest] 世纪互联变体：office.js CDN 已替换为 partner.office365.cn')
  }

  console.log('[build-manifest] 完成。校验：npx office-addin-manifest validate ' +
    path.relative(rootDir, path.join(outDir, 'manifest.xml')))
}
