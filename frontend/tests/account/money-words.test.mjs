// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 花钱的地方只说 ¥ 或 $（dev-board#2827）：20 种语言的词条里不再出现 Credits / 积分 / 额度，
// 不写死任何价格，也不再用千分号。
import test from 'node:test'
import assert from 'node:assert/strict'
import { existsSync, readdirSync, readFileSync } from 'node:fs'
import { join, dirname } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const LOCALES = join(dirname(fileURLToPath(import.meta.url)), '../../src/locales')
const CREDIT = {
  'ar-SA': /كريديت|اعتمادات|أرصدة (النموذج|الذكاء)/, 'de-DE': /KI-Guthaben|Abo-Guthaben/, 'el-GR': /μονάδες (AI|ΤΝ|μοντέλου)|πίστωση συνδρομής|πιστώσε/i,
  'en-US': /\bcredits\b/i, 'es-ES': /cr[eé]ditos?\b/i, 'fr-FR': /cr[eé]dits?\b/i, 'hi-IN': /क्रेडिट/, 'id-ID': /\bkredit\b/i,
  'it-IT': /\bcredit[oi]\b/i, 'ja-JP': /クレジット|利用枠/, 'ko-KR': /크레딧/, 'ms-MY': /\bkredit\b/i,
  'nl-NL': /AI-tegoed|platformtegoed|abonnementstegoed/i, 'pt-BR': /cr[eé]ditos?\b/i, 'ru-RU': /кредит/i, 'th-TH': /เครดิต/,
  'tr-TR': /\bkredi/i, 'vi-VN': /tín dụng/i, 'zh-CN': /积分|额度|点数/, 'zh-TW': /積分|點數|額度/,
}
// 不是我们收的钱：插件署名、诉讼配图署名、合伙包晴天积分、成长值、真正的授信、模板正文、
// 法律内容。
const OTHER_MEANING = [
  /^market\.kvCredits$/, /^panels\.litCredit/, /^admin\.(bqt|walletQingtian|usagePaidBqt|usagePlusOther|walletRedeemSuccessCircle)/,
  /^account\.(circleInviteHint|bqtScanHint)$/, /^agentStream\.bqt/, /^chat\.turnCostBqt$/, /^workbench\.mobileBackup\.billingSummary$/,
  /^vault\.tpl/, /^insight\.empty\.noFindingHint$/,
]

function flatten(value, path, out) {
  if (typeof value === 'string') out.push([path, value])
  else if (value && typeof value === 'object') for (const key of Object.keys(value)) flatten(value[key], path ? `${path}.${key}` : key, out)
  return out
}
const texts = {}
for (const locale of readdirSync(LOCALES).filter((name) => /^[a-z]{2}-[A-Z]{2}$/.test(name))) {
  texts[locale] = []
  for (const file of readdirSync(join(LOCALES, locale)).filter((name) => name.endsWith('.js'))) {
    const mod = await import(pathToFileURL(join(LOCALES, locale, file)).href)
    flatten(mod.default, file.slice(0, -3), texts[locale])
  }
}
const found = (locale, bad) => texts[locale].filter(([key, text]) => bad.test(text) && !OTHER_MEANING.some((re) => re.test(key)))
  .map(([key, text]) => `${key}: ${text}`)

test('all 20 languages are read', () => {
  assert.deepEqual(Object.keys(texts).sort(), Object.keys(CREDIT).sort())
})

for (const locale of Object.keys(CREDIT)) {
  test(`${locale}: money is ¥ or $, never credits`, () => {
    assert.deepEqual(found(locale, CREDIT[locale]), [])
    assert.deepEqual(found(locale, /\bcredits?\b/i), [])
  })
  test(`${locale}: no price is written into a text, and no per-mille sign`, () => {
    assert.deepEqual(texts[locale].filter(([, t]) => /‰|permille|9[.,]9(?!\d)|(?<!\d)745(?!\d)|[¥￥]\s?\d/.test(t)).map(([key]) => key), [])
  })
}

// ---- 前端以外、同样给用户看的文字：后端报错、历史里存的失败提示、Office/WPS 加载项、官方插件 ----
const REPO = join(dirname(fileURLToPath(import.meta.url)), '../../..')
const walk = (dir, end) => readdirSync(dir, { withFileTypes: true }).flatMap((e) =>
  e.isDirectory() ? walk(join(dir, e.name), end) : e.name.endsWith(end) ? [join(dir, e.name)] : [])
const badIn = (locale, entries) => entries.filter(([, text]) => CREDIT[locale].test(text) || /\bcredits?\b/i.test(text)).map(([key, text]) => `${key}: ${text}`)

