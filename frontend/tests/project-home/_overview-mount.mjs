// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 在 jsdom 里挂载概览的真组件 + 真 store，只把网络层（services/api.js）与宿主环境换成假的。
// 每次 loadApp() 都是一套全新的模块实例，测试之间不串缓存。
import { readFileSync, existsSync } from 'node:fs'
import { createRequire } from 'node:module'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import * as brand from '#brand'
import zhProjects from '../../src/locales/zh-CN/projects.js'
import zhCalendar from '../../src/locales/zh-CN/calendar.js'
import zhWelcome from '../../src/locales/zh-CN/welcome.js'
import zhCommon from '../../src/locales/zh-CN/common.js'
import zhFileTree from '../../src/locales/zh-CN/fileTree.js'
import zhErrors from '../../src/locales/zh-CN/errors.js'
import zhWorkbench from '../../src/locales/zh-CN/workbench.js'
import zhProjectHandover from '../../src/locales/zh-CN/projectHandover.js'

const require = createRequire(import.meta.url)
const { JSDOM } = require('jsdom')
const { parse } = require('@vue/compiler-sfc')
const SRC = resolve(dirname(fileURLToPath(import.meta.url)), '../../src')
const dom = new JSDOM('<!doctype html><body></body>', { url: 'http://localhost', pretendToBeVisual: true })
for (const key of ['window', 'document', 'Document', 'Element', 'Node', 'Event', 'HTMLElement', 'SVGElement', 'requestAnimationFrame', 'cancelAnimationFrame', 'getComputedStyle', 'MutationObserver']) globalThis[key] = dom.window[key]
// 过渡靠 rAF 推进：换成立即执行，离场元素在 settle() 内就摘掉
globalThis.requestAnimationFrame = dom.window.requestAnimationFrame = (fn) => setImmediate(() => fn(0))
dom.window.Element.prototype.scrollIntoView = function () { this.dataset.scrolled = '1' }
// 概览的「等太久」定时器有 15 秒：测试里故意不放行的请求不该让进程陪着等
const realTimeout = globalThis.setTimeout
globalThis.setTimeout = (...a) => { const timer = realTimeout(...a); if (timer && timer.unref) timer.unref(); return timer }
export const Vue = require('vue/dist/vue.cjs.js')

const TABLES = { projects: zhProjects, calendar: zhCalendar, welcome: zhWelcome, common: zhCommon, fileTree: zhFileTree, workbench: zhWorkbench, errors: zhErrors, projectHandover: zhProjectHandover }
export const t = (key, params, plural) => {
  let v = TABLES
  for (const part of key.split('.')) v = v?.[part]
  if (typeof v !== 'string') return key
  const forms = v.split(' | ')
  return (forms.length > 1 && plural !== 1 ? forms[1] : forms[0]).replace(/\{(\w+)\}/g, (_, n) => String((params || {})[n] ?? ''))
}

const IMPORT = /^import\s+(?:([\w$]+)\s*,?\s*)?(?:\{([\s\S]*?)\}\s*)?from\s+['"]([^'"]+)['"];?[ \t]*(?:\/\/.*)?$/gm

function evaluate(code, load, dir) {
  const names = [], values = []
  const body = code.replace(IMPORT, (_, def, named, from) => {
    const file = from.startsWith('@/') ? resolve(SRC, from.slice(2)) : from.startsWith('.') ? resolve(dir, from) : from
    const mod = load(file)
    if (def) { names.push(def); values.push(mod.default) }
    for (const part of (named || '').split(',').map((x) => x.trim()).filter(Boolean)) {
      const [name, local] = part.split(/\s+as\s+/)
      names.push(local || name); values.push(mod[name])
    }
    return ''
  })
  const exported = [...body.matchAll(/^export\s+(?:async\s+)?(?:function\*?|const|let|class)\s+([\w$]+)/gm)].map((m) => m[1])
  const out = body.replace(/^export\s*\{[^}]*\}\s*from.*$/gm, '').replace(/^export\s+default\s+/m, 'const __default = ').replace(/^export\s+/gm, '')
  return new Function(...names, `${out}\nreturn { ${[...exported, ...(/const __default = /.test(out) ? ['default: __default'] : [])].join(', ')} }`)(...values)
}

