<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <!-- Inline Variant (Nested) -->
  <div v-if="variant === 'inline' && !quiet" class="thinking-inline">
     <component :is="'button'" type="button" class="h-wrap" :aria-expanded="isExpanded" @click="toggle">
        <!-- Removed Emoji Icon -->
         <span class="label">
            <span v-if="status === 'thinking'">{{ $t('chat.thinkingLive', { seconds: liveSeconds }) }}</span>
            <span v-else-if="duration > 0">{{ $t('chat.thinkingProcessWithDuration', { duration: displayDuration }) }}</span>
            <span v-else>{{ $t('chat.thinkingProcess') }}</span>
         </span>
         <span class="chevron" :class="{ 'open': isExpanded }"></span>
     </component>
     <AwdFold :open="isExpanded && !!content">
       <div class="content-body">
          <MarkdownPreview :content="content" />
       </div>
     </AwdFold>
  </div>

  <!-- Standard Card Variant (Root)；quiet（事务所）时步骤里的那一种也画成它，一处一个样 -->
  <div v-else class="thinking-card" :class="{ 'is-working': status === 'thinking', 'is-done': status === 'done', 'is-opened': status === 'done' && isExpanded, 'ghost': variant === 'ghost' || quiet, 'is-quiet': quiet }">
    <button type="button" class="header" :aria-expanded="isExpanded" @click="toggle">
      <div class="left">
        <div class="status-indicator">
          <span v-if="status === 'thinking'" class="pulse-ring"></span>
          <!-- Removed Emoji Icon -->
        </div>
        <span class="title">
          <span v-if="status === 'thinking'">{{ $t('chat.thinkingLive', { seconds: liveSeconds }) }}</span>
          <span v-else-if="duration > 0">{{ $t('chat.thoughtFor', { duration: displayDuration }) }}</span>
          <span v-else>{{ $t('chat.thinkingProcess') }}</span>
        </span>
      </div>
      <div class="right">
        <span v-if="!quiet || content" class="chevron-icon" :class="{ 'expanded': isExpanded }"></span>
      </div>
    </button>

    <div v-if="longWaitKey" class="long-wait" role="status">
      <span class="long-wait-text">{{ $t(longWaitKey) }}</span>
      <button v-if="stoppable" type="button" class="long-wait-stop" @click.stop="emit('stop')">{{ $t('chat.stop') }}</button>
    </div>

    <AwdFold :open="isExpanded && !!content">
      <div ref="scroller" class="body" @scroll="onScroll">
        <div class="content">
          <MarkdownPreview :content="content" />
        </div>
      </div>
    </AwdFold>
  </div>
</template>

<script setup>
import { ref, watch, computed, onMounted, onUnmounted } from 'vue'
import MarkdownPreview from '../MarkdownPreview.vue'
import AwdFold from '../AwdFold.vue'
import { t } from '@/i18n'

const props = defineProps({
  status: { type: String, default: 'idle' }, // 'idle' | 'thinking' | 'done'
  duration: { type: Number, default: 0 },
  content: { type: String, default: '' },
  variant: { type: String, default: 'card' }, // 'card' | 'inline'
  startTime: { type: Number, default: 0 },
  // 长思考提示（dev-board#1061）：是否已收到过思考/正文增量、是否已换过一家供应商重试、
  // 是否给「停止」按钮（只有本轮仍在流式的最新气泡给，停止走 ChatInterface 现有的 abort）
  receivedDelta: { type: Boolean, default: false },
  providerRetried: { type: Boolean, default: false },
  stoppable: { type: Boolean, default: false },
  // 一行字、默认收起、点开才看，落定时不替人收；正文最高 320px，自己滚
  quiet: { type: Boolean, default: false }
})

const emit = defineEmits(['stop', 'reading-interaction'])

// 等过 60 秒才出副文案：短思考不打扰。三句话分开——
// 还没收到任何增量（只有保活）= 排在服务商队里；换过家还没字 = 已换一家重试；已在收思考 = 模型仍在推理。
const LONG_WAIT_SECONDS = 60

const isExpanded = ref(!props.quiet)
const liveSeconds = ref(0)
let timerInterval = null

