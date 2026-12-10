// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { mergePluginCatalog, isPluginUpdateAvailable, isNewerVersion } from '../../src/utils/marketUpdates.js'
import { formatDownloads, isChineseOnly } from '../../src/utils/marketContent.js'
import { applyPluginUpdate } from '../../src/utils/pluginUpdateFlow.js'
import { isVerdictless, marketFailureText, pluginLanded } from '../../src/utils/marketActionFailure.js'
import { APP_LANGUAGE_EVENT } from '../../src/utils/appLanguage.js'
import { APP_THEME_EVENT } from '../../src/utils/appTheme.js'

const detail = readFileSync(new URL('../../src/components/MarketDetailPane.vue', import.meta.url), 'utf8')
const pane = readFileSync(new URL('../../src/components/MarketPane.vue', import.meta.url), 'utf8')
const quiet = { log() {}, warn() {}, error() {} }
const localPlugin = (extra = {}) => ({ id: 'project-im', version: '0.1.1', enabled: true, permissions: ['im'], ...extra })
const remotePlugin = (extra = {}) => ({ id: 'project-im', name: 'Project chat', version: '0.2.0', installed: true, updatable: true, permissions: ['im', 'file_write'], ...extra })
const pricingSource = readFileSync(new URL('../../src/utils/marketPricing.js', import.meta.url), 'utf8').replace(/^import .*$/gm, '').replaceAll('export function', 'function')
const { paidState, canInstall } = new Function(pricingSource + '\nreturn { paidState, canInstall }')()

function method(source, name, deps) {
  const match = new RegExp(`\\n    (?:async )?${name}\\([^\\n]*\\) \\{`).exec(source)
  assert.ok(match, `SFC method ${name} exists`)
  const end = source.indexOf('\n    },', match.index)
  assert.ok(end > match.index)
  return new Function(...Object.keys(deps), `return ({${source.slice(match.index, end + 6)}}).${name}`)(...Object.values(deps))
}

function harness(kind = 'detail', { local = localPlugin(), remote = remotePlugin(), confirm = true, installFails = false, enableFails = false, accountConnected = true } = {}) {
  const state = { local, remote, installFails, enableFails, accountConnected }
  const calls = [], toasts = [], confirmations = [], events = []
  const translate = (key, vars = {}) => key + (Object.keys(vars).length ? JSON.stringify(vars) : '')
  const deps = {
    mergePluginCatalog, isPluginUpdateAvailable, paidState, canInstall, formatDownloads, isChineseOnly, applyPluginUpdate, isVerdictless, marketFailureText, pluginLanded,
    refreshEntitlements: async () => { if (state.purchaseOnRefresh) state.remote.purchased = true },
    requireAccount: async () => { state.accountConnected = true; return true },
    errorText: (e, fallback) => e?.message || fallback, console: quiet, PERMISSION_LABELS: { im: 'Chat', file_write: 'Write files' }, CATEGORY_LABELS: {},
    uni: {
      showModal(options) { confirmations.push(options); options.success({ confirm }) },
      showToast(options) { toasts.push(options.title) },
      $emit(event) { events.push({ event, local: structuredClone(state.local) }) },
    },
    getPlugins: async () => state.getPlugins ? state.getPlugins() : (state.local ? [structuredClone(state.local)] : []),
    getPluginMarket: async () => ({ plugins: [structuredClone(state.remote)], accountConnected: state.accountConnected }),
    getBundledPlugins: async () => ({ plugins: [{ id: 'project-im', version: '0.1.0', bundled: true, installed: true }] }),
    getSkills: async () => [], getSkillMarket: async () => ({ skills: [] }),
    getPluginSettings: async () => state.getSettings ? state.getSettings() : ({ settings: [{ key: 'endpoint', value: 'saved' }] }),
    getContributedStyleProfiles: async () => ({ profiles: state.local?.enabled ? [{ pluginId: 'project-im', id: 'style' }] : [] }),
    getContributedThemes: async () => state.getThemes ? state.getThemes() : ({ themes: state.local?.enabled ? [{ pluginId: 'project-im', id: 'theme' }] : [] }),
    installMarketPlugin: async id => {
      calls.push(['install', id])
      if (state.installFails) throw Error('signature rejected')
      if (state.installThrows) { const e = state.installThrows; if (e.landed) state.local = localPlugin({ version: state.remote.version, permissions: [...state.remote.permissions], enabled: false }); throw e.error }
      state.local = localPlugin({ version: state.remote.version, permissions: [...state.remote.permissions], enabled: false, ...state.actualInstalled })
    },
    installBundledPlugin: async id => { calls.push(['bundled', id]); throw Error('must not install an older bundled copy') },
    setPluginEnabled: async (id, enabled) => {
      calls.push(['enabled', id, enabled])
      if (state.enableFails) throw Error('requires newer host')
      state.local.enabled = enabled
    },
    isAccountLoginRetry: () => false,
    pendingToolChanges: plugin => Array.isArray(plugin?.pendingToolChanges) ? plugin.pendingToolChanges : [],
    promptToolApproval: async plugin => { calls.push(['approve-tools', plugin.id, plugin.toolApprovalToken]); state.local.pendingToolChanges = []; return true },
  }
  const vm = {
    $t: translate, spec: { kind: 'plugin', id: 'project-im' },
    accountConnected,
    installedInfo: state.local && structuredClone(state.local), marketInfo: structuredClone(state.remote),
    busy: false, pluginBusyId: '', pluginActionError: '', pluginActionHint: '',
    reloadGeneration: 0, contributionGeneration: 0, settingsGeneration: 0,
    pluginActionErrors: {}, pluginActionHints: {}, pluginFailedTargets: {}, plugins: state.local ? [structuredClone(state.local)] : [],
    loadContribution: async () => {}, stopPackPoll() {},
    loadSkills: async () => {}, loadMarket: async () => {},
  }
  const source = kind === 'detail' ? detail : pane
  const names = kind === 'detail'
    ? ['reload', 'loadContribution', 'notifyChanged', 'doInstallPlugin', 'actionFailureText', 'installLandedDespite', 'onPluginToggle', 'onPurchasedRefresh', 'loginThenContinue', 'reviewToolChanges', 'onOtherSurfaceAction']
    : ['reloadAll', 'loadPlugins', 'loadPluginMarket', 'installPlugin', 'notifyMarketChanged', 'installedPluginVersion', 'pluginUpdateAvailable', 'onToggle', 'permissionLabel', 'marketAction', 'refreshPluginPurchase', 'loginThenInstall']
  for (const name of names) vm[name] = method(source, name, deps).bind(vm)
  if (kind === 'detail') {
    for (const name of ['display', 'sourceText', 'pendingToolChangeCount', 'pluginUpdateAvailable', 'isBuiltinRedaction', 'paidStateValue', 'needsPurchase', 'pluginPermissionText']) {
      Object.defineProperty(vm, name, { get: method(source, name, deps).bind(vm) })
    }
  }
  return {
    vm, state, calls, toasts, confirmations, events,
    reload: () => kind === 'detail' ? vm.reload() : vm.reloadAll(),
    install: () => kind === 'detail' ? vm.doInstallPlugin() : vm.installPlugin(state.remote),
    error: () => kind === 'detail' ? vm.pluginActionError : vm.pluginActionErrors['project-im'],
    hint: () => kind === 'detail' ? vm.pluginActionHint : vm.pluginActionHints['project-im'],
  }
}

