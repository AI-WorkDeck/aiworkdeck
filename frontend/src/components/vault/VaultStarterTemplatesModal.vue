<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  团队知识库内置公开合同模板库（dev-board#2563）：
  遵循 Obsidian Pine 令牌与「产品质量线」克制原则：无营销标语、无装饰小字、无卡片套卡片；
  按法域/发布方分组、支持检索、只读预览（含出处与许可）、单选/多选/整组一键幂等导入并可直接用内置 Word 编辑器打开。
-->
<template>
  <view class="vst-mask" role="dialog" aria-modal="true" :aria-label="$t('vault.starterTitle')" @tap.self="$emit('close')">
    <view class="vst-modal">
      <view class="vst-head">
        <text class="vst-title">{{ $t('vault.starterTitle') }}</text>
        <component :is="'button'" type="button" class="vst-close" :aria-label="$t('vault.cancel')" @click="$emit('close')">×</component>
      </view>

      <view class="vst-bar">
        <view class="vst-tabs" role="tablist">
          <component
            :is="'button'"
            v-for="tab in jurisdictionTabs"
            :key="tab.key"
            type="button"
            role="tab"
            :aria-selected="jurisdiction === tab.key ? 'true' : 'false'"
            class="vst-tab"
            :class="{ active: jurisdiction === tab.key }"
            @click="jurisdiction = tab.key"
          >
            {{ tab.label }}<text class="vst-tab-count">{{ tab.count }}</text>
          </component>
        </view>
        <input
          v-model="query"
          class="vst-search"
          :placeholder="$t('vault.starterSearchPlaceholder')"
          :aria-label="$t('vault.starterSearchPlaceholder')"
        />
        <view v-if="selectedIds.length" class="vst-batch">
          <component
            :is="'button'"
            type="button"
            class="vst-btn vst-btn-primary"
            :disabled="batchBusy"
            @click="importSelected"
          >
            {{ batchBusy ? $t('vault.starterImporting') : $t('vault.starterImportSelected', { count: selectedIds.length }) }}
          </component>
          <component :is="'button'" type="button" class="vst-link" @click="selectedIds = []">{{ $t('vault.starterClearSelection') }}</component>
        </view>
      </view>

      <view v-if="loading" class="vst-state">
        <view class="vst-spinner"></view>
        <text>{{ $t('vault.starterLoading') }}</text>
      </view>

      <view v-else-if="loadError" class="vst-state vst-error" role="alert">
        <text>{{ loadError }}</text>
        <component :is="'button'" type="button" class="vst-btn" @click="loadCatalog">{{ $t('vault.retry') }}</component>
      </view>

      <view v-else class="vst-body">
        <scroll-view scroll-y class="vst-list">
          <view v-if="!groups.length" class="vst-empty">
            <text>{{ $t('vault.starterNoMatch') }}</text>
          </view>
          <view v-for="group in groups" :key="group.publisher.id" class="vst-group">
            <view class="vst-group-head">
              <text class="vst-group-name">{{ pubName(group.publisher) }}</text>
              <text v-if="pubRole(group.publisher)" class="vst-group-lic">{{ pubRole(group.publisher) }}</text>
              <text class="vst-group-lic">{{ licLabel(group.publisher) }}</text>
              <component
                :is="'button'"
                type="button"
                class="vst-link vst-pack-btn"
                :disabled="isGroupBusy(group)"
                @click="importGroup(group)"
              >
                {{ isGroupBusy(group) ? $t('vault.starterImporting') : $t('vault.starterImportPack') }}
              </component>
            </view>

            <view
              v-for="item in group.items"
              :key="item.id"
              class="vst-row"
              :class="{ selected: activeId === item.id }"
              role="button"
              tabindex="0"
              @tap="selectTemplate(item)"
              @keydown.enter="selectTemplate(item)"
            >
              <component
                :is="'button'"
                type="button"
                class="vst-check"
                :class="{ checked: isChecked(item.id) }"
                role="checkbox"
                :aria-checked="isChecked(item.id) ? 'true' : 'false'"
                :aria-label="itemTitle(item)"
                @click.stop="toggleSelect(item.id)"
              >{{ isChecked(item.id) ? '✓' : '' }}</component>

              <view class="vst-row-main">
                <text class="vst-row-title" :title="itemTitle(item)">{{ itemTitle(item) }}</text>
              </view>

              <text class="vst-fmt">{{ (item.format || 'docx').toUpperCase() }}</text>

              <view class="vst-row-act" @tap.stop>
                <view v-if="isImporting(item.id)" class="vst-inline-busy">
                  <view class="vst-spinner"></view>
                  <text>{{ $t('vault.starterImporting') }}</text>
                </view>
                <template v-else-if="rowStatus(item.id) === 'imported' || rowStatus(item.id) === 'skipped' || rowStatus(item.id) === 'copied' || rowStatus(item.id) === 'existing'">
                  <text class="vst-done-mark">✓ {{ statusLabel(rowStatus(item.id)) }}</text>
                  <component
                    :is="'button'"
                    type="button"
                    class="vst-link"
                    @click="openImported(item.id)"
                  >{{ $t('vault.openNote') }}</component>
                </template>
                <template v-else-if="rowStatus(item.id) === 'failed'">
                  <text class="vst-err-inline">{{ $t('vault.starterFailedShort') }}</text>
                  <component :is="'button'" type="button" class="vst-btn vst-btn-sm" @click="importOne(item)">{{ $t('vault.retry') }}</component>
                </template>
                <component
                  :is="'button'"
                  v-else
                  type="button"
                  class="vst-btn vst-btn-sm"
                  @click="importOne(item)"
                >{{ $t('vault.starterImport') }}</component>
              </view>
            </view>
          </view>
        </scroll-view>

        <scroll-view scroll-y class="vst-detail">
          <template v-if="activeTemplate">
            <view class="vst-detail-head">
              <text class="vst-detail-title">{{ itemTitle(activeTemplate) }}</text>
              <view class="vst-detail-actions">
                <component
                  :is="'button'"
                  v-if="activeImportedPath"
                  type="button"
                  class="vst-btn vst-btn-primary"
                  @click="openImported(activeTemplate.id)"
                >{{ $t('vault.starterOpenInWord') }}</component>
                <component
                  :is="'button'"
                  type="button"
                  class="vst-btn"
                  :class="{ 'vst-btn-primary': !activeImportedPath }"
                  :disabled="isImporting(activeTemplate.id)"
                  @click="importOne(activeTemplate)"
                >
                  {{ isImporting(activeTemplate.id)
                    ? $t('vault.starterImporting')
                    : (activeImportedPath ? $t('vault.starterImportAgain') : $t('vault.starterImport')) }}
                </component>
              </view>
            </view>

            <text v-if="itemSummary(activeTemplate)" class="vst-detail-summary">{{ itemSummary(activeTemplate) }}</text>

            <view v-if="activeState && activeState.path" class="vst-saved-path">
              <text>{{ $t('vault.starterSavedAt', { path: displayPath(activeState.path) }) }}</text>
            </view>
            <view v-if="activeState && activeState.status === 'failed'" class="vst-error-line" role="alert">
              <text>{{ errTextForCode(activeState.error) }}</text>
            </view>

            <view class="vst-meta">
              <view class="vst-meta-row">
                <text class="vst-meta-k">{{ $t('vault.starterPublisher') }}</text>
                <text class="vst-meta-v">{{ itemAuthority(activeTemplate) }}</text>
              </view>
              <view class="vst-meta-row">
                <text class="vst-meta-k">{{ $t('vault.starterLicense') }}</text>
                <text class="vst-meta-v">{{ licLabel(activeTemplate) }}</text>
              </view>
              <view class="vst-meta-row">
                <text class="vst-meta-k">{{ $t('vault.starterSource') }}</text>
                <text class="vst-meta-v vst-ltr">{{ activeTemplate.sourceUrl }}</text>
              </view>
              <view class="vst-meta-row">
                <text class="vst-meta-k">{{ $t('vault.starterSize') }}</text>
                <text class="vst-meta-v">{{ formatSize(activeTemplate.size) }} · {{ (activeTemplate.format || 'docx').toUpperCase() }}</text>
              </view>
            </view>

            <view class="vst-preview-wrap">
              <text class="vst-preview-label">{{ $t('vault.starterPreview') }}</text>
              <view v-if="previewLoading" class="vst-inline-busy">
                <view class="vst-spinner"></view>
                <text>{{ $t('vault.readingFile') }}</text>
              </view>
              <view v-else-if="previewError" class="vst-error-line">
                <text>{{ previewError }}</text>
              </view>
              <!-- eslint-disable-next-line vue/no-v-html -->
              <view v-else class="vst-preview-body markdown-body" v-html="previewHtml"></view>
            </view>

            <details v-if="activePublisher" class="vst-disclaimer">
              <summary>{{ $t('vault.learnMore') }}</summary>
              <p>{{ pubNotice(activePublisher) }}</p>
            </details>
          </template>
          <view v-else class="vst-empty">
            <text>{{ $t('vault.starterSelectHint') }}</text>
          </view>
        </scroll-view>
      </view>

      <view class="vst-foot">
        <text class="vst-foot-note">{{ $t('vault.starterDisclaimer') }}</text>
      </view>
    </view>
  </view>
