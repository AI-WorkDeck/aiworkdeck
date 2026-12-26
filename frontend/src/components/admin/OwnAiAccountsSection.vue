<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-FileCopyrightText: 2026 Lovecast Inc. -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later AND MIT -->
<!--
  "Which AI to use" settings section + current-account model selector + official billing footer
  (dev-board#2863, PLAN.md §4, INTERFACE.md §§1–3, settings.png).

  Structure adapted in Vue from Orca's AccountsPane.tsx, account-directory.tsx, and
  DeepSeekAccountsSection.tsx (https://github.com/stablyai/orca, commit
  a976dd5a0f49b003dd15ee8c0f565bb45d609e12, MIT License).

  Hidden automatically outside desktop (no host.ownAi) or when GET /api/ai/own-account returns 404.
-->
<template>
  <view class="own-ai-host">
    <view v-if="visible" class="own-ai-root">
      <!-- Section 1: Which AI to use -->
      <view class="own-ai-section">
        <text class="own-ai-heading">{{ $t('admin.ownAi.sectionTitle') }}</text>
        <text class="own-ai-sub">{{ $t('admin.ownAi.sectionSubtitle') }}</text>

        <!-- Backend just started and hasn't received accounts from desktop yet (INTERFACE.md §2) -->
        <view v-if="loaded && !backendReady" class="awd-set-note info own-ai-banner" role="status">
          <text>{{ $t('admin.ownAi.preparingNotice') }}</text>
        </view>

        <!-- The stored account id is one this version cannot use: say so, never pass it off as Official AI -->
        <view v-if="activeUnsupported" class="awd-set-note warn own-ai-banner" role="alert">
          <text>{{ $t('admin.ownAi.activeUnsupportedNotice') }}</text>
        </view>

        <!-- Old database key could not be migrated automatically (INTERFACE.md §1) -->
        <view v-if="legacyStatus === 'kept'" class="awd-set-note warn own-ai-banner">
          <text>{{ $t('admin.ownAi.legacyKeptNotice') }}</text>
        </view>

        <!-- Saved on disk, backend not reachable yet -->
        <view v-if="pendingDelivery" class="awd-set-note info own-ai-banner" role="status">
          <text>{{ $t('admin.ownAi.pendingDeliveryNotice') }}</text>
        </view>

        <!-- Section-level operation error (switch / load failure) -->
        <view v-if="sectionError" class="awd-set-note warn own-ai-banner" role="alert">
          <text>{{ sectionError }}</text>
        </view>

        <view class="own-ai-card" role="list">
          <OwnAiAccountRow
            v-for="row in rows"
            :key="row.id"
            :row="row"
            :expanded="openProvider === row.provider && !row.isOfficial"
            :busy="busyProvider === row.provider || (busyProvider === 'official' && row.isOfficial)"
            :ready="backendReady"
            :external-error="openProvider === row.provider ? rowError : ''"
            :replacement-targets="targetsFor(row.provider)"
            @open-editor="onOpenEditor"
            @close-editor="onCloseEditor"
            @save="onSaveProvider"
            @switch="onSwitchProvider"
            @remove="onRemoveProvider"
          />
        </view>
      </view>

      <!-- Section 2: Models (follows currently active account) -->
      <view class="own-ai-section">
        <text class="own-ai-heading">{{ $t('admin.ownAi.modelsTitle') }}</text>
        <text class="own-ai-sub">{{ $t('admin.ownAi.modelsSubtitle') }}</text>

        <!-- Own account active: render models from GET /api/ai/own-account -->
        <view v-if="activeOwnRow" class="own-ai-card">
          <view v-if="activeOwnRow.provider !== 'custom'" class="own-ai-model-rows">
            <view class="own-ai-model-row">
              <view class="own-ai-model-label-col">
                <text class="own-ai-model-label">{{ $t('admin.defaultModelLabel') }}</text>
              </view>
              <view class="own-ai-model-control">
                <AwdSelect
                  class="own-ai-select"
                  :range="ownModelLabels"
                  :value="ownModelIndex('model')"
                  :disabled="modelSaving || !!busyProvider || !ownModelOptions.length"
                  @change="onPickOwnModel('model', $event)"
                />
              </view>
            </view>
            <view class="own-ai-model-row">
              <view class="own-ai-model-label-col">
                <text class="own-ai-model-label">{{ $t('admin.ownAi.auxTaskLabel') }}</text>
                <text class="own-ai-model-hint">{{ $t('admin.ownAi.auxTaskHint') }}</text>
              </view>
              <view class="own-ai-model-control">
                <AwdSelect
                  class="own-ai-select"
                  :range="ownModelLabels"
                  :value="ownModelIndex('auxModel')"
                  :disabled="modelSaving || !!busyProvider || !ownModelOptions.length"
                  @change="onPickOwnModel('auxModel', $event)"
                />
              </view>
            </view>
          </view>

          <!-- Custom / Local Ollama: user-entered model names -->
          <view v-else class="own-ai-model-rows">
            <view class="own-ai-model-row">
              <view class="own-ai-model-label-col">
                <text class="own-ai-model-label">{{ $t('admin.defaultModelLabel') }}</text>
                <text v-if="activeOwnRow.askOnly" class="own-ai-model-hint own-ai-hint-warn">
                  {{ $t('admin.ownAi.ollamaAskOnlyShort') }}
                </text>
              </view>
              <view class="own-ai-model-control own-ai-custom-model-input">
                <component
                  :is="'input'"
                  class="own-ai-model-input"
                  type="text"
                  :dir="customModelDraft ? 'ltr' : 'auto'"
                  autocomplete="off"
                  :spellcheck="false"
                  :value="customModelDraft"
                  :placeholder="$t('admin.ownAi.customModelPlaceholder')"
                  @input="e => { customModelDraft = (e && e.target ? e.target.value : '') || '' }"
                />
              </view>
            </view>
            <view class="own-ai-model-row">
              <view class="own-ai-model-label-col">
                <text class="own-ai-model-label">{{ $t('admin.ownAi.auxTaskLabel') }}</text>
                <text class="own-ai-model-hint">{{ $t('admin.ownAi.auxTaskHint') }}</text>
              </view>
              <view class="own-ai-model-control own-ai-custom-model-input">
                <component
                  :is="'input'"
                  class="own-ai-model-input"
                  type="text"
                  :dir="customAuxModelDraft ? 'ltr' : 'auto'"
                  autocomplete="off"
                  :spellcheck="false"
                  :value="customAuxModelDraft"
                  :placeholder="$t('admin.ownAi.customAuxPlaceholder')"
                  @input="e => { customAuxModelDraft = (e && e.target ? e.target.value : '') || '' }"
                />
                <component :is="'button'"
                  type="button"
                  class="own-ai-save-model-btn"
                  :disabled="modelSaving || !customModelDraft.trim()"
                  @tap="onSaveCustomModels"
                >
                  {{ modelSaving ? $t('admin.ownAi.saving') : $t('admin.ownAi.save') }}
                </component>
              </view>
            </view>
          </view>
          <text v-if="modelError" class="own-ai-model-error" role="alert">{{ modelError }}</text>
        </view>

        <!-- Official AI active: keep existing official model pickers from AdminPane -->
        <view v-else-if="!activeProvider" class="own-ai-official-models">
          <slot name="official-models" />
        </view>
      </view>

      <!-- Bottom billing disclosure (matches settings.png) -->
      <text class="own-ai-footer-note">
        {{ $t('admin.ownAi.officialBillingFooter') }}
      </text>
    </view>

    <!-- Non-desktop or backend 404: render official models unchanged -->
    <slot v-else name="official-models" />
  </view>
</template>

<script>
import { host } from '@/services/host.js'
import { getOwnAiAccount, setOwnAiActive, saveOwnAiModels } from '@/services/api.js'
import AwdSelect from '@/components/AwdSelect.vue'
import OwnAiAccountRow from './OwnAiAccountRow.vue'
import {
  OWN_AI_PROVIDERS,
  PROVIDER_FIXED_NAMES,
  backendReasonToErrorKey,
  buildOwnAiRows,
  desktopCodeToErrorKey,
  removalReplacementTargets,
} from '@/utils/ownAiAccounts.js'

export default {
  name: 'OwnAiAccountsSection',
  components: { OwnAiAccountRow, AwdSelect },
  props: {
    /** Optional provider to open immediately (e.g. from chat error "Go to Settings"). */
    focusProvider: { type: String, default: '' },
    /** Polling interval (ms) while backend is preparing or awaiting key delivery. */
    pollIntervalMs: { type: Number, default: 2500 },
  },
  emits: ['active-changed', 'availability-changed'],
  data() {
    return {
      supported: false,
      loaded: false,
      activeKnown: false,
      backendReady: true,
      activeProvider: null,
      activeProblem: '',
      desktopAccounts: {},
      backendAccounts: {},
      legacyStatus: 'none',
      pendingDelivery: false,
      openProvider: null,
      busyProvider: '',
      rowError: '',
      sectionError: '',
      modelSaving: false,
      modelError: '',
      customModelDraft: '',
      customAuxModelDraft: '',
    }
  },
  computed: {
    hasDesktopBridge() {
      return !!(host.ownAi && typeof host.ownAi.status === 'function')
    },
    visible() {
      return this.hasDesktopBridge && this.supported
    },
    rows() {
      return buildOwnAiRows({
        desktopAccounts: this.desktopAccounts,
        backendAccounts: this.backendAccounts,
        activeProvider: this.activeProvider,
        ready: this.backendReady,
        activeKnown: this.activeKnown,
      })
    },
    activeOwnRow() {
      if (!this.activeKnown || !this.activeProvider) return null
      return this.rows.find((r) => r.provider === this.activeProvider) || null
    },
    activeUnsupported() {
      return Boolean(this.activeKnown && this.activeProvider
        && (this.activeProblem === 'unknown_provider' || !this.activeOwnRow))
    },
    ownModelOptions() {
      const row = this.activeOwnRow
      if (!row || !Array.isArray(row.models)) return []
      return row.models.map((m) => ({
        id: m.id,
        label: m.name + (m.vision === false ? this.$t('admin.noVisionSuffix') : ''),
      }))
    },
    ownModelLabels() {
      return this.ownModelOptions.map((o) => o.label)
    },
  },
  watch: {
    focusProvider: {
      immediate: true,
      handler(p) {
        if (p && OWN_AI_PROVIDERS.includes(p)) {
          this.openProvider = p
          this.rowError = ''
        }
      },
    },
    activeOwnRow: {
      immediate: true,
      handler(row, old) {
        // Refreshing rebuilds the rows; only a real change may replace what is being typed.
        if (row && row.provider === 'custom'
            && !(old && old.provider === 'custom' && old.model === row.model && old.auxModel === row.auxModel)) {
          this.customModelDraft = row.model || ''
          this.customAuxModelDraft = row.auxModel || ''
        }
      },
    },
  },
  mounted() {
    this.load()
  },
  beforeUnmount() {
    this._disposed = true
    this.stopPoll()
  },
  methods: {
    providerDisplayName(provider) {
      if (provider === null || provider === undefined) return this.$t('admin.ownAi.officialName')
      if (PROVIDER_FIXED_NAMES[provider]) return PROVIDER_FIXED_NAMES[provider]
      return this.$t('admin.ownAi.providerCustomShort')
    },
    targetsFor(provider) {
      return removalReplacementTargets({
        desktopAccounts: this.desktopAccounts,
        backendAccounts: this.backendAccounts,
        removingProvider: provider,
      })
    },
    isNotFound(err) {
      return !!(err && (Number(err.status) === 404 || Number(err.statusCode) === 404))
    },
    stopPoll() {
      if (this._pollTimer) {
        clearTimeout(this._pollTimer)
        this._pollTimer = null
      }
    },
    needsPoll() {
      return Boolean(
        this.visible
        && this.loaded
        && (!this.backendReady || this.pendingDelivery || !this.activeKnown)
      )
    },
    schedulePoll() {
      if (this._disposed || this._pollTimer || !this.needsPoll()) return
      this._pollTimer = setTimeout(() => {
        this._pollTimer = null
        this.pollTick()
      }, Math.max(10, Number(this.pollIntervalMs) || 2500))
    },
    /** Every write starts here: a refresh already in flight describes the state before it. */
    beginWrite() {
      this._writes = (this._writes || 0) + 1
    },
    async pollTick() {
      if (this._disposed || !this.needsPoll()) return
      if (this.busyProvider || this.modelSaving) {
        this.schedulePoll()
        return
      }
      const writes = this._writes
      const [deskSettled, backSettled] = await Promise.allSettled([
        // Also makes the desktop hand over keys the backend has not received yet.
        host.ownAi.status(),
        getOwnAiAccount(),
      ])
      if (this._disposed) return
      if (writes !== this._writes) {
        this.schedulePoll()
        return
      }
      if (deskSettled.status === 'fulfilled' && deskSettled.value && deskSettled.value.ok) {
        this.desktopAccounts = deskSettled.value.accounts || this.desktopAccounts
        this.legacyStatus = deskSettled.value.legacy || this.legacyStatus
        this.pendingDelivery = deskSettled.value.delivered === false
      }
      if (backSettled.status === 'fulfilled' && backSettled.value) {
        const wasLoadErr = this.sectionError === this.$t('admin.ownAi.errLoadFailed')
        this.applyBackendSnapshot(backSettled.value)
        if (this.backendReady && wasLoadErr) this.sectionError = ''
      }
      if (this.needsPoll()) {
        this.schedulePoll()
      } else {
        this.stopPoll()
      }
    },
    applyBackendSnapshot(data) {
      if (!data || typeof data !== 'object') return
      this.activeKnown = true
      this.activeProvider = data.active || null
      this.activeProblem = data.activeProblem || ''
      this.backendReady = data.ready !== false
      this.backendAccounts = (data.accounts && typeof data.accounts === 'object') ? data.accounts : {}
      this.$emit('active-changed', {
        active: this.activeProvider,
        ready: this.backendReady,
      })
    },
    async load() {
      if (!this.hasDesktopBridge) {
        this.supported = false
        this.$emit('availability-changed', false)
        return
      }
      this.sectionError = ''
      // Read desktop status and backend state independently so a backend 500/network failure
      // never discards saved desktop accounts or mislabels Official AI as active.
      const [deskSettled, backSettled] = await Promise.allSettled([
        host.ownAi.status(),
        getOwnAiAccount(),
      ])
      if (this._disposed) return

      if (deskSettled.status === 'fulfilled') {
        const deskRes = deskSettled.value
        if (deskRes && deskRes.ok) {
          this.desktopAccounts = deskRes.accounts || {}
          this.legacyStatus = deskRes.legacy || 'none'
          this.pendingDelivery = deskRes.delivered === false
        } else if (deskRes && deskRes.code) {
          this.sectionError = this.$t(desktopCodeToErrorKey(deskRes.code))
        }
      } else {
        const err = deskSettled.reason
        this.sectionError = this.$t(desktopCodeToErrorKey(err && err.code))
      }

      if (backSettled.status === 'fulfilled') {
        this.supported = true
        this.loaded = true
        this.$emit('availability-changed', true)
        this.applyBackendSnapshot(backSettled.value)
        if (this.needsPoll()) this.schedulePoll()
        return
      }

      const backErr = backSettled.reason
      // INTERFACE.md §2: hide the entire section when backend returns 404 (server mode)
      if (this.isNotFound(backErr)) {
        this.supported = false
        this.loaded = true
        this.stopPoll()
        this.$emit('availability-changed', false)
        return
      }

      // Transient backend error: stay visible with desktop accounts intact, active unknown (no row active)
      this.supported = true
      this.loaded = true
      this.activeKnown = false
      this.backendReady = false
      if (!this.sectionError) {
        this.sectionError = this.$t('admin.ownAi.errLoadFailed')
      }
      this.$emit('availability-changed', true)
      this.schedulePoll()
    },
    onOpenEditor(provider) {
      this.openProvider = provider
      this.rowError = ''
      this.sectionError = ''
    },
    onCloseEditor() {
      this.openProvider = null
      this.rowError = ''
    },
    async onSaveProvider({ provider, apiKey, baseUrl, model, keyUnchanged = false, clearDraft }) {
      if (this.busyProvider || this.modelSaving) return
      this.beginWrite()
      this.busyProvider = provider
      this.rowError = ''
      this.sectionError = ''
      try {
        const skipDesktopSave = provider === 'custom' && keyUnchanged && !apiKey
        if (!skipDesktopSave) {
          // 1. Encrypt and save via Electron main process only — key NEVER hits backend HTTP.
          const payload = provider === 'custom' ? { apiKey, baseUrl } : { apiKey }
          const saved = await host.ownAi.save(provider, payload)
          if (!saved || !saved.ok) {
            this.rowError = this.$t(desktopCodeToErrorKey(saved && saved.code))
            return
          }
          // Clear input immediately once persisted (never lingers in reactive state).
          if (typeof clearDraft === 'function') clearDraft()
          this.desktopAccounts = saved.accounts || this.desktopAccounts
          this.legacyStatus = saved.legacy || this.legacyStatus
          this.pendingDelivery = saved.delivered === false
        } else if (typeof clearDraft === 'function') {
          clearDraft()
        }

        // 2. For custom/Ollama, persist non-secret model name to backend while preserving auxModel (INTERFACE.md §2).
        if (provider === 'custom' && model) {
          const existingAuxModel = (this.backendAccounts && this.backendAccounts.custom && this.backendAccounts.custom.auxModel) || ''
          try {
            const next = await saveOwnAiModels('custom', { model, auxModel: existingAuxModel })
            if (!this._disposed) this.applyBackendSnapshot(next)
          } catch (modelErr) {
            if (!this._disposed) {
              this.rowError = this.$t(backendReasonToErrorKey(modelErr && modelErr.reason))
              if (this.needsPoll()) this.schedulePoll()
            }
            return
          }
        } else {
          // Refresh backend snapshot so ready/accounts stay aligned.
          try {
            const next = await getOwnAiAccount()
            if (!this._disposed) this.applyBackendSnapshot(next)
          } catch (_) { /* keep existing snapshot */ }
        }

        // If the currently active account's config/credentials changed (e.g. remote <-> local Ollama),
        // notify open chats immediately so ask-only mode and model catalog refresh.
        if (this.activeKnown && this.activeProvider === provider) {
          uni.$emit?.('awd:ai-config-changed')
        }
        if (this.needsPoll()) this.schedulePoll()

        // Saving only registers the account; NEVER auto-switch (INTERFACE.md §2 rule #1).
        this.openProvider = null
        uni.showToast({ title: this.$t('admin.ownAi.savedToast'), icon: 'none' })
      } catch (err) {
        if (!this._disposed) {
          this.rowError = this.$t(desktopCodeToErrorKey(err && err.code))
        }
      } finally {
        if (!this._disposed) this.busyProvider = ''
      }
    },
    async onSwitchProvider(provider) {
      if (this.busyProvider || this.modelSaving) return
      this.beginWrite()
      this.busyProvider = provider || 'official'
      this.sectionError = ''
      this.modelError = ''
      try {
        // INTERFACE.md §2: custom must ensure models are stored before PUT active.
        if (provider === 'custom') {
          const row = this.rows.find((r) => r.provider === 'custom')
          if (!row || !row.model) {
            this.openProvider = 'custom'
            this.rowError = this.$t('admin.ownAi.errModelRequired')
            return
          }
          await saveOwnAiModels('custom', { model: row.model, auxModel: row.auxModel || '' })
        }
        const next = await setOwnAiActive(provider)
        if (this._disposed) {
          uni.$emit?.('awd:ai-config-changed')
          return
        }
        this.applyBackendSnapshot(next)
        uni.$emit?.('awd:ai-config-changed')
        uni.showToast({ title: this.$t('admin.ownAi.switchedToast'), icon: 'none' })
      } catch (err) {
        if (!this._disposed) {
          this.sectionError = this.$t(backendReasonToErrorKey(err && err.reason))
        }
      } finally {
        if (!this._disposed) this.busyProvider = ''
      }
    },
    async onRemoveProvider({ provider, switchTo, onDone, onNeedsSwitch }) {
      if (this.busyProvider || this.modelSaving) return
      this.beginWrite()
      this.busyProvider = provider
      this.sectionError = ''
      let switched = false
      const targetProvider = switchTo ?? null
      try {
        // Always ask the backend which account is active right now: the page may be behind, and the key
        // in use must not be deleted, nor Official AI chosen, without the user picking a replacement.
        let active
        try {
          const fresh = await getOwnAiAccount()
          active = fresh.active
          if (!this._disposed) this.applyBackendSnapshot(fresh)
        } catch (_) {
          this.sectionError = this.$t('admin.ownAi.errRemoveNeedStatus')
          return
        }
        if (active === provider && switchTo === undefined) {
          if (typeof onNeedsSwitch === 'function') onNeedsSwitch()
          else this.sectionError = this.$t('admin.ownAi.errRemoveIsActive')
          return
        }

        // INTERFACE.md §2 rule #2: when removing the active account, switch active first and only
        // clear the saved key after PUT active succeeds. Once the user confirmed and switch succeeds,
        // still emit config-changed and finish clearing even if the component unmounts mid-flight.
        if (active === provider) {
          const next = await setOwnAiActive(targetProvider)
          switched = true
          uni.$emit?.('awd:ai-config-changed')
          if (!this._disposed) {
            this.applyBackendSnapshot(next)
          }
        }

        const res = await host.ownAi.clear(provider)
        if (!res || !res.ok) {
          if (!this._disposed) {
            if (switched) {
              if (typeof onDone === 'function') onDone()
              this.sectionError = this.$t('admin.ownAi.errRemovedPartial', {
                target: this.providerDisplayName(targetProvider),
                provider: this.providerDisplayName(provider),
              })
            } else {
              this.sectionError = this.$t(desktopCodeToErrorKey(res && res.code))
            }
          }
          return
        }
        if (this._disposed) return
        this.desktopAccounts = res.accounts || this.desktopAccounts
        this.legacyStatus = res.legacy || this.legacyStatus
        this.pendingDelivery = res.delivered === false
        if (this.openProvider === provider) this.openProvider = null
        if (typeof onDone === 'function') onDone()
        if (this.needsPoll()) this.schedulePoll()
        uni.showToast({ title: this.$t('admin.ownAi.removedToast'), icon: 'none' })
      } catch (err) {
        if (!this._disposed) {
          if (switched) {
            if (typeof onDone === 'function') onDone()
            this.sectionError = this.$t('admin.ownAi.errRemovedPartial', {
              target: this.providerDisplayName(targetProvider),
              provider: this.providerDisplayName(provider),
            })
          } else {
            this.sectionError = this.$t(
              err && err.reason ? backendReasonToErrorKey(err.reason) : desktopCodeToErrorKey(err && err.code)
            )
          }
        }
      } finally {
        if (!this._disposed) this.busyProvider = ''
      }
    },
    ownModelIndex(field) {
      const row = this.activeOwnRow
      if (!row) return 0
      const target = row[field] || ''
      const idx = this.ownModelOptions.findIndex((o) => o.id === target)
      return idx < 0 ? 0 : idx
    },
    async onPickOwnModel(field, idx) {
      const row = this.activeOwnRow
      const picked = this.ownModelOptions[Number(idx)]
      if (!row || !picked || this.modelSaving || this.busyProvider) return
      const payload = {
        model: field === 'model' ? picked.id : (row.model || this.ownModelOptions[0]?.id || ''),
        auxModel: field === 'auxModel' ? picked.id : (row.auxModel || ''),
      }
      this.beginWrite()
      this.modelSaving = true
      this.modelError = ''
      try {
        const next = await saveOwnAiModels(row.provider, payload)
        uni.$emit?.('awd:ai-config-changed')
        if (this._disposed) return
        this.applyBackendSnapshot(next)
      } catch (err) {
        if (!this._disposed) {
          this.modelError = this.$t(backendReasonToErrorKey(err && err.reason))
        }
      } finally {
        if (!this._disposed) this.modelSaving = false
      }
    },
    async onSaveCustomModels() {
      const model = (this.customModelDraft || '').trim()
      if (!model || this.modelSaving || this.busyProvider) return
      const auxModel = (this.customAuxModelDraft || '').trim()
      this.beginWrite()
      this.modelSaving = true
      this.modelError = ''
      try {
        const next = await saveOwnAiModels('custom', { model, auxModel })
        uni.$emit?.('awd:ai-config-changed')
        if (this._disposed) return
        this.applyBackendSnapshot(next)
        uni.showToast({ title: this.$t('admin.saveSuccess'), icon: 'none' })
      } catch (err) {
        if (!this._disposed) {
          this.modelError = this.$t(backendReasonToErrorKey(err && err.reason))
        }
      } finally {
        if (!this._disposed) this.modelSaving = false
      }
    },
  },
}
</script>

<style lang="scss" scoped>
@import '@/components/settings/settings.scss';

.own-ai-root {
  display: flex;
  flex-direction: column;
  gap: 20px;
  margin-bottom: 16px;
}

.own-ai-section {
  display: flex;
  flex-direction: column;
}

.own-ai-heading {
  display: block;
  font-size: 15px;
  font-weight: 600;
  color: var(--awd-text);
  line-height: 1.4;
}

.own-ai-sub {
  display: block;
  font-size: 12px;
  color: var(--awd-text-3);
  line-height: 1.5;
  margin: 2px 0 12px;
}

.own-ai-banner {
  margin-bottom: 10px;
}

.own-ai-card {
  background: var(--awd-surface);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-dialog, 8px);
  overflow: hidden;
}

