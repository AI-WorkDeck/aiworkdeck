<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view class="profile-header">
    <text class="profile-project-name">{{ projectName }}</text>

    <view v-if="showGuide" class="profile-guide">
      <text class="profile-guide-desc">{{ $t('projects.profileEmptyGuideDesc') }}</text>
      <view v-if="canEdit" class="profile-guide-btn" @tap="startEdit('client')">{{ $t('projects.startFilling') }}</view>
    </view>

    <view class="profile-fields">
      <view v-for="f in fields" :key="f.fieldKey" class="profile-field">
        <text class="profile-field-label">{{ fieldLabel(f) }}</text>

        <AwdSelect
          v-if="editingKey === f.fieldKey && f.fieldKey === 'matterType'"
          :range="matterTypeLabels"
          :value="matterTypeIndex"
          @change="onPickMatterType"
          @cancel="cancelEdit"
        >
          <view class="profile-field-picker">{{ draft ? matterTypeLabel(draft) : $t('projects.selectMatterType') }}</view>
        </AwdSelect>

        <input
          v-else-if="editingKey === f.fieldKey"
          class="profile-field-input"
          :value="draft"
          :placeholder="placeholderOf(f.fieldKey)"
          :focus="true"
          @input="draft = $event.detail.value"
          @confirm="commitEdit"
          @blur="commitEdit"
        />

        <text
          v-else
          class="profile-field-value"
          :class="{ 'profile-field-empty': !f.fieldValue, 'profile-field-weak': isWeak(f) }"
          @tap="startEdit(f.fieldKey)"
        >{{ displayValue(f) }}</text>

        <text v-if="hintOf(f)" class="profile-field-hint">{{ hintOf(f) }}</text>
      </view>
    </view>
  </view>
</template>

<script>
// 项目档案头。fields 是 GET /api/projects/{id}/profile 的 data.fields 原样：
// 服务端保证恒 5 条、顺序固定，本组件不补齐、不排序。标签按 fieldKey 走界面语言
// （projects.profileField.*，D4：服务端 label 只有中文，英文界面曾直接露出「客户 / 事项类型」）；
// 未知字段才退回服务端 label。
//
// 编辑走行内 input 不开弹窗：awd-* 弹窗/按钮样式在仓里没有集中定义（project-overview /
// ChatInterface / FileTree 各自带一份 scoped 副本），走行内就不用复制第四份。
//
// A 期不渲染「重新分析」按钮：AI 抽取链路在 Plan 2，先出按钮就是点了没反应的死按钮。
// 空态引导因此写成手填口径而不是「让 AI 读一遍项目里的文件」——
// Plan 2 上线 AI 抽取后，把空态引导改回 AI 文案，并把按钮随抽取链路一起放出来。
import { MATTER_TYPES } from '@/config/matterTypes.js'
import { matterTypeLabel as formatMatterTypeLabel } from '@/config/matterTypes.js'
import { isProfileEmpty, profileFieldHint, formatProfileDate } from '@/utils/projectHomeFormat.js'
import { t } from '@/i18n'
import AwdSelect from '@/components/AwdSelect.vue'

// 用 getter 动态取词，确保热切换语言时立即生效
const PLACEHOLDERS = {
  get client() { return t('projects.placeholderClient') },
  get matterType() { return t('projects.selectMatterType') },
  get openedAt() { return t('projects.placeholderOpenedAt') },
  get nextStep() { return t('projects.placeholderNextStep') },
  get counterparty() { return t('projects.placeholderCounterparty') },
}

