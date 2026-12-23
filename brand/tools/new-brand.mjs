#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Makes a new brand folder. Everything that follows from the id and the domain is filled in; every value that somebody
// has to look up or decide becomes "TODO <what it is and where to get it>", which validate.mjs --draft lists.
// The private halves of the two key pairs go to a second folder, <folder>-private, never into the brand folder.

import crypto from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import { pathToFileURL } from 'node:url'
import { parseArgs } from 'node:util'
import { KIT_DIR } from './lib/brand.mjs'

const USAGE = `用法：node brand/tools/new-brand.mjs <新文件夹> --id <英文代号> --domain <域名> --name-zh <中文产品名> --name-en <英文产品名> \\
        --company-zh <公司中文全称> --company-en <公司英文全称> [--email <客服邮箱>]
例：  node brand/tools/new-brand.mjs ~/brand-qinghe --id qinghe --domain qinghe-law.example --name-zh 青禾案头 --name-en "Qinghe Desk" \\
        --company-zh 青禾法律科技有限公司 --company-en "Qinghe Legal Technology Ltd"`

/** Three ports a machine is unlikely to use, the same for everybody who builds this brand. */
export function portsFor(id) {
  const start = 21000 + (crypto.createHash('sha256').update(id).digest().readUInt16BE(0) % 9000)
  return [start, start + 100, start + 200]
}

export function newBrand({ id, domain, nameZh, nameEn, companyZh, companyEn, email = `support@${domain}` }) {
  const ascii = nameEn.replace(/[^A-Za-z0-9]/g, '')
  const reversed = domain.split('.').reverse().join('.').replace(/-/g, '')
  const www = `https://www.${domain}`
  const cloud = `https://addin.${domain}`
  return {
    schemaVersion: 1,
    id,
    name: { full: nameZh, short: nameZh, ascii, locales: { 'en-US': { full: nameEn, short: nameEn } } },
    company: {
      legalName: { zh: companyZh, en: companyEn },
      shortName: { zh: companyZh, en: companyEn },
      copyrightHolder: companyEn,
      registrationNo: 'TODO 统一社会信用代码：营业执照上的 18 位代码',
      registrationLabel: { zh: '统一社会信用代码', en: 'Unified Social Credit Code' },
      registeredAddress: { zh: 'TODO 注册地址：营业执照上的住所', en: 'TODO 注册地址的英文写法' },
    },
    contact: { supportEmail: email },
    sites: {
      default: 'cn',
      cn: {
        enabled: true,
        displayName: { zh: nameZh, en: nameEn },
        contactEmail: email,
        web: { origin: www, aliases: [`https://${domain}`] },
        hosts: {
          account: www,
          registry: `${www}/api/registry`,
          telemetry: `${www}/api/telemetry`,
          packs: [`${www}/plugin-packs`],
          accountPage: `${www}/zh/account`,
          cloudBackend: cloud,
          feedbackIngest: `${cloud}/api/feedback/ingest`,
          caseLibrary: `https://case.${domain}`,
          downloads: www,
        },
        filing: { icp: 'TODO 网站备案号：工信部备案系统或云服务商备案后台' },
        legal: {
          textsDir: 'legal/cn',
          forum: { zh: 'TODO 争议解决机构：由律师定', en: 'TODO 争议解决机构的英文名' },
          governingLaw: { zh: '中华人民共和国内地法律', en: 'the laws of mainland China' },
          crossBorderConsent: true,
        },
      },
    },
    update: {
      enabled: true,
      manifestUrls: { default: [`${www}/update/desktop/manifest.json`] },
      publicKey: 'keys/update.pub.pem',
      majorDownloadPage: www,
    },
    trust: { registryKeys: ['keys/registry.pub.pem'], trialCodeKey: null },
    ids: {
      dataDirName: `.${id}`,
      ports: portsFor(id),
      urlScheme: null,
      documentAiAuthor: `${nameZh} AI`,
      totpIssuer: nameZh,
      desktop: { appId: `${reversed}.${id}.desktop`, packageName: `${id}-desktop`, winProgId: `${reversed}.${id}.desktop.Document`, artifactBaseName: nameEn.trim().replace(/[^A-Za-z0-9]+/g, '-') },
      office: { addinId: crypto.randomUUID(), wpsAddinName: id },
      ios: { teamId: 'TODO 苹果 Team ID：developer.apple.com 账户页「会员资格」里的 10 位代码', bundleId: `${reversed}.${id}.mobile` },
      android: { applicationIdCn: `${reversed}.${id}.mobile.cn`, wxpayAppId: '', signingKeyAlias: id },
      miniprogram: { appId: 'TODO 小程序 AppID：微信公众平台「开发管理 > 开发设置」，wx 开头' },
    },
    messaging: {
      sms: { signName: 'TODO 短信签名：短信服务控制台里审核通过的签名', templateCode: 'TODO 短信模板编号：验证码模板，SMS_ 开头' },
      mail: { fromName: nameZh },
    },
    assets: {
      logo: { mark: 'logo/mark.png', lockup: 'logo/lockup.png' },
      appIcon: { desktop: 'logo/app-icon-desktop.png', mobile: 'logo/app-icon-mobile.png', androidForeground: 'logo/android-foreground.png', androidBackground: '#3B5473', office: 'logo/app-icon-office.png' },
    },
    features: {
      // Parts that the desktop app would download later. A server set up with awd-host.sh does not have them.
      buildProfile: 'standard', excludeServices: ['pptx-service', 'mineru-service', 'kokoro-service'], excludePacks: ['litigation-visual'], locales: ['zh-CN', 'en-US'], darkMode: false, trialCodes: false, donations: false, openSourceCards: false,
      marketingContent: 'none', baoqingtianRechargeHint: false, baoqingtianPointsBilling: false,
    },
  }
}

