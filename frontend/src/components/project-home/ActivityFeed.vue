<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view v-if="rows.length" class="activity-feed">
    <text class="activity-heading" role="heading" aria-level="2">{{ $t('projects.activitySectionTitle') }}</text>
    <view v-for="row in rows" :key="row.key" class="activity-row">
      <view class="activity-dot" :class="row.dotClass"></view>
      <component
        :is="row.conversationId ? 'button' : 'div'"
        :type="row.conversationId ? 'button' : null"
        class="activity-body"
        :class="{ 'is-link': row.conversationId }"
        @click="row.conversationId && $emit('open-conversation', row.conversationId)"
      >
        <span class="activity-title">{{ row.title }}</span>
        <span class="activity-time">{{ row.time }}</span>
      </component>
    </view>
    <component :is="'button'" v-if="merged.more" type="button" class="activity-more" @click="$emit('view-all')">{{ $t('projects.next.viewAll') }}</component>
  </view>
</template>

<script>
// 概览左栏的「动态」：版本时间线、后台 AI 任务、已完成的任务，按时间倒序合成一条，最多 5 行。
// 一条都没有（含客户身份、没开版本记录）整组不渲染，不放引导。
//
// 不标注 AI/人：版本作者名里的 "AI WorkDeck" 有两个语义相反的来源，拿它区分只会误导。
//
// 标题原样渲染，能容纳时间线的 6 种文案形状（含带空格的「8 月 8 日下午的工作」）。
import { versionTitle, formatActivityTime, runStatusLabel, runStatusDotClass } from '@/utils/projectHomeFormat.js'
import { mergeActivity } from '@/components/project-home/overviewNext.js'

export default {
  name: 'ActivityFeed',
  props: {
    versions: { type: Array, default: () => [] },
    backgroundRuns: { type: Array, default: () => [] },
    // 项目任务（taskStore 的缓存原样传入），只有已完成的会出现
    tasks: { type: Array, default: () => [] },
    // 概览页已加载的 AI 对话：后台任务按 conversationId 对上标题，可点开（巡检 1203-0510）。
    // 对不上的（诉讼可视化等专属会话不进普通历史）保持原样、不可点，不能交给普通 AI 面板接管。
    conversations: { type: Array, default: () => [] },
  },
  emits: ['open-conversation', 'view-all'],
  computed: {
    merged() {
      return mergeActivity({ versions: this.versions, runs: this.backgroundRuns, tasks: this.tasks })
    },
    rows() {
      const titles = new Map((this.conversations || []).map((c) => [String(c.conversationId), c.title]))
      const runRow = (r) => {
        if (r.kind === 'assignment') {
          const status = runStatusLabel(r.status)
          const name = typeof r.title === 'string' ? r.title.trim() : ''
          const title = name
            ? (status
              ? this.$t('projects.assignmentTaskStatusTitle', { status, title: name })
              : this.$t('projects.assignmentTaskDoneTitle', { title: name }))
            : (status
              ? this.$t('projects.assignmentTaskStatus', { status })
              : this.$t('projects.assignmentTaskDone'))
          return {
            key: 'run-' + r.conversationId,
            title,
            time: formatActivityTime(r.updatedAt),
            dotClass: runStatusDotClass(r.status),
            conversationId: null,
          }
        }
        const label = this.$t('projects.aiTaskLabel', { status: runStatusLabel(r.status) || this.$t('projects.runFinished') })
        const convName = titles.get(String(r.conversationId))
        const fallbackName = typeof r.title === 'string' ? r.title.trim() : ''
        const name = convName || fallbackName
        return {
          key: 'run-' + r.conversationId,
          title: name ? label + ' · ' + name : label,
          time: formatActivityTime(r.updatedAt),
          dotClass: runStatusDotClass(r.status),
          conversationId: convName ? r.conversationId : null,
        }
      }
      return this.merged.rows.map(({ kind, item }) => {
        if (kind === 'run') return runRow(item)
        const done = kind === 'done'
        return {
          key: done ? 'done-' + item.id : 'ver-' + item.sha,
          title: done ? this.$t('projects.next.completedActivity', { title: item.title || '' }) : versionTitle(item),
          time: formatActivityTime(done ? item.updatedAt : item.when),
          dotClass: '',
          conversationId: null,
        }
      })
    },
  },
}
</script>

<style scoped>
.activity-feed {
  padding: var(--awd-space-2) var(--awd-panel-pad-x) var(--awd-space-3);
}

/* 上面有案件信息才需要分隔线 */
* + .activity-feed {
  border-top: 1px solid var(--awd-border-subtle);
}

.activity-heading {
  display: block;
  color: var(--awd-text);
  font-size: var(--awd-font-size-body);
  font-weight: 600;
  line-height: var(--awd-control-sm);
}

.activity-row {
  display: flex;
  align-items: flex-start;
  gap: var(--awd-space-2);
  padding: 6px 0;
}

.activity-row + .activity-row {
  border-top: 1px solid var(--awd-border-subtle);
}

.activity-dot {
  flex: none;
  width: 6px;
  height: 6px;
  margin-top: 7px;
  border-radius: 50%;
  background: var(--awd-border-strong);
}

.activity-dot.dot-running {
  background: var(--awd-mint);
}

.activity-dot.dot-attention {
  background: var(--awd-warning);
}

.activity-dot.dot-error {
  background: var(--awd-danger);
}

.activity-body {
  flex: 1;
  min-width: 0;
}

.activity-body.is-link,
.activity-more {
  appearance: none;
  margin: 0;
  padding: 0;
  border: 0;
  background: none;
  font-family: inherit;
  text-align: start;
  cursor: pointer;
}

/* 标题一律不压缩空白：未命名工作的默认名带空格，压掉就成错别字 */
.activity-title {
  display: block;
  color: var(--awd-text);
  font-size: var(--awd-font-size-body);
  line-height: var(--awd-line-height-ui);
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.activity-body.is-link:hover .activity-title {
  color: var(--awd-accent-text);
}

.activity-time {
  display: block;
  color: var(--awd-text-2);
  font-size: var(--awd-panel-fs);
  line-height: var(--awd-line-height-ui);
}

.activity-more {
  min-height: var(--awd-control-sm);
  color: var(--awd-accent-text);
  font-size: var(--awd-font-size-body);
}

.activity-more:hover {
  text-decoration: underline;
}

.activity-body.is-link:focus-visible,
.activity-more:focus-visible {
  outline: var(--awd-focus-width) solid var(--awd-accent-text);
  outline-offset: var(--awd-focus-offset);
  border-radius: var(--awd-radius-sm);
}
</style>
