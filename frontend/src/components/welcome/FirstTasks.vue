<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 欢迎页「先试一件事」：点一下就用备好的示例文件跑出一个真实结果。何时出现见 firstTasks.js -->
<template>
  <view class="first-tasks">
    <view class="first-tasks-head">
      <text class="first-tasks-title" role="heading" aria-level="2">{{ $t('welcome.firstTitle') }}</text>
      <component :is="'button'" type="button" class="first-tasks-close" :title="$t('welcome.firstClose')" :aria-label="$t('welcome.firstClose')" @click="$emit('close')">
        <svg viewBox="0 0 24 24" fill="none" aria-hidden="true"><path d="M6 6l12 12M18 6L6 18" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" /></svg>
      </component>
    </view>
    <component :is="'button'" v-for="task in tasks" :key="task.kind" type="button" class="first-task" :data-first-task="task.kind" :disabled="!!busy" @click="$emit('start', task.kind)">
      <svg class="first-task-icon" viewBox="0 0 24 24" fill="none" aria-hidden="true"><path v-for="d in task.icon" :key="d" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" /></svg>
      <span class="first-task-text">{{ $t(task.label) }}</span>
      <svg class="first-task-go" viewBox="0 0 24 24" fill="none" aria-hidden="true"><path d="M9 6l6 6-6 6" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" /></svg>
    </component>
    <text class="first-tasks-note">{{ $t('welcome.firstNote') }}</text>
  </view>
</template>

<script>
import { ICONS } from '@/config/icons.js'
import { FIRST_TASK_LABEL } from './firstTasks.js'

export default {
  name: 'FirstTasks',
  props: { busy: { type: Boolean, default: false } },
  emits: ['start', 'close'],
  computed: {
    tasks() {
      return [
        { kind: 'contract', label: FIRST_TASK_LABEL.contract, icon: ICONS.docText },
        { kind: 'law', label: FIRST_TASK_LABEL.law, icon: ICONS.search },
        { kind: 'scan', label: FIRST_TASK_LABEL.scan, icon: ICONS.filePlus },
      ]
    },
  },
}
</script>

<style scoped>
.first-tasks { display: flex; flex-direction: column; margin-bottom: 32px; }
.first-tasks-head { display: flex; align-items: center; justify-content: space-between; margin-bottom: 6px; }
.first-tasks-title { font-size: var(--awd-font-size-reading); font-weight: 600; color: var(--awd-text); }
.first-tasks-close, .first-task { margin: 0; border: 0; background: none; font: inherit; color: inherit; cursor: pointer; }
.first-tasks-close { display: flex; padding: 5px; border-radius: var(--awd-radius-sm); color: var(--awd-text-3); }
.first-tasks-close svg { width: 14px; height: 14px; }
.first-tasks-close:hover { background: var(--awd-surface-2); color: var(--awd-text); }
.first-task {
  display: flex; align-items: center; gap: 12px; width: 100%; padding: 13px 8px;
  border-bottom: 1px solid var(--awd-border-subtle); text-align: start; color: var(--awd-text);
  font-size: var(--awd-font-size-reading); transition: background-color 120ms ease;
}
.first-task:hover:not(:disabled) { background: var(--awd-surface-2); }
.first-task:disabled { opacity: 0.55; cursor: default; }
.first-task:focus-visible, .first-tasks-close:focus-visible { outline: 2px solid var(--awd-accent); outline-offset: -2px; }
.first-task-icon { width: 18px; height: 18px; flex: none; color: var(--awd-accent-text); }
.first-task-text { flex: 1; min-width: 0; }
.first-task-go { width: 15px; height: 15px; flex: none; color: var(--awd-text-3); }
[dir='rtl'] .first-task-go { transform: scaleX(-1); }
.first-tasks-note { margin-top: 10px; font-size: var(--awd-panel-fs); color: var(--awd-text-3); }
</style>