</template>

<script>
import MarkdownIt from 'markdown-it'
import {
  getVaultStarterTemplates,
  previewVaultStarterTemplate,
  importVaultStarterTemplates,
} from '@/services/api.js'
import { vaultErrorText, vaultDisplayPath } from './vaultTree.js'
import {
  templateTitle,
  templateSummary,
  publisherDisplayName,
  publisherRole,
  licenseLabel,
  publisherNotice,
  templateAuthority,
  formatFileSize,
  filterAndGroupTemplates,
  applyImportResults,
  seedImportedState,
} from './vaultStarterTemplates.js'

const md = new MarkdownIt({ html: false, linkify: false, breaks: false })

export default {
  name: 'VaultStarterTemplatesModal',
  emits: ['close', 'imported', 'open-file'],
  data() {
    return {
      loading: true,
      loadError: '',
      catalog: null,
      jurisdiction: 'all',
      query: '',
      selectedIds: [],
      activeId: '',
      importingIds: {},
      importStates: {},
      previewCache: {},
      previewLoading: false,
      previewError: '',
      previewMarkdown: '',
    }
  },
  computed: {
    locale() {
      return (this.$i18n && this.$i18n.locale) || 'en-US'
    },
    allTemplates() {
      return (this.catalog && this.catalog.templates) || []
    },
    jurisdictionTabs() {
      const all = this.allTemplates
      const intlCount = all.filter((t) => t.jurisdiction === 'intl').length
      const cnCount = all.filter((t) => t.jurisdiction === 'cn').length
      return [
        { key: 'all', label: this.$t('vault.starterTabAll'), count: all.length },
        { key: 'intl', label: this.$t('vault.starterTabIntl'), count: intlCount },
        { key: 'cn', label: this.$t('vault.starterTabCn'), count: cnCount },
      ]
    },
    groups() {
      return filterAndGroupTemplates(this.catalog, {
        jurisdiction: this.jurisdiction,
        query: this.query,
        locale: this.locale,
        t: this.$t,
      })
    },
    activeTemplate() {
      return this.allTemplates.find((t) => t.id === this.activeId) || null
    },
    activePublisher() {
      if (!this.activeTemplate || !this.catalog) return null
      return (this.catalog.publishers || []).find((p) => p.id === this.activeTemplate.publisherId) || null
    },
    activeState() {
      return this.activeId ? this.importStates[this.activeId] || null : null
    },
    activeImportedPath() {
      const st = this.activeState
      return st && st.path && st.status !== 'failed' ? st.path : ''
    },
    batchBusy() {
      return this.selectedIds.some((id) => !!this.importingIds[id])
    },
    previewHtml() {
      return this.previewMarkdown ? md.render(this.previewMarkdown) : ''
    },
  },
  watch: {
    groups(list) {
      if (!list.length) return
      const stillVisible = list.some((g) => g.items.some((i) => i.id === this.activeId))
      if (!stillVisible) this.selectTemplate(list[0].items[0])
    },
  },
  mounted() {
    this._onKeyDown = (e) => {
      if (e.key === 'Escape') this.$emit('close')
    }
    if (typeof window !== 'undefined') window.addEventListener('keydown', this._onKeyDown)
    this.loadCatalog()
  },
  beforeUnmount() {
    if (typeof window !== 'undefined' && this._onKeyDown) {
      window.removeEventListener('keydown', this._onKeyDown)
    }
  },
  methods: {
    itemTitle(item) { return templateTitle(item, this.$t) },
    itemSummary(item) { return templateSummary(item, this.$t) },
    itemAuthority(item) { return templateAuthority(item, this.$t) },
    pubName(pub) { return publisherDisplayName(pub, this.$t) },
    pubRole(pub) { return publisherRole(pub, this.$t) },
    licLabel(obj) { return licenseLabel(obj, this.$t) },
    pubNotice(pub) { return publisherNotice(pub, this.$t) },
    formatSize(bytes) { return formatFileSize(bytes) },
    isChecked(id) { return this.selectedIds.includes(id) },
    isImporting(id) { return !!this.importingIds[id] },
    rowStatus(id) { return (this.importStates[id] && this.importStates[id].status) || '' },
    isGroupBusy(group) {
      return group.items.some((i) => !!this.importingIds[i.id])
    },
    statusLabel(status) {
      if (status === 'copied') return this.$t('vault.starterSavedCopy')
      if (status === 'skipped' || status === 'existing') return this.$t('vault.starterImported')
      return this.$t('vault.starterImported')
    },
    errTextForCode(code) {
      return vaultErrorText({ data: { error: code } }, this.$t)
    },
    async loadCatalog() {
      this.loading = true
      this.loadError = ''
      try {
        const data = await getVaultStarterTemplates()
        this.catalog = data
        this.importStates = seedImportedState(data && data.importedPaths)
        if (this.groups.length && this.groups[0].items.length) {
          this.selectTemplate(this.groups[0].items[0])
        }
      } catch (e) {
        this.loadError = vaultErrorText(e, this.$t)
      } finally {
        this.loading = false
      }
    },
    toggleSelect(id) {
      if (this.selectedIds.includes(id)) {
        this.selectedIds = this.selectedIds.filter((x) => x !== id)
      } else {
        this.selectedIds = [...this.selectedIds, id]
      }
    },
    displayPath(path) {
      return vaultDisplayPath(path, this.$t)
    },
    async selectTemplate(item) {
      if (!item || !item.id) return
      this.activeId = item.id
      this.previewError = ''
      if (this.previewCache[item.id] !== undefined) {
        this.previewMarkdown = this.previewCache[item.id]
        this.previewLoading = false
        return
      }
      this.previewMarkdown = ''
      this.previewLoading = true
      const requestedId = item.id
      try {
        const res = await previewVaultStarterTemplate(requestedId)
        const content = (res && res.content) || ''
        this.previewCache = { ...this.previewCache, [requestedId]: content }
        if (this.activeId === requestedId) this.previewMarkdown = content
      } catch (e) {
        if (this.activeId === requestedId) this.previewError = vaultErrorText(e, this.$t)
      } finally {
        if (this.activeId === requestedId) this.previewLoading = false
      }
    },
    async runImport(ids) {
      const targetIds = ids.filter((id) => !this.importingIds[id])
      if (!targetIds.length) return
      const busy = { ...this.importingIds }
      for (const id of targetIds) busy[id] = true
      this.importingIds = busy
      try {
        const res = await importVaultStarterTemplates(targetIds)
        const results = (res && res.results) || []
        this.importStates = applyImportResults(this.importStates, results)
        const succeeded = results.filter((r) => r.status !== 'failed')
        if (succeeded.length) {
          this.$emit('imported', results)
          // 单份导入行内已有「✓ 已导入」与保存路径回显；仅在批量/整组导入或另存副本时弹 toast，保持克制
          const copied = results.filter((r) => r.status === 'copied').length
          if (typeof uni !== 'undefined' && (targetIds.length > 1 || copied > 0)) {
            const msg = copied > 0
              ? this.$t('vault.starterImportedCopyToast', { count: succeeded.length })
              : this.$t('vault.starterImportedToast', { count: succeeded.length })
            uni.showToast({ title: msg, icon: 'none' })
          }
        }
        const failed = results.filter((r) => r.status === 'failed')
        if (failed.length && !succeeded.length && typeof uni !== 'undefined') {
          uni.showToast({ title: this.errTextForCode(failed[0].error), icon: 'none' })
        }
      } catch (e) {
        const errCode = (e && e.data && e.data.error) || 'io_error'
        this.importStates = applyImportResults(
          this.importStates,
          targetIds.map((id) => ({ id, status: 'failed', error: errCode })),
        )
        if (typeof uni !== 'undefined') {
          uni.showToast({ title: vaultErrorText(e, this.$t), icon: 'none' })
        }
      } finally {
        const nextBusy = { ...this.importingIds }
        for (const id of targetIds) delete nextBusy[id]
        this.importingIds = nextBusy
      }
    },
    async importOne(item) {
      if (!item || !item.id) return
      await this.runImport([item.id])
    },
    async importGroup(group) {
      const ids = group.items.map((i) => i.id)
      await this.runImport(ids)
    },
    async importSelected() {
      const ids = [...this.selectedIds]
      await this.runImport(ids)
      this.selectedIds = []
    },
    openImported(id) {
      const st = this.importStates[id]
      if (!st || !st.path) return
      this.$emit('open-file', { path: st.path, absPath: st.absPath || '' })
    },
  },
}
</script>

