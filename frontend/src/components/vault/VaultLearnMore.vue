<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <details class="vault-learn-more">
    <summary>{{ $t('vault.learnMore') }}</summary>
    <p>{{ $t('vault.formatDetails') }}</p>
    <p v-if="path">{{ $t('vault.settingsCurrent') }}</p>
    <p v-if="path" class="vault-location">{{ path }}</p>
  </details>
</template>

<script>
export default {
  name: 'VaultLearnMore',
  props: { path: { type: String, default: '' } },
}
</script>

<style scoped>
.vault-learn-more { color: var(--awd-text-2); font-size: var(--awd-panel-fs); line-height: 1.5; }
summary { cursor: pointer; min-height: 28px; }
summary:focus-visible { outline: 2px solid var(--awd-accent); outline-offset: 2px; }
p { margin: 6px 0; }
.vault-location { overflow-wrap: anywhere; direction: ltr; unicode-bidi: isolate; }
</style>
