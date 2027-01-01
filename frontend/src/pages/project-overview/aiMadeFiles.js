// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// AI 直接新建的 Word / PPT / Excel 默认带可见标识（dev-board#3062）：一轮做完后问一次要不要带；
// 用户选了「不加」，再问要不要把刚才那批文件里的也去掉。`this` 是工作台页面。
import { askAfterFiles, offerLabelRemoval, takeRemovalDue, VISIBLE_LABEL_OFF_EVENT } from '@/utils/visibleLabel.js'

export default {
  watch: {
    // 上次没人在电脑前、没问成的，打开项目时补问
    'project.id'(id) { if (id) this.followUpAiFiles() },
  },
  mounted() {
    this._onVisibleLabelOff = () => this.followUpAiFiles()
    uni.$on(VISIBLE_LABEL_OFF_EVENT, this._onVisibleLabelOff)
  },
  beforeUnmount() {
    uni.$off(VISIBLE_LABEL_OFF_EVENT, this._onVisibleLabelOff)
    this._labelPageGone = true
  },
  methods: {
    aiAtWork() { return (this.openChats?.() || [this.$refs.chatInterface]).some(chat => !!chat?.menuState?.().aiRunning) },

    /** 对话面板报告状态变化；只认「在跑 → 停了」。 */
    noteAiFilesDone() {
      const running = this.aiAtWork()
      const ended = this._aiWasAtWork && !running
      this._aiWasAtWork = running
      if (ended) this.followUpAiFiles()
    },

    /** AI 在干活时什么都不问，等它停下 */
    async followUpAiFiles() {
      const id = this.project && this.project.id
      if (!id || this.isClientView || this.aiAtWork() || !this.isActiveOverviewInstance()) return
      if (takeRemovalDue()) await this.offerAiLabelRemoval(id)
      else await askAfterFiles(id, () => !this._labelPageGone && this.isActiveOverviewInstance() && !this.aiAtWork()
        && !!this.project && this.project.id === id)
    },

    async offerAiLabelRemoval(id) {
      const isOpen = fileId => [...this.leftFiles, ...this.rightFiles].some(f => String(f.id) === String(fileId))
      await offerLabelRemoval(id, {
        save: async fileId => {
          for (const inst of Object.values(this._libreRefs || {})) {
            if (!inst || !inst.file || inst.resting || String(inst.file.id) !== String(fileId)) continue // 收起的那份早已存好
            try {
              if (!inst.ready || inst.docLoadFailed || await inst.flushSave({ timeoutMs: 10000 }) === false || inst.dirty || inst.saving) return false
            } catch (e) { return false }
          }
          return true
        },
        // 不强刷：刚好又在打字时留住用户的内容，那份文件由它自己提示
        reload: fileId => isOpen(fileId) && this.handleEditorReloadFile({ fileId }, { silentSuccessToast: true }),
      })
    },
  },
}