.own-ai-model-rows {
  display: flex;
  flex-direction: column;
}

.own-ai-model-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  min-height: 48px;
  padding: 10px 16px;
  border-bottom: 1px solid var(--awd-border-subtle);
  box-sizing: border-box;

  &:last-child {
    border-bottom: none;
  }
}

.own-ai-model-label-col {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
  flex: 1;
}

.own-ai-model-label {
  font-size: 13px;
  font-weight: 500;
  color: var(--awd-text);
}

.own-ai-model-hint {
  font-size: 12px;
  color: var(--awd-text-3);
  line-height: 1.4;
}

.own-ai-hint-warn {
  color: var(--awd-warning-text);
}

.own-ai-model-control {
  flex: 0 1 380px;
  min-width: 200px;
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
}

.own-ai-select {
  width: 100%;
}

.own-ai-custom-model-input {
  flex: 0 1 340px;
}

.own-ai-model-input {
  flex: 1;
  min-width: 0;
  height: 30px;
  padding: 0 10px;
  border: 1px solid var(--awd-border);
  border-radius: 6px;
  background: var(--awd-surface);
  color: var(--awd-text);
  font-size: 12.5px;
  box-sizing: border-box;

  &:focus {
    outline: none;
    border-color: var(--awd-accent);
  }
}

