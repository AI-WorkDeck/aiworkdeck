// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2650：设置页的数据处理同意——勾选与撤回当场生效、文字按站点取、提示指对页面。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'

const read = p => readFileSync(new URL('../../src/' + p, import.meta.url), 'utf8')
const admin = read('components/admin/AdminPane.vue')
const method = (head, end = '\n    },') => {
  const from = admin.indexOf(`    ${head} {`)
  assert.ok(from > 0, head)
  return admin.slice(from + `    ${head} `.length, admin.indexOf(end, from) + 6)
}

function pane(at, api) {
  const toasts = []
  const vm = { crossBorderConsentAt: at, get crossBorderConsented() { return !!this.crossBorderConsentAt }, $t: (k, p) => (p ? `${k}:${p.page}` : k) }
  // 与 api.js 一致：写成功后广播，设置页收到广播才换状态
  const broadcast = fn => fn && (async () => { const r = await fn(); vm._consentSeq = (vm._consentSeq || 0) + 1; vm.crossBorderConsentAt = r.consentAt; return r })
  const toggle = new Function('acceptCrossBorderConsent', 'withdrawCrossBorderConsent', 'uni',
    `return async function () ${method('async toggleCrossBorderConsent()')}`)(broadcast(api.accept), broadcast(api.withdraw), { showToast: o => toasts.push(o.title) })
  return { vm, toasts, toggle: () => toggle.call(vm) }
}

test('取消勾选当场撤回，再勾当场记下，都不需要「保存配置」', async () => {
  const calls = []
  const p = pane('2026-12-23T08:00:00Z', {
    accept: async () => { calls.push('POST'); return { consentAt: '2026-12-23T09:00:00Z' } },
    withdraw: async () => { calls.push('DELETE'); return { consentAt: '' } },
  })
  await p.toggle()
  assert.equal(p.vm.crossBorderConsentAt, '')
  await p.toggle()
  assert.equal(p.vm.crossBorderConsentAt, '2026-12-23T09:00:00Z')
  assert.deepEqual(calls, ['DELETE', 'POST'])
  assert.doesNotMatch(admin, /form\.ai\.crossBorderConsent/, '不再搭「保存配置」的车')
})

test('没记上就保持原样并说明；处理中重复点击只算一次', async () => {
  const p = pane('2026-12-23T08:00:00Z', { withdraw: async () => { throw new Error('offline') } })
  await p.toggle()
  assert.equal(p.vm.crossBorderConsentAt, '2026-12-23T08:00:00Z')
  assert.deepEqual(p.toasts, ['onboarding.unlock.consentFailed'])
  let release, n = 0
  const q = pane('', { accept: () => { n++; return new Promise(r => { release = r }) } })
  const first = q.toggle(); await q.toggle(); release({ consentAt: 'x' }); await first
  assert.equal(n, 1)
})

test('非管理员：能给同意，已给的同意是灰的、点了不发请求；开关与文档属性只能看，使用统计不显示', async () => {
  const locked = new Function(`return function () ${method('consentLocked()')}`)()
  for (const [at, isAdminUser, shared, expected] of [['', false, true, []], ['2026-12-23T08:00:00Z', false, true, null], ['2026-12-23T08:00:00Z', false, false, []], ['2026-12-23T08:00:00Z', true, true, []]]) {
    const calls = []
    const p = pane(at, { accept: async () => { calls.push('POST'); return { consentAt: 'x' } }, withdraw: async () => { calls.push('DELETE'); return { consentAt: '' } } })
    p.vm.isAdminUser = isAdminUser
    p.vm.crossBorderConsentShared = shared
    Object.defineProperty(p.vm, 'consentLocked', { get() { return locked.call(this) } })
    await p.toggle()
    assert.deepEqual(calls, expected === null ? [] : [at ? 'DELETE' : 'POST'])
    assert.deepEqual(p.toasts, [])
  }
  assert.match(admin, /class="consent-check" :class="\{ 'is-locked': consentLocked \}" :aria-disabled="consentLocked \? 'true' : 'false'"/)
  assert.equal(admin.split(':disabled="telemetryBusy || !isAdminUser"').length, 3)
  assert.match(admin, /<DocGeneratorSetting :disabled="!isAdminUser" \/>/)
  assert.match(read('components/settings/DocGeneratorSetting.vue'), /:disabled="docGeneratorBusy \|\| disabled"/)
  assert.match(admin, /<SettingsSection v-if="isAdminUser" :title="\$t\('admin\.localStatsTitle'\)"/)
  let asked = 0
  const load = new Function('getTelemetrySummary', `return async function () ${method('async loadTelemetrySummary()')}`)(async () => { asked++; return { code: 0 } })
  await load.call({ isAdminUser: false, telemetryDays: 30 })
  assert.equal(asked, 0)
  await load.call({ isAdminUser: true, telemetryDays: 30 })
  assert.equal(asked, 1)
})