test('detail identifies local and latest versions separately and chooses the online update over bundled metadata', async () => {
  const h = harness()
  await h.reload()
  assert.equal(h.vm.marketInfo.version, '0.2.0')
  assert.ok(!h.vm.marketInfo.bundled)
  assert.equal(h.vm.display.version, '0.1.1')
  assert.equal(h.vm.pluginUpdateAvailable, true)
  assert.match(detail, /market.installedVersion/)
  assert.match(detail, /market.latestVersion/)
})

test('legacy bundled redaction continues to use its installed version and app update route', () => {
  const h = harness()
  h.vm.spec = { kind: 'skill', id: 'desensitize' }
  assert.equal(h.vm.isBuiltinRedaction, true)
  assert.equal(h.vm.display.version, '0.1.1')
  assert.equal(h.vm.pluginUpdateAvailable, false)
  assert.match(detail, /v-if="isBuiltinRedaction"[\s\S]*?goToBuiltinUpdates/)
})

test('a late detail refresh cannot overwrite the version fetched after updating', async () => {
  const h = harness()
  let releaseOld
  h.state.getPlugins = () => new Promise(resolve => { releaseOld = resolve })
  const oldReload = h.reload()
  h.state.getPlugins = null
  h.state.local = localPlugin({ version: '0.2.0' })
  await h.reload()
  releaseOld([localPlugin()])
  await oldReload
  assert.equal(h.vm.display.version, '0.2.0')
  assert.equal(h.vm.pluginUpdateAvailable, false)
})

test('failed local refresh retains the installed version instead of presenting an installed plugin as new', async () => {
  const h = harness()
  h.state.getPlugins = async () => { throw Error('temporarily unavailable') }
  await h.reload()
  assert.equal(h.vm.display.version, '0.1.1')
  assert.equal(h.vm.installedInfo.enabled, true)
})

