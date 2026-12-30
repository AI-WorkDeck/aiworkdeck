<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <section class="courtlistener-connector" :aria-label="$t('courtlistener.title')">
    <header><h3>{{ $t('courtlistener.title') }}</h3><span>{{ $t(state.enabled ? 'courtlistener.enabled' : 'mcp.disabled') }}</span></header>
    <p>{{ $t('courtlistener.description') }}</p>
    <div>
      <label for="courtlistener-token">{{ $t('courtlistener.token') }}</label>
      <input id="courtlistener-token" v-model="token" type="password" autocomplete="new-password" spellcheck="false" maxlength="512" dir="ltr" :disabled="!!busy || !state.scopeToken" :placeholder="state.configured ? $t('mcp.tokenHint') : ''" @keydown.enter="onTokenEnter" />
      <div class="connector-actions">
        <component class="connector-button" :is="'button'" type="button" :disabled="!!busy || !token.trim() || !state.scopeToken" @click="saveToken">{{ $t('common.save') }}</component>
        <component class="connector-button" :is="'button'" type="button" :disabled="!!busy || !state.configured" @click="run('toggle')">{{ $t(state.enabled ? 'mcp.disable' : 'mcp.enable') }}</component>
        <component class="connector-button" :is="'button'" type="button" :disabled="!!busy || !state.enabled || !state.configured" @click="run('test')">{{ $t('mcp.test') }}</component>
        <component class="connector-button" :is="'button'" type="button" :disabled="!!busy || !state.configured" @click="run('clear')">{{ $t('courtlistener.clear') }}</component>
      </div>
    </div>
    <component class="connector-button token-link" :is="'button'" type="button" @click="openTokenPage">{{ $t('courtlistener.getToken') }} ↗</component>
    <p v-if="busy || notice" role="status">{{ busy ? $t(busy === 'test' ? 'mcp.testing' : 'common.loading') : $t(notice) }}</p>
    <p v-if="error" class="connector-error" role="alert">{{ $t(error) }}</p>
    <component class="connector-button" :is="'button'" v-if="error && !state.scopeToken" type="button" :disabled="!!busy" @click="load">{{ $t('common.retry') }}</component>
  </section>
</template>
<script>
import { getCourtListener, saveCourtListener, testCourtListener, getApiBaseUrl, getCloudAccountGeneration } from '@/services/api.js'
import { getCurrentUser } from '@/utils/auth.js'
import { openExternalUrl } from '@/utils/externalLink.js'
export default {
  name: 'CourtListenerConnectorCard',
  data: () => ({ state: {}, token: '', busy: '', error: '', notice: '' }),
  mounted() {
    this._alive = true
    this._identity = this.identity()
    this._version = 0
    this.load()
    this._timer = setInterval(() => this.checkIdentity(), 1000)
  },
  beforeUnmount() { this._alive = false; this.token = ''; clearInterval(this._timer) },
  methods: {
    identity() { return JSON.stringify([getApiBaseUrl(), getCurrentUser()?.id, getCloudAccountGeneration()]) },
    checkIdentity() {
      if (!this._alive) return false
      if (this.identity() === this._identity) return true
      this._identity = this.identity(); this.token = ''; this.state = {}; this.error = ''; this.notice = ''; this.load()
      return false
    },
    current(owner, version) { return this._alive && owner === this.identity() && version === this._version },
    async load() {
      const owner = this._identity, version = ++this._version
      this.busy = 'load'
      try { const state = await getCourtListener(); if (this.current(owner, version)) { this.state = state; this.error = '' } }
      catch (e) { if (this.current(owner, version)) this.error = 'common.failed' }
      finally { if (this.current(owner, version)) this.busy = '' }
    },
    // uni-h5's $nne wrapper forwards only key/code on <uni-input>, dropping isComposing/keyCode/repeat.
    // Resolve the currently dispatching native keydown event via window.event (same pattern as FileTree.vue:treeInputEvent).
    onTokenEnter(event) {
      const native = typeof window !== 'undefined' && window.event?.type === 'keydown' ? window.event : event
      if (!native?.isComposing && native?.keyCode !== 229 && !native?.repeat) this.saveToken()
    },
    saveToken() { if (!this.token.trim()) return; return this.run('save') },
    async run(action) {
      if (!this.checkIdentity() || this.busy || !this.state.scopeToken) return
      const owner = this._identity, version = ++this._version, scope = this.state.scopeToken
      const update = action === 'clear' ? { clearToken: true } : action === 'toggle' ? { enabled: !this.state.enabled } : { token: this.token.trim() }
      this.busy = action; this.error = ''; this.notice = ''; this.token = ''
      try {
        const state = action === 'test' ? await testCourtListener(scope) : await saveCourtListener(update, scope)
        if (!this.current(owner, version)) return
        this.state = state
        this.notice = action === 'test' ? 'mcp.tested' : 'courtlistener.saved'
      } catch (e) {
        if (!this.current(owner, version)) return
        const code = e?.data?.errorCode
        const key = code === 'unauthorized' || code === 'forbidden' ? 'unauthorized' : code === 'rate_limited' ? 'rate_limited' : code === 'network_error' ? 'network_error' : ''
        this.error = key ? 'courtlistener.' + key : 'common.failed'
      } finally { if (this.current(owner, version)) this.busy = '' }
    },
    openTokenPage() { openExternalUrl('https://www.courtlistener.com/profile/api/') },
  },
}
</script>
<style scoped>
.courtlistener-connector { padding: 12px 14px; margin-block: 0 12px; border: 1px solid var(--awd-border); border-radius: 8px; background: var(--awd-surface); color: var(--awd-text); min-width: 0; }
header { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 8px; }
h3 { margin: 0; font-size: 14px; font-weight: 600; }
header span, p { color: var(--awd-text-2); font-size: 12px; line-height: 1.6; overflow-wrap: anywhere; }
p { margin: 4px 0 0; }
label { display: block; margin-block-end: 4px; font-size: 12px; }
input { box-sizing: border-box; width: 100%; min-width: 0; min-height: 36px; padding: 8px; background: var(--awd-surface); color: var(--awd-text); border: 1px solid var(--awd-border); border-radius: 4px; font: inherit; }
.connector-actions { display: flex; flex-wrap: wrap; gap: 8px; margin-block-start: 8px; }
.connector-button { margin: 0; padding: 4px 12px; background: var(--awd-surface); color: var(--awd-text); border: 1px solid var(--awd-border); border-radius: 6px; cursor: pointer; font-family: inherit; font-size: 12px; line-height: 1.5; overflow-wrap: anywhere; }
.connector-button:hover:not(:disabled) { background: var(--awd-accent-soft); color: var(--awd-accent-text); }
.connector-button:disabled { opacity: .5; cursor: default; }
.connector-button:focus-visible, input:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text); outline-offset: var(--awd-focus-offset, 2px); }
.token-link { margin-block-start: 8px; padding-inline: 0; border: 0; background: transparent; color: var(--awd-accent-text); }
.connector-error { color: var(--awd-danger-text); }
</style>