/** Placeholder colours for dark mode, in the tone of the light ones, so that dark mode is one switch (features.darkMode). */
const DARK = {
  bg: '#17191C', surface: '#1E2125', 'surface-2': '#272B2F', 'surface-3': '#33373B', canvas: '#111316',
  text: '#E8EAED', 'text-2': '#B9BDC2', 'text-3': '#A4A9AF', 'text-on-accent': '#FFFFFF', 'text-on-mint': '#101C2C',
  'border-subtle': '#272B2F', border: '#393E44', 'border-strong': '#4F555C',
  accent: '#4C719F', 'accent-hover': '#5278A8', 'accent-text': '#A3B8D0', 'accent-soft': 'rgba(120, 150, 185, 0.16)', 'accent-wash': 'rgba(120, 150, 185, 0.07)',
  mint: '#98A4AF', bamboo: '#98A4AF', gold: '#CCCA88', 'gold-line': '#807E55', 'gold-text': '#CCCA88', 'gold-soft': 'rgba(204, 202, 136, 0.13)',
  danger: '#BC6E38', 'danger-text': '#E29969', 'danger-soft': 'rgba(154, 92, 51, 0.16)', warning: '#B0A92A', 'warning-text': '#C6BF27', 'warning-soft': 'rgba(152, 144, 36, 0.15)',
  info: '#6C84B0', 'info-text': '#9FAFCD', 'info-soft': 'rgba(66, 87, 127, 0.18)',
  overlay: 'rgba(0, 0, 0, 0.6)', glass: 'rgba(30, 33, 37, 0.74)', 'glass-border': 'rgba(255, 255, 255, 0.10)',
  'halo-1': 'rgba(255, 255, 255, 0.045)', 'halo-2': 'rgba(255, 255, 255, 0)', 'halo-page': '#1B1E21',
  'shadow-sm': '0 1px 2px rgba(0, 0, 0, 0.4)', 'shadow-md': '0 4px 16px rgba(0, 0, 0, 0.45)', 'shadow-lg': '0 12px 32px rgba(0, 0, 0, 0.55)',
}