test('灰掉的同意框下写明撤回找管理员：只给服务器上的非管理员看，20 个语种都有', async () => {
  const line = /<text v-if="([^"]+)" class="consent-meta">\{\{ \$t\('platform\.consentWithdrawByAdmin'\) \}\}<\/text>/.exec(admin)
  assert.ok(line)
  const locked = new Function(`return function () ${method('consentLocked()')}`)()
  const shown = (vm) => new Function('consentLocked', 'isDesktop', `return ${line[1]}`)(locked.call(vm), vm.isDesktop)
  assert.equal(shown({ crossBorderConsented: true, crossBorderConsentShared: true, isAdminUser: false, isDesktop: false }), true)
  assert.equal(shown({ crossBorderConsented: true, crossBorderConsentShared: false, isAdminUser: false, isDesktop: false }), false, '自己那份自己撤')
  assert.equal(shown({ crossBorderConsented: false, crossBorderConsentShared: true, isAdminUser: false, isDesktop: false }), false, '还没同意时没有可撤回的')
  assert.equal(shown({ crossBorderConsented: true, crossBorderConsentShared: true, isAdminUser: true, isDesktop: false }), false)
  for (const isAdminUser of [true, false]) assert.equal(shown({ crossBorderConsented: true, crossBorderConsentShared: true, isAdminUser, isDesktop: true }), false)
  const texts = new Set()
  for (const d of readdirSync(new URL('../../src/locales/', import.meta.url)).filter(d => /^[a-z]{2}-[A-Z]{2}$/.test(d))) texts.add((await import(`../../src/locales/${d}/platform.js`)).default.consentWithdrawByAdmin || '')
  assert.equal(texts.size, 20)
  assert.ok(!texts.has(''))
  assert.ok(texts.has('这台服务器由管理员统一管理，撤回请联系管理员。'))
  assert.ok(texts.has('This server is managed by an administrator. To withdraw consent, contact them.'))
})

test('国内站用已发布的国内文案；没有同意时写明平台 AI 已停用', () => {
  const box = admin.slice(admin.indexOf("admin.consentTitle'"), admin.indexOf('admin.consentPrivacyLink'))
  for (const key of ['crossBorderNoticeBodyDomestic', 'crossBorderLabelDomestic', 'admin.consentMissing']) assert.ok(box.includes(key), key)
  assert.ok(admin.includes("isCnSite ? 'onboarding.unlock.crossBorderNoticeTitleDomestic'"))
})

test('切换官方通道缺同意时说出页面名并打开那一页；20 个语种都带页面名', async () => {
  const seen = []
  const vm = { crossBorderApplies: true, crossBorderConsented: false, $t: (k, p) => (p ? `${k}:${p.page}` : k), onNavTap: n => seen.push(n.key) }
  await new Function('uni', `return async function () ${method('async switchToOfficialChannel()')}`)({ showToast: o => seen.push(o.title) }).call(vm)
  assert.deepEqual(seen, ['admin.switchNeedsConsent:admin.navTelemetry', 'telemetry'])
  const dirs = readdirSync(new URL('../../src/locales/', import.meta.url)).filter(d => /^[a-z]{2}-[A-Z]{2}$/.test(d))
  assert.equal(dirs.length, 20)
  for (const d of dirs) {
    const words = (await import(`../../src/locales/${d}/admin.js`)).default
    assert.match(words.switchNeedsConsent, /\{page\}/, d)
    assert.ok(words.consentMissing, d)
  }
})

