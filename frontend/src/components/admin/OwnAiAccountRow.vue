<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-FileCopyrightText: 2026 Lovecast Inc. -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later AND MIT -->
<!--
  Single provider row for the "Which AI to use" settings list (dev-board#2863).
  Structure adapted in Vue from Orca's account-card.tsx, account-provider.tsx, and
  DeepSeekApiKeyField.tsx (https://github.com/stablyai/orca, commit
  a976dd5a0f49b003dd15ee8c0f565bb45d609e12, MIT License).

  Key hygiene:
  - API keys exist only in local reactive draft state while the inline editor is open.
  - Cleared immediately on save success, cancel, editor close, or unmount.
  - Never written to storage, logs, or error text; collapsed row displays only "Saved".
-->
<template>
  <view
    class="own-ai-row-wrap"
    :class="{ 'is-active': row.active, 'is-open': expanded || removingActive || confirmingRemove }"
    :data-own-ai-provider="row.id"
  >
    <!-- Collapsed / Header Row -->
    <view v-if="!expanded" class="own-ai-row">
      <view class="own-ai-name-col">
        <text class="own-ai-name">{{ displayName }}</text>
        <text v-if="row.regionRestricted" class="own-ai-region-pill">
          {{ $t('admin.ownAi.regionTag') }}
        </text>
      </view>

      <view class="own-ai-status-col">
        <text v-if="!row.isPlan || !row.signedIn" class="own-ai-status" :class="{ 'is-warn': !!row.problem || row.usageLimited }">
          {{ statusText }}
        </text>
        <view v-else class="own-ai-status-rich">
          <text class="own-ai-status" :class="{ 'is-warn': row.usageLimited }">
            {{ row.usageLimited ? planUsageLimitText : $t('admin.ownAi.planSignedIn') }}
          </text>
          <text v-if="row.profileNumber" class="own-ai-plan-pill">{{ $t('admin.accountTitle') }} {{ row.profileNumber }}</text>
          <text v-if="row.email" class="own-ai-status-email" dir="ltr">{{ row.email }}</text>
          <text v-if="formattedPlanName" class="own-ai-plan-pill" dir="ltr">{{ formattedPlanName }}</text>
        </view>
      </view>

      <view class="own-ai-actions">
        <!-- Official AI row (switching back to Official never requires own-AI keys ready) -->
        <template v-if="row.isOfficial">
          <text v-if="row.active" class="own-ai-tag" role="status">
            {{ $t('admin.ownAi.inUse') }}
          </text>
          <component :is="'button'"
            v-else
            type="button"
            class="own-ai-btn"
            :disabled="busy"
            data-own-ai-action="switch"
            @tap="emitSwitch"
          >
            {{ $t('admin.ownAi.switchToIt') }}
          </component>
        </template>

        <!-- ChatGPT / Claude subscription plan rows (INTERFACE-PLANS.md §§4, 6) -->
        <template v-else-if="row.isPlan">
          <text v-if="row.active" class="own-ai-tag" role="status">
            {{ $t('admin.ownAi.inUse') }}
          </text>
          <component :is="'button'"
            v-else-if="row.program === 'ok' && row.signedIn && !row.signingIn"
            type="button"
            class="own-ai-btn"
            :disabled="busy || !ready"
            data-own-ai-action="switch"
            @tap="emitSwitch"
          >
            {{ $t('admin.ownAi.switchToIt') }}
          </component>

          <template v-if="row.program === 'checking'" />
          <template v-else-if="row.program !== 'ok'">
            <component :is="'button'"
              type="button"
              class="own-ai-btn"
              :disabled="busy"
              data-own-ai-action="plan-install-link"
              @tap="emitOpenInstallUrl"
            >
              {{ row.program === 'outdated' ? $t('admin.ownAi.planOpenUpdatePage') : $t('admin.ownAi.planOpenInstallPage') }}
            </component>
            <component :is="'button'"
              type="button"
              class="own-ai-btn-quiet"
              :disabled="busy"
              data-own-ai-action="plan-recheck"
              @tap="emitPlanRecheck"
            >
              {{ busy ? $t('admin.ownAi.planRechecking') : $t('admin.ownAi.planRecheck') }}
            </component>
          </template>
          <template v-else-if="row.signingIn">
            <component :is="'button'"
              type="button"
              class="own-ai-btn"
              :disabled="busy"
              data-own-ai-action="plan-cancel-signin"
              @tap="emitPlanCancelSignIn"
            >
              {{ $t('admin.ownAi.planCancelSignIn') }}
            </component>
          </template>
          <template v-else-if="!row.signedIn">
            <component :is="'button'"
              type="button"
              class="own-ai-btn"
              :disabled="busy"
              data-own-ai-action="plan-open-signin"
              @tap="openEditor"
            >
              {{ $t('admin.ownAi.planSignIn') }}
            </component>
          </template>
          <template v-else>
            <component :is="'button'" type="button" class="own-ai-btn-quiet"
              :disabled="busy" data-own-ai-action="plan-add" @tap="openEditor"
            >{{ $t('admin.ownAi.add') }}</component>
            <component :is="'button'"
              type="button"
              class="own-ai-btn-quiet own-ai-btn-remove"
              :disabled="busy"
              data-own-ai-action="plan-sign-out"
              @tap="onRemoveTap"
            >
              {{ $t('admin.ownAi.planSignOut') }}
            </component>
          </template>
        </template>

        <!-- Own AI API-key provider rows -->
        <template v-else>
          <text v-if="row.active" class="own-ai-tag" role="status">
            {{ $t('admin.ownAi.inUse') }}
          </text>
          <component :is="'button'"
            v-else-if="row.saved && !row.problem"
            type="button"
            class="own-ai-btn"
            :disabled="busy || !ready"
            data-own-ai-action="switch"
            @tap="emitSwitch"
          >
            {{ $t('admin.ownAi.switchToIt') }}
          </component>

          <component :is="'button'"
            v-if="!row.saved"
            type="button"
            class="own-ai-btn"
            :disabled="busy"
            data-own-ai-action="add"
            @tap="openEditor"
          >
            {{ $t('admin.ownAi.add') }}
          </component>
          <template v-else>
            <component :is="'button'"
              type="button"
              :class="row.problem ? 'own-ai-btn' : 'own-ai-btn-quiet'"
              :disabled="busy"
              data-own-ai-action="replace"
              @tap="openEditor"
            >
              {{ row.problem ? $t('admin.ownAi.reenter') : $t('admin.ownAi.replace') }}
            </component>
            <component :is="'button'"
              type="button"
              class="own-ai-btn-quiet own-ai-btn-remove"
              :disabled="busy"
              data-own-ai-action="remove"
              @tap="onRemoveTap"
            >
              {{ $t('admin.ownAi.remove') }}
            </component>
          </template>
        </template>
      </view>
    </view>

    <view v-if="row.isPlan && row.profiles?.length && !expanded && !row.signingIn && row.program === 'ok'" class="own-ai-plan-guide">
      <view v-for="profile in row.profiles" :key="profile.id" class="own-ai-editor-actions">
        <text class="own-ai-plan-pill">{{ $t('admin.accountTitle') }} {{ profile.number }}</text>
        <text v-if="profile.email" class="own-ai-status-email" dir="ltr">{{ profile.email }}</text>
        <component :is="'button'" type="button" class="own-ai-btn-quiet"
          :disabled="busy || !ready" data-own-ai-action="plan-switch-profile"
          @tap="$emit('plan-switch-profile', row.provider, profile.id)"
        >{{ $t('admin.ownAi.switchToIt') }}</component>
      </view>
    </view>

    <!-- Plan inline guidance bar: not_installed / outdated / broken / signingIn / row error / usage limit -->
    <view v-if="row.isPlan && showPlanGuide && !expanded" class="own-ai-plan-guide" role="region">
      <text v-if="row.program === 'not_installed'" class="own-ai-note">
        {{ $t('admin.ownAi.planInstallGuide', { provider: displayName, program: row.programName }) }}
      </text>
      <template v-else-if="row.program === 'outdated'">
        <text class="own-ai-note own-ai-note-warn">
          {{ $t('admin.ownAi.planOutdatedGuide', { program: row.programName, version: row.version || '-', minVersion: row.minVersion }) }}
        </text>
        <text v-if="row.programPath" class="own-ai-plan-path" dir="ltr">
          {{ $t('admin.ownAi.planFoundAt', { path: row.programPath }) }}
        </text>
      </template>
      <text v-else-if="row.program === 'broken'" class="own-ai-note own-ai-note-warn">
        {{ $t('admin.ownAi.planBrokenGuide', { program: row.programName }) }}
      </text>
      <text v-else-if="row.signingIn" class="own-ai-note" role="status">
        {{ $t('admin.ownAi.planSigningInGuide', { provider: displayName }) }}
      </text>
      <text v-else-if="row.usageLimited" class="own-ai-note own-ai-note-warn" role="status">
        {{ planUsageLimitDetail }}
      </text>
      <text v-if="planInlineError" class="own-ai-inline-error" role="alert">
        {{ planInlineError }}
      </text>
      <view v-if="row.lastError === 'status_check_failed' || row.usageLimited" class="own-ai-editor-actions">
        <component :is="'button'"
          type="button"
          class="own-ai-btn"
          :disabled="busy"
          data-own-ai-action="plan-recheck"
          @tap="emitPlanRecheck"
        >
          {{ busy ? $t('admin.ownAi.planRechecking') : $t('admin.ownAi.planRecheck') }}
        </component>
      </view>
      <text v-if="row.program !== 'ok' || row.signingIn" class="own-ai-note own-ai-note-warn">
        {{ $t('admin.ownAi.regionRestrictedNote', { provider: shortDisplayName }) }}
      </text>
      <text v-if="row.program !== 'ok' || row.signingIn" class="own-ai-note">
        {{ privacyNote }}
      </text>
    </view>

    <!-- Non-active account removal / plan sign-out confirmation bar -->
    <view v-if="confirmingRemove && !expanded" class="own-ai-remove-bar" role="region">
      <text class="own-ai-remove-title">
        {{ row.isPlan
          ? $t('admin.ownAi.planSignOutConfirmPrompt', { provider: displayName })
          : $t('admin.ownAi.removeConfirmPrompt', { provider: displayName }) }}
      </text>
      <text v-if="localError" class="own-ai-inline-error" role="alert">{{ localError }}</text>
      <view class="own-ai-editor-actions">
        <component :is="'button'"
          type="button"
          class="own-ai-btn own-ai-btn-danger"
          :disabled="busy"
          data-own-ai-action="confirm-remove"
          @tap="confirmRemoveInactive"
        >
          {{ row.isPlan ? $t('admin.ownAi.planConfirmSignOut') : $t('admin.ownAi.confirmRemove') }}
        </component>
        <component :is="'button'"
          type="button"
          class="own-ai-btn-quiet"
          :disabled="busy"
          data-own-ai-action="cancel-remove"
          @tap="cancelRemoveInactive"
        >
          {{ $t('common.cancel') }}
        </component>
      </view>
    </view>

    <!-- Active-account removal / plan sign-out bar (pick replacement before clearing / signing out) -->
    <view v-if="removingActive && !expanded" class="own-ai-remove-bar" role="region">
      <text class="own-ai-remove-title">
        {{ row.isPlan
          ? $t('admin.ownAi.planSignOutActivePrompt', { provider: displayName })
          : $t('admin.ownAi.removeActivePrompt', { provider: displayName }) }}
      </text>
      <view class="own-ai-remove-targets" role="radiogroup">
        <component :is="'button'"
          v-for="target in replacementTargets"
          :key="target.id"
          type="button"
          class="own-ai-target-chip"
          :class="{ 'is-selected': selectedReplacement === target.provider }"
          role="radio"
          :aria-checked="selectedReplacement === target.provider ? 'true' : 'false'"
          @tap="selectedReplacement = target.provider"
        >
          {{ targetLabel(target) }}
        </component>
      </view>
      <text v-if="localError" class="own-ai-inline-error" role="alert">{{ localError }}</text>
      <view class="own-ai-editor-actions">
        <component :is="'button'"
          type="button"
          class="own-ai-btn own-ai-btn-danger"
          :disabled="busy || selectedReplacement === undefined"
          data-own-ai-action="confirm-remove-active"
          @tap="confirmRemoveActive"
        >
          {{ row.isPlan ? $t('admin.ownAi.planSwitchAndSignOut') : $t('admin.ownAi.switchAndRemove') }}
        </component>
        <component :is="'button'"
          type="button"
          class="own-ai-btn-quiet"
          :disabled="busy"
          @tap="cancelRemoveActive"
        >
          {{ $t('common.cancel') }}
        </component>
      </view>
    </view>

    <!-- Expanded inline add / replace editor OR plan sign-in disclosure panel -->
    <view v-if="expanded" class="own-ai-editor" @keydown.esc.stop="closeEditor">
      <view class="own-ai-editor-head">
        <text class="own-ai-editor-title">{{ displayName }}</text>
        <text v-if="row.saved && !row.isPlan" class="own-ai-editor-badge">
          {{ $t('admin.ownAi.savedBadge') }}
        </text>
      </view>

      <!-- Subscription plan sign-in panel: region + privacy/billing disclosure + Start Sign-In -->
      <template v-if="row.isPlan">
        <text class="own-ai-note own-ai-note-warn">
          {{ $t('admin.ownAi.regionRestrictedNote', { provider: shortDisplayName }) }}
        </text>
        <text class="own-ai-note">
          {{ privacyNote }}
        </text>
        <text v-if="localError || planInlineError" class="own-ai-inline-error" role="alert">
          {{ localError || planInlineError }}
        </text>
        <view class="own-ai-editor-actions">
          <component :is="'button'"
            type="button"
            class="own-ai-btn own-ai-btn-primary"
            :disabled="busy"
            data-own-ai-action="plan-start-signin"
            @tap="emitPlanSignIn"
          >
            {{ $t('admin.ownAi.planSignInBrowser') }}
          </component>
          <component :is="'button'"
            type="button"
            class="own-ai-btn-quiet"
            :disabled="busy"
            data-own-ai-action="cancel"
            @tap="closeEditor"
          >
            {{ $t('common.cancel') }}
          </component>
        </view>
      </template>

      <template v-else>

      <!-- Custom / Local Ollama preset switch -->
      <view v-if="row.provider === 'custom'" class="own-ai-mode-tabs" role="tablist">
        <component :is="'button'"
          type="button"
          role="tab"
          class="own-ai-mode-tab"
          :class="{ 'is-selected': customMode === 'remote' }"
          :aria-selected="customMode === 'remote' ? 'true' : 'false'"
          @tap="setCustomMode('remote')"
        >
          {{ $t('admin.ownAi.customRemoteTab') }}
        </component>
        <component :is="'button'"
          type="button"
          role="tab"
          class="own-ai-mode-tab"
          :class="{ 'is-selected': customMode === 'ollama' }"
          :aria-selected="customMode === 'ollama' ? 'true' : 'false'"
          @tap="setCustomMode('ollama')"
        >
          {{ $t('admin.ownAi.customOllamaTab') }}
        </component>
      </view>

      <!-- Named provider: single-line key field + Save + Cancel (matches settings.png) -->
      <view v-if="row.provider !== 'custom'" class="own-ai-field-row">
        <component
          :is="'input'"
          ref="keyInput"
          class="own-ai-input"
          type="password"
          autocomplete="new-password"
          autocapitalize="off"
          :spellcheck="false"
          :dir="draftKey ? 'ltr' : 'auto'"
          :disabled="busy"
          :value="draftKey"
          :placeholder="keyPlaceholder"
          :aria-label="keyPlaceholder"
          @input="onKeyInput"
          @keydown.enter.prevent="submitSave"
        />
        <component :is="'button'"
          type="button"
          class="own-ai-btn own-ai-btn-primary"
          :disabled="busy"
          data-own-ai-action="save"
          @tap="submitSave"
        >
          {{ busy ? $t('admin.ownAi.saving') : $t('admin.ownAi.save') }}
        </component>
        <component :is="'button'"
          type="button"
          class="own-ai-btn-quiet"
          :disabled="busy"
          data-own-ai-action="cancel"
          @tap="closeEditor"
        >
          {{ $t('common.cancel') }}
        </component>
      </view>

      <!-- Custom / Local Ollama fields -->
      <view v-else class="own-ai-custom-fields">
        <view class="own-ai-custom-field">
          <text class="own-ai-field-label">{{ $t('admin.ownAi.baseUrlLabel') }}</text>
          <component
            :is="'input'"
            class="own-ai-input"
            type="url"
            autocomplete="off"
            autocapitalize="off"
            :spellcheck="false"
            :dir="draftBaseUrl ? 'ltr' : 'auto'"
            :disabled="busy"
            :value="draftBaseUrl"
            :placeholder="customMode === 'ollama' ? defaultOllamaUrl : $t('admin.ownAi.baseUrlPlaceholder')"
            @input="onBaseUrlInput"
          />
        </view>
        <view class="own-ai-custom-field">
          <text class="own-ai-field-label">{{ $t('admin.ownAi.modelNameLabel') }}</text>
          <component
            :is="'input'"
            class="own-ai-input"
            type="text"
            autocomplete="off"
            autocapitalize="off"
            :spellcheck="false"
            :dir="draftModel ? 'ltr' : 'auto'"
            :disabled="busy"
            :value="draftModel"
            :placeholder="customMode === 'ollama' ? $t('admin.ownAi.ollamaModelPlaceholder') : $t('admin.ownAi.customModelPlaceholder')"
            @input="onModelInput"
          />
        </view>
        <view class="own-ai-custom-field">
          <text class="own-ai-field-label">
            {{ isLoopbackDraft ? $t('admin.ownAi.apiKeyOptionalLabel') : (canReuseCustomKey ? $t('admin.ownAi.apiKeyKeepExistingLabel') : $t('admin.ownAi.apiKeyLabel')) }}
          </text>
          <component
            :is="'input'"
            ref="keyInput"
            class="own-ai-input"
            type="password"
            autocomplete="new-password"
            autocapitalize="off"
            :spellcheck="false"
            :dir="draftKey ? 'ltr' : 'auto'"
            :disabled="busy"
            :value="draftKey"
            :placeholder="isLoopbackDraft ? $t('admin.ownAi.keyOptionalPlaceholder') : (canReuseCustomKey ? $t('admin.ownAi.keyKeepExistingPlaceholder') : $t('admin.ownAi.keyCustomPlaceholder'))"
            @input="onKeyInput"
            @keydown.enter.prevent="submitSave"
          />
        </view>
        <view class="own-ai-editor-actions">
          <component :is="'button'"
            type="button"
            class="own-ai-btn own-ai-btn-primary"
            :disabled="busy"
            data-own-ai-action="save"
            @tap="submitSave"
          >
            {{ busy ? $t('admin.ownAi.saving') : $t('admin.ownAi.save') }}
          </component>
          <component :is="'button'"
            type="button"
            class="own-ai-btn-quiet"
            :disabled="busy"
            data-own-ai-action="cancel"
            @tap="closeEditor"
          >
            {{ $t('common.cancel') }}
          </component>
        </view>
      </view>

      <!-- Inline validation / save error -->
      <text v-if="localError" class="own-ai-inline-error" role="alert">{{ localError }}</text>

      <!-- Region restriction notice for Claude & OpenAI (PLAN.md §3) -->
      <text v-if="row.regionRestricted" class="own-ai-note own-ai-note-warn">
        {{ $t('admin.ownAi.regionRestrictedNote', { provider: shortDisplayName }) }}
      </text>

      <!-- Local Ollama Q&A-only notice (PLAN.md §3, task #4) -->
      <text v-if="row.provider === 'custom' && (customMode === 'ollama' || isLoopbackDraft)" class="own-ai-note own-ai-note-warn">
        {{ $t('admin.ownAi.ollamaAskOnlyNote') }}
      </text>

      <!-- Privacy & direct billing note (matches settings.png) -->
      <text class="own-ai-note">
        {{ privacyNote }}
      </text>
      </template>
    </view>
  </view>
</template>

<script>
import {
  DEFAULT_OLLAMA_BASE_URL,
  PROVIDER_FIXED_NAMES,
  completeOllamaBaseUrl,
  desktopCodeToErrorKey,
  formatPlanResetTime,
  isLoopbackBaseUrl,
  normalizeBaseUrl,
  validateOwnAiDraft,
} from '@/utils/ownAiAccounts.js'

export default {
  name: 'OwnAiAccountRow',
  props: {
    row: { type: Object, required: true },
    expanded: { type: Boolean, default: false },
    busy: { type: Boolean, default: false },
    ready: { type: Boolean, default: true },
    externalError: { type: String, default: '' },
    replacementTargets: { type: Array, default: () => [] },
  },
  emits: [
    'open-editor',
    'close-editor',
    'save',
    'switch',
    'remove',
    'plan-sign-in',
    'plan-switch-profile',
    'plan-cancel-sign-in',
    'plan-recheck',
    'open-install-url',
  ],
  data() {
    return {
      draftKey: '',
      draftBaseUrl: '',
      draftModel: '',
      customMode: 'remote',
      validationError: '',
      confirmingRemove: false,
      removingActive: false,
      selectedReplacement: undefined,
      defaultOllamaUrl: DEFAULT_OLLAMA_BASE_URL,
    }
  },
  computed: {
    displayName() {
      if (this.row.isOfficial) return this.$t('admin.ownAi.officialName')
      if (this.row.provider === 'chatgpt-plan') return this.$t('admin.ownAi.providerChatgptPlan')
      if (this.row.provider === 'claude-plan') return this.$t('admin.ownAi.providerClaudePlan')
      if (PROVIDER_FIXED_NAMES[this.row.provider]) {
        return this.$t('admin.ownAi.providerApiKeyName', { provider: PROVIDER_FIXED_NAMES[this.row.provider] })
      }
      return this.$t('admin.ownAi.providerCustomLabel')
    },
    shortDisplayName() {
      if (PROVIDER_FIXED_NAMES[this.row.provider]) return PROVIDER_FIXED_NAMES[this.row.provider]
      return this.displayName
    },
    formattedPlanName() {
      const raw = String(this.row.planName || '').trim()
      if (!raw) return ''
      return raw.charAt(0).toUpperCase() + raw.slice(1)
    },
    planInlineError() {
      if (!this.row.isPlan) return ''
      if (this.externalError) return this.externalError
      if (!this.row.lastError) return ''
      return this.$t(desktopCodeToErrorKey(this.row.lastError))
    },
    planUsageLimitText() {
      const locale = (this.$i18n && this.$i18n.locale) || undefined
      const resetAt = this.row.usageLimitResetAt ? formatPlanResetTime(this.row.usageLimitResetAt, locale) : ''
      if (resetAt) return this.$t('admin.ownAi.planUsageLimitUntil', { resetAt })
      return this.$t('admin.ownAi.planUsageLimit')
    },
    planUsageLimitDetail() {
      return this.$t('admin.ownAi.planUsageLimitDetail')
    },
    showPlanGuide() {
      if (!this.row.isPlan) return false
      if (this.row.program === 'checking') return Boolean(this.externalError)
      return this.row.program !== 'ok' || this.row.signingIn || this.row.usageLimited || Boolean(this.row.lastError) || Boolean(this.externalError)
    },
    isLoopbackDraft() {
      return this.row.provider === 'custom' && isLoopbackBaseUrl(this.draftBaseUrl)
    },
    canReuseCustomKey() {
      if (this.row.provider !== 'custom' || !this.row.saved || this.row.problem) return false
      const cur = completeOllamaBaseUrl(normalizeBaseUrl(this.draftBaseUrl))
      const prev = completeOllamaBaseUrl(normalizeBaseUrl(this.row.baseUrl))
      return Boolean(cur && prev && cur === prev)
    },
    localError() {
      return this.validationError || this.externalError || ''
    },
    keyPlaceholder() {
      return this.$t('admin.ownAi.keyPlaceholder', { provider: this.shortDisplayName })
    },
    statusText() {
      if (this.row.isOfficial) return this.$t('admin.ownAi.officialStatus')
      if (this.row.isPlan) {
        if (this.row.program === 'checking') return this.$t('admin.ownAi.planRechecking')
        if (this.row.program === 'not_installed') return this.$t('admin.ownAi.planNotInstalled')
        if (this.row.program === 'outdated') {
          return this.$t('admin.ownAi.planOutdated', { version: this.row.version || '-', minVersion: this.row.minVersion })
        }
        if (this.row.program === 'broken') return this.$t('admin.ownAi.planBroken')
        if (this.row.signingIn) return this.$t('admin.ownAi.planSigningIn')
        if (!this.row.signedIn) {
          return this.row.active ? this.$t('admin.ownAi.planSignedOutActive') : this.$t('admin.ownAi.planNotSignedIn')
        }
        return this.$t('admin.ownAi.planSignedIn')
      }
      if (!this.row.saved) return this.$t('admin.ownAi.notAdded')
      if (this.row.problem) return this.$t(desktopCodeToErrorKey(this.row.problem))
      if (this.row.provider === 'custom') {
        if (this.row.askOnly) {
          return this.row.model
            ? this.$t('admin.ownAi.statusLocalAskOnlyWithModel', { model: this.row.model })
            : this.$t('admin.ownAi.statusLocalAskOnly')
        }
        return this.row.model
          ? this.$t('admin.ownAi.statusSavedWithModel', { model: this.row.model })
          : this.$t('admin.ownAi.statusSaved')
      }
      return this.$t('admin.ownAi.statusSaved')
    },
    privacyNote() {
      if (this.row.isPlan) {
        return this.$t('admin.ownAi.privacyNotePlan', {
          provider: this.displayName,
          program: this.row.programName,
          vendor: this.row.vendorName,
        })
      }
      if (this.row.provider === 'custom') {
        if (this.customMode === 'ollama' || this.isLoopbackDraft) {
          return this.$t('admin.ownAi.privacyNoteLocal')
        }
        return this.$t('admin.ownAi.privacyNoteCustom')
      }
      return this.$t('admin.ownAi.privacyNoteProvider', { provider: this.shortDisplayName })
    },
  },
  watch: {
    expanded(isOpen) {
      if (isOpen) {
        this.initDraft()
        this.$nextTick(() => this.focusPrimaryInput())
      } else {
        this.clearSecrets()
      }
    },
    'row.active'(active) {
      if (active) {
        // The plain confirmation offers no replacement account, so it no longer applies.
        this.confirmingRemove = false
      } else {
        this.removingActive = false
        this.selectedReplacement = undefined
      }
    },
    'row.saved'(saved) {
      if (!saved) {
        this.confirmingRemove = false
        this.removingActive = false
        this.selectedReplacement = undefined
      }
    },
  },
  beforeUnmount() {
    this.clearSecrets()
  },
  methods: {
    initDraft() {
      this.draftKey = ''
      this.validationError = ''
      this.confirmingRemove = false
      this.removingActive = false
      this.selectedReplacement = undefined
      if (this.row.provider === 'custom') {
        const savedUrl = completeOllamaBaseUrl(this.row.baseUrl || '')
        this.customMode = isLoopbackBaseUrl(savedUrl) ? 'ollama' : 'remote'
        this.draftBaseUrl = savedUrl
        this.draftModel = this.row.model || ''
      }
    },
    /** Never keep any key in reactive memory once the editor closes or finishes. */
    clearSecrets() {
      this.draftKey = ''
      this.validationError = ''
    },
    focusPrimaryInput() {
      try {
        const el = this.$refs.keyInput
        if (el && typeof el.focus === 'function') el.focus()
      } catch (_) { /* ignore */ }
    },
    setCustomMode(mode) {
      this.customMode = mode
      this.validationError = ''
      if (mode === 'ollama') {
        if (!this.draftBaseUrl || !isLoopbackBaseUrl(this.draftBaseUrl)) {
          this.draftBaseUrl = DEFAULT_OLLAMA_BASE_URL
        }
      } else if (this.draftBaseUrl === DEFAULT_OLLAMA_BASE_URL) {
        this.draftBaseUrl = ''
      }
    },
    onKeyInput(e) {
      this.validationError = ''
      this.draftKey = (e && e.target ? e.target.value : '') || ''
    },
    onBaseUrlInput(e) {
      this.validationError = ''
      this.draftBaseUrl = (e && e.target ? e.target.value : '') || ''
    },
    onModelInput(e) {
      this.validationError = ''
      this.draftModel = (e && e.target ? e.target.value : '') || ''
    },
    openEditor() {
      this.confirmingRemove = false
      this.removingActive = false
      this.$emit('open-editor', this.row.provider)
    },
    closeEditor() {
      this.clearSecrets()
      this.$emit('close-editor')
    },
    emitSwitch() {
      this.$emit('switch', this.row.provider)
    },
    emitPlanSignIn() {
      this.$emit('plan-sign-in', this.row.provider, this.row.signedIn)
    },
    emitPlanCancelSignIn() {
      this.$emit('plan-cancel-sign-in', this.row.provider)
    },
    emitPlanRecheck() {
      this.$emit('plan-recheck', this.row.provider)
    },
    emitOpenInstallUrl() {
      if (this.row.installUrl) this.$emit('open-install-url', this.row.installUrl)
    },
    submitSave() {
      if (this.busy) return
      const draft = this.row.provider === 'custom'
        ? { apiKey: this.draftKey, baseUrl: this.draftBaseUrl, model: this.draftModel }
        : { apiKey: this.draftKey }
      const checked = validateOwnAiDraft(this.row.provider, draft, {
        existingSaved: this.row.saved,
        existingBaseUrl: this.row.baseUrl,
        hasProblem: Boolean(this.row.problem),
        ollama: this.customMode === 'ollama',
      })
      if (!checked.ok) {
        this.validationError = this.$t(checked.errorKey)
        return
      }
      this.validationError = ''
      // Pass a fresh payload; clearSecrets() will be invoked by parent on success via clearDraft().
      this.$emit('save', {
        provider: this.row.provider,
        apiKey: checked.apiKey,
        baseUrl: checked.baseUrl,
        model: checked.model,
        keyUnchanged: Boolean(checked.keyUnchanged),
        clearDraft: () => this.clearSecrets(),
      })
    },
    onRemoveTap() {
      if (this.busy) return
      this.validationError = ''
      if (this.row.active) {
        this.confirmingRemove = false
        this.selectedReplacement = undefined
        this.removingActive = true
        return
      }
      this.removingActive = false
      this.confirmingRemove = true
    },
    cancelRemoveInactive() {
      this.confirmingRemove = false
      this.validationError = ''
    },
    confirmRemoveInactive() {
      if (this.busy) return
      this.$emit('remove', {
        provider: this.row.provider,
        switchTo: undefined,
        onDone: () => { this.confirmingRemove = false },
        onNeedsSwitch: () => {
          this.confirmingRemove = false
          this.selectedReplacement = undefined
          this.removingActive = true
        },
      })
    },
    cancelRemoveActive() {
      this.removingActive = false
      this.selectedReplacement = undefined
      this.validationError = ''
    },
    confirmRemoveActive() {
      if (this.busy || this.selectedReplacement === undefined) return
      this.$emit('remove', {
        provider: this.row.provider,
        switchTo: this.selectedReplacement,
        onDone: () => {
          this.removingActive = false
          this.selectedReplacement = undefined
        },
      })
    },
    targetLabel(target) {
      if (target.provider === null) return this.$t('admin.ownAi.officialName')
      if (target.provider === 'chatgpt-plan') return this.$t('admin.ownAi.providerChatgptPlan')
      if (target.provider === 'claude-plan') return this.$t('admin.ownAi.providerClaudePlan')
      if (PROVIDER_FIXED_NAMES[target.provider]) {
        return this.$t('admin.ownAi.providerApiKeyName', { provider: PROVIDER_FIXED_NAMES[target.provider] })
      }
      return this.$t('admin.ownAi.providerCustomShort')
    },
  },
}
</script>

<style lang="scss" scoped>
.own-ai-row-wrap {
  border-bottom: 1px solid var(--awd-border-subtle);

  &:last-child {
    border-bottom: none;
  }
}

.own-ai-row {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 10px 16px;
  min-height: 48px;
  box-sizing: border-box;
  transition: background-color 0.14s ease;

  &:hover {
    background: var(--awd-accent-wash);
  }
}

.own-ai-name-col {
  width: 252px;
  flex-shrink: 0;
  min-width: 0;
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.own-ai-name {
  font-size: 13px;
  font-weight: 500;
  color: var(--awd-text);
  overflow-wrap: anywhere;
}

.own-ai-region-pill {
  font-size: 11px;
  line-height: 1.3;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--awd-warning-soft);
  color: var(--awd-warning-text);
  white-space: nowrap;
}

.own-ai-status-col {
  flex: 1;
  min-width: 0;
}

.own-ai-status-rich {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.own-ai-status-email {
  font-size: 12px;
  color: var(--awd-text-2);
  unicode-bidi: isolate;
  overflow-wrap: anywhere;
}

.own-ai-plan-pill {
  font-size: 11px;
  line-height: 1.3;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--awd-surface-2);
  border: 1px solid var(--awd-border-subtle);
  color: var(--awd-text-2);
  unicode-bidi: isolate;
  white-space: nowrap;
}

.own-ai-plan-guide {
  padding: 10px 16px 12px;
  background: var(--awd-surface-2);
  border-top: 1px solid var(--awd-border-subtle);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.own-ai-plan-path {
  display: block;
  font-family: var(--awd-font-mono);
  font-size: 11.5px;
  color: var(--awd-text-3);
  unicode-bidi: isolate;
  overflow-wrap: anywhere;
}

.own-ai-status {
  display: block;
  font-size: 12px;
  line-height: 1.5;
  color: var(--awd-text-3);
  overflow-wrap: anywhere;

  &.is-warn {
    color: var(--awd-warning-text);
  }
}

.own-ai-actions {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
  flex-shrink: 0;
  flex-wrap: wrap;
}

.own-ai-tag {
  display: inline-flex;
  align-items: center;
  height: 24px;
  padding: 0 8px;
  border-radius: 4px;
  background: var(--awd-accent-soft);
  color: var(--awd-accent-text);
  font-size: 12px;
  font-weight: 500;
  white-space: nowrap;
}

.own-ai-btn {
  height: 28px;
  padding: 0 12px;
  margin: 0;
  border-radius: 6px;
  border: 1px solid var(--awd-border);
  background: var(--awd-surface);
  color: var(--awd-text);
  font-family: inherit;
  font-size: 12px;
  font-weight: 500;
  line-height: 26px;
  cursor: pointer;
  white-space: nowrap;
  transition: background-color 0.14s ease, border-color 0.14s ease;

  &:hover:not([disabled]) {
    border-color: var(--awd-border-strong);
    background: var(--awd-surface-2);
  }

  &:focus-visible {
    outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text);
    outline-offset: 1px;
  }

  &[disabled] {
    opacity: 0.5;
    cursor: not-allowed;
  }
}

.own-ai-btn-primary {
  background: var(--awd-accent);
  border-color: var(--awd-accent);
  color: var(--awd-text-on-accent);

  &:hover:not([disabled]) {
    background: var(--awd-accent-hover);
    border-color: var(--awd-accent-hover);
  }
}

.own-ai-btn-danger {
  background: var(--awd-danger);
  border-color: var(--awd-danger);
  color: var(--awd-text-on-accent);

  &:hover:not([disabled]) {
    opacity: 0.92;
    background: var(--awd-danger);
    border-color: var(--awd-danger);
  }
}

.own-ai-btn-quiet {
  height: 28px;
  padding: 0 6px;
  margin: 0;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--awd-text-2);
  font-family: inherit;
  font-size: 12px;
  font-weight: 500;
  line-height: 28px;
  cursor: pointer;
  white-space: nowrap;

  &:hover:not([disabled]) {
    color: var(--awd-text);
    background: var(--awd-surface-2);
  }

  &:focus-visible {
    outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text);
    outline-offset: 1px;
  }

  &[disabled] {
    opacity: 0.5;
    cursor: not-allowed;
  }
}

