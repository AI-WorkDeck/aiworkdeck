// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// project-overview.vue 的文件打开与标签页生命周期：从文件树/搜索/AI 对话打开文件、
// 标签激活与 FileTree 选中同步、关闭（Office 文档出池前先落盘）、可打开性判定与文档对比标签。
// 经展开进组件 methods（纯搬移，Phase 2 外置），`this` 即 project-overview 页面实例。

import { showDialog } from '@/utils/dialog.js'
import { getProjectFiles, fetchProjectFileBytes, createComparisonFile, getFileDetail, getRetainedOfficeOriginal, restoreRetainedOfficeOriginal, getApiBaseUrl } from '@/services/api.js'
import { protectProjectVersionEditors } from '@/utils/projectVersionEditors.js'
import { getCurrentUser, getSessionId } from '@/utils/auth.js'
import { setGlobalOverlay } from '@/utils/overlayState.js'
import { activityTracker } from '@/utils/activityTracker.js'
import { ICONS as GLYPHS, fileGlyph } from '@/config/icons.js'
import { getPluginAvatarUrl, getPluginGlyphPaths, usablePluginAvatar, markPluginIconBroken } from '@/config/pluginIcons.js'
import { fileKindClass } from './fileKind.js'
import { findChatFile, isCurrentDocSentinel, matchesActiveTab } from '@/utils/chatFileChange.js'
import { isDocxDoc, runDocxComparison } from '@/utils/docxComparison.js'
import { errorText } from '@/utils/errorToast.js'
import { flushEditorsForFiles } from '@/utils/deletedFileTabs.js'
import { saveWithin } from '@/utils/engineWatch.js'
import { tellLoss } from '@/utils/untoldLoss.js'

// 轻量文本编辑器（PlainTextEditor.vue）承接的扩展名（dev-board#37）。
// dev-board#61 插件开发形态起收纳代码文件（js/json/html/css 等），供律师直改插件源码。
// 必须与后端 TextFileEditTools.PLAIN_TEXT_TYPES 完全一致，改这里要同步改那边。
const PLAIN_TEXT_TYPES = ['txt', 'md', 'markdown', 'json', 'js', 'mjs', 'css', 'html', 'htm', 'yml', 'yaml']

function isImagePreview(item) {
  return item && !item.isFolder && !item.tabType
    && /^(png|jpe?g|gif|webp|bmp|svg|ico|avif)$/i.test(item.fileType || item.name?.split('.').pop() || '')
}


// 取鼠标事件的键位。uni-app H5 会把 <view> 上的原生事件重新包装成普通对象
// （uni-h5 的 createNativeEvent），只给 click / mouse 系 / touch / keyboard 几类补字段，
// 补的也只是坐标，`button` 一类都没有；`auxclick` 连"补字段"这一步都不走，
// 回调拿到的只有 { type, timeStamp, target, currentTarget, detail }。
// 所以中键判定不能只看回调里的事件对象，要回退到当前正在派发的原生事件。
function mouseButtonOf(e) {
  if (e && typeof e.button === 'number') return e.button
  const native = typeof window !== 'undefined' ? window.event : null
  return native && typeof native.button === 'number' ? native.button : -1
}

// 标签在 DOM 里的 id：uni <scroll-view> 的 scroll-into-view 用它定位要滚到的元素，
// 而它对 id 的形状有硬要求（/^[_a-zA-Z][-_a-zA-Z0-9:]*$/，不合就 console.error 后
// 什么都不做）。标签 id 五花八门（数字主键、`vcmp-<sha>-<ts>`、`diff-a-b-ts`、
// 浏览器/设置这类虚拟标签），非法字符统一换成下划线。
/** 真正横向滚动的容器：内容溢出且 overflow-x 是 auto / scroll（只溢出不滚的元素不算） */
function isHorizontalScroller(el) {
  if (!el || !(el.scrollWidth > el.clientWidth + 1)) return false
  const style = typeof getComputedStyle === 'function' ? getComputedStyle(el) : el.style
  return !!style && (style.overflowX === 'auto' || style.overflowX === 'scroll')
}

function tabDomId(pane, fileId) {
  return 'tab-' + pane + '-' + String(fileId == null ? '' : fileId).replace(/[^A-Za-z0-9_-]/g, '_')
}