.own-ai-save-model-btn {
  height: 30px;
  padding: 0 12px;
  margin: 0;
  border-radius: 6px;
  border: 1px solid var(--awd-accent);
  background: var(--awd-accent);
  color: var(--awd-text-on-accent);
  font-family: inherit;
  font-size: 12px;
  font-weight: 500;
  line-height: 28px;
  cursor: pointer;
  white-space: nowrap;

  &[disabled] {
    opacity: 0.5;
    cursor: not-allowed;
  }
}

.own-ai-model-error {
  display: block;
  padding: 8px 16px 10px;
  font-size: 12px;
  color: var(--awd-danger-text);
}

.own-ai-official-models {
  display: flex;
  flex-direction: column;
}

.own-ai-footer-note {
  display: block;
  font-size: 12px;
  line-height: 1.6;
  color: var(--awd-text-3);
  margin-top: -4px;
}

/* Allow dropdown inside model card to overflow cleanly when open */
.own-ai-card:has(.awd-select.open),
.own-ai-card:has(.awd-select.is-open) {
  overflow: visible;
}

@container awd-settings (max-width: 640px) {
  .own-ai-model-row {
    flex-direction: column;
    align-items: stretch;
    gap: 8px;
  }

  .own-ai-model-control,
  .own-ai-custom-model-input {
    flex: 1 1 auto;
    min-width: 0;
  }
}

/* Frosted glass skin (aurora-glass): translucent glass cards with crisp border */
:global(html[data-skin-texture='frosted-glass']) .own-ai-card {
  background: var(--awd-glass);
  border-color: var(--awd-border);
  backdrop-filter: blur(14px) saturate(140%);
  -webkit-backdrop-filter: blur(14px) saturate(140%);
  box-shadow: inset 0 1px 0 var(--awd-glass-border), var(--awd-shadow-sm);
}
</style>