test('发送前就被同意闸拦下时出同意卡，不是笼统的报错；别的功能由工作台弹同意框', () => {
  const stream = read('composables/useAgentStream.js')
  assert.match(stream, /if \(err\.reason === 'cross_border_consent_required'\) bubble\.consentRequired = true\s+else bubble\.errorNotice = toUserMessage/)
  assert.match(read('services/api.js'), /cross_border_consent_required' && options\.accountPrompt !== false\) \{\s+uni\.\$emit\?\.\('awd:consent-required'\)/)
  const overview = read('pages/project-overview/project-overview.vue')
  assert.match(overview, /uni\.\$on\('awd:consent-required', this\._onConsentRequired\)/)
  assert.match(overview, /uni\.\$off\('awd:consent-required', this\._onConsentRequired\)/)
})

test('启动时的同意框每次启动只问一次：刚撤回同意、从设置返回工作台时不再弹', () => {
  const overview = read('pages/project-overview/project-overview.vue')
  assert.match(overview, /\nlet consentCheckedThisRun = false\n/)
  assert.match(overview, /this\.showConsentPrompt : consentCheckedThisRun\) return/)
})

test('别处改了同意，设置页跟着变；读得慢的旧响应不盖掉刚做的勾选', async () => {
  const api = read('services/api.js')
  assert.match(api, /await request\(\{ url: '\/api\/ai\/cross-border-consent', method \}\)\s+uni\.\$emit\?\.\('awd:consent-changed'/)
  assert.match(admin, /uni\.\$on\('awd:consent-changed', this\._onConsentChanged\)/)
  assert.match(admin, /uni\.\$off\('awd:consent-changed', this\._onConsentChanged\)/)
  assert.match(admin, /async onAccountChanged\(\) \{\s+this\._consentSeq = \(this\._consentSeq \|\| 0\) \+ 1.*\n\s+this\.loadConsent\(\)/)
  for (const name of ['loadConfig', 'loadConsent']) {
    let answer
    const slow = () => new Promise(r => { answer = r })
    const vm = { form: { ai: {} }, crossBorderConsentAt: 'old', $t: k => k, loadCloudConsent() {} }
    const load = new Function('getAdminConfig', 'getCrossBorderConsent', 'uni', `return async function () ${method(`async ${name}()`)}`)(slow, slow, { showToast() {} })
    const reply = { ai: { crossBorderConsentAt: 'old' }, consentAt: 'old' }
    const late = load.call(vm)
    vm._consentSeq = 1; vm.crossBorderConsentAt = ''   // 读的途中撤回了
    answer(reply); await late
    assert.equal(vm.crossBorderConsentAt, '', name)
    const next = load.call(vm); answer(reply); await next
    assert.equal(vm.crossBorderConsentAt, 'old', name + '：没有新动作时照常更新')
  }
  // 是不是整台服务器共用的那份，读的时候和改的时候都记下
  const vm = { loadCloudConsent() {} }
  const load = new Function('getCrossBorderConsent', `return async function () ${method('async loadConsent()')}`)(async () => ({ consentAt: 'x', shared: true }))
  await load.call(vm)
  assert.equal(vm.crossBorderConsentShared, true)
  const from = admin.indexOf('this._onConsentChanged = (at, shared) => {')
  new Function(`${admin.slice(from, admin.indexOf('\n    }', from) + 6)}; this._onConsentChanged('y', false)`).call(vm)
  assert.equal(vm.crossBorderConsentShared, false)
  const sent = []
  await new Function('request', 'uni', `${api.slice(api.indexOf('async function changeCrossBorderConsent'), api.indexOf('export function acceptCrossBorderConsent'))}; return changeCrossBorderConsent('POST')`)(
    async () => ({ consentAt: 'z', shared: true }), { $emit: (...a) => sent.push(a) })
  assert.deepEqual(sent, [['awd:consent-changed', 'z', true]])
})

test('自备 Key 的人用听写被拦时也弹同意框', () => {
  assert.match(read('pages/project-overview/project-overview.vue'), /blocked === true \? !data\.consentAt : data\.required/)
})