// updateTime/stopTimer/startTimer 挪到 watch(...) 前面（原来在后面）：下面的
// watch 加了 immediate:true 之后，回调会在 watch() 这条语句执行的当下就同步
// 跑一次（Vue 的 immediate watcher 就是这个语义，不是排到下一轮再跑），如果
// startTimer/stopTimer 仍按原来的顺序声明在 watch 之后，immediate 回调此刻还
// 引用不到它们——会话在 <script setup> 的执行顺序里踩中 const 的暂时性死区，
// 直接抛 ReferenceError: Cannot access 'stopTimer' before initialization，
// 整个组件渲染失败（用真实 Vue 组件挂载复现过，不是理论推测）。纯挪动顺序，
// 三个函数体一字未改。
const updateTime = () => {
    if (!props.startTime) {
        liveSeconds.value = 0
        return
    }
    const diff = Math.floor((Date.now() - props.startTime) / 1000)
    liveSeconds.value = diff > 0 ? diff : 0
}

const stopTimer = () => {
    if (timerInterval) clearInterval(timerInterval)
    timerInterval = null
}

const startTimer = () => {
    stopTimer()
    // Initial calc
    updateTime()
    timerInterval = setInterval(updateTime, 1000)
}

// Auto-collapse when done
// immediate:true 是必需的，不是可选优化：RootBubble.vue 把 ghost 变体渲染在
// v-if/v-else 两个结构不同的分支里，isReady 一旦翻真就整体换分支——Vue 会卸载
// 旧的 ThinkingCard、挂载全新一个实例，而不是复用同一个组件更新 prop。挂载那
// 一刻如果 status 已经是 'done'（很常见：标题/正文往往比"思考结束"晚不了多久
// 出现），没有 immediate 这个 watcher 一次都不会跑——isExpanded 停在默认的
// true，ghost 卡永远摊开显示模型的原始思维链，而不是折成一行"Thought for Ns"。
watch(() => props.status, (newVal) => {
  if (newVal === 'done') {
    if (!props.quiet) isExpanded.value = false
    stopTimer()
  } else if (newVal === 'thinking') {
    if (!props.quiet) isExpanded.value = true
    startTimer()
  }
}, { immediate: true })

onMounted(() => {
    if (props.status === 'thinking') {
        startTimer()
    }
})

onUnmounted(() => {
    stopTimer()
    if (sizeObserver) sizeObserver.disconnect()
})

// 点开时还在想：停在最新一行跟着往下走；人往上翻就不拽，翻回底再接着跟
const scroller = ref(null)
let sizeObserver = null
let followsEnd = false
const onScroll = event => {
  const el = event.currentTarget
  followsEnd = el.scrollHeight - el.scrollTop - el.clientHeight < 8
}
watch(scroller, el => {
  if (sizeObserver) sizeObserver.disconnect()
  sizeObserver = null
  if (!el || !props.quiet || typeof ResizeObserver === 'undefined') return
  followsEnd = props.status === 'thinking'
  sizeObserver = new ResizeObserver(() => { if (followsEnd) el.scrollTop = el.scrollHeight })
  sizeObserver.observe(el.firstElementChild)
}, { flush: 'post' })

const displayDuration = computed(() => {
    // If actively thinking, show live timer
    if (props.status === 'thinking') {
        return t('chat.secondsUnit', { n: liveSeconds.value })
    }
    // Otherwise show the final recorded duration for this segment
    const dur = props.duration || 0
    if (dur <= 0) return ''
    // 10 秒以内保留一位小数，更真实；更长就取整
    return t('chat.secondsUnit', { n: dur < 10 ? dur.toFixed(1) : Math.round(dur) })
})

const toggle = () => {
  emit('reading-interaction')
  isExpanded.value = !isExpanded.value
}

const longWaitKey = computed(() => {
    if (props.variant === 'inline' || props.status !== 'thinking') return ''
    if (liveSeconds.value < LONG_WAIT_SECONDS) return ''
    if (props.receivedDelta) return 'chat.thinkingLong'
    if (props.providerRetried) return 'chat.thinkingRequeued'
    return 'chat.thinkingQueued'
})

