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
                  :disabled="modelSaving || !ownModelOptions.length"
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
                  :disabled="modelSaving || !ownModelOptions.length"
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
                  dir="ltr"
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
                  dir="ltr"
                  autocomplete="off"
                  :spellcheck="false"
                  :value="customAuxModelDraft"
                  :placeholder="$t('admin.ownAi.customAuxPlaceholder')"
                  @input="e => { customAuxModelDraft = (e && e.target ? e.target.value : '') || '' }"
                />
                <button
                  type="button"
                  class="own-ai-save-model-btn"
                  :disabled="modelSaving || !customModelDraft.trim()"
                  @tap="onSaveCustomModels"
                >
                  {{ modelSaving ? $t('admin.ownAi.saving') : $t('admin.ownAi.save') }}
                </button>
              </view>
            </view>
          </view>
          <text v-if="modelError" class="own-ai-model-error" role="alert">{{ modelError }}</text>
        </view>

        <!-- Official AI active: keep existing official model pickers from AdminPane -->
        <view v-else class="own-ai-official-models">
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
  },
  emits: ['active-changed', 'availability-changed'],
  data() {
    return {
      supported: false,
      loaded: false,
      backendReady: true,
      activeProvider: null,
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
      })
    },
    activeOwnRow() {
      if (!this.activeProvider) return null
      return this.rows.find((r) => r.provider === this.activeProvider) || null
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
      handler(row) {
        if (row && row.provider === 'custom') {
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
  },
  methods: {
    targetsFor(provider) {
      return removalReplacementTargets({
        desktopAccounts: this.desktopAccounts,
        removingProvider: provider,
      })
    },
    isNotFound(err) {
      return !!(err && (Number(err.status) === 404 || Number(err.statusCode) === 404))
    },
    applyBackendSnapshot(data) {
      if (!data || typeof data !== 'object') return
      this.activeProvider = OWN_AI_PROVIDERS.includes(data.active) ? data.active : null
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
      try {
        const [deskRes, backRes] = await Promise.all([
          host.ownAi.status(),
          getOwnAiAccount(),
        ])
        if (this._disposed) return
        if (deskRes && deskRes.ok) {
          this.desktopAccounts = deskRes.accounts || {}
          this.legacyStatus = deskRes.legacy || 'none'
        } else if (deskRes && deskRes.code) {
          this.sectionError = this.$t(desktopCodeToErrorKey(deskRes.code))
        }
        this.supported = true
        this.loaded = true
        this.$emit('availability-changed', true)
        this.applyBackendSnapshot(backRes)
      } catch (err) {
        if (this._disposed) return
        // INTERFACE.md §2: hide the entire section when backend returns 404 (server mode)
        if (this.isNotFound(err)) {
          this.supported = false
          this.loaded = true
          this.$emit('availability-changed', false)
          return
        }
        // Transient error while desktop bridge is present: stay visible and mark preparing
        this.supported = true
        this.loaded = true
        this.backendReady = false
        this.sectionError = this.$t('admin.ownAi.errLoadFailed')
        this.$emit('availability-changed', true)
      }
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
    async onSaveProvider({ provider, apiKey, baseUrl, model, clearDraft }) {
      if (this.busyProvider) return
      this.busyProvider = provider
      this.rowError = ''
      this.sectionError = ''
      try {
        // 1. Encrypt and save via Electron main process only — key NEVER hits backend HTTP.
        const payload = provider === 'custom' ? { apiKey, baseUrl } : { apiKey }
        const saved = await host.ownAi.save(provider, payload)
        if (this._disposed) return
        if (!saved || !saved.ok) {
          this.rowError = this.$t(desktopCodeToErrorKey(saved && saved.code))
          return
        }
        // Clear input immediately once persisted (never lingers in reactive state).
        if (typeof clearDraft === 'function') clearDraft()
        this.desktopAccounts = saved.accounts || this.desktopAccounts
        this.legacyStatus = saved.legacy || this.legacyStatus
        this.pendingDelivery = saved.delivered === false

        // 2. For custom/Ollama, persist non-secret model name to backend (INTERFACE.md §2).
        if (provider === 'custom' && model) {
          try {
            const next = await saveOwnAiModels('custom', { model, auxModel: '' })
            if (!this._disposed) this.applyBackendSnapshot(next)
          } catch (modelErr) {
            if (!this._disposed) {
              this.rowError = this.$t(backendReasonToErrorKey(modelErr && modelErr.reason))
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
      if (this.busyProvider) return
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
        if (this._disposed) return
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
    async onRemoveProvider({ provider, switchTo, onDone }) {
      if (this.busyProvider) return
      this.busyProvider = provider
      this.sectionError = ''
      try {
        // INTERFACE.md §2 rule #2: when removing the active account, switch active first and only
        // clear the saved key after PUT active succeeds.
        if (this.activeProvider === provider) {
          const next = await setOwnAiActive(switchTo ?? null)
          if (this._disposed) return
          this.applyBackendSnapshot(next)
          uni.$emit?.('awd:ai-config-changed')
        }
        const res = await host.ownAi.clear(provider)
        if (this._disposed) return
        if (!res || !res.ok) {
          this.sectionError = this.$t(desktopCodeToErrorKey(res && res.code))
          return
        }
        this.desktopAccounts = res.accounts || this.desktopAccounts
        this.legacyStatus = res.legacy || this.legacyStatus
        this.pendingDelivery = res.delivered === false
        if (this.openProvider === provider) this.openProvider = null
        if (typeof onDone === 'function') onDone()
        uni.showToast({ title: this.$t('admin.ownAi.removedToast'), icon: 'none' })
      } catch (err) {
        if (!this._disposed) {
          this.sectionError = this.$t(
            err && err.reason ? backendReasonToErrorKey(err.reason) : desktopCodeToErrorKey(err && err.code)
          )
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
      if (!row || !picked || this.modelSaving) return
      const payload = {
        model: field === 'model' ? picked.id : (row.model || this.ownModelOptions[0]?.id || ''),
        auxModel: field === 'auxModel' ? picked.id : (row.auxModel || ''),
      }
      this.modelSaving = true
      this.modelError = ''
      try {
        const next = await saveOwnAiModels(row.provider, payload)
        if (this._disposed) return
        this.applyBackendSnapshot(next)
        uni.$emit?.('awd:ai-config-changed')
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
      if (!model || this.modelSaving) return
      const auxModel = (this.customAuxModelDraft || '').trim()
      this.modelSaving = true
      this.modelError = ''
      try {
        const next = await saveOwnAiModels('custom', { model, auxModel })
        if (this._disposed) return
        this.applyBackendSnapshot(next)
        uni.$emit?.('awd:ai-config-changed')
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
  font-size: 12px;
  font-weight: 500;
  line-height: 28px;
  cursor: pointer;
  white-space: nowrap;

  &::after {
    border: 0;
  }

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