export const fileOpenTabsMethods = {
    async restoreOfficeOriginal({ projectId, fileId }) {
        if (!projectId || !fileId || this._officeRestoreOperation) return false
        const instances = () => [...new Set([...Object.values(this._libreRefs || {}), ...Object.values(this._plainTextRefs || {})])]
            .filter(inst => !inst?._vault && String(inst?.file?.id) === String(fileId) && String(inst.projectId) === String(projectId))
        const captured = instances()
        if (!captured.length) return false
        const operationId = crypto.randomUUID()
        const identity = () => JSON.stringify([getApiBaseUrl(), getCurrentUser()?.id, getSessionId()])
        const owner = identity()
        const current = () => this._officeRestoreOperation === operationId && owner === identity() &&
            instances().length === captured.length && captured.every(inst => instances().includes(inst))
        this._officeRestoreOperation = operationId
        const holder = Symbol('restore-original')
        let protection = null, started = false, settled = false
        setGlobalOverlay(true, holder)
        uni.showLoading({ title: this.$t('editor.officeRecovery.restoring'), mask: true })
        try {
            for (const inst of captured) {
                const saved = await inst.flushSave({ final: true })
                if (!current() || (!saved && !(inst.officeLossWaiting && inst._officeDraftCurrent))) throw new Error('restoreFailed')
            }
            protection = await protectProjectVersionEditors({ projectId, operationId, fileIds: [fileId], instances: captured,
                current, registered: inst => instances().includes(inst) })
            const response = await getRetainedOfficeOriginal(projectId, fileId)
            const state = response?.data || response
            if (!current() || !state?.original || !state.currentSha256 ||
                captured.some(inst => inst.file.uid && inst.file.uid !== state.fileUid)) throw new Error('restoreFailed')
            started = true
            try { await restoreRetainedOfficeOriginal(projectId, fileId, state.currentSha256, state.fileUid) }
            catch (failure) {
                const decision = failure?.data?.draft
                if (failure?.data?.writeState !== 'not_started' || !decision?.findings?.length || !current()) throw failure
                uni.hideLoading()
                const choice = await showDialog({ content: this.$t('editor.officeRecovery.restoreKeepFailed'), showCancel: false,
                    confirmText: this.$t('editor.officeRecovery.saveCopy'), secondaryText: this.$t('editor.officeRecovery.restoreAnyway') })
                if (!current()) throw failure
                if (choice.confirm) {
                    await captured[0].saveCopyAs()
                    protection.release()
                    return false
                }
                if (!choice.secondary) throw failure
                await restoreRetainedOfficeOriginal(projectId, fileId, state.currentSha256, state.fileUid, decision.findings.map(item => item.fingerprint))
            }
            settled = true
            if (!current() || !await protection.reload()) throw new Error('restoreFailed')
            protection.release()
            uni.$emit('awd:file-saved', { projectId, fileId })
            uni.showToast({ title: this.$t('editor.officeRecovery.restored'), icon: 'none' })
            return true
        } catch (error) {
            protection?.invalidate()
            // An unanswered restore may still be writing. Keep its generation fence in that case.
            if (!started || settled || error?.data?.writeState === 'not_started') protection?.release()
            uni.showToast({ title: this.$t('editor.officeRecovery.restoreFailed'), icon: 'none' })
            return false
        } finally {
            uni.hideLoading()
            setGlobalOverlay(false, holder)
            if (this._officeRestoreOperation === operationId) this._officeRestoreOperation = null
        }
    },
    handleFileTreeSelect(file) {
      if (!file || file.isFolder) return
      if (this.quickLookFile) { this.quickLookFile = file; return }
      // A mouse click opens an image in a tab like any document; only arrow keys
      // (file-navigate) let an image preview follow the selection.
      this.releaseListKeyboard(file)
      this.openFile(file)
      this.giveKeyboardToShownEditor(file)
    },

    handleFileTreeOpen(file) {
      if (!file || file.isFolder) return
      // closeQuickLook gives the keyboard to the list; a document wants it for itself
      if (this.useLibreEditor(file)) this.quickLookFile = null
      else this.closeQuickLook()
      this.releaseListKeyboard(file)
      this.openFile(file)
      this.giveKeyboardToShownEditor(file)
    },
    // A click on a document in the list asks for the document, so the list lets go of the keyboard
    // before the document opens: an editor that starts while the list holds it leaves it there, and
    // what is typed during and after loading is lost (dev-board#3089). Previews (PDF, image, text)
    // take no keyboard, so the list keeps it for them, and so does a text field in it (rename box).
    releaseListKeyboard(file) {
      if (!this.useLibreEditor(file)) return
      const el = typeof document !== 'undefined' ? document.activeElement : null
      if (!el || typeof el.closest !== 'function' || !el.closest('.file-tree')) return
      if (/^(INPUT|TEXTAREA|SELECT)$/.test(String(el.tagName || '').toUpperCase()) || el.isContentEditable) return
      try { el.blur() } catch (e) { /* ignore */ }
    },
    // A click in the file list leaves the keyboard on the list, so typing after switching back
    // to an already-open document went nowhere (dev-board#3089). Hand the keyboard to the editor
    // of the document now shown. The editor itself never takes the keyboard from the file list
    // (it is an outside control): releaseListKeyboard lets go first. Arrow keys in the list
    // (file-navigate) do not come here and keep the list's focus; a document still loading keeps
    // what is typed and takes the keyboard when it is ready. With the same document open in both
    // panes, the editor of the focused pane takes it.
    giveKeyboardToShownEditor(file) {
      if (!file || file.isFolder) return
      this.$nextTick(() => {
        const refs = this._libreRefs || {}
        for (const pane of ['left', 'right']) {
          const ed = refs[pane + ':' + file.id]
          if (!ed || typeof ed.focusEditorIfSafe !== 'function') continue
          const shown = typeof ed.isEditorInputActive === 'function' ? ed.isEditorInputActive() : ed.active !== false
          if (!shown || ed.paneFocused === false) continue
          if (!ed.ready || ed.loadingOverlayVisible || ed.docLoadFailed) return
          if (ed._inputHandoff?.isReplaying?.()) return // the replay hands the keyboard over when it ends
          try { ed.focusEditorIfSafe() } catch (e) { /* ignore */ }
          return
        }
      })
    },
    toggleQuickLook(file) {
      if (this.quickLookFile) this.closeQuickLook()
      else if (file && !file.isFolder) this.quickLookFile = file
    },
    closeQuickLook() {
      this.quickLookFile = null
      this.$nextTick(() => this.$refs.fileTree?.focusTree())
    },
    navigateQuickLook(direction) {
      const tree = this.$refs.fileTree
      const files = (tree?.displayFiles || []).filter(file => !file.isFolder)
      const index = files.findIndex(file => String(file.id) === String(this.quickLookFile?.id))
      if (!files.length) return
      const next = Math.max(0, Math.min(files.length - 1, index + direction))
      tree.selectKeyboardItem(files[next])
    },
    handleFileTreeNavigate(file) {
      if (this.quickLookFile) {
        if (file?.isFolder) this.closeQuickLook()
        else this.quickLookFile = file
        return
      }
      // Only an ordinary image preview may follow selection. Never replace an editor,
      // special tab, or another pane; arrow navigation does not create a tab trail.
      const pane = this.splitMode ? this.focusedPane : 'left'
      const list = pane === 'right' ? this.rightFiles : this.leftFiles
      const idProp = pane === 'right' ? 'activeFileIdRight' : 'activeFileIdLeft'
      const index = list.findIndex(tab => String(tab.id) === String(this[idProp]))
      const current = list[index]
      if (!isImagePreview(file) || !isImagePreview(current) || current.dirty || current.isDirty || current.saving) return
      const existing = list.find(tab => !tab.tabType && String(tab.id) === String(file.id))
      if (existing) this[idProp] = existing.id
      else { list.splice(index, 1, { ...file }); this[idProp] = file.id }
      const mode = this.leftPaneKey || 'files'
      this.lastActiveIdsByMode[pane][mode] = this[idProp]
      this.saveActiveIdsByMode()
    },

    // Handle file open from SearchPanel
    handleSearchOpenFile(file) {
      if (!file) return
      console.log('[project-overview] Open file from search:', file)
      this.openFile({
        id: file.id,
        wpsFileId: file.wpsFileId,
        name: file.name,
        fileType: file.fileType,
        filePath: file.filePath
      })
    },

    // IDE 化「打开文件」过渡版：进入项目后按 id 打开指定文件（newproject 页带 openFileId 查询参数进来）
    async openPendingLocalFile(fileId) {
      if (!fileId) return
      try {
        // tree=true：不带时后端只回根目录一层，子文件夹里的文件找不到（dev-board#985）
        const resp = await getProjectFiles(this.projectId, null, true)
        const files = Array.isArray(resp) ? resp : (resp?.data || [])
        const target = files.find(f => f.id === fileId && !f.isFolder)
        if (target) {
          this.openFile(target)
        } else {
          // 新建项目流程带 openFileId 直接落地工作台，用户期待那份刚建好的文件
          // 已经打开——找不到时以前只 console.warn，界面上什么反应都没有，用户
          // 分不清"文件确实不存在"还是"后端还没写完/网络抖了一下"。同名方法
          // handleOpenFileFromChat 找不到文件时已经会弹这句提示，这里补齐同款。
          console.warn('[project-overview] openPendingLocalFile: file not found', fileId)
          uni.showToast({ title: this.$t('workbenchOps.fileNotFound'), icon: 'none' })
        }
      } catch (e) {
        console.warn('[project-overview] openPendingLocalFile failed', e)
        uni.showToast({ title: this.$t('workbenchOps.fetchFileListFailed'), icon: 'none' })
      }
    },

    // Handle file open request from ChatInterface (file changes popup)
    // { name, fileId }：fileId 是后端 file_change 带来的（dev-board#852），按 id 优先、名字其次；
    // 匹配规则在 utils/chatFileChange.js（纯函数，有单测）。
    // 对话框「+ → 添加文件」导入完：重载资源管理器（QA N13，此前要重开项目才看得到）
    onChatFilesImported({ projectId } = {}) {
      if (projectId != null && String(projectId) !== String(this.projectId)) return
      const tree = this.$refs && this.$refs.fileTree
      if (tree && typeof tree.loadFiles === 'function') tree.loadFiles()
    },
    async handleOpenFileFromChat({ name, fileId } = {}) {
      const hasFileId = fileId !== null && fileId !== undefined && fileId !== ''
      if (!name && !hasFileId) return
      console.log('[project-overview] Open file from chat:', name, fileId)

      // 卡片指的就是眼前这份：只切到它，不重开、不拉列表、不弹提示。
      const active = this.currentActiveTab
      if (matchesActiveTab({ name, fileId }, active)) {
        const pane = (this.rightFiles || []).includes(active) ? 'right' : 'left'
        // 对话模式收起了画布：卡片的 ↗ 把它展开（patrol 1203-0150）
        if (this.viewMode === 'chat' && !this.chatCanvasOpen) {
          this.chatCanvasOpen = true
          this.$nextTick(() => this.triggerWorkbenchResize())
        }
        this.activateTab(active, pane)
        this.giveKeyboardToShownEditor(active)
        return
      }
      // 「当前文档」占位（含历史会话里的 "Current Document"）而此刻没有打开的文档：
      // 说不出是哪份，提示先打开，别报「未找到文件」。
      if (isCurrentDocSentinel(name) && !hasFileId) {
        uni.showToast({
          title: this.$t('workbenchOps.openDocumentFirst', { name: this.$t('chat.activeDocChipLabel') }),
          icon: 'none'
        })
        return
      }

      // Refresh project files first to ensure we have latest
      try {
        // tree=true：不带时后端只回根目录一层，卡片点子文件夹里的文件会报「未找到文件」（dev-board#985）
        const resp = await getProjectFiles(this.projectId, null, true)
        // Normalize response: API returns { code: 0, data: [...] } or possibly just array
        const files = Array.isArray(resp) ? resp : (resp?.data || [])
        console.log('[project-overview] Got files for search:', files.length)

        const targetFile = findChatFile(files, { name, fileId })
        if (targetFile) {
          console.log('[project-overview] Found file:', targetFile.id, targetFile.name)
          this.openFile(targetFile)
          this.giveKeyboardToShownEditor(targetFile)
        } else if (isCurrentDocSentinel(name)) {
          uni.showToast({
            title: this.$t('workbenchOps.openDocumentFirst', { name: this.$t('chat.activeDocChipLabel') }),
            icon: 'none'
          })
        } else {
          console.warn('File not found:', name, fileId, 'in', files.map(f => f.name))
          uni.showToast({ title: this.$t('workbenchOps.fileNotFoundNamed', { name: name || fileId }), icon: 'none' })
        }
      } catch (e) {
        console.error('Failed to fetch files for open:', e)
        uni.showToast({ title: this.$t('workbenchOps.fetchFileListFailed'), icon: 'none' })
      }
    },

    // 计划审阅（dev-board#1022）：计划卡「打开修订」→ 在编辑器标签里打开计划文件并进审阅态。
    // { fileId, name, review }：review 原样挂到标签上（同一个对象引用），PlainTextEditor 按对象身份判用没用过。
    async handleOpenPlanReviewTab({ fileId, name, review } = {}) {
      if (fileId === null || fileId === undefined || fileId === '') return
      let target = null
      try {
        const resp = await getProjectFiles(this.projectId, null, true)
        const files = Array.isArray(resp) ? resp : (resp?.data || [])
        target = findChatFile(files, { fileId })
      } catch (e) {
        console.warn('[project-overview] handleOpenPlanReviewTab: fetch files failed', e)
      }
      if (!target) target = { id: fileId, name: name || String(fileId), fileType: 'md' }
      this.openFile(target, { review })
    },

    // opts.locator：EvidenceLink 定位符（spec §1.4），挂在 tab 对象的 pendingLocator 上，
    // 由 LibreOfficeEditor（书签/quote）或 FilePreview（pdf 页码/图片框/媒体时刻）消费。
    // opts.review：计划审阅参数，挂在 tab.review 上交给 PlainTextEditor 的 review prop。
    openFile(file, opts = {}) {
      // W note 5: a colleague's local-only file has no bytes here (desktop) or on the server (web): every entry
      // point - tree, quick look, search - explains it instead of falling through to a generic download error
      if (this.$refs && this.$refs.fileTree && typeof this.$refs.fileTree.explainLocalOnly === 'function'
          && this.$refs.fileTree.explainLocalOnly(file)) return
      // 检查文件类型是否支持打开
      if (!this.isFileTypeSupported(file)) {
        uni.showModal({
          title: this.$t('workbenchOps.cannotOpenFileTitle'),
          content: this.$t('workbenchOps.unsupportedFileContent', {
            name: file.name,
            fileType: file.fileType || this.$t('workbenchOps.noExtension')
          }),
          showCancel: false,
          confirmText: this.$t('workbenchOps.gotIt'),
          success: (res) => {
            if (res.confirm) {
              console.log('用户确认无法打开文件')
            }
          }
        })
        return
      }

      const meta = this.project && this.project.name ? `Project: ${this.project.name}` : ''
      // Start session tracking for this file
      // 助理写的文件不属于这个案件：不计入它的工作记录（可导入成计费工时），正在计的那一段到此为止
      if (file.workspaceProjectId) activityTracker.flushActiveSession()
      else activityTracker.trackActivePage('OPEN_FILE', file.id, file.name, this.project && this.project.id, meta)

      // 普通打开先找两侧已有标签；显式拖拽分屏仍由 tabDragSplit 管理。
      // 保留已有 id 的类型，避免数字/字符串来源差异重建编辑器实例。
      const sameFile = tab => tab.id != null && file.id != null
        && String(tab.id) === String(file.id) && (tab.tabType || '') === (file.tabType || '')
        && (file.tabType !== 'cross-project-preview' || String(tab.projectId) === String(file.projectId))
      const preferredPane = this.splitMode ? this.focusedPane : 'left'
      const otherPane = preferredPane === 'left' ? 'right' : 'left'
      const preferredList = preferredPane === 'left' ? this.leftFiles : this.rightFiles
      const otherList = otherPane === 'left' ? this.leftFiles : this.rightFiles
      const existing = preferredList.find(sameFile) || otherList.find(sameFile)
      const targetPane = existing && otherList.includes(existing) ? otherPane : preferredPane
      const targetList = targetPane === 'left' ? this.leftFiles : this.rightFiles
      const targetIdProp = targetPane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'
      const tabId = existing ? existing.id : file.id
      if (targetPane === 'right' && !this.splitMode) this.splitMode = true
      this.focusedPane = targetPane
      if (existing) {
        Object.assign(existing, file, { id: tabId })
        if (opts.locator) existing.pendingLocator = opts.locator
        if (opts.review) existing.review = opts.review
      } else {
        const tab = { ...file, pendingLocator: opts.locator || null }
        if (opts.review) tab.review = opts.review
        targetList.push(tab)
      }
      // 已经是活动标签时 id 不变，watcher 不触发：律师把它滚出了视野再从资源管理器点它，也要滚回来（patrol 1205-0150）
      if (this[targetIdProp] === tabId) this.ensureActiveTabVisible(targetPane)
      this[targetIdProp] = tabId

      const mode = this.leftPaneKey || 'files'
      this.lastActiveIdsByMode[targetPane][mode] = tabId
      this.saveActiveIdsByMode()

      this.syncFileTreeSelectionWithActiveTab?.(file)

      // 打开/激活后，给 WPS 一个机会刷新（避免容器尺寸/激活状态不对）
      this.$nextTick(() => this.triggerWorkbenchResize())
    },

    /**
     * 强制把当前活动标签与左侧资源管理器（FileTree）的高亮选中状态绑定同步。
     * 无论是 openFile、activateTab、closeFile、分屏切换、新建/复制标签还是打开特殊标签，
     * 只要当前聚焦窗格的活动标签变化，左侧 FileTree 的高亮就必须指向同一个文件（或对非文件标签清空高亮），
     * 避免出现「打开了新标签页，左侧却还高亮着另一个文件」的错位。
     */
    syncFileTreeSelectionWithActiveTab(fallbackFile = null) {
      // 搜索结果可打开文档，但不展开/滚动隐藏的目录，返回时保留原来的浏览位置。
      if (this.leftPaneKey === 'plugin-search') return
      const pane = (this.splitMode && this.focusedPane === 'right') ? 'right' : 'left'
      const activeId = pane === 'right' ? this.activeFileIdRight : this.activeFileIdLeft
      const list = pane === 'right' ? this.rightFiles : this.leftFiles
      let active = pane === 'right' ? this.activeFileRight : this.activeFileLeft
      if (!active && activeId != null && Array.isArray(list)) {
        active = list.find(f => f && String(f.id) === String(activeId)) || null
      }
      if (!active && fallbackFile && activeId != null && String(fallbackFile.id) === String(activeId)) {
        active = fallbackFile
      }
      const applySync = () => {
        const tree = this.$refs && this.$refs.fileTree
        if (!tree) return
        if (active && !this.isBrowserTab(active) && active.id != null && !active.tabType) {
          // Activating a document outside the tag filter must not silently select a hidden file.
          if (tree.isTagView && !tree.displayFiles.some(file => String(file.id) === String(active.id))) {
            tree.selectedFileId = null
            tree.multiSelectedIds = []
            return
          }
          if (typeof tree.revealFile === 'function') {
            const revealed = tree.revealFile(active.id)
            if (!revealed) {
              tree.selectedFileId = active.id
              tree.multiSelectedIds = [active.id]
            }
          } else {
            tree.selectedFileId = active.id
            tree.multiSelectedIds = [active.id]
          }
        } else {
          tree.selectedFileId = null
          // 关掉最后一个文件标签时同样保留用户 ≥2 项的 Cmd 多选
          if (!(Array.isArray(tree.multiSelectedIds) && tree.multiSelectedIds.length >= 2)) {
            tree.multiSelectedIds = []
          }
        }
      }
      applySync()
      if (typeof this.$nextTick === 'function') {
        this.$nextTick(applySync)
      }
    },

    /** 模板里给每个 .tab-item 打 id 用（scroll-into-view 的锚点） */
    tabDomId(pane, fileId) {
      return tabDomId(pane, fileId)
    },

    // 活动标签滚入视野（dev-board#543）。挂在 activeFileId* 的 watcher 上而不是
    // activateTab 里：openFile 是自己直接写 activeFileId* 的（不走 activateTab），
    // moveTabTo、closeFile 的相邻接管、按模式恢复也都是，watcher 才是唯一入口。
    ensureActiveTabVisible(pane) {
      const prop = pane === 'left' ? 'tabsScrollIntoViewLeft' : 'tabsScrollIntoViewRight'
      const activeId = pane === 'left' ? this.activeFileIdLeft : this.activeFileIdRight
      // 先清空：同一个 id 再次激活时属性值不变，uni 那个 watch 不会重新触发。
      this[prop] = ''
      if (!activeId) return
      const domId = tabDomId(pane, activeId)
      this.$nextTick(() => {
        // 本来就整条看得见就不动。scroll-into-view 是把元素对齐到容器最左，
        // 点一个眼前的标签也会把整条标签栏抽一下。
        if (this.isTabFullyVisible(domId)) return
        this[prop] = domId
      })
    },

    isTabFullyVisible(domId) {
      if (typeof document === 'undefined') return false
      const el = document.getElementById(domId)
      if (!el || typeof el.getBoundingClientRect !== 'function') return false
      // 只在这条标签栏内部往上找，别一路找到页面级的横向滚动容器上去。
      // 要真能横向滚的那层：.tabs-list 自己也「内容溢出」(scrollWidth > clientWidth) 但不滚，
      // 拿它当容器量，任何标签都算「看得见」，滚出视野的活动标签就再也滚不回来（patrol 1205-0150）。
      let scroller = el.parentElement
      while (scroller && !isHorizontalScroller(scroller)) {
        if (scroller.tagName === 'UNI-SCROLL-VIEW') { scroller = null; break }
        scroller = scroller.parentElement
      }
      if (!scroller) return true // 没有溢出，谈不上要滚
      const box = scroller.getBoundingClientRect()
      const rect = el.getBoundingClientRect()
      return rect.left >= box.left - 1 && rect.right <= box.right + 1
    },

    activateTab(file, pane) {
      // 点击 Tab 时，切换对应窗格的激活文件，并聚焦该窗格
      this.focusPane(pane)
      // 同上：再点一次已激活的标签（如滚出视野后经键盘/菜单激活）也滚回视野
      if ((pane === 'left' ? this.activeFileIdLeft : this.activeFileIdRight) === file.id) this.ensureActiveTabVisible(pane)
      if (pane === 'left') {
        this.activeFileIdLeft = file.id
      } else {
        this.activeFileIdRight = file.id
      }

      // Persist active ID for current mode
      const mode = this.leftPaneKey || 'files'
      this.lastActiveIdsByMode[pane][mode] = file.id
      this.saveActiveIdsByMode()

      // 同步更新 FileTree 的选中状态
      this.syncFileTreeSelectionWithActiveTab?.(file)

      // Track switch
      const meta = this.project && this.project.name ? `Project: ${this.project.name}` : ''
      if (this.isBrowserTab(file)) {
          // If browser tab, we need to track URL session
          const url = file.url || ''
          const title = file.name || ''
          const fullMeta = meta + (title ? `. Title: ${title}` : '')
          activityTracker.trackActivePage('OPEN_URL', 0, url, this.project && this.project.id, fullMeta)
      } else if (file.workspaceProjectId) {
          activityTracker.flushActiveSession()
      } else {
          // File
          activityTracker.trackActivePage('OPEN_FILE', file.id, file.name, this.project && this.project.id, meta)
      }
    },

    // FileTree 移入回收站前的钩子（dev-board#2024）：ids 含文件夹子孙；返回没能落盘的文件名。
    flushEditorsBeforeDelete(ids) {
      return flushEditorsForFiles(ids, [
        ...Object.values(this._libreRefs || {}),
        ...Object.values(this._plainTextRefs || {}),
        ...Object.values(this._drawioRefs || {}),
      ])
    },

    // 两侧窗格里这份文件的标签都关掉（编辑器「此文件在回收站」提示条的「关闭」）。
    closeFileEverywhere(fileId) {
      if (fileId == null) return
      for (const pane of ['left', 'right']) {
        const list = pane === 'left' ? this.leftFiles : this.rightFiles
        const hit = (list || []).find(f => f && String(f.id) === String(fileId))
        if (hit) this.closeFile(hit.id, pane)
      }
    },

    handleFileDeleted(payload) {
      if (!payload || !payload.ids || !Array.isArray(payload.ids)) return
      const ids = new Set(payload.ids)

      // Close tabs if they match deleted IDs
      // Iterate backwards to avoid index issues when closing (though closeFile uses findIndex, safety first)
      
      // Right Pane
      for (let i = this.rightFiles.length - 1; i >= 0; i--) {
        if (ids.has(this.rightFiles[i].id)) {
           this.closeFile(this.rightFiles[i].id, 'right')
        }
      }
      
      // Left Pane
      for (let i = this.leftFiles.length - 1; i >= 0; i--) {
        if (ids.has(this.leftFiles[i].id)) {
           this.closeFile(this.leftFiles[i].id, 'left')
        }
      }
    },

    // 从回收站点开的文件，标签里拿的是回收站那份记录；还原后路径变了，标签留着就是空白页
    // （RC1 Explorer 巡检）。还原成功后关掉这些标签；当时正在看的那个按还原后的新记录重开。
    async handleFileRestored(payload) {
      const ids = new Set(((payload && payload.ids) || []).map(String))
      if (!ids.size) return
      const projectId = this.projectId
      const reopen = []
      for (const pane of ['left', 'right']) {
        const list = pane === 'left' ? this.leftFiles : this.rightFiles
        const activeId = pane === 'left' ? this.activeFileIdLeft : this.activeFileIdRight
        for (const tab of (list || []).slice()) {
          if (!tab || tab.tabType || !ids.has(String(tab.id))) continue
          await this.closeFile(tab.id, pane)
          // 关闭被拦下（未保存改动、用户选择继续编辑）就留着原标签，不重开
          if (list.includes(tab)) continue
          if (String(tab.id) === String(activeId)) reopen.push({ id: tab.id, pane })
        }
      }
      for (const { id, pane } of reopen) {
        let file = null
        try { file = await getFileDetail(Number(projectId), id) } catch (e) { file = null }
        if (String(this.projectId) !== String(projectId)) return
        if (!file || !file.id || file.isDeleted || file.deleted) continue
        if (this.splitMode) this.focusPane(pane)
        this.openFile(file)
      }
    },

    /**
     * 标签条的鼠标中键（dev-board#97）：中键单击 = 点 ×，走同一条 closeFile
     * （含 Office/文本脏改动先落盘、浏览器标签销毁 BrowserView 等既有闸门）。
     * 中键在 Linux/Windows 上 mousedown 会起「自动滚动」光标，auxclick 前就得拦，
     * 所以 mousedown 与 auxclick 两处都 preventDefault；左/右键一律放行
     * （左键是 @tap 激活，右键没有菜单）。标签没有「固定」概念，全部可关。
     */
    onTabMouseDown(e) {
      if (mouseButtonOf(e) === 1 && e && e.preventDefault) e.preventDefault()
    },
    onTabAuxClick(e, file, pane) {
      if (!e || !file || mouseButtonOf(e) !== 1) return
      if (e.preventDefault) e.preventDefault()
      if (e.stopPropagation) e.stopPropagation()
      this.closeFile(file.id, pane)
    },

    // 标签右键菜单与批量关闭（patrol 1205-0150：开了 30 个标签只能一个个点 ×）
    onTabContextMenu(e, file, pane) {
      if (!file) return
      const list = pane === 'right' ? this.rightFiles : this.leftFiles
      this._tabContextTarget = { id: file.id, pane }
      this.$refs.tabContextMenu?.open({ x: e?.clientX ?? 0, y: e?.clientY ?? 0, count: list.length, index: list.findIndex(f => f.id === file.id) })
    },
    onTabContextSelect(which) {
      const target = this._tabContextTarget
      this._tabContextTarget = null
      if (target) return this.closeTabsBulk(target.pane, target.id, which)
    },
    /**
     * which: close | others | right | all。逐个走 closeFile：未保存的文档照旧先落盘或询问，
     * 律师在询问里选「继续编辑」的那一个留下，其余照关。
     */
    async closeTabsBulk(pane, anchorId, which) {
      const list = pane === 'right' ? this.rightFiles : this.leftFiles
      const idx = list.findIndex(f => f.id === anchorId)
      if (idx === -1) return
      const ids = which === 'close' ? [anchorId]
        : list.filter((f, i) => which === 'all' || (which === 'others' && i !== idx) || (which === 'right' && i > idx)).map(f => f.id)
      for (const id of ids) await this.closeFile(id, pane)
    },
    async closeFile(fileId, pane) {
      const list = pane === 'left' ? this.leftFiles : this.rightFiles
      const idProp = pane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'

      let idx = list.findIndex(f => f.id === fileId)
      if (idx === -1) return

      const file = list[idx]

      // (autosave) Office 文档出池即卸载，卸载后 webview 没了就没法导出——
      // 有未保存修改（或保存在途）的实例先落盘再关。加载失败的实例跳过
      // （画布是空白原型，保存会覆盖真文件，同 evictLibreInstance）。
      if (file && this.useLibreEditor(file)) {
        const inst = (this._libreRefs || {})[pane + ':' + fileId]
        if (inst && inst._closePending) return
        // also when it looks clean: flushSave first collects a change the engine has not reported yet (#2657)
        // a clean editor waiting to reload from disk has nothing of its own to save (flushSave answers false for it)
        if (inst && inst.ready && !inst.docLoadFailed && inst.file && !(inst._pendingReload && !inst.dirty && !inst.saving)) {
          inst._closePending = true
          try {
            // 交互关闭等真实保存结果，不沿用后台 LRU 的十秒预算把慢保存报成失败；引擎停住不回话时不无限等，改为问用户（dev-board#3178）。
            const { saved, failed, timedOut } = await saveWithin(inst, { final: true })
            if (!saved || inst.dirty || inst.saving) {
              // dev-board#2775: everything is in a copy; the file itself was not written, so still ask, and say so
              const copy = !failed && !timedOut && inst.savedCopyName
              if (!copy && !failed && !timedOut && !inst.isError && !inst._savePaused && (inst.dirty || inst.saving)) {
                uni.showToast({ title: this.$t('editor.closeNewChanges'), icon: 'none' })
                return
              }
              const discard = await new Promise((resolve) => uni.showModal({
                title: this.$t(copy ? 'editor.copyCloseTitle' : 'editor.unsavedCloseTitle'),
                content: [this.$t(copy ? 'editor.copyCloseBody' : 'editor.unsavedCloseBody', { name: copy }), inst.untoldLoss?.() || (copy ? '' : inst.unsavedCloseDetail?.())].filter(Boolean).join('\n'),
                confirmText: this.$t(copy ? 'common.close' : 'editor.discardAndClose'),
                cancelText: this.$t('editor.keepEditing'),
                success: (res) => resolve(!!res.confirm),
                fail: () => resolve(false),
              }))
              inst.lossTold?.()
              if (!discard) return
              inst.discardPendingSave()
            }
          } finally { inst._closePending = false }
        }
        // the engine stopped, words may be missing, and the user has not seen that yet (dev-board#3178)
        if (inst?.untoldLoss?.()) {
          inst._closePending = true
          try { if (!await tellLoss([inst], (k, p) => this.$t(k, p))) return } finally { inst._closePending = false }
        }
        // 落盘期间列表可能已变（并发关闭）——重新定位，已被移除则到此为止
        idx = list.findIndex(f => f.id === fileId)
        if (idx === -1) return
      }
      // 文本标签（PlainTextEditor）的平行分支：v-if 单实例，只有"正激活显示"的
      // 标签才有组件实例；非激活标签在切走时已由组件 beforeUnmount 兜底落盘。
      else if (file && this.isPlainTextFile(file)) {
        const inst = (this._plainTextRefs || {})[pane]
        if (inst && inst.file && inst.file.id === fileId && (inst.dirty || inst.saving)) {
          let saved = false
          try { saved = (await inst.flushSave()) !== false && !inst.dirty && !inst.saving } catch (e) { console.warn('[ProjectOverview] close flush-save (text) failed:', e) }
          if (!saved) {
            uni.showToast({ title: this.$t('editor.plainText.saveFailedRetry'), icon: 'none' })
            return
          }
        }
        idx = list.findIndex(f => f.id === fileId)
        if (idx === -1) return
      }
      // draw.io 标签（dev-board#992）：同文本标签，关闭前趁 iframe 还活着做一次完整保存；落不下来就不关
      else if (file && this.isDrawioFile(file)) {
        const inst = (this._drawioRefs || {})[pane]
        if (inst && inst.file && inst.file.id === fileId && (inst.dirty || inst.saving)) {
          let saved = false
          try { saved = (await inst.flushSave()) !== false } catch (e) { console.warn('[ProjectOverview] close flush-save (drawio) failed:', e) }
          if (!saved) {
            uni.showToast({ title: this.$t('editor.drawio.saveFailed'), icon: 'none' })
            return
          }
        }
        idx = list.findIndex(f => f.id === fileId)
        if (idx === -1) return
      }
      // 浏览器标签：BrowserPane 卸载时只把 BrowserView 摘下（保活，为的是切标签
      // 不丢网页内容），真正销毁只发生在标签关闭——也就是这里，以及页面卸载。
      // 按住 Alt/Option 跨窗格拖拽是「在另一侧也打开同一个标签」（同 id 双开，
      // 见 tabDragSplit；普通拖拽是移动，不会造出第二份），
      // 所以另一侧还开着的时候不能销毁——那是把人家正看着的网页拔掉。
      if (this.isBrowserTab(file) && !this.isOpenInOtherPane(fileId, pane)) {
        this.destroyBrowserView(file.id)
      }
      // 「只看某文件」是从文件右键「查看事项」进来的一次性视图：关掉日程标签就清掉，
      // 免得几小时后再开日程时今天的待办被悄悄筛掉（巡检 1205-0850）
      if (file && file.tabType === 'plugin' && file.pluginId === 'calendar' && !this.isOpenInOtherPane(fileId, pane)) {
        this.clearCalendarFileFilter()
      }

      const activeId = this[idProp]

      // If closing the active file/tab, the activityTracker.trackActivePage in activateTab or openFile will handle the switch.
      // But if we close the *currently active* file and no other file becomes active (e.g. empty list), we should stop session?
      // Actually, if we close active file, we usually switch to another one (logic below).
      // So we don't need to manually stop session here, UNLESS the list becomes empty.

      // const meta = this.project && this.project.name ? `Project: ${this.project.name}` : ''
      // activityTracker.logAction('CLOSE_FILE', file.id, file.name, 0, meta)

      list.splice(idx, 1)
      this.evictPdfKeepAlive(pane, fileId)

      // 如果关闭的是当前激活的文件，尝试切换到临近的文件
      if (activeId === fileId) {
        const newActiveId = list.length > 0
          ? list[Math.min(idx, list.length - 1)].id
          : null
        this[idProp] = newActiveId

        // Update persisted record
        const mode = this.leftPaneKey || 'files'
        this.lastActiveIdsByMode[pane][mode] = newActiveId
        this.saveActiveIdsByMode()
      }
      // 右侧最后一个标签关掉后自动退出分屏（toggleSplitMode 会复位焦点并同步资源管理器选中）
      if (pane === 'right' && this.splitMode && list.length === 0 && typeof this.toggleSplitMode === 'function') {
        await this.toggleSplitMode()
        return
      }
      this.syncFileTreeSelectionWithActiveTab?.()
    },

    /** 插件/广场详情标签若有品牌形象头像（如包晴天），优先渲染头像而非线性 SVG */
    getTabAvatarUrl(file) {
      if (!file) return null
      const pid = file.pluginId || (file.marketSpec && file.marketSpec.kind === 'plugin' ? file.marketSpec.id : null)
      if (!pid) return null
      const mapped = typeof getPluginAvatarUrl === 'function' ? getPluginAvatarUrl(pid) : null
      // dev-board#2134: no host glyph -> the rail item's manifest icon URL (installed, enabled plugins only)
      const rail = mapped ? null : (this.dynamicPlugins || []).find(p => p && p.pluginId === pid)
      return usablePluginAvatar(mapped || (rail && rail.avatarUrl) || null)
    },

    markPluginIconBroken(url) {
      markPluginIconBroken(url)
    },

    /** 标签页图标的 SVG path 集合（界面禁用 emoji，图标一律 stroke 线性 SVG） */
    getFileIconPaths(type, tabType, pluginId) {
      if (tabType === 'web') return GLYPHS.web
      if (tabType === 'plugin') {
        return typeof getPluginGlyphPaths === 'function' ? getPluginGlyphPaths(pluginId) : GLYPHS.blocks
      }
      if (tabType === 'market-detail') {
        if (pluginId && typeof getPluginGlyphPaths === 'function') return getPluginGlyphPaths(pluginId)
        return GLYPHS.blocks
      }
      // 项目概览 2026-08-19 起在左栏展示，不再有 project-home 标签
      // 个人中心 2026-08-20 并进了「设置」标签，不再有 user-profile 标签
      if (tabType === 'admin-settings' || tabType === 'builtin-workflow-settings') return GLYPHS.settings
      if (tabType === 'commit-history') return GLYPHS.history
      if (tabType === 'welcome') return GLYPHS.welcome
      if (tabType === 'message-center' || tabType === 'dd-client' || tabType === 'dd-request' || tabType === 'client-agent') return GLYPHS.docText
      if (tabType === 'calendar') return GLYPHS.calendar
      if (tabType === 'file-check') return GLYPHS.listChecks
      if (tabType === 'vault') return GLYPHS.bookSearch
      if (tabType === 'assistant') return GLYPHS.user
      if (tabType === 'tmeet-transcript') return GLYPHS.tmeet
      return fileGlyph(type)
    },

    /** 标签页的文件类型色 class（dev-board#504）：映射表在 fileKind.js，样式在 .tab-item.kind-* */
    tabKindClass(file) {
      return file ? fileKindClass(file.fileType, file.tabType) : ''
    },
    isFileTypeSupported(file) {
      if (!file || file.isFolder) return true
      if (!file.fileType) return false

      const type = file.fileType.toLowerCase()

      // 支持的文件类型列表
      const supportedTypes = [
        // Office文档
        'doc', 'docx', 'xls', 'xlsx', 'ppt', 'pptx', 'pdf',
        // 图片
        'jpg', 'jpeg', 'png', 'gif', 'bmp', 'svg', 'webp',
        // 视频
        'mp4', 'webm', 'ogg', 'mov', 'mkv', 'avi',
        // 音频
        'mp3', 'wav', 'm4a', 'flac', 'aac', 'qta',
        // 文本文件
        'txt', 'md', 'markdown', 'json', 'xml', 'html', 'css', 'js', 'java', 'py', 'sh', 'sql', 'log',
        // 压缩包（FilePreview 条目预览 + 解压）
        'zip', 'rar', '7z',
        // 图形源文件（内嵌 draw.io 编辑器）
        'drawio',
        // 尽调清单
        'dd'
      ]

      return supportedTypes.includes(type)
    },
    isEditorOpenableFile(file) {
      // 判断是否为「文档编辑器可打开」的 Office 类文件
      if (!file || file.tabType === 'web' || file.tabType === 'markdown' || file.tabType === 'cross-project-preview' || !file.fileType) return false

      const type = file.fileType.toLowerCase()

      // PDF must reach FilePreview even when FileTree supplies a legacy wpsFileId.
      // Writer otherwise imports its binary bytes as text (dev-board#1178).
      if (type === 'pdf' || ['zip', 'rar', '7z'].includes(type)) return false

      // 1. Force native preview for media types (Images, Video, Audio)
      const mediaTypes = [
          // Images
          'jpg','jpeg','png','gif','bmp','svg','webp',
          // Video
          'mp4','webm','ogg','mov','mkv','avi',
          // Audio
          'mp3','wav','m4a','flac','aac','qta'
      ]
      if (mediaTypes.includes(type)) return false

      // 1b. 非 LOWA 能接的图形源文件。不在这里挡掉的话，下面那条 wpsFileId 兜底
      // 分支会判它们「可编辑」，于是 LOWA（引擎实测仅 Writer + Calc）用 Writer 把
      // XML/二进制当文本导入，满屏乱码。与上面 PDF 那条注释是同一类事故。
      //
      // .drawio 现在有自己的归宿（内嵌 draw.io，见 isDrawioFile / DrawioEditor.vue），
      // 但同样不能进 LOWA，所以仍留在这份名单里。.vsdx/.vsd 没有内嵌编辑器，
      // 走 FilePreview 的「在访达中显示」兜底，交给本机软件打开。
      const externalSourceTypes = ['drawio', 'vsdx', 'vsd']
      if (externalSourceTypes.includes(type)) return false

      // 2. 纯文本走轻量文本编辑器（PlainTextEditor.vue，dev-board#37），不进 LOWA。
      // 必须排在下面 wpsFileId 兜底之前——上传的 txt 都被 FileTree 合成了 wpsFileId，
      // 不拦就会被兜底分支判成"可编辑"送进 150MB 的 WASM 引擎。
      if (PLAIN_TEXT_TYPES.includes(type)) return false

      // 3. Office 文档格式 —— 仅限自建 LOWA 引擎真正编入的模块（probe_modules
      // 实测：r3 起仅 Writer + Calc；Impress/Draw 随 r4 引擎补齐——见
      // docs/superpowers/specs/2026-08-07-impress-bridge-design.md）。
      // - PDF 仍走 FilePreview 的 Chromium 原生渲染——LOWA 无 Draw 时 Writer 会把
      //   PDF 二进制当文本导入，满屏乱码（2026-07 真机截图证实），这一条与
      //   Impress 是否可用无关，不受本次改动影响。
      const wpsFormats = [
          // Writer
          'wps', 'wpt', 'doc', 'dot', 'docx', 'dotx', 'docm', 'dotm', 'rtf', 'odt',
          // Spreadsheet
          'et', 'ett', 'ets', 'xls', 'xlsx', 'xlt', 'xltx', 'xlsm', 'xltm', 'xlsb', 'csv',
          // Presentation（r4 引擎起：slide_* 原语面，桌面 + 引擎可用时让位给编辑器；
          // web/h5 或引擎不可用仍走 FilePreview 的 pptx-preview 前端渲染，见
          // FilePreview.vue 的 isPptx 分支——本行只影响 useLibreEditor 的判定）
          'pptx', 'ppt', 'pptm', 'potx', 'odp'
      ]

      // Office 类型或带文件 ID（非媒体，纯文本已在上面拦下）即视为文档编辑器可打开
      return wpsFormats.includes(type) || (file.wpsFileId && !mediaTypes.includes(type))
    },

    // Epic #43 Track B / #79: should this Office file open in the embedded
    // LibreOffice editor? True only when the desktop embed is available
    // (libreOfficePreferred). On web/h5 or when unavailable, returns false and
    // the file falls through to FilePreview (docx 本地只读渲染).
    useLibreEditor(file) {
      return this.libreOfficePreferred && this.isEditorOpenableFile(file)
    },

    // 纯文本文件（txt/md/markdown）走轻量文本编辑器（PlainTextEditor.vue，dev-board#37）。
    // tabType 有值的都是虚拟标签（web/markdown/diff…），不归这里。
    isPlainTextFile(file) {
      if (!file || file.tabType || file.isFolder || !file.fileType) return false
      return PLAIN_TEXT_TYPES.includes(file.fileType.toLowerCase())
    },

    // PlainTextEditor 实例登记（v-if 单实例，每窗格至多一个；对齐 _libreRefs 的
    // 非响应式口径）。closeFile 落盘、版本重载、AI text_reload_file 都从这里取实例。
    setPlainTextRef(pane, el) {
      if (!this._plainTextRefs) this._plainTextRefs = {}
      if (el) this._plainTextRefs[pane] = el
      else delete this._plainTextRefs[pane]
    },

    // DrawioEditor 实例登记（dev-board#992）：同 PlainTextEditor，v-if 单实例、每窗格至多一个、非响应式。
    // 关闭标签 / 跨窗格移动 / 离开工作台都从这里取实例先 flushSave()。
    setDrawioRef(pane, el) {
      if (!this._drawioRefs) this._drawioRefs = {}
      if (el) this._drawioRefs[pane] = el
      else delete this._drawioRefs[pane]
    },

    /**
     * 版本操作改写了磁盘上的 .drawio 后，让正在显示它的 draw.io 实例以后端为准重载（丢弃画布上的未保存改动）。
     * 不重载的话，切走标签时 DrawioEditor 的卸载兜底会把退回前的画布写回去（dev-board#992 复核 1）。
     * fileIds 为空 = 不知道动了哪些文件（整项目版本操作），所有打开中的 draw.io 实例都重载。
     */
    async reloadDrawioInstances(fileIds) {
      const only = Array.isArray(fileIds) && fileIds.length ? new Set(fileIds.map(String)) : null
      let ok = true
      for (const inst of Object.values(this._drawioRefs || {})) {
        if (!inst || !inst.file || typeof inst.reloadFromBackend !== 'function') continue
        if (only && !only.has(String(inst.file.id))) continue
        try {
          if (await inst.reloadFromBackend() === false) ok = false
        } catch (e) {
          console.warn('[ProjectOverview] draw.io reload failed:', e)
          ok = false
        }
      }
      return ok
    },

    /**
     * 让正在显示 fileId 的文本编辑器实例就地重载（版本退回 / AI text_* 直改后调用）。
     * 未激活的文本标签没有组件实例（v-if 单实例，切走即销毁），下次激活时挂载
     * 自然拉取新内容，无需处理。返回是否全部成功（没有命中的实例也算成功）。
     */
    async reloadPlainTextInstances(fileId) {
      let ok = true
      for (const pane of ['left', 'right']) {
        const inst = (this._plainTextRefs || {})[pane]
        if (inst && inst.file && inst.file.id === fileId) {
          try {
            const r = await inst.reloadFromBackend()
            if (!r) ok = false
          } catch (e) {
            console.warn('[ProjectOverview] plain text reload failed:', e)
            ok = false
          }
        }
      }
      return ok
    },

    isPdfPreviewFile(file) {
      return !!(file && !file.tabType && !file.isFolder && String(file.fileType || '').toLowerCase() === 'pdf')
    },
    touchPdfKeepAlive(pane, file) {
      if (!this.isPdfPreviewFile(file)) return
      const prefix = pane + ':'
      const key = prefix + file.id
      const keys = this.pdfKeepAliveKeys || []
      const own = [key, ...keys.filter(item => item.startsWith(prefix) && item !== key)].slice(0, 2)
      this.pdfKeepAliveKeys = [...own, ...keys.filter(item => !item.startsWith(prefix))]
    },
    evictPdfKeepAlive(pane, fileId, { includeActive = true } = {}) {
      const activeId = pane === 'left' ? this.activeFileIdLeft : this.activeFileIdRight
      if (!includeActive && String(activeId) === String(fileId)) return
      const key = pane + ':' + fileId
      this.pdfKeepAliveKeys = (this.pdfKeepAliveKeys || []).filter(item => item !== key)
    },
    prunePdfKeepAlive() {
      this.pdfKeepAliveKeys = (this.pdfKeepAliveKeys || []).filter(key => {
        const pane = key.startsWith('right:') ? 'right' : 'left'
        const files = pane === 'left' ? this.leftFiles : this.rightFiles
        const id = key.slice(key.indexOf(':') + 1)
        return files.some(file => this.isPdfPreviewFile(file) && String(file.id) === id)
      })
    },
    resetPdfPreviewPool() {
      this.pdfKeepAliveKeys = []
      this.pdfPreviewEpoch = (this.pdfPreviewEpoch || 0) + 1
      // 权限初始化也会重建查看器；把当前文件重新记入池，切走时才不会立即销毁。
      this.touchPdfKeepAlive('left', this.activeFileLeft)
      this.touchPdfKeepAlive('right', this.activeFileRight)
    },
    setPdfPreviewRef(pane, fileId, el) {
      if (!this._pdfPreviewRefs) this._pdfPreviewRefs = {}
      const key = pane + ':' + fileId
      if (el) this._pdfPreviewRefs[key] = el
      else delete this._pdfPreviewRefs[key]
    },
    async reloadPdfInstances(fileId, force = true) {
      let ok = true
      for (const [key, inst] of Object.entries(this._pdfPreviewRefs || {})) {
        if (!inst || String(inst.file?.id) !== String(fileId)) continue
        try {
          if (await inst.reloadFromBackend(force) !== true) ok = false
        } catch (e) {
          console.warn('[ProjectOverview] PDF reload failed:', key, e)
          ok = false
        }
      }
      return ok
    },

    // .drawio 走内嵌 draw.io 编辑器（DrawioEditor.vue）。诉讼可视化出的四份产物里
    // 它是唯一的「可继续编辑版」——没有这条分支它就会落进 FilePreview 的
    // 「暂不支持预览」兜底，等于这个格式白出了。
    isDrawioFile(file) {
      if (!file || !file.fileType) return false
      return file.fileType.toLowerCase() === 'drawio'
    },

    // AI 虚拟 markdown 产物标签（tabType='markdown'，无真实 fileId）才走只读
    // MarkdownPreview；真正的 .md 文件自 dev-board#37 起走 PlainTextEditor（可编辑）。
    isMarkdownTab(file) {
      return !!(file && file.tabType === 'markdown')
    },

    isDiffTab(file) {
      return file && file.tabType === 'diff'
    },

    isVersionCompareTab(file) {
      return file && file.tabType === 'version-compare'
    },

    isMergeReviewTab(file) {
      return !!(file && file.tabType === 'merge-review')
    },

    /**
     * 「合并比对稿」标签（dev-board#630）：同一段两边都改了的那几处交给律师逐处裁决。
     *
     * 单例到「一个项目的一条路径」（id 里带 path）：裁决总览那一行的按钮常被连点，
     * 重开一次等于把已经处理过的那几处裁决、已经接受/拒绝的修订全部丢掉重来——
     * 而那份合并稿只在引擎实例里，关掉就没了。已经开着时只激活。
     *
     * @param spec {{projectId, path, name, ctx, mergeBase, mainRef, otherRef,
     *              sides: {main:{authorName, when, title, self}, other:{…}},
     *              draftName?, readonly?, fileId?}}
     *        draftName 只在采纳语境有：两侧是同一个人时稿这一侧要靠它自报家门
     *        （「稿《对方第三版回稿》」），否则两栏都写「你」。
     */
    openMergeReviewTab(spec = {}) {
      const projectId = spec.projectId || this.projectId
      const tabId = `merge-review_${projectId}_${spec.path}`
      for (const pane of ['left', 'right']) {
        const list = pane === 'left' ? this.leftFiles : this.rightFiles
        const existing = list.find((f) => f.id === tabId)
        if (existing) {
          this[pane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'] = existing.id
          this.focusedPane = pane
          this.$nextTick(() => this.triggerWorkbenchResize())
          return
        }
      }
      const targetPane = this.splitMode ? this.focusedPane : 'left'
      const list = targetPane === 'left' ? this.leftFiles : this.rightFiles
      const idProp = targetPane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'
      list.push({
        id: tabId,
        tabType: 'merge-review',
        fileType: 'merge-review',
        name: this.$t('version.mergeTabName', { name: spec.name }),
        mergeSpec: {
          projectId, path: spec.path, name: spec.name, ctx: spec.ctx,
          mergeBase: spec.mergeBase, mainRef: spec.mainRef, otherRef: spec.otherRef,
          sides: spec.sides || {}, draftName: spec.draftName || '',
          readonly: !!spec.readonly, fileId: spec.fileId || null,
        },
        createdAt: Date.now(),
      })
      this[idProp] = tabId
      this.focusedPane = targetPane
      this.$nextTick(() => this.triggerWorkbenchResize())
    },

    /** 合并比对稿里的「先不处理 / 关闭」——只关标签页，不动后端的待决记录。 */
    closeMergeReviewTab(file) {
      if (!file) return
      for (const pane of ['left', 'right']) {
        const list = pane === 'left' ? this.leftFiles : this.rightFiles
        if (list.some((f) => f.id === file.id)) this.closeFile(file.id, pane)
      }
    },

    /**
     * 「提交历史」标签（dev-board#624）：主线 + 各进行中稿 + 案件库最新稿的统一历史。
     *
     * 单例（一个项目一个标签，两个窗格一起查）：重开一次等于把筛选、滚动位置、
     * 选中的那一版全抹掉，而三个入口（顶栏协作 chip / 协作抽屉 / 版本面板）
     * 常常被同一个人在几秒内连点。已经开着时只激活并更新 focus——
     * 从顶栏「同事交了新稿」进来的那次要定位到第一条还没取回的版本。
     *
     * 标签直接 push 进列表（绕过 isFileTypeSupported），同 openMarketDetail 的形制。
     */
    openCommitHistoryTab(spec = {}) {
      const projectId = spec.projectId || this.projectId
      const tabId = `commit-history_${projectId}`
      const focus = spec.focus || ''
      // 溯源光标条点进来时带的那一版 sha（dev-board#632）
      const focusSha = spec.focusSha || ''
      for (const pane of ['left', 'right']) {
        const list = pane === 'left' ? this.leftFiles : this.rightFiles
        const existing = list.find((f) => f.id === tabId)
        if (existing) {
          existing.historyFocus = focus
          existing.historyFocusSha = focusSha
          // focusToken 让已经挂载的标签页知道「又被点了一次」：focus 值没变时
          // props 不变，组件不会重新定位，用户会以为按钮坏了。
          existing.historyFocusToken = (existing.historyFocusToken || 0) + 1
          this[pane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'] = existing.id
          this.focusedPane = pane
          this.$nextTick(() => this.triggerWorkbenchResize())
          return
        }
      }
      const targetPane = this.splitMode ? this.focusedPane : 'left'
      const list = targetPane === 'left' ? this.leftFiles : this.rightFiles
      const idProp = targetPane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'
      list.push({
        id: tabId,
        tabType: 'commit-history',
        name: this.$t('version.historyTabName'),
        historyFocus: focus,
        historyFocusSha: focusSha,
        historyFocusToken: 1,
      })
      this[idProp] = tabId
      this.focusedPane = targetPane
      this.$nextTick(() => this.triggerWorkbenchResize())
    },

    // 版本对比标签：{projectId, path, name, newRef, oldRef}
    openVersionCompareTab(spec) {
      const id = `vcmp-${spec.newRef.slice(0, 8)}-${Date.now()}`
      const tab = {
        id,
        name: this.$t('workbenchOps.versionCompareTabName', { name: spec.name }),
        tabType: 'version-compare',
        fileType: 'version-compare',
        compareSpec: {
          projectId: spec.projectId, path: spec.path, name: spec.name,
          newRef: spec.newRef, oldRef: spec.oldRef,
        },
        createdAt: Date.now(),
      }
      const targetPane = this.splitMode ? this.focusedPane : 'left'
      const targetList = targetPane === 'left' ? this.leftFiles : this.rightFiles
      const targetIdProp = targetPane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'
      targetList.push(tab)
      this[targetIdProp] = tab.id
    },

    // 「对比」入口，两种来源共用：
    // 1) VersionNodeDetail 的「和上一版对比」冒泡上来 {path, sha}——newRef=这一版，
    //    oldRef=它的直接父提交（sha + '^'），标签沿用默认的「上一版/这一版」。
    // 2) AdoptConflictDialog 的「对比」冒泡上来 {path, newRef, oldRef, oldLabel, newLabel}——
    //    newRef/oldRef 已经是主线侧 / 稿侧两个具体 ref，不需要再推导；「上一版/这一版」
    //    在这个场景里说不通（两边不是先后关系），改用调用方传入的标签。
    // 桌面 + docx/doc 走修订稿对比标签（LOWA 渲染）；其余走文本对比标签（DocDiffViewer 降级）。
    onVersionCompareFile({ path, sha, newRef, oldRef, name: givenName, oldLabel, newLabel }) {
      const name = givenName || path.split('/').pop() || path
      const resolvedNewRef = sha || newRef
      const resolvedOldRef = sha ? sha + '^' : oldRef
      const isDocx = /\.docx?$/i.test(name)
      if (this.libreOfficePreferred && isDocx) {
        this.openVersionCompareTab({ projectId: this.projectId, path, name, newRef: resolvedNewRef, oldRef: resolvedOldRef })
      } else {
        this.openVersionTextDiffTab({ projectId: this.projectId, path, name, newRef: resolvedNewRef, oldRef: resolvedOldRef, oldLabel, newLabel })
      }
    },

    isVersionTextDiffTab(file) {
      return file && file.tabType === 'version-text-diff'
    },

    // 版本文本对比标签（DocDiffViewer versionSpec 模式）：{projectId, path, name, newRef, oldRef,
    // oldLabel?, newLabel?}——默认「上一版/这一版」，采纳冲突场景传入更贴切的标签。
    openVersionTextDiffTab(spec) {
      const id = `vtd-${spec.newRef.slice(0, 8)}-${Date.now()}`
      const tab = {
        id, name: this.$t('workbenchOps.versionCompareTabName', { name: spec.name }), tabType: 'version-text-diff', fileType: 'version-text-diff',
        versionSpec: {
          projectId: spec.projectId, path: spec.path, name: spec.name, oldRef: spec.oldRef, newRef: spec.newRef,
          customLabels: !!(spec.oldLabel || spec.newLabel),
          oldLabel: spec.oldLabel || this.$t('workbenchOps.previousVersion'), newLabel: spec.newLabel || this.$t('workbenchOps.currentVersion'),
        },
        createdAt: Date.now(),
      }
      const targetPane = this.splitMode ? this.focusedPane : 'left'
      const targetList = targetPane === 'left' ? this.leftFiles : this.rightFiles
      const targetIdProp = targetPane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'
      targetList.push(tab)
      this[targetIdProp] = tab.id
    },

    // --- 文档对比逻辑 ---
    onCompareDocumentsRequest(docs) {
      // FileTree 发起的文档对比请求
      if (!docs || docs.length !== 2) {
        uni.showToast({ title: this.$t('workbenchOps.selectTwoDocsToCompare'), icon: 'none' })
        return
      }
      this.compareDocuments = docs
      this.showCompareDialog = true
    },

    // 取消比对：使会话作废并立即释放已取得的隐藏引擎；旧流程不能清理新会话。
    onCompareDialogCancel() {
      if (this.compareStage === 'saving') return
      this._compareSessionSeq = (this._compareSessionSeq || 0) + 1
      const cancel = this._cancelDocxComparison
      this._cancelDocxComparison = null
      try { if (cancel) cancel() } catch (e) { console.warn('[DocxCompare] 取消时释放隐藏引擎失败', e) }
      this.showCompareDialog = false
      this.compareStage = ''
      this.compareSaving = false
    },

    // DOCX×DOCX 比对稿主流程（dev-board#1120）：字节下载 → 隐藏引擎生成 → 落盘。
    // 调用前 onCompareDialogConfirm 已完成源文档的 flush 保存；这里只做比对稿本身。
    async runDocxComparisonFlow(source, target, docsArray, projectId) {
      if (!this.canWriteProject) {
        uni.showToast({ icon: 'none', title: this.$t('workbenchOps.compareNoWritePermission') })
        return
      }
      const seq = this._compareSessionSeq || 0
      // 作废判定：会话序号变了（取消/重开）、文档数组换了引用（重开同组）、项目切走、
      // 对话框被关——任何一个命中都不再落盘/开件。
      const isCurrent = () =>
        !this._comparisonDisposed &&
        (typeof this.isActiveOverviewInstance !== 'function' || this.isActiveOverviewInstance()) &&
        projectId === this.projectId &&
        this.compareDocuments === docsArray &&
        (this._compareSessionSeq || 0) === seq &&
        this.showCompareDialog
      const ids = new Set([String(source.id), String(target.id)])
      const dirtyNames = () => {
        const names = []
        Object.values(this._libreRefs || {}).forEach((inst) => {
          if (!inst || !inst.ready || inst.docLoadFailed || !inst.file) return
          if (!ids.has(String(inst.file.id))) return
          if (inst.dirty || inst.saving) names.push(inst.file.name)
        })
        return names
      }
      const stem = String(target.name || '').replace(/\.docx$/i, '')
      const proposedName = this.$t('editor.compare.resultName', { name: stem })
      const user = this.currentUser || {}
      const authorName = this.userDisplayName || user.displayName || ''
      let engineHandle = null
      let released = false
      const releaseOnce = () => {
        if (!engineHandle || released) return
        released = true
        this.releaseLibreHiddenInstance(engineHandle)
      }
      this._cancelDocxComparison = releaseOnce
      let created = null
      try {
        created = await runDocxComparison({
          source,
          target,
          t: (key, params) => this.$t(key, params),
          name: proposedName,
          authorName,
          onStage: (stage) => { if (isCurrent()) this.compareStage = stage },
          isCancelled: () => !isCurrent(),
          fetchBytes: (doc) => fetchProjectFileBytes(doc.id),
          recheckClean: () => {
            const names = dirtyNames()
            if (names.length) throw new Error(this.$t('editor.compare.failChanged', { name: names[0] }))
          },
          acquireEngine: async () => {
            engineHandle = await this.acquireLibreHiddenInstance({ isCancelled: () => !isCurrent() })
            if (!isCurrent()) releaseOnce()
            return engineHandle
          },
          releaseEngine: releaseOnce,
          saveFile: async (payload) => {
            const resp = await createComparisonFile(projectId, payload)
            return resp
          },
        })
      } catch (e) {
        if (isCurrent()) this.compareStage = ''
        if (!(e && e.cancelled) && isCurrent()) {
          uni.showToast({ icon: 'none', title: errorText(e, this.$t('editor.compare.failBuild')) })
        }
        return
      } finally {
        if (this._cancelDocxComparison === releaseOnce) this._cancelDocxComparison = null
      }
      if (isCurrent()) this.compareStage = ''
      // 后端已提交但项目切走/会话作废：产物留在原项目，绝不在错项目里开件。
      if (!created || projectId !== this.projectId || !isCurrent()) return
      this.showCompareDialog = false
      try {
        const reloaded = this.$refs.fileTree && this.$refs.fileTree.loadFiles()
        if (reloaded && typeof reloaded.catch === 'function') reloaded.catch(() => {})
      } catch (e) { /* 刷新失败不丢已保存的产物 */ }
      this.openFile(created)
    },

    async onCompareDialogConfirm({ source, target }) {
      // 用户确认了源文档和目标文档。比对读的是磁盘字节，而自动保存是防抖的——
      // 刚敲进编辑器的字可能还端在实例里，直接开会比到旧字节。先把本次 source/target
      // 已打开且待保存的 Office 编辑器落盘（判据同 closeFile：ready 且非 docLoadFailed，
      // 加载失败的空白原型不许存）；只动这两份，无关文档不碰。
      if (this.compareSaving) return
      this.compareSaving = true
      const confirmedDocuments = this.compareDocuments
      const confirmedSeq = this._compareSessionSeq || 0
      const confirmedProjectId = this.projectId
      try {
        const ids = new Set([String(source.id), String(target.id)])
        const pending = Object.values(this._libreRefs || {}).filter(inst =>
          inst && inst.ready && !inst.docLoadFailed && inst.file &&
          ids.has(String(inst.file.id)) && (inst.dirty || inst.saving) &&
          typeof inst.flushSave === 'function')
        const projectId = this.projectId
        let failedName = null
        for (const inst of pending) {
          try {
            const saved = await inst.flushSave({ timeoutMs: 10000 })
            if (saved === false || inst.dirty || inst.saving) failedName = failedName ?? (inst.file.name || '')
          } catch (e) {
            failedName = failedName ?? (inst.file.name || '')
            console.warn('[ProjectOverview] compare flush-save failed:', e)
          }
        }
        // 等待保存期间用户可能取消对话框、换一组比较对象或切了项目——
        // 旧确认不许再开比对，否则开出的就是过期的那一组。
        const current = this.compareDocuments || []
        if (projectId !== this.projectId || !this.showCompareDialog ||
            this.compareDocuments !== confirmedDocuments || (this._compareSessionSeq || 0) !== confirmedSeq ||
            !current.some(d => d && String(d.id) === String(source.id)) ||
            !current.some(d => d && String(d.id) === String(target.id))) return
        // B 保存期间，A 可能再次被编辑或换成新注册实例；开比对前重查当前两份。
        for (const inst of Object.values(this._libreRefs || {})) {
          if (inst && inst.ready && !inst.docLoadFailed && inst.file &&
              ids.has(String(inst.file.id)) && (inst.dirty || inst.saving)) {
            failedName = failedName ?? (inst.file.name || '')
          }
        }
        if (failedName !== null) {
          // 没落盘不能装成落盘：保留对话框让用户重试。
          uni.showToast({ title: this.$t('workbenchOps.saveFailedNamed', { msg: failedName }), icon: 'none' })
          return
        }
        // DOCX 始终生成独立修订稿；无法取得引擎时明确报错，不静默退回文本差异页。
        // 其他文件类型继续使用原有文本比对。
        if (isDocxDoc(source) && isDocxDoc(target)) {
          await this.runDocxComparisonFlow(source, target, current, projectId)
          return
        }
        this.showCompareDialog = false
        this.openDiffTab(source, target)
      } finally {
        if ((this._compareSessionSeq || 0) === confirmedSeq &&
            this.compareDocuments === confirmedDocuments && this.projectId === confirmedProjectId) {
          this.compareSaving = false
        }
      }
    },

    openDiffTab(source, target) {
      // 创建 diff 类型的虚拟标签页
      const diffId = `diff-${source.id}-${target.id}-${Date.now()}`
      const diffFile = {
        id: diffId,
        name: `${source.name} ↔ ${target.name}`,
        tabType: 'diff',
        fileType: 'diff',
        diffSource: {
          id: source.id,
          name: source.name
        },
        diffTarget: {
          id: target.id,
          name: target.name
        },
        createdAt: Date.now()
      }

      // 添加到当前窗格
      const targetPane = this.splitMode ? this.focusedPane : 'left'
      const targetList = targetPane === 'left' ? this.leftFiles : this.rightFiles
      const targetIdProp = targetPane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'

      targetList.push(diffFile)
      this[targetIdProp] = diffFile.id

      console.log('[ProjectOverview] 打开文档对比标签:', diffFile.name)
    },

    // 版本操作改磁盘的通用重载链（问题 A 数据安全修复的推广）：退回/开稿/切线/采纳/
    // 放弃成功后，VersionPanel 把受影响文件 id 一路冒泡上来（project-overview.vue
    // @reload-files）。响应驱动，不走 SSE——发起动作的就是前端自己，不需要后端另外
    // "通知"。这里对左右两窗格里正打开的、id 命中的 Office 文档标签，复用既有的编辑器
    // 重载例程（agentClientActions.js 的 handleEditorReloadFile，AI 改文档后刷新编辑器
    // 走的同一条路，就地重载不 flush 脏内容）；没打开的文件什么都不做，不能用 openFile
    // 把它硬拉出来。
    //
    // 绝对不能用「关闭标签」实现重载：closeFile 关闭有脏改动的 Office 文档前会先
    // flushSave 落盘——那恰好会把版本操作前编辑器里还端着的旧字节写回去，把律师刚做的
    // 操作冲掉，这正是本次要修的数据安全问题本身。
    // 一次版本操作可能同时改写好几份打开中的文件；逐份 toast「文件已更新: X」会互相
    // 顶掉，律师只看得见最后一条、还以为只更新了一份。多文件时改为静音逐份重载、
    // 最后聚合成一句。单文件语义一个字不改（仍是原来的逐文件 toast）。
    async onVersionReloadFiles(affectedFileIds) {
      this.$refs?.fileTree?.loadLocalOnly?.() // C12: a placeholder may have become a real file
      if (this._projectVersionReload) {
        const restored = await this._projectVersionReload()
        const ids = Array.isArray(affectedFileIds) ? affectedFileIds : [...new Set(Object.values(this._pdfPreviewRefs || {}).map(inst => inst.file?.id).filter(id => id != null))]
        const pdfResults = await Promise.all(ids.map(id => this.reloadPdfInstances(id)))
        const drawioOk = (await this.reloadDrawioInstances?.(affectedFileIds)) !== false
        return restored && pdfResults.every(ok => ok !== false) && drawioOk
      }
      // 文件树切栏后仍保留挂载，版本操作须主动刷新清单；不等待请求，避免延迟编辑器换入新内容。
      this.$refs?.fileTree?.loadFiles()
      if (!Array.isArray(affectedFileIds) || !affectedFileIds.length) return true
      const idSet = new Set(affectedFileIds)
      const openIds = new Set()
      for (const f of this.leftFiles) {
        if (idSet.has(f.id) && this.useLibreEditor(f)) openIds.add(f.id)
      }
      for (const f of this.rightFiles) {
        if (idSet.has(f.id) && this.useLibreEditor(f)) openIds.add(f.id)
      }
      const many = openIds.size > 1
      let ok = 0
      let textOk = true
      let pdfOk = true
      for (const fileId of openIds) {
        // forceActive：这条链上的每一种动作（退回/开稿/切线/采纳/放弃/丢弃）都是律师
        // 亲手点出来的，正在显示的那个实例也必须就地换文档——不然下一次 autosave 会把
        // 操作结果冲掉。AI 改文件走的是默认（不强刷）分支，见 handleEditorReloadFile 的注释。
        const r = await this.handleEditorReloadFile(
          { fileId }, { forceActive: true, silentSuccessToast: many })
        if (r) ok++
      }
      // 失败的那几份各自已经报过（静音只吞成功提示），这里只汇报成功的份数。
      if (many && ok) {
        uni.showToast({ title: this.$t('workbenchOps.updatedOpenFiles', { count: ok }), icon: 'success' })
      }

      // 文本标签（PlainTextEditor）的平行分支：正在显示的实例必须就地重载并丢弃
      // 本地未保存态（版本操作以后端为准），否则画面不变、下一次自动保存还会把
      // 退回前的旧内容写回去——与上面 forceActive 是同一类数据事故。未激活的文本
      // 标签没有实例（v-if 单实例），下次激活挂载即拉新内容。失败时组件自己转入
      // 错误相位并封死保存，这里不再叠加提示。
      for (const fileId of idSet) {
        if (await this.reloadPlainTextInstances(fileId) === false) textOk = false
        if (await this.reloadPdfInstances?.(fileId) === false) pdfOk = false
      }
      const drawioOk = (await this.reloadDrawioInstances?.([...idSet])) !== false
      return ok === openIds.size && textOk && pdfOk && drawioOk
    },
}