// 供组件单测直接拨秒表（不真等 60 秒）
defineExpose({ liveSeconds, longWaitKey })
</script>

<style scoped>
.long-wait {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding: 0 12px 6px 30px;
  font-size: var(--awd-panel-fs);
  line-height: 1.5;
  color: var(--awd-text-3);
}
.long-wait-stop {
  appearance: none;
  border: 1px solid var(--awd-border);
  background: transparent;
  color: var(--awd-text-2);
  border-radius: var(--awd-radius-md);
  padding: 1px 8px;
  font-size: var(--awd-panel-fs);
  line-height: 1.6;
  cursor: pointer;
}
.long-wait-stop::after { border: 0; }
.long-wait-stop:hover { color: var(--awd-text); border-color: var(--awd-text-3); }
/* Standard Card Styles */
.thinking-card {
  margin-bottom: 12px;
  background: var(--awd-surface);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-dialog);
  overflow: hidden;
  transition: all 0.3s cubic-bezier(0.4, 0, 0.2, 1);
  background: transparent;
  border: none;
  box-shadow: none;
  margin-bottom: 0;
}

.thinking-card.ghost {
  background: transparent !important;
  border: none !important;
  box-shadow: none !important;
  margin: 0 !important; /* 完全无外边距 */
  padding: 0 !important; /* 完全无内边距 */
  height: auto; /* 高度自适应 */
  border-radius: 0 !important; /* 移除圆角 */
  overflow: visible !important; /* 防止内容被裁切 */
}

.thinking-card.is-done {
  border-color: var(--awd-border-subtle);
  box-shadow: none;
  background: var(--awd-bg);
}

.thinking-card.ghost.is-done {
   background: transparent !important;
   border: none !important;
}

.header {
  display: flex;
  justify-content: flex-start;
  gap: 8px;
  align-items: center;
  padding: 0;
  border: 0;
  font: inherit;
  text-align: left;
  margin: 0;
  cursor: pointer;
  background: var(--awd-surface);
  transition: background 0.2s;
}

.thinking-card.ghost .header {
  background: transparent !important;
  padding: 0; /* 完全无边距 */
  margin: 0;
}

.thinking-card.ghost .left {
  gap: 0; /* 移除间距 */
  padding: 0;
  margin: 0;
}

.thinking-card.ghost .status-indicator {
  display: none !important; /* 完全隐藏状态指示器 */
  width: 0 !important;
  height: 0 !important;
  margin: 0 !important;
  padding: 0 !important;
}

.thinking-card.is-done .header {
  background: transparent;
  padding: 8px 12px;
}

/* Ghost模式下即使is-done也保持无边距 */
.thinking-card.ghost.is-done .header {
  background: transparent !important;
  padding: 0 !important;
  margin: 0 !important;
}

.header:hover {
  background-color: var(--awd-bg);
}

.thinking-card.ghost .header:hover {
  background-color: transparent !important;
}

.left {
  display: flex;
  align-items: center;
  gap: 12px;
}

.status-indicator {
  position: relative;
  width: 16px;
  height: 16px;
  display: flex;
  align-items: center;
  justify-content: center;
  margin-right: -4px; /* Adjust spacing since icon is gone */
}

.pulse-ring {
  position: absolute;
  width: 100%;
  height: 100%;
  border-radius: 50%;
  border: 2px solid var(--awd-mint); /* Mint Green */
  opacity: 0;
  animation: pulse-ring 2s cubic-bezier(0.215, 0.61, 0.355, 1) infinite;
}

@keyframes pulse-ring {
  0% { transform: scale(0.8); opacity: 0.5; }
  100% { transform: scale(2); opacity: 0; }
}

.icon {
  font-size: var(--awd-font-size-reading);
  z-index: 1;
}

.title {
  font-size: var(--awd-panel-fs);
  font-weight: 500;
  color: var(--awd-text-2); /* Gray-Medium */
  font-family: ui-monospace, SFMono-Regular, SF Mono, Menlo, Consolas, Liberation Mono, monospace;
}

.thinking-card.is-done .title {
  color: var(--awd-text-2);
  font-weight: 500;
}

