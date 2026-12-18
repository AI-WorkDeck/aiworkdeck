<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 逐份核查表（dev-board#2460 方案 B 流程二第 3–4 步）：review_files 的每份结论一行——
     文件、结论、条款、原文摘录、下一步；打不开的标「未读」（虚线）写原因；没发现的收成一行。复制即一张表。 -->
<template>
  <view class="check-table" data-file-check>
    <view class="check-head">
      <text class="check-title">{{ $t('chat.fileCheckTitle', { count: table.hits.length }) }}</text>
      <view class="check-actions">
        <component :is="'button'" v-if="canOpenTab" type="button" class="check-link" data-file-check-open-tab @click="$emit('open-tab')">{{ $t('chat.fileCheckOpenTab') }}</component>
        <component :is="'button'" type="button" class="check-link" @click="$emit('copy')">{{ $t('chat.fileCheckCopy') }}</component>
      </view>
    </view>

    <view class="check-rows" role="list">
      <view v-for="row in table.hits" :key="'h' + row.fileId" class="check-row" role="listitem">
        <view class="check-line">
          <component :is="'button'" type="button" class="check-file" :title="row.path" @click="$emit('open-file', row)">{{ row.name }}</component>
          <text class="check-result">{{ resultOf(row) }}</text>
        </view>
        <text v-if="row.clause || row.quote" class="check-quote">
          <text v-if="row.clause" class="check-clause">{{ row.clause }}</text>{{ row.clause && row.quote ? ' ' : '' }}<text v-if="row.quote">“{{ row.quote }}”</text>
        </text>
        <text v-if="row.quoteUnverified" class="check-muted">{{ $t('chat.fileCheckQuoteUnverified') }}</text>
        <text v-if="row.todo" class="check-todo">{{ $t('chat.fileCheckNext', { todo: row.todo }) }}</text>
      </view>

      <view v-for="row in table.unread" :key="'u' + row.fileId" class="check-row is-unread" role="listitem">
        <view class="check-line">
          <component :is="'button'" type="button" class="check-file" :title="row.path" @click="$emit('open-file', row)">{{ row.name }}</component>
          <text class="check-result is-unread">{{ $t('chat.fileCheckUnread') }}</text>
        </view>
        <text class="check-quote">{{ row.reason }}</text>
      </view>
    </view>

    <template v-if="table.noneCount">
      <component :is="'button'" type="button" class="check-link check-none-toggle" :aria-expanded="showNone ? 'true' : 'false'"
                 @click="showNone = !showNone">{{ $t('chat.fileCheckNoneToggle', { count: table.noneCount }) }}</component>
      <text v-if="showNone" class="check-none">{{ noneText }}</text>
    </template>
  </view>
</template>

<script>
import { resultOf, joinNames } from '@/utils/fileCheck.js'

export default {
  name: 'FileCheckTable',
  props: {
    // parseFileCheck() 的结果
    table: { type: Object, required: true },
    // 宿主能在中间区开整宽标签时才给「在标签页中打开」
    canOpenTab: { type: Boolean, default: false },
  },
  emits: ['open-file', 'copy', 'open-tab'],
  data() {
    return { showNone: false }
  },
  computed: {
    noneText() { return joinNames(this.table.none, this.$i18n && this.$i18n.locale) },
  },
  methods: {
    resultOf(row) { return resultOf(this.$t, row) },
  },
}
</script>

<style scoped>
.check-table { display: flex; flex-direction: column; gap: 8px; margin: 10px 0 4px; }
.check-head { display: flex; align-items: baseline; justify-content: space-between; gap: 8px; }
.check-actions { display: flex; flex: none; gap: 12px; }
.check-title { font-size: var(--awd-panel-fs); font-weight: 600; color: var(--awd-text); }
.check-link { margin: 0; padding: 0; border: 0; background: transparent; font: inherit; font-size: var(--awd-panel-fs-meta); color: var(--awd-accent-text); text-align: start; }
.check-link::after, .check-file::after { border: 0; }
.check-link:hover { text-decoration: underline; text-underline-offset: 2px; }
.check-rows { display: flex; flex-direction: column; border-top: 1px solid var(--awd-border); }
.check-row { display: flex; flex-direction: column; gap: 3px; padding: 8px 0; border-bottom: 1px solid var(--awd-border); }
.check-row.is-unread { padding: 8px 10px; margin: 6px 0; border: 1px dashed var(--awd-border-strong); border-radius: var(--awd-radius-md); }
.check-line { display: flex; align-items: baseline; justify-content: space-between; gap: 10px; }
.check-file { margin: 0; padding: 0; min-width: 0; border: 0; background: transparent; font: inherit; font-size: var(--awd-panel-fs); color: var(--awd-text); text-align: start; overflow-wrap: anywhere; }
.check-file:hover { color: var(--awd-accent-text); text-decoration: underline; text-underline-offset: 2px; }
.check-result { flex: none; font-size: var(--awd-panel-fs-meta); font-weight: 600; color: var(--awd-text); white-space: nowrap; }
.check-result.is-unread { font-weight: 400; color: var(--awd-text-2); }
.check-quote { font-size: var(--awd-panel-fs-meta); line-height: 1.5; color: var(--awd-text-2); overflow-wrap: anywhere; }
.check-clause { color: var(--awd-text); }
.check-todo { font-size: var(--awd-panel-fs-meta); line-height: 1.5; color: var(--awd-text); overflow-wrap: anywhere; }
.check-muted { font-size: var(--awd-panel-fs-meta); color: var(--awd-text-3); }
.check-none { font-size: var(--awd-panel-fs-meta); line-height: 1.6; color: var(--awd-text-2); overflow-wrap: anywhere; }
.check-file:focus-visible, .check-link:focus-visible {
  outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text); outline-offset: 2px; box-shadow: 0 0 0 1px var(--awd-surface);
}
</style>
