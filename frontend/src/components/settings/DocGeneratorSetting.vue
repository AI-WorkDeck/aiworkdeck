<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  文档属性里的产品标识开关（可溯源性设计规范附录 B4）。默认开：Word / WPS /
  LibreOffice 保存文档时都会写这个标准字段，我们此前是唯一不写的那个。
  只写产品名与版本，不写作者/单位/机器名——所以它不是隐私项，是「交付前
  要不要清元数据」的开关。

  原在「个人资料与登录」（PersonalSettingsPanel），2026-11 起随隐私项一并收进设置「隐私与数据」。
  读写走原来的 getDocumentGeneratorSettings / updateDocumentGeneratorSettings，行为不变。
-->
<template>
  <SettingsSection :title="$t('account.docGeneratorGroupTitle')">
    <SettingsRow :label="$t('account.docGeneratorLabel')">
      <AwdSwitch
        :checked="docGeneratorEnabled"
        :disabled="docGeneratorBusy || disabled"
        @change="onToggleDocGenerator"
      />
    </SettingsRow>
    <text class="bind-tip">{{ $t('account.docGeneratorHint') }}</text>
    <text v-if="docGeneratorEnabled && docGeneratorApplication" class="bind-tip">
      {{ $t('account.docGeneratorCurrent', { application: docGeneratorApplication }) }}
    </text>
  </SettingsSection>
  <SettingsSection v-if="aigcLabel" :title="$t('account.aigcLabelTitle')">
    <text class="bind-tip">{{ $t('account.aigcLabelHint') }}</text>
  </SettingsSection>
  <SettingsSection v-if="visibleLabel.enabled" :title="$t('account.visibleLabelTitle')">
    <SettingsRow v-if="visibleLabel.canTurnOff" :label="$t('account.visibleLabelSwitch', { label: visibleLabel.text })">
      <AwdSwitch :checked="!visibleLabel.off" :disabled="visibleLabelBusy" @change="onToggleVisibleLabel" />
    </SettingsRow>
    <text class="bind-tip">{{ $t('account.visibleLabelHint', { label: visibleLabel.text }) }}</text>
    <text class="bind-tip">{{ $t('account.visibleLabelFilesNote', { label: visibleLabel.text }) }}</text>
  </SettingsSection>
</template>

<script>
import { getDocumentGeneratorSettings, updateDocumentGeneratorSettings, getVisibleLabel, setVisibleLabelOff } from '@/services/api.js'
import { requestNoLabel } from '@/utils/visibleLabel.js'
import { resetDocumentStampCache } from '@/utils/documentGeneratorSetting.js'
import AwdSwitch from '@/components/AwdSwitch.vue'
import SettingsSection from '@/components/settings/SettingsSection.vue'
import SettingsRow from '@/components/settings/SettingsRow.vue'
import { errorText } from '@/utils/errorToast.js'

export default {
  name: 'DocGeneratorSetting',
  components: { AwdSwitch, SettingsSection, SettingsRow },
  props: {
    /** 开关对整台服务器生效，非管理员只能看 */
    disabled: { type: Boolean, default: false },
  },
  data() {
    return {
      // 默认按「开」渲染，拉到后端值再纠正——缺省就是开，先画成关会在加载瞬间闪一下。
      docGeneratorEnabled: true,
      docGeneratorApplication: '',
      docGeneratorBusy: false,
      // AI 生成的文件带 AIGC 标识（只在国内版桌面端，由后端判断）：没有开关，只说明（dev-board#3049）
      aigcLabel: false,
      // 复制、导出回答时的「AI生成内容」（dev-board#3062）。条款没有「申请不加」这一段时只说明，不给开关
      visibleLabel: { enabled: false, canTurnOff: false, off: false, termsVersion: '', text: '' },
      visibleLabelBusy: false,
    }
  },
  mounted() {
    this.loadDocGeneratorSetting()
    this.loadVisibleLabel()
  },
  methods: {
    async loadVisibleLabel() {
      try {
        const res = await getVisibleLabel()
        this.visibleLabel = (res && res.data) || res || this.visibleLabel
      } catch (e) {
        // 读不到就不显示这一段；标识照样带
      }
    },
    async onToggleVisibleLabel(keep) {
      if (this.visibleLabelBusy) return
      this.visibleLabelBusy = true
      try {
        if (keep) await setVisibleLabelOff(false, this.visibleLabel.termsVersion)
        else await requestNoLabel(this.visibleLabel)
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('account.visibleLabelSaveFailed'), { fixed: true }), icon: 'none' })
      } finally {
        await this.loadVisibleLabel()
        this.visibleLabelBusy = false
      }
    },
    async loadDocGeneratorSetting() {
      try {
        const res = await getDocumentGeneratorSettings()
        if (res && res.code === 0) {
          this.docGeneratorEnabled = res.enabled !== false
          this.docGeneratorApplication = res.application || ''
          this.aigcLabel = res.aigcLabel === true
        }
      } catch (e) {
        // 读不到就保持默认显示，不打扰用户：这个开关不影响任何正在进行的工作
      }
    },
    async onToggleDocGenerator(next) {
      if (this.docGeneratorBusy) return
      const prev = this.docGeneratorEnabled
      this.docGeneratorBusy = true
      this.docGeneratorEnabled = next
      try {
        const res = await updateDocumentGeneratorSettings({ enabled: next })
        if (!res || res.code !== 0) throw new Error('save failed')
        this.docGeneratorEnabled = res.enabled !== false
        this.docGeneratorApplication = res.application || this.docGeneratorApplication
        // 编辑器的保存路径按会话缓存这个开关，改完必须让它重取，否则要等下次启动才生效
        resetDocumentStampCache()
      } catch (e) {
        this.docGeneratorEnabled = prev
        uni.showToast({ title: errorText(e, this.$t('account.docGeneratorSaveFailed'), { fixed: true }), icon: 'none' })
      } finally {
        this.docGeneratorBusy = false
      }
    },
  },
}
</script>

<style lang="scss" scoped>
.bind-tip {
  display: block;
  margin-top: 8px;
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
}
</style>