.chevron-icon {
  width: 6px;
  height: 6px;
  border-right: 1.5px solid currentColor;
  border-bottom: 1.5px solid currentColor;
  color: var(--awd-text-2);
  transform: rotate(-45deg);
  transition: transform 0.3s;
  display: block;
}

.chevron-icon.expanded {
  transform: rotate(45deg);
  margin-top: 0;
}

.body {
  border-top: 1px solid var(--awd-border);
  background: var(--awd-surface);
}

.content {
  padding: 8px 12px;
  font-size: var(--awd-panel-fs);
  line-height: 1.5;
  color: var(--awd-text-2); /* Gray-Dark */
}

.thinking-card.ghost .content {
    padding: 0; /* 无边距 */
    color: var(--awd-text-2); /* Lighter text for ghost */
    margin: 0;
    background: transparent !important;
    text-align: left; /* 左对齐 */
}

.thinking-card.ghost .body {
    border-top: none !important;
    background: transparent !important;
    margin: 0;
    padding: 0;
    height: auto; /* 高度自适应 */
}

/* 覆盖ghost模式下MarkdownPreview组件的样式 */
.thinking-card.ghost :deep(.markdown-preview) {
    padding: 0 !important;
    background: transparent !important;
    min-height: auto;
    height: auto;
    margin: 0;
}

.thinking-card.ghost :deep(.markdown-body) {
    text-align: left;
    margin: 0;
    padding: 0;
    font-size: var(--awd-font-size-body);
    line-height: 1.5;
    color: var(--awd-text-2);
}

.thinking-card.ghost :deep(.markdown-body p) {
    margin: 2px 0 !important; /* 极小段落边距 */
    padding: 0;
}

.thinking-card.ghost :deep(.markdown-body ul),
.thinking-card.ghost :deep(.markdown-body ol) {
    margin: 2px 0 !important;
    padding-left: 16px !important;
}

.thinking-card.ghost :deep(.markdown-body li) {
    margin: 1px 0 !important;
}

.thinking-card.ghost :deep(.markdown-body blockquote) {
    margin: 2px 0 !important;
    padding-left: 8px !important;
    color: var(--awd-text-3);
    border-left: 2px solid var(--awd-border) !important;
}

.thinking-card.ghost :deep(.markdown-body h1),
.thinking-card.ghost :deep(.markdown-body h2),
.thinking-card.ghost :deep(.markdown-body h3) {
    margin-top: 6px !important;
    margin-bottom: 2px !important;
    font-size: var(--awd-font-size-body) !important;
    color: var(--awd-text-2);
}

.thinking-card.ghost :deep(.markdown-body pre) {
    margin: 4px 0 !important;
    padding: 8px !important;
    background: var(--awd-bg);
    border: 1px solid var(--awd-border);
    border-radius: var(--awd-radius-sm);
}

.thinking-card.ghost :deep(.markdown-body table) {
    margin: 2px 0 !important;
}

.thinking-card.ghost :deep(.markdown-body th),
.thinking-card.ghost :deep(.markdown-body td) {
    padding: 4px 8px !important;
}

/* Inline Variant Styles */
.thinking-inline {
    font-size: var(--awd-panel-fs);
    color: var(--awd-text-2);
    margin: 4px 0;
    background: transparent; /* Fix white background issue */
}
.h-wrap {
    width: 100%;
    margin: 0;
    padding: 0;
    border: 0;
    background: transparent;
    color: inherit;
    font: inherit;
    text-align: start;
    display: flex;
    align-items: center;
    gap: 8px;
    cursor: pointer;
    user-select: none;
}
.h-wrap:hover {
    color: var(--awd-text-2);
}
.h-wrap .icon {
    font-size: var(--awd-panel-fs);
}
.h-wrap .icon.spin {
    animation: spin 3s linear infinite;
    display: inline-block;
}
@keyframes spin { 100% { transform: rotate(360deg); } }

.h-wrap .chevron {
    width: 5px;
    height: 5px;
    border-right: 1.5px solid currentColor;
    border-bottom: 1.5px solid currentColor;
    transform: rotate(45deg);
    transition: transform 0.2s;
    margin-left: auto;
}
.h-wrap .chevron.open {
    transform: rotate(-135deg);
}

