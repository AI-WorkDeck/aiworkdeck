<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 助理「负责的案件」（dev-board#2588）：全部，或勾选几个。改了就存。「全部」开着时只列出名字，不能勾。 -->
<template>
  <div class="amt">
    <div class="amt-column">
      <AwdLoadingBlock v-if="!matters && !error" :rows="4" />
      <AwdInlineError v-else-if="!matters" :error="error" @action="load" />
      <template v-else>
        <div class="amt-all">
          <span>{{ $t('assistants.matters.all') }}</span>
          <AwdSwitch :checked="coversAll" :aria-label="$t('assistants.matters.all')" @change="setAll" />
        </div>
        <!-- 交办因此转走了：就写在这一行，不弹提示（会盖住头部那个案件数） -->
        <p class="amt-scope" role="status">{{ moved || $t('assistants.matters.scope') }}</p>
        <AwdEmptyState v-if="!matters.length" :title="$t('assistants.matters.empty')" />
        <ul v-else class="amt-list">
          <li v-for="matter in shown" :key="matter.projectId">
            <div v-if="coversAll" class="amt-row"><span dir="auto">{{ matter.name }}</span></div>
            <component :is="'label'" v-else class="amt-row is-choice">
              <component :is="'input'" type="checkbox" class="amt-check" :checked="matter.covered" @change="toggle(matter, $event.target.checked)" />
              <span dir="auto">{{ matter.name }}</span>
            </component>
          </li>
          <li v-if="shown.length < matters.length" class="amt-row amt-more">{{ $t('assistants.matters.more', { count: matters.length }) }}</li>
        </ul>
      </template>
    </div>
  </div>
</template>

<script>
import AwdEmptyState from '@/components/AwdEmptyState.vue'
import AwdLoadingBlock from '@/components/AwdLoadingBlock.vue'
import AwdInlineError from '@/components/AwdInlineError.vue'
import AwdSwitch from '@/components/AwdSwitch.vue'
import { getAssistantMatters, updateAssistantMatters } from '@/services/assistants.js'
import { defaultAssistantName } from '@/utils/assistantNames.js'
import { errorText } from '@/utils/errorToast.js'

// 「全部」开着时最多列这么多个名字
const MAX_SHOWN = 12

export default {
  name: 'AssistantMatters',
  components: { AwdEmptyState, AwdLoadingBlock, AwdInlineError, AwdSwitch },
  inject: { host: { from: 'assistantHost' } },
  props: { assistantId: { type: [String, Number], required: true } },
  data: () => ({ coversAll: false, matters: null, error: null, moved: '' }),
  computed: { shown() { return this.coversAll ? this.matters.slice(0, MAX_SHOWN) : this.matters } },
  mounted() { this.load() },
  methods: {
    apply(scope) {
      this.coversAll = !!scope.coversAll
      this.matters = (scope.matters || []).map(matter => ({ ...matter }))
      this._confirmed = { coversAll: this.coversAll, matters: this.matters.map(matter => ({ ...matter })) }
    },
    async load() {
      this.error = null
      try { this.apply(await getAssistantMatters(this.assistantId) || {}) } catch (error) { this.error = error }
    },
    // 从「全部」收窄时先保留现在负责的，不会一下子全没了
    setAll(on) { this.coversAll = on; this.save() },
    toggle(matter, on) { matter.covered = on; this.save() },
    async save() {
      // 一次只存一份；连着点几下，存完接着存最后的样子
      if (this._saving) { this._again = true; return }
      this._saving = true
      try {
        const projectIds = this.matters.filter(matter => matter.covered).map(matter => matter.projectId)
        const coversAll = this.coversAll
        this.moved = ''
        const scope = await updateAssistantMatters(this.assistantId, { coversAll, projectIds })
        // 不再负责的案件里的交办跟着案件走了：说一声去了哪
        if (scope && scope.movedAssignments > 0) {
          const names = (scope.movedTo || []).map(name => scope.movedToDefault ? defaultAssistantName(name, key => this.$t(key)) : name)
          this.moved = this.$t('assistants.matters.moved', { count: scope.movedAssignments, name: names.join(', ') }, scope.movedAssignments)
          uni.$emit('awd:assignments-changed')
        }
        if (!this._again) {
          if (scope && Array.isArray(scope.matters)) this.apply(scope)
          this.host.patch({ id: this.assistantId, coversAll, matterCount: coversAll ? this.matters.length : projectIds.length })
        }
      } catch (error) {
        this._again = false
        this.apply(this._confirmed)
        uni.showToast({ title: errorText(error, this.$t('assistants.saveFailed')), icon: 'none' })
      }
      this._saving = false
      if (this._again) { this._again = false; this.save() }
    },
  },
}
</script>

<style scoped>
.amt { overflow-y: auto; }
.amt-column { padding: 20px var(--ast-gutter) 24px; }
.amt-all { display: flex; align-items: center; justify-content: space-between; gap: 12px; font-weight: 600; }
.amt-scope { margin: 2px 0 14px; font-size: 12px; line-height: 1.6; color: var(--awd-text-2); }
.amt-list { list-style: none; margin: 0; padding: 0; }
.amt-row { display: flex; align-items: center; gap: 10px; min-height: 36px; padding: 4px 0; box-sizing: border-box; border-bottom: 1px solid var(--awd-border-subtle); line-height: 1.5; }
.amt-row.is-choice { cursor: pointer; }
.amt-more { color: var(--awd-text-2); }
/* uni 会把样式里的 input 标签选择器改写成 uni-input，原生控件一律用类名 */
.amt-check { flex: none; margin: 0; accent-color: var(--awd-accent); animation: amt-check-in var(--awd-motion-base) ease-out; }
@keyframes amt-check-in { from { opacity: 0; } to { opacity: 1; } }
@media (prefers-reduced-motion: reduce) { .amt-check { animation: none; } }
.amt-row span { min-width: 0; overflow-wrap: anywhere; }
</style>
