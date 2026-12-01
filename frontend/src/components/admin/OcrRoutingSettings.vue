<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <SettingsSection :title="t('admin.ocrSettingsTitle')" :description="t('admin.ocrSettingsDesc')">
    <text v-if="error" class="ocr-settings-note is-error" role="alert">{{ error }}</text>
    <text v-if="notice" class="ocr-settings-note">{{ notice }}</text>
    <view class="ocr-settings-actions">
      <button v-for="option in options" :key="option.value" class="awd-set-btn" :disabled="busy || !version" :class="{ selected: choice === option.value }" @click="save(option.value)">{{ option.label }}</button>
      <button v-if="error" class="awd-set-btn" :disabled="busy" @click="load">{{ t('admin.ocrSettingsReload') }}</button>
    </view>
    <text v-if="saved" class="ocr-settings-note" role="status">{{ t('admin.ocrSettingsSaved') }}</text>
  </SettingsSection>
</template>
<script setup>
import { ref, computed, onMounted } from 'vue'
import SettingsSection from '@/components/settings/SettingsSection.vue'
import { getOcrRouting, setOcrRouting } from '@/services/api.js'
import { t } from '@/i18n'
const choice = ref('ask'), notice = ref(''), version = ref(''), error = ref(''), busy = ref(false), saved = ref(false)
const options = computed(() => [
  { value: 'ask', label: t('admin.ocrSettingsOptAsk') },
  { value: 'cloud', label: t('admin.ocrSettingsOptCloud') },
  { value: 'local', label: t('admin.ocrSettingsOptLocal') },
])
async function load() {
  busy.value = true; error.value = ''
  try { const response = await getOcrRouting(); const data = response.data || response; choice.value = data.choice; notice.value = data.notice; version.value = data.version }
  catch (e) { error.value = e.message || t('admin.ocrSettingsLoadFailed') }
  finally { busy.value = false }
}
async function save(value) {
  busy.value = true; error.value = ''; saved.value = false
  try { await setOcrRouting({ choice: value, version: version.value }); choice.value = value; saved.value = true }
  catch (e) { error.value = e.message || t('admin.ocrSettingsSaveFailed') }
  finally { busy.value = false }
}
onMounted(load)
</script>
<style lang="scss" scoped>
// 设置页通用按钮皮（--awd-* 令牌，深浅主题都对）。AdminPane 的 settings.scss 是 scoped 引入，
// 够不到本子组件；不自己引入的话裸 <button> 透出 uni-app 默认的浅色按钮皮（dev-board#1915）。
@import '@/components/settings/settings.scss';
.ocr-settings-note { display: block; font-size: 12px; line-height: 1.6; color: var(--awd-text-2); }
.ocr-settings-note.is-error { color: var(--awd-danger-text); }
.ocr-settings-actions { display: flex; flex-wrap: wrap; gap: 8px; margin: 10px 0 0; }
.ocr-settings-actions button { margin: 0; }
.ocr-settings-actions button::after { border: none; }
.ocr-settings-actions + .ocr-settings-note { margin-top: 8px; }
.ocr-settings-actions .selected { border-color: var(--awd-accent); color: var(--awd-accent-text); }
</style>