test('open detail refreshes after manual update checks and removes its listener on unmount', () => {
  const handlers = new Map()
  const uni = {
    $on: (event, fn) => handlers.set(event, fn),
    $off: event => handlers.delete(event),
  }
  const reloads = []
  let previewUpdates = 0
  const vm = { reload: (...args) => { reloads.push(args) }, loadContribution() {}, pushThemePreview() { previewUpdates++ }, stopPackPoll() {}, contributionGeneration: 0, settingsGeneration: 0, reloadGeneration: 0 }
  vm.onUpdatesChecked = method(detail, 'onUpdatesChecked', {}).bind(vm)
  const lifecycle = name => {
    const start = detail.indexOf(`  ${name}() {`)
    const end = detail.indexOf('\n  },', start)
    return new Function('uni', 'APP_THEME_EVENT', 'APP_LANGUAGE_EVENT', `return ({${detail.slice(start, end + 5)}}).${name}`).call(null, uni, APP_THEME_EVENT, APP_LANGUAGE_EVENT)
  }
  lifecycle('mounted').call(vm)
  handlers.get(APP_THEME_EVENT)()
  handlers.get(APP_LANGUAGE_EVENT)()
  assert.equal(previewUpdates, 2)
  handlers.get('awd:market-update-checked')()
  assert.deepEqual(reloads, [[], [false]], 'background checks only refresh metadata')
  lifecycle('beforeUnmount').call(vm)
  assert.equal(handlers.has('awd:market-update-checked'), false)
  assert.equal(handlers.has(APP_THEME_EVENT), false)
  assert.equal(handlers.has(APP_LANGUAGE_EVENT), false)
})

test('background version checks preserve an unsaved plugin settings draft', async () => {
  const h = harness()
  h.vm.settingsDraft = { endpoint: 'unsaved input' }
  h.vm.loadContribution = async () => { h.vm.settingsDraft = { endpoint: 'saved value' } }
  await h.vm.reload(false)
  assert.deepEqual(h.vm.settingsDraft, { endpoint: 'unsaved input' })
  assert.equal(h.vm.marketInfo.version, '0.2.0')
  await h.vm.reload()
  assert.deepEqual(h.vm.settingsDraft, { endpoint: 'saved value' })
})

for (const kind of ['detail', 'pane']) {
  test(`${kind}: update confirms the new permissions, preserves enabled state and refreshes external lists`, async () => {
    const h = harness(kind)
    await h.reload()
    await h.install()
    assert.equal(h.confirmations[0].title, 'market.confirmUpdatePluginTitle')
    assert.match(h.confirmations[0].content, /Write files/)
    assert.match(h.confirmations[0].content, /0.2.0/)
    assert.deepEqual(h.calls, [['install', 'project-im'], ['enabled', 'project-im', true]])
    assert.equal(h.state.local.version, '0.2.0')
    assert.equal(h.state.local.enabled, true)
    assert.ok(h.events.some(e => e.event === 'awd:market-changed' && e.local.version === '0.2.0' && e.local.enabled))
    assert.deepEqual(h.toasts, ['market.updatedToast'])
  })

  test(`${kind}: update of a disabled plugin stays disabled`, async () => {
    const h = harness(kind, { local: localPlugin({ enabled: false }) })
    await h.install()
    assert.deepEqual(h.calls, [['install', 'project-im']])
    assert.equal(h.state.local.enabled, false)
    assert.deepEqual(h.toasts, ['market.updatedToast'])
  })

  test(`${kind}: a fresh install keeps the safe disabled default`, async () => {
    const h = harness(kind, { local: null, remote: remotePlugin({ installed: false, updatable: false }) })
    await h.install()
    assert.equal(h.confirmations[0].title, 'market.confirmInstallPluginTitle')
    assert.deepEqual(h.calls, [['install', 'project-im']])
    assert.equal(h.state.local.enabled, false)
    assert.ok(h.toasts.every(t => !t.includes('updatedToast')))
  })

  test(`${kind}: a failed update stays visible and can be retried without a false success`, async () => {
    const h = harness(kind, { installFails: true })
    await h.install()
    assert.match(h.error(), /market.updateFailed.*signature rejected/)
    assert.equal(h.state.local.version, '0.1.1')
    assert.equal(h.events.filter(e => e.event !== 'awd:market-action').length, 0, 'nothing changed, so no change event')
    assert.ok(h.toasts.every(t => !t.includes('updatedToast')))
    h.state.installFails = false
    await h.install()
    assert.equal(h.error(), '')
    assert.equal(h.state.local.version, '0.2.0')
    assert.equal(h.toasts.at(-1), 'market.updatedToast')
  })

  test(`${kind}: failed re-enable reports an updated disabled plugin and the enable switch can retry`, async () => {
    const h = harness(kind, { enableFails: true })
    await h.install()
    assert.match(h.hint(), /market.updatedDisabledHint.*requires newer host/)
    assert.ok(!h.error())
    assert.equal(h.state.local.version, '0.2.0')
    assert.equal(h.state.local.enabled, false)
    assert.ok(h.events.some(e => e.local.version === '0.2.0' && e.local.enabled === false))
    assert.ok(h.toasts.every(t => !t.includes('updateFailed') && !t.includes('updatedToast')))
    h.state.enableFails = false
    if (kind === 'detail') await h.vm.onPluginToggle(true)
    else await h.vm.onToggle(h.vm.plugins[0], true)
    assert.equal(h.hint(), '')
    assert.equal(h.state.local.enabled, true)
  })

  test(`${kind}: canceling permission approval leaves the plugin untouched`, async () => {
    const h = harness(kind, { confirm: false })
    await h.install()
    assert.deepEqual(h.calls, [])
    assert.equal(h.vm.busy, false)
    assert.equal(h.vm.pluginBusyId, '')
  })

  test(`${kind}: revoked plugins cannot be updated`, async () => {
    const h = harness(kind, { local: localPlugin({ revokedReason: 'revoked' }) })
    await h.install()
    assert.equal(h.confirmations.length, 0)
    assert.deepEqual(h.calls, [])
  })
}

