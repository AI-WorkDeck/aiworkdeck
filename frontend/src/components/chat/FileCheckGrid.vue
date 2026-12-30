<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 逐份核查表的整宽标签（dev-board#2460，owner 定：面板里照旧挂在回答下，另可在中间区开一个整宽标签看真正的分栏表）。
     数据同 FileCheckTable：parseFileCheck() 的结果；没发现的收成一行可展开。 -->
<template>
  <section class="grid-pane" data-file-check-grid :aria-label="$t('chat.fileCheckTabName')">
    <header class="grid-toolbar">
      <div class="grid-heading">
        <h1 class="grid-title">{{ $t('chat.fileCheckTitle', { count: hits.length }) }}</h1>
        <p v-if="table.coverage" class="grid-coverage">{{ table.coverage }}</p>
      </div>
      <component :is="'button'" type="button" class="grid-copy" @click="copy">{{ $t('chat.fileCheckCopy') }}</component>
    </header>

    <div class="grid-scroll" tabindex="0" :aria-label="$t('chat.fileCheckTabName')">
      <table class="grid">
        <colgroup>
          <col class="c-file"><col class="c-result"><col class="c-clause"><col class="c-quote"><col class="c-todo">
        </colgroup>
        <thead>
          <tr>
            <th scope="col">{{ $t('chat.fileCheckColFile') }}</th>
            <th scope="col">{{ $t('chat.fileCheckColResult') }}</th>
            <th scope="col">{{ $t('chat.fileCheckColClause') }}</th>
            <th scope="col">{{ $t('chat.fileCheckColQuote') }}</th>
            <th scope="col">{{ $t('chat.fileCheckColTodo') }}</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="row in hits" :key="'h' + row.fileId">
            <td><component :is="'button'" type="button" class="grid-file" :title="row.path" @click="$emit('open-file', row)">{{ row.name }}</component></td>
            <td class="grid-result">{{ resultOf(row) }}</td>
            <td>{{ row.clause }}</td>
            <td>
              <span v-if="row.quote">“{{ row.quote }}”</span>
              <span v-if="row.quoteUnverified" class="grid-muted">{{ $t('chat.fileCheckQuoteUnverified') }}</span>
            </td>
            <td>{{ row.todo }}</td>
          </tr>
          <tr v-for="row in unread" :key="'u' + row.fileId" class="is-unread">
            <td><component :is="'button'" type="button" class="grid-file" :title="row.path" @click="$emit('open-file', row)">{{ row.name }}</component></td>
            <td class="grid-result">{{ $t('chat.fileCheckUnread') }}</td>
            <td colspan="3">{{ row.reason }}</td>
          </tr>
          <tr v-if="table.noneCount" class="is-none">
            <td colspan="5">
              <component :is="'button'" type="button" class="grid-toggle" :aria-expanded="showNone ? 'true' : 'false'" @click="showNone = !showNone">
                {{ $t('chat.fileCheckNoneToggle', { count: table.noneCount }) }}
              </component>
              <p v-if="showNone" class="grid-none">{{ noneText }}</p>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
  </section>
</template>

<script>
import { resultOf, tableText, joinNames } from '@/utils/fileCheck.js'
import { copyToClipboard } from '@/utils/chatClipboard.js'

export default {
  name: 'FileCheckGrid',
  props: {
    // parseFileCheck() 的结果（标签里存的是一份拷贝，重开应用也还在）
    table: { type: Object, required: true },
  },
  emits: ['open-file'],
  data() {
    return { showNone: false }
  },
  computed: {
    hits() { return Array.isArray(this.table.hits) ? this.table.hits : [] },
    unread() { return Array.isArray(this.table.unread) ? this.table.unread : [] },
    noneText() { return joinNames(this.table.none, this.$i18n && this.$i18n.locale) },
  },
  methods: {
    resultOf(row) { return resultOf(this.$t, row) },
    copy() { copyToClipboard(tableText(this.$t, this.table)) },
  },
}
</script>

<style scoped>
.grid-pane { display: flex; flex-direction: column; height: 100%; min-height: 0; background: var(--awd-bg); color: var(--awd-text); }
.grid-toolbar { display: flex; align-items: flex-start; justify-content: space-between; gap: 16px; padding: 16px 24px 12px; border-bottom: 1px solid var(--awd-border); }
.grid-heading { min-width: 0; }
.grid-title { margin: 0; font-size: var(--awd-font-size-title); font-weight: 600; line-height: 1.4; font-variant-numeric: tabular-nums; }
.grid-coverage { margin: 4px 0 0; font-size: var(--awd-panel-fs-meta); line-height: 1.5; color: var(--awd-text-2); font-variant-numeric: tabular-nums; }
.grid-copy::after, .grid-toggle::after, .grid-file::after { border: 0; }
.grid-copy, .grid-toggle, .grid-file {
  margin: 0; padding: 0; border: 0; background: transparent; font: inherit; color: var(--awd-accent-text); text-align: start; cursor: pointer;
}
.grid-copy { flex: none; font-size: var(--awd-panel-fs-meta); }
.grid-copy:hover, .grid-toggle:hover, .grid-file:hover { text-decoration: underline; text-underline-offset: 2px; }
.grid-scroll { flex: 1; min-height: 0; overflow: auto; padding: 0 24px 24px; }
.grid { width: 100%; min-width: 760px; border-collapse: collapse; table-layout: fixed; font-size: var(--awd-font-size-body); line-height: 1.55; }
.c-file { width: 19%; } .c-result { width: 15%; } .c-clause { width: 12%; } .c-quote { width: 34%; } .c-todo { width: 20%; }
.grid th {
  position: sticky; top: 0; z-index: 1; padding: 10px 12px 8px; background: var(--awd-bg);
  border-bottom: 1px solid var(--awd-border-strong); text-align: start; font-size: var(--awd-panel-fs-meta); font-weight: 600; color: var(--awd-text-2);
}
.grid td { padding: 10px 12px; border-bottom: 1px solid var(--awd-border); vertical-align: top; overflow-wrap: anywhere; color: var(--awd-text); }
.grid-file { color: var(--awd-text); overflow-wrap: anywhere; }
.grid-result { font-weight: 600; }
.grid td.grid-result { overflow-wrap: break-word; }
.grid td:nth-child(4) { color: var(--awd-text-2); }
.grid-muted { display: block; margin-top: 4px; font-size: var(--awd-panel-fs-meta); color: var(--awd-text-3); }
.is-unread td { border-bottom-style: dashed; color: var(--awd-text-2); }
.is-unread .grid-result { font-weight: 400; }
.is-none td { border-bottom: 0; padding-top: 14px; }
.grid-toggle { font-size: var(--awd-panel-fs-meta); }
.grid-none { margin: 8px 0 0; font-size: var(--awd-panel-fs-meta); line-height: 1.6; color: var(--awd-text-2); overflow-wrap: anywhere; }
.grid-copy:focus-visible, .grid-toggle:focus-visible, .grid-file:focus-visible, .grid-scroll:focus-visible {
  outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text); outline-offset: 2px;
}
</style>
