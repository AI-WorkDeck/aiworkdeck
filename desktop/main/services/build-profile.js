// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 构建档位（Clean Enterprise Build，dev-board#1941）。
//
// 发行版标记 = CI 打包时经 extraMetadata 写进 package.json 的 awdBuildProfile（同 awdReleaseBuild 的做法）；
// 没有标记时（开发态、自己从源码打的包）才看环境变量 AWD_BUILD_PROFILE。clean 档位把第三方 AGPL/GPL 的 Python 侧车从这一版里拿掉：
// 不启动、不下载，后端按同一个变量对功能给出「本版本不含」的提示（BuildProfile.java 是对面）。
//
// 拿掉的服务清单与 legal/licence-policy.json 的 profiles.clean.excludeServices、BuildProfile.java 三处
// 必须一致，tests/build-profile.test.js 守着。

const CLEAN_EXCLUDED_SERVICES = Object.freeze(['pptx-service', 'kokoro-service'])

function profileName() {
  let fromPackage
  try { fromPackage = require('../../package.json').awdBuildProfile } catch (e) { /* source tree without it */ }
  // 安装包里的标记优先：clean 的包不能被环境变量改回 standard
  const v = String(fromPackage || process.env.AWD_BUILD_PROFILE || 'standard').trim().toLowerCase()
  return v || 'standard'
}

function isClean() {
  return profileName() === 'clean'
}

function isServiceExcluded(service) {
  return isClean() && CLEAN_EXCLUDED_SERVICES.includes(service)
}

// clean 包自己的更新源（A3 d）：CI 打包时经 extraMetadata 写进 package.json 的 awdUpdateManifestUrl，
// 可选 awdUpdatePubkey（Ed25519 SPKI 的 base64，一行）。只认安装包里的标记，环境变量改不了；
// 不是 clean 或没有标记时返回 null（update-service 据此关掉更新，绝不回落到标准版的公网源）。
function cleanUpdateFeed() {
  if (!isClean()) return null
  let pkg = {}
  try { pkg = require('../../package.json') } catch (e) { /* source tree without it */ }
  const manifestUrl = typeof pkg.awdUpdateManifestUrl === 'string' ? pkg.awdUpdateManifestUrl.trim() : ''
  if (!/^https:\/\/\S+$/.test(manifestUrl)) return null
  const key = typeof pkg.awdUpdatePubkey === 'string' ? pkg.awdUpdatePubkey.trim() : ''
  const publicKeyPem = key ? `-----BEGIN PUBLIC KEY-----\n${key}\n-----END PUBLIC KEY-----` : null
  return { manifestUrl, publicKeyPem }
}

// 拼写检查词典（dev-board#1941 / #2225）：Windows/Linux 的 Chromium 对系统原生拼写检查不支持的语言，
// 会从 Google CDN（redirector.gvt1.com）下载 Hunspell .bdic——一条 PRIVACY 未声明的出站请求。
// clean 包把每个 session 的词典下载地址指到不可达的本机端口：下载失败，原生拼写检查照常工作。
const CLEAN_SPELLCHECK_DICTIONARY_URL = 'http://127.0.0.1:9/'

/** clean 包：所有 session（含 defaultSession、浏览器面板分区）的词典下载都不出本机。返回是否生效。 */
function guardSpellcheckDictionaryDownloads(app) {
  if (!isClean()) return false
  const apply = (s) => {
    try { s.setSpellCheckerDictionaryDownloadURL(CLEAN_SPELLCHECK_DICTIONARY_URL) } catch (e) { /* macOS 用系统词典，无此下载 */ }
  }
  app.on('session-created', apply)
  app.whenReady().then(() => apply(require('electron').session.defaultSession))
  return true
}

module.exports = { CLEAN_EXCLUDED_SERVICES, CLEAN_SPELLCHECK_DICTIONARY_URL, profileName, isClean, isServiceExcluded, cleanUpdateFeed, guardSpellcheckDictionaryDownloads }