<style scoped>
.vst-mask {
  position: fixed;
  inset: 0;
  z-index: 900;
  background: rgba(0, 0, 0, 0.42);
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
  animation: vst-fade var(--awd-motion-base, 160ms) ease-out;
}
.vst-modal {
  width: min(980px, 100%);
  height: min(680px, calc(100vh - 48px));
  background: var(--awd-surface);
  color: var(--awd-text);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-lg, 10px);
  box-shadow: var(--awd-shadow-lg, 0 18px 48px rgba(0, 0, 0, 0.24));
  display: flex;
  flex-direction: column;
  overflow: hidden;
  animation: vst-rise var(--awd-motion-base, 180ms) ease-out;
}
.vst-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 14px 18px;
  border-bottom: 1px solid var(--awd-border-subtle);
  flex-shrink: 0;
}
.vst-title {
  font-size: 15px;
  font-weight: 600;
  color: var(--awd-text);
}
.vst-close {
  font-family: inherit;
  width: 28px;
  height: 28px;
  line-height: 26px;
  padding: 0;
  margin: 0;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: var(--awd-text-2);
  font-size: 18px;
  cursor: pointer;
  outline: none;
}
.vst-close::after { border: none; }
.vst-close:hover { background: var(--awd-accent-wash); color: var(--awd-text); }