for (const kind of ['detail', 'pane']) {
  test(`${kind}: installed paid update requires the current account entitlement`, async () => {
    const h = harness(kind, { remote: remotePlugin({ priceCents: 1000, purchased: false }) })
    await h.install()
    assert.deepEqual(h.calls, [])
    assert.equal(h.confirmations.length, 0)
    if (kind === 'detail') assert.equal(h.vm.needsPurchase, true)
    else assert.equal(h.vm.marketAction(h.state.remote, true), 'buy')
    h.state.purchaseOnRefresh = true
    if (kind === 'detail') await h.vm.onPurchasedRefresh()
    else await h.vm.refreshPluginPurchase(h.state.remote)
    assert.equal(h.confirmations[0].title, 'market.confirmUpdatePluginTitle')
    assert.equal(h.state.local.version, '0.2.0')
    assert.equal(h.state.local.enabled, true)
  })

  test(`${kind}: disconnected paid update can resume after login and entitlement refresh`, async () => {
    const h = harness(kind, { remote: remotePlugin({ priceCents: 1000, purchased: false }), accountConnected: false })
    await h.install()
    assert.deepEqual(h.calls, [])
    if (kind === 'detail') assert.equal(h.vm.paidStateValue, 'need-account')
    else assert.equal(h.vm.marketAction(h.state.remote, true), 'need-account')
    h.state.purchaseOnRefresh = true
    if (kind === 'detail') await h.vm.loginThenContinue()
    else await h.vm.loginThenInstall('plugin', h.state.remote)
    assert.equal(h.state.local.version, '0.2.0')
    assert.equal(h.state.local.enabled, true)
  })

  for (const [change, actualInstalled] of [
    ['version', { version: '0.3.0' }],
    ['permissions', { permissions: ['im', 'file_write', 'network'] }],
  ]) {
    test(`${kind}: changed installed ${change} never auto-enables unconfirmed code`, async () => {
      const h = harness(kind)
      h.state.actualInstalled = actualInstalled
      await h.install()
      assert.deepEqual(h.calls, [['install', 'project-im']])
      assert.equal(h.state.local.enabled, false)
      assert.match(h.hint(), /market.updateConfirmationChangedHint/)
      assert.ok(!h.error())
      if (kind === 'detail' && change === 'permissions') {
        assert.match(h.vm.pluginPermissionText, /network/)
        assert.doesNotMatch(h.confirmations[0].content, /network/)
      }
    })
  }

  test(`${kind}: failure to read the installed manifest leaves the new plugin disabled`, async () => {
    const h = harness(kind)
    h.state.getPlugins = async () => { throw Error('read unavailable') }
    await h.install()
    assert.deepEqual(h.calls, [['install', 'project-im']])
    assert.equal(h.state.local.version, '0.2.0')
    assert.equal(h.state.local.enabled, false)
    assert.match(h.hint(), /market.updateVerificationFailedHint/)
    assert.ok(!h.error())
    const displayed = kind === 'detail' ? h.vm.installedInfo : h.vm.plugins[0]
    assert.equal(displayed.enabled, false)
    assert.equal(displayed.version, '')
  })
}

test('update controls render native keyboard-accessible buttons with disabled state', () => {
  assert.match(detail, /<component\s+:is="'button'"\s+v-else-if="pluginUpdateAvailable && !needsPurchase"[\s\S]*?:disabled="busy"[\s\S]*?@click="doInstallPlugin"/)
  assert.match(pane, /<component\s+:is="'button'"[\s\S]*?:disabled="!!pluginBusyId"[\s\S]*?@click="installPlugin\(m\)"/)
  assert.match(detail, /marketInfo && \(!installedInfo \|\| pluginUpdateAvailable\) && needsPurchase/)
})

