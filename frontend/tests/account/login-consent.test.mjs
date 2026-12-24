// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 登录弹层的同意项与分段控件（问题 1、36、2+38）。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import zhOnboarding from '../../src/locales/zh-CN/onboarding.js'
import enOnboarding from '../../src/locales/en-US/onboarding.js'

const source = readFileSync(new URL('../../src/components/account/AccountLoginDialog.vue', import.meta.url), 'utf8')

function extractMethod(name, nextName) {
  const start = source.indexOf(`    ${name}(`)
  assert.ok(start > 0, `${name} 存在`)
  const end = source.indexOf(`\n    ${nextName}(`, start)
  return source.slice(start, end)
}

function gate(agreementChecked) {
  const methods = new Function(`return ({${extractMethod('consentGatePassed', 'openLegalDoc')}})`)()
  const vm = { agreementChecked, errorMsg: '', $t: (k) => k }
  return { vm, passed: methods.consentGatePassed.call(vm) }
}

test('登录只要求勾选协议；没勾时说出来', () => {
  const g = gate(false)
  assert.equal(g.passed, false)
  assert.equal(g.vm.errorMsg, 'onboarding.unlock.agreementRequired')
  assert.equal(gate(true).passed, true)
})

test('dev-board#2650：登录和粘 Key 不问跨境同意，也不替用户记一份', async () => {
  const admin = readFileSync(new URL('../../src/components/admin/AdminPane.vue', import.meta.url), 'utf8')
  const keyBox = admin.slice(admin.indexOf('<view class="account-consent">'), admin.indexOf('<view class="account-connect-actions">'))
  assert.match(keyBox, /keyAgreementChecked/)
  assert.doesNotMatch(source + keyBox, /crossBorder/i)
  const consent = readFileSync(new URL('../../src/utils/accountConsent.js', import.meta.url), 'utf8')
  const calls = []
  const record = new Function('acceptLegalAgreement', 'console', `${consent.replace(/^import .*$/m, '').replace(/export /g, '')}; return recordAccountConsents`)(async (v) => calls.push(v), console)
  await record()
  assert.deepEqual(calls, ['2026-08-27'])
  assert.doesNotMatch(consent, /saveAdminConfig|crossBorderConsent/)
})

test('告知只说可能离开内地的模型，并带公开名单的链接；20 个语种都有', async () => {
  assert.match(zhOnboarding.unlock.crossBorderNoticeBodyDomestic, /可能离开中国内地的模型.*撤回后这些模型停用，其他模型照常使用/)
  const dirs = readdirSync(new URL('../../src/locales/', import.meta.url)).filter(d => /^[a-z]{2}-[A-Z]{2}$/.test(d))
  assert.equal(dirs.length, 20)
  for (const d of dirs) {
    const words = (await import(`../../src/locales/${d}/onboarding.js`)).default.unlock
    const addin = (await import(`../../../office-addin/taskpane/locales/${d}.js`)).default
    assert.ok(words.modelListLink, d)
    assert.equal(addin.consentNoticeBody, words.crossBorderNoticeBodyDomestic, d + '：桌面与插件同文')
    assert.equal(addin.consentModelList, words.modelListLink, d)
  }
  const card = readFileSync(new URL('../../src/components/account/CrossBorderConsentCard.vue', import.meta.url), 'utf8')
  assert.match(card, /openExternalUrl\(siteBaseUrl\(\) \+ '\/legal\/ai-models'\)/)
  assert.equal(zhOnboarding.unlock.crossBorderLabel, '单独同意：将送入 AI 的内容跨境传输至境外模型服务商处理')
  assert.equal(enOnboarding.unlock.crossBorderLabel, 'Separate consent: transfer content submitted to AI to overseas model providers for processing')
  // 邮箱站的说明不提手机号
  assert.match(source, /isPhoneSite \? 'accountPassword\.intro' : 'accountPassword\.introEmail'/)
})

test('问题 36：分段控件选中项叫「账号登录」，表单下方不再重复放扫码链接', () => {
  const seg = source.slice(source.indexOf('顶部分段切换'), source.indexOf('<div v-show="mode === \'login\'"'))
  assert.match(seg, /\$t\('account\.accountLoginTab'\)/)
  assert.doesNotMatch(seg, /bqtScanBack/)
  const loginBlock = source.slice(source.indexOf('<div v-show="mode === \'login\'"'), source.indexOf('<div v-if="mode === \'bqt\'"'))
  assert.doesNotMatch(loginBlock, /bqtScanSwitch/)
})

test('问题 g13：弹层形态勾选框在登录按钮之前，未勾选提示夹在两者之间；站点切换在底部', () => {
  const tpl = source.slice(0, source.indexOf('<script>'))
  const consentAt = tpl.indexOf('<div class="unlock-consent">')
  const dialogError = tpl.indexOf('<div v-if="errorMsg && variant === \'dialog\'" class="unlock-error">')
  const dialogBtn = tpl.indexOf('v-if="mode !== \'bqt\' && variant === \'dialog\'"')
  assert.ok(consentAt > 0 && dialogError > consentAt && dialogBtn > dialogError, '弹层：勾选框 → 提示 → 登录按钮')
  // 页面形态保持原顺序：提示 → 按钮 → 勾选框
  const pageBtn = tpl.indexOf('v-if="mode !== \'bqt\' && variant !== \'dialog\'"')
  assert.ok(pageBtn > 0 && pageBtn < consentAt, '页面形态的按钮仍在勾选框之前')

  // 站点：顶部药丸只给页面形态，弹层形态的下拉在底部那一行里、语言选择器旁边
  assert.match(tpl, /v-if="siteStatus\.multiSite && variant !== 'dialog'"\s+class="unlock-site-seg"/)
  const foot = tpl.indexOf('<div class="unlock-card-foot">')
  const siteSelect = tpl.indexOf('class="unlock-site-select"')
  assert.ok(foot > 0 && siteSelect > foot, '站点下拉位于底部')
  assert.ok(siteSelect > tpl.indexOf('<LanguagePicker'), '站点下拉在语言选择器之后')
  assert.ok(siteSelect < tpl.indexOf('<div class="unlock-foot-right">'), '站点下拉与语言选择器同在左侧')
  assert.match(tpl.slice(siteSelect, tpl.indexOf('</component>', siteSelect)), /onSiteSegTap\(/, '沿用原切站入口')

  // 登录方式：弹层形态用下划线标签
  assert.match(tpl, /variant === 'dialog' \? 'unlock-mode-tabs' : 'unlock-site-seg'/)
})