.vst-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  padding: 10px 18px;
  border-bottom: 1px solid var(--awd-border-subtle);
  background: var(--awd-surface-2);
  flex-shrink: 0;
}
.vst-tabs {
  display: flex;
  align-items: center;
  gap: 4px;
}
.vst-tab {
  font-family: inherit;
  height: 28px;
  line-height: 26px;
  padding: 0 10px;
  margin: 0;
  font-size: 12px;
  border-radius: 5px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--awd-text-2);
  cursor: pointer;
  white-space: nowrap;
}
.vst-tab::after { border: none; }
.vst-tab:hover { background: var(--awd-accent-wash); color: var(--awd-text); }
.vst-tab.active {
  background: var(--awd-surface);
  border-color: var(--awd-border);
  color: var(--awd-text);
  font-weight: 500;
}
.vst-tab-count {
  margin-inline-start: 5px;
  color: var(--awd-text-3);
  font-weight: 400;
}
.vst-search {
  flex: 1;
  min-width: 180px;
  height: 28px;
  padding: 0 10px;
  font-size: 12px;
  border: 1px solid var(--awd-border);
  border-radius: 5px;
  background: var(--awd-surface);
  color: var(--awd-text);
}
.vst-search:focus {
  outline: var(--awd-focus-width, 2px) solid var(--awd-accent);
  border-color: transparent;
}
.vst-batch {
  display: flex;
  align-items: center;
  gap: 8px;
}