// 后端里不是「我们收的钱」的字面量：包晴天积分、交办的每月上限、案件库的免费存储量、
// 手机助理的开通告知（手机侧的同意文字）、给模型看的检索次数、信用代码、日志与字段名。
const JAVA_OTHER = [
  /BqtBilling\.java: /, /AssignmentTexts\.java: 本月剩余额度不够再跑一次/, /AssignmentService\.java: 本月剩余额度不够再跑一次/,
  /ObjectConsentGate\.java: /, /MobileAssistantService\.java: /, /LawSourceDownPolicy\.java: /, /LogSafe\.java: /, /log\.(warn|info|debug|error)\(/,
  /信用代码|credit code/i, /platform-credits\.json/,
  // 官网定稿的一句：送的额度只能试 AI（下面的用例锁住它与前端一致）
  /^PlatformGatewayClient\.java: (送你的额度只能试 AI。|Your free credit is only for trying the AI\.)/,
  // 北大法宝上游 900001 积分耗尽返回文的识别正则，不是我们给用户看的文案
  /^LegalTools\.java: (?:充值\|欠费\||请\(\?:前往|\^\(\?:.*900001)/,
]
// lawfirm-management: credit code, credit notes, receivables; tabular-review: loan (credit) agreements
const PLUGIN_OTHER = [/^aifirm-partner\.panel\.m\.budget\.low: /, /^lawfirm-management\./, /^tabular-review\.panel\.tpl\.loan\./]
test('backend messages: money is ¥ or $, never credits', () => {
  const bad = []
  for (const file of walk(join(REPO, 'backend/src/main/java'), '.java')) {
    for (const line of readFileSync(file, 'utf8').split('\n')) {
      if (/^\s*(\*|\/\/|\/\*)/.test(line)) continue
      for (const [, text] of line.matchAll(/"((?:[^"\\]|\\.)*)"/g)) {
        const at = `${file.split('/').pop()}: ${text}`
        if (!/额度|积分|\bCredits?\b|\b(AI|account|platform|Your)\b.*\bcredits?\b/.test(text)) continue
        if (JAVA_OTHER.some((re) => re.test(at) || re.test(line))) continue
        bad.push(at)
      }
    }
  }
  assert.deepEqual(bad, [])
})

// 送的额度也付法规检索、企业信息、扫描识别、语音、传文件，只是不能买插件和 Skill。
// 买在官网页面上完成，应用里收不到那种拒绝，所以应用里没有这句话。
test('the app never says that free credit is only for the AI', async () => {
  const gateway = readFileSync(join(REPO, 'backend/src/main/java/com/checkba/service/platform/PlatformGatewayClient.java'), 'utf8')
  assert.doesNotMatch(gateway, /freeCreditForAiOnly|topUpCents|只能试/)
  for (const locale of readdirSync(join(REPO, 'frontend/src/locales')).filter((name) => /^[a-z]{2}-[A-Z]{2}$/.test(name))) {
    assert.equal('freeOnly' in (await import(`../../src/locales/${locale}/prices.js`)).default, false, locale)
  }
})

test('the scan-recognition notice says balance in every language it has', () => {
  const src = readFileSync(join(REPO, 'backend/src/main/java/com/checkba/service/ocr/OcrRoutingService.java'), 'utf8')
  const rows = [...src.matchAll(/Map\.entry\("([a-z]{2}-[A-Z]{2})", "([^"]+)"\)/g)]
  assert.ok(rows.length >= 16, `only ${rows.length} languages found`)
  assert.deepEqual(rows.flatMap(([, locale, text]) => badIn(locale, [[locale, text]])), [])
})

test('failure notices saved in chat history: never credits', () => {
  const saved = JSON.parse(readFileSync(join(REPO, 'backend/src/main/resources/i18n/ai-failure-notices.json'), 'utf8'))
  assert.deepEqual(Object.entries(saved).flatMap(([key, byLocale]) => Object.entries(byLocale).flatMap(([locale, text]) => badIn(locale, [[key, text]]))), [])
})

for (const locale of Object.keys(CREDIT)) {
  test(`${locale}: Office add-in and official plugins never say credits`, async () => {
    const addin = await import(pathToFileURL(join(REPO, 'office-addin/taskpane/locales', `${locale}.js`)).href)
    const entries = flatten(addin.default, 'addin', [])
    assert.ok(entries.length > 100, 'add-in texts were read')
    for (const plugin of readdirSync(join(REPO, 'official-plugins'))) {
      const file = join(REPO, 'official-plugins', plugin, 'l10n', `${locale}.json`)
      // baoqingtian 是合伙包晴天自己的积分；法律内容里的授信、信用代码不是我们收的钱
      if (plugin === 'baoqingtian' || !existsSync(file)) continue
      flatten(JSON.parse(readFileSync(file, 'utf8')), plugin, entries)
    }
    assert.deepEqual(badIn(locale, entries).filter((line) => !PLUGIN_OTHER.some((re) => re.test(line))), [])
  })
}
test('project-im: the assistant note names the account balance', () => {
  const src = readFileSync(join(REPO, 'official-plugins/project-im/web/panel.js'), 'utf8')
  assert.doesNotMatch(src, /AI 额度|AI credits/)
})