// 插件工具权限升级（0.86.1）：更新确认框只列插件级权限；新版若有权限升高的工具，更新完成后逐个工具征得同意
for (const kind of ['detail', 'pane']) test(`${kind}: an update with escalated tools asks for tool approval with the shown token`, async () => {
  const h = harness(kind)
  h.state.actualInstalled = { pendingToolChanges: [{ name: 'project_im_delete', reasons: ['new'], after: { access: 'destructive' } }], toolApprovalToken: 'tok-9' }
  await h.install()
  assert.deepEqual(h.calls.filter(c => c[0] === 'approve-tools'), [['approve-tools', 'project-im', 'tok-9']])
})
for (const kind of ['detail', 'pane']) test(`${kind}: an update without tool escalation does not ask again`, async () => {
  const h = harness(kind)
  await h.install()
  assert.equal(h.calls.filter(c => c[0] === 'approve-tools').length, 0)
})

for (const local of [
  localPlugin({ name: 'Local portal', author: 'Local author' }),
  localPlugin({ name: 'Local portal', author: 'Local author', devInstalled: true, installationSource: 'local' }),
]) test('local plugin keeps local source and metadata despite a matching catalogue ID', async () => {
  const h = harness('detail', { local, remote: remotePlugin({ downloads: 1234, author: 'Marketplace author' }) })
  await h.reload()
  assert.equal(h.vm.sourceText, 'market.sourceLocal')
  assert.equal(h.vm.display.downloads, '')
  assert.equal(h.vm.display.name, 'Local portal')
  assert.equal(h.vm.display.author, 'Local author')
  assert.equal(h.vm.pluginUpdateAvailable, true, 'the separately confirmed update route remains available')
})

test('verified market install retains source offline and catalogue downloads online', async () => {
  const h = harness('detail', { local: localPlugin({ installationSource: 'market' }), remote: remotePlugin({ downloads: 1234 }) })
  await h.reload()
  assert.equal(h.vm.sourceText, 'market.sourceOfficialMarket')
  assert.equal(h.vm.display.downloads, '1234') // X53: zh-CN (harness default) keeps 4 digits; en would read 1.2K
  h.vm.marketInfo = null
  assert.equal(h.vm.sourceText, 'market.sourceOfficialMarket')
  assert.equal(h.vm.display.downloads, '')
})

test('uninstalled catalogue entries retain downloads and bundled entries retain their own source', () => {
  const h = harness('detail', { local: null, remote: remotePlugin({ downloads: 1234 }) })
  assert.equal(h.vm.sourceText, 'market.sourceOfficialMarket')
  assert.equal(h.vm.display.downloads, '1234') // X53: zh-CN (harness default) keeps 4 digits; en would read 1.2K
  h.vm.installedInfo = localPlugin({ installationSource: 'bundled' })
  assert.equal(h.vm.sourceText, 'pluginPlatform.bundled')
  assert.equal(h.vm.display.downloads, '')
})

test('detail enable and disable immediately refresh theme and style contributions without a sidebar event', async () => {
  const h = harness('detail', { local: localPlugin({ enabled: false }) })
  await h.reload()
  assert.deepEqual(h.vm.ownThemes, [])
  await h.vm.onPluginToggle(true)
  assert.deepEqual(h.vm.ownThemes, [{ pluginId: 'project-im', id: 'theme' }])
  assert.deepEqual(h.vm.ownStyleProfiles, [{ pluginId: 'project-im', id: 'style' }])
  await h.vm.onPluginToggle(false)
  assert.deepEqual(h.vm.ownThemes, [])
  assert.deepEqual(h.vm.ownStyleProfiles, [])
})

test('a theme response from before disabling cannot restore removed contributions', async () => {
  const h = harness()
  await h.reload()
  let releaseOld, requested
  const started = new Promise(resolve => { requested = resolve })
  h.state.getThemes = () => new Promise(resolve => { releaseOld = resolve; requested() })
  const oldLoad = h.vm.loadContribution()
  await started
  h.state.getThemes = null
  await h.vm.onPluginToggle(false)
  releaseOld({ themes: [{ pluginId: 'project-im', id: 'theme' }] })
  await oldLoad
  assert.deepEqual(h.vm.ownThemes, [])
})

test('failed enable retains disabled state and exposes no theme contribution', async () => {
  const h = harness('detail', { local: localPlugin({ enabled: false }), enableFails: true })
  await h.reload()
  await h.vm.onPluginToggle(true)
  assert.equal(h.vm.installedInfo.enabled, false)
  assert.deepEqual(h.vm.ownThemes, [])
  assert.equal(h.events.length, 0)
})