.own-ai-btn-remove:hover:not([disabled]) {
  color: var(--awd-danger-text);
  background: var(--awd-danger-soft);
}

.own-ai-editor {
  padding: 14px 16px;
  background: var(--awd-surface-2);
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.own-ai-editor-head {
  display: flex;
  align-items: center;
  gap: 8px;
}

.own-ai-editor-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--awd-text);
}

.own-ai-editor-badge {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--awd-surface-2);
  color: var(--awd-text-2);
}

.own-ai-mode-tabs {
  display: inline-flex;
  align-self: flex-start;
  gap: 4px;
  padding: 2px;
  border-radius: 6px;
  background: var(--awd-surface-2);
  border: 1px solid var(--awd-border-subtle);
}

.own-ai-mode-tab {
  height: 24px;
  padding: 0 10px;
  margin: 0;
  border: 0;
  border-radius: 4px;
  background: transparent;
  color: var(--awd-text-2);
  font-family: inherit;
  font-size: 12px;
  font-weight: 500;
  line-height: 24px;
  cursor: pointer;

  &.is-selected {
    background: var(--awd-surface);
    color: var(--awd-text);
    box-shadow: var(--awd-shadow-sm);
  }
}

.own-ai-field-row {
  display: flex;
  align-items: center;
  gap: 8px;
}