.vst-body {
  flex: 1;
  min-height: 0;
  display: flex;
}
.vst-list {
  width: 54%;
  min-width: 0;
  height: 100%;
  border-inline-end: 1px solid var(--awd-border-subtle);
}
.vst-detail {
  width: 46%;
  min-width: 0;
  height: 100%;
  padding: 16px 18px;
  box-sizing: border-box;
}

.vst-group {
  padding-bottom: 6px;
}
.vst-group-head {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 16px 6px;
  position: sticky;
  top: 0;
  background: var(--awd-surface);
  z-index: 1;
}
.vst-group-name {
  font-size: 12px;
  font-weight: 600;
  color: var(--awd-text-2);
}
.vst-group-lic {
  font-size: 11px;
  color: var(--awd-text-3);
}
.vst-pack-btn {
  margin-inline-start: auto;
}

.vst-row {
  display: flex;
  align-items: center;
  gap: 8px;
  min-height: 36px;
  padding: 5px 16px;
  cursor: pointer;
  border-bottom: 1px solid var(--awd-border-subtle);
  text-align: start;
}
.vst-row:last-child { border-bottom: none; }
.vst-row:hover { background: var(--awd-accent-wash); }
.vst-row.selected { background: var(--awd-accent-wash); }

.vst-check {
  font-family: inherit;
  width: 16px;
  height: 16px;
  line-height: 14px;
  padding: 0;
  margin: 0;
  border-radius: 3px;
  border: 1px solid var(--awd-border);
  background: var(--awd-surface);
  color: var(--awd-text-on-accent);
  font-size: 11px;
  flex-shrink: 0;
  cursor: pointer;
  display: flex;
  align-items: center;
  justify-content: center;
}
.vst-check::after { border: none; }
.vst-check.checked {
  background: var(--awd-accent);
  border-color: var(--awd-accent);
}
.vst-row-main {
  flex: 1;
  min-width: 0;
}
.vst-row-title {
  display: block;
  font-size: 13px;
  color: var(--awd-text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.vst-fmt {
  font-size: 10px;
  letter-spacing: 0.02em;
  color: var(--awd-text-3);
  border: 1px solid var(--awd-border-subtle);
  padding: 1px 5px;
  border-radius: 3px;
  flex-shrink: 0;
}
.vst-row-act {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.vst-btn {
  font-family: inherit;
  height: 28px;
  line-height: 26px;
  padding: 0 11px;
  margin: 0;
  font-size: 12px;
  border-radius: 5px;
  border: 1px solid var(--awd-border);
  background: var(--awd-surface);
  color: var(--awd-text);
  cursor: pointer;
  white-space: nowrap;
}
.vst-btn::after { border: none; }
.vst-btn:hover { background: var(--awd-accent-wash); }
.vst-btn-sm { height: 24px; line-height: 22px; padding: 0 9px; font-size: 12px; }
.vst-btn-primary {
  background: var(--awd-accent);
  border-color: transparent;
  color: var(--awd-text-on-accent);
}
.vst-btn-primary:hover { background: var(--awd-accent); filter: brightness(1.06); }
.vst-btn[disabled] { opacity: 0.55; cursor: default; filter: none; }

.vst-link {
  font-family: inherit;
  padding: 0;
  margin: 0;
  border: none;
  background: transparent;
  color: var(--awd-accent-text);
  font-size: 12px;
  cursor: pointer;
  white-space: nowrap;
  line-height: 1.4;
}
.vst-link::after { border: none; }
.vst-link:hover { text-decoration: underline; }
.vst-link[disabled] { opacity: 0.5; cursor: default; text-decoration: none; }
.vst-pack-btn { margin-inline-start: auto; }

.vst-done-mark {
  font-size: 12px;
  color: var(--awd-accent-text);
  white-space: nowrap;
}
.vst-err-inline {
  font-size: 11px;
  color: var(--awd-danger-text);
}
.vst-inline-busy {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--awd-text-3);
}

.vst-detail-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 8px;
}
.vst-detail-title {
  font-size: 15px;
  font-weight: 600;
  color: var(--awd-text);
  line-height: 1.35;
}
.vst-detail-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}
.vst-detail-summary {
  display: block;
  font-size: 13px;
  color: var(--awd-text-2);
  line-height: 1.55;
  margin-bottom: 12px;
}
.vst-saved-path {
  font-size: 12px;
  color: var(--awd-accent-text);
  background: var(--awd-accent-wash);
  padding: 6px 10px;
  border-radius: 5px;
  margin-bottom: 12px;
  overflow-wrap: anywhere;
}
.vst-error-line {
  font-size: 12px;
  color: var(--awd-danger-text);
  margin-bottom: 10px;
}