/** api：services/api.js 的假实现，没给的调用会抛错（用来证明「没有请求」）。 */
export function loadApp({ api = {}, host = {}, desktop = false, real = [], blank = [], fake = {} } = {}) {
  const calls = []
  const sessionListeners = new Set()
  const toasts = []
  const apiProxy = new Proxy({}, {
    get: (_, name) => typeof name !== 'string' ? undefined : (...args) => {
      calls.push([name, ...args])
      if (!api[name]) throw new Error('unexpected request: ' + name)
      return api[name](...args)
    },
  })
  globalThis.uni = { showToast: (o) => toasts.push(o.title), showModal() {}, $on() {}, $off() {}, $emit() {}, getStorageSync: () => '', setStorageSync() {}, removeStorageSync() {} }
  const stubs = {
    vue: Vue,
    '#brand': brand,
    [resolve(SRC, 'services/api.js')]: apiProxy,
    [resolve(SRC, 'services/host.js')]: { host, isDesktopHost: () => desktop },
    [resolve(SRC, 'i18n')]: { t },
    [resolve(SRC, 'utils/auth.js')]: { getCurrentUser: () => globalThis.uni.getStorageSync('checkba_user'), getSessionId: () => globalThis.uni.getStorageSync('checkba_session_id'), onSessionChanged: (fn) => { sessionListeners.add(fn); return () => sessionListeners.delete(fn) } },
    [resolve(SRC, 'utils/toast.js')]: { showActionToast: ({ title, subtitle }) => toasts.push(title + '｜' + subtitle) },
    [resolve(SRC, 'utils/errorToast.js')]: { errorText: (_, fallback) => fallback },
    [resolve(SRC, 'utils/projectHomeFormat.js')]: {
      canEditProfile: (role) => ['OWNER', 'ADMIN', 'PARTICIPANT'].includes(role), formatActivityTime: (v) => String(v || ''), formatProfileDate: (v) => v, profileFieldHint: () => '', versionTitle: (v) => v.note || v.message || '',
      runStatusLabel: () => '', runStatusDotClass: () => '', summarizeTemplateProfile: (p) => p, templateProfileLine: (p) => (p ? '已学习模板' : ''),
    },
    [resolve(SRC, 'components/AwdInlineError.vue')]: { default: { name: 'AwdInlineError', props: ['error', 'messageText'], emits: ['action'], template: '<div class="awd-inline-error" tabindex="-1" @click="$emit(\'action\', \'retry\')">{{ messageText }}<i tabindex="0"></i></div>' } },
    [resolve(SRC, 'components/AwdSelect.vue')]: { default: { name: 'AwdSelect', template: '<div><slot /></div>', data: () => ({ open: false }), methods: { focusTrigger() {}, openMenu() {}, focusOption() {} } } },
  }
  // blank：与这次要看的无关、又带着一串依赖的子组件，画成空的
  for (const rel of blank) stubs[resolve(SRC, rel)] = { default: { template: '<div></div>' } }
  for (const [rel, mod] of Object.entries(fake)) stubs[resolve(SRC, rel)] = mod
  // real：这几个公共组件用真的（uni 在 H5 上把 @tap 编译成 click）
  for (const rel of real) delete stubs[resolve(SRC, rel)]
  const cache = new Map()
  const load = (file) => {
    if (stubs[file]) return stubs[file]
    if (cache.has(file)) return cache.get(file)
    if (!existsSync(file)) throw new Error('cannot resolve ' + file)
    const source = readFileSync(file, 'utf8')
    let mod
    if (file.endsWith('.vue')) {
      const sfc = parse(source).descriptor
      mod = evaluate(sfc.script.content, load, dirname(file))
      mod.default = { ...mod.default, template: real.some((rel) => file === resolve(SRC, rel)) ? sfc.template.content.replaceAll('@tap', '@click') : sfc.template.content }
    } else mod = evaluate(source, load, dirname(file))
    cache.set(file, mod)
    return mod
  }
  return { load: (rel) => load(resolve(SRC, rel)), calls, toasts, changeSession: (event = { otherTab: false }) => { for (const fn of [...sessionListeners]) fn(event) }, names: () => calls.map((c) => c[0]),
    /** 与 services/api.js 收到 4010 时一样：先清会话并通知（带过期前的用户编号），请求随后才报错 */
    expireSession() { const user = globalThis.uni.getStorageSync('checkba_user'); for (const k of ['checkba_user', 'checkba_session_id']) globalThis.uni.removeStorageSync(k); for (const fn of [...sessionListeners]) fn({ otherTab: false, expired: true, userId: (user && user.id) || '' }) },
  }
}

export const settle = async () => { for (let i = 0; i < 6; i++) { await new Promise((r) => setImmediate(r)); await Vue.nextTick() } }

/** 与真的 vue-i18n（legacy 模式）一样：$t 挂在每个组件自己身上，卸载时删掉。卸载之后还用 this.$t 的，在这里就会报错 */
export const i18nLikeProduct = {
  beforeCreate() { this.$t = t },
  unmounted() { delete this.$t },
}

const mounted = new Set()
/** 断言中途失败时也要卸载：组件挂着零点定时器，进程会一直等它。 */
export const cleanup = () => { for (const off of [...mounted]) off() }

export function mount(component, props, on = {}) {
  const el = document.createElement('div')
  document.body.append(el)
  const state = Vue.reactive({ ...props })
  const emitted = [], ready = []
  const listeners = Object.fromEntries((component.emits || []).map((name) => [
    'on' + name.replace(/(^|-)(\w)/g, (_, __, c) => c.toUpperCase()),
    (...args) => { if (name === 'ready-change') ready.push(args[0]); else emitted.push([name, ...args]); if (on[name]) on[name](...args) },
  ]))
  let vm
  const app = Vue.createApp({ render: () => Vue.h(component, { ...state, ...listeners, ref: (r) => { if (r) vm = r } }) })
  app.directive('awd-modal', {})
  app.mixin(i18nLikeProduct)
  app.config.globalProperties.$i18n = { locale: 'zh-CN' }
  app.config.globalProperties.$te = (key) => t(key) !== key
  app.config.compilerOptions.isCustomElement = (tag) => ['view', 'text'].includes(tag)
  app.config.warnHandler = (msg) => { if (/Failed to resolve|not defined|Invalid prop/.test(msg)) throw new Error(msg) }
  app.mount(el)
  const unmount = () => { if (mounted.delete(unmount)) { app.unmount(); el.remove() } }
  mounted.add(unmount)
  return {
    el, state, emitted, ready, vm: () => vm,
    $: (s) => el.querySelector(s), $$: (s) => [...el.querySelectorAll(s)], text: () => el.textContent.replace(/\s+/g, ' ').trim(),
    unmount,
  }
}
