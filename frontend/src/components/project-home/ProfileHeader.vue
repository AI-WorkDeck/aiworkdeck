<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view class="profile-header">
    <!-- 平时：只列已填的 -->
    <template v-if="!editing">
      <view v-if="shown.rows.length" class="profile-fields">
        <view v-for="f in shownFields" :key="f.fieldKey" class="profile-field">
          <text class="profile-field-label">{{ fieldLabel(f) }}</text>
          <text class="profile-field-value" :class="{ 'profile-field-weak': isWeak(f) }" :title="hintOf(f)">{{ displayValue(f) }}</text>
        </view>
        <view v-if="shown.members" class="profile-field profile-members">
          <text class="profile-field-label">{{ $t('projects.next.members') }}</text>
          <text class="profile-field-value">{{ $t('projects.next.membersCount', { count: shown.members }, shown.members) }}</text>
        </view>
      </view>
      <component :is="'button'" v-if="canEdit" type="button" class="profile-link profile-edit-btn" @click="enterEdit">{{ $t(shown.complete ? 'projects.next.editProfile' : 'projects.next.fillProfile') }}</component>
    </template>

    <!-- 编辑：五个字段全列出，点哪个改哪个 -->
    <template v-else>
      <view class="profile-edit-head">
        <component :is="'button'" type="button" class="profile-link profile-done-btn" @click="leaveEdit">{{ $t('projects.next.finishEditing') }}</component>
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

          <component
            :is="'button'"
            v-else
            type="button"
            class="profile-field-value is-editable"
            :class="{ 'profile-field-empty': !f.fieldValue, 'profile-field-weak': isWeak(f) }"
            :aria-label="fieldLabel(f) + ' ' + (displayValue(f) || placeholderOf(f.fieldKey))"
            @click="startEdit(f.fieldKey)"
          >{{ displayValue(f) || placeholderOf(f.fieldKey) }}</component>

          <text v-if="hintOf(f)" class="profile-field-hint">{{ hintOf(f) }}</text>
        </view>
      </view>
    </template>
  </view>
</template>

<script>
// 项目档案头。fields 是 GET /api/projects/{id}/profile 的 data.fields 原样：
// 服务端保证恒 5 条、顺序固定，本组件不补齐、不排序。标签按 fieldKey 走界面语言
// （projects.profileField.*，D4：服务端 label 只有中文，英文界面曾直接露出「客户 / 事项类型」）；
// 未知字段才退回服务端 label。
//
// 平时只列已填的字段（下一步在中间主列，不在这里）；没填的不逐行写，只给一个入口。
// 编辑走行内 input 不开弹窗，五个字段一次列全。
import { MATTER_TYPES } from '@/config/matterTypes.js'
import { matterTypeLabel as formatMatterTypeLabel } from '@/config/matterTypes.js'
import { profileFieldHint, formatProfileDate } from '@/utils/projectHomeFormat.js'
import { profileRows } from '@/components/project-home/overviewNext.js'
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
    fields: { type: Array, default: () => [] },
    canEdit: { type: Boolean, default: false },
    memberCount: { type: Number, default: 0 },
  },
  emits: ['save'],
  data() {
    return { editing: false, editingKey: '', draft: '', matterTypes: MATTER_TYPES }
  },
  computed: {
    shown() {
      return profileRows(this.fields, this.memberCount)
    },
    shownFields() {
      return this.shown.rows.map((key) => this.fields.find((f) => f.fieldKey === key))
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
      this.leaveEdit()
    },
  },
  methods: {
    fieldLabel(f) {
      const key = 'projects.profileField.' + f.fieldKey
      return this.$te(key) ? this.$t(key) : f.label
    },
    displayValue(f) {
      if (!f || !f.fieldValue) return ''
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
    /** 进入编辑状态；还有没填的就直接停在第一个空字段上 */
    enterEdit() {
      this.editing = true
      const blank = this.fields.find((f) => !f.fieldValue)
      if (blank) this.startEdit(blank.fieldKey)
    },
    leaveEdit() {
      this.cancelEdit()
      this.editing = false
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
      const value = this.draft
      const before = this.fields.find((x) => x.fieldKey === fieldKey)
      // source==='default' 的值是服务端派生的，不算"原值"：照原样再提交一次
      // 正是把它锁成 source='user' 的正常操作
      const beforeValue = (before && before.source !== 'default' && before.fieldValue) || ''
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
      this.editing = true
      this.editingKey = fieldKey
      this.draft = value
    },
  },
}
</script>

<style scoped>
.profile-header {
  padding: var(--awd-space-2) var(--awd-panel-pad-x) var(--awd-space-3);
}

.profile-fields {
  display: flex;
  flex-direction: column;
}

.profile-field {
  display: grid;
  grid-template-columns: 64px minmax(0, 1fr);
  align-items: baseline;
  gap: 0 var(--awd-space-2);
  padding: 6px 0;
  border-bottom: 1px solid var(--awd-border-subtle);
}

.profile-field:last-child {
  border-bottom: 0;
}

.profile-field-label {
  color: var(--awd-text-2);
  font-size: var(--awd-panel-fs);
  line-height: var(--awd-line-height-ui);
}

.profile-field-value {
  color: var(--awd-text);
  font-size: var(--awd-font-size-body);
  line-height: var(--awd-line-height-ui);
  overflow-wrap: anywhere;
}

/* 建档时间派生的与 AI 读出来的弱化：不能被当成有人填过的事实 */
.profile-field-value.profile-field-empty,
.profile-field-value.profile-field-weak {
  color: var(--awd-text-2);
}

.profile-field-value.is-editable,
.profile-link {
  appearance: none;
  margin: 0;
  padding: 0;
  border: 0;
  background: none;
  font-family: inherit;
  text-align: start;
  cursor: pointer;
}

.profile-field-value.is-editable:hover {
  color: var(--awd-accent-text);
}

.profile-link {
  min-height: var(--awd-control-sm);
  color: var(--awd-accent-text);
  font-size: var(--awd-font-size-body);
  line-height: var(--awd-line-height-ui);
}

.profile-fields + .profile-edit-btn {
  margin-top: var(--awd-space-1);
}

.profile-link:hover {
  text-decoration: underline;
}

.profile-link:focus-visible,
.profile-field-value.is-editable:focus-visible {
  outline: var(--awd-focus-width) solid var(--awd-accent-text);
  outline-offset: var(--awd-focus-offset);
  border-radius: var(--awd-radius-sm);
}

.profile-edit-head {
  display: flex;
  justify-content: flex-end;
}

.profile-field-input,
.profile-field-picker {
  box-sizing: border-box;
  width: 100%;
  padding: 3px 6px;
  border: 1px solid var(--awd-accent);
  border-radius: var(--awd-radius-sm);
  background: var(--awd-surface);
  color: var(--awd-text);
  font-size: var(--awd-font-size-body);
  line-height: var(--awd-line-height-ui);
}

.profile-field-hint {
  grid-column: 2;
  color: var(--awd-text-2);
  font-size: var(--awd-panel-fs-meta);
}

/* 160px 一档：标签与值上下排，不挤成一条 */
@container home-pane (max-width: 199px) {
  .profile-field { grid-template-columns: minmax(0, 1fr); }
  .profile-field-hint { grid-column: 1; }
}
</style>
