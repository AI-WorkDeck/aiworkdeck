// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Runs the first tasks of the Welcome tab (components/welcome/firstTasks.js) in the user's scratch
// workspace, with the same chat, editor and text recognition as any other work. When the result is
// there, one line offers the same thing with the user's own file. `this` is the workbench page.
import { createSampleFile, getAiConfig } from '@/services/api.js'
import { requireAccount } from '@/utils/requireAccount.js'
import { requiresAiAccount } from '@/utils/requireAccountCore.js'
import { errorText } from '@/utils/errorToast.js'
import { uniStorage } from '@/utils/uniStorage.js'
import { closeFirstTasks, FIRST_TASK_LABEL, firstTasksLeft, noteFirstTaskTried } from '@/components/welcome/firstTasks.js'

// The own contract is changed with tracked changes, which only the document editor can make: no PDF
const ACCEPT = { contract: '.docx,.doc', scan: '.pdf,.jpg,.jpeg,.png' }
/** kind → { projectId, id, name } of the sample file made last, for a retry in this window */
const madeSamples = new Map()
const pause = ms => new Promise(resolve => setTimeout(resolve, ms))

export default {
  data() {
    return {
      firstTaskBusy: false,
      /**
       * The sample on screen; null = none. fileId: the contract; sawRun: the AI has started, on `question` in `conversation`;
       * done: there is a result; failed: it ended without one; left: the samples still to try.
       */
      firstTask: null,
    }
  },
  computed: {
    /** Samples never go into a project or the loose files of the user, only into the scratch workspace */
    firstTasksHere() { return !this.hasProject || this.isScratchWorkspace },
    firstTaskLabels: () => FIRST_TASK_LABEL,
  },
  watch: {
    /** Another file in front: the unsent sample request would go to that one. Words of the user's own stay. */
    'currentActiveTab.id'(now, before) {
      const task = this.firstTask
      if (task?.kind !== 'contract' || task.sawRun || String(before) !== task.fileId || this.sampleInFront(task)) return
      const chat = this.$refs.chatInterface
      if (chat?.composerText?.() === this.$t('welcome.firstContractPrompt')) chat.clearComposer()
      if (!task.failed) this.firstTask = null
    },
    /** The user went to another conversation while the sample was being answered */
    currentConversationId(now) {
      if (this.firstTask?.sawRun && now !== this.firstTask.conversation) this.dropFirstTask()
    },
  },
  beforeUnmount() { this.firstTask = null }, // ends a wait for the editor
  methods: {
    async startFirstTask(kind, typed = '') {
      if (this.firstTaskBusy || !this.firstTasksHere) return
      if (this.$refs.chatInterface?.menuState?.().aiRunning) {
        uni.showToast({ title: this.$t('chat.busyToast'), icon: 'none' })
        return
      }
      this.firstTaskBusy = true
      let task = null
      try {
        if (!(await this.firstTaskSignedIn(kind))) return
        if (!(await this.openFirstTaskChat(kind !== 'law', typed))) return
        this.firstTask = { kind, fileId: null, conversation: null, question: null, sawRun: false, done: false, failed: false, left: [] }
        task = this.firstTask
        let file = null
        if (kind !== 'law') {
          await this.loadChatWorkspaceFiles()
          const projectId = String(this.projectId)
          const make = async (reuse) => {
            const res = await createSampleFile(projectId, kind, reuse)
            await this.loadChatWorkspaceFiles()
            if (this.$refs.fileTree?.loadFiles) await this.$refs.fileTree.loadFiles()
            return (res && res.data) || res
          }
          const last = this.sampleToReuse(kind)
          file = await make(last)
          // Renamed, opened or moved on from while the request was on its way: it is the user's now
          if (last && String(file.id) === last.id && !this.sampleToReuse(kind)) file = await make(null)
          task.fileId = String(file.id)
          madeSamples.set(kind, { projectId, id: task.fileId, name: file.name })
        }
        if (this.firstTask !== task) return
        if (kind === 'scan') await this.runScanSample(task, file)
        else if (kind === 'contract') await this.runContractSample(task, file)
        else await this.sendFirstTask(task, this.$t('welcome.firstLawPrompt'))
      } catch (error) {
        if (task) this.settleFirstTask(task, false)
        uni.showToast({ title: errorText(error, this.$t('welcome.firstFailed')), icon: 'none' })
      } finally {
        this.firstTaskBusy = false
      }
    },

    /**
     * The user's own AI or a local model needs no official account, as in the chat box. The law sources and
     * text recognition are services of the official account whichever AI answers, so those two still ask first.
     */
    async firstTaskSignedIn(kind) {
      let ownAi = false
      try { ownAi = !requiresAiAccount((await getAiConfig())?.activeProvider) } catch (e) { /* not known: ask as before */ }
      if (ownAi && kind === 'contract') return true
      return requireAccount({ reason: ownAi ? 'gateway' : 'ai' })
    },

    /** Chat view on the scratch workspace with an empty conversation. false = could not open. */
    async openFirstTaskChat(openCanvas, typed) {
      if (!(await this.switchViewMode('chat', { openCanvas }))) return false
      if (!this.isScratchWorkspace) return false
      await this.$nextTick()
      for (let i = 0; i < 50 && !this.$refs.chatInterface?.sendQuickPrompt; i++) await pause(100)
      this.restoredLastConversation = true
      await this.keepTypedText(() => this.handleChatSidebarNewChat())
      // What was typed on the Welcome tab moves to the chat box, next to anything already there
      const chat = this.$refs.chatInterface
      // An unsent sample request from an earlier try is not the user's text
      if (chat?.composerText?.() === this.$t('welcome.firstContractPrompt')) chat.fillComposer('')
      if (typed.trim()) chat?.fillComposer?.([chat.typedText(), typed.trim()].filter(Boolean).join('\n'))
      return true
    },

    async runScanSample(task, file) {
      const { projectId } = this
      const before = new Set(this.chatWorkspaceFiles.map(f => String(f.id)))
      await this.onExplorerOcr({ action: 'layoutDocx', items: [file] })
      if (String(this.projectId) !== String(projectId)) return this.settleFirstTask(task, false)
      await this.loadChatWorkspaceFiles()
      // Cancelled or failed: the sample stays. A file is never deleted here, it may hold the user's work by now
      this.settleFirstTask(task, this.chatWorkspaceFiles.some(f => !before.has(String(f.id))))
    },

    /** Only the file this sample made itself, by its number. Any doubt means a new one: a spare copy is harmless. */
    sampleToReuse(kind) {
      const made = madeSamples.get(kind)
      if (!made || made.projectId !== String(this.projectId)) return null
      if (this.chatWorkspaceFiles.find(f => String(f.id) === made.id)?.name !== made.name) return null
      // Open, or still held by an editor: there may be changes that are not saved yet
      const open = [...this.leftFiles, ...this.rightFiles].some(tab => String(tab.id) === made.id)
        || Object.keys(this.getLibreExecutorMap()).some(k => k.endsWith(`:${made.id}`))
      return open ? null : made
    },

    async runContractSample(task, file) {
      const chat = this.$refs.chatInterface
      const prompt = this.$t('welcome.firstContractPrompt')
      this.openFile(file)
      // An empty box shows what is about to happen while the editor starts. The user's own words stay.
      const shown = !chat.composerText()
      if (shown) chat.fillComposer(prompt)
      const ready = await this.editorReadyFor(task)
      if (this.firstTask !== task || task.sawRun) return // left, closed, or already sent by hand
      if (chat.currentConversationId || this.chatOpening || !this.sampleInFront(task)) { // moved on
        // The unsent request would go to whatever file is in front now
        if (shown && chat.composerText() === prompt) chat.clearComposer()
        this.firstTask = null
        return
      }
      if (shown && chat.composerText() !== prompt) return // changed or deleted: theirs to send
      if (!ready) {
        this.settleFirstTask(task, false)
        uni.showToast({ title: this.$t('welcome.firstNotReady'), icon: 'none', duration: 5000 })
        return
      }
      await this.sendFirstTask(task, prompt, shown)
    },

    /** A box with the user's own words in it is not touched: the request then goes out beside it. */
    async sendFirstTask(task, prompt, shown = false) {
      const chat = this.$refs.chatInterface
      if (shown || !chat.composerText()) return chat.sendQuickPrompt(prompt)
      const sent = await this.keepTypedText(() => chat.sendExternalPrompt(prompt, task.fileId ? { fileId: task.fileId } : {}))
      if (!sent && !task.sawRun) this.settleFirstTask(task, false)
    },

    /** An empty chat and one with messages have separate boxes: carry the text over when they swap. */
    async keepTypedText(change) {
      const chat = this.$refs.chatInterface
      const words = chat?.typedText?.() || ''
      const result = await change()
      await this.$nextTick()
      const now = chat?.typedText?.() || ''
      if (words && !now.includes(words)) chat.fillComposer([words, now].filter(Boolean).join('\n'))
      return result
    },

    /** The document the chat would hand to the AI now is the sample */
    sampleInFront(task) {
      return !!task.fileId && String(this.currentActiveTab?.id) === task.fileId
    },

    /** true once the sample can be read and changed; false when it did not open in the editor's own time */
    async editorReadyFor(task) {
      const started = Date.now()
      let limit = 90000
      const open = () => [...this.leftFiles, ...this.rightFiles].some(tab => String(tab.id) === task.fileId)
      while (this.firstTask === task && open()) {
        const map = this.getLibreExecutorMap()
        const key = Object.keys(map).find(k => k.endsWith(`:${task.fileId}`))
        if (key) return !this.libreLoadFailureOf(map[key])
        const booting = this.libreBootingInstances().find(editor => String(editor.fileId) === task.fileId)
        if (booting) limit = Math.max(limit, booting.budgetMs)
        if (Date.now() - started > limit) return false
        await pause(250)
      }
      return false
    },

    settleFirstTask(task, ok) {
      if (this.firstTask !== task) return
      if (ok) noteFirstTaskTried(uniStorage, task.kind)
      task.done = ok
      task.failed = !ok
      task.left = firstTasksLeft(uniStorage)
    },

    /** The chat panel reports start, stop, and a question that came or went. Only the sample's own answer counts. */
    async noteFirstTaskProgress() {
      const chat = this.$refs.chatInterface
      const task = this.firstTask
      if (!task || task.done || task.kind === 'scan' || !chat?.menuState) return
      if (chat.menuState().aiRunning) {
        if (!task.sawRun) {
          const asked = chat.lastAsked()
          if (!asked) return
          // Another question, asked while the sample was still opening
          if ((task.kind === 'contract' && !this.sampleInFront(task)) || !this.isSampleRequest(task, asked.text)) return this.dropFirstTask()
          task.sawRun = true
          task.question = asked.id
          task.conversation = chat.currentConversationId
        }
        if (chat.turnState(task.question) === 'running') task.failed = false
        return
      }
      if (!task.sawRun) return
      await this.$nextTick()
      if (this.firstTask !== task || chat.menuState().aiRunning) return
      if (chat.currentConversationId !== task.conversation) return this.dropFirstTask()
      const state = chat.turnState(task.question)
      if (state === 'gone') return this.dropFirstTask()
      if (state === 'finished' || state === 'failed') this.settleFirstTask(task, state === 'finished')
    },

    /** The request of the sample, as it is or with words of the user's own added */
    isSampleRequest(task, text) {
      const flat = words => String(words).replace(/\s+/g, ' ').trim()
      return flat(text).includes(flat(this.$t(task.kind === 'law' ? 'welcome.firstLawPrompt' : 'welcome.firstContractPrompt')))
    },

    /** Stops waiting, so the sample can start again. A failure on screen stays: it offers that already. */
    dropFirstTask() {
      if (this.firstTask && !this.firstTask.done && !this.firstTask.failed) this.firstTask = null
    },

    /** 「换成你自己的文件」 / 「问你自己的问题」 */
    startOwnTask() {
      const { kind } = this.firstTask || {}
      if (!kind) return
      if (kind === 'law') {
        this.endFirstTask()
        this.keepTypedText(() => this.handleChatSidebarNewChat()).then(() => this.$refs.chatInterface?.focusComposer?.())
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
      await this.keepTypedText(() => this.handleChatSidebarNewChat())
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
      const chat = this.$refs.chatInterface
      // The import leaves a file tag in the box; the file is open, so only the user's own words count
      if (chat && !chat.typedText()) chat.fillComposer(this.$t('welcome.firstOwnPrompt'))
      chat?.focusComposer?.()
    },

    endFirstTask() {
      this.firstTask = null
      closeFirstTasks(uniStorage)
    },
  },
}