.content-body {
    margin-top: 4px;
    margin-bottom: 4px;
    padding-left: 0;
    border-left: none;
    background: transparent;
}

/* Inline Variant: Override MarkdownPreview styles for compact display */
.thinking-inline :deep(.markdown-preview) {
    padding: 0 !important;
    background: transparent !important;
    min-height: auto;
    height: auto;
    margin: 0;
    overflow: visible;
}

.thinking-inline :deep(.markdown-body) {
    font-size: var(--awd-panel-fs);
    line-height: 1.45;
    color: var(--awd-text-2);
    margin: 0;
    padding: 0;
}

.thinking-inline :deep(.markdown-body p) {
    margin: 2px 0 !important;
    padding: 0;
}

.thinking-inline :deep(.markdown-body ul),
.thinking-inline :deep(.markdown-body ol) {
    margin: 2px 0 !important;
    padding-left: 16px !important;
}

.thinking-inline :deep(.markdown-body li) {
    margin: 1px 0 !important;
}

.thinking-inline :deep(.markdown-body blockquote) {
    margin: 2px 0 !important;
    padding-left: 8px !important;
    border-left-width: 2px !important;
    color: var(--awd-text-3);
}

.thinking-inline :deep(.markdown-body h1),
.thinking-inline :deep(.markdown-body h2),
.thinking-inline :deep(.markdown-body h3) {
    margin-top: 4px !important;
    margin-bottom: 2px !important;
    font-size: var(--awd-panel-fs) !important;
    font-weight: 600;
}

.thinking-inline :deep(.markdown-body pre) {
    margin: 2px 0 !important;
    padding: 6px !important;
    font-size: var(--awd-panel-fs-meta);
    background: var(--awd-bg);
    border: 1px solid var(--awd-border);
}

.thinking-inline :deep(.markdown-body table) {
    margin: 1px 0 !important;
}

.thinking-inline :deep(.markdown-body th),
.thinking-inline :deep(.markdown-body td) {
    padding: 2px 6px !important;
    font-size: var(--awd-panel-fs-meta);
}

.header::after, .h-wrap::after { border: 0; }
.header:focus-visible, .h-wrap:focus-visible { outline: 2px solid var(--awd-accent); outline-offset: 4px; }
.thinking-card.is-working .title { animation: thinking-breathe 1.8s ease-in-out infinite; }
@keyframes thinking-breathe { 50% { opacity: .5; } }
@media (prefers-reduced-motion: reduce) { .thinking-card.is-working .title { animation: none; } }
.thinking-card.ghost .body { margin-top: 8px; padding-left: 14px; border-left: 1px solid var(--awd-border); }
.thinking-card.ghost :deep(.markdown-body) { font-size: var(--awd-panel-fs); line-height: 1.65; }

.thinking-card.is-quiet { transition: none; }
.thinking-card.is-quiet .header { max-width: 100%; gap: 6px; border-radius: var(--awd-radius-sm); color: var(--awd-text-2); text-align: start; line-height: 1.6; }
.thinking-card.is-quiet .header:hover { color: var(--awd-text); }
.thinking-card.is-quiet .title { min-width: 0; color: inherit; font-family: inherit; font-weight: 400; transition: color var(--awd-motion-fast) ease; }
.thinking-card.is-quiet .chevron-icon { width: 5px; height: 5px; color: inherit; transition: transform .18s ease-out; }
[dir='rtl'] .thinking-card.is-quiet .chevron-icon:not(.expanded) { transform: rotate(135deg); }
.thinking-card.is-quiet .long-wait { padding: 2px 0 4px; }
.thinking-card.is-quiet .body { max-height: 320px; margin: 4px 0; padding: 0; padding-inline-start: 14px; overflow-y: auto; border-left: 0; border-inline-start: 1px solid var(--awd-border); }
.thinking-card.is-quiet .content, .thinking-card.is-quiet :deep(.markdown-body) { text-align: start; }
@media (prefers-reduced-motion: reduce) { .thinking-card.is-quiet :is(.title, .chevron-icon) { transition: none; } }
</style>