export default {
  name: 'ProfileHeader',
  components: { AwdSelect },
  props: {
    projectId: { type: Number, required: true },
    projectName: { type: String, default: '' },
    fields: { type: Array, default: () => [] },
    canEdit: { type: Boolean, default: false },
  },
  emits: ['save'],
  data() {
    return { editingKey: '', draft: '', matterTypes: MATTER_TYPES }
  },
  computed: {
    showGuide() {
      return isProfileEmpty(this.fields) && !this.editingKey
    },
    // 下拉要高亮当前项；draft 不在候选里（历史自由文本、AI 猜的值）时给 -1，
    // 那就是「一个都不高亮」，比强行落在第 0 项上诚实
    matterTypeIndex() {
      return this.matterTypes.indexOf(this.draft)
    },
    matterTypeLabels() {
      return this.matterTypes.map((opt) => this.matterTypeLabel(opt))
    },
  },
  watch: {
    // 换了项目就把半截的编辑态丢掉，避免把 A 项目的输入提交到 B 项目
    projectId() {
      this.cancelEdit()
    },
  },
  mounted() {
    // 捕获阶段：要赶在 AwdSelect 自己的按键处理之前
    this.$el.addEventListener('keydown', this.blockHeldSelectKey, true)
  },
  beforeUnmount() {
    this.$el.removeEventListener('keydown', this.blockHeldSelectKey, true)
  },
  methods: {
    // 按住回车或空格时，第一下打开下拉，后面自动重复的几下会直接选中第一项并保存；
    // 只放行第一下
    blockHeldSelectKey(event) {
      if (!event.repeat || (event.key !== 'Enter' && event.key !== ' ')) return
      if (!event.target.closest('.awd-select')) return
      event.preventDefault()
      event.stopPropagation()
    },
    fieldLabel(f) {
      const key = 'projects.profileField.' + f.fieldKey
      return this.$te(key) ? this.$t(key) : f.label
    },
    displayValue(f) {
      if (!f || !f.fieldValue) return this.$t('projects.notFilled')
      if (f.fieldKey === 'matterType') return this.matterTypeLabel(f.fieldValue)
      if (f.fieldKey === 'openedAt') return formatProfileDate(f.fieldValue)
      return f.fieldValue
    },
    matterTypeLabel(val) {
      return formatMatterTypeLabel(val, (key) => (this.$t ? this.$t(key) : t(key)))
    },
    isWeak(f) {
      return f.source === 'default' || f.source === 'ai'
    },
    hintOf(f) {
      return profileFieldHint(f)
    },
    placeholderOf(fieldKey) {
      return PLACEHOLDERS[fieldKey] || ''
    },
    startEdit(fieldKey) {
      if (!this.canEdit) return
      const f = this.fields.find((x) => x.fieldKey === fieldKey)
      this.editingKey = fieldKey
      this.draft = (f && f.fieldValue) || ''
    },
    cancelEdit() {
      this.editingKey = ''
      this.draft = ''
    },
    commitEdit() {
      // confirm 与 blur 会先后各来一次，第一次已清空 editingKey，第二次直接返回
      if (!this.editingKey) return
      const fieldKey = this.editingKey
      const value = this.draft.trim()
      const before = this.fields.find((x) => x.fieldKey === fieldKey)
      // 值没变就不保存，推算出来的值（source='default'）也一样：
      // 只是点开看一眼，不能把它存成用户填写的
      const beforeValue = ((before && before.fieldValue) || '').trim()
      this.cancelEdit()
      if (value === beforeValue) return
      this.$emit('save', { fieldKey: fieldKey, value: value })
    },
    // AwdSelect 直接抛下标
    onPickMatterType(idx) {
      this.draft = this.matterTypes[Number(idx)] || ''
      this.commitEdit()
    },
    // commitEdit 是乐观退出：emit('save') 后立刻清空编辑态，界面退回显示旧值。
    // 真实请求可能失败（网络抖动、权限刚好被收回等），届时 fields 不会更新成新值，
    // 而 draft 已经清空——律师刚敲的可能是带日期的完整句子，丢了只能凭记忆重打，
    // 且不会发觉自己丢了什么。父级容器必须在保存失败的 catch 里调用它，否则用户输入会丢。
    restoreEdit(fieldKey, value) {
      this.editingKey = fieldKey
      this.draft = value
    },
  },
}
</script>

<style scoped>
.profile-header {
  background: var(--awd-surface);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-md);
  padding: var(--awd-space-3);
}

.profile-project-name {
  display: block;
  font-size: var(--awd-font-size-title);
  font-weight: 600;
  color: var(--awd-accent-text);
  line-height: 28px;
}

.profile-guide {
  margin-top: 12px;
  padding: 12px 14px;
  background: var(--awd-bg);
  border-left: 3px solid var(--awd-mint);
  border-radius: var(--awd-radius-sm);
}

.profile-guide-desc {
  display: block;
  font-size: var(--awd-font-size-body);
  line-height: 19px;
  color: var(--awd-text-2);
}

.profile-guide-btn {
  display: inline-block;
  margin-top: 10px;
  padding: 5px 14px;
  background: var(--awd-accent);
  color: var(--awd-text-on-accent);
  border-radius: var(--awd-radius-sm);
  font-size: var(--awd-font-size-body);
  cursor: pointer;
}

.profile-guide-btn:hover {
  background: var(--awd-accent-hover);
}

.profile-fields {
  display: flex;
  flex-wrap: wrap;
  gap: 12px 24px;
  margin-top: 16px;
}

.profile-field {
  flex: 1 1 200px;
  min-width: 180px;
}

.profile-field-label {
  display: block;
  font-size: 11px;
  color: var(--awd-text-3);
  line-height: 16px;
}