test('detail enable and disable preserve unsaved plugin settings', async () => {
  const h = harness('detail', { local: localPlugin({ enabled: false }) })
  await h.reload()
  h.vm.settingsDraft.endpoint = 'unsaved'
  const settings = h.vm.pluginSettings
  for (const enabled of [true, false]) {
    await h.vm.onPluginToggle(enabled)
    assert.deepEqual(h.vm.settingsDraft, { endpoint: 'unsaved' })
    assert.equal(h.vm.pluginSettings, settings)
  }
})


test('toggling while settings are loading keeps the in-flight settings response', async () => {
  const h = harness('detail', { local: localPlugin({ enabled: false }) })
  let releaseSettings
  h.state.getSettings = () => new Promise(resolve => { releaseSettings = resolve })
  const loading = h.vm.loadContribution()
  await h.vm.onPluginToggle(true)
  releaseSettings({ settings: [{ key: 'endpoint', value: 'saved' }] })
  await loading
  assert.deepEqual(h.vm.pluginSettings, [{ key: 'endpoint', value: 'saved' }])
  assert.deepEqual(h.vm.settingsDraft, { endpoint: 'saved' })
  assert.deepEqual(h.vm.ownThemes, [{ pluginId: 'project-im', id: 'theme' }])
})

// dev-board#2153: aifirm-partner 1.0.10 installed in the backend, but the request timed out on a slow network and the
// detail page said 「需要管理员权限」 and stayed stale.
const timeout = () => Object.assign({}, { errMsg: 'request:fail timeout' })

test('detail: an install that timed out but landed shows the real installed state, not a permissions error', async () => {
  const h = harness('detail', { local: null })
  h.state.installThrows = { error: timeout(), landed: true }
  await h.install()
  assert.equal(h.error(), '')
  assert.equal(h.vm.installedInfo.version, '0.2.0')
  assert.equal(h.toasts.at(-1), 'market.installedUsableHint')
  assert.ok(h.toasts.every(t => !t.includes('installFailedNeedAdmin')))
  assert.equal(h.events.length, 1, 'the market list is told about the install')
})

test('detail: an install that timed out and did not land says so, reloads, and never claims missing admin rights', async () => {
  const h = harness('detail', { local: null })
  h.state.installThrows = { error: timeout(), landed: false }
  let reloads = 0
  const getPlugins = h.state.getPlugins
  h.state.getPlugins = async () => { reloads++; return getPlugins ? getPlugins() : [] }
  await h.install()
  assert.equal(h.error(), 'common.serviceErrorRetryLater')
  assert.ok(!h.error().includes('NeedAdmin'))
  assert.equal(h.vm.installedInfo, null)
  assert.ok(reloads >= 1, 'the page re-reads the real state')
})

test('detail: only an actual 403 reads as missing administrator rights', async () => {
  const h = harness('detail', { local: null })
  h.state.installThrows = { error: Object.assign(new Error(''), { status: 403 }), landed: false }
  await h.install()
  assert.equal(h.error(), 'market.installFailedNeedAdmin')
  const refused = harness('detail', { local: null })
  refused.state.installThrows = { error: Object.assign(new Error('Administrator permission required'), { status: 403 }), landed: true }
  await refused.install()
  assert.equal(refused.error(), 'Administrator permission required', 'a refusal is a verdict: no re-check turns it into success')
})

test('detail: an update that timed out but landed continues the normal update flow (re-enable after the check)', async () => {
  const h = harness('detail')
  h.state.installThrows = { error: timeout(), landed: true }
  await h.install()
  assert.equal(h.error(), '')
  assert.equal(h.state.local.version, '0.2.0')
  assert.equal(h.state.local.enabled, true)
  assert.equal(h.toasts.at(-1), 'market.updatedToast')
})

test('detail: an install that comes up enabled (bundled) says "Installed", not "enable it to use"', async () => {
  const h = harness('detail', { local: null })
  h.state.actualInstalled = { enabled: true }
  await h.install()
  assert.equal(h.error(), '')
  assert.equal(h.toasts.at(-1), 'market.genericInstalledToast')
})

// dev-board#2153 sibling paths (first-time-right type 1): the Marketplace list (incl. Update all / automatic updates via
// applyPluginUpdate) had the same fallback.
const fresh = () => remotePlugin({ installed: false, updatable: false })
test('list: a timed-out install that landed continues instead of claiming missing admin rights', async () => {
  const h = harness('list', { local: null, remote: fresh() })
  h.state.installThrows = { error: timeout(), landed: true }
  await h.install()
  assert.deepEqual(h.calls[0], ['install', 'project-im'], 'the install really ran')
  assert.equal(h.error() || '', '')
  assert.ok(h.toasts.every(t => !t.includes('NeedAdmin')), h.toasts.join(','))
})