.vst-meta {
  border-top: 1px solid var(--awd-border-subtle);
  border-bottom: 1px solid var(--awd-border-subtle);
  padding: 8px 0;
  margin-bottom: 14px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.vst-meta-row {
  display: flex;
  align-items: baseline;
  gap: 10px;
  font-size: 12px;
}
.vst-meta-k {
  width: 72px;
  flex-shrink: 0;
  color: var(--awd-text-3);
}
.vst-meta-v {
  flex: 1;
  min-width: 0;
  color: var(--awd-text-2);
  overflow-wrap: anywhere;
}
.vst-ltr {
  direction: ltr;
  unicode-bidi: isolate;
  text-align: start;
}

.vst-preview-wrap {
  margin-bottom: 14px;
}
.vst-preview-label {
  display: block;
  font-size: 12px;
  font-weight: 600;
  color: var(--awd-text-2);
  margin-bottom: 8px;
}
.vst-preview-body {
  font-size: 12.5px;
  line-height: 1.65;
  color: var(--awd-text);
  overflow-wrap: anywhere;
}
.vst-preview-body :deep(h1),
.vst-preview-body :deep(h2),
.vst-preview-body :deep(h3) {
  font-size: 13px;
  font-weight: 600;
  margin: 10px 0 4px;
  color: var(--awd-text);
}
.vst-preview-body :deep(p) {
  margin: 0 0 8px;
}
.vst-preview-body :deep(table) {
  width: 100%;
  border-collapse: collapse;
  margin: 8px 0;
  font-size: 11.5px;
}
.vst-preview-body :deep(th),
.vst-preview-body :deep(td) {
  border: 1px solid var(--awd-border-subtle);
  padding: 4px 6px;
  text-align: start;
}
.vst-disclaimer {
  display: block;
  font-size: 11.5px;
  color: var(--awd-text-3);
  line-height: 1.5;
  padding-top: 10px;
  border-top: 1px solid var(--awd-border-subtle);
}

.vst-foot {
  padding: 9px 18px;
  border-top: 1px solid var(--awd-border-subtle);
  background: var(--awd-surface-2);
  flex-shrink: 0;
}
.vst-foot-note {
  font-size: 11.5px;
  color: var(--awd-text-3);
}

.vst-state {
  flex: 1;
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 10px;
  font-size: 13px;
  color: var(--awd-text-2);
}
.vst-error { color: var(--awd-danger-text); }
.vst-empty {
  padding: 28px 16px;
  font-size: 13px;
  color: var(--awd-text-3);
  text-align: center;
}
.vst-spinner {
  width: 12px;
  height: 12px;
  border-radius: 50%;
  border: 2px solid var(--awd-border);
  border-top-color: var(--awd-accent);
  animation: vst-spin 0.8s linear infinite;
  flex-shrink: 0;
}
.vst-btn:focus-visible,
.vst-tab:focus-visible,
.vst-link:focus-visible,
.vst-close:focus-visible,
.vst-check:focus-visible,
.vst-row:focus-visible {
  outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text);
  outline-offset: 1px;
}
@keyframes vst-spin { to { transform: rotate(360deg); } }
@keyframes vst-fade { from { opacity: 0; } to { opacity: 1; } }
@keyframes vst-rise { from { opacity: 0; transform: translateY(6px); } to { opacity: 1; transform: none; } }
@media (max-width: 720px) {
  .vst-body { flex-direction: column; }
  .vst-list { width: 100%; height: 52%; border-inline-end: none; border-bottom: 1px solid var(--awd-border-subtle); }
  .vst-detail { width: 100%; height: 48%; }
}
@media (prefers-reduced-motion: reduce) {
  .vst-mask, .vst-modal { animation: none; }
  .vst-spinner { animation-duration: 2.4s; }
}
</style>
