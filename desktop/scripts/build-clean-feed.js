// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// build-clean-feed.js — 洁净版更新清单（dev-board#1941）。
//
// 清单只说一件事：「<version> 是最新版」，<version> 必须是 X.Y.0。不带任何补丁组件和安装包（洁净版安装包按客户
// 单独交付，不上公开镜像和下载页）。profile:"clean" 在签名内容里：公开版拒收这份清单，
// 洁净版也拒收公开版清单。签名用现有发版私钥，只在 CI 里做（clean-update-feed.yml）。
//
//   node desktop/scripts/build-clean-feed.js --version 0.98.0 --out <dir>
//   env UPDATE_SIGNING_KEY = Ed25519 私钥 PEM
// 产出 <dir>/manifest.json 与 manifest.json.sig。本脚本不上传任何东西。

const fs = require('fs')
const path = require('path')
const crypto = require('crypto')
const { brand } = require('../main/brand')
const { UPDATE_PUBKEY_PEM } = require('../main/services/update-service')

// 官网现有的联系页（带联系邮箱）。缺了它客户端会退到官网首页，那里发的是公开版。
// 其他品牌用自己填的大版本下载页。
const { majorDownloadPage } = brand.update
const CONTACT_PAGE = brand.isDefault ? new URL('/about', majorDownloadPage).href : majorDownloadPage

function buildCleanFeed({ version, outDir, signingKey, publicKeyPem = UPDATE_PUBKEY_PEM }) {
  // 只收 X.Y.0。0.99.2 不发洁净版清单（它走 0.100 通道整包，见 release-channel.js），洁净版下一条是 0.100.0。
  // 客户端对同大版本的更高小版本走补丁路径：清单里没有组件也会激活一个空
  // overlay，把自己报成新版本（0.98.0 读到 0.98.1 清单就显示已更新到 0.98.1，复核 47417f7f）。
  // 清单只是公告，latest 是 X.Y.0 时同大版本客户端比较结果不大于自身、不进补丁路径；
  // 更低大版本的客户端照旧看到新大版本、被引到联系页。
  const m = /^(\d+\.\d+)\.0$/.exec(String(version))
  if (!m) throw new Error(`版本号不合法: ${version}（洁净版清单只发 X.Y.0）`)
  if (!brand.update.enabled) throw new Error(`brand "${brand.id}" has update.enabled false: its apps never ask for updates`)
  if (!signingKey) throw new Error('env UPDATE_SIGNING_KEY 缺失')
  const manifest = {
    schema: 1,
    ...(brand.isDefault ? {} : { brand: brand.id }),
    profile: 'clean',
    generatedAt: new Date().toISOString(),
    latestMajor: m[1],
    majorDownloadPage: CONTACT_PAGE,
    channels: { [m[1]]: { latest: version, components: [] } }
  }
  const bytes = Buffer.from(JSON.stringify(manifest, null, 2))
  const sig = crypto.sign(null, bytes, crypto.createPrivateKey(signingKey))
  // 签错钥匙的清单客户端全部拒收，发出去之前就要失败
  if (!crypto.verify(null, bytes, crypto.createPublicKey(publicKeyPem), sig)) {
    throw new Error('签名钥匙与客户端内置公钥不匹配')
  }
  fs.mkdirSync(outDir, { recursive: true })
  fs.writeFileSync(path.join(outDir, 'manifest.json'), bytes)
  fs.writeFileSync(path.join(outDir, 'manifest.json.sig'), sig.toString('base64') + '\n')
  return manifest
}

if (require.main === module) {
  const arg = (name) => {
    const i = process.argv.indexOf(name)
    return i > 0 ? process.argv[i + 1] : undefined
  }
  try {
    if (!arg('--version') || !arg('--out')) throw new Error('用法: --version X.Y.0 --out <dir>')
    const manifest = buildCleanFeed({ version: arg('--version'), outDir: arg('--out'), signingKey: process.env.UPDATE_SIGNING_KEY })
    console.log(JSON.stringify(manifest, null, 2))
  } catch (e) {
    console.error(e.message)
    process.exitCode = 1
  }
}

module.exports = { buildCleanFeed, CONTACT_PAGE }