test('list: a timed-out install that did not land reloads and uses the catalogue text', async () => {
  const h = harness('list', { local: null, remote: fresh() })
  h.state.installThrows = { error: timeout(), landed: false }
  await h.install()
  assert.equal(h.error(), 'common.serviceErrorRetryLater')
})

test('applyPluginUpdate: a timed-out update that landed still re-enables after the permission check', async () => {
  const calls = []
  let installed = false
  const api = {
    install: async () => { installed = true; throw { errMsg: 'request:fail timeout' } },
    getPlugins: async () => installed ? [{ id: 'p', version: '2.0.0', permissions: ['a'], enabled: false }] : [],
    setEnabled: async (id, on) => { calls.push([id, on]) },
  }
  const { hint } = await applyPluginUpdate({ id: 'p', version: '2.0.0', permissions: ['a'] }, { id: 'p', version: '1.0.0', enabled: true }, api)
  assert.equal(hint, '')
  assert.deepEqual(calls, [['p', true]])
  await assert.rejects(applyPluginUpdate({ id: 'p', version: '3.0.0', permissions: ['a'] }, null, api), e => e.errMsg === 'request:fail timeout',
    'not there at the approved version: the failure stands')
  await assert.rejects(applyPluginUpdate({ id: 'p', version: '2.0.0' }, null, { ...api, install: async () => { throw Object.assign(new Error('nope'), { status: 403 }) } }),
    /nope/, 'a refusal is a verdict, never re-checked into success')
})

test('list: the install toast follows the reloaded enabled state (dev-board#2153 toast sibling)', async () => {
  const off = harness('list', { local: null, remote: fresh() })
  await off.install()
  assert.equal(off.toasts.at(-1), 'market.installedEnableHint')
  const on = harness('list', { local: null, remote: fresh() })
  on.state.actualInstalled = { enabled: true }
  await on.install()
  assert.equal(on.toasts.at(-1), 'market.genericInstalledToast')
})

// dev-board#2170: the detail's "Latest version" never shows a registry version lower than (or equal to) the
// installed one; it uses the same comparison as the update badges and Update all.
test('detail: Latest version shows Up to date unless the registry version is strictly newer', () => {
  const text = method(detail, 'latestVersionText', { isNewerVersion })
  const row = (installed, latest) => text.call({ $t: k => k, installedInfo: { version: installed }, marketInfo: { version: latest } })
  assert.equal(row('1.0.20', '1.0.14'), 'market.upToDate', 'cn litigation-visual on build 7: lower registry entry')
  assert.equal(row('1.0.20', '1.0.20'), 'market.upToDate')
  assert.equal(row('1.0.14', '1.0.20'), 'v1.0.20', 'a genuinely newer version still shows')
  assert.equal(row('1.0.9', '1.0.10'), 'v1.0.10', 'numeric, not string, comparison')
  // R2: wherever the row says Up to date, the Update badge/button and Update all agree (no update offered).
  for (const [i, l] of [['1.0.20', '1.0.14'], ['1.0.20', '1.0.20'], ['1.0.14', '1.0.20']]) {
    assert.equal(row(i, l) !== 'market.upToDate', isPluginUpdateAvailable({ version: l }, { version: i }), `${i} vs ${l}`)
  }
})

test('list: the installed card note uses the same Latest rule (dev-board#2170 sibling)', () => {
  const vm = { $t: k => k, plugins: [{ id: 'lv', version: '1.0.20' }] }
  vm.installedPluginVersion = method(pane, 'installedPluginVersion', {}).bind(vm)
  const text = method(pane, 'latestVersionText', { isNewerVersion }).bind(vm)
  assert.equal(text({ id: 'lv', version: '1.0.14' }), 'market.upToDate')
  assert.equal(text({ id: 'lv', version: '1.0.21' }), 'v1.0.21')
})

test('list: an installed card never prints the bare registry version next to the Installed/Latest note (dev-board#2170 review)', () => {
  const idLine = pane.match(/<text class="card-id">(\{\{ m\.id \}\}[\s\S]*?)<\/text>/)
  assert.ok(idLine, 'card-id line found')
  // The registry version may only appear when there is no installed version (then the note line is absent).
  assert.match(idLine[1], /installedPluginVersion\(m\) \? '' : ' · v' \+ \(m\.version \|\| '1\.0\.0'\)/)
  assert.doesNotMatch(idLine[1].replace(/installedPluginVersion\(m\) \? '' : ' · v' \+ \(m\.version \|\| '1\.0\.0'\)/, ''), /m\.version/)
})

