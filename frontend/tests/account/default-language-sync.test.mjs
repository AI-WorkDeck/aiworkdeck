// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 界面语言写到后端默认语言（POST /api/app/language）的两处：应用启动与切换语言（App.vue）、登录账户之后（AccountLoginDialog.vue）。
// 桌面端与服务器管理员照写；服务器上的普通用户不写，界面仍用自己选的语言。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const read = p => readFileSync(new URL('../../src/' + p, import.meta.url), 'utf8')
const store = new Map(), listeners = {}
globalThis.uni = {
  getStorageSync: k => store.get(k) ?? '', setStorageSync: (k, v) => store.set(k, v), removeStorageSync: k => store.delete(k),
  $on: (e, f) => { (listeners[e] ||= []).push(f) }, $emit: (e, v) => (listeners[e] || []).forEach(f => f(v)),
}
globalThis.window = {}
const language = await import('../../src/utils/appLanguage.js')
const auth = await import('../../src/utils/auth.js')
const { host, isDesktopHost } = await import('../../src/services/host.js')

const app = read('App.vue')
const launch = app.slice(app.indexOf('    const syncLanguageMirrors ='), app.indexOf('    // 常驻反馈浮窗'))
const dialog = read('components/account/AccountLoginDialog.vue')
const finish = dialog.slice(dialog.indexOf('    async finishLogin(res, toast) {'), dialog.indexOf('\n    },', dialog.indexOf('    async finishLogin(res, toast) {')) + 6)

const PEOPLE = [
  ['服务器上的普通用户', { session: 's', user: { username: 'lawyer' } }, false],
  ['服务器上的普通用户（缓存带 isAdmin: false）', { session: 's', user: { username: 'lawyer', isAdmin: false } }, false],
  ['服务器上有会话、没有用户缓存', { session: 's' }, false],
  ['服务器上还没登录', {}, false],
  ['服务器管理员', { session: 's', user: { username: 'admin' } }, true],
  ['服务器管理员（缓存带 isAdmin: true）', { session: 's', user: { username: 'chief', isAdmin: true } }, true],
  ['桌面端（没有会话）', { desktop: true }, true],
  ['桌面端（缓存里是别的用户名）', { desktop: true, session: 's', user: { username: 'lawyer' } }, true],
]
function be({ session, user, desktop }) {
  store.clear(); for (const k of Object.keys(listeners)) delete listeners[k]
  if (session) store.set('checkba_session_id', session)
  if (user) store.set('checkba_user', user)
  if (desktop) window.checkbaDesktop = {}; else delete window.checkbaDesktop
  language.setAppLanguage('ja-JP')
}

for (const [who, person, writes] of PEOPLE) {
  test(`${who}：启动与切换语言时${writes ? '写' : '不写'}默认语言，界面都是自己选的语言`, async () => {
    be(person)
    const sent = [], shown = [], errors = []
    // 与 api.js 一致：被拒绝时先记一条「业务错误」再 reject
    const saveAppLanguageRemote = async l => { sent.push(l); if (!writes) { errors.push('业务错误: /api/app/language'); throw new Error('refused') } }
    const deps = { ...language, ...auth, host, isDesktopHost, uni, applyI18nLocale: l => shown.push(l), getAppLanguageRemote: async () => ({}), saveAppLanguageRemote }
    new Function(...Object.keys(deps), launch)(...Object.values(deps))
    language.setAppLanguage('de-DE')
    await new Promise(r => setTimeout(r))
    assert.deepEqual(sent, writes ? ['ja-JP', 'de-DE'] : [])
    assert.deepEqual(shown, ['ja-JP'])
    assert.equal(language.getAppLanguage(), 'de-DE')
    assert.equal(auth.getAuthHeaders()['X-App-Language'], 'de-DE')
    assert.deepEqual(errors, [])
  })

  test(`${who}：登录账户之后${writes ? '写' : '不写'}默认语言`, async () => {
    be(person)
    const sent = [], out = []
    const deps = { ...language, ...auth, uni: { ...uni, showToast() {} }, getAppLanguageRemote: async () => ({}), saveAppLanguageRemote: async l => { sent.push(l) } }
    const vm = new Function(...Object.keys(deps), `return { ${finish} }`)(...Object.values(deps))
    await vm.finishLogin.call({ $t: k => k, $emit: (...a) => out.push(a), stopBqtPoll() {}, applyLanguage() {} }, {}, null)
    assert.deepEqual(sent, writes ? ['ja-JP'] : [])
  })
}