.profile-field-value {
  display: block;
  margin-top: 2px;
  font-size: var(--awd-font-size-body);
  line-height: var(--awd-line-height-ui);
  color: var(--awd-text);
  cursor: pointer;
  word-break: break-word;
}

.profile-field-value.profile-field-empty {
  color: var(--awd-text-3);
}

/* AI 猜的与建档时间派生的都弱化：律师不能把它们当成有人填过的事实 */
.profile-field-value.profile-field-weak {
  color: var(--awd-text-2);
}

.profile-field-input,
.profile-field-picker {
  margin-top: 2px;
  padding: 3px 6px;
  font-size: var(--awd-font-size-body);
  line-height: var(--awd-line-height-ui);
  color: var(--awd-text);
  background: var(--awd-surface);
  border: 1px solid var(--awd-accent);
  border-radius: var(--awd-radius-sm);
  box-sizing: border-box;
  width: 100%;
}

.profile-field-hint {
  display: block;
  margin-top: 2px;
  font-size: 11px;
  color: var(--awd-text-3);
}

/* 响应祖先 .project-home-pane 的实际渲染宽度（container-name: home-pane，
   定义在 project-home-pane.scss），不是靠 compact 布尔值。三档见该文件的注释。 */
@container home-pane (max-width: 359px) {
  .profile-header {
    padding: var(--awd-space-2) var(--awd-panel-pad-x);
  }

  .profile-project-name {
    font-size: var(--awd-font-size-title);
    line-height: var(--awd-line-height-ui);
  }

  .profile-guide {
    margin-top: 10px;
    padding: var(--awd-space-2) var(--awd-panel-pad-x);
  }

  .profile-fields {
    gap: 8px 0;
    margin-top: 10px;
  }

  /* 单列：min-width 是横向溢出的直接原因，必须归零 */
  .profile-field {
    flex: 1 1 100%;
    min-width: 0;
  }

  .profile-field-label {
    font-size: var(--awd-panel-fs-meta);
  }

  .profile-field-value,
  .profile-field-input,
  .profile-field-picker {
    font-size: var(--awd-font-size-body);
    line-height: var(--awd-line-height-ui);
  }
}

@container home-pane (min-width: 360px) and (max-width: 559px) {
  .profile-header {
    padding: var(--awd-space-3);
  }

  .profile-project-name {
    font-size: var(--awd-font-size-title);
    line-height: 24px;
  }

  .profile-fields {
    gap: 10px 12px;
    margin-top: 12px;
  }

  /* 两列：每格留一半 gap 的宽度 */
  .profile-field {
    flex: 1 1 calc(50% - 6px);
    min-width: 0;
  }

  .profile-field-value,
  .profile-field-input,
  .profile-field-picker {
    font-size: var(--awd-font-size-body);
    line-height: 20px;
  }
}
/* The standalone page keeps its document layout; the sidebar uses flat rows. */
.profile-header.is-sidebar {
  padding: var(--awd-panel-gap) var(--awd-panel-pad-x);
  border: 0;
  border-radius: 0;
}
.is-sidebar .profile-project-name { font-size: var(--awd-font-size-body); line-height: var(--awd-line-height-ui); color: var(--awd-panel-text); }
.is-sidebar .profile-guide { margin-top: 8px; padding: 0; border: 0; background: transparent; }
.is-sidebar .profile-guide-desc { font-size: var(--awd-panel-fs-meta); line-height: 1.5; }
.is-sidebar .profile-guide-btn { margin-top: 6px; padding: 3px 10px; }
.is-sidebar .profile-fields { display: grid; grid-template-columns: 1fr; gap: 0; margin-top: 8px; }
.is-sidebar .profile-field { display: grid; grid-template-columns: 64px minmax(0, 1fr); align-items: baseline; gap: 0 8px; min-width: 0; padding: var(--awd-space-1) 0; border-bottom: 1px solid var(--awd-border-subtle); }
.is-sidebar .profile-field:last-child { border-bottom: 0; }
.is-sidebar .profile-field-label { font-size: var(--awd-panel-fs-meta); }
.is-sidebar .profile-field-value, .is-sidebar .profile-field-input, .is-sidebar .profile-field-picker { font-size: var(--awd-font-size-body); line-height: var(--awd-line-height-ui); margin-top: 0; }
.is-sidebar .profile-field-hint { grid-column: 2; font-size: var(--awd-panel-fs-meta); }
@container home-pane (min-width: 360px) {
  .is-sidebar .profile-fields { grid-template-columns: repeat(2, minmax(0, 1fr)); column-gap: 16px; }
}
</style>