test('list: a plugin installed locally reads Installed (no dead Install button) even when its catalogue entry leaves installed unset (dev-board#2170 sibling)', () => {
  assert.match(pane, /<view v-for="m in pluginCards" :key="m\.id" class="ed-card">/, 'plugin cards render from pluginCards')
  const cards = method(pane, 'pluginCards', {})
  const vm = { plugins: [{ id: 'calendar', version: '1.1.16' }], marketPlugins: [{ id: 'calendar', version: '1.1.16' }, { id: 'voice', version: '1.0.23' }, { id: 'lv', version: '1.0.24', installed: true }] }
  const out = cards.call(vm)
  assert.equal(out[0].installed, true, 'bundled entry with a local install (offline registry) is installed')
  assert.equal(out[1].installed, undefined, 'not installed locally stays as is')
  assert.equal(out[2], vm.marketPlugins[2], 'entries already marked installed are untouched')
})

// dev-board#2153 R3 (Q, build 9, send-back type 4): a held install timed out on the detail page, the lawyer retried from
// the left list, the retry installed, but the detail kept 「暂时连不上插件广场」 under the toggle and showed 加载失败
// (not progress) during the retry.
test('detail: a failed install line clears once a later reload shows the plugin installed (retry from the list)', async () => {
  const h = harness('detail', { local: null })
  h.state.installThrows = { error: timeout(), landed: false }
  await h.install()
  assert.equal(h.error(), 'common.serviceErrorRetryLater')
  h.vm.onOtherSurfaceAction({ id: 'project-im', busy: true })
  assert.equal(h.vm.busy, true, 'the detail shows progress while the list installs')
  assert.equal(h.error(), '', 'no old failure while the retry runs')
  h.state.local = localPlugin({ version: '0.2.0', enabled: false })
  await h.vm.onOtherSurfaceAction({ id: 'project-im', busy: false })
  assert.equal(h.vm.busy, false)
  assert.equal(h.vm.installedInfo.version, '0.2.0')
  assert.equal(h.error(), '')
})

test('detail: the stale failure also clears on a plain refresh (sidebar change event) once the install landed', async () => {
  const h = harness('detail', { local: null })
  h.state.installThrows = { error: timeout(), landed: false }
  await h.install()
  assert.ok(h.error())
  await h.reload()
  assert.ok(h.error(), 'still not installed: the failure stays')
  h.state.local = localPlugin({ version: '0.2.0', enabled: false })
  await h.reload()
  assert.equal(h.error(), '')
})

test('detail: a failed update stays visible while the old version is still installed', async () => {
  const h = harness('detail', { installFails: true })
  await h.install()
  assert.match(h.error(), /market.updateFailed/)
  await h.reload()
  assert.match(h.error(), /market.updateFailed/, 'reload alone does not hide a real update failure')
})

test('detail: another item being installed elsewhere, or the detail already busy, changes nothing', () => {
  const h = harness('detail', { local: null })
  h.vm.pluginActionError = 'x'
  h.vm.onOtherSurfaceAction({ id: 'other', busy: true })
  assert.equal(h.vm.busy, false)
  assert.equal(h.error(), 'x')
  h.vm.busy = true
  h.vm.onOtherSurfaceAction({ id: 'project-im', busy: true })
  h.vm.onOtherSurfaceAction({ id: 'project-im', busy: false })
  assert.equal(h.vm.busy, true, 'its own install keeps the busy state')
})

test('list (sibling): a failed install line clears once a reload shows it installed; the list announces start and end', async () => {
  const h = harness('list', { local: null, remote: fresh() })
  h.state.installThrows = { error: timeout(), landed: false }
  await h.install()
  assert.equal(h.error(), 'common.serviceErrorRetryLater')
  assert.deepEqual(h.events.filter(e => e.event === 'awd:market-action').length, 2)
  await h.reload()
  assert.ok(h.error())
  h.state.local = localPlugin({ version: '0.2.0', enabled: false })
  await h.reload()
  assert.equal(h.error(), '')
})

test('sidebar install announces start and end to the open detail', () => {
  const side = readFileSync(new URL('../../src/components/MarketSidebarPanel.vue', import.meta.url), 'utf8')
  for (const fn of ['installPluginRow', 'installSkillRow']) {
    const body = side.slice(side.indexOf('async ' + fn + '('), side.indexOf('\n    },', side.indexOf('async ' + fn + '(')))
    assert.match(body, /\$emit\('awd:market-action', \{ id: row\.id, busy: true \}\)/, fn)
    assert.match(body, /finally \{[\s\S]*\$emit\('awd:market-action', \{ id: row\.id, busy: false \}\)/, fn)
  }
  assert.match(detail, /uni\.\$on\('awd:market-action', this\.onOtherSurfaceAction\)/)
  assert.match(detail, /uni\.\$off\('awd:market-action', this\.onOtherSurfaceAction\)/)
})
