// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Runs the first tasks of the Welcome tab (components/welcome/firstTasks.js) in the user's scratch
// workspace, with the same chat, editor and text recognition as any other work. When the result is
// there, one line offers the same thing with the user's own file. `this` is the workbench page.
import { createSampleFile } from '@/services/api.js'
import { requireAccount } from '@/utils/requireAccount.js'
import { errorText } from '@/utils/errorToast.js'
import { uniStorage } from '@/utils/uniStorage.js'
import { closeFirstTasks, noteFirstTaskTried } from '@/components/welcome/firstTasks.js'

const ACCEPT = { contract: '.docx,.doc,.pdf', scan: '.pdf,.jpg,.jpeg,.png' }

export default {
  data() {
    return {
      firstTaskBusy: false,
      /** { kind, sawRun, done } while a sample is on screen; null = none */
      firstTask: null,
    }
  },
  methods: {
    async startFirstTask(kind) {
      if (this.firstTaskBusy) return
      this.firstTaskBusy = true
      try {
        if (!(await requireAccount({ reason: 'ai' }))) return
        const file = await this.openFirstTaskChat(kind !== 'law', async () => {
          if (kind === 'law') return null
          const res = await createSampleFile(this.projectId, kind)
          return (res && res.data) || res
        })
        if (file === false) return
        this.firstTask = { kind, sawRun: false, done: false }
        noteFirstTaskTried(uniStorage, kind)
        await this.runFirstTask(kind, file, kind === 'contract' ? 'welcome.firstContractPrompt' : 'welcome.firstLawPrompt')
      } catch (error) {
        this.firstTask = null
        uni.showToast({ title: errorText(error, this.$t('welcome.firstFailed')), icon: 'none' })
      } finally {
        this.firstTaskBusy = false
      }
    },

    /** Chat view on the scratch workspace with an empty conversation. false = could not open. */
    async openFirstTaskChat(openCanvas, makeFile) {
      if (!(await this.switchViewMode('chat', { openCanvas }))) return false
      await this.$nextTick()
      for (let i = 0; i < 50 && !this.$refs.chatInterface?.sendQuickPrompt; i++) {
        await new Promise(resolve => setTimeout(resolve, 100))
      }
      this.restoredLastConversation = true
      this.handleChatSidebarNewChat()
      const file = await makeFile()
      if (file) {
        await this.loadChatWorkspaceFiles()
        if (this.$refs.fileTree?.loadFiles) await this.$refs.fileTree.loadFiles()
      }
      return file
    },

    async runFirstTask(kind, file, promptKey) {
      if (kind === 'scan') {
        const before = this.chatWorkspaceFiles.length
        await this.onExplorerOcr({ action: 'layoutDocx', items: [file] })
        await this.loadChatWorkspaceFiles()
        // Declined or failed: nothing was made, and the recognition dialog has said why
        if (this.firstTask && this.chatWorkspaceFiles.length > before) this.firstTask.done = true
        return
      }
      const chat = this.$refs.chatInterface
      if (file) {
        this.openFile(file)
        chat?.fillComposer?.(this.$t(promptKey)) // shows what is about to happen while the editor starts
        await this.editorReadyFor(file)
        if (chat?.menuState?.().aiRunning) return // already sent by hand
      }
      // The user may have moved on while the editor was starting
      if (this.firstTask?.kind !== kind || (file && !this.fileStillOpen(file))) { this.firstTask = null; return }
      chat?.sendQuickPrompt?.(this.$t(promptKey))
    },

    fileStillOpen(file) {
      return [...this.leftFiles, ...this.rightFiles].some(tab => String(tab.id) === String(file.id))
    },

    /** The first start of the editor takes a while; asked too early, the AI finds no document to read. */
    async editorReadyFor(file) {
      if (!this.libreOfficePreferred) return
      const ready = () => Object.keys(this.getLibreExecutorMap()).some(key => key.endsWith(`:${file.id}`))
      for (let i = 0; i < 360 && !ready() && this.fileStillOpen(file); i++) {
        await new Promise(resolve => setTimeout(resolve, 250))
      }
    },

    /** The chat panel reports start and stop; the next step appears after an answer, not after an error. */
    async noteFirstTaskProgress() {
      const state = () => this.$refs.chatInterface?.menuState?.() || {}
      const task = this.firstTask
      if (!task || task.done || task.kind === 'scan') return
      if (state().aiRunning) { task.sawRun = true; return }
      if (!task.sawRun) return
      await this.$nextTick()
      if (state().lastAnswerOk) task.done = true
    },

    /** 「换成你自己的文件」 / 「问你自己的问题」 */
    startOwnTask() {
      const { kind } = this.firstTask || {}
      if (!kind) return
      if (kind === 'law') {
        this.endFirstTask()
        this.handleChatSidebarNewChat()
        this.$nextTick(() => this.$refs.chatInterface?.focusComposer?.())
        return
      }
      const picker = document.createElement('input')
      picker.type = 'file'
      picker.accept = ACCEPT[kind]
      picker.onchange = () => { if (picker.files?.length) this.runOwnTask(kind, picker.files[0]) }
      picker.click()
    },

    async runOwnTask(kind, localFile) {
      this.endFirstTask()
      this.handleChatSidebarNewChat()
      await this.$nextTick()
      const before = new Set(this.chatWorkspaceFiles.map(f => String(f.id)))
      await this.$refs.chatInterface?.uploadLocalFilesAndAddContext?.([localFile])
      await this.loadChatWorkspaceFiles()
      const added = this.chatWorkspaceFiles.find(f => !before.has(String(f.id)) && !f.isFolder)
      if (!added) return // the import list in the chat panel already says why
      // Browser uploads are stored with a kind ("word"), which the tabs cannot open; the name decides
      const file = { ...added, fileType: String(added.name).split('.').pop().toLowerCase() }
      if (kind === 'scan') return this.onExplorerOcr({ action: 'layoutDocx', items: [file] })
      this.openFile(file)
      // The side the user acts for is theirs to say, so this one waits in the box
      this.$refs.chatInterface?.fillComposer?.(this.$t('welcome.firstOwnPrompt'))
      this.$refs.chatInterface?.focusComposer?.()
    },

    endFirstTask() {
      this.firstTask = null
      closeFirstTasks(uniStorage)
    },
  },
}