.own-ai-input {
  width: 100%;
  min-width: 0;
  height: 30px;
  padding: 0 10px;
  border: 1px solid var(--awd-border);
  border-radius: 6px;
  background: var(--awd-surface);
  color: var(--awd-text);
  font-size: 13px;
  line-height: 28px;
  box-sizing: border-box;

  &:focus {
    outline: none;
    border-color: var(--awd-accent);
  }

  &::placeholder {
    color: var(--awd-text-3);
    unicode-bidi: plaintext;
  }
}

.own-ai-field-row .own-ai-input {
  flex: 1;
  width: auto;
}

.own-ai-custom-fields {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.own-ai-custom-field {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.own-ai-field-label {
  font-size: 12px;
  font-weight: 500;
  color: var(--awd-text-2);
}

.own-ai-editor-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 2px;
}

.own-ai-note {
  display: block;
  font-size: 12px;
  line-height: 1.6;
  color: var(--awd-text-2);
}

.own-ai-note-warn {
  color: var(--awd-warning-text);
}

.own-ai-inline-error {
  display: block;
  font-size: 12px;
  line-height: 1.5;
  color: var(--awd-danger-text);
}

.own-ai-remove-bar {
  padding: 12px 16px;
  background: var(--awd-surface-2);
  border-top: 1px solid var(--awd-border-subtle);
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.own-ai-remove-title {
  font-size: 12.5px;
  font-weight: 500;
  color: var(--awd-text);
}

.own-ai-remove-targets {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.own-ai-target-chip {
  height: 28px;
  padding: 0 10px;
  margin: 0;
  border-radius: 6px;
  border: 1px solid var(--awd-border);
  background: var(--awd-surface);
  color: var(--awd-text-2);
  font-family: inherit;
  font-size: 12px;
  line-height: 26px;
  cursor: pointer;

  &.is-selected {
    border-color: var(--awd-accent);
    background: var(--awd-accent-soft);
    color: var(--awd-accent-text);
    font-weight: 500;
  }
}

@container awd-settings (max-width: 640px) {
  .own-ai-row {
    flex-wrap: wrap;
    row-gap: 6px;
  }

  .own-ai-name-col {
    width: auto;
    flex: 1 1 140px;
  }

  .own-ai-status-col {
    flex-basis: 100%;
    order: 3;
  }

  .own-ai-actions {
    order: 2;
  }

  .own-ai-field-row {
    flex-wrap: wrap;
  }

  .own-ai-field-row .own-ai-input {
    flex-basis: 100%;
  }
}
</style>