/** Writes the folder and the private keys. Refuses to touch anything that exists. */
export function writeBrand(dir, values) {
  const privateDir = `${dir}-private`
  for (const d of [dir, privateDir]) if (fs.existsSync(d)) throw new Error(`${d} 已经存在，不覆盖`)
  // Colours, fonts, corner radii and placeholder pictures of the made-up one-site brand: a draft build works from the start.
  const model = path.join(KIT_DIR, 'fixtures', 'onesite')
  for (const item of ['palette.json', 'theme.json', 'copy.json', 'logo']) fs.cpSync(path.join(model, item), path.join(dir, item), { recursive: true })
  const json = (name, value) => fs.writeFileSync(path.join(dir, name), JSON.stringify(value, null, 2) + '\n')
  json('brand.json', newBrand(values))
  const palette = JSON.parse(fs.readFileSync(path.join(dir, 'palette.json'), 'utf8'))
  palette.roles.dark = DARK
  json('palette.json', palette)
  const copy = JSON.parse(fs.readFileSync(path.join(dir, 'copy.json'), 'utf8'))
  copy.name = `${values.nameEn} brand copy`
  copy.copy.edition = { zh: 'TODO 版本说明：产品名旁边的几个字，如「专业版」', en: 'TODO 版本说明的英文' }
  copy.copy.tagline = { zh: 'TODO 口号：登录页的大字，一句话', en: 'TODO 口号的英文', accent: { zh: 'TODO 口号最后要变色的几个字，必须和口号的结尾一样', en: 'TODO 英文口号最后要变色的词' } }
  copy.copy.lead = { zh: 'TODO 口号下面的一两句说明', en: 'TODO 说明的英文' }
  copy.copy.sourcesCaption = { zh: '各类工作材料，集中在一处', en: 'All kinds of work, in one place' }
  copy.copy.valueStatement = { zh: 'TODO 登录页底部的一句话：产品能帮用户做什么', en: 'TODO 这句话的英文' }
  json('copy.json', copy)
  const legal = path.join(dir, 'legal', 'cn', 'zh-CN')
  fs.mkdirSync(legal, { recursive: true })
  for (const [name, title] of [['terms', '服务条款'], ['privacy', '隐私政策']]) {
    fs.writeFileSync(path.join(legal, `${name}.md`), `TODO ${title}：换成你自己的正文，由律师定稿。写好后删掉这一行。\n\n# [[brand]] ${title}\n\n[[company]]，联系邮箱 [[support.email]]。\n\n## 第一节的标题\n\n正文。段落之间空一行。\n\n- 列表的一项\n`)
  }
  fs.mkdirSync(path.join(dir, 'keys'))
  fs.mkdirSync(privateDir, { mode: 0o700 })
  for (const name of ['update', 'registry']) {
    const { publicKey, privateKey } = crypto.generateKeyPairSync('ed25519')
    fs.writeFileSync(path.join(dir, 'keys', `${name}.pub.pem`), publicKey.export({ type: 'spki', format: 'pem' }))
    fs.writeFileSync(path.join(privateDir, `${name}.key`), privateKey.export({ type: 'pkcs8', format: 'pem' }), { mode: 0o600 })
  }
  return privateDir
}

function main() {
  const option = { type: 'string' }
  let args
  try {
    args = parseArgs({ allowPositionals: true, options: { id: option, domain: option, 'name-zh': option, 'name-en': option, 'company-zh': option, 'company-en': option, email: option } })
  } catch (e) { console.error(`${e.message}\n${USAGE}`); process.exit(2) }
  const v = args.values
  const missing = ['id', 'domain', 'name-zh', 'name-en', 'company-zh', 'company-en'].filter((k) => !v[k])
  if (args.positionals.length !== 1 || missing.length) { console.error(`${missing.length ? `缺少：--${missing.join(' --')}\n` : ''}${USAGE}`); process.exit(2) }
  if (!/^[a-z][a-z0-9]{1,30}$/.test(v.id)) { console.error('--id 只能用小写字母和数字，以字母开头'); process.exit(2) }
  if (!/^([a-z0-9-]+\.)+[a-z]{2,}$/.test(v.domain) || v.domain.startsWith('www.')) { console.error('--domain 写主域名，不带 https:// 和 www.，例如 qinghe-law.example'); process.exit(2) }
  const dir = path.resolve(args.positionals[0])
  let privateDir
  try {
    privateDir = writeBrand(dir, { id: v.id, domain: v.domain, nameZh: v['name-zh'], nameEn: v['name-en'], companyZh: v['company-zh'], companyEn: v['company-en'], email: v.email })
  } catch (e) { console.error(`错误：${e.message}`); process.exit(1) }
  console.log(`品牌文件夹：${dir}
私钥：      ${privateDir}（离线保存；不要放进任何代码仓）
下一步：    node brand/tools/validate.mjs --draft ${dir}`)
}

if (process.argv[1] && import.meta.url === pathToFileURL(fs.realpathSync(process.argv[1])).href) main()
